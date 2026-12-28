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
    Value::Array(vec![
        json!(
        {
            "name": "video_session",
            "description": "Discover saved video editing sessions (list/latest), register extra media assets (add_asset), synthesize narration voiceover directly onto the timeline (synthesize_voiceover), or roll back / switch active plan version (undo/select_version).",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "action": { "type": "string", "enum": ["list", "latest", "add_asset", "synthesize_voiceover", "undo", "select_version"] },
                    "planId": { "type": "string", "description": "Optional session plan ID (defaults to latest active session)." },
                    "version": { "type": "integer", "description": "1-based version number to activate when action is select_version." },
                    "asset": { "type": "object", "description": "Media asset to register when action is add_asset ({assetId, kind: video|image|audio, probe, label, audioProfile})." },
                    "script": { "type": "string", "description": "Narration script text to synthesize into a 24kHz WAV voiceover + exact sentence-timed transcript and attach as primary voiceover (uses configured official Microsoft Azure Speech online TTS first, falling back to local Kokoro)." },
                    "speaker": { "type": "string", "description": "Optional voice ID for synthesize_voiceover, e.g. Azure neural voices (zh-CN-XiaoxiaoNeural, zh-CN-YunxiNeural, zh-CN-YunjianNeural, zh-CN-YunyangNeural) or local Kokoro voice ID; omit to use the user's configured default voice." },
                    "speed": { "type": "number", "description": "Optional speech speed multiplier (0.7..1.5, default 1.05) for synthesize_voiceover." }
                },
                "required": ["action"]
            }
        }),
        json!({
            "name": "video_inspect",
            "description": "Read fixed-version output timeline ranges with source/output times and segment IDs; request optional actual source-frame contact sheet in the same call. Defaults to the currently selected version.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "planId": { "type": "string", "description": "Optional video editing session plan ID (defaults to latest)." },
                    "version": { "type": "integer", "description": "Immutable plan version (defaults to active at request)." },
                    "startMs": { "type": "integer", "description": "Output timeline range start." },
                    "endMs": { "type": "integer", "description": "Exclusive output range end." },
                    "maxSegments": { "type": "integer", "description": "Page size (default 32, max 256). Follow nextStartMs." },
                    "frameTimesMs": { "type": "array", "items":{"type":"integer"}, "description":"Optional 1–12 output times for one actual source-frame contact sheet; omitted means no decoding." },
                    "sceneOverview":{"type":"boolean","description":"Return one bounded coarse visual survey with approximate scene intervals and up to 12 representative source frames. Uses startMs/endMs; no frameTimesMs needed."},
                    "sampling": { "type": "string", "enum":["sync","nearest"], "description":"Explicit source frame seek strategy, defaults to sync for quick overview." },
                    "assetId": { "type": "string", "description": "Optional registered video assetId from the footage pool to inspect raw source frames/scenes before placing it on the timeline." }
                }
            }
        }),
        json!({
            "name": "video_transcript",
            "description": "Return the 10x compressed phrase-level transcript with [#token_id | start-end] markers for accurate cuts and subtitle fixes.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "planId": { "type": "string", "description": "Optional video editing session plan ID (defaults to latest)." },
                    "assetId": { "type": "string", "description": "Optional imported audio/voiceover assetId to inspect its local transcript (defaults to primary narration transcript)." },
                    "captionSheet": { "type":"boolean", "description":"Read all numbered output captions with start/end milliseconds for the selected version." },
                    "silenceThresholdMs": { "type": "integer", "description": "Pause grouping threshold in ms (default 500)." },
                    "version": { "type": "integer", "description": "Read an immutable plan version." },
                    "startMs": { "type":"integer", "description":"Source transcript range start." },
                    "endMs": { "type":"integer", "description":"Exclusive source transcript range end." }
                }
            }
        }),
        {
            let mut props = match json!({
                "planId": { "type": "string", "description": "Optional video editing session plan ID (defaults to latest)." },
                "shortFormPreset": { "type": "string", "enum": ["none", "feed_ad", "talking_head", "commentary_montage"], "description": "Curated short-form style preset setting pacing, 9:16 framing, caption style, and ducking guardrails." },
                "style": { "type": "string", "enum": ["tight", "natural", "podcast"] },
                "aspectRatio": { "type": "string", "enum": ["9:16", "16:9", "1:1", "original"] },
                "layoutPreset": { "type": "string", "enum": ["portrait", "split", "landscape"], "description": "Choose single-line typography and canvas for an unlocked plan. Read request.captionStyle.layout in video_inspect. When locked, update title text and timing within the saved layout." },
                "captionPreset": { "type": "string", "enum": ["clean", "bold_card", "minimal", "off"] },
                "captionFontId": { "type": "string", "description": "Optional user-imported local font ID (e.g. font_a1b2c3d4e5f6) applied to captions and optionally titles." },
                "clearCaptionFontId": { "type": "boolean" },
                "applyFontToTitles": { "type": "boolean", "description": "Whether captionFontId also applies to title/callout overlays (default true)." },
                "captionStyle": {
                    "type": "object",
                    "description": "Restrained subtitle palette & stroke config. Recommended curated palettes by scene tone: (1) Clean talking-head: textColor=#FFFFFF, outline=true, outlineColor=#0C0C0E, outlineWidth=0.35, background=null (or gradient_fade #000000 alpha=0.65 on bright scenes); (2) Warm vlog: textColor=#FFF8EC, outline=true, outlineColor=#2B1E16, outlineWidth=0.35, background={style:gradient_fade,color:#1A1410,alpha:0.62}; (3) Cool/night/tech: textColor=#FFFFFF, outline=true, outlineColor=#0F1B2D, outlineWidth=0.35, background={style:gradient_fade,color:#14243B,alpha:0.68}; (4) High-contrast emphasis: textColor=#FFD166, outline=true, outlineColor=#111215, outlineWidth=0.40, background={style:per_line,color:#14171F,alpha:0.78}; (5) Minimal light strip: textColor=#111215, outline=false, background={style:per_line,color:#FFFFFF,alpha:0.90}. Any valid #RRGGBB hex is accepted.",
                    "properties": {
                        "textColor": { "type": "string", "description": "Subtitle fill hex color (#RRGGBB, default #FFFFFF)." },
                        "outline": { "type": "boolean", "description": "Enable crisp glyph stroke (default true)." },
                        "outlineColor": { "type": "string", "description": "Stroke hex color (#RRGGBB, default #0C0C0E)." },
                        "outlineWidth": { "type": "number", "description": "Normalized stroke thickness in 0.0..1.0 (default 0.35; hairline ~0.2, bold ~0.6)." },
                        "softFadeMs": { "type": "integer", "description": "Soft alpha fade-in/out duration in ms (0..600, default 120)." },
                        "background": {
                            "type": "object",
                            "description": "Optional subtitle backdrop strip.",
                            "properties": {
                                "style": { "type": "string", "enum": ["none", "gradient_fade", "per_line", "block"] },
                                "color": { "type": "string", "description": "Backdrop hex color (#RRGGBB, default #000000)." },
                                "alpha": { "type": "number", "description": "Backdrop opacity 0.0..1.0 (default 0.68)." },
                                "roundRadius": { "type": "number", "description": "Normalized corner radius 0.0..1.0 (default 0.25)." },
                                "padding": { "type": "number", "description": "Normalized strip padding 0.0..1.0 (default 0.35)." }
                            }
                        }
                    }
                },
                "clearCaptionStyle": { "type": "boolean" },
                "removeFillers": { "type": "boolean" },
                "removeRetakes": { "type": "boolean" },
                "removePauses": { "type": "boolean" },
                "punchIn": { "type": "boolean" },
                "addCutTokenIds": { "type": "array", "items": { "type": "integer" } },
                "addRestoreTokenIds": { "type": "array", "items": { "type": "integer" } },
                "expectedVersion": { "type":"integer","description":"Required for output time coordinates; active immutable version from video_inspect." },
                "rangeEdits": {"type":"array","items":{"type":"object","required":["action","startMs","endMs"],"properties":{
                    "action":{"type":"string","enum":["cut","restore"]},
                    "startMs":{"type":"integer"},"endMs":{"type":"integer"},
                    "timeline":{"type":"string","enum":["source","output"]}
                }}},
                "clearRangeEdits":{"type":"boolean"},
                "mergeReplaceTerms": { "type": "object", "additionalProperties": { "type": "string" } },
                "overridePauseMs": { "type": "integer" },
                "clearOverridePauseMs": { "type": "boolean" },
                "overrideMinCutMs": { "type": "integer" },
                "clearOverrideMinCutMs": { "type": "boolean" },
                "overrideMaxCaptionChars": { "type": "integer" },
                "clearOverrideMaxCaptionChars": { "type": "boolean" }
            }) {
                Value::Object(m) => m,
                _ => unreachable!(),
            };
            if let Value::Object(extra) = json!({
                "addClipOps": { "type": "array", "items": { "type": "object" }, "description": "Ordered multi-clip/B-roll/speed/audio/color/transform/crop/mask/effects/keyframes/transition/split/delete/reorder operations." },
                "clearClipOps": { "type": "boolean" },
                "addAudioTracks": { "type": "array", "items": { "type": "object" }, "description": "Upsert independent audio tracks (BGM/voiceover/SFX) with looping, volume, fades, and duckUnderSpeech." },
                "removeAudioTrackIds": { "type": "array", "items": { "type": "string" } },
                "clearAudioTracks": { "type": "boolean" },
                "ducking": { "type": "object", "description": "Sidechain auto-ducking config ({enabled, attackMs, releaseMs, duckDb, speechThresholdDb})." },
                "addOverlays": { "type": "array", "items": { "type": "object" }, "description": "Upsert timed title/callout/lower_third/watermark/sticker/image overlays with entranceAnim, mask, and keyframes." },
                "removeOverlayIds": { "type": "array", "items": { "type": "string" } },
                "clearOverlays": { "type": "boolean" },
                "addPipTracks": { "type": "array", "items": { "type": "object" }, "description": "Upsert Picture-in-Picture video/image tracks ({pipId, assetId, outStartMs, outEndMs, x, y, scale, mask, keyframes})." },
                "removePipTrackIds": { "type": "array", "items": { "type": "string" } },
                "clearPipTracks": { "type": "boolean" },
                "patches": { "type":"array","items":{"type":"object"},"description":"Optional ordered EditPatch objects applied together after any top-level patch, creating only one new version." }
            }) {
                props.extend(extra);
            }
            json!({
                "name": "video_plan",
                "description": "Apply an incremental EditPatch or ordered patches as ONE native edit transaction and return the new immutable version and diff.",
                "inputSchema": {
                    "type": "object",
                    "properties": Value::Object(props)
                }
            })
        },
        json!({
            "name": "video_storyboard",
            "description": "Manage coarse-to-fine footage Shot-Cards, human-reviewable Shot-Sheet checkpoints, and deadband-smoothed 16:9->9:16 auto-reframe trajectories.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "action": {
                        "type": "string",
                        "enum": ["upsert_shots", "list_shots", "save_contact_sheets", "get_contact_sheets", "set_sheet", "get_sheet", "update_entry", "compile_sheet", "compute_reframe"]
                    },
                    "planId": { "type": "string", "description": "Optional video editing session plan ID (defaults to latest)." },
                    "shots": { "type": "array", "items": { "type": "object" }, "description": "ShotCard entries for upsert_shots ({shotId, assetId, startMs, endMs, keyframeMs, summary, tags, subjectBox, shotScale, motionScore, sharpnessScore, hasEmbeddedText, embeddedTextRegion, mood, contactSheetLabel, shotKind, peakMs, discardReason, clusterId, staticSpanMs, keepForExport, clipName})." },
                    "includeDiscarded": { "type": "boolean", "description": "When true in list_shots, includes locally filtered discard/waste shots (default false)." },
                    "contactSheets": { "type": "array", "items": { "type": "object" }, "description": "ContactSheetArtifact array for save_contact_sheets." },
                    "maxSheets": { "type": "integer", "description": "Maximum number of 3x3 contact sheets to return in get_contact_sheets (default 4, max 8)." },
                    "replaceAll": { "type": "boolean", "description": "When true in upsert_shots, replaces existing catalog." },
                    "assetId": { "type": "string", "description": "Optional filter in list_shots or source asset in compute_reframe." },
                    "tag": { "type": "string", "description": "Optional keyword/tag filter in list_shots." },
                    "sheet": { "type": "object", "description": "ShotSheet payload for set_sheet ({title, preset, entries})." },
                    "entry": { "type": "object", "description": "Single ShotSheetEntry for update_entry (approve, replace, or skip one shot)." },
                    "targetAspectRatio": { "type": "string", "enum": ["9:16", "16:9", "1:1", "original"] },
                    "samples": { "type": "array", "items": { "type": "object" }, "description": "Time-stamped subject/face boxes ({timeMs, subject: {left, top, right, bottom, confidence}}) for compute_reframe." },
                    "config": { "type": "object", "description": "Optional ReframeConfig ({smoothingAlpha, deadband, minKeyframeGapMs, maxKeyframes, defaultFocusY})." },
                    "applyToSegmentIndex": { "type": "integer", "description": "Optional segment index to apply computed crop + keyframes immediately." },
                    "applyToAllSegments": { "type": "boolean", "description": "When true, applies computed crop + keyframes to all segments." },
                    "cropFitMode": { "type": "string", "enum": ["fill", "blur_bg", "pad_black"] }
                },
                "required": ["action"]
            }
        }),
        json!({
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
                    "includeSrt": { "type": "boolean" },
                    "aiInterpolation": { "type": "boolean", "default": false, "description": "Enable on-device RIFE for requested SDR slow motion. Downloads a verified 10.6 MB model on first use. Read artifact.quality.interpolatedFrames after completion." }
                }
            }
        }),
        json!({
            "name": "video_trends",
            "description": "Read or manage vertical trend snapshots captured from Agclio's built-in Trend Browser (list summaries, get full items/excerpt, or delete).",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "action": { "type": "string", "enum": ["list", "get", "delete"] },
                    "snapshotId": { "type": "string", "description": "Optional snapshot ID for get/delete (get defaults to latest captured snapshot)." }
                },
                "required": ["action"]
            }
        }),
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
                    "instructions": "agclio-video: manage sessions, assets, and Azure/local voiceover with video_session; read Trend Browser snapshots with video_trends; inspect timeline/frames with video_inspect; read transcripts/captions with video_transcript; plan shots/briefs/reframe with video_storyboard; apply incremental edits with video_plan; and trigger verified device export with video_export."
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
                    Ok((snap, asset)) => mcp_tool_text(
                        id,
                        json!({
                            "planId": snap.plan_id,
                            "activeVersion": snap.active_version,
                            "asset": asset,
                            "assetCount": snap.plan.assets.len(),
                        })
                        .to_string(),
                        false,
                    ),
                    Err((_, err)) => mcp_tool_text(id, err, true),
                }
            }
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
                let rec = match required_record(state, &plan_id).await {
                    Ok(r) => r,
                    Err((_, err)) => return mcp_tool_text(id, err, true),
                };
                let Some(plan) = rec.active_plan().cloned() else {
                    return mcp_tool_text(id, "Active video version missing".to_owned(), true);
                };
                let receipt = match jobs::synthesize_voiceover(state, plan, script, speaker, speed).await {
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
                        mcp_tool_text(
                            id,
                            serde_json::to_string_pretty(&json!({
                                "planId": snap.plan_id,
                                "activeVersion": snap.active_version,
                                "asset": asset,
                                "durationMs": asset.probe.duration_ms,
                                "narrationBeatCount": beats.len(),
                                "narrationBeats": beats,
                            }))
                            .unwrap_or_default(),
                            false,
                        )
                    }
                    Err((_, err)) => mcp_tool_text(id, err, true),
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
        "video_inspect" => {
            #[derive(Deserialize)]
            #[serde(rename_all="camelCase")]
            struct Inspect {
                version:Option<u32>,start_ms:Option<u64>,end_ms:Option<u64>,max_segments:Option<usize>,
                frame_times_ms:Option<Vec<u64>>,#[serde(default)] sampling:timeline::Sampling,#[serde(default)] scene_overview:bool,
                asset_id:Option<String>,
            }
            let req=match serde_json::from_value::<Inspect>(args.clone()){
                Ok(value)=>value,Err(err)=>return mcp_tool_text(id,format!("Invalid inspection arguments: {err}"),true),
            };
            let record=match required_record(state,plan_id).await{
                Ok(record)=>record,Err((_,err))=>return mcp_tool_text(id,err,true),
            };
            let snap=match snapshot(&record,req.version.unwrap_or(record.active_version)){
                Ok(snap)=>snap,Err((_,err))=>return mcp_tool_text(id,err,true),
            };
            let page=match timeline::page(&snap.plan,req.start_ms,req.end_ms,req.max_segments){
                Ok(page)=>page,Err((_,err))=>return mcp_tool_text(id,err,true),
            };
            let mut summary=json!({"planId":snap.plan_id,"activeVersion":record.active_version,"version":snap.plan.version,
                "versionCount":snap.version_count,"probe":snap.plan.probe,"assets":snap.plan.assets,
                "audioTracks":snap.plan.audio_tracks,"ducking":snap.plan.ducking,"overlays":snap.plan.overlays,
                "shortFormPreset":snap.plan.short_form_preset,"pipTracks":snap.plan.pip_tracks,
                "transcribedAssetIds":record.asset_transcripts.keys().cloned().collect::<Vec<_>>(),
                "request":snap.request,"stats":snap.plan.stats,"captionCount":snap.plan.captions.len(),
                "segmentCount":snap.plan.kept_segments.len(),"timeline":page});
            let visual=if req.scene_overview {
                if req.frame_times_ms.is_some(){return mcp_tool_text(id,"Choose sceneOverview or explicit frameTimesMs, not both".into(),true);}
                let default_end = req.asset_id.as_deref()
                    .filter(|id| !id.is_empty() && *id != agclio_video_plan::PRIMARY_ASSET_ID)
                    .and_then(|id| snap.plan.assets.iter().find(|a| a.asset_id == id))
                    .map(|a| a.probe.duration_ms)
                    .unwrap_or(snap.plan.stats.output_duration_ms);
                let start=req.start_ms.unwrap_or(0);let end=req.end_ms.unwrap_or(default_end);
                Some(jobs::read_scenes(state,snap.plan,start,end,req.asset_id).await)
            }else if let Some(times)=req.frame_times_ms{
                if req.sampling==timeline::Sampling::Scene {return mcp_tool_text(id,"Use sceneOverview for an automatic scene survey".into(),true);}
                Some(jobs::read_frames(state,snap.plan,times,req.sampling,req.asset_id).await)
            }else{None};
            if let Some(visual)=visual{
                match visual{
                    Ok(visual)=>{
                        let (image,metadata)=visual.into_mcp_parts();summary["visual"]=metadata;
                        mcp_ok(id,json!({"isError":false,"content":[{"type":"text","text":summary.to_string()},image]}))
                    }
                    Err((_,err))=>{summary["visualError"]=Value::String(err);mcp_tool_text(id,summary.to_string(),true)}
                }
            }else{mcp_tool_text(id,summary.to_string(),false)}
        }
        "video_transcript" => {
            let threshold = args
                .get("silenceThresholdMs")
                .and_then(Value::as_u64)
                .unwrap_or(500);
            match load_or_get_session(state, plan_id).await {
                Ok(Some(rec)) => {
                    if let Some(asset_id) = args.get("assetId").and_then(Value::as_str).map(str::trim).filter(|s| !s.is_empty() && *s != agclio_video_plan::PRIMARY_ASSET_ID) {
                        let Some(asset_transcript) = rec.asset_transcripts.get(asset_id) else {
                            return mcp_tool_text(id, format!("No transcript found for assetId: {asset_id}"), true);
                        };
                        let start = args.get("startMs").and_then(Value::as_u64).unwrap_or(0);
                        let end_default = asset_transcript.tokens.iter().map(|t| t.end_ms).max().unwrap_or(0);
                        let end = args.get("endMs").and_then(Value::as_u64).unwrap_or(end_default);
                        let filtered = Transcript {
                            language: asset_transcript.language.clone(),
                            tokens: asset_transcript.tokens.iter()
                                .filter(|t| start < end && t.end_ms > start && t.start_ms < end)
                                .cloned()
                                .collect(),
                        };
                        let packed = pack_transcript(&filtered, threshold);
                        return mcp_tool_text(id, format!("Plan {} · asset {} · {}–{}ms\n{}", rec.plan_id, asset_id, start, end, packed.markdown), false);
                    }
                    let version=args.get("version").and_then(Value::as_u64).and_then(|v|u32::try_from(v).ok()).unwrap_or(rec.active_version);
                    let Some(plan)=rec.plan(version)else{return mcp_tool_text(id,"Version not found".into(),true)};
                    if args.get("captionSheet").and_then(Value::as_bool) == Some(true) {
                        let rows: Vec<_> = plan.captions.iter().map(|c| json!([c.index, c.out_start_ms, c.out_end_ms, c.text])).collect();
                        return mcp_tool_text(id, json!({"planId": plan.plan_id, "version": version, "captions": rows}).to_string(), false);
                    }
                    let start=args.get("startMs").and_then(Value::as_u64).unwrap_or(0);
                    let end=args.get("endMs").and_then(Value::as_u64).unwrap_or(plan.probe.duration_ms);
                    if start>end||end>plan.probe.duration_ms{return mcp_tool_text(id,"Invalid source transcript range".into(),true);}
                    let active_transcript=Transcript{language:rec.transcript.language.clone(),tokens:plan.tokens.iter()
                        .filter(|t|start<end&&t.end_ms>start&&t.start_ms<end).cloned().collect()};
                    let packed=pack_transcript(&active_transcript,threshold);
                    mcp_tool_text(id,format!("Plan {} v{} · source {}–{}ms\n{}",plan.plan_id,version,start,end,packed.markdown),false)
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
            let mut patches=vec![patch];
            if let Some(raw)=args.get("patches"){
                match serde_json::from_value::<Vec<EditPatch>>(raw.clone()){
                    Ok(additional)=>patches.extend(additional),
                    Err(err)=>return mcp_tool_text(id,format!("Invalid batch patches: {err}"),true),
                }
            }
            match apply_patches_core(state, plan_id, patches).await {
                Ok((snap,prev_plan)) => {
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
                    mcp_tool_text(
                        id,
                        serde_json::to_string_pretty(&summary).unwrap_or_default(),
                        false,
                    )
                }
                Err((_, err)) => mcp_tool_text(id, err, true),
            }
        }
        "video_storyboard" => {
            let action = args.get("action").and_then(Value::as_str).unwrap_or("");
            match action {
                "get_edit_brief" => {
                    let pause_split_ms = args.get("pauseSplitMs").and_then(Value::as_u64).unwrap_or(450);
                    match storyboard::get_edit_brief_core(state, plan_id, pause_split_ms).await {
                        Ok(brief) => mcp_tool_text(
                            id,
                            serde_json::to_string_pretty(&brief).unwrap_or_default(),
                            false,
                        ),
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
                    match storyboard::upsert_shots_core(state, plan_id, shots, replace_all).await {
                        Ok((snap, count)) => mcp_tool_text(
                            id,
                            json!({ "planId": snap.plan_id, "activeVersion": snap.active_version, "shotCount": count }).to_string(),
                            false,
                        ),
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
                        Ok((snap, count)) => mcp_tool_text(
                            id,
                            json!({ "planId": snap.plan_id, "activeVersion": snap.active_version, "contactSheetCount": count }).to_string(),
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
                                return mcp_tool_text(
                                    id,
                                    serde_json::to_string_pretty(&json!({
                                        "planId": plan_id,
                                        "totalSheetCount": total,
                                        "returnedSheetCount": 0,
                                        "shotCount": shot_count,
                                        "hint": "No 3x3 contact sheets indexed yet. Ask the user to run footage scanning in Studio or fall back to video_inspect(sceneOverview=true)."
                                    })).unwrap_or_default(),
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
                            let summary = serde_json::to_string_pretty(&json!({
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
                        Ok(shots) => mcp_tool_text(
                            id,
                            serde_json::to_string_pretty(&json!({ "planId": plan_id, "count": shots.len(), "shots": shots })).unwrap_or_default(),
                            false,
                        ),
                        Err((_, err)) => mcp_tool_text(id, err, true),
                    }
                }
                "set_sheet" => {
                    let raw = args.get("sheet").cloned().unwrap_or_else(|| args.clone());
                    let sheet: ShotSheet = match serde_json::from_value(raw) {
                        Ok(s) => s,
                        Err(err) => return mcp_tool_text(id, format!("Invalid shot sheet: {err}"), true),
                    };
                    match storyboard::set_sheet_core(state, plan_id, sheet).await {
                        Ok((snap, saved)) => mcp_tool_text(
                            id,
                            serde_json::to_string_pretty(&json!({
                                "planId": snap.plan_id,
                                "activeVersion": snap.active_version,
                                "entryCount": saved.entries.len(),
                                "shotSheet": saved,
                            })).unwrap_or_default(),
                            false,
                        ),
                        Err((_, err)) => mcp_tool_text(id, err, true),
                    }
                }
                "get_sheet" => {
                    match required_record(state, plan_id).await {
                        Ok(rec) => mcp_tool_text(
                            id,
                            serde_json::to_string_pretty(&json!({
                                "planId": rec.plan_id,
                                "activeVersion": rec.active_version,
                                "shotSheet": rec.shot_sheet,
                            })).unwrap_or_default(),
                            false,
                        ),
                        Err((_, err)) => mcp_tool_text(id, err, true),
                    }
                }
                "update_entry" => {
                    let raw = args.get("entry").cloned().unwrap_or_else(|| args.clone());
                    let entry: agclio_video_plan::ShotSheetEntry = match serde_json::from_value(raw) {
                        Ok(e) => e,
                        Err(err) => return mcp_tool_text(id, format!("Invalid shot sheet entry: {err}"), true),
                    };
                    match storyboard::update_sheet_entry_core(state, plan_id, entry).await {
                        Ok((snap, saved)) => mcp_tool_text(
                            id,
                            serde_json::to_string_pretty(&json!({
                                "planId": snap.plan_id,
                                "activeVersion": snap.active_version,
                                "entryCount": saved.entries.len(),
                                "shotSheet": saved,
                            })).unwrap_or_default(),
                            false,
                        ),
                        Err((_, err)) => mcp_tool_text(id, err, true),
                    }
                }
                "compile_sheet" => {
                    match storyboard::compile_sheet_core(state, plan_id).await {
                        Ok((snap, prev)) => {
                            let diff = compute_plan_diff(prev.as_ref(), &snap.plan);
                            mcp_tool_text(
                                id,
                                serde_json::to_string_pretty(&json!({
                                    "planId": snap.plan.plan_id,
                                    "version": snap.plan.version,
                                    "shortFormPreset": snap.plan.short_form_preset,
                                    "stats": snap.plan.stats,
                                    "diff": diff,
                                })).unwrap_or_default(),
                                false,
                            )
                        }
                        Err((_, err)) => mcp_tool_text(id, err, true),
                    }
                }
                "compute_reframe" => {
                    let req: storyboard::ComputeReframeArgs = match serde_json::from_value(args.clone()) {
                        Ok(r) => r,
                        Err(err) => return mcp_tool_text(id, format!("Invalid reframe arguments: {err}"), true),
                    };
                    match storyboard::compute_reframe_core(state, plan_id, req).await {
                        Ok((reframe, applied)) => mcp_tool_text(
                            id,
                            serde_json::to_string_pretty(&json!({
                                "planId": plan_id,
                                "reframe": reframe,
                                "appliedVersion": applied.map(|s| s.plan.version),
                            })).unwrap_or_default(),
                            false,
                        ),
                        Err((_, err)) => mcp_tool_text(id, err, true),
                    }
                }
                other => mcp_tool_text(id, format!("Unknown video_storyboard action: {other}"), true),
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


