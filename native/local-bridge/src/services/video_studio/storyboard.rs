//! Coarse-to-fine Shot-Card catalog, Shot-Sheet checkpoint persistence,
//! and deadband-smoothed auto-reframe helpers for `video_studio`.

use super::*;
use agclio_video_plan::{
    compile_shot_sheet_to_patch, compute_auto_reframe, resolve_anchor_span, AspectRatio,
    ClipEditOp, CropFitMode, ReframeConfig, ReframeResult, ShotCard, ShotSheet, ShotSheetEntry,
    SubjectSample,
};

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct UpsertShotsBody {
    pub shots: Vec<ShotCard>,
    #[serde(default)]
    pub replace_all: bool,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct ComputeReframeArgs {
    #[serde(default)]
    pub asset_id: Option<String>,
    #[serde(default)]
    pub src_width: Option<u32>,
    #[serde(default)]
    pub src_height: Option<u32>,
    #[serde(default)]
    pub target_aspect_ratio: Option<AspectRatio>,
    #[serde(default)]
    pub samples: Vec<SubjectSample>,
    #[serde(default)]
    pub config: ReframeConfig,
    /// When set, immediately applies the computed `CropRect` + `TransformKeyframe`s to the active plan.
    #[serde(default)]
    pub apply_to_segment_index: Option<usize>,
    #[serde(default)]
    pub apply_to_all_segments: bool,
    #[serde(default)]
    pub crop_fit_mode: Option<CropFitMode>,
}

pub(super) async fn upsert_shots_core(
    state: &VideoStudioState,
    plan_id: &str,
    shots: Vec<ShotCard>,
    replace_all: bool,
) -> Result<(PlanSnapshot, usize), EditError> {
    transact(state, plan_id, move |loaded| {
        let mut record =
            loaded.ok_or_else(|| edit_error(StatusCode::NOT_FOUND, "Session not found"))?;
        if replace_all {
            record.shot_cards.clear();
        }
        for mut card in shots {
            card.shot_id = card.shot_id.trim().to_owned();
            if card.shot_id.is_empty() {
                card.shot_id = format!("shot_{}", record.shot_cards.len() + 1);
            }
            if card.asset_id.trim().is_empty() {
                card.asset_id = PRIMARY_ASSET_ID.to_owned();
            }
            if let Some(existing) = record
                .shot_cards
                .iter_mut()
                .find(|s| s.shot_id == card.shot_id)
            {
                *existing = card;
            } else {
                record.shot_cards.push(card);
            }
        }
        record.shot_cards.sort_by(|a, b| {
            a.asset_id
                .cmp(&b.asset_id)
                .then_with(|| a.start_ms.cmp(&b.start_ms))
        });
        record.updated_at_ms = chrono::Utc::now().timestamp_millis();
        let count = record.shot_cards.len();
        let snap = snapshot(&record, record.active_version)?;
        Ok((record, snap, count))
    })
    .await
}

pub(super) async fn list_shots_core(
    state: &VideoStudioState,
    plan_id: &str,
    asset_id: Option<&str>,
    tag: Option<&str>,
) -> Result<Vec<ShotCard>, EditError> {
    let record = required_record(state, plan_id).await?;
    let tag_lower = tag.map(|t| t.trim().to_lowercase()).filter(|t| !t.is_empty());
    let asset_filter = asset_id.map(str::trim).filter(|s| !s.is_empty());
    Ok(record
        .shot_cards
        .into_iter()
        .filter(|card| {
            asset_filter.is_none_or(|id| card.asset_id == id)
                && tag_lower.as_ref().is_none_or(|needle| {
                    card.tags.iter().any(|t| t.to_lowercase().contains(needle))
                        || card
                            .summary
                            .as_deref()
                            .is_some_and(|s| s.to_lowercase().contains(needle))
                })
        })
        .collect())
}

pub(super) async fn set_sheet_core(
    state: &VideoStudioState,
    plan_id: &str,
    sheet: ShotSheet,
) -> Result<(PlanSnapshot, ShotSheet), EditError> {
    transact(state, plan_id, move |loaded| {
        let mut record =
            loaded.ok_or_else(|| edit_error(StatusCode::NOT_FOUND, "Session not found"))?;
        record.shot_sheet = Some(sheet.clone());
        record.updated_at_ms = chrono::Utc::now().timestamp_millis();
        let snap = snapshot(&record, record.active_version)?;
        Ok((record, snap, sheet))
    })
    .await
}

pub(super) async fn update_sheet_entry_core(
    state: &VideoStudioState,
    plan_id: &str,
    entry: ShotSheetEntry,
) -> Result<(PlanSnapshot, ShotSheet), EditError> {
    transact(state, plan_id, move |loaded| {
        let mut record =
            loaded.ok_or_else(|| edit_error(StatusCode::NOT_FOUND, "Session not found"))?;
        let sheet = record.shot_sheet.get_or_insert_with(ShotSheet::default);
        if let Some(existing) = sheet
            .entries
            .iter_mut()
            .find(|e| e.entry_id == entry.entry_id)
        {
            *existing = entry;
        } else {
            sheet.entries.push(entry);
        }
        let cloned = sheet.clone();
        record.updated_at_ms = chrono::Utc::now().timestamp_millis();
        let snap = snapshot(&record, record.active_version)?;
        Ok((record, snap, cloned))
    })
    .await
}

pub(super) async fn compile_sheet_core(
    state: &VideoStudioState,
    plan_id: &str,
) -> Result<(PlanSnapshot, Option<EditPlan>), EditError> {
    let record = required_record(state, plan_id).await?;
    let mut sheet = record.shot_sheet.clone().ok_or_else(|| {
        edit_error(
            StatusCode::BAD_REQUEST,
            "No shot sheet saved on this session yet; call set_sheet first.",
        )
    })?;
    let active = record.active_plan().ok_or_else(|| {
        edit_error(
            StatusCode::INTERNAL_SERVER_ERROR,
            "Active video version missing",
        )
    })?;

    // Resolve any word-anchored shot-sheet entries against the current output speech timing
    // so B-roll assignments stay locked to narration sentences even after speech edits.
    for entry in &mut sheet.entries {
        if let Some(anchor) = entry.word_anchor.as_ref() {
            if let Some((start, end)) = resolve_anchor_span(
                anchor,
                &active.tokens,
                &active.kept_segments,
                &active.audio_tracks,
                active.stats.output_duration_ms,
            ) {
                entry.out_start_ms = start;
                entry.out_end_ms = end;
            }
        }
    }

    let patch = compile_shot_sheet_to_patch(&sheet);
    apply_patches_core(state, plan_id, vec![patch]).await
}

pub(super) async fn compute_reframe_core(
    state: &VideoStudioState,
    plan_id: &str,
    req: ComputeReframeArgs,
) -> Result<(ReframeResult, Option<PlanSnapshot>), EditError> {
    let record = required_record(state, plan_id).await?;
    let active = record.active_plan().ok_or_else(|| {
        edit_error(
            StatusCode::INTERNAL_SERVER_ERROR,
            "Active video version missing",
        )
    })?;

    let (w, h) = if let (Some(sw), Some(sh)) = (req.src_width, req.src_height) {
        (sw, sh)
    } else if let Some(aid) = req.asset_id.as_deref().filter(|id| !id.is_empty() && *id != PRIMARY_ASSET_ID) {
        let asset = active.assets.iter().find(|a| a.asset_id == aid).ok_or_else(|| {
            edit_error(StatusCode::NOT_FOUND, format!("Asset not found: {aid}"))
        })?;
        (asset.probe.width, asset.probe.height)
    } else {
        (active.probe.width, active.probe.height)
    };

    let target_aspect = req.target_aspect_ratio.unwrap_or(AspectRatio::Portrait9x16);
    let result = compute_auto_reframe(w, h, target_aspect, &req.samples, req.config);

    let applied = if req.apply_to_all_segments || req.apply_to_segment_index.is_some() {
        let seg_idx = if req.apply_to_all_segments {
            None
        } else {
            req.apply_to_segment_index
        };
        let mut ops = vec![ClipEditOp::SetClipCrop {
            segment_index: seg_idx,
            crop_rect: Some(result.crop_rect),
            crop_fit_mode: req.crop_fit_mode,
        }];
        if !result.keyframes.is_empty() {
            ops.push(ClipEditOp::SetClipKeyframes {
                segment_index: seg_idx,
                keyframes: result.keyframes.clone(),
            });
        }
        let patch = EditPatch {
            aspect_ratio: Some(target_aspect),
            add_clip_ops: ops,
            ..Default::default()
        };
        let (snap, _) = apply_patches_core(state, plan_id, vec![patch]).await?;
        Some(snap)
    } else {
        None
    };

    Ok((result, applied))
}

pub(super) async fn get_storyboard_http(
    State(state): State<VideoStudioState>,
    AxumPath(plan_id): AxumPath<String>,
) -> Response {
    match required_record(&state, &plan_id).await {
        Ok(record) => Json(json!({
            "planId": record.plan_id,
            "activeVersion": record.active_version,
            "shotCards": record.shot_cards,
            "shotSheet": record.shot_sheet,
        }))
        .into_response(),
        Err(err) => edit_error_response(err),
    }
}

pub(super) async fn upsert_shots_http(
    State(state): State<VideoStudioState>,
    AxumPath(plan_id): AxumPath<String>,
    Json(body): Json<UpsertShotsBody>,
) -> Response {
    match upsert_shots_core(&state, &plan_id, body.shots, body.replace_all).await {
        Ok((snap, count)) => Json(json!({
            "planId": snap.plan_id,
            "activeVersion": snap.active_version,
            "shotCount": count,
        }))
        .into_response(),
        Err(err) => edit_error_response(err),
    }
}

pub(super) async fn set_sheet_http(
    State(state): State<VideoStudioState>,
    AxumPath(plan_id): AxumPath<String>,
    Json(sheet): Json<ShotSheet>,
) -> Response {
    match set_sheet_core(&state, &plan_id, sheet).await {
        Ok((snap, saved)) => Json(json!({
            "planId": snap.plan_id,
            "activeVersion": snap.active_version,
            "shotSheet": saved,
        }))
        .into_response(),
        Err(err) => edit_error_response(err),
    }
}

pub(super) async fn compile_sheet_http(
    State(state): State<VideoStudioState>,
    AxumPath(plan_id): AxumPath<String>,
) -> Response {
    match compile_sheet_core(&state, &plan_id).await {
        Ok((snap, prev)) => {
            let diff = compute_plan_diff(prev.as_ref(), &snap.plan);
            Json(json!({
                "planId": snap.plan_id,
                "version": snap.plan.version,
                "stats": snap.plan.stats,
                "diff": diff,
            }))
            .into_response()
        }
        Err(err) => edit_error_response(err),
    }
}
