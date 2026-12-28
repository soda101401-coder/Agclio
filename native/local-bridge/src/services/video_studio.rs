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
    #[serde(default)]
    pub updated_at_ms: i64,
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
    record.updated_at_ms = chrono::Utc::now().timestamp_millis();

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

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
struct SessionSummary {
    plan_id: String,
    file_name: String,
    content_uri: Option<String>,
    active_version: u32,
    version_count: usize,
    source_duration_ms: u64,
    output_duration_ms: u64,
    saved_ms: u64,
    saved_ratio: f32,
    segment_count: usize,
    style: agclio_video_plan::EditStyle,
    aspect_ratio: agclio_video_plan::AspectRatio,
    caption_preset: agclio_video_plan::CaptionPreset,
    updated_at_ms: i64,
}

async fn list_session_summaries(state: &VideoStudioState) -> Vec<SessionSummary> {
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

    let mut summaries = Vec::with_capacity(ids.len());
    for id in ids {
        if let Ok(Some(rec)) = load_or_get_session(state, &id).await {
            let active = rec.active_plan();
            summaries.push(SessionSummary {
                plan_id: rec.plan_id.clone(),
                file_name: rec.probe.file_name.clone(),
                content_uri: rec.probe.content_uri.clone(),
                active_version: rec.active_version,
                version_count: rec.versions.len(),
                source_duration_ms: active
                    .map(|p| p.stats.source_duration_ms)
                    .unwrap_or(rec.probe.duration_ms),
                output_duration_ms: active
                    .map(|p| p.stats.output_duration_ms)
                    .unwrap_or(rec.probe.duration_ms),
                saved_ms: active.map(|p| p.stats.saved_ms).unwrap_or(0),
                saved_ratio: active.map(|p| p.stats.saved_ratio).unwrap_or(0.0),
                segment_count: active.map(|p| p.stats.segment_count).unwrap_or(0),
                style: active
                    .map(|p| p.style)
                    .unwrap_or(agclio_video_plan::EditStyle::Natural),
                aspect_ratio: active
                    .map(|p| p.aspect_ratio)
                    .unwrap_or(agclio_video_plan::AspectRatio::Portrait9x16),
                caption_preset: active
                    .map(|p| p.caption_preset)
                    .unwrap_or(agclio_video_plan::CaptionPreset::Clean),
                updated_at_ms: rec.updated_at_ms,
            });
        }
    }
    summaries.sort_by(|a, b| {
        b.updated_at_ms
            .cmp(&a.updated_at_ms)
            .then_with(|| b.plan_id.cmp(&a.plan_id))
    });
    summaries
}

async fn resolve_target_plan_id(state: &VideoStudioState, args: &Value) -> Result<String, String> {
    if let Some(raw) = args.get("planId").and_then(Value::as_str).map(str::trim) {
        if !raw.is_empty() && raw != "latest" {
            return Ok(raw.to_owned());
        }
    }
    let summaries = list_session_summaries(state).await;
    summaries
        .into_iter()
        .next()
        .map(|s| s.plan_id)
        .ok_or_else(|| "当前没有已创建的视频剪辑会话，请先在视频剪辑页导入视频。".to_owned())
}

fn compute_plan_diff(prev: Option<&EditPlan>, next: &EditPlan) -> Value {
    let mut changes: Vec<String> = Vec::new();
    let (from_version, prev_dur) = if let Some(p) = prev {
        if p.style != next.style {
            changes.push(format!("节奏 {:?} → {:?}", p.style, next.style));
        }
        if p.aspect_ratio != next.aspect_ratio {
            changes.push(format!("画幅 {:?} → {:?}", p.aspect_ratio, next.aspect_ratio));
        }
        if p.caption_preset != next.caption_preset {
            changes.push(format!("字幕 {:?} → {:?}", p.caption_preset, next.caption_preset));
        }
        let added_cuts = next.stats.manual_cuts.saturating_sub(p.stats.manual_cuts);
        let restored = p.stats.manual_cuts.saturating_sub(next.stats.manual_cuts);
        if added_cuts > 0 {
            changes.push(format!("新增手动删词 {added_cuts} 个"));
        }
        if restored > 0 {
            changes.push(format!("恢复删词 {restored} 个"));
        }
        if p.stats.filler_cuts != next.stats.filler_cuts {
            changes.push(format!("口癖删除 {} → {}", p.stats.filler_cuts, next.stats.filler_cuts));
        }
        if p.stats.retake_cuts != next.stats.retake_cuts {
            changes.push(format!("重录删除 {} → {}", p.stats.retake_cuts, next.stats.retake_cuts));
        }
        if p.stats.pause_cuts != next.stats.pause_cuts {
            changes.push(format!("停顿压缩 {} → {}", p.stats.pause_cuts, next.stats.pause_cuts));
        }
        (p.version, p.stats.output_duration_ms)
    } else {
        (0, next.stats.source_duration_ms)
    };
    let delta_ms = next.stats.output_duration_ms as i64 - prev_dur as i64;
    if changes.is_empty() && delta_ms != 0 {
        changes.push(format!("成片时长变化 {:+.2}s", delta_ms as f64 / 1000.0));
    }
    json!({
        "fromVersion": from_version,
        "toVersion": next.version,
        "prevDurationMs": prev_dur,
        "newDurationMs": next.stats.output_duration_ms,
        "deltaMs": delta_ms,
        "changes": changes,
    })
}

