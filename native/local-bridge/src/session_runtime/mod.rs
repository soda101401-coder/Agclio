//! Unified Rust SessionRuntime: single source of truth for sessions, projections,
//! and provider command execution across all clients.

pub mod at_rest_catalog;
mod cold_session_controls;
pub mod provider_defaults;
pub mod auth_catalog;
pub(crate) mod cli_stop_idle;
pub(crate) mod inventory_receipt;
pub(crate) mod residency;
pub mod driver;
pub mod drivers;
pub mod host_requests;
pub(crate) mod shared_mcp_native;
pub(crate) mod provider_capabilities;
mod provider_selection;
mod external_mcp;
pub(crate) mod design_preview;
pub(crate) mod work_admission;
mod queue_projection;
mod draft_controls;
pub mod store;
pub mod stream;
mod history_window;
mod run_directory;
pub mod subagent_types;
pub mod sync;
pub(crate) mod native_history;
pub(crate) mod native_projection;
pub mod markdown_blocks;
pub mod types;
pub(crate) mod voice_turns;
mod scheduled_turn;
pub(crate) mod voice_worker;
mod voice_worker_source;
mod voice_worker_link;
mod turn_receipts;
mod turn_submission;
pub(crate) mod turn_telemetry;
pub(crate) mod first_visible_timing;
mod telemetry_recovery;
mod title_generation;
mod memory_jobs;
mod memory_recall;
mod memory_context_boundary;
mod github_ci;
pub(crate) mod question_intent;
#[cfg(test)]
mod tests;

use crate::services::{storage::resolve_profile,attachment_resources as resources};
use axum::{
    extract::{DefaultBodyLimit, Query, State},
    http::HeaderMap,
    response::{IntoResponse, Response},
    routing::{get, post},
    Json, Router,
};
use driver::{DriverContext, DriverError, ProviderDriver};
use serde::{Deserialize, Serialize};
use serde_json::json;
use std::{
    collections::{hash_map::DefaultHasher, HashMap},
    hash::{Hash, Hasher},
    sync::Arc,
};
use store::SessionStore;
use types::{ProviderId, SessionCommand, SessionKey};

pub(crate) use types::CAPABILITY;

pub(crate) const MAX_COMMAND_BYTES: usize = 64 * 1024 * 1024;
const SESSION_LOCK_SHARDS: usize = 64;
pub(crate) const DEFAULT_IDLE_REAP_SECS: u64 = 180;

/// Host-level CLI runtime lifecycle policy.
/// `OnDemand` (default): wake CLIs silently on send/login and reap idle processes to save RAM.
/// `KeepWarm` (optional): keep resident CLIs warm and skip automatic idle reaping.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum RuntimeLifecycleMode {
    OnDemand,
    KeepWarm,
}

impl Default for RuntimeLifecycleMode {
    fn default() -> Self {
        Self::OnDemand
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RuntimeLifecyclePolicy {
    pub mode: RuntimeLifecycleMode,
    pub idle_reap_secs: u64,
    #[serde(default)] pub strategy:Option<residency::Strategy>,
}

impl RuntimeLifecyclePolicy {
    pub fn from_env() -> Self {
        let mode = match std::env::var("AGCLIO_RUNTIME_LIFECYCLE")
            .unwrap_or_default()
            .trim()
            .to_ascii_lowercase()
            .as_str()
        {
            "keep_warm" | "keepwarm" | "warm" | "resident" => RuntimeLifecycleMode::KeepWarm,
            _ => RuntimeLifecycleMode::OnDemand,
        };
        let env_reap = std::env::var("AGCLIO_IDLE_REAP_SECS")
            .ok()
            .and_then(|v| v.trim().parse::<u64>().ok())
            .filter(|&secs| secs >= 30);
        let idle_reap_secs = match mode {
            RuntimeLifecycleMode::OnDemand => env_reap.unwrap_or(DEFAULT_IDLE_REAP_SECS),
            RuntimeLifecycleMode::KeepWarm => env_reap.unwrap_or(0),
        };
        Self { mode, idle_reap_secs,strategy:None }
    }
}

impl Default for RuntimeLifecyclePolicy {
    fn default() -> Self {
        Self { mode: RuntimeLifecycleMode::OnDemand, idle_reap_secs: DEFAULT_IDLE_REAP_SECS,strategy:None }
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
    at_rest_controls: at_rest_catalog::AtRestControlCatalog,
    provider_defaults: provider_defaults::ProviderDefaultsStore,
    shutdown: Option<tokio::sync::watch::Receiver<bool>>,
    lifecycle: Arc<std::sync::RwLock<RuntimeLifecyclePolicy>>,
    lifecycle_path:Option<std::path::PathBuf>,
    host_work:Option<Arc<dyn Fn()->bool+Send+Sync>>,
    runtime_status: Option<Arc<dyn Fn() -> serde_json::Value + Send + Sync>>,
    host_requests: Option<host_requests::HostRequests>,
    session_locks: Arc<Vec<tokio::sync::Mutex<()>>>,
    turn_receipts: Arc<turn_receipts::TurnReceiptStore>,
    memory_jobs: memory_jobs::MemoryJobs,
    memory_recall: memory_recall::RecallTracker,
    active_work: work_admission::NativeWorkAdmission,
    voice: crate::voice_service::VoiceService,
    workspace_root:Option<std::path::PathBuf>,
    workspace_gate:Arc<tokio::sync::RwLock<()>>,
    team_workspace_leases:Option<Arc<dyn Fn(Option<&str>,&str)->bool+Send+Sync>>,
}

pub(crate) type CommandLease = work_admission::WorkLease;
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
            at_rest_controls: at_rest_catalog::AtRestControlCatalog::new(),
            provider_defaults: provider_defaults::ProviderDefaultsStore::new(),
            shutdown: None,
            lifecycle: Arc::new(std::sync::RwLock::new(RuntimeLifecyclePolicy::default())),lifecycle_path:None,
            runtime_status: None,
            host_requests: None,workspace_root:None,team_workspace_leases:None,host_work:None,
            active_work:Default::default(),
        }
    }

    pub fn builder_with_home(home_dir: std::path::PathBuf) -> SessionRuntimeBuilder {
        Self::builder_with_home_mode(home_dir, false)
    }

    pub fn builder_with_home_async(home_dir: std::path::PathBuf) -> SessionRuntimeBuilder {
        Self::builder_with_home_mode(home_dir, true)
    }

    fn builder_with_home_mode(home_dir: std::path::PathBuf, async_persistence: bool) -> SessionRuntimeBuilder {
        let auth = auth_catalog::AuthCatalog::with_home_dir(home_dir.clone());
        let pricing = crate::services::pricing_catalog::PricingService::new(home_dir.clone());
        let mut store = SessionStore::with_home_dir(home_dir.clone());
        if async_persistence {
            store = store.with_async_persistence();
        }
        let store = store.with_telemetry_services(Some(pricing), Some(auth.clone()));
        SessionRuntimeBuilder {
            store,
            drivers: HashMap::new(),
            auth,
            at_rest_controls: at_rest_catalog::AtRestControlCatalog::with_home_dir(home_dir.clone()),
            provider_defaults: provider_defaults::ProviderDefaultsStore::with_home_dir(home_dir.clone()),
            shutdown: None,
            lifecycle: Arc::new(std::sync::RwLock::new(load_runtime_policy(&home_dir))),lifecycle_path:Some(home_dir.join("runtime-lifecycle-policy.json")),
            runtime_status: None,
            host_requests: None,workspace_root:None,team_workspace_leases:None,host_work:None,
            active_work:Default::default(),
        }
    }

    pub(crate) fn command_lease(&self)->Result<CommandLease,DriverError>{
        self.active_work.acquire().ok_or_else(||DriverError::unavailable("Native runtime is retiring; reconnect"))
    }

