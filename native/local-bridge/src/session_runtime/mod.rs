//! Unified Rust SessionRuntime: single source of truth for sessions, projections,
//! and provider command execution across all clients.

pub mod auth_catalog;
pub mod driver;
pub mod drivers;
pub(crate) mod provider_capabilities;
pub mod screen_view;
pub mod store;
pub mod stream;
pub mod sync;
pub mod types;

#[cfg(test)]
mod tests;

use crate::services::storage::resolve_profile;
use axum::{
    extract::{DefaultBodyLimit, Query, State},
    http::HeaderMap,
    response::{IntoResponse, Response},
    routing::{get, post},
    Json, Router,
};
use driver::{DriverContext, DriverError, ProviderDriver};
use serde::Deserialize;
use serde_json::json;
use std::{
    collections::{hash_map::DefaultHasher, HashMap, VecDeque},
    hash::{Hash, Hasher},
    sync::Arc,
};
use store::SessionStore;
use types::{ProviderId, SessionCommand, SessionKey};

pub(crate) use types::CAPABILITY;

const MAX_COMMAND_BYTES: usize = 64 * 1024 * 1024;
const SESSION_LOCK_SHARDS: usize = 64;
const MAX_IDEMPOTENCY_ENTRIES: usize = 2048;

#[derive(Default)]
struct TxnIdempotencyCache {
    results: HashMap<(SessionKey, String), serde_json::Value>,
    order: VecDeque<(SessionKey, String)>,
}

impl TxnIdempotencyCache {
    fn get(&self, key: &SessionKey, txn_id: &str) -> Option<serde_json::Value> {
        self.results.get(&(key.clone(), txn_id.to_owned())).cloned()
    }

    fn insert(&mut self, key: &SessionKey, txn_id: String, value: serde_json::Value) {
        let cache_key = (key.clone(), txn_id);
        if self.results.insert(cache_key.clone(), value).is_none() {
            self.order.push_back(cache_key);
            while self.order.len() > MAX_IDEMPOTENCY_ENTRIES {
                if let Some(evicted) = self.order.pop_front() {
                    self.results.remove(&evicted);
                }
            }
        }
    }

    fn clear_session(&mut self, key: &SessionKey) {
        self.results.retain(|(k, _), _| k != key);
        self.order.retain(|(k, _)| k != key);
    }
}

fn new_session_locks() -> Arc<Vec<tokio::sync::Mutex<()>>> {
    Arc::new((0..SESSION_LOCK_SHARDS).map(|_| tokio::sync::Mutex::new(())).collect())
}

#[derive(Clone)]
pub struct SessionRuntime {
    store: SessionStore,
    drivers: Arc<HashMap<ProviderId, Arc<dyn ProviderDriver>>>,
    auth: auth_catalog::AuthCatalog,
    shutdown: Option<tokio::sync::watch::Receiver<bool>>,
    session_locks: Arc<Vec<tokio::sync::Mutex<()>>>,
    txn_cache: Arc<std::sync::Mutex<TxnIdempotencyCache>>,
}

impl Default for SessionRuntime {
    fn default() -> Self {
        Self::builder().build()
    }
}

impl SessionRuntime {
    pub fn builder() -> SessionRuntimeBuilder {
        SessionRuntimeBuilder {
            store: SessionStore::new(),
            drivers: HashMap::new(),
            auth: auth_catalog::AuthCatalog::new(),
            shutdown: None,
        }
    }

    pub fn builder_with_home(home_dir: std::path::PathBuf) -> SessionRuntimeBuilder {
        SessionRuntimeBuilder {
            store: SessionStore::with_home_dir(home_dir),
            drivers: HashMap::new(),
            auth: auth_catalog::AuthCatalog::new(),
            shutdown: None,
        }
    }

    #[allow(dead_code)]
    pub fn store(&self) -> &SessionStore {
        &self.store
    }

    pub(crate) fn is_shutting_down(&self) -> bool {
        self.shutdown.as_ref().is_some_and(|rx| *rx.borrow())
    }

