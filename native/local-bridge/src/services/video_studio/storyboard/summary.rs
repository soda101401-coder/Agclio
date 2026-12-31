use super::*;
/// Compact shot summary returned alongside voiceover synthesis so the agent can immediately
/// map narrationBeats to shots without an extra `list_shots` turn.
pub(in super::super) async fn usable_shot_summaries_core(
    state: &VideoStudioState,
    plan_id: &str,
) -> Result<(usize, Vec<Value>), EditError> {
    let mut record = required_record(state, plan_id).await?;
    hydrate_shot_cards_from_transcripts(
        &mut record.shot_cards,
        &record.transcript,
        &record.asset_transcripts,
    );
    let summaries: Vec<Value> = record
        .shot_cards
        .iter()
        .filter(|c| c.shot_kind != Some(ShotKind::Discard))
        .map(|c| {
            let mut item = json!({
                "shotId": c.shot_id,
                "assetId": c.asset_id,
                "startMs": c.start_ms,
                "endMs": c.end_ms,
            });
            item["width"] = json!(c.width);
            item["height"] = json!(c.height);
            if let Some(b) = c.subject_box {
                item["subjectBox"] = json!(b);
            }
            if let Some(b) = c.face_box { item["faceBox"] = json!(b); }
            if let Some(z) = &c.avoid_rects {
                item["avoidRects"] = json!(z);
            }
            if let Some(peak) = c.peak_ms {
                item["peakMs"] = json!(peak);
            }
            if let Some(label) = &c.contact_sheet_label {
                item["label"] = json!(label);
            }
            if let Some(name) = &c.clip_name {
                item["clipName"] = json!(name);
            }
            if let Some(summary) = &c.summary {
                item["summary"] = json!(summary);
            }
            if !c.tags.is_empty() {
                item["tags"] = json!(c.tags);
            }
            item
        })
        .collect();
    Ok((summaries.len(), summaries))
}

