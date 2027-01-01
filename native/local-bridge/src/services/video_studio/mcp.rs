mod inspect;
mod brief;
mod inband;
pub(crate) use inband::acp_mcp_message;

tokio::task_local! { static CALL_START: std::time::Instant; }

fn framing_qa(plan:&EditPlan, request:&EditRequest)->Value {
    let mut report = agclio_video_plan::framing::qa::report(plan,request,0,plan.stats.output_duration_ms,32,None);
    if let Some(next)=plan.kept_segments.get(32){ report["nextStartMs"]=json!(next.out_start_ms); }
    report
}
use super::mcp_schema::{tool_definitions, VIDEO_MCP_INSTRUCTIONS};
use super::*;
pub(super) struct McpReply { id:Value, result:Value }
impl IntoResponse for McpReply {
    fn into_response(self)->Response {
        Json(json!({"jsonrpc":"2.0","id":self.id,"result":self.result})).into_response()
    }
}

pub(super) fn mcp_ok(id: Value, mut result: Value) -> McpReply {
    if let Ok(ms) = CALL_START.try_with(|start| start.elapsed().as_millis()) {
        result["_meta"]["agclio/toolElapsedMs"] = json!(ms);
    }
    McpReply { id, result }
}
fn mcp_err(id: Value, code: i64, message: impl Into<String>) -> Response {
    Json(json!({
        "jsonrpc": "2.0",
        "id": id,
        "error": { "code": code, "message": message.into() }
    }))
    .into_response()
}
pub(super) fn mcp_tool_text(id: Value, text: String, is_error: bool) -> McpReply {
    mcp_ok(
        id,
        json!({
            "content": [{ "type": "text", "text": text }],
            "isError": is_error,
        }),
    )
}

pub(super) fn mcp_tool_json(id: Value, payload: &Value, is_error: bool) -> McpReply {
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
            ).into_response()
        }
        "notifications/initialized" => StatusCode::ACCEPTED.into_response(),
        "ping" => mcp_ok(id, json!({})).into_response(),
        "tools/list" => mcp_ok(id, json!({ "tools": tool_definitions() })).into_response(),
        "tools/call" => {
            let params = req.get("params").cloned().unwrap_or_else(|| json!({}));
            let tool_name = params.get("name").and_then(Value::as_str).unwrap_or("");
            let args = params.get("arguments").cloned().unwrap_or_else(|| json!({}));
            CALL_START.scope(std::time::Instant::now(), dispatch_tool(&state, id, tool_name, args)).await.into_response()
        }
        _ => mcp_err(id, -32601, format!("Method not found: {method}")),
    }
}

fn classify_mcp_activity(tool_name: &str, args: &Value) -> Option<&'static str> {
    match tool_name {
        "media_listen" => Some("transcribing"),
        "video_session" => match args.get("action").and_then(Value::as_str).unwrap_or("list") {
            "listen_audio" | "transcribe_media" => Some("transcribing"),
            "synthesize_voiceover" => Some("voiceover"),
            "add_asset" | "undo" | "redo" | "select_version" => Some("planning"),
            _ => None,
        },
        "video_inspect" => {
            let composite = args.get("compositePreview").and_then(Value::as_bool) == Some(true)
                || matches!(
                    args.get("sampling").and_then(Value::as_str),
                    Some("composition" | "guided")
                );
            Some(if composite { "reviewing" } else { "inspecting" })
        }
        "video_plan" => Some("planning"),
        "video_export" => {
            if args.get("action").and_then(Value::as_str) == Some("cancel") {
                None
            } else {
                Some("exporting")
            }
        }
        "video_storyboard" => match args.get("action").and_then(Value::as_str).unwrap_or("") {
            "get_edit_brief" => Some("inspecting"),
            "apply_recipe" | "save_recipe" => Some("template"),
            "upsert_shots" | "set_sheet" | "compile_sheet" => Some("planning"),
            _ => None,
        },
        _ => None,
    }
}

