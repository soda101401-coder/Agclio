//! Local Video Studio service & 7-tool MCP server (`/api/mcp/video`).
//!
//! Responsibilities:
//! - Maintains immutable versioned `EditPlan v1..vN` sessions on disk under
//!   `<home>/.agclio/video-studio/app.sqlite3` using atomic SQL commits on
//!   `tokio::task::spawn_blocking`; portable draft bundles retain their JSON schema.
//! - Applies incremental `EditPatch` updates on top of the active `EditRequest`
//!   so partial Agent or UI edits never clobber prior cuts or settings.
//! - Exposes REST endpoints for the Android UI and a 4-tool Streamable HTTP
//!   JSON-RPC 2.0 MCP endpoint (`video_inspect`, `video_transcript`, `video_plan`,
//!   `video_export`).
//! - Broadcasts `video.plan.updated` and `video.export.requested` events via `WsHub`.
//! - Safely materializes the built-in `video-edit` skill into `<home>/.agclio/skills/video-edit/SKILL.md`.

use std::collections::hash_map::RandomState;
use std::collections::{BTreeMap, HashMap};
use std::fs;
use std::hash::{BuildHasher, Hasher};
use std::io;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;

use axum::extract::{DefaultBodyLimit, Path as AxumPath, Query, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::routing::{delete, get, post};
use axum::{Json, Router};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use tokio::sync::Mutex;

use agclio_video_plan::{
    build_plan_with_assets, pack_transcript, render_srt, AssetKind, ContactSheetArtifact,
    EditPatch, EditPlan, EditRequest, MediaAsset, MediaProbe, ShotCard, ShotSheet, Transcript,
    PRIMARY_ASSET_ID, AudioProfile, AudioTrackClip, AudioTrackRole, ClipEditOp,
};

use super::mcp_protocol::negotiate_mcp_protocol_version;
use crate::session_runtime::host_requests::HostRequests;
mod activity;
mod mcp;
pub(crate) use mcp::acp_mcp_message;
mod mcp_schema;
mod layout_edits;
use layout_edits::apply_patches_core;
mod jobs;
mod export_options;
use export_options::ExportBody;
mod timeline;
mod range_edits;
mod bgm_catalog;
mod broll_catalog;
mod draft_bundle;
mod sfx_catalog;
mod sticker_catalog;
mod asset_memory;
mod session_store;
mod storyboard;
mod task_diagnostics;
mod workflow_recipes;
mod transcribe;
mod trends;
#[cfg(test)]
mod tests;
#[cfg(test)]
pub(crate) use tests::test_state as mcp_test_state;
use mcp::video_mcp;
use super::ws_hub::WsHub;

const BUILTIN_VIDEO_SKILL_MD: &str = include_str!("../../../../docs/skills/video-edit/SKILL.md");
const BUILTIN_SKILL_MARKER: &str = "<!-- agclio-builtin-skill: video-edit -->";
const BUILTIN_TREND_SKILL_MD: &str = include_str!("../../../../docs/skills/video-trend/SKILL.md");
const BUILTIN_TREND_SKILL_MARKER: &str = "<!-- agclio-builtin-skill: video-trend -->";
const MAX_SESSION_BODY_BYTES: usize = 16 * 1024 * 1024;
const MAX_MCP_BODY_BYTES: usize = 2 * 1024 * 1024;

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SessionRecord {
    pub plan_id: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub title: Option<String>,
    pub probe: MediaProbe,
    #[serde(default)]
    pub assets: Vec<MediaAsset>,
    pub transcript: Transcript,
    #[serde(default, skip_serializing_if = "BTreeMap::is_empty")]
    pub asset_transcripts: BTreeMap<String, Transcript>,
    pub active_version: u32,
    pub requests: Vec<EditRequest>,
    pub versions: Vec<EditPlan>,
    #[serde(default)]
    pub parent_versions: Vec<Option<u32>>,
    #[serde(default, skip_serializing_if="Vec::is_empty")]
    pub redo_versions: Vec<u32>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub shot_cards: Vec<ShotCard>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub shot_sheet: Option<ShotSheet>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub contact_sheets: Vec<ContactSheetArtifact>,
    #[serde(default)]
    pub updated_at_ms: i64,
}

impl SessionRecord {
    fn plan(&self, version: u32) -> Option<&EditPlan> {
        self.versions.iter().find(|p| p.version == version)
    }

    fn parent(&self, version: u32) -> Option<u32> {
        parent_at(&self.parent_versions, version)
    }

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
pub(crate) struct VideoStudioState {
    home_dir: PathBuf,
    workspace_root: PathBuf,
    store_dir: PathBuf,
    ws_hub: WsHub,
    sessions: Arc<Mutex<HashMap<String, Arc<SessionRecord>>>>,
    mutations: Arc<Mutex<HashMap<String, Arc<Mutex<()>>>>>,
    trends_lock: Arc<Mutex<()>>,
    bgm_lock: Arc<Mutex<()>>,
    asset_memory_lock: Arc<Mutex<()>>,
    host_requests: Option<HostRequests>,
    jobs: jobs::ExportJobs,
    activities: activity::VideoActivities,
    host_work: crate::session_runtime::work_admission::NativeWorkAdmission,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct CreateSessionBody {
    #[serde(default)]
    plan_id: Option<String>,
    probe: MediaProbe,
    #[serde(default)]
    assets: Vec<MediaAsset>,
    transcript: Transcript,
    #[serde(default)]
    request: EditRequest,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct RenameSessionBody {
    #[serde(default)]
    title: Option<String>,
}

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct AddAssetBody {
    #[serde(default)]
    pub(super) dub_version: Option<u32>,
    #[serde(default)]
    pub(super) asset_id: Option<String>,
    #[serde(default)]
    pub(super) kind: AssetKind,
    pub(super) probe: MediaProbe,
    #[serde(default)]
    pub(super) label: Option<String>,
    #[serde(default)]
    pub(super) transcript: Option<Transcript>,
    #[serde(default)]
    pub(super) use_as_voiceover: bool,
    #[serde(default)]
    pub(super) audio_profile: Option<AudioProfile>,
}

pub(super) fn routes<S: Clone + Send + Sync + 'static>(home_dir: PathBuf, workspace_root: PathBuf, ws_hub: WsHub, host_requests: Option<HostRequests>, host_work: crate::session_runtime::work_admission::NativeWorkAdmission) -> (Router<S>, VideoStudioState) {
    let store_dir = home_dir.join(".agclio").join("video-studio");
    let skill_home = home_dir.clone();
    // Provision the built-in `video-edit` skill asynchronously off the Tokio worker thread.
    tokio::task::spawn_blocking(move || {
        let _ = ensure_builtin_video_skill(&skill_home);
    });

    let state = VideoStudioState {
        home_dir,
        workspace_root,
        store_dir,
        ws_hub,
        sessions: Arc::new(Mutex::new(HashMap::new())),
        mutations: Arc::new(Mutex::new(HashMap::new())),
        trends_lock: Arc::new(Mutex::new(())),
        bgm_lock: Arc::new(Mutex::new(())),
        asset_memory_lock: Arc::new(Mutex::new(())),
        host_requests,
        jobs: jobs::ExportJobs::default(),
        activities: Default::default(),
        host_work,
    };

    (Router::new()
        .route(
            "/api/video/sessions",
            get(list_sessions).post(create_session).layer(DefaultBodyLimit::max(MAX_SESSION_BODY_BYTES)),
        )
        .route(
            "/api/video/sessions/{plan_id}",
            get(get_session).patch(rename_session).delete(delete_session),
        )
        .route(
            "/api/video/sessions/{plan_id}/bundle",
            get(draft_bundle::export_bundle_http),
        )
        .route(
            "/api/video/sessions/bundle/import",
            post(draft_bundle::import_bundle_http).layer(DefaultBodyLimit::max(MAX_SESSION_BODY_BYTES)),
        )
        .route(
            "/api/video/sessions/{plan_id}/assets",
            post(add_session_asset).layer(DefaultBodyLimit::max(MAX_SESSION_BODY_BYTES)),
        )
        .route(
            "/api/video/sessions/{plan_id}/assets/{asset_id}",
            axum::routing::patch(rename_session_asset).delete(remove_session_asset),
        )
        .route(
            "/api/video/asset-memory",
            get(list_asset_memory).delete(clear_asset_memory),
        )
        .route(
            "/api/video/asset-memory/{fingerprint}",
            axum::routing::delete(delete_asset_memory_entry),
        )
        .route(
            "/api/video/sessions/{plan_id}/plan",
            post(apply_plan_patch).layer(DefaultBodyLimit::max(MAX_MCP_BODY_BYTES)),
        )
        .route(
            "/api/video/sessions/{plan_id}/version/{version}",
            get(get_version).post(select_version),
        )
        .route("/api/video/sessions/{plan_id}/undo", post(undo_version))
        .route("/api/video/sessions/{plan_id}/redo", post(redo_version))
        .route("/api/video/sessions/{plan_id}/transcript", get(get_packed_transcript))
        .route("/api/video/sessions/{plan_id}/srt", get(get_srt))
        .route("/api/video/sessions/{plan_id}/storyboard", get(storyboard::get_storyboard_http))
        .route(
            "/api/video/sessions/{plan_id}/storyboard/shots",
            post(storyboard::upsert_shots_http).layer(DefaultBodyLimit::max(MAX_MCP_BODY_BYTES)),
        )
        .route(
            "/api/video/sessions/{plan_id}/storyboard/sheet",
            post(storyboard::set_sheet_http).layer(DefaultBodyLimit::max(MAX_MCP_BODY_BYTES)),
        )
        .route(
            "/api/video/sessions/{plan_id}/storyboard/compile",
            post(storyboard::compile_sheet_http),
        )
        .route(
            "/api/video/sessions/{plan_id}/storyboard/contact-sheets",
            get(storyboard::get_contact_sheets_http)
                .post(storyboard::save_contact_sheets_http)
                .layer(DefaultBodyLimit::max(MAX_SESSION_BODY_BYTES)),
        )
        .route(
            "/api/video/sessions/{plan_id}/export",
            post(request_export).layer(DefaultBodyLimit::max(MAX_MCP_BODY_BYTES)),
        )
        .route("/api/video/jobs/claim", post(jobs::claim))
        .route("/api/video/jobs/{job_id}", get(jobs::status))
        .route("/api/video/jobs/{job_id}/finish", post(jobs::finish))
        .route("/api/video/jobs/{job_id}/cancel", post(jobs::cancel))
        .route(
            "/api/video/trends",
            get(trends::http_list_trends)
                .post(trends::http_capture_trend)
                .layer(DefaultBodyLimit::max(MAX_SESSION_BODY_BYTES)),
        )
        .route("/api/video/trends/{snapshot_id}", delete(trends::http_delete_trend))
        .route("/api/video/bgm", get(bgm_catalog::http_list_bgm).post(bgm_catalog::http_upsert_bgm))
        .route("/api/video/bgm/{asset_id}", delete(bgm_catalog::http_delete_bgm))
        .route("/api/video/skill/sync", post(sync_builtin_skill))
        .route(
            "/api/mcp/video",
            post(video_mcp).layer(DefaultBodyLimit::max(MAX_MCP_BODY_BYTES)),
        )
        .with_state(state.clone()), state)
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

/// Safely materializes `<skills_root>/<skill_name>/SKILL.md` without following symlinks
/// or overwriting user-customized copies that removed our managed header marker.
fn ensure_builtin_skill_at(
    skills_root: &Path,
    skill_name: &str,
    content: &str,
    marker: &str,
) -> io::Result<PathBuf> {
    fs::create_dir_all(skills_root)?;
    if fs::symlink_metadata(&skills_root)?.file_type().is_symlink() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "Refusing to write built-in skill through symlinked skills directory",
        ));
    }

    let skill_dir = skills_root.join(skill_name);
    if let Ok(meta) = fs::symlink_metadata(&skill_dir) {
        if meta.file_type().is_symlink() || !meta.is_dir() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("Refusing to write built-in skill through redirected {skill_name} path"),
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
        if existing == content || !existing.contains(marker) {
            return Ok(target);
        }
    }

    let tmp = skill_dir.join(".SKILL.md.tmp");
    fs::write(&tmp, content)?;
    fs::rename(&tmp, &target)?;
    Ok(target)
}

pub(crate) fn ensure_builtin_video_skill(home_dir: &Path) -> io::Result<PathBuf> {
    let primary_root = home_dir.join(".agclio").join("skills");
    let edit_path = ensure_builtin_skill_at(
        &primary_root,
        "video-edit",
        BUILTIN_VIDEO_SKILL_MD,
        BUILTIN_SKILL_MARKER,
    )?;
    let _ = ensure_builtin_skill_at(
        &primary_root,
        "video-trend",
        BUILTIN_TREND_SKILL_MD,
        BUILTIN_TREND_SKILL_MARKER,
    );

    // Mirror built-in skills to universal `.agents/skills` and any already-present native CLI roots
    // (never following symlinks or overwriting user-customized copies without our header marker).
    let mut mirror_roots = vec![home_dir.join(".agents").join("skills")];
    for cli_dir in [".claude", ".codex"] {
        let base = home_dir.join(cli_dir);
        if fs::symlink_metadata(&base)
            .map(|m| m.is_dir() && !m.file_type().is_symlink())
            .unwrap_or(false)
        {
            mirror_roots.push(base.join("skills"));
        }
    }
    for root in mirror_roots {
        let _ = ensure_builtin_skill_at(
            &root,
            "video-edit",
            BUILTIN_VIDEO_SKILL_MD,
            BUILTIN_SKILL_MARKER,
        );
        let _ = ensure_builtin_skill_at(
            &root,
            "video-trend",
            BUILTIN_TREND_SKILL_MD,
            BUILTIN_TREND_SKILL_MARKER,
        );
    }

    Ok(edit_path)
}

fn load_record_blocking(store_dir: &Path, plan_id: &str) -> io::Result<Option<SessionRecord>> {
    session_store::load(store_dir, plan_id)
}

// A reader takes an immutable, committed snapshot without cloning historical versions.
async fn load_or_get_shared_session(
    state: &VideoStudioState,
    plan_id: &str,
) -> Result<Option<Arc<SessionRecord>>, String> {
    if !valid_plan_id(plan_id) {
        return Err("Invalid plan_id".to_owned());
    }
    {
        let guard = state.sessions.lock().await;
        if let Some(rec) = guard.get(plan_id) {
            return Ok(Some(rec.clone()));
        }
    }
    // A cold reader must not publish a record that was just logically deleted.
    // Warm reads remain lock-free with respect to the per-project writer.
    let lock={
        let mut locks=state.mutations.lock().await;
        locks.entry(plan_id.to_owned()).or_insert_with(||Arc::new(Mutex::new(()))).clone()
    };
    let _write=lock.lock().await;
    load_or_get_shared_session_locked(state,plan_id).await
}

async fn load_or_get_shared_session_locked(
    state:&VideoStudioState,plan_id:&str,
)->Result<Option<Arc<SessionRecord>>,String>{
    if let Some(rec)=state.sessions.lock().await.get(plan_id).cloned(){return Ok(Some(rec));}
    let store_dir = state.store_dir.clone();
    let id = plan_id.to_owned();
    let loaded = tokio::task::spawn_blocking(move || load_record_blocking(&store_dir, &id))
        .await
        .map_err(|e| format!("Load task failed: {e}"))?
        .map_err(|e| format!("Failed to read session: {e}"))?;
    if let Some(rec) = loaded {
        let mut guard = state.sessions.lock().await;
        // A completed mutation may have published while the disk read ran.
        return Ok(Some(guard.entry(plan_id.to_owned()).or_insert_with(|| Arc::new(rec)).clone()));
    }
    Ok(None)
}

// Writers retain the existing isolated mutable copy and only publish after the durable commit.
async fn load_or_get_session(
    state: &VideoStudioState,
    plan_id: &str,
) -> Result<Option<SessionRecord>, String> {
    Ok(load_or_get_shared_session(state, plan_id).await?.map(|record| (*record).clone()))
}

#[cfg(test)]
async fn save_session(state: &VideoStudioState, record: SessionRecord) -> Result<(), String> {
    save_session_with_policy(state, record, None, false).await
}

async fn save_session_with_policy(state: &VideoStudioState, record: SessionRecord,
    expected:Option<session_store::Stamp>, replace:bool) -> Result<(), String> {
    let store_dir = state.store_dir.clone();
    // Keep memory on the last committed version until the atomic disk write finishes.
    let record = tokio::task::spawn_blocking(move || {
        session_store::persist(&store_dir, &record, expected, replace)?;
        Ok::<_, io::Error>(record)
    }).await
        .map_err(|e| format!("Persist task failed: {e}"))?
        .map_err(|e| format!("Failed to persist session: {e}"))?;
    state.sessions.lock().await.insert(record.plan_id.clone(), Arc::new(record));
    Ok(())
}

type EditError = (StatusCode, String);
fn edit_error(status: StatusCode, text: impl Into<String>) -> EditError { (status, text.into()) }
fn edit_error_response((status, message): EditError) -> Response {
    (status, Json(json!({"success":false,"error":message}))).into_response()
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
struct PlanSnapshot {
    success: bool,
    plan_id: String,
    active_version: u32,
    version_count: usize,
    parent_version: Option<u32>,
    redo_version: Option<u32>,
    request: EditRequest,
    plan: EditPlan,
}

fn parent_at(parents: &[Option<u32>], version: u32) -> Option<u32> {
    if version <= 1 { return None; }
    parents.get((version - 1) as usize).copied().flatten().or(Some(version - 1))
}
impl PlanSnapshot {
    fn from_selected(id: &str, active: u32, version_count: usize, parents: &[Option<u32>], redo: &[u32],
        plan: EditPlan, request: EditRequest) -> Self {
        let version = plan.version;
        Self {
            success: true, plan_id: id.to_owned(), active_version: version,
            redo_version: redo.last().copied().filter(|v| active == version && parent_at(parents, *v) == Some(version)),
            version_count, parent_version: parent_at(parents, version), request, plan,
        }
    }
}

fn snapshot(record: &SessionRecord, version: u32) -> Result<PlanSnapshot, EditError> {
    let plan = record.plan(version).cloned()
        .ok_or_else(|| edit_error(StatusCode::NOT_FOUND, format!("Version not found: {version}")))?;
    let request = record.requests.get(version.saturating_sub(1) as usize).cloned()
        .ok_or_else(|| edit_error(StatusCode::INTERNAL_SERVER_ERROR, "Version request not found"))?;
    Ok(PlanSnapshot::from_selected(&record.plan_id, record.active_version, record.versions.len(),
        &record.parent_versions, &record.redo_versions, plan, request))
}

async fn required_record(state: &VideoStudioState, id: &str) -> Result<SessionRecord, EditError> {
    load_or_get_session(state, id).await.map_err(|e| edit_error(StatusCode::BAD_REQUEST,e))?
        .ok_or_else(|| edit_error(StatusCode::NOT_FOUND, format!("Session not found: {id}")))
}

async fn required_shared_record(state: &VideoStudioState, id: &str) -> Result<Arc<SessionRecord>, EditError> {
    load_or_get_shared_session(state, id).await.map_err(|e| edit_error(StatusCode::BAD_REQUEST,e))?
        .ok_or_else(|| edit_error(StatusCode::NOT_FOUND, format!("Session not found: {id}")))
}

fn announce_edit(state: &VideoStudioState, plan: &EditPlan) {
    state.ws_hub.broadcast_v1("default", "video.plan.updated", &json!({
        "planId": plan.plan_id, "version": plan.version, "stats": plan.stats,
        "aspectRatio": plan.aspect_ratio, "captionPreset": plan.caption_preset, "style": plan.style,
    }));
}

fn announce_activity(
    state: &VideoStudioState,
    plan_id: &str,
    phase: &str,
    running: bool,
    version: Option<u32>,
    output_duration_ms: Option<u64>,
) {
    let mut payload = json!({
        "planId": plan_id,
        "phase": phase,
        "running": running,
        "tsMs": chrono::Utc::now().timestamp_millis(),
    });
    if let Some(v) = version {
        payload["version"] = json!(v);
    }
    if let Some(dur) = output_duration_ms {
        payload["outputDurationMs"] = json!(dur);
    }
    state.ws_hub.broadcast_v1("default", "video.activity.updated", &payload);
}

/// A request owns its per-project transaction until the persisted commit is published.
/// Dropping the HTTP caller cannot release the writer while its blocking disk write is still running.
async fn transact<T: Send + 'static>(
    state: &VideoStudioState, id: &str,
    mutate: impl FnOnce(Option<SessionRecord>) -> Result<(SessionRecord, PlanSnapshot, T), EditError> + Send + 'static,
) -> Result<(PlanSnapshot, T), EditError> {
    transact_with_policy(state,id,false,mutate).await
}

async fn transact_with_policy<T: Send + 'static>(
    state: &VideoStudioState, id: &str, replace:bool,
    mutate: impl FnOnce(Option<SessionRecord>) -> Result<(SessionRecord, PlanSnapshot, T), EditError> + Send + 'static,
) -> Result<(PlanSnapshot, T), EditError> {
    if !valid_plan_id(id) { return Err(edit_error(StatusCode::BAD_REQUEST,"Invalid planId")); }
    let state = state.clone();
    let id = id.to_owned();
    tokio::spawn(async move {
        let lock = {
            let mut locks = state.mutations.lock().await;
            locks.entry(id.clone()).or_insert_with(|| Arc::new(Mutex::new(()))).clone()
        };
        let _write = lock.lock().await;
        let previous = if replace {
            let dir=state.store_dir.clone();
            let owner=id.clone();
            tokio::task::spawn_blocking(move || session_store::load_for_restore(&dir,&owner))
                .await.map_err(|e|edit_error(StatusCode::INTERNAL_SERVER_ERROR,e.to_string()))?
                .map_err(|e|edit_error(StatusCode::BAD_REQUEST,e.to_string()))?.map(Arc::new)
        } else {
            load_or_get_shared_session_locked(&state, &id).await.map_err(|e| edit_error(StatusCode::BAD_REQUEST,e))?
        };
        let expected=previous.as_deref().map(session_store::Stamp::of);
        let (record, snap, extra) = mutate(previous.as_deref().cloned())?;
        if record.plan_id != id || (!replace && previous.as_ref().is_some_and(|old|
            !record.versions.starts_with(&old.versions) || !record.requests.starts_with(&old.requests))) {
            return Err(edit_error(StatusCode::CONFLICT,"Ordinary edits cannot rewrite committed video versions"));
        }
        save_session_with_policy(&state, record, expected, replace).await.map_err(|e| edit_error(StatusCode::INTERNAL_SERVER_ERROR,e))?;
        announce_edit(&state, &snap.plan);
        Ok((snap,extra))
    }).await.map_err(|e| edit_error(StatusCode::INTERNAL_SERVER_ERROR, format!("Edit transaction failed: {e}")))?
}

