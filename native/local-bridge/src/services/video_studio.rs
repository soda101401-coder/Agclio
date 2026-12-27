//! Local Video Studio service & slim 4-tool MCP server (`/api/mcp/video`).
//!
//! Responsibilities:
//! - Maintains immutable versioned `EditPlan v1..vN` sessions on disk under
//!   `<home>/.agclio/video-studio/<plan_id>.json` using async-safe locking and
//!   `tokio::task::spawn_blocking` atomic file writes.
//! - Applies incremental `EditPatch` updates on top of the active `EditRequest`
//!   so partial Agent or UI edits never clobber prior cuts or settings.
//! - Exposes REST endpoints for the Android UI and a 4-tool Streamable HTTP
//!   JSON-RPC 2.0 MCP endpoint (`video_inspect`, `video_transcript`, `video_plan`,
//!   `video_export`).
//! - Broadcasts `video.plan.updated` and `video.export.requested` events via `WsHub`.
//! - Safely materializes the built-in `video-edit` skill into `<home>/.agclio/skills/video-edit/SKILL.md`.

use std::collections::hash_map::RandomState;
use std::collections::HashMap;
use std::fs;
use std::hash::{BuildHasher, Hasher};
use std::io;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;

use axum::extract::{DefaultBodyLimit, Path as AxumPath, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::routing::{get, post};
use axum::{Json, Router};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use tokio::sync::Mutex;

use agclio_video_plan::{
    build_plan, pack_transcript, render_srt, EditPatch, EditPlan, EditRequest, MediaProbe,
    Transcript,
};

use super::mcp_protocol::negotiate_mcp_protocol_version;
use super::ws_hub::WsHub;

const BUILTIN_VIDEO_SKILL_MD: &str = include_str!("../../../../docs/skills/video-edit/SKILL.md");
const BUILTIN_SKILL_MARKER: &str = "<!-- agclio-builtin-skill: video-edit -->";
const MAX_SESSION_BODY_BYTES: usize = 4 * 1024 * 1024;
const MAX_MCP_BODY_BYTES: usize = 64 * 1024;

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SessionRecord {
    pub plan_id: String,
    pub probe: MediaProbe,
    pub transcript: Transcript,
    pub active_version: u32,
    pub requests: Vec<EditRequest>,
    pub versions: Vec<EditPlan>,
    #[serde(default)]
    pub parent_versions: Vec<Option<u32>>,
}

impl SessionRecord {
    fn active_plan(&self) -> Option<&EditPlan> {
        self.versions
            .iter()
            .find(|p| p.version == self.active_version)
            .or_else(|| self.versions.last())
    }

    fn active_request(&self) -> EditRequest {
        let idx = self.active_version.saturating_sub(1) as usize;
        self.requests
            .get(idx)
            .or_else(|| self.requests.last())
            .cloned()
            .unwrap_or_default()
    }
}

#[derive(Clone)]
struct VideoStudioState {
    home_dir: PathBuf,
    store_dir: PathBuf,
    ws_hub: WsHub,
    sessions: Arc<Mutex<HashMap<String, SessionRecord>>>,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct CreateSessionBody {
    #[serde(default)]
    plan_id: Option<String>,
    probe: MediaProbe,
    transcript: Transcript,
    #[serde(default)]
    request: EditRequest,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct ExportBody {
    #[serde(default = "default_resolution")]
    resolution: String,
    #[serde(default = "default_true")]
    include_srt: bool,
}

fn default_resolution() -> String {
    "1080p".to_owned()
}

fn default_true() -> bool {
    true
}

pub(super) fn routes<S: Clone + Send + Sync + 'static>(home_dir: PathBuf, ws_hub: WsHub) -> Router<S> {
    let store_dir = home_dir.join(".agclio").join("video-studio");
    let skill_home = home_dir.clone();
    // Provision the built-in `video-edit` skill asynchronously off the Tokio worker thread.
    tokio::task::spawn_blocking(move || {
        let _ = ensure_builtin_video_skill(&skill_home);
    });

    let state = VideoStudioState {
        home_dir,
        store_dir,
        ws_hub,
        sessions: Arc::new(Mutex::new(HashMap::new())),
    };

    Router::new()
        .route(
            "/api/video/sessions",
            get(list_sessions).post(create_session).layer(DefaultBodyLimit::max(MAX_SESSION_BODY_BYTES)),
        )
        .route("/api/video/sessions/{plan_id}", get(get_session))
        .route(
            "/api/video/sessions/{plan_id}/plan",
            post(apply_plan_patch).layer(DefaultBodyLimit::max(MAX_MCP_BODY_BYTES)),
        )
        .route(
            "/api/video/sessions/{plan_id}/version/{version}",
            post(select_version),
        )
        .route("/api/video/sessions/{plan_id}/transcript", get(get_packed_transcript))
        .route("/api/video/sessions/{plan_id}/srt", get(get_srt))
        .route(
            "/api/video/sessions/{plan_id}/export",
            post(request_export).layer(DefaultBodyLimit::max(MAX_MCP_BODY_BYTES)),
        )
        .route("/api/video/skill/sync", post(sync_builtin_skill))
        .route(
            "/api/mcp/video",
            post(video_mcp).layer(DefaultBodyLimit::max(MAX_MCP_BODY_BYTES)),
        )
        .with_state(state)
}

fn valid_plan_id(id: &str) -> bool {
    !id.is_empty()
        && id.len() <= 64
        && id
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
}

static PLAN_ID_SEQ: AtomicU64 = AtomicU64::new(0);

fn generate_plan_id() -> String {
    let now = chrono::Utc::now().timestamp_millis();
    let seq = PLAN_ID_SEQ.fetch_add(1, Ordering::Relaxed);
    let mut hasher = RandomState::new().build_hasher();
    hasher.write_i64(now);
    hasher.write_u64(seq);
    let suffix = hasher.finish() & 0xFFFF_FFFF;
    format!("vp_{now}_{suffix:08x}")
}

/// Safely materializes `<home>/.agclio/skills/video-edit/SKILL.md` without following symlinks
/// or overwriting user-customized copies that removed our managed header marker.
pub(crate) fn ensure_builtin_video_skill(home_dir: &Path) -> io::Result<PathBuf> {
    let skills_root = home_dir.join(".agclio").join("skills");
    fs::create_dir_all(&skills_root)?;
    if fs::symlink_metadata(&skills_root)?.file_type().is_symlink() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "Refusing to write built-in skill through symlinked skills directory",
        ));
    }

    let skill_dir = skills_root.join("video-edit");
    if let Ok(meta) = fs::symlink_metadata(&skill_dir) {
        if meta.file_type().is_symlink() || !meta.is_dir() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "Refusing to write built-in skill through redirected video-edit path",
            ));
        }
    } else {
        fs::create_dir_all(&skill_dir)?;
    }

    let target = skill_dir.join("SKILL.md");
    if let Ok(meta) = fs::symlink_metadata(&target) {
        if meta.file_type().is_symlink() || !meta.is_file() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "Refusing to overwrite non-regular SKILL.md",
            ));
        }
        let existing = fs::read_to_string(&target)?;
        if existing == BUILTIN_VIDEO_SKILL_MD || !existing.contains(BUILTIN_SKILL_MARKER) {
            return Ok(target);
        }
    }

    let tmp = skill_dir.join(".SKILL.md.tmp");
    fs::write(&tmp, BUILTIN_VIDEO_SKILL_MD)?;
    fs::rename(&tmp, &target)?;
    Ok(target)
}