    pub(crate) fn session_lock_shard(&self, key: &SessionKey) -> usize {
        let mut hasher = DefaultHasher::new();
        key.hash(&mut hasher);
        (hasher.finish() as usize) % self.session_locks.len()
    }

    async fn lock_session(&self, key: &SessionKey) -> tokio::sync::MutexGuard<'_, ()> {
        let idx = self.session_lock_shard(key);
        self.session_locks[idx].lock().await
    }

    pub(crate) fn lookup_txn(&self, key: &SessionKey, txn_id: &str) -> Option<serde_json::Value> {
        self.txn_cache
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .get(key, txn_id)
    }

    pub(crate) fn record_txn(&self, key: &SessionKey, txn_id: String, result: serde_json::Value) {
        self.txn_cache
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .insert(key, txn_id, result);
    }

    pub(crate) fn clear_txns_for_session(&self, key: &SessionKey) {
        self.txn_cache
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .clear_session(key);
    }

    pub fn driver(&self, provider: ProviderId) -> Result<Arc<dyn ProviderDriver>, DriverError> {
        self.drivers.get(&provider).cloned().ok_or_else(|| {
            DriverError::unavailable(format!("Provider '{provider}' is not registered"))
        })
    }

    pub fn provider_capabilities(
        &self,
        filter: Option<ProviderId>,
    ) -> Vec<types::ProviderCapabilities> {
        let mut out: Vec<types::ProviderCapabilities> = match filter {
            Some(provider) => self
                .drivers
                .get(&provider)
                .map(|d| vec![d.capabilities()])
                .unwrap_or_default(),
            None => self.drivers.values().map(|d| d.capabilities()).collect(),
        };
        out.sort_by(|a, b| a.provider.as_str().cmp(b.provider.as_str()));
        out
    }

    pub fn ingest_native_event(&self, key: &SessionKey, event: &serde_json::Value) {
        match key.provider {
            ProviderId::Codex => drivers::codex_projection::project_codex_bridge_frame(&self.store, &key.profile, event),
            ProviderId::Claude => drivers::claude_projection::project_claude_stream_event(&self.store, key, event),
            ProviderId::Opencode => drivers::opencode_projection::project_opencode_sse_event(&self.store, &key.profile, event),
            ProviderId::Acp => drivers::acp::project_acp_update(&self.store, key, event),
            ProviderId::Agy => drivers::agy::project_agy_event(&self.store, key, event),
            ProviderId::Dsh => drivers::dsh::project_dsh_event(&self.store, key, event),
            ProviderId::Paseo => drivers::paseo::project_paseo_event(&self.store, key, event),
        }
    }

    pub fn routes<S: Clone + Send + Sync + 'static>(&self) -> Router<S> {
        let runtime = self.clone();
        let store = self.store.clone();
        let auth = self.auth.clone();
        Router::new()
            .route("/api/v2/providers", get(list_provider_capabilities))
            .route("/api/v2/sessions", get(list_sessions))
            .route("/api/v2/sessions/snapshot", get(get_snapshot))
            .route("/api/v2/sessions/screen", get(get_screen_view))
            .route(
                "/api/v2/sessions/command",
                post(dispatch_command).layer(DefaultBodyLimit::max(MAX_COMMAND_BYTES)),
            )
            .route(
                "/api/v2/sessions/ingest",
                post(ingest_event).layer(DefaultBodyLimit::max(MAX_COMMAND_BYTES)),
            )
            .with_state(runtime)
            .merge(
                Router::new()
                    .route("/api/v2/sessions/ws", get(stream::serve_ws))
                    .with_state(stream::StreamState {
                        store,
                        shutdown: self.shutdown.clone(),
                    }),
            )
            .merge(auth.routes())
    }
}

pub struct SessionRuntimeBuilder {
    store: SessionStore,
    drivers: HashMap<ProviderId, Arc<dyn ProviderDriver>>,
    auth: auth_catalog::AuthCatalog,
    shutdown: Option<tokio::sync::watch::Receiver<bool>>,
}