async fn apply_patch_core(
    state: &VideoStudioState, plan_id: &str, patch: EditPatch,
) -> Result<(PlanSnapshot, Option<EditPlan>), EditError> {
    layout_edits::commit_patches(state, plan_id, vec![patch], false).await
}

pub(super) fn effective_transcript<'a>(
    record: &'a SessionRecord,
    req: &EditRequest,
) -> &'a Transcript {
    if let Some(vo) = req
        .audio_tracks
        .iter()
        .find(|t| t.role == AudioTrackRole::Voiceover && t.volume > 0.01)
    {
        if let Some(t) = record.asset_transcripts.get(&vo.asset_id) {
            if !t.tokens.is_empty() {
                return t;
            }
        }
    }
    &record.transcript
}


mod summaries;
use summaries::*;
mod assets;
mod dubbing;
use assets::{add_asset_core, remove_asset_core, rename_asset_core};

mod history;
use history::*;

async fn rename_session_core(
    state: &VideoStudioState,
    plan_id: &str,
    raw_title: Option<String>,
) -> Result<SessionSummary, EditError> {
    let cleaned = raw_title
        .map(|s| s.trim().chars().take(80).collect::<String>())
        .filter(|s| !s.is_empty());
    let (_, summary) = transact(state, plan_id, move |loaded| {
        let mut record = loaded
            .ok_or_else(|| edit_error(StatusCode::NOT_FOUND, "Session not found"))?;
        record.title = cleaned;
        record.updated_at_ms = chrono::Utc::now().timestamp_millis();
        let snap = snapshot(&record, record.active_version)?;
        let summary = session_summary_from(&record);
        Ok((record, snap, summary))
    })
    .await?;
    Ok(summary)
}