#[cfg(test)]
pub(super) async fn handle_mcp_tool(state:&VideoStudioState,id:Value,tool_name:&str,args:Value)->Response {
    dispatch_tool(state,id,tool_name,args).await.into_response()
}

async fn dispatch_tool(
    state: &VideoStudioState,
    id: Value,
    tool_name: &str,
    args: Value,
) -> McpReply {
    let activity_phase = classify_mcp_activity(tool_name, &args);
    let activity_plan_id = if activity_phase.is_some() {
        resolve_target_plan_id(state, &args).await.ok()
    } else {
        None
    };
    let activity = activity_plan_id.as_deref().zip(activity_phase)
        .map(|(plan_id, phase)| activity::VideoActivities::begin(state, plan_id, phase));
    let response = handle_mcp_tool_inner(state, id, tool_name, args).await;
    if let (Some(plan_id), Some(lease)) = (activity_plan_id.as_deref(), activity) {
        let (version, output_duration_ms) = match load_or_get_session(state, plan_id).await {
            Ok(Some(rec)) => {
                let dur = rec.plan(rec.active_version).map(|p| p.stats.output_duration_ms);
                (Some(rec.active_version), dur)
            }
            _ => (None, None),
        };
        lease.finish(version, output_duration_ms);
    }
    response
}