fn persist_record_blocking(store_dir: &Path, record: &SessionRecord) -> io::Result<()> {
    fs::create_dir_all(store_dir)?;
    let target = store_dir.join(format!("{}.json", record.plan_id));
    let tmp = store_dir.join(format!(".{}.json.tmp", record.plan_id));
    let bytes = serde_json::to_vec_pretty(record)
        .map_err(|e| io::Error::new(io::ErrorKind::Other, e.to_string()))?;
    fs::write(&tmp, bytes)?;
    fs::rename(&tmp, &target)?;
    Ok(())
}

fn load_record_blocking(store_dir: &Path, plan_id: &str) -> io::Result<Option<SessionRecord>> {
    let path = store_dir.join(format!("{plan_id}.json"));
    if !path.is_file() {
        return Ok(None);
    }
    let bytes = fs::read(&path)?;
    let rec: SessionRecord = serde_json::from_slice(&bytes)
        .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e.to_string()))?;
    Ok(Some(rec))
}

fn list_record_ids_blocking(store_dir: &Path) -> io::Result<Vec<String>> {
    if !store_dir.is_dir() {
        return Ok(Vec::new());
    }
    let mut ids = Vec::new();
    for entry in fs::read_dir(store_dir)? {
        let entry = entry?;
        let name = entry.file_name();
        let Some(s) = name.to_str() else { continue };
        if let Some(id) = s.strip_suffix(".json") {
            if !id.starts_with('.') && valid_plan_id(id) {
                ids.push(id.to_owned());
            }
        }
    }
    ids.sort();
    Ok(ids)
}