impl SessionRuntimeBuilder {
    pub fn store(&self) -> SessionStore {
        self.store.clone()
    }

    pub fn auth_catalog(&self) -> auth_catalog::AuthCatalog {
        self.auth.clone()
    }

    pub fn with_shutdown(mut self, shutdown: tokio::sync::watch::Receiver<bool>) -> Self {
        self.shutdown = Some(shutdown);
        self
    }

    pub fn register_driver(mut self, driver: Arc<dyn ProviderDriver>) -> Self {
        self.drivers.insert(driver.id(), driver);
        self
    }

    pub fn build(self) -> SessionRuntime {
        SessionRuntime {
            store: self.store,
            drivers: Arc::new(self.drivers),
            auth: self.auth,
            shutdown: self.shutdown,
            session_locks: new_session_locks(),
            txn_cache: Arc::new(std::sync::Mutex::new(TxnIdempotencyCache::default())),
        }
    }
}

pub(crate) fn extract_context(headers: &HeaderMap, profile_override: Option<String>) -> Result<DriverContext, DriverError> {
    let profile = match profile_override {
        Some(p) if types::valid_profile(p.trim()) => p.trim().to_owned(),
        Some(_) => return Err(DriverError::bad_request("Invalid profile")),
        None => resolve_profile(headers).map_err(|e| DriverError::bad_request(e.to_string()))?,
    };
    let codex_generation = headers
        .get("x-agclio-codex-generation")
        .and_then(|v| v.to_str().ok())
        .and_then(|s| s.parse::<u64>().ok());
    let opencode_generation = headers
        .get("x-agclio-opencode-generation")
        .and_then(|v| v.to_str().ok())
        .map(str::to_owned);
    let instance_id = headers
        .get("x-agclio-instance-id")
        .and_then(|v| v.to_str().ok())
        .map(str::to_owned);
    Ok(DriverContext {
        profile,
        codex_generation,
        opencode_generation,
        instance_id,
    })
}

