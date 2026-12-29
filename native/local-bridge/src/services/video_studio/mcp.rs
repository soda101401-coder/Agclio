use super::mcp_schema::{tool_definitions, VIDEO_MCP_INSTRUCTIONS};
use super::*;

pub(super) fn mcp_ok(id: Value, result: Value) -> Response {
    Json(json!({ "jsonrpc": "2.0", "id": id, "result": result })).into_response()
}

fn mcp_err(id: Value, code: i64, message: impl Into<String>) -> Response {
    Json(json!({
        "jsonrpc": "2.0",
        "id": id,
        "error": { "code": code, "message": message.into() }
    }))
    .into_response()
}

pub(super) fn mcp_tool_text(id: Value, text: String, is_error: bool) -> Response {
    mcp_ok(
        id,
        json!({
            "content": [{ "type": "text", "text": text }],
            "isError": is_error,
        }),
    )
}

pub(super) fn mcp_tool_json(id: Value, payload: &Value, is_error: bool) -> Response {
    mcp_tool_text(id, serde_json::to_string(payload).unwrap_or_default(), is_error)
}

pub(super) async fn video_mcp(
    State(state): State<VideoStudioState>,
    headers: HeaderMap,
    Json(req): Json<Value>,
) -> Response {
    let id = req.get("id").cloned().unwrap_or(Value::Null);
    let method = req.get("method").and_then(Value::as_str).unwrap_or("");

    match method {
        "initialize" => {
            let protocol = negotiate_mcp_protocol_version(&req, &headers);
            mcp_ok(
                id,
                json!({
                    "protocolVersion": protocol,
                    "capabilities": { "tools": { "listChanged": false } },
                    "serverInfo": { "name": "agclio-video", "version": "1.0.0" },
                    "instructions": VIDEO_MCP_INSTRUCTIONS
                }),
            )
        }
        "notifications/initialized" => StatusCode::ACCEPTED.into_response(),
        "ping" => mcp_ok(id, json!({})),
        "tools/list" => mcp_ok(id, json!({ "tools": tool_definitions() })),
        "tools/call" => {
            let params = req.get("params").cloned().unwrap_or_else(|| json!({}));
            let tool_name = params.get("name").and_then(Value::as_str).unwrap_or("");
            let args = params.get("arguments").cloned().unwrap_or_else(|| json!({}));
            handle_mcp_tool(&state, id, tool_name, args).await
        }
        _ => mcp_err(id, -32601, format!("Method not found: {method}")),
    }
}