    /// Native idle retirement closes admission before any subsequent command
    /// can commit work. The explicit user shutdown remains a separate action.
    pub(crate) fn begin_idle_shutdown(&self, profile: &str, shutdown: &tokio::sync::watch::Sender<bool>) -> bool {
        if !self.active_work.close_if_idle(|| {
            let receipt = self.host_idle_receipt();
            receipt["canRetire"] == true && receipt["profile"].as_str() == Some(profile) &&
                self.host_requests.as_ref().and_then(|h|h.observed_activity()).is_some_and(|a|
                    !a.foreground && !a.external_work && a.profile == profile)
        }) { return false; }
        shutdown.send_replace(true);
        true
    }
    pub(crate) fn independent_host_work(&self)->bool{self.active_work.is_active()||self.auth.has_signing_in()||self.host_requests.as_ref().is_some_and(|b|b.has_pending_work())||self.host_work.as_ref().is_some_and(|f|f())}
    fn host_idle_receipt(&self)->serde_json::Value{
        let activity=self.host_requests.as_ref().and_then(|b|b.observed_activity());let pending=self.host_requests.as_ref().is_some_and(|b|b.has_pending_work());
        let active_sessions=self.store.any_active_work();
        let active_commands=self.active_work.is_active();let team=self.host_work.as_ref().is_some_and(|f|f());let auth=self.auth.has_signing_in();
        let external=activity.as_ref().is_none_or(|a|a.external_work);
        let android=self.host_requests.as_ref().is_some_and(|b|b.has_android_binding());
        // Read the existing selection only to refuse Bridge retirement. Android
        // itself starts/stops native providers; Rust must not decide CLI lifetime.
        let enabled=android && provider_selection::external_enabled(self.store.provider_selection_path()).map_or(true, |p| !p.is_empty());
        let idle=!self.is_shutting_down()&&!pending&&!active_sessions&&!active_commands&&!team&&!auth&&!external;
        json!({"canRelease":idle,"canRetire":idle&&!enabled,"enabledProviderResidency":enabled,"profile":activity.as_ref().map(|a|a.profile.as_str()),"freshHostObservation":activity.is_some(),"pendingHostRequests":pending,"nativeWork":active_sessions||active_commands||auth,"teamWork":team,"externalWork":external})
    }
    pub(crate) fn host_requests_handle(&self)->Option<host_requests::HostRequests>{self.host_requests.clone()}
    pub(crate) async fn workspace_read_guard(&self)->tokio::sync::OwnedRwLockReadGuard<()>{self.workspace_gate.clone().read_owned().await}
    pub(crate) async fn workspace_write_guard(&self)->tokio::sync::OwnedRwLockWriteGuard<()>{self.workspace_gate.clone().write_owned().await}
    pub(crate) fn team_workspace_claimed(&self,runtime_id:Option<&str>,path:&str)->bool{self.team_workspace_leases.as_ref().is_some_and(|check|check(runtime_id,path))}
    pub fn lifecycle_handle(&self) -> Arc<std::sync::RwLock<RuntimeLifecyclePolicy>> {
        self.lifecycle.clone()
    }

    #[allow(dead_code)]
    pub fn store(&self) -> &SessionStore {
        &self.store
    }

    pub(crate) fn is_shutting_down(&self) -> bool {
        self.shutdown.as_ref().is_some_and(|rx| *rx.borrow())
    }

    pub(crate) fn ensure_no_voice_dispatch(&self,key:&SessionKey,ctx:&DriverContext)->Result<(),DriverError>{self.voice.turns.admit_send(&self.store,key,None,ctx)}
    pub(crate) fn session_lock_shard(&self, key: &SessionKey) -> usize {
        let mut hasher = DefaultHasher::new();
        key.hash(&mut hasher);
        (hasher.finish() as usize) % self.session_locks.len()
    }

    pub(crate) async fn lock_session(&self, key: &SessionKey) -> tokio::sync::MutexGuard<'_, ()> {
        let idx = self.session_lock_shard(key);
        self.session_locks[idx].lock().await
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

    #[cfg(test)]
    pub fn ingest_native_event(&self, key: &SessionKey, event: &serde_json::Value) {
        match key.provider {
            ProviderId::Codex => drivers::codex_projection::project_codex_bridge_frame(&self.store, &key.profile, event),
            ProviderId::Claude => drivers::claude_projection::project_claude_stream_event(&self.store, key, event),
            ProviderId::Opencode => drivers::opencode_projection::project_opencode_sse_event(&self.store, &key.profile, event),
            ProviderId::Acp => drivers::acp::project_acp_update(&self.store, key, event),
            ProviderId::Agy => drivers::agy::project_agy_event(&self.store, key, event),
            ProviderId::Dsh => drivers::dsh::project_dsh_event(&self.store, key, event),
        }
    }

    pub fn routes<S: Clone + Send + Sync + 'static>(&self) -> Router<S> {
        let runtime = self.clone();
        self.memory_jobs.start(runtime.clone());
        let store = self.store.clone();
        let auth = self.auth.clone();
        let routes: Router<S> = Router::new()
            .route("/api/v2/providers", get(list_provider_capabilities))
            .route("/api/v2/providers/controls", get(get_provider_controls))
            .route("/api/v2/providers/defaults", get(get_provider_defaults).post(post_provider_defaults))
            .route("/api/v2/providers/opencode/plugins/install",post(install_opencode_plugin))
            .route("/api/v2/auth/status", post(post_provider_auth_status))
            .route("/api/v2/auth/action", post(post_provider_auth_action))
            .route("/api/v2/auth/stream", get(provider_auth_stream))
            .route("/api/v2/providers/stream", get(provider_auth_stream))
            .route("/api/v2/preflight", get(get_preflight))
            .route("/api/v2/runtime/lifecycle", get(get_runtime_lifecycle).post(set_runtime_lifecycle))
            .route("/api/v2/memory/extraction/status", get(memory_jobs::status))
            .route("/api/v2/memory/extraction/test", post(memory_jobs::test))
            .route("/api/v2/sessions", get(list_sessions))
            .route("/api/v2/sessions/snapshot", get(get_snapshot))
            .route("/api/v2/sessions/receipt", post(turn_submission::read_send_receipt).layer(DefaultBodyLimit::max(MAX_COMMAND_BYTES)))
            .route("/api/local/automation/execute", post(scheduled_turn::execute))
            .route("/api/local/external-mcp", post(external_mcp::call))
            .route("/api/local/automation/cancel", post(scheduled_turn::cancel))
            .route("/api/v2/voice/worker/prepare", post(voice_worker::prepare))
            .route("/api/v2/voice/worker/send", post(voice_worker::send))
            .route("/api/v2/voice/worker/source", post(voice_worker::source))
            .route("/api/v2/voice/turn", get(voice_turns::get_turn))
            .route("/api/v2/voice/turn/cancel", post(voice_turns::cancel_turn))
            .route("/api/v2/voice/turn/release", post(voice_turns::release_turn))
            .route("/api/v2/resources", get(get_resources))
            .route("/api/v2/resources/content", get(get_resource_content))
            .route("/api/v2/design/verify", post(design_preview::verify))
            .route(
                "/api/v2/sessions/command",
                post(dispatch_command).layer(DefaultBodyLimit::max(MAX_COMMAND_BYTES)),
            )
            .with_state(runtime)
            .merge(
                Router::new()
                    .route("/api/v2/sessions/ws", get(stream::serve_ws))
                    .with_state(stream::StreamState {
                        runtime: self.clone(),
                        store,
                        auth: auth.clone(),
                        shutdown: self.shutdown.clone(),
                    }),
            )
            .merge(auth.routes())
            .merge(github_ci::routes(self.clone()))
            .merge(provider_selection::routes(self.store.provider_selection_path(),self.host_requests.clone()))
            .merge(crate::services::worktrees::routes(self.clone(),self.workspace_root.clone()))
            .merge(crate::services::comparison::routes(self.clone(),self.workspace_root.clone()))
            .merge(crate::services::shared_mcp::routes(self.host_requests.clone(),self.clone()))
            .merge(crate::services::mcp_oauth::routes())
            .merge(self.voice.routes(self.host_requests.clone()))
            .merge(crate::services::agy_extras::native_extension_routes(
                self.host_requests.clone(),
                self.store.sync().map(|sync| sync.home_dir().clone()),
            ));
        if let Some(broker)=self.host_requests.as_ref(){routes.merge(broker.routes())}else{routes}
    }
}

pub struct SessionRuntimeBuilder {
    active_work:work_admission::NativeWorkAdmission,
    workspace_root:Option<std::path::PathBuf>,
    team_workspace_leases:Option<Arc<dyn Fn(Option<&str>,&str)->bool+Send+Sync>>,
    store: SessionStore,
    drivers: HashMap<ProviderId, Arc<dyn ProviderDriver>>,
    auth: auth_catalog::AuthCatalog,
    at_rest_controls: at_rest_catalog::AtRestControlCatalog,
    provider_defaults: provider_defaults::ProviderDefaultsStore,
    shutdown: Option<tokio::sync::watch::Receiver<bool>>,
    lifecycle: Arc<std::sync::RwLock<RuntimeLifecyclePolicy>>,
    lifecycle_path:Option<std::path::PathBuf>,
    host_work:Option<Arc<dyn Fn()->bool+Send+Sync>>,
    runtime_status: Option<Arc<dyn Fn() -> serde_json::Value + Send + Sync>>,
    host_requests: Option<host_requests::HostRequests>,
}

