use super::*;

pub(in super::super) fn has_words(t: &Transcript) -> bool {
    t.tokens
        .iter()
        .any(|w| w.kind != agclio_video_plan::TokenKind::Silence && !w.text.trim().is_empty())
}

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
            if let Some(b) = c.face_box {
                item["faceBox"] = json!(b);
            }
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
#[cfg(test)]
pub(in super::super) async fn get_edit_brief_core(
    state: &VideoStudioState,
    plan_id: &str,
    pause_split_ms: u64,
    include_transcript: bool,
    include_timeline: bool,
) -> Result<Value, EditError> {
    let mut record = required_record(state, plan_id).await?;
    let req = record.active_request();
    summarize(
        &mut record,
        &req,
        pause_split_ms,
        include_transcript,
        include_timeline,
    )
}

pub(in super::super) fn summarize(
    record: &mut SessionRecord,
    active_req: &EditRequest,
    pause_split_ms: u64,
    include_transcript: bool,
    include_timeline: bool,
) -> Result<Value, EditError> {
    use agclio_video_plan::model::{AssetRole, ScriptSource};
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

    let voice = active
        .audio_tracks
        .iter()
        .find(|t| t.role == AudioTrackRole::Voiceover && t.volume > 0.01);
    let narration_id = voice.map_or(PRIMARY_ASSET_ID, |t| t.asset_id.as_str());
    let suppressed = voice.is_none()
        && !active_req.reference_audio
        && (matches!(
            active_req.script_source,
            ScriptSource::UserText | ScriptSource::Visual | ScriptSource::Voiceover
        ) || active_req.asset_roles.get(PRIMARY_ASSET_ID) == Some(&AssetRole::Visual));
    let empty = Transcript::default();
    let narration_transcript = if suppressed {
        &empty
    } else if voice.is_some() {
        record.asset_transcripts.get(narration_id).unwrap_or(&empty)
    } else {
        &record.transcript
    };
    let beats = extract_narration_beats(narration_transcript, &active.audio_tracks, pause_split_ms);
    let narration_source = if voice.is_some() {
        "voiceover"
    } else if !beats.is_empty() {
        "primary_speech"
    } else {
        "none"
    };
    let narration_duration_ms = voice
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
            let transcript = if a.asset_id == PRIMARY_ASSET_ID {
                Some(&record.transcript)
            } else {
                record.asset_transcripts.get(&a.asset_id)
            };
            let ready = transcript.is_some_and(has_words);
            let role = active_req
                .asset_roles
                .get(&a.asset_id)
                .copied()
                .unwrap_or(AssetRole::Auto);
            item["role"] = json!(role);
            item["hasAudio"] = json!(a.probe.has_audio);
            item["hasTranscript"] = json!(ready);
            item["transcriptStatus"] = json!(if ready {
                "ready"
            } else if !a.probe.has_audio {
                "no_audio"
            } else if transcript.is_some_and(|t| !t.tokens.is_empty()) {
                "timing_only"
            } else {
                "missing"
            });
            if include_transcript
                && ready
                && (suppressed || a.asset_id != narration_id)
                && matches!(
                    role,
                    AssetRole::Speech | AssetRole::Reference | AssetRole::Voiceover
                )
            {
                if let Some(t) = transcript {
                    item["packedTranscript"] =
                        json!(pack_transcript(t, pause_split_ms.max(200)).markdown);
                }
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
                "hasTranscript": if a.asset_id == PRIMARY_ASSET_ID { has_words(&record.transcript) } else { record.asset_transcripts.get(&a.asset_id).is_some_and(has_words) },
                "audioProfile": a.audio_profile,
            })
        })
        .collect();

    for card in &mut record.shot_cards {
        if !include_transcript
            || active_req.asset_roles.get(&card.asset_id) == Some(&AssetRole::Visual)
        {
            card.transcript_snippet = None;
        }
    }
    let usable_shots: Vec<&ShotCard> = record
        .shot_cards
        .iter()
        .filter(|c| c.shot_kind != Some(ShotKind::Discard))
        .collect();
    let discarded_count = record.shot_cards.len().saturating_sub(usable_shots.len());

    let guidance = if suppressed {
        "Use the supplied script or visual story. Match shots by action and framing. Use an attached voiceover for exact speech timing."
    } else if !beats.is_empty() {
        "Read timed narration first. Identify visual needs per beat, inspect the corresponding images, then batch compile by shotId. Preserve the audio clock for referenceAudio."
    } else if active
        .assets
        .iter()
        .any(|a| a.asset_id == narration_id && a.probe.has_audio)
    {
        "Check the intended speech source. For needed speech without words, run video_session transcribe_media for that asset. Use visuals directly for music or ambience."
    } else {
        "Use supplied text or inspect visual action and plan the story. Add narration only when requested."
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
        "scriptSource": active_req.script_source,
        "assetRoles": active_req.asset_roles,
        "narrationAssetId": (!suppressed).then_some(narration_id),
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