pub(super) async fn handle_mcp_tool(
    state: &VideoStudioState,
    id: Value,
    tool_name: &str,
    args: Value,
) -> Response {
    if tool_name == "video_trends" {
        return match trends::handle_mcp_trends(state, args).await {
            Ok(text) => mcp_tool_text(id, text, false),
            Err(err) => mcp_tool_text(id, err, true),
        };
    }
    if tool_name == "video_session" {
        let action = args.get("action").and_then(Value::as_str).unwrap_or("list");
        return match action {
            "list" => {
                let sessions = list_session_summaries(state).await;
                let plan_ids: Vec<String> = sessions.iter().map(|s| s.plan_id.clone()).collect();
                let payload = json!({ "planIds": plan_ids, "sessions": sessions });
                mcp_tool_json(id, &payload, false)
            }
            "latest" => {
                let sessions = list_session_summaries(state).await;
                match sessions.into_iter().next() {
                    Some(latest) => mcp_tool_json(id, &json!(latest), false),
                    None => mcp_tool_text(
                        id,
                        "当前没有已创建的视频剪辑会话，请先在视频剪辑页导入视频。".to_owned(),
                        true,
                    ),
                }
            }
            "list_sfx" => {
                let category = args.get("category").and_then(Value::as_str);
                mcp_tool_json(id, &sfx_catalog::list_sfx_payload(category), false)
            }
            "list_bgm" => {
                let query = args.get("query").and_then(Value::as_str);
                let tag = args.get("tag").and_then(Value::as_str);
                mcp_tool_json(id, &bgm_catalog::list_bgm_payload(state, query, tag).await, false)
            }
            "list_stickers" => {
                let category = args.get("category").and_then(Value::as_str);
                let query = args.get("query").and_then(Value::as_str);
                mcp_tool_json(id, &sticker_catalog::list_stickers_payload(category, query), false)
            }
            "search_broll" => {
                let query = args.get("query").and_then(Value::as_str);
                let category = args.get("category").and_then(Value::as_str);
                let media_type = args.get("mediaType").and_then(Value::as_str);
                let orientation = args.get("orientation").and_then(Value::as_str);
                let limit = args.get("limit").and_then(Value::as_u64).unwrap_or(8) as usize;
                mcp_tool_json(
                    id,
                    &broll_catalog::search_broll_payload(state, query, category, media_type, orientation, limit).await,
                    false,
                )
            }
            "add_asset" => {
                let plan_id = match resolve_target_plan_id(state, &args).await {
                    Ok(pid) => pid,
                    Err(err) => return mcp_tool_text(id, err, true),
                };
                let raw_asset = args.get("asset").cloned().unwrap_or_else(|| args.clone());
                let body: AddAssetBody = match serde_json::from_value(raw_asset) {
                    Ok(b) => b,
                    Err(err) => return mcp_tool_text(id, format!("Invalid asset payload: {err}"), true),
                };
                match add_asset_core(state, &plan_id, body).await {
                    Ok((snap, asset)) => mcp_tool_json(
                        id,
                        &json!({
                            "planId": snap.plan_id,
                            "activeVersion": snap.active_version,
                            "asset": asset,
                            "assetCount": snap.plan.assets.len(),
                        }),
                        false,
                    ),
                    Err((_, err)) => mcp_tool_text(id, err, true),
                }
            }
            "listen_audio" | "transcribe_media" => transcribe::handle_transcribe_media_mcp(state, id, args).await,
            "synthesize_voiceover" => {
                let plan_id = match resolve_target_plan_id(state, &args).await {
                    Ok(pid) => pid,
                    Err(err) => return mcp_tool_text(id, err, true),
                };
                let script = args.get("script").and_then(Value::as_str).unwrap_or("").trim().to_owned();
                if script.is_empty() {
                    return mcp_tool_text(id, "Missing non-empty script for synthesize_voiceover".to_owned(), true);
                }
                let speaker = args.get("speaker").and_then(Value::as_str).map(|s| s.trim().to_owned()).filter(|s| !s.is_empty());
                let speed = args.get("speed").and_then(Value::as_f64).map(|v| (v as f32).clamp(0.7, 1.5));
                let pitch = args.get("pitch").and_then(Value::as_f64).map(|v| (v as f32).clamp(-6.0, 6.0));
                let style = args.get("style").and_then(Value::as_str).map(|s| s.trim().to_owned()).filter(|s| !s.is_empty());
                let instructions = args.get("instructions").and_then(Value::as_str).map(|s| s.trim().chars().take(400).collect::<String>()).filter(|s| !s.is_empty());
                let rec = match required_record(state, &plan_id).await {
                    Ok(r) => r,
                    Err((_, err)) => return mcp_tool_text(id, err, true),
                };
                let Some(plan) = rec.active_plan().cloned() else {
                    return mcp_tool_text(id, "Active video version missing".to_owned(), true);
                };
                let receipt = match jobs::synthesize_voiceover(state, plan, script, speaker, speed, pitch, style, instructions).await {
                    Ok(r) => r,
                    Err((_, err)) => return mcp_tool_text(id, err, true),
                };
                let body = AddAssetBody {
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
            "undo" | "select_version" => {
                let plan_id = match resolve_target_plan_id(state, &args).await {
                    Ok(pid) => pid,
                    Err(err) => return mcp_tool_text(id, err, true),
                };
                let version = if action == "select_version" {
                    match args.get("version").and_then(Value::as_u64).and_then(|v| u32::try_from(v).ok()) {
                        Some(v) => Some(v),
                        None => return mcp_tool_text(id, "Missing or invalid version".to_owned(), true),
                    }
                } else {
                    None
                };
                match activate_core(state, &plan_id, version).await {
                    Ok((snap, previous)) => mcp_tool_json(
                        id,
                        &json!({
                            "planId": snap.plan_id,
                            "revertedFrom": previous,
                            "activeVersion": snap.active_version,
                            "versionCount": snap.version_count,
                            "parentVersion": snap.parent_version,
                            "stats": snap.plan.stats
                        }),
                        false,
                    ),
                    Err((_, err)) => mcp_tool_text(id, err, true),
                }
            }
            "rename" => {
                let plan_id = match resolve_target_plan_id(state, &args).await {
                    Ok(pid) => pid,
                    Err(err) => return mcp_tool_text(id, err, true),
                };
                let title = args.get("title").and_then(Value::as_str).map(str::to_owned);
                match rename_session_core(state, &plan_id, title).await {
                    Ok(summary) => mcp_tool_text(
                        id,
                        serde_json::to_string_pretty(&summary).unwrap_or_default(),
                        false,
                    ),
                    Err((_, err)) => mcp_tool_text(id, err, true),
                }
            }
            "delete" => {
                let plan_id = match args
                    .get("planId")
                    .and_then(Value::as_str)
                    .map(str::trim)
                    .filter(|s| !s.is_empty() && *s != "latest")
                {
                    Some(pid) => pid.to_owned(),
                    None => {
                        return mcp_tool_text(
                            id,
                            "Deleting a draft requires an explicit planId.".to_owned(),
                            true,
                        )
                    }
                };
                match delete_session_core(state, &plan_id).await {
                    Ok(()) => mcp_tool_text(
                        id,
                        json!({ "planId": plan_id, "deleted": true }).to_string(),
                        false,
                    ),
                    Err((_, err)) => mcp_tool_text(id, err, true),
                }
            }
            other => mcp_tool_text(id, format!("Unknown video_session action: {other}"), true),
        };
    }

    if tool_name == "video_export" {
        if args.get("action").is_some() && args.get("jobId").and_then(Value::as_str).is_none() {
            return mcp_tool_text(id, "Export status or cancellation requires jobId".to_owned(), true);
        }
        if let Some(job_id) = args.get("jobId").and_then(Value::as_str) {
            let wait_seconds = args.get("waitSeconds").and_then(Value::as_u64).unwrap_or(0);
            let result = if args.get("action").and_then(Value::as_str) == Some("cancel") {
                jobs::cancel_core(state, job_id).await
            } else if wait_seconds > 0 {
                jobs::wait_for_terminal(state, job_id, wait_seconds).await
            } else {
                jobs::get_core(state, job_id).await
            };
            return match result {
                Ok(job) => mcp_tool_text(id, serde_json::to_string(&job).unwrap_or_default(), false),
                Err((_, err)) => mcp_tool_text(id, err, true),
            };
        }
    }

    let plan_id = match resolve_target_plan_id(state, &args).await {
        Ok(pid) => pid,
        Err(err) => return mcp_tool_text(id, err, true),
    };
    let plan_id = plan_id.as_str();

    match tool_name {
        "video_inspect" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct Inspect {
                version: Option<u32>,
                start_ms: Option<u64>,
                end_ms: Option<u64>,
                max_segments: Option<usize>,
                frame_times_ms: Option<Vec<u64>>,
                #[serde(default)]
                sampling: timeline::Sampling,
                #[serde(default)]
                scene_overview: bool,
                asset_id: Option<String>,
            }
            let req = match serde_json::from_value::<Inspect>(args.clone()) {
                Ok(value) => value,
                Err(err) => return mcp_tool_text(id, format!("Invalid inspection arguments: {err}"), true),
            };
            let record = match required_record(state, plan_id).await {
                Ok(record) => record,
                Err((_, err)) => return mcp_tool_text(id, err, true),
            };
            let snap = match snapshot(&record, req.version.unwrap_or(record.active_version)) {
                Ok(snap) => snap,
                Err((_, err)) => return mcp_tool_text(id, err, true),
            };
            let page = match timeline::page(&snap.plan, req.start_ms, req.end_ms, req.max_segments) {
                Ok(page) => page,
                Err((_, err)) => return mcp_tool_text(id, err, true),
            };
            let mut summary = json!({
                "planId": snap.plan_id,
                "activeVersion": record.active_version,
                "version": snap.plan.version,
                "versionCount": snap.version_count,
                "probe": snap.plan.probe,
                "assets": snap.plan.assets,
                "audioTracks": snap.plan.audio_tracks,
                "ducking": snap.plan.ducking,
                "voiceDenoise": snap.plan.voice_denoise,
                "voiceDenoiseStrength": snap.plan.voice_denoise_strength,
                "overlays": snap.plan.overlays,
                "shortFormPreset": snap.plan.short_form_preset,
                "pipTracks": snap.plan.pip_tracks,
                "transcribedAssetIds": record.asset_transcripts.keys().cloned().collect::<Vec<_>>(),
                "request": snap.request,
                "stats": snap.plan.stats,
                "captionCount": snap.plan.captions.len(),
                "segmentCount": snap.plan.kept_segments.len(),
                "timeline": page
            });
            let visual = if req.scene_overview {
                if req.frame_times_ms.is_some() {
                    return mcp_tool_text(id, "Choose sceneOverview or explicit frameTimesMs, not both".into(), true);
                }
                let default_end = req
                    .asset_id
                    .as_deref()
                    .filter(|id| !id.is_empty() && *id != agclio_video_plan::PRIMARY_ASSET_ID)
                    .and_then(|id| snap.plan.assets.iter().find(|a| a.asset_id == id))
                    .map(|a| a.probe.duration_ms)
                    .unwrap_or(snap.plan.stats.output_duration_ms);
                let start = req.start_ms.unwrap_or(0);
                let end = req.end_ms.unwrap_or(default_end);
                Some(jobs::read_scenes(state, snap.plan, start, end, req.asset_id).await)
            } else if let Some(times) = req.frame_times_ms {
                if req.sampling == timeline::Sampling::Scene {
                    return mcp_tool_text(id, "Use sceneOverview for an automatic scene survey".into(), true);
                }
                Some(jobs::read_frames(state, snap.plan, times, req.sampling, req.asset_id).await)
            } else {
                None
            };
            if let Some(visual) = visual {
                match visual {
                    Ok(visual) => {
                        let (image, metadata) = visual.into_mcp_parts();
                        summary["visual"] = metadata;
                        mcp_ok(
                            id,
                            json!({"isError": false, "content": [{"type": "text", "text": summary.to_string()}, image]}),
                        )
                    }
                    Err((_, err)) => {
                        summary["visualError"] = Value::String(err);
                        mcp_tool_text(id, summary.to_string(), true)
                    }
                }
            } else {
                mcp_tool_text(id, summary.to_string(), false)
            }
        }
        "video_transcript" => {
            let threshold = args
                .get("silenceThresholdMs")
                .and_then(Value::as_u64)
                .unwrap_or(500);
            match load_or_get_session(state, plan_id).await {
                Ok(Some(rec)) => {
                    if let Some(asset_id) = args
                        .get("assetId")
                        .and_then(Value::as_str)
                        .map(str::trim)
                        .filter(|s| !s.is_empty() && *s != agclio_video_plan::PRIMARY_ASSET_ID)
                    {
                        let Some(asset_transcript) = rec.asset_transcripts.get(asset_id) else {
                            return mcp_tool_text(id, format!("No transcript found for assetId: {asset_id}"), true);
                        };
                        let start = args.get("startMs").and_then(Value::as_u64).unwrap_or(0);
                        let end_default = asset_transcript.tokens.iter().map(|t| t.end_ms).max().unwrap_or(0);
                        let end = args.get("endMs").and_then(Value::as_u64).unwrap_or(end_default);
                        let filtered = Transcript {
                            language: asset_transcript.language.clone(),
                            tokens: asset_transcript
                                .tokens
                                .iter()
                                .filter(|t| start < end && t.end_ms > start && t.start_ms < end)
                                .cloned()
                                .collect(),
                        };
                        let packed = pack_transcript(&filtered, threshold);
                        return mcp_tool_text(
                            id,
                            format!("Plan {} · asset {} · {}–{}ms\n{}", rec.plan_id, asset_id, start, end, packed.markdown),
                            false,
                        );
                    }
                    let version = args
                        .get("version")
                        .and_then(Value::as_u64)
                        .and_then(|v| u32::try_from(v).ok())
                        .unwrap_or(rec.active_version);
                    let Some(plan) = rec.plan(version) else {
                        return mcp_tool_text(id, "Version not found".into(), true);
                    };
                    if args.get("captionSheet").and_then(Value::as_bool) == Some(true) {
                        let rows: Vec<_> = plan
                            .captions
                            .iter()
                            .map(|c| json!([c.index, c.out_start_ms, c.out_end_ms, c.text]))
                            .collect();
                        return mcp_tool_json(
                            id,
                            &json!({"planId": plan.plan_id, "version": version, "captions": rows}),
                            false,
                        );
                    }
                    let start = args.get("startMs").and_then(Value::as_u64).unwrap_or(0);
                    let end = args.get("endMs").and_then(Value::as_u64).unwrap_or(plan.probe.duration_ms);
                    if start > end || end > plan.probe.duration_ms {
                        return mcp_tool_text(id, "Invalid source transcript range".into(), true);
                    }
                    let active_transcript = Transcript {
                        language: rec.transcript.language.clone(),
                        tokens: plan
                            .tokens
                            .iter()
                            .filter(|t| start < end && t.end_ms > start && t.start_ms < end)
                            .cloned()
                            .collect(),
                    };
                    let packed = pack_transcript(&active_transcript, threshold);
                    mcp_tool_text(
                        id,
                        format!("Plan {} v{} · source {}–{}ms\n{}", plan.plan_id, version, start, end, packed.markdown),
                        false,
                    )
                }
                Ok(None) => mcp_tool_text(id, format!("Session not found: {plan_id}"), true),
                Err(err) => mcp_tool_text(id, err, true),
            }
        }
        "video_plan" => {
            let patch: EditPatch = match serde_json::from_value(args.clone()) {
                Ok(p) => p,
                Err(err) => return mcp_tool_text(id, format!("Invalid EditPatch arguments: {err}"), true),
            };
            let mut patches = vec![patch];
            if let Some(raw) = args.get("patches") {
                match serde_json::from_value::<Vec<EditPatch>>(raw.clone()) {
                    Ok(additional) => patches.extend(additional),
                    Err(err) => return mcp_tool_text(id, format!("Invalid batch patches: {err}"), true),
                }
            }
            match apply_patches_core(state, plan_id, patches).await {
                Ok((snap, prev_plan)) => {
                    let plan = snap.plan;
                    let diff = compute_plan_diff(prev_plan.as_ref(), &plan);
                    let summary = json!({
                        "planId": plan.plan_id,
                        "version": plan.version,
                        "style": plan.style,
                        "aspectRatio": plan.aspect_ratio,
                        "captionPreset": plan.caption_preset,
                        "captionFontId": plan.caption_font_id,
                        "applyFontToTitles": plan.apply_font_to_titles,
                        "captionStyle": plan.caption_style,
                        "stats": plan.stats,
                        "captionCount": plan.captions.len(),
                        "shortFormPreset": plan.short_form_preset,
                        "assetCount": plan.assets.len(),
                        "audioTrackCount": plan.audio_tracks.len(),
                        "overlayCount": plan.overlays.len(),
                        "pipTrackCount": plan.pip_tracks.len(),
                        "diff": diff,
                    });
                    mcp_tool_json(id, &summary, false)
                }
                Err((_, err)) => mcp_tool_text(id, err, true),
            }
        }
        "video_storyboard" => handle_storyboard_tool(state, id, plan_id, args).await,
        "video_export" => {
            let body = match serde_json::from_value::<ExportBody>(args) {
                Ok(body) => body,
                Err(err) => return mcp_tool_text(id, format!("Invalid export arguments: {err}"), true),
            };
            let wait_seconds = body.wait_seconds.unwrap_or(0);
            match jobs::enqueue(state, plan_id, body).await {
                Ok(job) => {
                    let final_job = if wait_seconds > 0 {
                        jobs::wait_for_terminal(state, &job.job_id, wait_seconds)
                            .await
                            .unwrap_or(job)
                    } else {
                        job
                    };
                    mcp_tool_text(id, jobs::queued_response(&final_job).to_string(), false)
                }
                Err((_, err)) => mcp_tool_text(id, err, true),
            }
        }
        _ => mcp_tool_text(id, format!("Unknown video tool: {tool_name}"), true),
    }
}

async fn compile_and_respond(
    state: &VideoStudioState,
    id: Value,
    plan_id: &str,
    entry_count: Option<usize>,
) -> Response {
    match storyboard::compile_sheet_core(state, plan_id).await {
        Ok((compiled, prev)) => {
            let diff = compute_plan_diff(prev.as_ref(), &compiled.plan);
            let mut payload = json!({
                "planId": compiled.plan.plan_id,
                "activeVersion": compiled.plan.version,
                "version": compiled.plan.version,
                "shortFormPreset": compiled.plan.short_form_preset,
                "stats": compiled.plan.stats,
                "diff": diff,
            });
            if let Some(count) = entry_count {
                payload["entryCount"] = json!(count);
            }
            mcp_tool_json(id, &payload, false)
        }
        Err((_, err)) => mcp_tool_text(id, err, true),
    }
}

async fn handle_storyboard_tool(
    state: &VideoStudioState,
    id: Value,
    plan_id: &str,
    args: Value,
) -> Response {
    let action = args.get("action").and_then(Value::as_str).unwrap_or("");
    match action {
        "get_edit_brief" => {
            let pause_split_ms = args.get("pauseSplitMs").and_then(Value::as_u64).unwrap_or(450);
            let include_transcript = args.get("includeTranscript").and_then(Value::as_bool).unwrap_or(true);
            let include_timeline = args.get("includeTimeline").and_then(Value::as_bool).unwrap_or(true);
            let include_sheets = args.get("includeContactSheets").and_then(Value::as_bool).unwrap_or(false);
            let max_sheets = args.get("maxSheets").and_then(Value::as_u64).map(|n| n as usize).unwrap_or(4);
            let asset_id = args.get("assetId").and_then(Value::as_str);

            match storyboard::get_edit_brief_core(state, plan_id, pause_split_ms, include_transcript, include_timeline).await {
                Ok(mut brief) => {
                    if include_sheets {
                        if let Ok((sheets, total, _)) =
                            storyboard::list_contact_sheets_core(state, plan_id, asset_id, Some(max_sheets)).await
                        {
                            if !sheets.is_empty() {
                                let manifest: Vec<Value> = sheets
                                    .iter()
                                    .map(|s| {
                                        json!({
                                            "sheetId": s.sheet_id,
                                            "assetId": s.asset_id,
                                            "samplingMode": s.sampling_mode,
                                            "grid": format!("{}x{}", s.cols, s.rows),
                                            "cells": s.cells,
                                        })
                                    })
                                    .collect();
                                brief["returnedContactSheetCount"] = json!(sheets.len());
                                brief["totalContactSheetCount"] = json!(total);
                                brief["contactSheets"] = json!(manifest);
                                let mut content: Vec<Value> = vec![json!({
                                    "type": "text",
                                    "text": serde_json::to_string(&brief).unwrap_or_default()
                                })];
                                for sheet in sheets {
                                    if !sheet.jpeg_base64.is_empty() {
                                        content.push(json!({
                                            "type": "image",
                                            "data": sheet.jpeg_base64,
                                            "mimeType": sheet.mime_type,
                                        }));
                                    }
                                }
                                return mcp_ok(id, json!({ "isError": false, "content": content }));
                            }
                        }
                    }
                    mcp_tool_json(id, &brief, false)
                }
                Err((_, err)) => mcp_tool_text(id, err, true),
            }
        }
        "upsert_shots" => {
            let shots: Vec<ShotCard> = match args.get("shots").cloned() {
                Some(v) => match serde_json::from_value(v) {
                    Ok(s) => s,
                    Err(err) => return mcp_tool_text(id, format!("Invalid shots payload: {err}"), true),
                },
                None => return mcp_tool_text(id, "Missing shots array".to_owned(), true),
            };
            let replace_all = args.get("replaceAll").and_then(Value::as_bool).unwrap_or(false);
            let optional_sheet: Option<ShotSheet> = match args.get("sheet").cloned() {
                Some(raw) if !raw.is_null() => match serde_json::from_value(raw) {
                    Ok(s) => Some(s),
                    Err(err) => return mcp_tool_text(id, format!("Invalid batched shot sheet: {err}"), true),
                },
                _ => None,
            };
            let compile = args.get("compile").and_then(Value::as_bool).unwrap_or(false);
            match storyboard::upsert_shots_core(state, plan_id, shots, replace_all).await {
                Ok((snap, count)) => {
                    let mut payload = json!({
                        "planId": snap.plan_id,
                        "activeVersion": snap.active_version,
                        "shotCount": count,
                    });
                    if let Some(sheet) = optional_sheet {
                        match storyboard::set_sheet_core(state, plan_id, sheet).await {
                            Ok((_, saved)) => {
                                payload["entryCount"] = json!(saved.entries.len());
                                if !compile {
                                    payload["shotSheet"] = json!(saved);
                                }
                            }
                            Err((_, err)) => return mcp_tool_text(id, err, true),
                        }
                    }
                    if compile {
                        match storyboard::compile_sheet_core(state, plan_id).await {
                            Ok((compiled, prev)) => {
                                let diff = compute_plan_diff(prev.as_ref(), &compiled.plan);
                                payload["activeVersion"] = json!(compiled.plan.version);
                                payload["version"] = json!(compiled.plan.version);
                                payload["shortFormPreset"] = json!(compiled.plan.short_form_preset);
                                payload["stats"] = json!(compiled.plan.stats);
                                payload["diff"] = json!(diff);
                            }
                            Err((_, err)) => return mcp_tool_text(id, err, true),
                        }
                    }
                    mcp_tool_json(id, &payload, false)
                }
                Err((_, err)) => mcp_tool_text(id, err, true),
            }
        }
        "save_contact_sheets" => {
            let sheets: Vec<agclio_video_plan::ContactSheetArtifact> = match args.get("contactSheets").cloned() {
                Some(v) => match serde_json::from_value(v) {
                    Ok(s) => s,
                    Err(err) => return mcp_tool_text(id, format!("Invalid contactSheets payload: {err}"), true),
                },
                None => return mcp_tool_text(id, "Missing contactSheets array".to_owned(), true),
            };
            let replace_all = args.get("replaceAll").and_then(Value::as_bool).unwrap_or(false);
            match storyboard::save_contact_sheets_core(state, plan_id, sheets, replace_all).await {
                Ok((snap, count)) => mcp_tool_json(
                    id,
                    &json!({ "planId": snap.plan_id, "activeVersion": snap.active_version, "contactSheetCount": count }),
                    false,
                ),
                Err((_, err)) => mcp_tool_text(id, err, true),
            }
        }
        "get_contact_sheets" => {
            let asset_id = args.get("assetId").and_then(Value::as_str);
            let max_sheets = args
                .get("maxSheets")
                .and_then(Value::as_u64)
                .map(|n| n as usize)
                .unwrap_or(4);
            match storyboard::list_contact_sheets_core(state, plan_id, asset_id, Some(max_sheets)).await {
                Ok((sheets, total, shot_count)) => {
                    if sheets.is_empty() {
                        return mcp_tool_json(
                            id,
                            &json!({
                                "planId": plan_id,
                                "totalSheetCount": total,
                                "returnedSheetCount": 0,
                                "shotCount": shot_count,
                                "hint": "No 3x3 contact sheets indexed yet. Ask the user to run footage scanning in Studio or fall back to video_inspect(sceneOverview=true)."
                            }),
                            false,
                        );
                    }
                    let manifest: Vec<Value> = sheets
                        .iter()
                        .map(|s| {
                            json!({
                                "sheetId": s.sheet_id,
                                "assetId": s.asset_id,
                                "samplingMode": s.sampling_mode,
                                "grid": format!("{}x{}", s.cols, s.rows),
                                "width": s.width,
                                "height": s.height,
                                "cells": s.cells,
                            })
                        })
                        .collect();
                    let summary = serde_json::to_string(&json!({
                        "planId": plan_id,
                        "totalSheetCount": total,
                        "returnedSheetCount": sheets.len(),
                        "shotCount": shot_count,
                        "sheets": manifest,
                    }))
                    .unwrap_or_default();
                    let mut content: Vec<Value> = vec![json!({"type": "text", "text": summary})];
                    for sheet in sheets {
                        content.push(json!({
                            "type": "image",
                            "data": sheet.jpeg_base64,
                            "mimeType": sheet.mime_type,
                        }));
                    }
                    mcp_ok(id, json!({ "isError": false, "content": content }))
                }
                Err((_, err)) => mcp_tool_text(id, err, true),
            }
        }
        "list_shots" => {
            let asset_id = args.get("assetId").and_then(Value::as_str);
            let tag = args.get("tag").and_then(Value::as_str);
            let include_discarded = args.get("includeDiscarded").and_then(Value::as_bool).unwrap_or(false);
            match storyboard::list_shots_core(state, plan_id, asset_id, tag, include_discarded).await {
                Ok(shots) => mcp_tool_json(
                    id,
                    &json!({ "planId": plan_id, "count": shots.len(), "shots": shots }),
                    false,
                ),
                Err((_, err)) => mcp_tool_text(id, err, true),
            }
        }
        "set_sheet" => {
            let compile = args.get("compile").and_then(Value::as_bool).unwrap_or(false);
            let raw = args.get("sheet").cloned().unwrap_or_else(|| args.clone());
            let sheet: ShotSheet = match serde_json::from_value(raw) {
                Ok(s) => s,
                Err(err) => return mcp_tool_text(id, format!("Invalid shot sheet: {err}"), true),
            };
            match storyboard::set_sheet_core(state, plan_id, sheet).await {
                Ok((snap, saved)) => {
                    if compile {
                        return compile_and_respond(state, id, plan_id, Some(saved.entries.len())).await;
                    }
                    mcp_tool_json(
                        id,
                        &json!({
                            "planId": snap.plan_id,
                            "activeVersion": snap.active_version,
                            "entryCount": saved.entries.len(),
                            "shotSheet": saved,
                        }),
                        false,
                    )
                }
                Err((_, err)) => mcp_tool_text(id, err, true),
            }
        }
        "get_sheet" => match required_record(state, plan_id).await {
            Ok(rec) => mcp_tool_json(
                id,
                &json!({
                    "planId": rec.plan_id,
                    "activeVersion": rec.active_version,
                    "shotSheet": rec.shot_sheet,
                }),
                false,
            ),
            Err((_, err)) => mcp_tool_text(id, err, true),
        },
        "update_entry" => {
            let compile = args.get("compile").and_then(Value::as_bool).unwrap_or(false);
            let raw = args.get("entry").cloned().unwrap_or_else(|| args.clone());
            let entry: agclio_video_plan::ShotSheetEntry = match serde_json::from_value(raw) {
                Ok(e) => e,
                Err(err) => return mcp_tool_text(id, format!("Invalid shot sheet entry: {err}"), true),
            };
            match storyboard::update_sheet_entry_core(state, plan_id, entry).await {
                Ok((snap, saved)) => {
                    if compile {
                        return compile_and_respond(state, id, plan_id, Some(saved.entries.len())).await;
                    }
                    mcp_tool_json(
                        id,
                        &json!({
                            "planId": snap.plan_id,
                            "activeVersion": snap.active_version,
                            "entryCount": saved.entries.len(),
                            "shotSheet": saved,
                        }),
                        false,
                    )
                }
                Err((_, err)) => mcp_tool_text(id, err, true),
            }
        }
        "compile_sheet" => compile_and_respond(state, id, plan_id, None).await,
        "compute_reframe" => {
            let req: storyboard::ComputeReframeArgs = match serde_json::from_value(args.clone()) {
                Ok(r) => r,
                Err(err) => return mcp_tool_text(id, format!("Invalid reframe arguments: {err}"), true),
            };
            match storyboard::compute_reframe_core(state, plan_id, req).await {
                Ok((reframe, applied)) => mcp_tool_json(
                    id,
                    &json!({
                        "planId": plan_id,
                        "reframe": reframe,
                        "appliedVersion": applied.map(|s| s.plan.version),
                    }),
                    false,
                ),
                Err((_, err)) => mcp_tool_text(id, err, true),
            }
        }
        other => mcp_tool_text(id, format!("Unknown video_storyboard action: {other}"), true),
    }
}
