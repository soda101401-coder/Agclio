//! Unified v2 gateway for local WebPreview session tracking, DeepSeek (DSH)
//! peak/off-peak pricing windows, and plugin/extension marketplace cache &
//! installed state under `<home_dir>/.agclio/`.

use crate::session_runtime::{design_preview::Target, err_response, host_requests::{HostRequest, HostRequests}, store::SessionStore, types::SessionKey};
use sha2::{Digest, Sha256};
use super::storage::{reply_err, resolve_profile, write_json_atomic, ProfileLocks};

#[path = "extensions_marketplace.rs"]
mod marketplace;
#[path = "extensions_dsh_pricing.rs"]
mod dsh_pricing;
pub use dsh_pricing::{DshPricingEstimate, DshPricingWindow, PerMillionRates};
pub(crate) use dsh_pricing::{evaluate_pricing_window, evaluate_pricing_window_checked, normalize_pricing_currency, resolve_model_pricing, ModelPricingTable};
use dsh_pricing::get_dsh_pricing;
use axum::{
    extract::{DefaultBodyLimit, Query, State},
    http::{HeaderMap, StatusCode},
    response::{IntoResponse, Response},
    routing::get,
    Json, Router,
};
use chrono::Utc;
use reqwest::Client;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::{
    collections::HashMap,
    fs, io,
    path::{Path, PathBuf},
    sync::{Arc, Mutex},
    time::{Duration, Instant},
};
use url::Url;

const MAX_BODY_BYTES: usize = 1024 * 1024;
const MAX_WEBPREVIEW_SESSIONS: usize = 32;
// "Active" means an attached renderer renewed its lease, not that the CLI/dev server is ready.
const WEBPREVIEW_LEASE: Duration = Duration::from_secs(24);
fn default_viewport() -> String {
    "mobile".to_owned()
}

fn default_color_scheme() -> String {
    "system".to_owned()
}

fn default_network_sim() -> String {
    "normal".to_owned()
}

fn now_ms() -> i64 {
    Utc::now().timestamp_millis()
}

fn invalid_input(msg: impl Into<String>) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidInput, msg.into())
}

#[derive(Clone)]
struct ExtensionsGatewayState {
    home_dir: PathBuf,
    locks: ProfileLocks,
    http: Arc<Client>,
    session_store: SessionStore,
    preview_leases: Arc<Mutex<HashMap<String, PreviewLease>>>,
}

impl ExtensionsGatewayState {
    #[cfg(test)]
    fn new(home_dir: PathBuf) -> Self {
        Self::with_session_store(home_dir, SessionStore::new())
    }

    fn with_session_store(home_dir: PathBuf, session_store: SessionStore) -> Self {
        let http = Client::builder()
            .timeout(Duration::from_secs(12))
            .user_agent("Agclio-LocalBridge/2.0")
            .build()
            .unwrap_or_else(|_| Client::new());
        Self {
            home_dir,
            locks: ProfileLocks::new(),
            http: Arc::new(http),
            session_store,
            preview_leases: Arc::default(),
        }
    }

    fn dev_preview_resolver(&self) -> DevPreviewResolver {
        DevPreviewResolver { store: self.session_store.clone(), leases: self.preview_leases.clone() }
    }

    fn webpreview_path(&self, profile: &str) -> PathBuf {
        self.home_dir
            .join(".agclio")
            .join("webpreview")
            .join(format!("{profile}.json"))
    }

    fn marketplace_cache_path(&self, source: &str) -> PathBuf {
        self.home_dir
            .join(".agclio")
            .join("marketplace")
            .join(format!("cache_{source}.json"))
    }
}

pub(crate) fn routes<S: Clone + Send + Sync + 'static>(
    home_dir: PathBuf,
    session_store: SessionStore,
    host: Option<HostRequests>,
) -> Router<S> {
    let state = ExtensionsGatewayState::with_session_store(home_dir, session_store);
    if let Some(host) = host {
        host.attach_dev_preview(state.dev_preview_resolver());
    }
    routes_with_state(state)
}

