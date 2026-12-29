//! Local Video Studio service & 7-tool MCP server (`/api/mcp/video`).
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
use std::collections::{BTreeMap, HashMap};
use std::fs;
use std::hash::{BuildHasher, Hasher};
use std::io;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, AtomicUsize, Ordering};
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
mod mcp;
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
mod storyboard;
mod transcribe;
mod trends;
#[cfg(test)]
mod tests;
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
        if version <= 1 { return None; }
        self.parent_versions.get((version - 1) as usize).copied().flatten().or(Some(version - 1))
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
struct VideoStudioState {
    home_dir: PathBuf,
    store_dir: PathBuf,
    ws_hub: WsHub,
    sessions: Arc<Mutex<HashMap<String, SessionRecord>>>,
    mutations: Arc<Mutex<HashMap<String, Arc<Mutex<()>>>>>,
    trends_lock: Arc<Mutex<()>>,
    bgm_lock: Arc<Mutex<()>>,
    host_requests: Option<HostRequests>,
    jobs: jobs::ExportJobs,
    host_work: Arc<AtomicUsize>,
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

pub(super) fn routes<S: Clone + Send + Sync + 'static>(home_dir: PathBuf, ws_hub: WsHub, host_requests: Option<HostRequests>, host_work: Arc<AtomicUsize>) -> Router<S> {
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
        mutations: Arc::new(Mutex::new(HashMap::new())),
        trends_lock: Arc::new(Mutex::new(())),
        bgm_lock: Arc::new(Mutex::new(())),
        host_requests,
        jobs: jobs::ExportJobs::default(),
        host_work,
    };

    Router::new()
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
            "/api/video/sessions/{plan_id}/plan",
            post(apply_plan_patch).layer(DefaultBodyLimit::max(MAX_MCP_BODY_BYTES)),
        )
        .route(
            "/api/video/sessions/{plan_id}/version/{version}",
            get(get_version).post(select_version),
        )
        .route("/api/video/sessions/{plan_id}/undo", post(undo_version))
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
fn ensure_builtin_skill(
    home_dir: &Path,
    skill_name: &str,
    content: &str,
    marker: &str,
) -> io::Result<PathBuf> {
    let skills_root = home_dir.join(".agclio").join("skills");
    fs::create_dir_all(&skills_root)?;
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
    let edit_path = ensure_builtin_skill(
        home_dir,
        "video-edit",
        BUILTIN_VIDEO_SKILL_MD,
        BUILTIN_SKILL_MARKER,
    )?;
    let _ = ensure_builtin_skill(
        home_dir,
        "video-trend",
        BUILTIN_TREND_SKILL_MD,
        BUILTIN_TREND_SKILL_MARKER,
    );
    Ok(edit_path)
}

fn persist_record_blocking(store_dir: &Path, record: &SessionRecord) -> io::Result<()> {
    use std::io::Write;
    fs::create_dir_all(store_dir)?;
    let target = store_dir.join(format!("{}.json", record.plan_id));
    let tmp = store_dir.join(format!(".{}.{}.tmp", record.plan_id, generate_plan_id()));
    let result = (|| -> io::Result<()> {
        let mut file = fs::OpenOptions::new().write(true).create_new(true).open(&tmp)?;
        serde_json::to_writer(&mut file, record).map_err(io::Error::other)?;
        file.flush()?;
        file.sync_all()?;
        fs::rename(&tmp, &target)?;
        Ok(())
    })();
    if result.is_err() { let _ = fs::remove_file(&tmp); }
    result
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
        // A completed mutation may have published while the disk read ran.
        return Ok(Some(guard.entry(plan_id.to_owned()).or_insert(rec).clone()));
    }
    Ok(None)
}

async fn save_session(state: &VideoStudioState, record: SessionRecord) -> Result<(), String> {
    let store_dir = state.store_dir.clone();
    // Keep memory on the last committed version until the atomic disk write finishes.
    let record = tokio::task::spawn_blocking(move || {
        persist_record_blocking(&store_dir, &record)?;
        Ok::<_, io::Error>(record)
    }).await
        .map_err(|e| format!("Persist task failed: {e}"))?
        .map_err(|e| format!("Failed to persist session: {e}"))?;
    state.sessions.lock().await.insert(record.plan_id.clone(), record);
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
    request: EditRequest,
    plan: EditPlan,
}

