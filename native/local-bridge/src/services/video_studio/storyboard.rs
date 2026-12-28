//! Coarse-to-fine Shot-Card catalog, Shot-Sheet checkpoint persistence,
//! and deadband-smoothed auto-reframe helpers for `video_studio`.

use super::*;
use agclio_video_plan::{
    compile_shot_sheet_to_patch, compute_auto_reframe, resolve_anchor_span, AspectRatio,
    ClipEditOp, ContactSheetArtifact, CropFitMode, ReframeConfig, ReframeResult, ShotCard,
    ShotKind, ShotSheet, ShotSheetEntry, SubjectSample,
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
pub(super) struct SaveContactSheetsBody {
    pub contact_sheets: Vec<ContactSheetArtifact>,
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
                // Preserve on-device physical telemetry when semantic updates omit them.
                if card.width == 0 {
                    card.width = existing.width;
                }
                if card.height == 0 {
                    card.height = existing.height;
                }
                if card.keyframe_ms == 0 && existing.keyframe_ms > 0 {
                    card.keyframe_ms = existing.keyframe_ms;
                }
                if card.subject_box.is_none() {
                    card.subject_box = existing.subject_box;
                }
                if card.motion_score.is_none() {
                    card.motion_score = existing.motion_score;
                }
                if card.sharpness_score.is_none() {
                    card.sharpness_score = existing.sharpness_score;
                }
                if card.contact_sheet_label.is_none() {
                    card.contact_sheet_label = existing.contact_sheet_label.clone();
                }
                if card.shot_scale.is_none() {
                    card.shot_scale = existing.shot_scale;
                }
                if card.has_embedded_text.is_none() {
                    card.has_embedded_text = existing.has_embedded_text;
                }
                if card.embedded_text_region.is_none() {
                    card.embedded_text_region = existing.embedded_text_region.clone();
                }
                if card.mood.is_none() {
                    card.mood = existing.mood.clone();
                }
                if card.shot_kind.is_none() {
                    card.shot_kind = existing.shot_kind;
                }
                if card.peak_ms.is_none() {
                    card.peak_ms = existing.peak_ms;
                }
                if card.discard_reason.is_none() {
                    card.discard_reason = existing.discard_reason.clone();
                }
                if card.cluster_id.is_none() {
                    card.cluster_id = existing.cluster_id.clone();
                }
                if card.static_span_ms.is_none() {
                    card.static_span_ms = existing.static_span_ms;
                }
                if card.keep_for_export.is_none() {
                    card.keep_for_export = existing.keep_for_export;
                }
                if card.clip_name.is_none() {
                    card.clip_name = existing.clip_name.clone();
                }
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
    include_discarded: bool,
) -> Result<Vec<ShotCard>, EditError> {
    let record = required_record(state, plan_id).await?;
    let tag_lower = tag.map(|t| t.trim().to_lowercase()).filter(|t| !t.is_empty());
    let asset_filter = asset_id.map(str::trim).filter(|s| !s.is_empty());
    Ok(record
        .shot_cards
        .into_iter()
        .filter(|card| {
            (include_discarded || card.shot_kind != Some(ShotKind::Discard))
                && asset_filter.is_none_or(|id| card.asset_id == id)
                && tag_lower.as_ref().is_none_or(|needle| {
                    card.tags.iter().any(|t| t.to_lowercase().contains(needle))
                        || card
                            .summary
                            .as_deref()
                            .is_some_and(|s| s.to_lowercase().contains(needle))
                        || card
                            .clip_name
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
            "contactSheetCount": record.contact_sheets.len(),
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

pub(super) async fn save_contact_sheets_core(
    state: &VideoStudioState,
    plan_id: &str,
    sheets: Vec<ContactSheetArtifact>,
    replace_all: bool,
) -> Result<(PlanSnapshot, usize), EditError> {
    transact(state, plan_id, move |loaded| {
        let mut record =
            loaded.ok_or_else(|| edit_error(StatusCode::NOT_FOUND, "Session not found"))?;
        if replace_all {
            record.contact_sheets.clear();
        }
        let now_ms = chrono::Utc::now().timestamp_millis();
        for mut sheet in sheets {
            if sheet.jpeg_base64.trim().is_empty() {
                continue;
            }
            sheet.sheet_id = sheet.sheet_id.trim().to_owned();
            if sheet.sheet_id.is_empty() {
                sheet.sheet_id = format!("sheet_{}", record.contact_sheets.len() + 1);
            }
            if sheet.mime_type.trim().is_empty() {
                sheet.mime_type = "image/jpeg".to_owned();
            }
            if sheet.created_at_ms == 0 {
                sheet.created_at_ms = now_ms;
            }
            if let Some(existing) = record
                .contact_sheets
                .iter_mut()
                .find(|s| s.sheet_id == sheet.sheet_id)
            {
                *existing = sheet;
            } else {
                record.contact_sheets.push(sheet);
            }
        }
        record.updated_at_ms = now_ms;
        let count = record.contact_sheets.len();
        let snap = snapshot(&record, record.active_version)?;
        Ok((record, snap, count))
    })
    .await
}

pub(super) async fn list_contact_sheets_core(
    state: &VideoStudioState,
    plan_id: &str,
    asset_id: Option<&str>,
    limit: Option<usize>,
) -> Result<(Vec<ContactSheetArtifact>, usize, usize), EditError> {
    let record = required_record(state, plan_id).await?;
    let total = record.contact_sheets.len();
    let shots_count = record.shot_cards.len();
    let asset_filter = asset_id.map(str::trim).filter(|s| !s.is_empty());
    let mut matched: Vec<ContactSheetArtifact> = record
        .contact_sheets
        .into_iter()
        .filter(|sheet| {
            asset_filter.is_none_or(|aid| {
                sheet.asset_id.as_deref() == Some(aid)
                    || sheet.cells.iter().any(|c| c.asset_id == aid)
            })
        })
        .collect();
    if let Some(cap) = limit {
        matched.truncate(cap.clamp(1, 8));
    }
    Ok((matched, total, shots_count))
}

pub(super) async fn save_contact_sheets_http(
    State(state): State<VideoStudioState>,
    AxumPath(plan_id): AxumPath<String>,
    Json(body): Json<SaveContactSheetsBody>,
) -> Response {
    match save_contact_sheets_core(&state, &plan_id, body.contact_sheets, body.replace_all).await {
        Ok((snap, count)) => Json(json!({
            "planId": snap.plan_id,
            "activeVersion": snap.active_version,
            "contactSheetCount": count,
        }))
        .into_response(),
        Err(err) => edit_error_response(err),
    }
}

pub(super) async fn get_contact_sheets_http(
    State(state): State<VideoStudioState>,
    AxumPath(plan_id): AxumPath<String>,
) -> Response {
    match list_contact_sheets_core(&state, &plan_id, None, None).await {
        Ok((sheets, total, shot_count)) => Json(json!({
            "planId": plan_id,
            "totalSheetCount": total,
            "shotCount": shot_count,
            "contactSheets": sheets,
        }))
        .into_response(),
        Err(err) => edit_error_response(err),
    }
}