async fn handle_mcp_tool_inner(
    state: &VideoStudioState,
    id: Value,
    tool_name: &str,
    args: Value,
) -> McpReply {
    if tool_name == "media_listen" { return transcribe::handle_media_listen(state,id,args).await; }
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
                let listing=match list_session_summaries(state).await {
                    Ok(listing)=>listing,Err(error)=>return mcp_tool_text(id,error,true),
                };
                let plan_ids:Vec<String>=listing.sessions.iter().map(|s|s.plan_id.clone()).collect();
                let payload=json!({"planIds":plan_ids,"sessions":listing.sessions,"importErrors":listing.import_errors});
                mcp_tool_json(id, &payload, false)
            }
            "latest" => {
                let listing=match list_session_summaries(state).await {
                    Ok(listing)=>listing,Err(error)=>return mcp_tool_text(id,error,true),
                };
                if listing.sessions.is_empty() && !listing.import_errors.is_empty() {
                    return mcp_tool_json(id,&json!({"importErrors":listing.import_errors}),true);
                }
                match listing.sessions.into_iter().next() {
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
                let payload = broll_catalog::search_broll_payload(state, query, category, media_type, orientation, limit).await;
                mcp_tool_json(id, &payload, payload.get("error").is_some())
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
            "synthesize_voiceover" => dubbing::synthesize(state, id, args).await,
            "undo" | "redo" | "select_version" => {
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
                let expected = match args.get("expectedVersion") {
                    Some(v) => match v.as_u64().and_then(|n|u32::try_from(n).ok()) {
                        Some(n)=>Some(n),
                        None=>return mcp_tool_text(id,"Invalid expectedVersion".into(),true),
                    },
                    None=>None,
                };
                let op = if action=="redo" { Move::Redo } else { version.map_or(Move::Undo,Move::Select) };
                match navigate(state, &plan_id, op, expected).await {
                    Ok((snap, previous)) => mcp_tool_json(
                        id,
                        &json!({
                            "planId": snap.plan_id,
                            "revertedFrom": previous,
                            "activeVersion": snap.active_version,
                            "versionCount": snap.version_count,
                            "parentVersion": snap.parent_version,
                            "redoVersion": snap.redo_version,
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
        "video_inspect" => inspect::read(state,id,plan_id,args).await,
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
                        return mcp_tool_json(id, &layout_edits::caption_sheet(plan), false);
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
                    let diagnostics = if plan.version >= 3 {
                        required_record(state, plan_id)
                            .await
                            .ok()
                            .map(|rec| task_diagnostics::summarize_session_diagnostics(&rec))
                            .filter(|d| d.get("loopWarning").is_some())
                    } else {
                        None
                    };
                    let mut summary = json!({
                        "planId": plan.plan_id,
                        "version": plan.version,
                        "parentVersion": snap.parent_version,
                        "redoVersion": snap.redo_version,
                        "framingQa": framing_qa(&plan,&snap.request),
                        "style": plan.style,
                        "aspectRatio": plan.aspect_ratio,
                        "canvasLayout": plan.canvas_layout,
                        "referenceAudio": snap.request.reference_audio,
                        "scriptSource": snap.request.script_source,
                        "assetRoles": snap.request.asset_roles,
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
                    if let Some(diag) = diagnostics {
                        summary["diagnostics"] = diag;
                    }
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
    context: EditPatch,
) -> McpReply {
    match storyboard::compile_with_context(state, plan_id, context).await {
        Ok((compiled, prev)) => {
            let diff = compute_plan_diff(prev.as_ref(), &compiled.plan);
            let mut payload = json!({
                "planId": compiled.plan.plan_id,
                "activeVersion": compiled.plan.version,
                "version": compiled.plan.version,
                "shortFormPreset": compiled.plan.short_form_preset,
                "stats": compiled.plan.stats,
                "scriptSource": compiled.request.script_source,
                "assetRoles": compiled.request.asset_roles,
                "parentVersion":compiled.parent_version,
                "framingQa":framing_qa(&compiled.plan,&compiled.request),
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
) -> McpReply {
    let action = args.get("action").and_then(Value::as_str).unwrap_or("");
    let context = match brief::context(&args) {
        Ok(value) => value,
        Err(message) => return mcp_tool_text(id, message, true),
    };
    match action {
        "get_edit_brief" => brief::read(state, id, plan_id, &args, context).await,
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
                        match storyboard::compile_with_context(state, plan_id, context).await {
                            Ok((compiled, prev)) => {
                                let diff = compute_plan_diff(prev.as_ref(), &compiled.plan);
                                payload["activeVersion"] = json!(compiled.plan.version);
                                payload["version"] = json!(compiled.plan.version);
                                payload["shortFormPreset"] = json!(compiled.plan.short_form_preset);
                                payload["stats"] = json!(compiled.plan.stats);
                                payload["scriptSource"] = json!(compiled.request.script_source);
                                payload["assetRoles"] = json!(compiled.request.asset_roles);
                                payload["parentVersion"]=json!(compiled.parent_version);
                                payload["framingQa"]=framing_qa(&compiled.plan,&compiled.request);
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
                        return compile_and_respond(state, id, plan_id, Some(saved.entries.len()), context).await;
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
                        return compile_and_respond(state, id, plan_id, Some(saved.entries.len()), context).await;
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
        "compile_sheet" => compile_and_respond(state, id, plan_id, None, context).await,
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
        "save_recipe" => {
            let Some(raw) = args.get("recipe").cloned() else {
                return mcp_tool_text(id, "save_recipe requires a recipe object".into(), true);
            };
            let mut recipe: workflow_recipes::WorkflowRecipe = match serde_json::from_value(raw) {
                Ok(r) => r,
                Err(e) => return mcp_tool_text(id, format!("Invalid recipe: {e}"), true),
            };
            let from_version = args.get("fromVersion").and_then(Value::as_u64).map(|v| v as u32);
            let from_current = args.get("fromCurrentPlan").and_then(Value::as_bool).unwrap_or(false);
            if from_version.is_some() || from_current {
                let rec = match required_record(state, plan_id).await {
                    Ok(r) => r,
                    Err((_, e)) => return mcp_tool_text(id, e, true),
                };
                let target_ver = from_version.unwrap_or(rec.active_version);
                let idx = target_ver.saturating_sub(1) as usize;
                let Some(req) = rec.requests.get(idx) else {
                    return mcp_tool_text(
                        id,
                        format!("Plan version {target_ver} not found for save_recipe"),
                        true,
                    );
                };
                let captured = workflow_recipes::OutputTemplate::from_request(req);
                recipe.output_template = Some(match recipe.output_template.take() {
                    Some(overrides) => workflow_recipes::OutputTemplate::merge_overrides(captured, overrides),
                    None => captured,
                });
            }
            match workflow_recipes::save_recipe(state, recipe).await {
                Ok(saved) => mcp_tool_json(id, &json!({"saved": true, "recipe": saved}), false),
                Err((_, e)) => mcp_tool_text(id, e, true),
            }
        }
        "list_recipes" => {
            let tag = args.get("tag").and_then(Value::as_str);
            let recipes = workflow_recipes::list_recipes(state, tag).await;
            mcp_tool_json(id, &json!({"count": recipes.len(), "recipes": recipes}), false)
        }
        "get_recipe" => {
            let Some(rid) = args.get("recipeId").and_then(Value::as_str) else {
                return mcp_tool_text(id, "get_recipe requires recipeId".into(), true);
            };
            match workflow_recipes::get_recipe(state, rid).await {
                Some(r) => mcp_tool_json(id, &json!({"recipe": r}), false),
                None => mcp_tool_text(id, format!("Recipe not found: {rid}"), true),
            }
        }
        "apply_recipe" => {
            let Some(rid) = args.get("recipeId").and_then(Value::as_str) else {
                return mcp_tool_text(id, "apply_recipe requires recipeId".into(), true);
            };
            let Some(recipe) = workflow_recipes::get_recipe(state, rid).await else {
                return mcp_tool_text(id, format!("Recipe not found: {rid}"), true);
            };
            let (patch_opt, applied_fields) = recipe
                .output_template
                .as_ref()
                .map(workflow_recipes::OutputTemplate::to_edit_patch)
                .unwrap_or((None, Vec::new()));
            let mut applied_version: Option<u32> = None;
            let mut diff_val: Option<Value> = None;
            if let Some(patch) = patch_opt {
                match layout_edits::apply_patches_core(state, plan_id, vec![patch]).await {
                    Ok((snap, prev)) => {
                        applied_version = Some(snap.plan.version);
                        diff_val = Some(compute_plan_diff(prev.as_ref(), &snap.plan));
                    }
                    Err((_, e)) => return mcp_tool_text(id, e, true),
                }
            }
            let style_guidance = json!({
                "colorGrade": recipe.output_template.as_ref().and_then(|t| t.color_grade.clone()),
                "transitionStyle": recipe.output_template.as_ref().and_then(|t| t.transition_style.clone()),
                "notes": recipe.notes.clone(),
            });
            let instructions = recipe.build_model_instructions(&applied_fields);
            mcp_tool_json(
                id,
                &json!({
                    "applied": true,
                    "planId": plan_id,
                    "recipeId": recipe.recipe_id,
                    "name": recipe.name,
                    "tags": recipe.tags,
                    "appliedVersion": applied_version,
                    "appliedPatchFields": applied_fields,
                    "diff": diff_val,
                    "workflowSteps": recipe.workflow_steps,
                    "styleGuidance": style_guidance,
                    "modelInstructions": instructions,
                }),
                false,
            )
        }
        "delete_recipe" => {
            let Some(rid) = args.get("recipeId").and_then(Value::as_str) else {
                return mcp_tool_text(id, "delete_recipe requires recipeId".into(), true);
            };
            match workflow_recipes::delete_recipe(state, rid).await {
                Ok(deleted) => mcp_tool_json(id, &json!({"recipeId": rid, "deleted": deleted}), false),
                Err((_, e)) => mcp_tool_text(id, e, true),
            }
        }
        "get_diagnostics" => match required_record(state, plan_id).await {
            Ok(rec) => mcp_tool_json(id, &task_diagnostics::summarize_session_diagnostics(&rec), false),
            Err((_, e)) => mcp_tool_text(id, e, true),
        },
        other => mcp_tool_text(id, format!("Unknown video_storyboard action: {other}"), true),
    }
}
