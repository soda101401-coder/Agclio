use super::mcp::{mcp_tool_json, mcp_tool_text};
use super::*;

pub(super) async fn synthesize(state: &VideoStudioState, id: Value, args: Value) -> mcp::McpReply {
    let plan_id = match resolve_target_plan_id(state, &args).await {
        Ok(pid) => pid,
        Err(err) => return mcp_tool_text(id, err, true),
    };
    let mut script = args
        .get("script")
        .and_then(Value::as_str)
        .unwrap_or("")
        .trim()
        .to_owned();
    let align = args
        .get("alignToCaptions")
        .and_then(Value::as_bool)
        .unwrap_or(false);
    if !align && script.is_empty() {
        return mcp_tool_text(
            id,
            "Missing non-empty script for synthesize_voiceover".to_owned(),
            true,
        );
    }
    let speaker = args
        .get("speaker")
        .and_then(Value::as_str)
        .map(|s| s.trim().to_owned())
        .filter(|s| !s.is_empty());
    let speed = args
        .get("speed")
        .and_then(Value::as_f64)
        .map(|v| (v as f32).clamp(0.7, 1.5));
    let pitch = args
        .get("pitch")
        .and_then(Value::as_f64)
        .map(|v| (v as f32).clamp(-6.0, 6.0));
    let style = args
        .get("style")
        .and_then(Value::as_str)
        .map(|s| s.trim().to_owned())
        .filter(|s| !s.is_empty());
    let instructions = args
        .get("instructions")
        .and_then(Value::as_str)
        .map(|s| s.trim().chars().take(400).collect::<String>())
        .filter(|s| !s.is_empty());
    let rec = match required_record(state, &plan_id).await {
        Ok(r) => r,
        Err((_, err)) => return mcp_tool_text(id, err, true),
    };
    let Some(plan) = rec.active_plan().cloned() else {
        return mcp_tool_text(id, "Active video version missing".to_owned(), true);
    };
    let dub_version = align.then_some(plan.version);
    if align {
        let req = rec.active_request();
        let lines: Option<Vec<_>> = plan
            .captions
            .iter()
            .map(|cue| {
                req.caption_translations
                    .get(&cue.index)
                    .map(|t| t.trim())
                    .filter(|t| !t.is_empty())
            })
            .collect();
        let Some(lines) = lines.filter(|l| !l.is_empty()) else {
            return mcp_tool_text(
                id,
                "Translate every numbered cue before aligning dubbing.".into(),
                true,
            );
        };
        script = lines.join("\n");
    }
    let receipt = match jobs::synthesize_voiceover(
        state,
        plan,
        script,
        speaker,
        speed,
        pitch,
        style,
        instructions,
        align,
    )
    .await
    {
        Ok(r) => r,
        Err((_, err)) => return mcp_tool_text(id, err, true),
    };
    let body = AddAssetBody {
        dub_version,
        asset_id: None,
        kind: AssetKind::Audio,
        probe: receipt.probe,
        label: receipt.label.or_else(|| Some("AI 配音".to_owned())),
        transcript: Some(receipt.transcript.clone()),
        use_as_voiceover: true,
        audio_profile: receipt.audio_profile.clone(),
    };
    match add_asset_core(state, &plan_id, body).await {
        Ok((snap, asset)) => {
            let beats = agclio_video_plan::extract_narration_beats(
                &receipt.transcript,
                &snap.plan.audio_tracks,
                450,
            );
            let (usable_shot_count, usable_shots) =
                storyboard::usable_shot_summaries_core(state, &plan_id)
                    .await
                    .unwrap_or((0, Vec::new()));
            mcp_tool_json(
                id,
                &json!({
                    "planId": snap.plan_id,
                    "activeVersion": snap.active_version,
                    "asset": asset,
                    "durationMs": asset.probe.duration_ms,
                    "narrationBeatCount": beats.len(),
                    "narrationBeats": beats,
                    "usableShotCount": usable_shot_count,
                    "usableShots": usable_shots,
                }),
                false,
            )
        }
        Err((_, err)) => mcp_tool_text(id, err, true),
    }
}