fn snapshot(record: &SessionRecord, version: u32) -> Result<PlanSnapshot, EditError> {
    let plan = record.plan(version).cloned()
        .ok_or_else(|| edit_error(StatusCode::NOT_FOUND, format!("Version not found: {version}")))?;
    let request = record.requests.get(version.saturating_sub(1) as usize).cloned()
        .ok_or_else(|| edit_error(StatusCode::INTERNAL_SERVER_ERROR, "Version request not found"))?;
    Ok(PlanSnapshot {
        success: true, plan_id: record.plan_id.clone(), active_version: version,
        version_count: record.versions.len(), parent_version: record.parent(version), request, plan,
    })
}

async fn required_record(state: &VideoStudioState, id: &str) -> Result<SessionRecord, EditError> {
    load_or_get_session(state, id).await.map_err(|e| edit_error(StatusCode::BAD_REQUEST,e))?
        .ok_or_else(|| edit_error(StatusCode::NOT_FOUND, format!("Session not found: {id}")))
}

fn announce_edit(state: &VideoStudioState, plan: &EditPlan) {
    state.ws_hub.broadcast_v1("default", "video.plan.updated", &json!({
        "planId": plan.plan_id, "version": plan.version, "stats": plan.stats,
        "aspectRatio": plan.aspect_ratio, "captionPreset": plan.caption_preset, "style": plan.style,
    }));
}

/// A request owns its per-project transaction until the persisted commit is published.
/// Dropping the HTTP caller cannot release the writer while its blocking disk write is still running.
async fn transact<T: Send + 'static>(
    state: &VideoStudioState, id: &str,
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
        let loaded = load_or_get_session(&state, &id).await.map_err(|e| edit_error(StatusCode::BAD_REQUEST,e))?;
        let (record, snap, extra) = mutate(loaded)?;
        save_session(&state, record).await.map_err(|e| edit_error(StatusCode::INTERNAL_SERVER_ERROR,e))?;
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


async fn add_asset_core(
    state: &VideoStudioState,
    plan_id: &str,
    body: AddAssetBody,
) -> Result<(PlanSnapshot, MediaAsset), EditError> {
    transact(state, plan_id, move |loaded| {
        let mut record = loaded.ok_or_else(|| edit_error(StatusCode::NOT_FOUND, "Session not found"))?;
        let raw_id = body
            .asset_id
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_owned)
            .unwrap_or_else(|| format!("asset_{}", record.assets.len() + 1));
        if raw_id == PRIMARY_ASSET_ID || !valid_plan_id(&raw_id) {
            return Err(edit_error(StatusCode::BAD_REQUEST, "Invalid assetId (must be alphanumeric/_/- and not 'primary')"));
        }
        let asset = MediaAsset {
            asset_id: raw_id.clone(),
            kind: body.kind,
            probe: body.probe,
            label: body.label,
            audio_profile: body.audio_profile,
        };
        if let Some(existing) = record.assets.iter_mut().find(|a| a.asset_id == raw_id) {
            *existing = asset.clone();
        } else {
            record.assets.push(asset.clone());
        }
        if let Some(ref asset_transcript) = body.transcript {
            record.asset_transcripts.insert(raw_id.clone(), asset_transcript.clone());
        }
        if body.use_as_voiceover {
            let parent = record.active_version;
            let mut next_req = record.active_request();
            let vo_patch = EditPatch {
                add_clip_ops: vec![ClipEditOp::SetClipAudio {
                    segment_index: None,
                    volume: Some(0.0),
                    muted: Some(true),
                }],
                remove_audio_track_ids: vec!["voiceover_primary".to_owned()],
                add_audio_tracks: vec![AudioTrackClip {
                    clip_id: "voiceover_primary".to_owned(),
                    asset_id: raw_id.clone(),
                    role: AudioTrackRole::Voiceover,
                    src_start_ms: 0,
                    src_end_ms: (asset.probe.duration_ms > 0).then_some(asset.probe.duration_ms),
                    out_start_ms: 0,
                    out_end_ms: None,
                    volume: 1.0,
                    looping: false,
                    fade_in_ms: 40,
                    fade_out_ms: 80,
                    duck_under_speech: false,
                    word_anchor: None,
                }],
                ..Default::default()
            };
            next_req.apply_patch(vo_patch);
            let next_version = record.versions.len() as u32 + 1;
            let transcript = effective_transcript(&record, &next_req);
            let next_plan = build_plan_with_assets(
                record.plan_id.clone(),
                next_version,
                &record.probe,
                &record.assets,
                transcript,
                &next_req,
            );
            record.requests.push(next_req);
            record.versions.push(next_plan);
            record.parent_versions.resize(next_version.saturating_sub(1) as usize, None);
            record.parent_versions.push(Some(parent));
            record.active_version = next_version;
        } else if let Some(active_plan) = record.versions.iter_mut().find(|p| p.version == record.active_version) {
            if let Some(existing) = active_plan.assets.iter_mut().find(|a| a.asset_id == raw_id) {
                *existing = asset.clone();
            } else {
                if active_plan.assets.is_empty() {
                    active_plan.assets.push(MediaAsset::primary(&record.probe));
                }
                active_plan.assets.push(asset.clone());
            }
            active_plan.stats.asset_count = active_plan.assets.len();
        }
        record.updated_at_ms = chrono::Utc::now().timestamp_millis();
        let snap = snapshot(&record, record.active_version)?;
        Ok((record, snap, asset))
    })
    .await
}