async fn delete_session_core(
    state: &VideoStudioState,
    plan_id: &str,
) -> Result<(), EditError> {
    if !valid_plan_id(plan_id) {
        return Err(edit_error(StatusCode::BAD_REQUEST, "Invalid planId"));
    }
    let state = state.clone();
    let id = plan_id.to_owned();
    tokio::spawn(async move {
        let lock = {
            let mut locks = state.mutations.lock().await;
            locks
                .entry(id.clone())
                .or_insert_with(|| Arc::new(Mutex::new(())))
                .clone()
        };
        let _write = lock.lock().await;
        let store_dir=state.store_dir.clone();
        let id_disk=id.clone();
        let existed_on_disk=tokio::task::spawn_blocking(move || session_store::delete(&store_dir,&id_disk))
            .await.map_err(|e|edit_error(StatusCode::INTERNAL_SERVER_ERROR,e.to_string()))?
            .map_err(|e|edit_error(StatusCode::INTERNAL_SERVER_ERROR,format!("Failed to delete session: {e}")))?;
        // Once the SQL deletion commits, a cleanup error must never leave a live cached draft.
        let existed_in_mem=state.sessions.lock().await.remove(&id).is_some();
        let dir=state.store_dir.clone();
        let id_disk=id.clone();
        let cleanup=tokio::task::spawn_blocking(move ||->io::Result<()>{
            if !matches!(id_disk.as_str(),"trends"|"bgm_library"|"video_asset_memory"|"video_workflow_recipes"|"broll_config") {
                match fs::remove_file(dir.join(format!("{id_disk}.json"))) {
                    Ok(())=>{}, Err(e) if e.kind()==io::ErrorKind::NotFound=>{}, Err(e)=>return Err(e),
                }
            }
            match fs::remove_dir_all(dir.join(format!("{id_disk}_sheets"))) {
                Ok(())=>{},Err(e) if e.kind()==io::ErrorKind::NotFound=>{},Err(e)=>return Err(e),
            }
            Ok(())
        }).await;
        if existed_on_disk || existed_in_mem {
            state.ws_hub.broadcast_v1("default","video.session.deleted",&json!({"planId":id}));
        }
        cleanup.map_err(|e|edit_error(StatusCode::INTERNAL_SERVER_ERROR,format!("Draft deleted; cleanup task failed: {e}")))?
            .map_err(|e|edit_error(StatusCode::INTERNAL_SERVER_ERROR,format!("Draft deleted; file cleanup failed: {e}")))?;

        if !existed_in_mem && !existed_on_disk {
            return Err(edit_error(StatusCode::NOT_FOUND, format!("Session not found: {id}")));
        }
        Ok(())
    })
    .await
    .map_err(|e| edit_error(StatusCode::INTERNAL_SERVER_ERROR, format!("Delete transaction failed: {e}")))?
}