async fn list_sessions(State(state): State<VideoStudioState>) -> Response {
    let sessions = list_session_summaries(&state).await;
    let plan_ids: Vec<String> = sessions.iter().map(|s| s.plan_id.clone()).collect();
    Json(json!({ "success": true, "planIds": plan_ids, "sessions": sessions })).into_response()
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
        updated_at_ms: chrono::Utc::now().timestamp_millis(),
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
    record.updated_at_ms = chrono::Utc::now().timestamp_millis();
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
            "description": "Trigger hardware export of the active EditPlan version on the Android Media3 exporter and optionally return output-timeline SRT captions.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "planId": { "type": "string", "description": "Optional video editing session plan ID (defaults to latest)." },
                    "resolution": { "type": "string", "enum": ["1080p", "720p", "source"] },
                    "includeSrt": { "type": "boolean" }
                }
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
            "undo" => {
                let plan_id = match resolve_target_plan_id(state, &args).await {
                    Ok(pid) => pid,
                    Err(err) => return mcp_tool_text(id, err, true),
                };
                let mut record = match load_or_get_session(state, &plan_id).await {
                    Ok(Some(r)) => r,
                    Ok(None) => return mcp_tool_text(id, format!("Session not found: {plan_id}"), true),
                    Err(err) => return mcp_tool_text(id, err, true),
                };
                if record.active_version <= 1 {
                    return mcp_tool_text(id, "当前已是初始版本 v1，无法继续撤回。".to_owned(), true);
                }
                let prev_version = record.active_version;
                let target_version = record
                    .parent_versions
                    .get(prev_version.saturating_sub(1) as usize)
                    .and_then(|v| *v)
                    .unwrap_or_else(|| prev_version.saturating_sub(1))
                    .max(1);
                record.active_version = target_version;
                record.updated_at_ms = chrono::Utc::now().timestamp_millis();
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
                    "revertedFrom": prev_version,
                    "activeVersion": record.active_version,
                    "versionCount": record.versions.len(),
                    "stats": record.active_plan().map(|p| &p.stats),
                });
                mcp_tool_text(id, serde_json::to_string_pretty(&payload).unwrap_or_default(), false)
            }
            "select_version" => {
                let plan_id = match resolve_target_plan_id(state, &args).await {
                    Ok(pid) => pid,
                    Err(err) => return mcp_tool_text(id, err, true),
                };
                let Some(version) = args.get("version").and_then(Value::as_u64).map(|v| v as u32) else {
                    return mcp_tool_text(id, "Missing required argument: version".to_owned(), true);
                };
                let mut record = match load_or_get_session(state, &plan_id).await {
                    Ok(Some(r)) => r,
                    Ok(None) => return mcp_tool_text(id, format!("Session not found: {plan_id}"), true),
                    Err(err) => return mcp_tool_text(id, err, true),
                };
                if version == 0 || (version as usize) > record.versions.len() {
                    return mcp_tool_text(id, format!("Version out of range: {version}"), true);
                }
                record.active_version = version;
                record.updated_at_ms = chrono::Utc::now().timestamp_millis();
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
            let prev_plan = load_or_get_session(state, plan_id)
                .await
                .ok()
                .flatten()
                .and_then(|rec| rec.active_plan().cloned());
            let patch: EditPatch = match serde_json::from_value(args.clone()) {
                Ok(p) => p,
                Err(err) => {
                    return mcp_tool_text(id, format!("Invalid EditPatch arguments: {err}"), true);
                }
            };
            match apply_patch_core(state, plan_id, patch).await {
                Ok(plan) => {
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


#[cfg(test)]
mod tests {
    use super::*;
    use agclio_video_plan::{Token, TokenKind};

    fn test_state(dir: &Path) -> VideoStudioState {
        VideoStudioState {
            home_dir: dir.to_path_buf(),
            store_dir: dir.join(".agclio").join("video-studio"),
            ws_hub: WsHub::new(),
            sessions: Arc::new(Mutex::new(HashMap::new())),
        }
    }

    #[tokio::test]
    async fn mcp_auto_resolves_latest_returns_diff_and_supports_single_call_undo() {
        let dir = tempfile::tempdir().unwrap();
        let state = test_state(dir.path());
        let probe = MediaProbe {
            duration_ms: 8000,
            width: 1080,
            height: 1920,
            fps: 30.0,
            has_audio: true,
            is_hdr: false,
            rotation_degrees: 0,
            file_name: "demo_clip.mp4".to_owned(),
            content_uri: Some("content://demo/1".to_owned()),
        };
        let transcript = Transcript {
            language: "zh".to_owned(),
            tokens: vec![
                Token { id: 1, text: "大家好".to_owned(), start_ms: 100, end_ms: 800, kind: TokenKind::Word, deleted: false, confidence: None, reason: None },
                Token { id: 2, text: "嗯".to_owned(), start_ms: 900, end_ms: 1200, kind: TokenKind::Filler, deleted: false, confidence: None, reason: None },
                Token { id: 3, text: "今天聊聊剪辑".to_owned(), start_ms: 2500, end_ms: 4200, kind: TokenKind::Word, deleted: false, confidence: None, reason: None },
            ],
        };
        let plan = build_plan("vp_test_latest".to_owned(), 1, &probe, &transcript, &EditRequest::default());
        let record = SessionRecord {
            plan_id: "vp_test_latest".to_owned(),
            probe,
            transcript,
            active_version: 1,
            requests: vec![EditRequest::default()],
            versions: vec![plan],
            parent_versions: vec![None],
            updated_at_ms: 1_700_000_000_000,
        };
        save_session(&state, &record).await.unwrap();

        let latest_resp = handle_mcp_tool(&state, json!(1), "video_session", json!({ "action": "latest" })).await;
        let latest_bytes = axum::body::to_bytes(latest_resp.into_body(), 1024 * 1024).await.unwrap();
        let latest_v: Value = serde_json::from_slice(&latest_bytes).unwrap();
        let latest_text = latest_v["result"]["content"][0]["text"].as_str().unwrap();
        assert!(latest_text.contains("vp_test_latest"));
        assert!(latest_text.contains("demo_clip.mp4"));

        let plan_resp = handle_mcp_tool(
            &state,
            json!(2),
            "video_plan",
            json!({ "style": "tight", "captionPreset": "bold_card", "addCutTokenIds": [1] }),
        )
        .await;
        let plan_bytes = axum::body::to_bytes(plan_resp.into_body(), 1024 * 1024).await.unwrap();
        let plan_v: Value = serde_json::from_slice(&plan_bytes).unwrap();
        let plan_payload: Value = serde_json::from_str(plan_v["result"]["content"][0]["text"].as_str().unwrap()).unwrap();
        assert_eq!(plan_payload["version"].as_u64(), Some(2));
        assert_eq!(plan_payload["diff"]["fromVersion"].as_u64(), Some(1));
        assert_eq!(plan_payload["diff"]["toVersion"].as_u64(), Some(2));
        assert!(!plan_payload["diff"]["changes"].as_array().unwrap().is_empty());

        let undo_resp = handle_mcp_tool(&state, json!(3), "video_session", json!({ "action": "undo" })).await;
        let undo_bytes = axum::body::to_bytes(undo_resp.into_body(), 1024 * 1024).await.unwrap();
        let undo_v: Value = serde_json::from_slice(&undo_bytes).unwrap();
        let undo_payload: Value = serde_json::from_str(undo_v["result"]["content"][0]["text"].as_str().unwrap()).unwrap();
        assert_eq!(undo_payload["revertedFrom"].as_u64(), Some(2));
        assert_eq!(undo_payload["activeVersion"].as_u64(), Some(1));
    }
}