async fn activate_core(state: &VideoStudioState, id: &str, version: Option<u32>) -> Result<(PlanSnapshot, u32), EditError> {
    transact(state, id, move |loaded| {
        let mut record = loaded.ok_or_else(|| edit_error(StatusCode::NOT_FOUND,"Session not found"))?;
        let previous = record.active_version;
        let target = version.or_else(|| record.parent(previous))
            .ok_or_else(|| edit_error(StatusCode::BAD_REQUEST,"Already at initial version"))?;
        let snap = snapshot(&record, target)?;
        record.active_version = target;
        record.updated_at_ms = chrono::Utc::now().timestamp_millis();
        Ok((record, snap, previous))
    }).await
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
struct SessionSummary {
    plan_id: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    title: Option<String>,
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

fn session_summary_from(rec: &SessionRecord) -> SessionSummary {
    let active = rec.active_plan();
    SessionSummary {
        plan_id: rec.plan_id.clone(),
        title: rec.title.clone(),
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
    }
}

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
        let existed_in_mem = state.sessions.lock().await.remove(&id).is_some();
        let store_dir = state.store_dir.clone();
        let id_disk = id.clone();
        let existed_on_disk = tokio::task::spawn_blocking(move || -> io::Result<bool> {
            let json_path = store_dir.join(format!("{id_disk}.json"));
            let removed_json = match fs::remove_file(&json_path) {
                Ok(()) => true,
                Err(e) if e.kind() == io::ErrorKind::NotFound => false,
                Err(e) => return Err(e),
            };
            let sheets_dir = store_dir.join(format!("{id_disk}_sheets"));
            if sheets_dir.exists() {
                match fs::remove_dir_all(&sheets_dir) {
                    Ok(()) => {}
                    Err(e) if e.kind() == io::ErrorKind::NotFound => {}
                    Err(e) => return Err(e),
                }
            }
            Ok(removed_json)
        })
        .await
        .map_err(|e| edit_error(StatusCode::INTERNAL_SERVER_ERROR, format!("Delete task failed: {e}")))?
        .map_err(|e| edit_error(StatusCode::INTERNAL_SERVER_ERROR, format!("Failed to delete session: {e}")))?;

        if !existed_in_mem && !existed_on_disk {
            return Err(edit_error(StatusCode::NOT_FOUND, format!("Session not found: {id}")));
        }
        state.ws_hub.broadcast_v1(
            "default",
            "video.session.deleted",
            &json!({ "planId": id }),
        );
        Ok(())
    })
    .await
    .map_err(|e| edit_error(StatusCode::INTERNAL_SERVER_ERROR, format!("Delete transaction failed: {e}")))?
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
            summaries.push(session_summary_from(&rec));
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
        if p.caption_font_id != next.caption_font_id {
            let label = next.caption_font_id.as_deref().unwrap_or("系统默认");
            changes.push(format!("字幕字体 → {label}"));
        }
        if p.caption_style != next.caption_style {
            changes.push("更新字幕描边与底色样式".to_owned());
        }
        let added_cuts = next.stats.manual_cuts.saturating_sub(p.stats.manual_cuts);
        let restored = p.stats.manual_cuts.saturating_sub(next.stats.manual_cuts);
        if added_cuts > 0 {
            changes.push(format!("新增手动删词 {added_cuts} 个"));
        }
        if restored > 0 {
            changes.push(format!("恢复删词 {restored} 个"));
        }
        if p.stats.manual_range_cuts != next.stats.manual_range_cuts {
            changes.push(format!("时间范围剪切 {} → {}",p.stats.manual_range_cuts,next.stats.manual_range_cuts));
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
        if p.kept_segments.len() != next.kept_segments.len() {
            changes.push(format!("主轨片段 {} → {}", p.kept_segments.len(), next.kept_segments.len()));
        }
        if p.audio_tracks.len() != next.audio_tracks.len() {
            changes.push(format!("独立音轨 {} → {}", p.audio_tracks.len(), next.audio_tracks.len()));
        }
        if p.overlays.len() != next.overlays.len() {
            changes.push(format!("花字贴片 {} → {}", p.overlays.len(), next.overlays.len()));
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

async fn create_session(State(state): State<VideoStudioState>, Json(mut body): Json<CreateSessionBody>) -> Response {
    let plan_id = body.plan_id.unwrap_or_else(generate_plan_id);
    let id = plan_id.clone();
    match transact(&state, &plan_id, move |existing| {
        if existing.is_some() { return Err(edit_error(StatusCode::CONFLICT,"Session already exists")); }
        range_edits::normalize_initial(&mut body.request,body.probe.duration_ms)?;
        let plan = build_plan_with_assets(id.clone(), 1, &body.probe, &body.assets, &body.transcript, &body.request);
        let record = SessionRecord {
            plan_id: id, title: None, probe: body.probe, assets: body.assets, transcript: body.transcript, asset_transcripts: BTreeMap::new(), active_version: 1,
            requests: vec![body.request], versions: vec![plan], parent_versions: vec![None],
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

async fn get_session(State(state): State<VideoStudioState>, AxumPath(plan_id): AxumPath<String>) -> Response {
    match required_record(&state, &plan_id).await.and_then(|r| snapshot(&r,r.active_version)) {
        Ok(snap) => Json(snap).into_response(),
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
    match required_record(&state, &plan_id).await.and_then(|r| snapshot(&r,version)) {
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

async fn select_version(State(state): State<VideoStudioState>, AxumPath((plan_id,version)): AxumPath<(String,u32)>) -> Response {
    match activate_core(&state,&plan_id,Some(version)).await {
        Ok((snap,_)) => Json(snap).into_response(),
        Err(e) => edit_error_response(e),
    }
}

async fn undo_version(State(state): State<VideoStudioState>, AxumPath(plan_id): AxumPath<String>) -> Response {
    match activate_core(&state,&plan_id,None).await {
        Ok((snap,_)) => Json(snap).into_response(),
        Err(e) => edit_error_response(e),
    }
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

#[derive(Deserialize)]
struct VersionQuery { version: Option<u32> }

async fn get_srt(State(state): State<VideoStudioState>, AxumPath(plan_id): AxumPath<String>, Query(query): Query<VersionQuery>) -> Response {
    match required_record(&state,&plan_id).await.and_then(|r| {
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