fn routes_with_state<S: Clone + Send + Sync + 'static>(state: ExtensionsGatewayState) -> Router<S> {
    Router::new()
        .route(
            "/api/v2/webpreview/sessions",
            get(list_webpreview_sessions)
                .post(webpreview_command)
                .delete(delete_webpreview_session)
                .layer(DefaultBodyLimit::max(MAX_BODY_BYTES)),
        )
        .route("/api/v2/dsh/pricing", get(get_dsh_pricing))
        .route(
            "/api/v2/extensions/marketplace",
            get(marketplace::get_marketplace),
        )
        .with_state(state)
}

// ============================================================================
// 1. WebPreview Sessions (/api/v2/webpreview/sessions)
// ============================================================================

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct WebPreviewSession {
    pub id: String,
    pub url: String,
    pub port: Option<u16>,
    #[serde(default)]
    pub title: String,
    #[serde(default = "default_viewport")]
    pub viewport: String,
    #[serde(default)]
    pub active: bool,
    #[serde(default)]
    pub attached: bool,
    #[serde(default)]
    pub console_errors: u32,
    #[serde(default)]
    pub network_errors: u32,
    #[serde(default)]
    pub hmr_status: String,
    #[serde(default = "default_color_scheme")]
    pub color_scheme: String,
    #[serde(default = "default_network_sim")]
    pub network_sim: String,
    #[serde(default)]
    pub label: Option<String>,
    #[serde(default)]
    pub runtime_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    owner: Option<Target>,
    #[serde(default)]
    revision: u64,
    #[serde(default)]
    pub created_at_ms: i64,
    #[serde(default)]
    pub updated_at_ms: i64,
}

#[derive(Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
struct WebPreviewQuery {
    #[serde(default)]
    active_only: bool,
    #[serde(default)]
    id: Option<String>,
    #[serde(default)]
    all: bool,
}

// Reuse the scoped design verifier; a URL or port is never an owner.
#[derive(Debug, Deserialize)]
#[serde(tag = "action", rename_all = "camelCase", rename_all_fields = "camelCase", deny_unknown_fields)]
enum WebPreviewCommand {
    Inspect { target: Target },
    Attach { target: Target, expected_revision: u64, url: String, title: String, viewport: String },
    Renew { target: Target, revision: u64 },
    Detach { target: Target, revision: u64 },
}

#[derive(Clone, Copy)]
struct PreviewLease {
    revision: u64,
    expires: Instant,
}

/// Read-only handle to the *same* live renderer lease table held by the gateway.
#[derive(Clone)]
pub(crate) struct DevPreviewResolver {
    store: SessionStore,
    leases: Arc<Mutex<HashMap<String, PreviewLease>>>,
}

pub(crate) struct DevPreviewBinding {
    target: Target,
    id: String,
    revision: u64,
}

impl DevPreviewBinding {
    pub(crate) fn wire(&self) -> Value {
        json!({"id":self.id,"revision":self.revision})
    }
}

impl DevPreviewResolver {
    pub(crate) fn resolve(&self, request: &HostRequest) -> Option<DevPreviewBinding> {
        let key = SessionKey::validated(request.profile.clone(), request.provider,
            request.conversation_id.clone()?).ok()?;
        let target = Target::from_native(&self.store, &key, request.runtime_id.as_deref()?)?;
        let id = scoped_id(&target);
        let revision = self.active_revision(&target, &id)?;
        Some(DevPreviewBinding { target, id, revision })
    }

    fn active_revision(&self, target: &Target, id: &str) -> Option<u64> {
        let leases = self.leases.lock().unwrap_or_else(|e| e.into_inner());
        let lease = leases.get(id)?;
        (lease.expires > Instant::now() && target.is_current(&self.store)).then_some(lease.revision)
    }

