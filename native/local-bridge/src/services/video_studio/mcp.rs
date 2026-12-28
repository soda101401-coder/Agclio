use super::*;

fn mcp_ok(id: Value, result: Value) -> Response {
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

fn mcp_tool_text(id: Value, text: String, is_error: bool) -> Response {
    mcp_ok(
        id,
        json!({
            "content": [{ "type": "text", "text": text }],
            "isError": is_error,
        }),
    )
}

fn tool_definitions() -> Value {
    json!([
        {
            "name": "video_session",
            "description": "Discover saved video editing sessions (list/latest) or roll back / switch active plan version (undo/select_version).",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "action": { "type": "string", "enum": ["list", "latest", "undo", "select_version"] },
                    "planId": { "type": "string", "description": "Optional session plan ID (defaults to latest active session)." },
                    "version": { "type": "integer", "description": "1-based version number to activate when action is select_version." }
                },
                "required": ["action"]
            }
        },
        {
            "name": "video_inspect",
            "description": "Inspect a video editing session's media probe, active EditPlan version, stats, and current EditRequest. Defaults to the latest active session when planId is omitted.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "planId": { "type": "string", "description": "Optional video editing session plan ID (defaults to latest)." }
                }
            }
        },
        {
            "name": "video_transcript",
            "description": "Return the 10x compressed phrase-level transcript with [#token_id | start-end] markers for accurate cuts and subtitle fixes.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "planId": { "type": "string", "description": "Optional video editing session plan ID (defaults to latest)." },
                    "silenceThresholdMs": { "type": "integer", "description": "Pause grouping threshold in ms (default 500)." }
                }
            }
        },
        {
            "name": "video_plan",
            "description": "Apply an incremental EditPatch onto the active EditPlan to create immutable version v(N+1) and return a structured before/after diff.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "planId": { "type": "string", "description": "Optional video editing session plan ID (defaults to latest)." },
                    "style": { "type": "string", "enum": ["tight", "natural", "podcast"] },
                    "aspectRatio": { "type": "string", "enum": ["9:16", "16:9", "1:1", "original"] },
                    "captionPreset": { "type": "string", "enum": ["clean", "bold_card", "minimal", "off"] },
                    "removeFillers": { "type": "boolean" },
                    "removeRetakes": { "type": "boolean" },
                    "removePauses": { "type": "boolean" },
                    "punchIn": { "type": "boolean" },
                    "addCutTokenIds": { "type": "array", "items": { "type": "integer" } },
                    "addRestoreTokenIds": { "type": "array", "items": { "type": "integer" } },
                    "mergeReplaceTerms": { "type": "object", "additionalProperties": { "type": "string" } },
                    "overridePauseMs": { "type": "integer" },
                    "clearOverridePauseMs": { "type": "boolean" },
                    "overrideMinCutMs": { "type": "integer" },
                    "clearOverrideMinCutMs": { "type": "boolean" },
                    "overrideMaxCaptionChars": { "type": "integer" },
                    "clearOverrideMaxCaptionChars": { "type": "boolean" }
                }
            }
        },
        {
            "name": "video_export",
            "description": "Queue an actual Android Media3 export of a fixed version. Returns jobId and status, not a completed file. Query that jobId for completion/artifact or cancel it.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "planId": { "type": "string", "description": "Optional video editing session plan ID (defaults to latest)." },
                    "version": { "type": "integer", "description": "Specific immutable plan version (defaults to active when submitted)." },
                    "jobId": { "type": "string", "description": "Submitted job ID; returns actual status and artifact." },
                    "action": { "type": "string", "enum": ["status", "cancel"] },
                    "resolution": { "type": "string", "enum": ["1080p", "720p", "source"] },
                    "includeSrt": { "type": "boolean" }
                }
            }
        }
    ])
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
                    "instructions": "agclio-video: inspect sessions with video_inspect, read compact transcripts with video_transcript, apply incremental edits with video_plan, and trigger device export with video_export."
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
    if tool_name == "video_session" {
        let action = args.get("action").and_then(Value::as_str).unwrap_or("list");
        return match action {
            "list" => {
                let sessions = list_session_summaries(state).await;
                let plan_ids: Vec<String> = sessions.iter().map(|s| s.plan_id.clone()).collect();
                let payload = json!({ "planIds": plan_ids, "sessions": sessions });
                mcp_tool_text(id, serde_json::to_string_pretty(&payload).unwrap_or_default(), false)
            }
            "latest" => {
                let sessions = list_session_summaries(state).await;
                match sessions.into_iter().next() {
                    Some(latest) => {
                        mcp_tool_text(id, serde_json::to_string_pretty(&latest).unwrap_or_default(), false)
                    }
                    None => mcp_tool_text(
                        id,
                        "当前没有已创建的视频剪辑会话，请先在视频剪辑页导入视频。".to_owned(),
                        true,
                    ),
                }
            }
            "undo" | "select_version" => {
                let plan_id = match resolve_target_plan_id(state, &args).await {
                    Ok(pid) => pid, Err(err) => return mcp_tool_text(id,err,true),
                };
                let version = if action == "select_version" {
                    match args.get("version").and_then(Value::as_u64).and_then(|v| u32::try_from(v).ok()) {
                        Some(v) => Some(v),
                        None => return mcp_tool_text(id,"Missing or invalid version".to_owned(),true),
                    }
                } else { None };
                match activate_core(state,&plan_id,version).await {
                    Ok((snap,previous)) => mcp_tool_text(id, json!({
                        "planId":snap.plan_id,"revertedFrom":previous,"activeVersion":snap.active_version,
                        "versionCount":snap.version_count,"parentVersion":snap.parent_version,"stats":snap.plan.stats
                    }).to_string(),false),
                    Err((_,err)) => mcp_tool_text(id,err,true),
                }
            }
            other => mcp_tool_text(id, format!("Unknown video_session action: {other}"), true),
        };
    }

    if tool_name == "video_export" {
        if args.get("action").is_some() && args.get("jobId").and_then(Value::as_str).is_none() {
            return mcp_tool_text(id,"Export status or cancellation requires jobId".to_owned(),true);
        }
        if let Some(job_id) = args.get("jobId").and_then(Value::as_str) {
            let result = if args.get("action").and_then(Value::as_str) == Some("cancel") {
                jobs::cancel_core(state,job_id).await
            } else { jobs::get_core(state,job_id).await };
            return match result {
                Ok(job) => mcp_tool_text(id, serde_json::to_string(&job).unwrap_or_default(),false),
                Err((_,err)) => mcp_tool_text(id,err,true),
            };
        }
    }

    let plan_id = match resolve_target_plan_id(state, &args).await {
        Ok(pid) => pid,
        Err(err) => return mcp_tool_text(id, err, true),
    };
    let plan_id = plan_id.as_str();

    match tool_name {
        "video_inspect" => match load_or_get_session(state, plan_id).await {
            Ok(Some(rec)) => {
                let summary = json!({
                    "planId": rec.plan_id,
                    "activeVersion": rec.active_version,
                    "versionCount": rec.versions.len(),
                    "probe": rec.probe,
                    "request": rec.active_request(),
                    "stats": rec.active_plan().map(|p| &p.stats),
                    "captionCount": rec.active_plan().map(|p| p.captions.len()).unwrap_or(0),
                    "segmentCount": rec.active_plan().map(|p| p.kept_segments.len()).unwrap_or(0),
                });
                mcp_tool_text(
                    id,
                    serde_json::to_string_pretty(&summary).unwrap_or_default(),
                    false,
                )
            }
            Ok(None) => mcp_tool_text(id, format!("Session not found: {plan_id}"), true),
            Err(err) => mcp_tool_text(id, err, true),
        },
        "video_transcript" => {
            let threshold = args
                .get("silenceThresholdMs")
                .and_then(Value::as_u64)
                .unwrap_or(500);
            match load_or_get_session(state, plan_id).await {
                Ok(Some(rec)) => {
                    let active_transcript = rec
                        .active_plan()
                        .map(|p| Transcript {
                            language: rec.transcript.language.clone(),
                            tokens: p.tokens.clone(),
                        })
                        .unwrap_or(rec.transcript);
                    let packed = pack_transcript(&active_transcript, threshold);
                    mcp_tool_text(id, packed.markdown, false)
                }
                Ok(None) => mcp_tool_text(id, format!("Session not found: {plan_id}"), true),
                Err(err) => mcp_tool_text(id, err, true),
            }
        }
        "video_plan" => {
            let patch: EditPatch = match serde_json::from_value(args.clone()) {
                Ok(p) => p,
                Err(err) => {
                    return mcp_tool_text(id, format!("Invalid EditPatch arguments: {err}"), true);
                }
            };
            match apply_patch_core(state, plan_id, patch).await {
                Ok((snap,prev_plan)) => {
                    let plan = snap.plan;
                    let diff = compute_plan_diff(prev_plan.as_ref(), &plan);
                    let summary = json!({
                        "planId": plan.plan_id,
                        "version": plan.version,
                        "style": plan.style,
                        "aspectRatio": plan.aspect_ratio,
                        "captionPreset": plan.caption_preset,
                        "stats": plan.stats,
                        "captionCount": plan.captions.len(),
                        "diff": diff,
                    });
                    mcp_tool_text(
                        id,
                        serde_json::to_string_pretty(&summary).unwrap_or_default(),
                        false,
                    )
                }
                Err((_, err)) => mcp_tool_text(id, err, true),
            }
        }
        "video_export" => {
            let body = match serde_json::from_value::<ExportBody>(args) {
                Ok(body) => body,
                Err(err) => return mcp_tool_text(id,format!("Invalid export arguments: {err}"),true),
            };
            match jobs::enqueue(state,plan_id,body).await {
                Ok(job) => mcp_tool_text(id,jobs::queued_response(&job).to_string(),false),
                Err((_,err)) => mcp_tool_text(id,err,true),
            }
        }
        _ => mcp_tool_text(id, format!("Unknown video tool: {tool_name}"), true),
    }
}


