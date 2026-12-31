//! Coarse-to-fine Shot-Card catalog, Shot-Sheet checkpoint persistence,
//! and deadband-smoothed auto-reframe helpers for `video_studio`.

use super::*;
use agclio_video_plan::{
    compile_shot_sheet_to_patch, compute_auto_reframe, extract_narration_beats,
    hydrate_shot_cards_from_transcripts, hydrate_shot_sheet_from_cards, resolve_anchor_span,
    AspectRatio, AudioTrackRole, ClipEditOp, ContactSheetArtifact, CropFitMode, ReframeConfig,
    ReframeResult, ShotCard, ShotKind, ShotSheet, ShotSheetEntry, SubjectSample,
};
use base64::Engine as _;

fn sanitize_sheet_id(raw: &str, fallback_idx: usize) -> String {
    let cleaned: String = raw
        .trim()
        .chars()
        .filter(|c| c.is_ascii_alphanumeric() || *c == '-' || *c == '_')
        .take(64)
        .collect();
    if cleaned.is_empty() {
        format!("sheet_{fallback_idx}")
    } else {
        cleaned
    }
}

fn sheets_dir(store_dir: &std::path::Path, plan_id: &str) -> Option<std::path::PathBuf> {
    valid_plan_id(plan_id).then(|| store_dir.join(format!("{plan_id}_sheets")))
}

fn sheet_blob_path(
    store_dir: &std::path::Path,
    plan_id: &str,
    sheet_id: &str,
) -> Option<std::path::PathBuf> {
    if !valid_plan_id(plan_id) || !valid_plan_id(sheet_id) {
        return None;
    }
    Some(store_dir.join(format!("{plan_id}_sheets")).join(format!("{sheet_id}.jpg")))
}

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
    pub target_window_ratio: Option<f32>,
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
    let res = transact(state, plan_id, move |loaded| {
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
                if card.face_box.is_none() && card.subject_box.is_none() { card.face_box = existing.face_box; }
                if card.avoid_rects.is_none() { card.avoid_rects = existing.avoid_rects.clone(); }
                if card.subject_samples.is_none() && card.subject_box.is_none() {
                    card.subject_samples = existing.subject_samples.clone();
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
                if card.transcript_snippet.is_none() {
                    card.transcript_snippet = existing.transcript_snippet.clone();
                }
                if card.has_speech.is_none() {
                    card.has_speech = existing.has_speech;
                }
                *existing = card;
            } else {
                record.shot_cards.push(card);
            }
        }
        hydrate_shot_cards_from_transcripts(
            &mut record.shot_cards,
            &record.transcript,
            &record.asset_transcripts,
        );
        record.shot_cards.sort_by(|a, b| {
            a.asset_id
                .cmp(&b.asset_id)
                .then_with(|| a.start_ms.cmp(&b.start_ms))
        });
        record.updated_at_ms = chrono::Utc::now().timestamp_millis();
        let count = record.shot_cards.len();
        let snap = snapshot(&record, record.active_version)?;
        let mem_payload = (
            record.probe.clone(),
            record.assets.clone(),
            record.shot_cards.clone(),
        );
        Ok((record, snap, (count, mem_payload)))
    })
    .await?;
    let (snap, (count, (probe, assets, shot_cards))) = res;
    asset_memory::record_from_shots(state, probe, assets, shot_cards).await;
    Ok((snap, count))
}

pub(super) async fn list_shots_core(
    state: &VideoStudioState,
    plan_id: &str,
    asset_id: Option<&str>,
    tag: Option<&str>,
    include_discarded: bool,
) -> Result<Vec<ShotCard>, EditError> {
    let mut record = required_record(state, plan_id).await?;
    hydrate_shot_cards_from_transcripts(
        &mut record.shot_cards,
        &record.transcript,
        &record.asset_transcripts,
    );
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
    compile_with_context(state, plan_id, EditPatch::default()).await
}