pub(crate) fn err_response(err: DriverError) -> Response {
    let mut body = json!({ "success": false, "error": err.message });
    if let Some(outcome) = err.outcome {
        body["outcome"] = json!(outcome);
    }
    (err.status, Json(body)).into_response()
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct ListQuery {
    profile: Option<String>,
    provider: Option<String>,
    conversation_id: Option<String>,
}

async fn list_provider_capabilities(
    State(runtime): State<SessionRuntime>,
    headers: HeaderMap,
    Query(query): Query<ListQuery>,
) -> Response {
    let filter = match query.provider {
        Some(raw) => match ProviderId::parse(&raw) {
            Some(p) => Some(p),
            None => return err_response(DriverError::bad_request("Unsupported provider")),
        },
        None => None,
    };
    let mut providers = runtime.provider_capabilities(filter);
    if let (Some(provider), Some(id)) = (filter, query.conversation_id) {
        let ctx = match extract_context(&headers, query.profile) {
            Ok(ctx) => ctx,
            Err(err) => return err_response(err),
        };
        let key = match SessionKey::validated(ctx.profile, provider, id) {
            Ok(key) => key,
            Err(err) => return err_response(DriverError::bad_request(err)),
        };
        if let (Some(row), Ok(driver)) = (providers.first_mut(), runtime.driver(provider)) {
            if let Some(live) = driver.session_capabilities(&key) {
                *row = live;
            }
        }
    }
    Json(json!({
        "success": true,
        "providers": providers,
    }))
    .into_response()
}

pub(crate) fn enrich_session_summary(store: &SessionStore, summary: &mut types::SessionSummary) {
    let Some(snap) = store.snapshot(&summary.key) else { return };
    let pending = snap.pending_approvals.len();
    summary.pending_approval_count = pending.min(u32::MAX as usize) as u32;
    summary.canonical_meta = snap.canonical_meta.clone();
    if pending > 0 {
        summary.phase = types::RunPhase::WaitingApproval;
        if !summary.native_ext.is_object() {
            summary.native_ext = json!({});
        }
        if let Some(obj) = summary.native_ext.as_object_mut() {
            obj.insert("pendingApprovalCount".into(), json!(pending));
        }
    } else if summary.phase == types::RunPhase::Idle && snap.run_state.phase != types::RunPhase::Idle {
        summary.phase = snap.run_state.phase;
    }
}

async fn list_sessions(
    State(runtime): State<SessionRuntime>,
    headers: HeaderMap,
    Query(query): Query<ListQuery>,
) -> Response {
    let ctx = match extract_context(&headers, query.profile) {
        Ok(c) => c,
        Err(e) => return err_response(e),
    };
    let providers: Vec<ProviderId> = match query.provider {
        Some(raw) => match ProviderId::parse(&raw) {
            Some(p) => vec![p],
            None => return err_response(DriverError::bad_request("Unsupported provider")),
        },
        None => runtime.drivers.keys().copied().collect(),
    };

    let mut sessions = Vec::new();
    for provider in providers {
        if let Ok(driver) = runtime.driver(provider) {
            if let Ok(mut rows) = driver.list_sessions(&ctx).await {
                sessions.append(&mut rows);
            }
        }
    }
    for summary in &mut sessions {
        enrich_session_summary(&runtime.store, summary);
    }
    sessions.sort_by(|a, b| b.updated_at_ms.cmp(&a.updated_at_ms));
    Json(json!({
        "success": true,
        "profile": ctx.profile,
        "sessions": sessions,
    }))
    .into_response()
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct SnapshotQuery {
    profile: Option<String>,
    provider: String,
    conversation_id: String,
}

async fn get_snapshot(
    State(runtime): State<SessionRuntime>,
    headers: HeaderMap,
    Query(query): Query<SnapshotQuery>,
) -> Response {
    let ctx = match extract_context(&headers, query.profile) {
        Ok(c) => c,
        Err(e) => return err_response(e),
    };
    let Some(provider) = ProviderId::parse(&query.provider) else {
        return err_response(DriverError::bad_request("Unsupported provider"));
    };
    let key = match SessionKey::validated(&ctx.profile, provider, query.conversation_id) {
        Ok(k) => k,
        Err(e) => return err_response(DriverError::bad_request(e)),
    };
    let snapshot = runtime.store.snapshot_or_empty(&key);
    Json(json!({ "success": true, "snapshot": snapshot })).into_response()
}

async fn get_screen_view(
    State(runtime): State<SessionRuntime>,
    headers: HeaderMap,
    Query(query): Query<SnapshotQuery>,
) -> Response {
    let ctx = match extract_context(&headers, query.profile) {
        Ok(c) => c,
        Err(e) => return err_response(e),
    };
    let Some(provider) = ProviderId::parse(&query.provider) else {
        return err_response(DriverError::bad_request("Unsupported provider"));
    };
    let key = match SessionKey::validated(&ctx.profile, provider, query.conversation_id) {
        Ok(k) => k,
        Err(e) => return err_response(DriverError::bad_request(e)),
    };
    let snapshot = runtime.store.snapshot_or_empty(&key);
    let caps = runtime
        .driver(provider)
        .ok()
        .map(|d| d.session_capabilities(&key).unwrap_or_else(|| d.capabilities()));
    let screen = screen_view::build_screen_view(&snapshot, caps.as_ref());
    Json(json!({ "success": true, "screen": screen })).into_response()
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct IngestRequest {
    profile: Option<String>,
    provider: ProviderId,
    conversation_id: String,
    event: serde_json::Value,
}

async fn ingest_event(
    State(runtime): State<SessionRuntime>,
    headers: HeaderMap,
    Json(req): Json<IngestRequest>,
) -> Response {
    let ctx = match extract_context(&headers, req.profile) {
        Ok(c) => c,
        Err(e) => return err_response(e),
    };
    let key = match SessionKey::validated(&ctx.profile, req.provider, req.conversation_id) {
        Ok(k) => k,
        Err(e) => return err_response(DriverError::bad_request(e)),
    };
    runtime.ingest_native_event(&key, &req.event);
    let revision = runtime.store.snapshot(&key).map_or(0, |s| s.revision);
    Json(json!({ "success": true, "revision": revision })).into_response()
}

async fn dispatch_command(
    State(runtime): State<SessionRuntime>,
    headers: HeaderMap,
    Json(command): Json<SessionCommand>,
) -> Response {
    if runtime.is_shutting_down() && !matches!(command, SessionCommand::Cancel { .. }) {
        return err_response(DriverError::unavailable("Bridge is shutting down"));
    }
    let ctx = match extract_context(&headers, None) {
        Ok(c) => c,
        Err(e) => return err_response(e),
    };
    match command {
        SessionCommand::Create { provider, params } => {
            let driver = match runtime.driver(provider) {
                Ok(d) => d,
                Err(e) => return err_response(e),
            };
            match driver.create_session(&ctx, params).await {
                Ok(snapshot) => {
                    Json(json!({ "success": true, "snapshot": snapshot })).into_response()
                }
                Err(e) => err_response(e),
            }
        }
        SessionCommand::Resume {
            provider,
            conversation_id,
            params,
        } => {
            let key = match SessionKey::validated(&ctx.profile, provider, conversation_id) {
                Ok(k) => k,
                Err(e) => return err_response(DriverError::bad_request(e)),
            };
            let driver = match runtime.driver(provider) {
                Ok(d) => d,
                Err(e) => return err_response(e),
            };
            let _session_guard = runtime.lock_session(&key).await;
            match driver.resume_session(&ctx, &key, params).await {
                Ok(snapshot) => {
                    Json(json!({ "success": true, "snapshot": snapshot })).into_response()
                }
                Err(e) => err_response(e),
            }
        }
        SessionCommand::Send {
            provider,
            conversation_id,
            input,
            attachments,
            params,
            timeout_ms,
            client_txn_id,
            delivery_mode,
        } => {
            let key = match SessionKey::validated(&ctx.profile, provider, conversation_id) {
                Ok(k) => k,
                Err(e) => return err_response(DriverError::bad_request(e)),
            };
            let driver = match runtime.driver(provider) {
                Ok(d) => d,
                Err(e) => return err_response(e),
            };
            let txn_id = client_txn_id
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty() && s.len() <= 128)
                .map(str::to_owned);
            let _session_guard = runtime.lock_session(&key).await;
            if let Some(ref id) = txn_id {
                if let Some(cached) = runtime.lookup_txn(&key, id) {
                    return Json(json!({
                        "success": true,
                        "result": cached,
                        "deduplicated": true,
                    }))
                    .into_response();
                }
            }
            // Optional Rust-owned lexical memory recall when requested or enabled on params.
            let mut params = params;
            if txn_id.is_some() || delivery_mode.is_some() {
                if params.is_null() {
                    params = json!({});
                }
                if let Some(obj) = params.as_object_mut() {
                    if let Some(ref id) = txn_id {
                        obj.entry("clientTxnId".to_owned()).or_insert_with(|| json!(id));
                    }
                    if let Some(mode) = delivery_mode {
                        obj.entry("deliveryMode".to_owned()).or_insert_with(|| json!(mode));
                    }
                }
            }
            if params
                .get("injectMemory")
                .and_then(|v| v.as_bool())
                .unwrap_or(false)
            {
                if let (Some(sync), Some(text)) = (
                    runtime.store.sync(),
                    input
                        .as_str()
                        .or_else(|| input.get("text").and_then(|v| v.as_str())),
                ) {
                    let project = params
                        .get("cwd")
                        .or_else(|| params.get("project"))
                        .and_then(|v| v.as_str());
                    if let Some(recalled) = sync.recall_memory(project, text) {
                        if let Some(obj) = params.as_object_mut() {
                            obj.insert("recalledMemory".to_owned(), json!(recalled));
                        }
                    }
                }
            }
            match driver
                .submit_turn(&ctx, &key, input, attachments, params, timeout_ms)
                .await
            {
                Ok(result) => {
                    if let Some(id) = txn_id {
                        runtime.record_txn(&key, id, result.clone());
                    }
                    Json(json!({ "success": true, "result": result })).into_response()
                }
                Err(e) => err_response(e),
            }
        }
        SessionCommand::Cancel {
            provider,
            conversation_id,
        } => {
            let key = match SessionKey::validated(&ctx.profile, provider, conversation_id) {
                Ok(k) => k,
                Err(e) => return err_response(DriverError::bad_request(e)),
            };
            let driver = match runtime.driver(provider) {
                Ok(d) => d,
                Err(e) => return err_response(e),
            };
            match driver.cancel_turn(&ctx, &key).await {
                Ok(result) => Json(json!({ "success": true, "result": result })).into_response(),
                Err(e) => err_response(e),
            }
        }
        SessionCommand::Approve {
            provider,
            conversation_id,
            request_id,
            result,
            error,
        } => {
            let key = match SessionKey::validated(&ctx.profile, provider, conversation_id) {
                Ok(k) => k,
                Err(e) => return err_response(DriverError::bad_request(e)),
            };
            let driver = match runtime.driver(provider) {
                Ok(d) => d,
                Err(e) => return err_response(e),
            };
            match driver
                .respond_approval(&ctx, &key, &request_id, result, error)
                .await
            {
                Ok(reply) => Json(json!({ "success": true, "result": reply })).into_response(),
                Err(e) => err_response(e),
            }
        }
        SessionCommand::SetConfig {
            provider,
            conversation_id,
            patch,
        } => {
            let key = match SessionKey::validated(&ctx.profile, provider, conversation_id) {
                Ok(k) => k,
                Err(e) => return err_response(DriverError::bad_request(e)),
            };
            let driver = match runtime.driver(provider) {
                Ok(d) => d,
                Err(e) => return err_response(e),
            };
            let _session_guard = runtime.lock_session(&key).await;
            match driver.set_config(&ctx, &key, patch).await {
                Ok(reply) => Json(json!({ "success": true, "result": reply })).into_response(),
                Err(e) => err_response(e),
            }
        }
        SessionCommand::Delete {
            provider,
            conversation_id,
        } => {
            let key = match SessionKey::validated(&ctx.profile, provider, conversation_id) {
                Ok(k) => k,
                Err(e) => return err_response(DriverError::bad_request(e)),
            };
            let driver = match runtime.driver(provider) {
                Ok(d) => d,
                Err(e) => return err_response(e),
            };
            let _session_guard = runtime.lock_session(&key).await;
            match driver.delete_session(&ctx, &key).await {
                Ok(reply) => {
                    match runtime.store.remove_session(&key) {
                        Ok(()) => {
                            runtime.clear_txns_for_session(&key);
                            Json(json!({ "success": true, "result": reply })).into_response()
                        }
                        Err(error) => err_response(DriverError::internal(format!(
                            "Session delete command completed, but the local session snapshot could not be removed: {error}"
                        ))),
                    }
                }
                Err(e) => err_response(e),
            }
        }
        SessionCommand::Rename {
            provider,
            conversation_id,
            title,
        } => {
            let key = match SessionKey::validated(&ctx.profile, provider, conversation_id) {
                Ok(k) => k,
                Err(e) => return err_response(DriverError::bad_request(e)),
            };
            let driver = match runtime.driver(provider) {
                Ok(d) => d,
                Err(e) => return err_response(e),
            };
            let _session_guard = runtime.lock_session(&key).await;
            match driver.rename_session(&ctx, &key, title.clone()).await {
                Ok(reply) => {
                    runtime.store.apply_delta(
                        &key,
                        types::SessionDelta::NativeExtPatched {
                            patch: json!({ "title": title }),
                        },
                    );
                    if let Some(sync) = runtime.store.sync() {
                        sync.sync_rename(&key, &title);
                    }
                    Json(json!({ "success": true, "result": reply })).into_response()
                }
                Err(e) => err_response(e),
            }
        }
        SessionCommand::Archive {
            provider,
            conversation_id,
            archived,
        } => {
            let key = match SessionKey::validated(&ctx.profile, provider, conversation_id) {
                Ok(k) => k,
                Err(e) => return err_response(DriverError::bad_request(e)),
            };
            let driver = match runtime.driver(provider) {
                Ok(d) => d,
                Err(e) => return err_response(e),
            };
            let _session_guard = runtime.lock_session(&key).await;
            match driver.archive_session(&ctx, &key, archived).await {
                Ok(reply) => {
                    runtime.store.apply_delta(
                        &key,
                        types::SessionDelta::NativeExtPatched {
                            patch: json!({ "archived": archived }),
                        },
                    );
                    if let Some(sync) = runtime.store.sync() {
                        sync.sync_archive(&key, archived);
                    }
                    Json(json!({ "success": true, "result": reply })).into_response()
                }
                Err(e) => err_response(e),
            }
        }
        SessionCommand::Fork {
            provider,
            conversation_id,
            params,
        } => {
            let key = match SessionKey::validated(&ctx.profile, provider, conversation_id) {
                Ok(k) => k,
                Err(e) => return err_response(DriverError::bad_request(e)),
            };
            let driver = match runtime.driver(provider) {
                Ok(d) => d,
                Err(e) => return err_response(e),
            };
            let _session_guard = runtime.lock_session(&key).await;
            match driver.fork_session(&ctx, &key, params).await {
                Ok(snapshot) => {
                    Json(json!({ "success": true, "snapshot": snapshot })).into_response()
                }
                Err(e) => err_response(e),
            }
        }
        SessionCommand::Compact {
            provider,
            conversation_id,
            params,
        } => {
            let key = match SessionKey::validated(&ctx.profile, provider, conversation_id) {
                Ok(k) => k,
                Err(e) => return err_response(DriverError::bad_request(e)),
            };
            let driver = match runtime.driver(provider) {
                Ok(d) => d,
                Err(e) => return err_response(e),
            };
            let _session_guard = runtime.lock_session(&key).await;
            match driver.compact_session(&ctx, &key, params).await {
                Ok(reply) => Json(json!({ "success": true, "result": reply })).into_response(),
                Err(e) => err_response(e),
            }
        }
        SessionCommand::Revert {
            provider,
            conversation_id,
            params,
        } => {
            let key = match SessionKey::validated(&ctx.profile, provider, conversation_id) {
                Ok(k) => k,
                Err(e) => return err_response(DriverError::bad_request(e)),
            };
            let driver = match runtime.driver(provider) {
                Ok(d) => d,
                Err(e) => return err_response(e),
            };
            let _session_guard = runtime.lock_session(&key).await;
            match driver.revert_session(&ctx, &key, params).await {
                Ok(reply) => Json(json!({ "success": true, "result": reply })).into_response(),
                Err(e) => err_response(e),
            }
        }
        SessionCommand::Action {
            provider,
            conversation_id,
            action,
            params,
        } => {
            let key = match SessionKey::validated(&ctx.profile, provider, conversation_id) {
                Ok(k) => k,
                Err(e) => return err_response(DriverError::bad_request(e)),
            };
            let driver = match runtime.driver(provider) {
                Ok(d) => d,
                Err(e) => return err_response(e),
            };
            let _session_guard = runtime.lock_session(&key).await;
            match driver.native_action(&ctx, &key, &action, params).await {
                Ok(reply) => Json(json!({ "success": true, "result": reply })).into_response(),
                Err(e) => err_response(e),
            }
        }
    }
}