async fn resolve_target_plan_id(state: &VideoStudioState, args: &Value) -> Result<String, String> {
    if let Some(raw) = args.get("planId").and_then(Value::as_str).map(str::trim) {
        if !raw.is_empty() && raw != "latest" {
            return Ok(raw.to_owned());
        }
    }
    let listing = list_session_summaries(state).await?;
    if listing.sessions.is_empty() && !listing.import_errors.is_empty() {
        return Err("Legacy video drafts need explicit recovery; list sessions for details".to_owned());
    }
    listing.sessions
        .into_iter()
        .next()
        .map(|s| s.plan_id)
        .ok_or_else(|| "当前没有已创建的视频剪辑会话，请先在视频剪辑页导入视频。".to_owned())
}

mod plan_diff;
use plan_diff::compute_plan_diff;

async fn list_sessions(State(state): State<VideoStudioState>) -> Response {
    match list_session_summaries(&state).await {
        Ok(listing) => {
            let plan_ids:Vec<String>=listing.sessions.iter().map(|s|s.plan_id.clone()).collect();
            Json(json!({"success":true,"planIds":plan_ids,"sessions":listing.sessions,"importErrors":listing.import_errors})).into_response()
        }
        Err(error)=>edit_error_response(edit_error(StatusCode::INTERNAL_SERVER_ERROR,error)),
    }
}