pub(super) async fn compile_with_context(
    state: &VideoStudioState,
    plan_id: &str,
    context: EditPatch,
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
    let active_req = record.active_request();
    let narration_transcript = effective_transcript(&record, &active_req);
    let vo_offset = active
        .audio_tracks
        .iter()
        .find(|t| t.role == AudioTrackRole::Voiceover)
        .map(|t| t.out_start_ms);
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
            } else if let Some(offset) = vo_offset {
                // Fallback for audio-driven voiceover timelines longer than the initial video track.
                let matched_tokens: Vec<_> = narration_transcript
                    .tokens
                    .iter()
                    .filter(|t| {
                        !t.deleted
                            && anchor.start_token_id.is_some_and(|s| t.id >= s)
                            && anchor
                                .end_token_id
                                .or(anchor.start_token_id)
                                .is_some_and(|e| t.id <= e)
                    })
                    .collect();
                if let (Some(first), Some(last)) = (matched_tokens.first(), matched_tokens.last()) {
                    entry.out_start_ms = offset.saturating_add(first.start_ms);
                    entry.out_end_ms = offset.saturating_add(last.end_ms);
                }
            }
        }
    }
    hydrate_shot_sheet_from_cards(&mut sheet, &record.shot_cards);
    if !sheet.audio_driven && vo_offset.is_some() && !sheet.entries.is_empty() {
        sheet.audio_driven = true;
    }

    let mut patch = compile_shot_sheet_to_patch(&sheet);
    patch.asset_roles = context.asset_roles;
    patch.script_source = context.script_source;
    patch.framing = Some(record.shot_cards.iter().filter(|card| {
        sheet.entries.iter().any(|e| e.shot_id.as_ref() == Some(&card.shot_id))
    }).map(agclio_video_plan::framing::Framing::from).collect());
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
    let result = if let Some(ratio) = req.target_window_ratio {
        if !ratio.is_finite() || ratio <= 0. {
            return Err(edit_error(StatusCode::BAD_REQUEST,"targetWindowRatio must be positive"));
        }
        agclio_video_plan::shots::compute_window_reframe(
            w.max(1) as f32 / h.max(1) as f32, ratio, &req.samples, req.config)
    } else {
        compute_auto_reframe(w, h, target_aspect, &req.samples, req.config)
    };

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
            aspect_ratio: req.target_window_ratio.is_none().then_some(target_aspect),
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
    let store_dir = state.store_dir.clone();
    let pid_for_blobs = plan_id.to_owned();
    let mut normalized_sheets = Vec::with_capacity(sheets.len());
    let mut blobs_to_write: Vec<(String, Vec<u8>)> = Vec::with_capacity(sheets.len());
    for (idx, mut sheet) in sheets.into_iter().enumerate() {
        let trimmed_b64 = sheet.jpeg_base64.trim();
        if trimmed_b64.is_empty() {
            continue;
        }
        let sid = sanitize_sheet_id(&sheet.sheet_id, idx + 1);
        sheet.sheet_id = sid.clone();
        if sheet.mime_type.trim().is_empty() {
            sheet.mime_type = "image/jpeg".to_owned();
        }
        if let Ok(decoded) = base64::engine::general_purpose::STANDARD.decode(trimmed_b64) {
            if !decoded.is_empty() {
                blobs_to_write.push((sid, decoded));
                // Strip binary JPEG payload from SessionRecord JSON; stored on disk as `<plan_id>_sheets/<sheet_id>.jpg`.
                sheet.jpeg_base64.clear();
            }
        }
        normalized_sheets.push(sheet);
    }

    if !blobs_to_write.is_empty() || replace_all {
        let keep_ids: std::collections::BTreeSet<String> = blobs_to_write
            .iter()
            .map(|(sid, _)| sid.clone())
            .collect();
        tokio::task::spawn_blocking(move || -> Result<(), String> {
            let Some(dir) = sheets_dir(&store_dir, &pid_for_blobs) else {
                return Err("Invalid planId for contact sheets".to_owned());
            };
            if !blobs_to_write.is_empty() {
                std::fs::create_dir_all(&dir).map_err(|e| format!("create sheets dir: {e}"))?;
            }
            if replace_all && dir.is_dir() {
                if let Ok(entries) = std::fs::read_dir(&dir) {
                    for entry in entries.flatten() {
                        let name = entry.file_name().to_string_lossy().to_string();
                        if let Some(stem) = name.strip_suffix(".jpg") {
                            if !keep_ids.contains(stem) {
                                let _ = std::fs::remove_file(entry.path());
                            }
                        }
                    }
                }
            }
            for (sid, bytes) in blobs_to_write {
                if let Some(target) = sheet_blob_path(&store_dir, &pid_for_blobs, &sid) {
                    std::fs::write(&target, &bytes)
                        .map_err(|e| format!("write contact sheet {sid}: {e}"))?;
                }
            }
            Ok(())
        })
        .await
        .map_err(|e| edit_error(StatusCode::INTERNAL_SERVER_ERROR, format!("Contact sheet I/O join error: {e}")))?
        .map_err(|e| edit_error(StatusCode::INTERNAL_SERVER_ERROR, e))?;
    }

    transact(state, plan_id, move |loaded| {
        let mut record =
            loaded.ok_or_else(|| edit_error(StatusCode::NOT_FOUND, "Session not found"))?;
        if replace_all {
            record.contact_sheets.clear();
        }
        let now_ms = chrono::Utc::now().timestamp_millis();
        for mut sheet in normalized_sheets {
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

    Ok((load_images(state, plan_id, matched).await?, total, shots_count))
}

pub(super) async fn load_images(
    state: &VideoStudioState, plan_id: &str, mut matched: Vec<ContactSheetArtifact>,
) -> Result<Vec<ContactSheetArtifact>, EditError> {
    // Re-hydrate externalized JPEG blobs lazily on demand (keeps SessionRecord JSON tiny).
    let needs_disk = matched.iter().any(|s| s.jpeg_base64.trim().is_empty());
    if needs_disk {
        let store_dir = state.store_dir.clone();
        let pid = plan_id.to_owned();
        matched = tokio::task::spawn_blocking(move || {
            for sheet in &mut matched {
                if !sheet.jpeg_base64.trim().is_empty() {
                    continue;
                }
                if let Some(path) = sheet_blob_path(&store_dir, &pid, &sheet.sheet_id) {
                    if let Ok(bytes) = std::fs::read(&path) {
                        sheet.jpeg_base64 = base64::engine::general_purpose::STANDARD.encode(bytes);
                    }
                }
            }
            matched
        })
        .await
        .map_err(|e| edit_error(StatusCode::INTERNAL_SERVER_ERROR, format!("Contact sheet read join error: {e}")))?;
    }

    Ok(matched)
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

mod summary;
pub(super) use summary::*;