    pub(crate) fn is_current(&self, binding: &DevPreviewBinding) -> bool {
        self.active_revision(&binding.target, &binding.id) == Some(binding.revision)
    }
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct WebPreviewStore {
    #[serde(default)]
    sessions: Vec<WebPreviewSession>,
    #[serde(default)]
    revision: u64,
    #[serde(default)]
    updated_at_ms: i64,
}

fn read_webpreview_store(path: &Path) -> io::Result<WebPreviewStore> {
    match fs::read(path) {
        Ok(bytes) => serde_json::from_slice(&bytes).map_err(io::Error::other),
        Err(err) if err.kind() == io::ErrorKind::NotFound => Ok(WebPreviewStore::default()),
        Err(err) => Err(err),
    }
}

fn normalize_preview_url(raw: &str, explicit_port: Option<u16>) -> io::Result<(String, Option<u16>)> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Err(invalid_input("url is required"));
    }
    let with_scheme = if trimmed.starts_with("http://") || trimmed.starts_with("https://") {
        trimmed.to_owned()
    } else if trimmed.starts_with(':') {
        format!("http://127.0.0.1{trimmed}")
    } else {
        format!("http://{trimmed}")
    };
    let mut parsed =
        Url::parse(&with_scheme).map_err(|err| invalid_input(format!("invalid url: {err}")))?;
    if !matches!(parsed.scheme(), "http" | "https") {
        return Err(invalid_input("only http and https preview urls are supported"));
    }
    if let Some(port) = explicit_port {
        if port == 0 {
            return Err(invalid_input("port must be between 1 and 65535"));
        }
        parsed
            .set_port(Some(port))
            .map_err(|_| invalid_input("cannot set port on preview url"))?;
    }
    let host = parsed
        .host_str()
        .ok_or_else(|| invalid_input("preview url must include a host"))?;
    if !matches!(host, "localhost" | "127.0.0.1" | "0.0.0.0" | "::1" | "[::1]") {
        return Err(invalid_input(
            "webpreview sessions only allow loopback hosts (localhost, 127.0.0.1, 0.0.0.0, ::1)",
        ));
    }
    if !parsed.username().is_empty() || parsed.password().is_some() || parsed.port() == Some(0) {
        return Err(invalid_input("invalid loopback preview authority"));
    }
    parsed.set_query(None);
    parsed.set_fragment(None);
    let resolved_port = parsed.port().or(explicit_port);
    Ok((parsed.to_string(), resolved_port))
}

fn scoped_id(target: &Target) -> String {
    // Digest input is the complete, canonically serialized target, not a truncated port/hash.
    let scope = serde_json::to_vec(target).expect("target serialization is infallible");
    format!("preview-{}", hex::encode(Sha256::digest(scope)))
}

fn stale_preview() -> Response {
    (StatusCode::CONFLICT, Json(json!({"success":false,"error":"Preview ownership changed or expired"}))).into_response()
}

fn preview_receipt(id: &str, revision: u64, active: bool, profile: &str) -> Response {
    Json(json!({"success":true,"id":id,"revision":revision,"active":active,"profile":profile})).into_response()
}

fn project_preview_sessions(state: &ExtensionsGatewayState, sessions: Vec<WebPreviewSession>) -> Vec<WebPreviewSession> {
    let leases = state.preview_leases.lock().unwrap_or_else(|e| e.into_inner());
    let now = Instant::now();
    sessions.into_iter().map(|mut item| {
        // Legacy or restarted records are history only, even if old JSON says "active".
        item.active = leases.get(&item.id).is_some_and(|lease| {
            lease.expires > now && lease.revision == item.revision &&
                item.owner.as_ref().is_some_and(|owner| owner.is_current(&state.session_store))
        });
        item.attached = item.active;
        item
    }).collect()
}

async fn list_webpreview_sessions(
    State(state): State<ExtensionsGatewayState>,
    headers: HeaderMap,
    Query(query): Query<WebPreviewQuery>,
) -> Response {
    let profile = match resolve_profile(&headers) {
        Ok(p) => p,
        Err(err) => return reply_err(err),
    };
    let lock = state.locks.for_profile(&profile);
    let _guard = lock.read().await;
    let path = state.webpreview_path(&profile);
    let loaded = match tokio::task::spawn_blocking(move || read_webpreview_store(&path)).await {
        Ok(res) => res,
        Err(err) => return reply_err(io::Error::other(err)),
    };
    match loaded {
        Ok(store) => {
            let sessions: Vec<_> = project_preview_sessions(&state, store.sessions)
                .into_iter().filter(|item| !query.active_only || item.active).collect();
            Json(json!({
                "success": true,
                "profile": profile,
                "sessions": sessions,
                "updatedAtMs": store.updated_at_ms,
            }))
            .into_response()
        }
        Err(err) => reply_err(err),
    }
}