async fn create_session(State(state): State<VideoStudioState>, Json(mut body): Json<CreateSessionBody>) -> Response {
    let plan_id = body.plan_id.unwrap_or_else(generate_plan_id);
    let id = plan_id.clone();
    match transact(&state, &plan_id, move |existing| {
        if existing.is_some() { return Err(edit_error(StatusCode::CONFLICT,"Session already exists")); }
        range_edits::normalize_initial(&mut body.request,body.probe.duration_ms)?;
        let plan = build_plan_with_assets(id.clone(), 1, &body.probe, &body.assets, &body.transcript, &body.request);
        let record = SessionRecord {
            plan_id: id, title: None, probe: body.probe, assets: body.assets, transcript: body.transcript, asset_transcripts: BTreeMap::new(), active_version: 1,
            requests: vec![body.request], versions: vec![plan], parent_versions: vec![None], redo_versions: vec![],
            shot_cards: Vec::new(),
            shot_sheet: None,
            contact_sheets: Vec::new(),
            updated_at_ms: chrono::Utc::now().timestamp_millis(),
        };
        let snap = snapshot(&record, 1)?;
        Ok((record,snap,()))
    }).await {
        Ok((snap,())) => Json(snap).into_response(),
        Err(e) => edit_error_response(e),
    }
}