async fn load_or_get_session(
    state: &VideoStudioState,
    plan_id: &str,
) -> Result<Option<SessionRecord>, String> {
    if !valid_plan_id(plan_id) {
        return Err("Invalid plan_id".to_owned());
    }
    {
        let guard = state.sessions.lock().await;
        if let Some(rec) = guard.get(plan_id) {
            return Ok(Some(rec.clone()));
        }
    }
    let store_dir = state.store_dir.clone();
    let id = plan_id.to_owned();
    let loaded = tokio::task::spawn_blocking(move || load_record_blocking(&store_dir, &id))
        .await
        .map_err(|e| format!("Load task failed: {e}"))?
        .map_err(|e| format!("Failed to read session: {e}"))?;
    if let Some(rec) = loaded {
        let mut guard = state.sessions.lock().await;
        guard.insert(plan_id.to_owned(), rec.clone());
        return Ok(Some(rec));
    }
    Ok(None)
}

async fn save_session(state: &VideoStudioState, record: &SessionRecord) -> Result<(), String> {
    {
        let mut guard = state.sessions.lock().await;
        guard.insert(record.plan_id.clone(), record.clone());
    }
    let store_dir = state.store_dir.clone();
    let rec = record.clone();
    tokio::task::spawn_blocking(move || persist_record_blocking(&store_dir, &rec))
        .await
        .map_err(|e| format!("Persist task failed: {e}"))?
        .map_err(|e| format!("Failed to persist session: {e}"))
}

async fn apply_patch_core(
    state: &VideoStudioState,
    plan_id: &str,
    patch: EditPatch,
) -> Result<EditPlan, (StatusCode, String)> {
    let mut record = load_or_get_session(state, plan_id)
        .await
        .map_err(|e| (StatusCode::BAD_REQUEST, e))?
        .ok_or_else(|| (StatusCode::NOT_FOUND, format!("Session not found: {plan_id}")))?;

    let mut next_req = record.active_request();
    next_req.apply_patch(patch);

    let next_version = record.versions.len() as u32 + 1;
    let plan = build_plan(
        record.plan_id.clone(),
        next_version,
        &record.probe,
        &record.transcript,
        &next_req,
    );

    let parent = Some(record.active_version);
    record.requests.push(next_req);
    record.versions.push(plan.clone());
    record.parent_versions.push(parent);
    record.active_version = next_version;

    save_session(state, &record)
        .await
        .map_err(|e| (StatusCode::INTERNAL_SERVER_ERROR, e))?;

    state.ws_hub.broadcast_v1(
        "default",
        "video.plan.updated",
        &json!({
            "planId": plan.plan_id,
            "version": plan.version,
            "stats": plan.stats,
            "aspectRatio": plan.aspect_ratio,
            "captionPreset": plan.caption_preset,
            "style": plan.style,
        }),
    );

    Ok(plan)
}

// ---------------------------------------------------------------------------
// REST Handlers
// ---------------------------------------------------------------------------

async fn list_sessions(State(state): State<VideoStudioState>) -> Response {
    let store_dir = state.store_dir.clone();
    let disk_ids = tokio::task::spawn_blocking(move || list_record_ids_blocking(&store_dir))
        .await
        .unwrap_or_else(|_| Ok(Vec::new()))
        .unwrap_or_default();

    let mut ids: std::collections::BTreeSet<String> = disk_ids.into_iter().collect();
    {
        let guard = state.sessions.lock().await;
        ids.extend(guard.keys().cloned());
    }
    Json(json!({ "success": true, "planIds": ids.into_iter().collect::<Vec<_>>() })).into_response()
}

async fn create_session(
    State(state): State<VideoStudioState>,
    Json(body): Json<CreateSessionBody>,
) -> Response {
    let plan_id = body.plan_id.unwrap_or_else(generate_plan_id);
    if !valid_plan_id(&plan_id) {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({ "success": false, "error": "Invalid planId" })),
        )
            .into_response();
    }

    let plan = build_plan(plan_id.clone(), 1, &body.probe, &body.transcript, &body.request);
    let record = SessionRecord {
        plan_id: plan_id.clone(),
        probe: body.probe,
        transcript: body.transcript,
        active_version: 1,
        requests: vec![body.request],
        versions: vec![plan.clone()],
        parent_versions: vec![None],
    };

    if let Err(err) = save_session(&state, &record).await {
        return (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(json!({ "success": false, "error": err })),
        )
            .into_response();
    }

    state.ws_hub.broadcast_v1(
        "default",
        "video.plan.updated",
        &json!({
            "planId": plan.plan_id,
            "version": plan.version,
            "stats": plan.stats,
        }),
    );

    Json(json!({ "success": true, "plan": plan })).into_response()
}