impl SessionRuntimeBuilder {
    pub(crate) fn native_work_admission(&self)->work_admission::NativeWorkAdmission{self.active_work.clone()}
    pub(crate) fn with_host_work(mut self,check:Arc<dyn Fn()->bool+Send+Sync>)->Self{self.host_work=Some(check);self}
    pub fn with_workspace_root(mut self,root:std::path::PathBuf)->Self{self.workspace_root=Some(root);self}
    pub(crate) fn with_team_workspace_leases(mut self,leases:Arc<dyn Fn(Option<&str>,&str)->bool+Send+Sync>)->Self{self.team_workspace_leases=Some(leases);self}
    pub fn store(&self) -> SessionStore {
        self.store.clone()
    }

    pub fn auth_catalog(&self) -> auth_catalog::AuthCatalog {
        self.auth.clone()
    }

    pub fn provider_defaults(&self) -> provider_defaults::ProviderDefaultsStore {
        self.provider_defaults.clone()
    }

    pub fn with_shutdown(mut self, shutdown: tokio::sync::watch::Receiver<bool>) -> Self {
        self.shutdown = Some(shutdown);
        self
    }

    pub fn register_driver(mut self, driver: Arc<dyn ProviderDriver>) -> Self {
        self.drivers.insert(driver.id(), driver);
        self
    }

    pub fn with_host_requests(mut self,broker:host_requests::HostRequests)->Self {self.active_work=broker.work_admission();self.host_requests=Some(broker);self}

    pub fn with_runtime_status(
        mut self,
        status: Arc<dyn Fn() -> serde_json::Value + Send + Sync>,
    ) -> Self {
        self.runtime_status = Some(status);
        self
    }

    pub fn build(self) -> SessionRuntime {
        let receipts=turn_receipts::TurnReceiptStore::new(self.store.sync().map(|s|s.home_dir().as_path()));
        let memory_jobs=memory_jobs::MemoryJobs::new(self.store.sync().map(|s|s.home_dir().as_path()));
        SessionRuntime {
            store: self.store,
            drivers: Arc::new(self.drivers),
            auth: self.auth,
            at_rest_controls: self.at_rest_controls,
            provider_defaults: self.provider_defaults,
            shutdown: self.shutdown,
            lifecycle: self.lifecycle,lifecycle_path:self.lifecycle_path,host_work:self.host_work,
            runtime_status: self.runtime_status,
            host_requests: self.host_requests,workspace_root:self.workspace_root,workspace_gate:Arc::new(tokio::sync::RwLock::new(())),team_workspace_leases:self.team_workspace_leases,
            session_locks: new_session_locks(),
            turn_receipts: Arc::new(receipts),
            memory_jobs,
            memory_recall: memory_recall::RecallTracker::default(),
            active_work:self.active_work,
            voice: crate::voice_service::VoiceService::default(),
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
        runtime_id: None,
        host_requests: None,
        team_dispatch: false,
        voice_pinned: false,
        team_generation: None,
    })
}