async fn webpreview_command(
    State(state): State<ExtensionsGatewayState>,
    headers: HeaderMap,
    Json(command): Json<WebPreviewCommand>,
) -> Response {
    let target = match &command {
        WebPreviewCommand::Inspect { target }
        | WebPreviewCommand::Attach { target, .. }
        | WebPreviewCommand::Renew { target, .. }
        | WebPreviewCommand::Detach { target, .. } => target,
    };
    if let Err(err) = target.verify(&state.session_store, &headers) {
        return err_response(err);
    }
    let profile = match resolve_profile(&headers) {
        Ok(profile) if profile == target.profile => profile,
        // A command must carry exactly the canonical profile once; do not use untrusted paths.
        _ => return reply_err(invalid_input("missing or noncanonical preview profile")),
    };
    let profile = profile.as_str();
    let id = scoped_id(target);
    let lock = state.locks.for_profile(profile);
    let _guard = lock.write().await;
    if !target.is_current(&state.session_store) {
        return stale_preview();
    }

    // Renewal never creates an attachment or touches disk, nor does it extend an expired lease.
    if let WebPreviewCommand::Renew { revision, .. } = &command {
        let mut leases = state.preview_leases.lock().unwrap_or_else(|e| e.into_inner());
        let Some(lease) = leases.get_mut(&id) else { return stale_preview(); };
        let now = Instant::now();
        if lease.revision != *revision || lease.expires <= now {
            return stale_preview();
        }
        lease.expires = now + WEBPREVIEW_LEASE;
        return preview_receipt(&id, *revision, true, profile);
    }

    let path = state.webpreview_path(profile);
    let read_path = path.clone();
    let mut store = match tokio::task::spawn_blocking(move || read_webpreview_store(&read_path)).await {
        Ok(Ok(s)) => s,
        Ok(Err(err)) => return reply_err(err),
        Err(err) => return reply_err(io::Error::other(err)),
    };
    let existing = store.sessions.iter().position(|item| item.id == id && item.owner.as_ref() == Some(target));
    // An absent row is versioned by the inventory watermark. An old attach cannot recreate a
    // deleted/evicted record after a delayed response, even when the owner is still current.
    let expected = existing.map_or(store.revision, |idx| store.sessions[idx].revision);
    if matches!(&command, WebPreviewCommand::Inspect { .. }) {
        return preview_receipt(&id, expected, false, profile);
    }
    let revision = match store.revision.checked_add(1) {
        Some(next) => next,
        None => return stale_preview(),
    };
    let now = now_ms();
    let mut evicted = Vec::new();
    let attach = match &command {
        WebPreviewCommand::Attach { expected_revision, url, title, viewport, .. } => {
            if *expected_revision != expected {
                return stale_preview();
            }
            let (url, port) = match normalize_preview_url(url, None) {
                Ok(value) => value,
                Err(err) => return reply_err(err),
            };
            if !matches!(viewport.as_str(), "mobile" | "tablet" | "desktop") {
                return reply_err(invalid_input("invalid preview viewport"));
            }
            let created_at_ms = existing.map_or(now, |idx| store.sessions.remove(idx).created_at_ms);
            store.sessions.insert(0, WebPreviewSession {
                id: id.clone(), url, port, title: title.chars().take(256).collect(), viewport: viewport.clone(),
                active: false, attached: false, console_errors: 0, network_errors: 0, hmr_status: String::new(),
                color_scheme: default_color_scheme(), network_sim: default_network_sim(), label: None,
                runtime_id: Some(target.runtime_id.clone()), owner: Some(target.clone()),
                revision, created_at_ms, updated_at_ms: now,
            });
            if store.sessions.len() > MAX_WEBPREVIEW_SESSIONS {
                evicted.extend(store.sessions.drain(MAX_WEBPREVIEW_SESSIONS..).map(|item| item.id));
            }
            true
        }
        WebPreviewCommand::Detach { revision: detached, .. } => {
            let Some(idx) = existing else { return stale_preview(); };
            if *detached != expected {
                return stale_preview();
            }
            store.sessions[idx].revision = revision;
            store.sessions[idx].updated_at_ms = now;
            false
        }
        _ => unreachable!(),
    };
    store.revision = revision;
    store.updated_at_ms = now;
    match tokio::task::spawn_blocking(move || write_json_atomic(&path, &store)).await {
        Ok(Ok(())) => {}
        Ok(Err(err)) => return reply_err(err),
        Err(err) => return reply_err(io::Error::other(err)),
    }
    let mut leases = state.preview_leases.lock().unwrap_or_else(|e| e.into_inner());
    let now = Instant::now();
    leases.retain(|_, lease| lease.expires > now);
    for id in evicted {
        leases.remove(&id);
    }
    if attach {
        if !target.is_current(&state.session_store) {
            leases.remove(&id);
            return stale_preview();
        }
        leases.insert(id.clone(), PreviewLease { revision, expires: now + WEBPREVIEW_LEASE });
    } else {
        leases.remove(&id);
    }
    preview_receipt(&id, revision, attach, profile)
}