async fn get_session(
    State(state): State<VideoStudioState>,
    AxumPath(plan_id): AxumPath<String>,
) -> Response {
    match load_or_get_session(&state, &plan_id).await {
        Ok(Some(rec)) => Json(json!({
            "success": true,
            "planId": rec.plan_id,
            "activeVersion": rec.active_version,
            "versionCount": rec.versions.len(),
            "request": rec.active_request(),
            "plan": rec.active_plan(),
        }))
        .into_response(),
        Ok(None) => (
            StatusCode::NOT_FOUND,
            Json(json!({ "success": false, "error": "Session not found" })),
        )
            .into_response(),
        Err(err) => (
            StatusCode::BAD_REQUEST,
            Json(json!({ "success": false, "error": err })),
        )
            .into_response(),
    }
}

async fn apply_plan_patch(
    State(state): State<VideoStudioState>,
    AxumPath(plan_id): AxumPath<String>,
    Json(patch): Json<EditPatch>,
) -> Response {
    match apply_patch_core(&state, &plan_id, patch).await {
        Ok(plan) => Json(json!({ "success": true, "plan": plan })).into_response(),
        Err((code, err)) => (code, Json(json!({ "success": false, "error": err }))).into_response(),
    }
}

async fn select_version(
    State(state): State<VideoStudioState>,
    AxumPath((plan_id, version)): AxumPath<(String, u32)>,
) -> Response {
    let mut record = match load_or_get_session(&state, &plan_id).await {
        Ok(Some(r)) => r,
        Ok(None) => {
            return (
                StatusCode::NOT_FOUND,
                Json(json!({ "success": false, "error": "Session not found" })),
            )
                .into_response();
        }
        Err(err) => {
            return (
                StatusCode::BAD_REQUEST,
                Json(json!({ "success": false, "error": err })),
            )
                .into_response();
        }
    };

    if version == 0 || (version as usize) > record.versions.len() {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({ "success": false, "error": "Version out of range" })),
        )
            .into_response();
    }

    record.active_version = version;
    if let Err(err) = save_session(&state, &record).await {
        return (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(json!({ "success": false, "error": err })),
        )
            .into_response();
    }

    let plan = record.active_plan().cloned();
    if let Some(ref p) = plan {
        state.ws_hub.broadcast_v1(
            "default",
            "video.plan.updated",
            &json!({
                "planId": p.plan_id,
                "version": p.version,
                "stats": p.stats,
            }),
        );
    }

    Json(json!({ "success": true, "activeVersion": version, "plan": plan })).into_response()
}

async fn get_packed_transcript(
    State(state): State<VideoStudioState>,
    AxumPath(plan_id): AxumPath<String>,
) -> Response {
    match load_or_get_session(&state, &plan_id).await {
        Ok(Some(rec)) => {
            let active_tokens = rec
                .active_plan()
                .map(|p| Transcript {
                    language: rec.transcript.language.clone(),
                    tokens: p.tokens.clone(),
                })
                .unwrap_or_else(|| rec.transcript.clone());
            let packed = pack_transcript(&active_tokens, 500);
            Json(json!({ "success": true, "packed": packed })).into_response()
        }
        Ok(None) => (
            StatusCode::NOT_FOUND,
            Json(json!({ "success": false, "error": "Session not found" })),
        )
            .into_response(),
        Err(err) => (
            StatusCode::BAD_REQUEST,
            Json(json!({ "success": false, "error": err })),
        )
            .into_response(),
    }
}

async fn get_srt(
    State(state): State<VideoStudioState>,
    AxumPath(plan_id): AxumPath<String>,
) -> Response {
    match load_or_get_session(&state, &plan_id).await {
        Ok(Some(rec)) => {
            let srt = rec
                .active_plan()
                .map(|p| render_srt(&p.captions))
                .unwrap_or_default();
            (
                StatusCode::OK,
                [(axum::http::header::CONTENT_TYPE, "text/plain; charset=utf-8")],
                srt,
            )
                .into_response()
        }
        Ok(None) => (
            StatusCode::NOT_FOUND,
            Json(json!({ "success": false, "error": "Session not found" })),
        )
            .into_response(),
        Err(err) => (
            StatusCode::BAD_REQUEST,
            Json(json!({ "success": false, "error": err })),
        )
            .into_response(),
    }
}