// The HTTP/WS transport carries selection, not provider-specific execution authority.
// A host header and public route must never disagree about the target.
pub(crate) fn transport_context(headers: &HeaderMap, profile: Option<String>, runtime_id: Option<String>) -> Result<DriverContext, DriverError> {
    // Public query and private header must share the same profile validator.
    let requested = profile.as_deref().map(|value| {
        let mut query_header = HeaderMap::new();
        let value = axum::http::HeaderValue::from_str(value)
            .map_err(|_| DriverError::bad_request("Invalid profile"))?;
        query_header.insert(crate::services::storage::ENV_HEADER, value);
        resolve_profile(&query_header).map_err(|e| DriverError::bad_request(e.to_string()))
    }).transpose()?;
    let mut ctx = extract_context(headers, requested)?;
    if profile.is_some() && headers.contains_key(crate::services::storage::ENV_HEADER) {
        let header_profile = resolve_profile(headers).map_err(|e| DriverError::bad_request(e.to_string()))?;
        if ctx.profile != header_profile {
            return Err(DriverError::conflict("Conflicting session profile"));
        }
    }
    if let Some(id) = runtime_id {
        if id.trim().is_empty() || id.trim() != id || id.chars().any(char::is_control) {
            return Err(DriverError::bad_request("Invalid runtimeId"));
        }
        ctx.runtime_id = Some(id);
    }
    Ok(ctx)
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct CommandQuery {
    profile: Option<String>,
    runtime_id: Option<String>,
}

pub(crate) fn err_response(err: DriverError) -> Response {
    let code = err.error_code();
    let mut body = json!({
        "success": false,
        "code": code,
        "error": err.message,
    });
    if code == "RUNTIME_SLEEPING" {
        body["wakeRequired"] = json!(true);
    }
    if let Some(outcome) = err.outcome {
        body["outcome"] = json!(outcome);
    }
    (err.status, Json(body)).into_response()
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct ListQuery {
    wake:Option<bool>,
    refresh: Option<bool>,
    cache_only: Option<bool>,
    profile: Option<String>,
    runtime_id: Option<String>,
    provider: Option<String>,
    conversation_id: Option<String>,
    cwd: Option<String>,
    acp_provider_id: Option<String>,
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
    let ctx = match transport_context(&headers, query.profile, query.runtime_id) {
        Ok(ctx) => ctx,
        Err(err) => return err_response(err),
    };
    let mut providers = runtime.provider_capabilities(filter);
    if let (Some(provider), Some(id)) = (filter, query.conversation_id) {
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

/// Shared discovery resource: native adapter supplies the actual candidate
/// catalog, while the current session's durable native selection is the value.
#[derive(Deserialize)]
#[serde(rename_all="camelCase")]
struct NativeOpenCodePluginInstall {runtime_id:String,directory:String,package:String}
async fn install_opencode_plugin(State(runtime):State<SessionRuntime>,headers:HeaderMap,Json(req):Json<NativeOpenCodePluginInstall>)->Response{
    let mut ctx=match transport_context(&headers,None,Some(req.runtime_id)){Ok(ctx)=>ctx,Err(e)=>return err_response(e)};
    ctx.host_requests=runtime.host_requests.clone();
    let driver=match runtime.driver(ProviderId::Opencode){Ok(driver)=>driver,Err(e)=>return err_response(e)};
    // An accepted native install survives a disconnected settings UI. Its
    // real result is never automatically retried or replaced with a fake row.
    match tokio::spawn(async move{driver.install_native_plugin(&ctx,&req.directory,&req.package).await}).await{
        Ok(Ok(result))=>Json(json!({"success":true,"result":result})).into_response(),
        Ok(Err(e))=>err_response(e),
        Err(_)=>err_response(DriverError::unavailable("Native plugin result unconfirmed; refresh before retrying")),
    }
}

/// Partition catalog observations by exact native account and workspace without persisting personal fields.
fn control_catalog_scope(runtime: &SessionRuntime, ctx: &DriverContext, provider: ProviderId, cwd: Option<&str>) -> Option<String> {
    use std::hash::{Hash, Hasher};
    let auth = runtime.auth.get_for_runtime(&ctx.profile, provider, ctx.runtime_id.as_deref());
    let account = auth.as_ref().and_then(|a| {
        let native_id = a.native_ext["accountId"].as_str().or_else(|| a.native_ext["serverId"].as_str());
        (native_id.is_some() || a.email.is_some() || a.account_label.is_some())
            .then(|| (native_id, a.email.as_deref(), a.account_label.as_deref(), a.auth_mode.as_deref()))
    });
    if account.is_none() && cwd.is_none() { return None; }
    let mut hasher = std::collections::hash_map::DefaultHasher::new();
    (cwd, account).hash(&mut hasher);
    Some(format!("{:016x}", hasher.finish()))
}

async fn get_provider_controls(
    State(runtime): State<SessionRuntime>, headers: HeaderMap, Query(query): Query<ListQuery>,
) -> Response {
    let mut ctx = match transport_context(&headers, query.profile, query.runtime_id) {
        Ok(ctx) => ctx, Err(err) => return err_response(err),
    };
    let cache_only = query.cache_only == Some(true);
    if query.wake.unwrap_or(true) && !cache_only { ctx.host_requests = runtime.host_requests.clone(); }
    let Some(provider) = query.provider.as_deref().and_then(ProviderId::parse) else {
        return err_response(DriverError::bad_request("provider is required"));
    };
    let driver = match runtime.driver(provider) { Ok(driver) => driver, Err(err) => return err_response(err) };
    let key = match query.conversation_id.map(|id| SessionKey::validated(&ctx.profile, provider, id)).transpose() {
        Ok(key) => key, Err(err) => return err_response(DriverError::bad_request(err)),
    };
    let before = key.as_ref().and_then(|key| runtime.store.snapshot(key));
    if ctx.runtime_id.as_deref().zip(before.as_ref().and_then(|snapshot| snapshot.canonical_meta.runtime_id.as_deref()))
        .is_some_and(|(requested, owner)| requested != owner) {
        return err_response(DriverError::conflict("Session belongs to another runtime"));
    }
    if query.cwd.as_deref().is_some_and(|cwd| cwd.is_empty() || cwd.chars().any(char::is_control)) { return err_response(DriverError::bad_request("Invalid catalog cwd")); }
    // ACP options are negotiated by a concrete native session. An ACP draft
    // alias can read only its own already-negotiated saved snapshot (zero CLI
    // starts). The generic provider cache has no native agent/account identity.
    if provider == ProviderId::Acp {
        let snapshot=key.as_ref().and_then(|key|drivers::acp::acp_catalog_snapshot(&runtime.store,key,
            ctx.runtime_id.as_deref(),query.acp_provider_id.as_deref(),query.cwd.as_deref()));
        let Some(snapshot)=snapshot else {
            return Json(json!({"success":true,"profile":ctx.profile,"catalog":types::ProviderControlCatalog{
                provider,config_options:Vec::new(),native_ext:serde_json::Value::Null,model_bound_controls:Default::default(),model_control_meta:Default::default()},"source":"atRestMiss"})).into_response();
        };
        let draft=key.as_ref().is_some_and(|key|key!=&snapshot.key);
        let mut catalog=drivers::acp::acp_catalog(&snapshot);
        let runtime_id=snapshot.native_ext["runtimeId"].as_str();
        if draft { if let Some(owner)=drivers::acp::acp_defaults_scope(&runtime.store,&snapshot) {
            runtime.provider_defaults.apply_to_catalog_scoped(&ctx.profile,provider,runtime_id,&mut catalog,Some(&owner));
        }}
        let values=snapshot.config_options.iter().map(|o|(o.id.clone(),o.value.clone())).collect::<serde_json::Map<String,serde_json::Value>>();
        return Json(json!({"success":true,"profile":ctx.profile,"catalog":catalog,
            "source":if draft{"atRestCached"}else{"sessionCached"},"freshness":"cached",
            "snapshotRevision":snapshot.revision,"snapshotEpoch":snapshot.bridge_epoch,"snapshotValues":values})).into_response();
    }
    let scope = control_catalog_scope(&runtime, &ctx, provider, query.cwd.as_deref());
    // A cache-only caller must never enter a driver, even on a MISS
    // or when wake=true is also supplied. Preserve older live-read behavior.
    if cache_only || (query.wake == Some(false) && query.refresh != Some(true)) {
        if let Some(cached) = runtime.at_rest_controls.get_scoped(&ctx.profile, provider, ctx.runtime_id.as_deref(), scope.as_deref()) {
            let current = key.as_ref().and_then(|key| runtime.store.snapshot(key));
            let mut catalog = cached.catalog.clone();
            if key.is_none() {
                runtime.provider_defaults.apply_to_catalog(&ctx.profile, provider, ctx.runtime_id.as_deref(), &mut catalog);
            }
            if let Some(snapshot) = current.as_ref() {
                cold_session_controls::overlay_cached(&mut catalog,snapshot);
            }
            let snapshot_values = current.as_ref().map(cold_session_controls::values);
            let session_options=current.as_ref().map(|s|cold_session_controls::session_options(&catalog,s,true));
            let unsupported_controls=current.as_ref().map(|s|cold_session_controls::unsupported_session_controls(&catalog,s));
            return Json(json!({
                "success": true,
                "profile": ctx.profile,
                "catalog": catalog,
                "source": "atRestCached",
                "freshness": cached.freshness(None).as_str(),
                "updatedAtMs": cached.updated_at_ms,
                "catalogError": serde_json::Value::Null,
                "snapshotRevision": current.as_ref().map(|s| s.revision),
                "snapshotEpoch": current.as_ref().map(|s| s.bridge_epoch),
                "snapshotValues": snapshot_values,
                "sessionOptions":session_options,"unsupportedSessionControls":unsupported_controls
            })).into_response();
        }
    }
    if cache_only {
        if let Some(snapshot)=before.as_ref() {
            if let Some(catalog)=cold_session_controls::from_snapshot(snapshot) {
                let session_options=cold_session_controls::session_options(&catalog,snapshot,true);
                let unsupported_controls=cold_session_controls::unsupported_session_controls(&catalog,snapshot);
                return Json(json!({"success":true,"profile":ctx.profile,"catalog":catalog,
                    "source":"sessionCached","freshness":"cached","snapshotRevision":snapshot.revision,
                    "snapshotEpoch":snapshot.bridge_epoch,"snapshotValues":cold_session_controls::values(snapshot),
                    "sessionOptions":session_options,"unsupportedSessionControls":unsupported_controls})).into_response();
            }
        }
        return Json(json!({
            "success": true,
            "profile": ctx.profile,
            "catalog": types::ProviderControlCatalog { provider, config_options: Vec::new(), native_ext: serde_json::Value::Null, model_bound_controls: Default::default(), model_control_meta: Default::default() },
            "source": "atRestMiss",
        })).into_response();
    }
    let inventory = runtime.at_rest_controls.inventory_revision(&ctx.profile, provider, ctx.runtime_id.as_deref());
    let live = driver.control_catalog(&ctx, key.as_ref(), query.cwd.as_deref()).await;
    if inventory.is_err() || runtime.at_rest_controls.inventory_revision(&ctx.profile, provider, ctx.runtime_id.as_deref()) != inventory {
        return err_response(DriverError::conflict("Provider package inventory changed during catalog read"));
    }
    if control_catalog_scope(&runtime, &ctx, provider, query.cwd.as_deref()) != scope {
        return err_response(DriverError::conflict("Provider account changed during catalog read"));
    }
    let current = key.as_ref().and_then(|key| runtime.store.snapshot(key));
    let (mut catalog, source, freshness, mut updated_at_ms, error) = match live {
        Ok(catalog) => (catalog, "native", "fresh", None, None),
        Err(err) => {
            if let Some(cached) = runtime.at_rest_controls.get_scoped(&ctx.profile, provider, ctx.runtime_id.as_deref(), scope.as_deref()) {
                (cached.catalog, "atRestCached", "cached", Some(cached.updated_at_ms), Some(err.message))
            } else if let Some(catalog) = current.as_ref().and_then(cold_session_controls::from_snapshot) {
                (catalog, "sessionCached", "cached", None, Some(err.message))
            } else {
                return err_response(err);
            }
        }
    };
    if catalog.provider != provider { return err_response(DriverError::internal("Provider returned another control catalog")); }
    if let Some(snapshot) = current.as_ref() {
        if before.as_ref().and_then(|s| s.canonical_meta.runtime_id.as_ref()) != snapshot.canonical_meta.runtime_id.as_ref() {
            return err_response(DriverError::conflict("Session runtime changed during catalog read"));
        }
        if source=="native" && before.as_ref().is_some_and(|prior| prior.bridge_epoch!=snapshot.bridge_epoch || prior.config_options!=snapshot.config_options ||
            ["modelSelection","permissions","agentPreset","agentPresetSelectable","provider","codexOwner","claudeOwner","agyHub","openCodeOwner","opencodeOwner","dshOwner","executionId"].iter().any(|field| prior.native_ext[*field]!=snapshot.native_ext[*field]) ||
            prior.native_ext["plan"]["active"]!=snapshot.native_ext["plan"]["active"]) {return err_response(DriverError::conflict("Session controls changed during native catalog read"));}
        if source!="native" { cold_session_controls::overlay_cached(&mut catalog,snapshot); }
        else {
            for option in &snapshot.config_options {
                if !catalog.config_options.iter().any(|candidate|candidate.id==option.id){catalog.config_options.push(option.clone());}
            }
        }
    }
    // A session catalog can carry session-specific permissions or models and cannot seed new drafts.
    if source == "native" && key.is_none() {
        let Some(persisted) = runtime.at_rest_controls.upsert_observed_scoped(
            &ctx.profile, ctx.runtime_id.as_deref(), catalog.clone(), None, inventory, scope.as_deref(),
        ) else {
            return err_response(DriverError::conflict("Provider package inventory changed during catalog read"));
        };
        updated_at_ms = Some(persisted.updated_at_ms);
        catalog = persisted.catalog;
    }
    if key.is_none() {
        runtime.provider_defaults.apply_to_catalog(&ctx.profile, provider, ctx.runtime_id.as_deref(), &mut catalog);
    } else if source == "native" {
        // Same exact account/workspace/runtime: use only model structure, never a draft value.
        if let Some(cached)=runtime.at_rest_controls.get_scoped(&ctx.profile,provider,ctx.runtime_id.as_deref(),scope.as_deref()) {
            at_rest_catalog::retain_known_model_controls(&mut catalog,&cached.catalog,false);
        }
    }
    let snapshot_values=current.as_ref().map(cold_session_controls::values);
    let session_options=current.as_ref().map(|s|cold_session_controls::session_options(&catalog,s,source!="native"));
    let unsupported_controls=current.as_ref().map(|s|cold_session_controls::unsupported_session_controls(&catalog,s));
    Json(json!({"success":true,"profile":ctx.profile,"catalog":catalog,"source":source,"freshness":freshness,"updatedAtMs":updated_at_ms,"catalogError":error,
        "snapshotRevision":current.as_ref().map(|s|s.revision),"snapshotEpoch":current.as_ref().map(|s|s.bridge_epoch),"snapshotValues":snapshot_values,
        "sessionOptions":session_options,"unsupportedSessionControls":unsupported_controls})).into_response()
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct SaveProviderDefaultRequest {
    #[serde(default)]
    profile: Option<String>,
    provider: ProviderId,
    #[serde(default)]
    runtime_id: Option<String>,
    config_id: String,
    value: serde_json::Value,
    #[serde(default)]
    model_id: Option<String>,
    #[serde(default)]
    model_scoped: Option<bool>,
    #[serde(default)] conversation_id: Option<String>,
    #[serde(default)] acp_provider_id: Option<String>,
    #[serde(default)] cwd: Option<String>,
}

async fn get_provider_defaults(
    State(runtime): State<SessionRuntime>,
    headers: HeaderMap,
    Query(query): Query<ListQuery>,
) -> Response {
    let ctx = match transport_context(&headers, query.profile, query.runtime_id) {
        Ok(ctx) => ctx,
        Err(err) => return err_response(err),
    };
    let Some(provider) = query.provider.as_deref().and_then(ProviderId::parse) else {
        return err_response(DriverError::bad_request("provider is required"));
    };
    let defaults = runtime
        .provider_defaults
        .get(&ctx.profile, provider, ctx.runtime_id.as_deref());
    Json(json!({
        "success": true,
        "profile": ctx.profile,
        "provider": provider,
        "defaults": defaults,
    }))
    .into_response()
}

async fn post_provider_defaults(
    State(runtime): State<SessionRuntime>,
    headers: HeaderMap,
    Json(req): Json<SaveProviderDefaultRequest>,
) -> Response {
    let ctx = match transport_context(&headers, req.profile, req.runtime_id) {
        Ok(ctx) => ctx,
        Err(err) => return err_response(err),
    };
    let acp_owner = if req.provider==ProviderId::Acp {
        req.conversation_id.as_deref().and_then(|id|SessionKey::validated(&ctx.profile,ProviderId::Acp,id).ok())
            .and_then(|key|drivers::acp::acp_catalog_snapshot(&runtime.store,&key,ctx.runtime_id.as_deref(),req.acp_provider_id.as_deref(),req.cwd.as_deref()))
    }else{None};
    let scope=acp_owner.as_ref().and_then(|snapshot|drivers::acp::acp_defaults_scope(&runtime.store,snapshot));
    let model_control=acp_owner.as_ref().is_some_and(|snapshot|drivers::acp::acp_catalog(snapshot).config_options.iter().any(|option|option.id==req.config_id&&option.category=="model"));
    match runtime.provider_defaults.upsert_option_scoped(
        &ctx.profile,req.provider,ctx.runtime_id.as_deref(),&req.config_id,req.value,
        req.model_id.as_deref(),req.model_scoped,scope.as_deref(),model_control,
    ) {
        Ok(saved) => Json(json!({
            "success": true,
            "profile": ctx.profile,
            "provider": req.provider,
            "defaults": saved,
        }))
        .into_response(),
        Err(msg) => err_response(DriverError::bad_request(msg)),
    }
}

async fn post_provider_auth_status(
    State(runtime): State<SessionRuntime>, headers: HeaderMap, Query(query): Query<CommandQuery>,
    Json(req): Json<auth_catalog::AuthStatusUpdate>,
) -> Response {
    if query.profile.as_deref().zip(req.profile.as_deref()).is_some_and(|(query,body)| query.trim_start_matches("shared:") != body.trim_start_matches("shared:")) {
        return err_response(DriverError::conflict("Conflicting auth profile"));
    }
    let mut ctx=match transport_context(&headers, req.profile.clone().or(query.profile), query.runtime_id) {
        Ok(ctx)=>ctx, Err(err)=>return err_response(err),
    };
    ctx.host_requests=runtime.host_requests.clone();
    let (status, source, freshness, probe_error) = if req.probe_only {
        let driver=match runtime.driver(req.provider) {Ok(driver)=>driver,Err(err)=>return err_response(err)};
        let inventory=runtime.auth.inventory_revision(&ctx.profile,req.provider,ctx.runtime_id.as_deref());
        match driver.probe_auth(&ctx).await {
            Ok(mut observed) => {
                if observed.profile!=ctx.profile || observed.provider!=req.provider || observed.runtime_id.as_deref().zip(ctx.runtime_id.as_deref()).is_some_and(|(a,b)| a!=b) {
                    return err_response(DriverError::conflict("Provider auth owner changed"));
                }
                if observed.runtime_id.is_none() { observed.runtime_id = ctx.runtime_id.clone(); }
                if inventory.is_err() || runtime.auth.inventory_revision(&ctx.profile,req.provider,ctx.runtime_id.as_deref())!=inventory {return err_response(DriverError::conflict("Provider package inventory changed during auth probe"));}
                let saved = if req.provider == ProviderId::Acp && ctx.instance_id.is_some() || observed.runtime_id.is_none() && ctx.instance_id.is_some() {
                    observed.native_ext=auth_catalog::scrub_native_ext(observed.native_ext);
                    observed
                } else { match runtime.auth.upsert_observed(observed,inventory) {Some(saved)=>saved,None=>return err_response(DriverError::conflict("Provider package inventory changed during auth probe"))} };
                (saved, "native", "fresh", None)
            }
            Err(err) => {
                let cached = runtime.auth.get_for_runtime(&ctx.profile, req.provider, ctx.runtime_id.as_deref())
                    .filter(|s| s.phase != auth_catalog::AuthPhase::Unknown);
                if let Some(cached) = cached {
                    (cached, "atRestCached", "cached", Some(err.message))
                } else {
                    return err_response(err);
                }
            }
        }
    } else {
        let saved = runtime.auth.apply_update_for_runtime(&ctx.profile,ctx.runtime_id.as_deref(),req);
        (saved, "updated", "fresh", None)
    };
    auth_catalog::no_store_response(json!({"success":true,"profile":ctx.profile,"status":status,"source":source,"freshness":freshness,"probeError":probe_error}))
}

#[derive(Deserialize)]
struct NativeAuthAction { provider:ProviderId, action:String, #[serde(default)] params:serde_json::Value }

async fn post_provider_auth_action(State(runtime):State<SessionRuntime>,headers:HeaderMap,Query(query):Query<ListQuery>,Json(req):Json<NativeAuthAction>)->Response {
    let mut ctx=match transport_context(&headers,query.profile,query.runtime_id){Ok(ctx)=>ctx,Err(err)=>return err_response(err)};
    if query.wake.unwrap_or(true) { ctx.host_requests=runtime.host_requests.clone(); }
    let driver=match runtime.driver(req.provider){Ok(driver)=>driver,Err(err)=>return err_response(err)};
    if req.action.trim()!=req.action || req.action.is_empty() || req.action.len()>128 || req.action.chars().any(char::is_control){return err_response(DriverError::bad_request("Invalid native auth action"));}
    let params=if req.params.is_null(){json!({})}else if req.params.is_object(){req.params}else{return err_response(DriverError::bad_request("Native auth params must be an object"));};
    match driver.auth_action(&ctx,&req.action,params).await {
        Ok(result)=>{
            if req.action == "logout" {
                runtime.at_rest_controls.invalidate(&ctx.profile, req.provider, ctx.runtime_id.as_deref());
            }
            auth_catalog::no_store_response(json!({"success":true,"profile":ctx.profile,"result":result}))
        }
        Err(err)=>err_response(err),
    }
}
#[derive(Deserialize)] #[serde(rename_all="camelCase")]
struct NativeAuthStreamQuery { profile:Option<String>,runtime_id:Option<String>,provider:ProviderId,action:String,generation:Option<u64> }
async fn provider_auth_stream(State(runtime):State<SessionRuntime>,headers:HeaderMap,Query(query):Query<NativeAuthStreamQuery>,ws:axum::extract::ws::WebSocketUpgrade)->Response {
    let mut ctx=match transport_context(&headers,query.profile,query.runtime_id){Ok(ctx)=>ctx,Err(err)=>return err_response(err)};
    ctx.host_requests=runtime.host_requests.clone();
    if query.provider==ProviderId::Codex {
        if let Some(generation)=query.generation {
            if ctx.codex_generation.is_some_and(|header|header!=generation){return err_response(DriverError::conflict("Conflicting Codex authentication generation"));}
            ctx.codex_generation=Some(generation);
        }
    }
    match query.provider {
        ProviderId::Agy=>crate::agy_hub_host::session_auth_stream(&ctx.profile,ctx.runtime_id.as_deref(),&query.action,query.generation,ws).await,
        provider=>match runtime.driver(provider){Ok(driver)=>driver.native_auth_stream(ctx,query.action,ws).await,Err(err)=>err_response(err)},
    }
}

pub(crate) fn enrich_session_summary(store: &SessionStore, summary: &mut types::SessionSummary) {
    let cold_sqlite = summary.native_ext["historySource"] == "codexStateSqlite";
    let mut had_snapshot = false;
    if !cold_sqlite {
        if let Some(snap) = store.snapshot(&summary.key) {
            had_snapshot = true;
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
    }
    if summary.canonical_meta.runtime_id.is_none() {
        summary.canonical_meta.runtime_id = store::canonical_runtime_id(summary.key.provider, &summary.native_ext);
    }
    if !had_snapshot && summary.native_ext.get("archived").and_then(serde_json::Value::as_bool) == Some(true) {
        summary.canonical_meta.archived = true;
    }
    if summary.canonical_meta.provider_presentation.is_none() {
        summary.canonical_meta.provider_presentation =
            store::derive_provider_presentation(summary.key.provider, &summary.native_ext);
    }
    let summary_meta = if !summary.native_ext.is_null() || summary.canonical_meta.summary_meta.is_none() {
        store::derive_summary_meta(summary.key.provider, &summary.key.conversation_id, &summary.native_ext)
    } else {
        summary.canonical_meta.summary_meta.clone().unwrap_or_default()
    };
    if !cold_sqlite {
        let ext_pending = summary
            .native_ext
            .get("pendingApprovalCount")
            .and_then(serde_json::Value::as_u64)
            .map(|v| v.min(u32::MAX as u64) as u32)
            .unwrap_or(0);
        summary.pending_approval_count = summary
            .pending_approval_count
            .max(ext_pending)
            .max(summary_meta.waiting_step_count);
    }
    summary.canonical_meta.summary_meta = Some(summary_meta);
}

async fn list_sessions(
    State(runtime): State<SessionRuntime>,
    headers: HeaderMap,
    Query(query): Query<ListQuery>,
) -> Response {
    let _active=match runtime.command_lease(){Ok(lease)=>lease,Err(e)=>return err_response(e)};
    let ctx = match transport_context(&headers, query.profile, query.runtime_id) {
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

    let catalog_epoch = runtime.store.sync().and_then(|sync| sync.begin_catalog_list(&ctx.profile));
    let mut sessions = Vec::new();
    let mut succeeded=std::collections::HashSet::new();
    let mut provider_errors = serde_json::Map::new();
    for provider in providers {
        if let Ok(driver) = runtime.driver(provider) {
            match driver.list_sessions(&ctx).await {
                Ok(mut rows) => {succeeded.insert(provider);sessions.append(&mut rows);},
                Err(err) => {
                    provider_errors.insert(
                        provider.as_str().to_owned(),
                        json!({
                            "status": err.status.as_u16(),
                            "message": err.message,
                        }),
                    );
                }
            }
        }
    }
    for summary in &mut sessions {
        enrich_session_summary(&runtime.store, summary);
    }
    if let (Some(sync), Some(epoch)) = (runtime.store.sync(), catalog_epoch) {
        if let Some(catalog)=sync.seed_catalog_summaries(&ctx.profile,&sessions,epoch){
            sessions=native_history::project_catalog(&ctx.profile,&catalog,sessions,&succeeded);
        }
    }
    sessions.sort_by(|a, b| b.updated_at_ms.cmp(&a.updated_at_ms));
    let mut payload = json!({
        "success": true,
        "profile": ctx.profile,
        "sessions": sessions,
    });
    if !provider_errors.is_empty() {
        payload["providerErrors"] = serde_json::Value::Object(provider_errors);
    }
    Json(payload).into_response()
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct LifecycleUpdate {
    mode: Option<RuntimeLifecycleMode>,
    idle_reap_secs: Option<u64>,
    strategy:Option<residency::Strategy>,
    import_legacy_strategy:Option<residency::Strategy>,
}

async fn get_runtime_lifecycle(State(runtime): State<SessionRuntime>) -> Response {
    let policy = *runtime.lifecycle.read().unwrap_or_else(|e| e.into_inner());
    let runtimes = runtime
        .runtime_status
        .as_ref()
        .map(|f| f())
        .unwrap_or_else(|| json!({}));
    Json(json!({
        "success": true,
        "lifecycle": policy,
        "runtimes": runtimes,
        "hostIdle": runtime.host_idle_receipt(),
    }))
    .into_response()
}

async fn set_runtime_lifecycle(
    State(runtime): State<SessionRuntime>,
    Json(req): Json<LifecycleUpdate>,
) -> Response {
    let mut policy = runtime.lifecycle.write().unwrap_or_else(|e| e.into_inner());let mut updated=*policy;
    if req.idle_reap_secs.is_some_and(|secs|secs!=0&&secs<30){return err_response(DriverError::bad_request("idleReapSecs must be 0 or >= 30"));}
    let strategy=req.strategy.or_else(||if updated.strategy.is_none(){req.import_legacy_strategy}else{None});
    if let Some(mode)=req.mode {updated.mode=mode;if updated.strategy.is_some(){updated.strategy=Some(if mode==RuntimeLifecycleMode::KeepWarm{residency::Strategy::Fast}else{residency::Strategy::Balanced});}if mode==RuntimeLifecycleMode::OnDemand&&updated.idle_reap_secs<30{updated.idle_reap_secs=DEFAULT_IDLE_REAP_SECS;}}
    if let Some(strategy)=strategy {updated.strategy=Some(strategy);updated.mode=if strategy==residency::Strategy::Fast{RuntimeLifecycleMode::KeepWarm}else{RuntimeLifecycleMode::OnDemand};}
    if let Some(secs)=req.idle_reap_secs{updated.idle_reap_secs=secs;}
    if let Some(path)=runtime.lifecycle_path.as_ref(){if let Err(e)=save_runtime_policy(path,&updated){return err_response(DriverError::internal(e.to_string()))}}
    *policy=updated;
    Json(json!({
        "success": true,
        "lifecycle": updated,
    }))
    .into_response()
}

fn load_runtime_policy(home:&std::path::Path)->RuntimeLifecyclePolicy{std::fs::read(home.join("runtime-lifecycle-policy.json")).ok().and_then(|b|serde_json::from_slice(&b).ok()).unwrap_or_else(RuntimeLifecyclePolicy::from_env)}
fn save_runtime_policy(path:&std::path::Path,value:&RuntimeLifecyclePolicy)->std::io::Result<()>{if let Some(parent)=path.parent(){std::fs::create_dir_all(parent)?;}let temp=path.with_extension("tmp");let data=serde_json::to_vec(value).map_err(std::io::Error::other)?;std::fs::write(&temp,data)?;std::fs::rename(temp,path)}
fn find_executable_in_path(name: &str) -> Option<String> {
    let path_var = std::env::var_os("PATH")?;
    for dir in std::env::split_paths(&path_var) {
        let candidate = dir.join(name);
        if let Ok(meta) = std::fs::metadata(&candidate) {
            if meta.is_file() {
                #[cfg(unix)]
                {
                    use std::os::unix::fs::PermissionsExt;
                    if meta.permissions().mode() & 0o111 == 0 {
                        continue;
                    }
                }
                return Some(candidate.to_string_lossy().into_owned());
            }
        }
    }
    None
}

impl SessionRuntime {
    /// Builds a fast, zero-subprocess read-only environment + CLI + auth preflight report
    /// shared by both `/api/v2/preflight` and the unified `authCatalog` WebSocket stream.
    pub(super) fn preflight_report(&self, profile: &str, runtime_id: Option<&str>) -> serde_json::Value {
        let lifecycle = *self.lifecycle.read().unwrap_or_else(|e| e.into_inner());
        let android_rootfs_view = runtime_id.and_then(|rid| {
            crate::bootstrap::android()
                .and_then(|cfg| crate::components::environment::AndroidRuntimePreflightView::open(&cfg.files_dir, rid))
        });
        let tool_names = ["git", "node", "npm", "python3", "codex", "claude", "opencode", "dsh", "agy", "gh"];
        let mut tools = serde_json::Map::new();
        for tool in tool_names {
            let resolved = if let Some(view) = android_rootfs_view.as_ref() {
                view.tool_path(tool)
            } else if cfg!(target_os = "android") {
                None
            } else {
                find_executable_in_path(tool)
            };
            tools.insert(
                tool.to_owned(),
                json!({
                    "installed": resolved.is_some(),
                    "path": resolved,
                }),
            );
        }
        let mut provider_rows = Vec::new();
        for cap in self.provider_capabilities(None) {
            let auth = runtime_id
                .and_then(|rid| self.auth.get_for_runtime(profile, cap.provider, Some(rid)))
                .unwrap_or_else(|| self.auth.get_or_unknown(profile, cap.provider));
            let cli_bin = match cap.provider {
                ProviderId::Codex => Some("codex"),
                ProviderId::Claude => Some("claude"),
                ProviderId::Opencode => Some("opencode"),
                ProviderId::Dsh => Some("dsh"),
                ProviderId::Agy => Some("agy"),
                ProviderId::Acp => None,
            };
            // On Android, inspect the requested Linux rootfs directly via zero-subprocess stat;
            // when no installed rootfs is scoped, return null so host container setup stays authoritative.
            let binary_installed = if let Some(view) = android_rootfs_view.as_ref() {
                cli_bin.map(|b| view.cli_installed(b))
            } else if cfg!(target_os = "android") {
                None
            } else {
                cli_bin.map(|b| find_executable_in_path(b).is_some())
            };
            let next_action = if binary_installed == Some(false) {
                "install_cli"
            } else {
                match auth.phase {
                    auth_catalog::AuthPhase::SignedIn => "ready",
                    auth_catalog::AuthPhase::SignedOut | auth_catalog::AuthPhase::Expired => "login",
                    auth_catalog::AuthPhase::SigningIn => "complete_login",
                    auth_catalog::AuthPhase::Error => "repair_auth",
                    auth_catalog::AuthPhase::Unknown => "probe_or_login",
                }
            };
            provider_rows.push(json!({
                "provider": cap.provider.as_str(),
                "protocol": cap.protocol,
                "binaryInstalled": binary_installed,
                "authPhase": auth.phase,
                "authError": auth.error,
                "nextAction": next_action,
            }));
        }
        json!({
            "success": true,
            "profile": profile,
            "runtimeId": runtime_id,
            "lifecycle": lifecycle,
            "environment": {
                "os": std::env::consts::OS,
                "arch": std::env::consts::ARCH,
                "tools": tools,
            },
            "providers": provider_rows,
        })
    }
}

/// Fast, zero-subprocess read-only environment + CLI + auth preflight report for guided setup.
async fn get_preflight(
    State(runtime): State<SessionRuntime>,
    headers: HeaderMap,
    Query(query): Query<ListQuery>,
) -> Response {
    let ctx = match transport_context(&headers, query.profile, query.runtime_id) {
        Ok(c) => c,
        Err(e) => return err_response(e),
    };
    Json(runtime.preflight_report(&ctx.profile, ctx.runtime_id.as_deref())).into_response()
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct SnapshotQuery {
    profile: Option<String>,
    provider: String,
    conversation_id: String,
    runtime_id: Option<String>,
}

async fn get_resources(State(runtime):State<SessionRuntime>,headers:HeaderMap,Query(query):Query<SnapshotQuery>)->Response{
    let exact_runtime=query.runtime_id.clone();
    let ctx=match transport_context(&headers,query.profile,query.runtime_id){Ok(c)=>c,Err(e)=>return err_response(e)};
    let Some(provider)=ProviderId::parse(&query.provider) else{return err_response(DriverError::bad_request("Unsupported provider"));};
    let key=match SessionKey::validated(&ctx.profile,provider,query.conversation_id){Ok(k)=>k,Err(e)=>return err_response(DriverError::bad_request(e))};
    let _scope_lock=if exact_runtime.is_some(){Some(runtime.lock_session(&key).await)}else{None};
    let snapshot=runtime.store.snapshot(&key);
    if let Some(expected)=exact_runtime.as_deref(){
        if snapshot.as_ref().and_then(|s|s.canonical_meta.runtime_id.as_deref())!=Some(expected){
            return err_response(DriverError::conflict("Native resource owner could not be confirmed"));
        }
    }
    match resources::list_native(runtime.store.sync().map(|s|s.home_dir()),&key,snapshot.as_ref()).await{Ok(v)=>Json(v).into_response(),Err(e)=>err_response(DriverError::internal(e.to_string()))}
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct ResourceContentQuery {
    profile: Option<String>, provider: String, conversation_id: String,
    message_id: String, resource_id: String,
}

async fn get_resource_content(State(runtime): State<SessionRuntime>, headers: HeaderMap,
    Query(query): Query<ResourceContentQuery>) -> Response {
    let ctx=match transport_context(&headers,query.profile,None){Ok(c)=>c,Err(e)=>return err_response(e)};
    let Some(provider)=ProviderId::parse(&query.provider) else{return err_response(DriverError::bad_request("Unsupported provider"));};
    let key=match SessionKey::validated(&ctx.profile,provider,query.conversation_id){Ok(k)=>k,Err(e)=>return err_response(DriverError::bad_request(e))};
    let Some(home)=runtime.store.sync().map(|s|s.home_dir().clone()) else {return axum::http::StatusCode::NOT_FOUND.into_response();};
    let Some(snapshot)=runtime.store.snapshot(&key) else {return axum::http::StatusCode::NOT_FOUND.into_response();};
    resources::serve_preview(home,snapshot,query.message_id,query.resource_id,&headers).await
}

async fn get_snapshot(
    State(runtime): State<SessionRuntime>,
    headers: HeaderMap,
    Query(query): Query<SnapshotQuery>,
) -> Response {
    let ctx = match transport_context(&headers, query.profile, None) {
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
    let mut snapshot = runtime.store.snapshot_or_empty(&key);
    if let Ok(driver) = runtime.driver(provider) {
        driver.hydrate_offline_snapshot(&mut snapshot);
    }
    let snapshot = if headers.get("x-agclio-history-window").and_then(|v|v.to_str().ok()) == Some("1") { history_window::bounded(snapshot) } else { snapshot };
    Json(json!({ "success": true, "snapshot": snapshot })).into_response()
}

/// Compose at the native admission point, not in a separate UI round trip.
async fn prepare_interactive_composer(
    runtime: &SessionRuntime, key: &SessionKey, params: &mut serde_json::Value, text: &str,
    infer_native: bool, allow_recall: bool,
) -> Result<(Option<String>, Option<memory_recall::Receipt>), DriverError> {
    let Some(intent) = params.as_object_mut().and_then(|map| map.remove("agclioComposer")) else { return Ok((None, None)); };
    if !intent.is_object() { return Err(DriverError::bad_request("Invalid composer intent")); }
    let explicit = match intent.get("nativeName") {
        None => None,
        Some(v) => Some(v.as_str().ok_or_else(|| DriverError::bad_request("Invalid native slash name"))?),
    };
    let native_commands: Vec<String> = runtime.store.inspect_snapshot(key, |snapshot| {
        snapshot.slash_commands.iter().map(|cmd| cmd.name.clone()).collect()
    }).unwrap_or_default();
    let detected = if infer_native && explicit.is_none() {
        crate::services::prompt_pipeline::leading_slash_name(text).filter(|name| {
            native_commands.iter().any(|cmd| cmd.trim_start_matches('/').eq_ignore_ascii_case(name))
        })
    } else { None };
    let native = explicit.or(detected);

    let delivery = match intent.get("globalContext") {
        Some(value) => match serde_json::from_value::<crate::services::prompt_pipeline::ComposerContextDelivery>(value.clone()) {
            Ok(delivery) => Some(delivery),
            Err(_) if value.get("renderMode").is_some() => {
                return Err(DriverError::bad_request("Invalid composer context delivery"));
            }
            Err(_) => None, // Preserve the previous optional legacy wire contract.
        },
        None => None,
    };
    let prepared = crate::services::prompt_pipeline::prepare_composer_with_context(
        runtime.store.sync().map(|sync| sync.home_dir().as_path()), &key.profile, key.provider.as_str(),
        text, intent["firstTurn"].as_bool().unwrap_or(false), native, &native_commands, delivery.as_ref(),
    ).await.map_err(|error| if error.kind() == std::io::ErrorKind::InvalidInput {
        DriverError::bad_request(error.to_string())
    } else { DriverError::unavailable("Cannot read the current profile's prompt catalog") })?;
    let is_native_slash = native.is_some() || prepared.agy_native_slash;
    let mut result = prepared.text;
    if !is_native_slash && allow_recall && !text.trim().is_empty() {
        let projects = crate::bootstrap::android().map(|android| android.projects_dir());
        if let Some(hint) = runtime.store.inspect_snapshot(key, |snapshot|
            crate::services::workspace_policy::composer_hint(projects.as_deref(), snapshot.canonical_meta.runtime_id.as_deref(), &snapshot.native_ext)
        ).flatten() {
            result = crate::services::prompt_pipeline::prepend_hidden_context(&result, &hint);
        }
    }
    if is_native_slash {
        if let Some(map) = params.as_object_mut() {
            map.remove("injectMemory");
            map.remove("recalledMemory");
            if key.provider == ProviderId::Agy {
                map.insert("agyNativeSlash".to_owned(), json!(true));
                for name in ["workspaceUri", "projectId"] {
                    if let Some(value) = intent[name].as_str().filter(|v| !v.is_empty()) {
                        map.insert(name.to_owned(), json!(value));
                    }
                }
                map.remove("items");
            }
        }
    }
    let (result, recall) = if !is_native_slash && allow_recall && intent.get("memoryRecall").is_some() {
        // The typed policy is consumed here, never passed as a native CLI option.
        // Explicit product recall takes precedence over the legacy injectMemory hint.
        if let Some(map) = params.as_object_mut() {
            map.remove("injectMemory");
            map.remove("recalledMemory");
        }
        memory_recall::prepare(runtime, key, &intent["memoryRecall"], result).await
    } else { (result, None) };
    Ok((Some(result), recall))
}

/// Comparison keeps its own reservation/owner checks, then uses native admission.
pub(crate) async fn dispatch_comparison_task(runtime: &SessionRuntime, headers: &HeaderMap,
    profile: String, runtime_id: Option<String>, key: SessionKey, task: String, txn: String,
) -> Result<turn_submission::SubmittedTurn, DriverError> {
    turn_submission::request_submit(runtime, headers, CommandQuery { profile: Some(profile), runtime_id },
        turn_submission::SendIntent { provider: key.provider, conversation_id: key.conversation_id,
            input: json!(task), attachments: vec![], params: json!({}), timeout_ms: None,
            client_txn_id: Some(txn), delivery_mode: None }).await
}

fn begin_command(runtime: &SessionRuntime, headers: &HeaderMap, query: CommandQuery,
    allows_shutdown: bool, target: Option<(ProviderId, &str)>,
) -> Result<(CommandLease, DriverContext), DriverError> {
    let active = runtime.command_lease()?;
    if runtime.is_shutting_down() && !allows_shutdown {
        return Err(DriverError::unavailable("Bridge is shutting down"));
    }
    let mut ctx = transport_context(headers, query.profile, query.runtime_id)?;
    ctx.host_requests = runtime.host_requests.clone();
    if let (Some(requested), Some((provider, id))) = (ctx.runtime_id.as_deref(), target) {
        let key = SessionKey::validated(&ctx.profile, provider, id).map_err(DriverError::bad_request)?;
        if runtime.store.inspect_snapshot(&key, |snapshot| {
            snapshot.canonical_meta.runtime_id.as_deref().is_some_and(|owner| owner != requested)
        }).unwrap_or(false) {
            return Err(DriverError::conflict("Session belongs to another runtime"));
        }
    }
    Ok((active, ctx))
}

async fn dispatch_command(
    State(runtime): State<SessionRuntime>,
    headers: HeaderMap,
    Query(query): Query<CommandQuery>,
    Json(command): Json<SessionCommand>,
) -> Response {
    let (_active, ctx) = match begin_command(&runtime, &headers, query,
        matches!(&command, SessionCommand::Cancel { .. }), command.session_target()) {
        Ok(value) => value,
        Err(e) => return err_response(e),
    };
    match command {
        SessionCommand::Create { provider, params } => {
            turn_submission::create(&runtime, &headers, ctx, provider, params)
                .await.map_or_else(err_response, IntoResponse::into_response)
        }
        SessionCommand::Resume {
            provider,
            conversation_id,
            params,
        } => {
            let _workspace_admission = runtime.workspace_read_guard().await;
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
                    let snapshot = if headers.get("x-agclio-history-window").and_then(|v|v.to_str().ok()) == Some("1") { history_window::bounded(snapshot) } else { snapshot };
                    Json(json!({ "success": true, "snapshot": snapshot })).into_response()
                }
                Err(e) => err_response(e),
            }
        }
        SessionCommand::Send {
            provider, conversation_id, input, attachments, params, timeout_ms, client_txn_id, delivery_mode,
        } => {
            let intent = turn_submission::SendIntent {
                provider, conversation_id, input, attachments, params, timeout_ms, client_txn_id, delivery_mode,
            };
            turn_submission::submit(&runtime, &headers, ctx, intent)
                .await.map_or_else(err_response, IntoResponse::into_response)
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
            persist_default,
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
            match driver.set_config(&ctx, &key, patch.clone()).await {
                Ok(reply) => {
                    if persist_default {
                        let direct_option = if patch.get("configId").is_some() { None }
                        else if provider==ProviderId::Acp {
                            patch.get("modelId").map(|value|("session/set_model",value)).or_else(||patch.get("modeId").map(|value|("session/set_mode",value)))
                        } else {
                            patch.get("model").filter(|value| value.is_string()).map(|value|("model",value))
                        };
                        if let Some(config_id) = patch.get("configId").and_then(|v| v.as_str()).or(direct_option.map(|(id,_)|id)) {
                            let value = patch.get("value").or(direct_option.map(|(_,value)|value)).cloned().unwrap_or(serde_json::Value::Null);
                            let model_id = patch
                                .get("expectedModel")
                                .and_then(|v| v.as_str())
                                .map(str::to_owned)
                                .or_else(|| {
                                    runtime.store.snapshot(&key).and_then(|snap| {
                                        snap.config_options
                                            .iter()
                                            .find(|o| o.id == "model" || o.category == "model")
                                            .and_then(|o| o.value.as_str())
                                            .map(str::to_owned)
                                    })
                                });
                            let acp_snapshot = if provider==ProviderId::Acp {runtime.store.snapshot(&key)}else{None};
                            let acp_scope=acp_snapshot.as_ref().and_then(|snapshot|drivers::acp::acp_defaults_scope(&runtime.store,snapshot));
                            let model_control=acp_snapshot.as_ref().is_some_and(|snapshot|drivers::acp::acp_catalog(snapshot).config_options.iter().any(|option|option.id==config_id&&option.category=="model"));
                            let session_snapshot=runtime.store.snapshot(&key);
                            let runtime_id=acp_snapshot.as_ref().and_then(|snapshot|snapshot.native_ext["runtimeId"].as_str())
                                .or_else(||session_snapshot.as_ref().and_then(|snapshot|snapshot.canonical_meta.runtime_id.as_deref()))
                                .or(ctx.runtime_id.as_deref());
                            let _ = runtime.provider_defaults.upsert_option_scoped(
                                &ctx.profile,provider,runtime_id,config_id,value,model_id.as_deref(),None,acp_scope.as_deref(),model_control,
                            );
                        }
                    }
                    Json(json!({ "success": true, "result": reply })).into_response()
                }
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
            let resource_snapshot=runtime.store.snapshot(&key);
            let home=runtime.store.sync().map(|s|s.home_dir());
            match driver.delete_session(&ctx, &key).await {
                Ok(reply) => {
                    match runtime.store.remove_session(&key) {
                        Ok(()) => {
                            if let Err(error)=runtime.turn_receipts.clear_session(&key){eprintln!("[session_runtime] unable to retire send receipts: {error}");}
                            let committed=resources::release_native(home,&key,resource_snapshot.as_ref()).await;
                            Json(json!({ "success": true, "result": reply,"resourcesPending":!committed })).into_response()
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
                            patch: title_generation::manual_rename_patch(&runtime.store,&key,&title),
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
            let resource_snapshot=runtime.store.snapshot(&key);
            let home=runtime.store.sync().map(|s|s.home_dir());
            match driver.fork_session(&ctx, &key, params).await {
                Ok(snapshot) => {
                    let committed=resources::fork_native(home,&key,resource_snapshot.as_ref(),&snapshot).await;
                    Json(json!({ "success": true, "snapshot": snapshot,"resourcesPending":!committed })).into_response()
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
                Ok(reply) => {
                    if reply["accepted"] != false && reply["success"] != false {
                        runtime.memory_recall.forget(&key);
                    }
                    Json(json!({ "success": true, "result": reply })).into_response()
                },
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
                Ok(reply) => {
                    if reply["accepted"] != false && reply["success"] != false {
                        runtime.memory_recall.forget(&key);
                    }
                    Json(json!({ "success": true, "result": reply })).into_response()
                },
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
            // Native sampling/control is an independent read-only answer; unlike
            // ordinary actions it must not wait behind or block a running turn.
            // Its driver validates the exact live owner/turn at dispatch and receipt.
            let _session_guard = if action==drivers::side_question::ACTION &&
                matches!(provider,ProviderId::Codex|ProviderId::Claude){None}
                else{Some(runtime.lock_session(&key).await)};
            match driver.native_action(&ctx, &key, &action, params).await {
                Ok(reply) => Json(json!({ "success": true, "result": reply })).into_response(),
                Err(e) => err_response(e),
            }
        }
    }
}