/// Builds a unified Audio + Script + BGM + Visual ShotCard + Timeline + Layout brief in one call
/// so the agent can plan edits in 1 turn instead of stitching together 4 separate tool calls.
pub(in super::super) async fn get_edit_brief_core(
    state: &VideoStudioState,
    plan_id: &str,
    pause_split_ms: u64,
    include_transcript: bool,
    include_timeline: bool,
) -> Result<Value, EditError> {
    let mut record = required_record(state, plan_id).await?;
    let active = record.active_plan().cloned().ok_or_else(|| {
        edit_error(
            StatusCode::INTERNAL_SERVER_ERROR,
            "Active video version missing",
        )
    })?;
    hydrate_shot_cards_from_transcripts(
        &mut record.shot_cards,
        &record.transcript,
        &record.asset_transcripts,
    );

    let has_voiceover = active
        .audio_tracks
        .iter()
        .any(|t| t.role == AudioTrackRole::Voiceover);
    let active_req = record.active_request();
    let narration_transcript = effective_transcript(&record, &active_req);
    let beats = extract_narration_beats(narration_transcript, &active.audio_tracks, pause_split_ms);
    let narration_source = if has_voiceover {
        "voiceover"
    } else if !beats.is_empty() {
        "primary_speech"
    } else {
        "none"
    };
    let narration_duration_ms = active
        .audio_tracks
        .iter()
        .find(|t| t.role == AudioTrackRole::Voiceover)
        .and_then(|t| t.src_end_ms.map(|e| e.saturating_sub(t.src_start_ms)))
        .or_else(|| beats.last().map(|b| b.end_ms))
        .unwrap_or(0);

    let assets_summary: Vec<Value> = active
        .assets
        .iter()
        .map(|a| {
            let mut item = json!({
                "assetId": a.asset_id,
                "kind": a.kind,
                "label": a.label,
                "durationMs": a.probe.duration_ms,
                "width": a.probe.width,
                "height": a.probe.height,
            });
            if record.asset_transcripts.contains_key(&a.asset_id) {
                item["hasTranscript"] = json!(true);
            }
            if let Some(profile) = &a.audio_profile {
                item["audioProfile"] = json!(profile);
            }
            item
        })
        .collect();

    let audio_assets: Vec<Value> = active
        .assets
        .iter()
        .filter(|a| a.kind == agclio_video_plan::AssetKind::Audio || a.audio_profile.is_some())
        .map(|a| {
            json!({
                "assetId": a.asset_id,
                "kind": a.kind,
                "label": a.label,
                "durationMs": a.probe.duration_ms,
                "hasTranscript": record.asset_transcripts.contains_key(&a.asset_id),
                "audioProfile": a.audio_profile,
            })
        })
        .collect();

    let usable_shots: Vec<&ShotCard> = record
        .shot_cards
        .iter()
        .filter(|c| c.shot_kind != Some(ShotKind::Discard))
        .collect();
    let discarded_count = record.shot_cards.len().saturating_sub(usable_shots.len());

    let guidance = match (beats.is_empty(), usable_shots.is_empty(), record.contact_sheets.is_empty()) {
        _ if active_req.reference_audio => "Keep the original audio clock. Compile footage by shotId, check duration and crop warnings, then use video_inspect(compositePreview=true).",
        (true, true, _) => "No narration transcript or indexed shots yet. Inspect footage with get_contact_sheets or video_inspect, then write/import a script and call video_session(action='synthesize_voiceover') to generate timed narration beats.",
        (true, false, _) => "Visual shots are indexed, but no narration audio/script is attached yet. Ask for or write a script matching these shots, then call video_session(action='synthesize_voiceover', script=...) to generate timed narrationBeats and assemble the edit.",
        (false, true, false) => "Narration beats are ready and 3x3 contact sheets exist. Inspect sheets (get_edit_brief with includeContactSheets=true or get_contact_sheets), then batch upsert_shots(shots=[...], sheet={audioDriven:true,entries:[...]}, compile=true) in one call.",
        (false, true, true) => "Narration beats are ready, but visual shots are not indexed yet. Call video_inspect(sceneOverview=true) or scan footage in Studio, then build ShotSheet entries matching each narrationBeat.",
        (false, false, _) => "Both narrationBeats and indexed shots are ready. Call video_storyboard(action='set_sheet', sheet={audioDriven:true, entries:[...]}, compile=true) to arrange and compile in one call.",
    };

    let mut payload = json!({
        "planId": record.plan_id,
        "activeVersion": record.active_version,
        "versionCount": record.versions.len(),
        "probe": {
            "fileName": active.probe.file_name,
            "durationMs": active.probe.duration_ms,
            "width": active.probe.width,
            "height": active.probe.height,
            "fps": active.probe.fps,
            "hasAudio": active.probe.has_audio,
        },
        "style": active.style,
        "aspectRatio": active.aspect_ratio,
        "shortFormPreset": active.short_form_preset,
        "captionPreset": active.caption_preset,
        "captionStyle": active.caption_style,
        "stats": active.stats,
        "assets": assets_summary,
        "narrationSource": narration_source,
        "narrationDurationMs": narration_duration_ms,
        "narrationBeatCount": beats.len(),
        "narrationBeats": beats,
        "canvasLayout": active.canvas_layout,
        "referenceAudio": active_req.reference_audio,
        "audioTracks": active.audio_tracks,
        "audioAssets": audio_assets,
        "overlayCount": active.overlays.len(),
        "pipTrackCount": active.pip_tracks.len(),
        "shotCount": usable_shots.len(),
        "discardedShotCount": discarded_count,
        "shots": usable_shots,
        "contactSheetCount": record.contact_sheets.len(),
        "hasShotSheet": record.shot_sheet.is_some(),
        "guidance": guidance,
    });

    if include_transcript && !narration_transcript.tokens.is_empty() {
        let packed = pack_transcript(narration_transcript, pause_split_ms.max(200));
        if !packed.markdown.is_empty() {
            payload["packedTranscript"] = json!(packed.markdown);
        }
    }
    if include_timeline {
        let segs: Vec<Value> = active
            .kept_segments
            .iter()
            .take(64)
            .enumerate()
            .map(|(idx, s)| {
                json!([
                    idx,
                    s.asset_id,
                    s.out_start_ms,
                    s.out_end_ms,
                    s.src_start_ms,
                    s.src_end_ms,
                    s.speed,
                    s.speed_changes.len()
                ])
            })
            .collect();
        payload["timelineFormat"] =
            json!("[idx,assetId,outStartMs,outEndMs,srcStartMs,srcEndMs,speed,speedChangeCount]");
        payload["timelineSegments"] = json!(segs);
        if active.kept_segments.len() > 64 {
            payload["timelineTruncated"] = json!(true);
        }
    }

    Ok(payload)
}