async fn request_export(
    State(state): State<VideoStudioState>,
    AxumPath(plan_id): AxumPath<String>,
    Json(body): Json<ExportBody>,
) -> Response {
    let record = match load_or_get_session(&state, &plan_id).await {
        Ok(Some(r)) => r,
        Ok(None) => {
            return (
                StatusCode::NOT_FOUND,
                Json(json!({ "success": false, "error": "Session not found" })),
            )
                .into_response();
        }
        Err(err) => {
            return (
                StatusCode::BAD_REQUEST,
                Json(json!({ "success": false, "error": err })),
            )
                .into_response();
        }
    };

    let Some(plan) = record.active_plan() else {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({ "success": false, "error": "No active plan version" })),
        )
            .into_response();
    };

    let srt = if body.include_srt {
        Some(render_srt(&plan.captions))
    } else {
        None
    };

    state.ws_hub.broadcast_v1(
        "default",
        "video.export.requested",
        &json!({
            "planId": plan.plan_id,
            "version": plan.version,
            "resolution": body.resolution,
            "includeSrt": body.include_srt,
            "outputDurationMs": plan.stats.output_duration_ms,
        }),
    );

    Json(json!({
        "success": true,
        "status": "export_requested",
        "planId": plan.plan_id,
        "version": plan.version,
        "resolution": body.resolution,
        "srt": srt,
    }))
    .into_response()
}

async fn sync_builtin_skill(State(state): State<VideoStudioState>) -> Response {
    let home = state.home_dir.clone();
    let res = tokio::task::spawn_blocking(move || ensure_builtin_video_skill(&home)).await;
    match res {
        Ok(Ok(path)) => Json(json!({
            "success": true,
            "skill": "video-edit",
            "path": path.to_string_lossy(),
        }))
        .into_response(),
        Ok(Err(err)) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(json!({ "success": false, "error": err.to_string() })),
        )
            .into_response(),
        Err(err) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(json!({ "success": false, "error": err.to_string() })),
        )
            .into_response(),
    }
}

// ---------------------------------------------------------------------------
// Built-in Local Video MCP (/api/mcp/video) — JSON-RPC 2.0 Streamable HTTP
// ---------------------------------------------------------------------------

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
            "name": "video_inspect",
            "description": "Inspect a video editing session's media probe, active EditPlan version, stats, and current EditRequest.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "planId": { "type": "string", "description": "Video editing session plan ID." }
                },
                "required": ["planId"]
            }
        },
        {
            "name": "video_transcript",
            "description": "Return the 10x compressed phrase-level transcript with [#token_id | start-end] markers for accurate cuts and subtitle fixes.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "planId": { "type": "string", "description": "Video editing session plan ID." },
                    "silenceThresholdMs": { "type": "integer", "description": "Pause grouping threshold in ms (default 500)." }
                },
                "required": ["planId"]
            }
        },
        {
            "name": "video_plan",
            "description": "Apply an incremental EditPatch onto the active EditPlan to create immutable version v(N+1) without losing prior edits.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "planId": { "type": "string", "description": "Video editing session plan ID." },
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
                },
                "required": ["planId"]
            }
        },
        {
            "name": "video_session",
            "description": "List saved video editing sessions for restart recovery or switch active plan version (undo/redo).",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "action": { "type": "string", "enum": ["list", "select_version"] },
                    "planId": { "type": "string", "description": "Required when action is select_version." },
                    "version": { "type": "integer", "description": "1-based version number to activate when action is select_version." }
                },
                "required": ["action"]
            }
        },
        {
            "name": "video_export",
            "description": "Trigger hardware export of the active EditPlan version on the Android Media3 exporter and optionally return output-timeline SRT captions.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "planId": { "type": "string", "description": "Video editing session plan ID." },
                    "resolution": { "type": "string", "enum": ["1080p", "720p", "source"] },
                    "includeSrt": { "type": "boolean" }
                },
                "required": ["planId"]
            }
        }
    ])
}