async fn delete_webpreview_session(
    State(state): State<ExtensionsGatewayState>,
    headers: HeaderMap,
    Query(query): Query<WebPreviewQuery>,
) -> Response {
    let profile = match resolve_profile(&headers) {
        Ok(p) => p,
        Err(err) => return reply_err(err),
    };
    let target_id = query.id.as_deref().map(str::trim).filter(|s| !s.is_empty());
    if target_id.is_none() && !query.all {
        return reply_err(invalid_input("provide ?id=<sessionId> or ?all=true"));
    }

    let lock = state.locks.for_profile(&profile);
    let _guard = lock.write().await;
    let path = state.webpreview_path(&profile);
    let read_path = path.clone();
    let mut store = match tokio::task::spawn_blocking(move || read_webpreview_store(&read_path)).await {
        Ok(Ok(s)) => s,
        Ok(Err(err)) => return reply_err(err),
        Err(err) => return reply_err(io::Error::other(err)),
    };

    let deleted_ids: Vec<_> = store.sessions.iter()
        .filter(|s| query.all || target_id == Some(s.id.as_str()))
        .map(|s| s.id.clone()).collect();
    let before = store.sessions.len();
    if query.all {
        store.sessions.clear();
    } else if let Some(id) = target_id {
        store.sessions.retain(|s| s.id != id);
    }
    let removed = before.saturating_sub(store.sessions.len());
    store.revision = store.revision.saturating_add(1);
    store.updated_at_ms = now_ms();
    let write_path = path.clone();
    let store_to_save = store.clone();
    match tokio::task::spawn_blocking(move || write_json_atomic(&write_path, &store_to_save)).await {
        Ok(Ok(())) => {}
        Ok(Err(err)) => return reply_err(err),
        Err(err) => return reply_err(io::Error::other(err)),
    }
    {
        let mut leases = state.preview_leases.lock().unwrap_or_else(|e| e.into_inner());
        for id in deleted_ids {
            leases.remove(&id);
        }
    }
    Json(json!({
        "success": true,
        "profile": profile,
        "removed": removed,
        "sessions": project_preview_sessions(&state, store.sessions),
        "updatedAtMs": store.updated_at_ms,
    }))
    .into_response()
}

#[cfg(test)]
#[path = "extensions_webpreview_tests.rs"]
mod preview_tests;

#[cfg(test)]
mod tests {
    use super::*;
    use tempfile::tempdir;

    #[test]
    fn enforces_loopback_and_persists_webpreview_session() {
        let (url, port) = normalize_preview_url("localhost:5173/app", None).unwrap();
        assert_eq!(url, "http://localhost:5173/app");
        assert_eq!(port, Some(5173));
        assert!(normalize_preview_url("https://example.com:8080", None).is_err());

        let dir = tempdir().unwrap();
        let path = dir.path().join("default.json");
        let store = WebPreviewStore {
            sessions: vec![WebPreviewSession {
                id: "port-5173".to_owned(),
                url,
                port,
                title: "Vite".to_owned(),
                viewport: "mobile".to_owned(),
                active: true,
                attached: true,
                console_errors: 0,
                network_errors: 0,
                hmr_status: "connected".to_owned(),
                color_scheme: "system".to_owned(),
                network_sim: "normal".to_owned(),
                label: None,
                runtime_id: None,
                owner: None,
                revision: 0,
                created_at_ms: 1,
                updated_at_ms: 1,
            }],
            revision: 0,
            updated_at_ms: 1,
        };
        write_json_atomic(&path, &store).unwrap();
        let loaded = read_webpreview_store(&path).unwrap();
        assert_eq!(loaded.sessions.len(), 1);
        assert_eq!(loaded.sessions[0].id, "port-5173");
    }
}