async fn add_session_asset(
    State(state): State<VideoStudioState>,
    AxumPath(plan_id): AxumPath<String>,
    Json(body): Json<AddAssetBody>,
) -> Response {
    match add_asset_core(&state, &plan_id, body).await {
        Ok((snap, asset)) => Json(json!({
            "success": true,
            "planId": snap.plan_id,
            "activeVersion": snap.active_version,
            "versionCount": snap.version_count,
            "parentVersion": snap.parent_version,
            "plan": snap.plan,
            "request": snap.request,
            "asset": asset,
            "assets": snap.plan.assets,
        }))
        .into_response(),
        Err(e) => edit_error_response(e),
    }
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct RenameAssetBody {
    label: Option<String>,
}

#[derive(Debug, Deserialize, Default)]
struct RemoveAssetQuery {
    #[serde(default)]
    force: bool,
}

async fn rename_session_asset(
    State(state): State<VideoStudioState>,
    AxumPath((plan_id, asset_id)): AxumPath<(String, String)>,
    Json(body): Json<RenameAssetBody>,
) -> Response {
    match rename_asset_core(&state, &plan_id, &asset_id, body.label).await {
        Ok((snap, asset)) => Json(json!({
            "success": true,
            "planId": snap.plan_id,
            "activeVersion": snap.active_version,
            "versionCount": snap.version_count,
            "parentVersion": snap.parent_version,
            "plan": snap.plan,
            "request": snap.request,
            "asset": asset,
            "assets": snap.plan.assets,
        }))
        .into_response(),
        Err(e) => edit_error_response(e),
    }
}

async fn remove_session_asset(
    State(state): State<VideoStudioState>,
    AxumPath((plan_id, asset_id)): AxumPath<(String, String)>,
    axum::extract::Query(query): axum::extract::Query<RemoveAssetQuery>,
) -> Response {
    match remove_asset_core(&state, &plan_id, &asset_id, query.force).await {
        Ok((snap, removed_refs)) => Json(json!({
            "success": true,
            "planId": snap.plan_id,
            "activeVersion": snap.active_version,
            "versionCount": snap.version_count,
            "parentVersion": snap.parent_version,
            "plan": snap.plan,
            "request": snap.request,
            "assets": snap.plan.assets,
            "removedReferences": removed_refs,
        }))
        .into_response(),
        Err(e) => edit_error_response(e),
    }
}

async fn list_asset_memory(State(state): State<VideoStudioState>) -> Response {
    match asset_memory::list_entries(&state).await {
        Ok(entries) => Json(json!({
            "success": true,
            "count": entries.len(),
            "maxEntries": 512,
            "entries": entries,
        }))
        .into_response(),
        Err(e) => edit_error_response(e),
    }
}

async fn delete_asset_memory_entry(
    State(state): State<VideoStudioState>,
    AxumPath(fingerprint): AxumPath<String>,
) -> Response {
    match asset_memory::delete_entry(&state, &fingerprint).await {
        Ok(deleted) => Json(json!({
            "success": true,
            "fingerprint": fingerprint,
            "deleted": deleted,
        }))
        .into_response(),
        Err(e) => edit_error_response(e),
    }
}

async fn clear_asset_memory(State(state): State<VideoStudioState>) -> Response {
    match asset_memory::clear_entries(&state).await {
        Ok(cleared) => Json(json!({
            "success": true,
            "cleared": cleared,
        }))
        .into_response(),
        Err(e) => edit_error_response(e),
    }
}

async fn get_session(State(state): State<VideoStudioState>, AxumPath(plan_id): AxumPath<String>) -> Response {
    match session_store::read_projection::required_snapshot(&state, &plan_id, None).await {
        Ok(snap) => {
            let (phase, running) = state.activities.current(&plan_id);
            let mut value = json!(snap);
            value["activity"] = json!({"phase": phase, "running": running});
            Json(value).into_response()
        }
        Err(e) => edit_error_response(e),
    }
}

async fn rename_session(
    State(state): State<VideoStudioState>,
    AxumPath(plan_id): AxumPath<String>,
    Json(body): Json<RenameSessionBody>,
) -> Response {
    match rename_session_core(&state, &plan_id, body.title).await {
        Ok(session) => Json(json!({ "success": true, "session": session })).into_response(),
        Err(e) => edit_error_response(e),
    }
}

async fn delete_session(
    State(state): State<VideoStudioState>,
    AxumPath(plan_id): AxumPath<String>,
) -> Response {
    match delete_session_core(&state, &plan_id).await {
        Ok(()) => Json(json!({ "success": true, "planId": plan_id, "deleted": true })).into_response(),
        Err(e) => edit_error_response(e),
    }
}

async fn get_version(State(state): State<VideoStudioState>, AxumPath((plan_id, version)): AxumPath<(String,u32)>) -> Response {
    match session_store::read_projection::required_snapshot(&state, &plan_id, Some(version)).await {
        Ok(snap) => Json(snap).into_response(),
        Err(e) => edit_error_response(e),
    }
}

async fn apply_plan_patch(State(state): State<VideoStudioState>, AxumPath(plan_id): AxumPath<String>, Json(patch): Json<EditPatch>) -> Response {
    match apply_patch_core(&state,&plan_id,patch).await {
        Ok((snap,_)) => Json(snap).into_response(),
        Err(e) => edit_error_response(e),
    }
}

async fn get_packed_transcript(
    State(state): State<VideoStudioState>,
    AxumPath(plan_id): AxumPath<String>,
) -> Response {
    match load_or_get_shared_session(&state, &plan_id).await {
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

#[derive(Deserialize)]
struct VersionQuery { version: Option<u32> }

async fn get_srt(State(state): State<VideoStudioState>, AxumPath(plan_id): AxumPath<String>, Query(query): Query<VersionQuery>) -> Response {
    match required_shared_record(&state,&plan_id).await.and_then(|r| {
        r.plan(query.version.unwrap_or(r.active_version)).map(|p| render_srt(&p.captions))
            .ok_or_else(|| edit_error(StatusCode::NOT_FOUND,"Version not found"))
    }) {
        Ok(srt) => (StatusCode::OK, [(axum::http::header::CONTENT_TYPE, "text/plain; charset=utf-8")], srt).into_response(),
        Err(e) => edit_error_response(e),
    }
}

async fn request_export(State(state): State<VideoStudioState>, AxumPath(plan_id): AxumPath<String>, Json(body): Json<ExportBody>) -> Response {
    match jobs::enqueue(&state, &plan_id, body).await {
        Ok(job) => Json(jobs::queued_response(&job)).into_response(),
        Err(e) => edit_error_response(e),
    }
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