async fn video_mcp(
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

async fn handle_mcp_tool(
    state: &VideoStudioState,
    id: Value,
    tool_name: &str,
    args: Value,
) -> Response {
    if tool_name == "video_session" {
        let action = args.get("action").and_then(Value::as_str).unwrap_or("list");
        return match action {
            "list" => {
                let store_dir = state.store_dir.clone();
                let disk_ids = tokio::task::spawn_blocking(move || list_record_ids_blocking(&store_dir))
                    .await
                    .unwrap_or_else(|_| Ok(Vec::new()))
                    .unwrap_or_default();
                let mut ids: std::collections::BTreeSet<String> = disk_ids.into_iter().collect();
                {
                    let guard = state.sessions.lock().await;
                    ids.extend(guard.keys().cloned());
                }
                let payload = json!({ "planIds": ids.into_iter().collect::<Vec<_>>() });
                mcp_tool_text(id, serde_json::to_string_pretty(&payload).unwrap_or_default(), false)
            }
            "select_version" => {
                let Some(plan_id) = args.get("planId").and_then(Value::as_str) else {
                    return mcp_tool_text(id, "Missing required argument: planId".to_owned(), true);
                };
                let Some(version) = args.get("version").and_then(Value::as_u64).map(|v| v as u32) else {
                    return mcp_tool_text(id, "Missing required argument: version".to_owned(), true);
                };
                let mut record = match load_or_get_session(state, plan_id).await {
                    Ok(Some(r)) => r,
                    Ok(None) => return mcp_tool_text(id, format!("Session not found: {plan_id}"), true),
                    Err(err) => return mcp_tool_text(id, err, true),
                };
                if version == 0 || (version as usize) > record.versions.len() {
                    return mcp_tool_text(id, format!("Version out of range: {version}"), true);
                }
                record.active_version = version;
                if let Err(err) = save_session(state, &record).await {
                    return mcp_tool_text(id, err, true);
                }
                if let Some(p) = record.active_plan() {
                    state.ws_hub.broadcast_v1(
                        "default",
                        "video.plan.updated",
                        &json!({
                            "planId": p.plan_id,
                            "version": p.version,
                            "stats": p.stats,
                        }),
                    );
                }
                let payload = json!({
                    "planId": record.plan_id,
                    "activeVersion": record.active_version,
                    "versionCount": record.versions.len(),
                });
                mcp_tool_text(id, serde_json::to_string_pretty(&payload).unwrap_or_default(), false)
            }
            other => mcp_tool_text(id, format!("Unknown video_session action: {other}"), true),
        };
    }

    let Some(plan_id) = args.get("planId").and_then(Value::as_str) else {
        return mcp_tool_text(id, "Missing required argument: planId".to_owned(), true);
    };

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
                Ok(plan) => {
                    let summary = json!({
                        "planId": plan.plan_id,
                        "version": plan.version,
                        "style": plan.style,
                        "aspectRatio": plan.aspect_ratio,
                        "captionPreset": plan.caption_preset,
                        "stats": plan.stats,
                        "captionCount": plan.captions.len(),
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
            let resolution = args
                .get("resolution")
                .and_then(Value::as_str)
                .unwrap_or("1080p")
                .to_owned();
            let include_srt = args
                .get("includeSrt")
                .and_then(Value::as_bool)
                .unwrap_or(true);
            match load_or_get_session(state, plan_id).await {
                Ok(Some(rec)) => {
                    let Some(plan) = rec.active_plan() else {
                        return mcp_tool_text(id, "No active plan version".to_owned(), true);
                    };
                    state.ws_hub.broadcast_v1(
                        "default",
                        "video.export.requested",
                        &json!({
                            "planId": plan.plan_id,
                            "version": plan.version,
                            "resolution": resolution,
                            "includeSrt": include_srt,
                            "outputDurationMs": plan.stats.output_duration_ms,
                        }),
                    );
                    let payload = json!({
                        "status": "export_requested",
                        "planId": plan.plan_id,
                        "version": plan.version,
                        "resolution": resolution,
                        "outputDurationMs": plan.stats.output_duration_ms,
                        "srt": if include_srt { Some(render_srt(&plan.captions)) } else { None },
                    });
                    mcp_tool_text(
                        id,
                        serde_json::to_string_pretty(&payload).unwrap_or_default(),
                        false,
                    )
                }
                Ok(None) => mcp_tool_text(id, format!("Session not found: {plan_id}"), true),
                Err(err) => mcp_tool_text(id, err, true),
            }
        }
        _ => mcp_tool_text(id, format!("Unknown video tool: {tool_name}"), true),
    }
}
