//! Unified Rust SessionRuntime: single source of truth for sessions, projections,
//! and provider command execution across all clients.

pub mod at_rest_catalog;
pub mod provider_defaults;
pub mod auth_catalog;
pub(crate) mod cli_stop_idle;
pub(crate) mod inventory_receipt;
pub(crate) mod residency;
pub mod driver;
pub mod drivers;
pub mod host_requests;
pub(crate) mod provider_capabilities;
mod provider_selection;
mod external_mcp;
pub(crate) mod design_preview;
mod queue_projection;
mod draft_controls;
pub mod store;
pub mod stream;
pub mod subagent_types;
pub mod sync;
pub mod types;
pub(crate) mod voice_turns;
mod scheduled_turn;
mod turn_receipts;
mod memory_jobs;
mod github_ci;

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

const MAX_COMMAND_BYTES: usize = 64 * 1024 * 1024;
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

pub type ParkProviderFn = Arc<
    dyn Fn(ProviderId) -> std::pin::Pin<Box<dyn std::future::Future<Output = usize> + Send>>
        + Send
        + Sync,
>;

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
    park_provider: Option<ParkProviderFn>,
    host_requests: Option<host_requests::HostRequests>,
    session_locks: Arc<Vec<tokio::sync::Mutex<()>>>,
    prewarm_sweep_lock: Arc<tokio::sync::Mutex<()>>,
    typing_prewarm_inflight: Arc<std::sync::Mutex<std::collections::HashSet<(String, ProviderId)>>>,
    turn_receipts: Arc<turn_receipts::TurnReceiptStore>,
    memory_jobs: memory_jobs::MemoryJobs,
    active_commands:Arc<std::sync::atomic::AtomicUsize>,
    idle_admission: Arc<std::sync::Mutex<()>>,
    voice: crate::voice_service::VoiceService,
    workspace_root:Option<std::path::PathBuf>,
    workspace_gate:Arc<tokio::sync::RwLock<()>>,
    team_workspace_leases:Option<Arc<dyn Fn(Option<&str>,&str)->bool+Send+Sync>>,
}

pub(crate) struct CommandLease(Arc<std::sync::atomic::AtomicUsize>);
impl Drop for CommandLease{fn drop(&mut self){self.0.fetch_sub(1,std::sync::atomic::Ordering::AcqRel);}}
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
            park_provider: None,
            host_requests: None,workspace_root:None,team_workspace_leases:None,host_work:None,
            active_commands:Arc::new(std::sync::atomic::AtomicUsize::new(0)),
        }
    }

    pub fn builder_with_home(home_dir: std::path::PathBuf) -> SessionRuntimeBuilder {
        SessionRuntimeBuilder {
            store: SessionStore::with_home_dir(home_dir.clone()),
            drivers: HashMap::new(),
            auth: auth_catalog::AuthCatalog::with_home_dir(home_dir.clone()),
            at_rest_controls: at_rest_catalog::AtRestControlCatalog::with_home_dir(home_dir.clone()),
            provider_defaults: provider_defaults::ProviderDefaultsStore::with_home_dir(home_dir.clone()),
            shutdown: None,
            lifecycle: Arc::new(std::sync::RwLock::new(load_runtime_policy(&home_dir))),lifecycle_path:Some(home_dir.join("runtime-lifecycle-policy.json")),
            runtime_status: None,
            park_provider: None,
            host_requests: None,workspace_root:None,team_workspace_leases:None,host_work:None,
            active_commands:Arc::new(std::sync::atomic::AtomicUsize::new(0)),
        }
    }

    pub(crate) fn command_lease(&self)->CommandLease{
        let _admission=self.idle_admission.lock().unwrap_or_else(|e|e.into_inner());
        self.active_commands.fetch_add(1,std::sync::atomic::Ordering::AcqRel);
        CommandLease(self.active_commands.clone())
    }

    /// Native idle retirement closes admission before any subsequent command
    /// can commit work. The explicit user shutdown remains a separate action.
    pub(crate) fn begin_idle_shutdown(&self, profile: &str, shutdown: &tokio::sync::watch::Sender<bool>) -> bool {
        let _admission = self.idle_admission.lock().unwrap_or_else(|e| e.into_inner());
        let receipt = self.host_idle_receipt();
        if receipt["canRetire"] != true || receipt["profile"].as_str() != Some(profile) {
            return false;
        }
        if !self.host_requests.as_ref().and_then(|h|h.observed_activity()).is_some_and(|a|
            !a.foreground && !a.external_work && a.profile == profile) { return false; }
        shutdown.send_replace(true);
        true
    }
    pub(crate) fn independent_host_work(&self)->bool{self.active_commands.load(std::sync::atomic::Ordering::Acquire)>0||self.auth.has_signing_in()||self.host_requests.as_ref().is_some_and(|b|b.has_pending_work())||self.host_work.as_ref().is_some_and(|f|f())}
    fn host_idle_receipt(&self)->serde_json::Value{
        let activity=self.host_requests.as_ref().and_then(|b|b.observed_activity());let pending=self.host_requests.as_ref().is_some_and(|b|b.has_pending_work());
        let active_sessions=[ProviderId::Codex,ProviderId::Claude,ProviderId::Opencode,ProviderId::Acp,ProviderId::Agy,ProviderId::Dsh].into_iter().any(|p|self.store.provider_has_active_work(p));
        let active_commands=self.active_commands.load(std::sync::atomic::Ordering::Acquire)>0;let team=self.host_work.as_ref().is_some_and(|f|f());let auth=self.auth.has_signing_in();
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
            .route("/api/v2/providers/prewarm", post(post_providers_prewarm))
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
            .route("/api/v2/sessions/receipt", post(read_send_receipt).layer(DefaultBodyLimit::max(MAX_COMMAND_BYTES)))
            .route("/api/local/automation/execute", post(scheduled_turn::execute))
            .route("/api/local/external-mcp", post(external_mcp::call))
            .route("/api/local/automation/cancel", post(scheduled_turn::cancel))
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
                        store,
                        shutdown: self.shutdown.clone(),
                    }),
            )
            .merge(auth.routes())
            .merge(github_ci::routes(self.clone()))
            .merge(provider_selection::routes(self.store.provider_selection_path(),self.host_requests.clone()))
            .merge(crate::services::worktrees::routes(self.clone(),self.workspace_root.clone()))
            .merge(crate::services::comparison::routes(self.clone(),self.workspace_root.clone()))
            .merge(crate::services::shared_mcp::routes(self.host_requests.clone()))
            .merge(self.voice.routes(self.host_requests.clone()))
            .merge(crate::services::agy_extras::native_extension_routes(
                self.host_requests.clone(),
                self.store.sync().map(|sync| sync.home_dir().clone()),
            ));
        if let Some(broker)=self.host_requests.as_ref(){routes.merge(broker.routes())}else{routes}
    }
}

pub struct SessionRuntimeBuilder {
    active_commands:Arc<std::sync::atomic::AtomicUsize>,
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
    park_provider: Option<ParkProviderFn>,
    host_requests: Option<host_requests::HostRequests>,
}

impl SessionRuntimeBuilder {
    pub(crate) fn native_work_counter(&self)->Arc<std::sync::atomic::AtomicUsize>{self.active_commands.clone()}
    pub(crate) fn with_host_work(mut self,check:Arc<dyn Fn()->bool+Send+Sync>)->Self{self.host_work=Some(check);self}
    pub fn with_workspace_root(mut self,root:std::path::PathBuf)->Self{self.workspace_root=Some(root);self}
    pub(crate) fn with_team_workspace_leases(mut self,leases:Arc<dyn Fn(Option<&str>,&str)->bool+Send+Sync>)->Self{self.team_workspace_leases=Some(leases);self}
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

    pub fn with_host_requests(mut self,broker:host_requests::HostRequests)->Self {self.host_requests=Some(broker);self}

    pub fn with_runtime_status(
        mut self,
        status: Arc<dyn Fn() -> serde_json::Value + Send + Sync>,
    ) -> Self {
        self.runtime_status = Some(status);
        self
    }

    pub fn with_park_provider(mut self, park: ParkProviderFn) -> Self {
        self.park_provider = Some(park);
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
            park_provider: self.park_provider,
            host_requests: self.host_requests,workspace_root:self.workspace_root,workspace_gate:Arc::new(tokio::sync::RwLock::new(())),team_workspace_leases:self.team_workspace_leases,
            session_locks: new_session_locks(),
            prewarm_sweep_lock: Arc::new(tokio::sync::Mutex::new(())),
            typing_prewarm_inflight: Arc::new(std::sync::Mutex::new(std::collections::HashSet::new())),
            turn_receipts: Arc::new(receipts),
            memory_jobs,
            active_commands:self.active_commands,
            idle_admission:Arc::new(std::sync::Mutex::new(())),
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
                provider,config_options:Vec::new(),native_ext:serde_json::Value::Null},"source":"atRestMiss"})).into_response();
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
                for option in &snapshot.config_options {
                    if !catalog.config_options.iter().any(|candidate| candidate.id == option.id) {
                        catalog.config_options.push(option.clone());
                    }
                }
            }
            let snapshot_values = current.as_ref().map(|s| s.config_options.iter().map(|o| (o.id.clone(), o.value.clone())).collect::<serde_json::Map<String, serde_json::Value>>());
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
                "snapshotValues": snapshot_values
            })).into_response();
        }
    }
    if cache_only {
        return Json(json!({
            "success": true,
            "profile": ctx.profile,
            "catalog": types::ProviderControlCatalog { provider, config_options: Vec::new(), native_ext: serde_json::Value::Null },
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
            } else if let Some(snapshot) = current.as_ref().filter(|s| !s.config_options.is_empty()) {
                (types::ProviderControlCatalog { provider, config_options: snapshot.config_options.clone(), native_ext: serde_json::Value::Null }, "sessionCached", "cached", None, Some(err.message))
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
        for option in &snapshot.config_options {
            if !catalog.config_options.iter().any(|candidate|candidate.id==option.id){catalog.config_options.push(option.clone());}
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
    }
    if key.is_none() {
        runtime.provider_defaults.apply_to_catalog(&ctx.profile, provider, ctx.runtime_id.as_deref(), &mut catalog);
    }
    let snapshot_values=current.as_ref().map(|s|s.config_options.iter().map(|o|(o.id.clone(),o.value.clone())).collect::<serde_json::Map<String,serde_json::Value>>());
    Json(json!({"success":true,"profile":ctx.profile,"catalog":catalog,"source":source,"freshness":freshness,"updatedAtMs":updated_at_ms,"catalogError":error,
        "snapshotRevision":current.as_ref().map(|s|s.revision),"snapshotEpoch":current.as_ref().map(|s|s.bridge_epoch),"snapshotValues":snapshot_values})).into_response()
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

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
enum PrewarmMode {
    #[default]
    Sweep,
    Typing,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct PrewarmProvidersRequest {
    #[serde(default)]
    providers: Vec<ProviderId>,
    #[serde(default)]
    mode: PrewarmMode,
    #[serde(default)]
    profile: Option<String>,
    #[serde(default)]
    runtime_id: Option<String>,
    #[serde(default)]
    cwd: Option<String>,
    #[serde(default)]
    force: bool,
}

struct TypingPrewarmGuard {
    inflight: Arc<std::sync::Mutex<std::collections::HashSet<(String, ProviderId)>>>,
    key: (String, ProviderId),
}

impl Drop for TypingPrewarmGuard {
    fn drop(&mut self) {
        self.inflight
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .remove(&self.key);
    }
}

async fn post_providers_prewarm(
    State(runtime): State<SessionRuntime>,
    headers: HeaderMap,
    Json(req): Json<PrewarmProvidersRequest>,
) -> Response {
    if req.cwd.as_deref().is_some_and(|cwd| cwd.is_empty() || cwd.chars().any(char::is_control)) {
        return err_response(DriverError::bad_request("Invalid prewarm cwd"));
    }
    let mut base_ctx = match transport_context(&headers, req.profile.clone(), req.runtime_id.clone()) {
        Ok(ctx) => ctx,
        Err(err) => return err_response(err),
    };
    base_ctx.host_requests = runtime.host_requests.clone();

    // Deduplicate providers while preserving caller priority order (active provider first).
    let mut ordered = Vec::new();
    for provider in req.providers {
        if !ordered.contains(&provider) {
            ordered.push(provider);
        }
    }
    if ordered.is_empty() {
        return err_response(DriverError::bad_request("At least one provider is required"));
    }

    match req.mode {
        PrewarmMode::Typing => {
            let provider = ordered[0];
            if runtime
                .host_requests
                .as_ref()
                .and_then(|b| b.observed_activity())
                .is_some_and(|a| a.pressure)
            {
                return Json(json!({
                    "success": true,
                    "mode": "typing",
                    "profile": base_ctx.profile,
                    "warmedCount": 0,
                    "results": [{"provider": provider, "status": "skippedPressure", "parked": false}],
                }))
                .into_response();
            }
            let dedup_key = (base_ctx.profile.clone(), provider);
            let inserted = runtime
                .typing_prewarm_inflight
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .insert(dedup_key.clone());
            if !inserted {
                return Json(json!({
                    "success": true,
                    "mode": "typing",
                    "profile": base_ctx.profile,
                    "warmedCount": 0,
                    "results": [{"provider": provider, "status": "inFlight", "parked": false}],
                }))
                .into_response();
            }
            let _guard = TypingPrewarmGuard {
                inflight: runtime.typing_prewarm_inflight.clone(),
                key: dedup_key,
            };
            let Ok(driver) = runtime.driver(provider) else {
                return Json(json!({
                    "success": true,
                    "mode": "typing",
                    "profile": base_ctx.profile,
                    "warmedCount": 0,
                    "results": [{"provider": provider, "status": "unsupported", "parked": false}],
                }))
                .into_response();
            };
            let scope = control_catalog_scope(&runtime, &base_ctx, provider, req.cwd.as_deref());
            let inventory=runtime.at_rest_controls.inventory_revision(&base_ctx.profile,provider,base_ctx.runtime_id.as_deref());
            match driver.control_catalog(&base_ctx, None, req.cwd.as_deref()).await {
                Ok(catalog) => {
                    let captured = catalog.provider == provider &&
                        control_catalog_scope(&runtime, &base_ctx, provider, req.cwd.as_deref()) == scope &&
                        runtime.at_rest_controls.upsert_observed_scoped(
                            &base_ctx.profile,
                            base_ctx.runtime_id.as_deref(),
                            catalog,
                            None, inventory, scope.as_deref(),
                        ).is_some();
                    Json(json!({
                        "success": true,
                        "mode": "typing",
                        "profile": base_ctx.profile,
                        "warmedCount": if captured { 1 } else { 0 },
                        "results": [{"provider": provider, "status": if captured { "warmed" } else { "inventoryChanged" }, "parked": false}],
                    }))
                    .into_response()
                }
                Err(err) => Json(json!({
                    "success": true,
                    "mode": "typing",
                    "profile": base_ctx.profile,
                    "warmedCount": 0,
                    "results": [{"provider": provider, "status": "failed", "parked": false, "error": err.message}],
                }))
                .into_response(),
            }
        }
        PrewarmMode::Sweep => {
            let _sweep_guard = runtime.prewarm_sweep_lock.lock().await;
            let mut results = Vec::with_capacity(ordered.len());
            let mut warmed_count = 0usize;
            let mut stopped_reason: Option<&'static str> = None;

            for provider in ordered {
                if runtime.shutdown.as_ref().is_some_and(|rx| *rx.borrow()) {
                    stopped_reason = Some("cancelledShutdown");
                    break;
                }
                if let Some(activity) = runtime
                    .host_requests
                    .as_ref()
                    .and_then(|b| b.observed_activity())
                {
                    if activity.pressure {
                        stopped_reason = Some("pausedPressure");
                        break;
                    }
                    if !activity.foreground {
                        stopped_reason = Some("pausedBackground");
                        break;
                    }
                }

                let scope = control_catalog_scope(&runtime, &base_ctx, provider, req.cwd.as_deref());
                let controls_fresh = runtime
                    .at_rest_controls
                    .get_scoped(&base_ctx.profile, provider, base_ctx.runtime_id.as_deref(), scope.as_deref())
                    .is_some_and(|entry| entry.freshness(None) == at_rest_catalog::CatalogFreshness::Fresh);
                let auth_present = runtime
                    .auth
                    .get_for_runtime(&base_ctx.profile, provider, base_ctx.runtime_id.as_deref())
                    .is_some_and(|s| s.phase != auth_catalog::AuthPhase::Unknown);
                if !req.force && controls_fresh && auth_present {
                    results.push(json!({
                        "provider": provider,
                        "status": "alreadyFresh",
                        "parked": false,
                    }));
                    continue;
                }

                let Ok(driver) = runtime.driver(provider) else {
                    results.push(json!({
                        "provider": provider,
                        "status": "unsupported",
                        "parked": false,
                    }));
                    continue;
                };

                let mut captured_any = false;
                let mut error_msg: Option<String> = None;

                let inventory=runtime.at_rest_controls.inventory_revision(&base_ctx.profile,provider,base_ctx.runtime_id.as_deref());
                match driver.control_catalog(&base_ctx, None, req.cwd.as_deref()).await {
                    Ok(catalog) if catalog.provider == provider &&
                        control_catalog_scope(&runtime, &base_ctx, provider, req.cwd.as_deref()) == scope => {
                        captured_any = runtime.at_rest_controls.upsert_observed_scoped(
                            &base_ctx.profile,
                            base_ctx.runtime_id.as_deref(),
                            catalog,
                            None, inventory, scope.as_deref(),
                        ).is_some();
                    }
                    Ok(_) => {}
                    Err(err) => {
                        error_msg = Some(err.message);
                    }
                }

                let inventory=runtime.auth.inventory_revision(&base_ctx.profile,provider,base_ctx.runtime_id.as_deref());
                match driver.probe_auth(&base_ctx).await {
                    Ok(mut observed)
                        if observed.profile == base_ctx.profile
                            && observed.provider == provider
                            && !observed.runtime_id.as_deref().zip(base_ctx.runtime_id.as_deref()).is_some_and(|(a,b)| a!=b) =>
                    {
                        if observed.runtime_id.is_none() {
                            observed.runtime_id = base_ctx.runtime_id.clone();
                        }
                        if !(provider == ProviderId::Acp && base_ctx.instance_id.is_some())
                            && !(observed.runtime_id.is_none() && base_ctx.instance_id.is_some())
                        {
                            captured_any |= runtime.auth.upsert_observed(observed,inventory).is_some();
                        } else if inventory.is_ok() && runtime.auth.inventory_revision(&base_ctx.profile,provider,base_ctx.runtime_id.as_deref())==inventory { captured_any=true; }
                    }
                    Ok(_) => {}
                    Err(err) => {
                        if error_msg.is_none() {
                            error_msg = Some(err.message);
                        }
                    }
                }

                // Android owns native CLI lifetimes. A read-only catalog/auth
                // observation must never stop one of its launched instances.
                let mut parked = false;
                if let Some(park) = runtime.park_provider.as_ref()
                    .filter(|_| !runtime.host_requests.as_ref().is_some_and(|b| b.has_android_binding())) {
                    let focused = runtime
                        .host_requests
                        .as_ref()
                        .and_then(|b| b.observed_activity())
                        .is_some_and(|a| {
                            a.foreground
                                && a.focus
                                    .as_ref()
                                    .is_some_and(|f| f.provider == Some(provider))
                        });
                    if !focused
                        && !runtime.store.provider_has_active_work(provider)
                        && !runtime.independent_host_work()
                    {
                        parked = park(provider).await > 0;
                    }
                }

                if captured_any {
                    warmed_count += 1;
                    results.push(json!({
                        "provider": provider,
                        "status": "warmed",
                        "parked": parked,
                    }));
                } else {
                    results.push(json!({
                        "provider": provider,
                        "status": "failed",
                        "parked": parked,
                        "error": error_msg,
                    }));
                }
            }

            Json(json!({
                "success": true,
                "mode": "sweep",
                "profile": base_ctx.profile,
                "warmedCount": warmed_count,
                "stoppedReason": stopped_reason,
                "results": results,
            }))
            .into_response()
        }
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

pub(crate) fn enrich_session_summary(store: &SessionStore, summary: &mut types::SessionSummary) -> bool {
    let Some(snap) = store.snapshot(&summary.key) else {
        summary.canonical_meta.runtime_id = store::canonical_runtime_id(summary.key.provider, &summary.native_ext);
        return false;
    };
    let pending = snap.pending_approvals.len();
    summary.pending_approval_count = pending.min(u32::MAX as usize) as u32;
    summary.canonical_meta = snap.canonical_meta.clone();
    if summary.canonical_meta.runtime_id.is_none() {
        summary.canonical_meta.runtime_id = store::canonical_runtime_id(summary.key.provider, &summary.native_ext);
    }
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
    summary.key.provider == ProviderId::Agy && snap.native_ext["agclioAutoTitleSeed"].is_string()
        && matches!(summary.native_ext["titleSource"].as_str(), Some("annotation" | "summary"))
}

async fn list_sessions(
    State(runtime): State<SessionRuntime>,
    headers: HeaderMap,
    Query(query): Query<ListQuery>,
) -> Response {
    let _active=runtime.command_lease();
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
    let mut provider_errors = serde_json::Map::new();
    for provider in providers {
        if let Ok(driver) = runtime.driver(provider) {
            match driver.list_sessions(&ctx).await {
                Ok(mut rows) => sessions.append(&mut rows),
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
        if enrich_session_summary(&runtime.store, summary) {
            let runtime = runtime.clone();
            let ctx = ctx.clone();
            let summary = summary.clone();
            // A history read must never wait for optional title correction.
            tokio::spawn(async move {
                // Do not queue title work ahead of actual user commands. The existing
                // session lock serializes a manual rename with this optional correction.
                let Ok(_guard) = runtime.session_locks[runtime.session_lock_shard(&summary.key)].try_lock() else { return; };
                let _active = runtime.command_lease();
                if let Ok(driver) = runtime.driver(summary.key.provider) {
                    let _ = tokio::time::timeout(std::time::Duration::from_secs(5),
                        driver.repair_automatic_title(&ctx, &summary)).await;
                }
            });
        }
    }
    if let (Some(sync), Some(epoch)) = (runtime.store.sync(), catalog_epoch) {
        sync.seed_catalog_summaries(&ctx.profile, &sessions, epoch);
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
    let lifecycle = *runtime.lifecycle.read().unwrap_or_else(|e| e.into_inner());
    let tool_names = ["git", "node", "npm", "python3", "codex", "claude", "opencode", "dsh", "gh"];
    let mut tools = serde_json::Map::new();
    for tool in tool_names {
        let resolved = find_executable_in_path(tool);
        tools.insert(
            tool.to_owned(),
            json!({
                "installed": resolved.is_some(),
                "path": resolved,
            }),
        );
    }
    let mut provider_rows = Vec::new();
    for cap in runtime.provider_capabilities(None) {
        let auth = runtime.auth.get_or_unknown(&ctx.profile, cap.provider);
        let cli_bin = match cap.provider {
            ProviderId::Codex => Some("codex"),
            ProviderId::Claude => Some("claude"),
            ProviderId::Opencode => Some("opencode"),
            ProviderId::Dsh => Some("dsh"),
            ProviderId::Acp | ProviderId::Agy => None,
        };
        // On Android the bridge runs in the Android host process whose PATH does not contain
        // Linux rootfs CLIs; return null (unknown) so Android runtime inventory remains authoritative.
        let binary_installed = if cfg!(target_os = "android") {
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
    Json(json!({
        "success": true,
        "profile": ctx.profile,
        "lifecycle": lifecycle,
        "environment": {
            "os": std::env::consts::OS,
            "arch": std::env::consts::ARCH,
            "tools": tools,
        },
        "providers": provider_rows,
    }))
    .into_response()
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
    Json(json!({ "success": true, "snapshot": snapshot })).into_response()
}

/// Compose at the native admission point, not in a separate UI round trip.
async fn prepare_interactive_composer(
    runtime: &SessionRuntime, key: &SessionKey, params: &mut serde_json::Value, text: &str,
    infer_native: bool,
) -> Result<Option<String>, DriverError> {
    let Some(intent) = params.as_object_mut().and_then(|map| map.remove("agclioComposer")) else { return Ok(None); };
    if !intent.is_object() { return Err(DriverError::bad_request("Invalid composer intent")); }
    let explicit = match intent.get("nativeName") {
        None => None,
        Some(v) => Some(v.as_str().ok_or_else(|| DriverError::bad_request("Invalid native slash name"))?),
    };
    let detected = if infer_native && explicit.is_none() {
        crate::services::prompt_pipeline::leading_slash_name(text).filter(|name| {
            runtime.store.inspect_snapshot(key, |snapshot| snapshot.slash_commands.iter().any(|cmd| {
                cmd.name.trim_start_matches('/').eq_ignore_ascii_case(name)
            })).unwrap_or(false)
        })
    } else { None };
    let native = explicit.or(detected);
    let result = crate::services::prompt_pipeline::prepare_composer_text(
        runtime.store.sync().map(|sync| sync.home_dir().as_path()), &key.profile, key.provider.as_str(),
        text, intent["firstTurn"].as_bool().unwrap_or(false), native,
    ).await.map_err(|error| if error.kind() == std::io::ErrorKind::InvalidInput {
        DriverError::bad_request(error.to_string())
    } else { DriverError::unavailable("Cannot read the current profile's prompt catalog") })?;
    if native.is_some() {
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
    Ok(Some(result))
}

/// A product comparison sends a fixed task through the same command path as chat.
pub(crate) async fn dispatch_comparison_task(runtime:SessionRuntime, headers:HeaderMap,
    profile:String, runtime_id:Option<String>, key:SessionKey, task:String, txn:String) -> Response {
    dispatch_command(State(runtime),headers,Query(CommandQuery{profile:Some(profile),runtime_id}),
        Json(SessionCommand::Send{provider:key.provider,conversation_id:key.conversation_id,
            input:json!(task),attachments:vec![],params:json!({}),timeout_ms:None,
            client_txn_id:Some(txn),delivery_mode:None})).await
}

// Read-only recovery of the exact native admission fingerprint. A missing or
// reserved row never invokes a driver and does not authorize automatic replay.
async fn read_send_receipt(
    State(runtime): State<SessionRuntime>,
    headers: HeaderMap,
    Query(query): Query<CommandQuery>,
    Json(command): Json<SessionCommand>,
) -> Response {
    let ctx = match transport_context(&headers, query.profile, query.runtime_id) {
        Ok(c) => c, Err(e) => return err_response(e),
    };
    let SessionCommand::Send {provider, conversation_id, input, attachments, mut params,
        client_txn_id: Some(id), delivery_mode, ..} = command else {
        return err_response(DriverError::bad_request("A send intent ID is required"));
    };
    if id.is_empty() || id.len()>128 || id.trim()!=id || id.chars().any(char::is_control) ||
        params.get("clientTxnId").is_some_and(|v|v.as_str()!=Some(id.as_str())) {
        return err_response(DriverError::bad_request("Invalid send intent ID"));
    }
    let key = match SessionKey::validated(&ctx.profile,provider,conversation_id) {
        Ok(k)=>k,Err(e)=>return err_response(DriverError::bad_request(e)),
    };
    let _guard = runtime.lock_session(&key).await;
    let owner = runtime.store.inspect_snapshot(&key,|s|s.canonical_meta.runtime_id.clone()).flatten();
    if let (Some(expected),Some(actual))=(ctx.runtime_id.as_deref(),owner.as_deref()){
        if expected!=actual{return err_response(DriverError::conflict("Session belongs to another runtime"));}
    }
    // Same product-only metadata removal as dispatch_command/send.
    let _ = memory_jobs::take_config(&mut params);
    let fingerprint=match turn_receipts::fingerprint(&key,ctx.runtime_id.as_deref().or(owner.as_deref()),
        &ctx,&input,&attachments,&params,delivery_mode.as_ref()) {
        Ok(f)=>f,Err(_)=>return err_response(DriverError::bad_request("Cannot fingerprint send intent")),
    };
    match runtime.turn_receipts.lookup(&key,&id,&fingerprint) {
        Ok(turn_receipts::Lookup::Accepted(ack))=>Json(json!({"success":true,"receiptStatus":"accepted","result":ack})).into_response(),
        Ok(turn_receipts::Lookup::Missing)=>Json(json!({"success":true,"receiptStatus":"missing"})).into_response(),
        Ok(turn_receipts::Lookup::Unconfirmed)=>Json(json!({"success":true,"receiptStatus":"unconfirmed"})).into_response(),
        Ok(turn_receipts::Lookup::Mismatch)=>err_response(turn_receipts::mismatched()),
        Err(_)=>err_response(turn_receipts::unconfirmed()),
    }
}

async fn dispatch_command(
    State(runtime): State<SessionRuntime>,
    headers: HeaderMap,
    Query(query): Query<CommandQuery>,
    Json(command): Json<SessionCommand>,
) -> Response {
    let _active=runtime.command_lease();
    if runtime.is_shutting_down() && !matches!(command, SessionCommand::Cancel { .. }) {
        return err_response(DriverError::unavailable("Bridge is shutting down"));
    }
    let mut ctx = match transport_context(&headers, query.profile, query.runtime_id) {
        Ok(c) => c,
        Err(e) => return err_response(e),
    };
    ctx.host_requests=runtime.host_requests.clone();
    if let (Some(requested), Some((provider, id))) = (ctx.runtime_id.as_deref(), command.session_target()) {
        let key = match SessionKey::validated(&ctx.profile, provider, id) {
            Ok(key) => key,
            Err(err) => return err_response(DriverError::bad_request(err)),
        };
        if runtime.store.inspect_snapshot(&key, |snapshot| {
            snapshot.canonical_meta.runtime_id.as_deref().is_some_and(|owner| owner != requested)
        }).unwrap_or(false) {
            return err_response(DriverError::conflict("Session belongs to another runtime"));
        }
    }
    let _workspace_admission=if matches!(&command,SessionCommand::Create{..}|SessionCommand::Resume{..}){Some(runtime.workspace_read_guard().await)}else{None};
    match command {
        SessionCommand::Create { provider, mut params } => {
            if provider==ProviderId::Acp {
                if params["agclioAcpDraft"]["preview"]!=true {
                    let stored=params["agclioAcpDraft"]["id"].as_str().and_then(|id|SessionKey::validated(&ctx.profile,provider,id).ok())
                        .and_then(|key|drivers::acp::acp_catalog_snapshot(&runtime.store,&key,ctx.runtime_id.as_deref(),params["providerId"].as_str(),params["cwd"].as_str()));
                    if let Some(scope)=stored.as_ref().and_then(|snapshot|drivers::acp::acp_defaults_scope(&runtime.store,snapshot)){
                        runtime.provider_defaults.merge_into_draft_controls_scoped(&ctx.profile,provider,ctx.runtime_id.as_deref(),&mut params,Some(&scope));
                    }
                }
            } else { runtime.provider_defaults.merge_into_draft_controls(&ctx.profile, provider, ctx.runtime_id.as_deref(), &mut params); }
            if let Err(error) = draft_controls::create(provider, &mut params) { return err_response(error); }
            // Remove the product-only extraction configuration before native RPC.
            let _=memory_jobs::take_config(&mut params);
            let voice_txn=match voice_turns::take_tracked(&mut params,runtime.host_requests.as_ref().is_some_and(|h|h.authorized(&headers))){Ok(v)=>v,Err(e)=>return err_response(e)};
            if voice_txn.as_deref().is_some_and(|id|runtime.voice.turns.is_scheduled(&ctx.profile,id))&&!runtime.host_requests.as_ref().is_some_and(|h|h.authorized(&headers)){return err_response(DriverError::bad_request("Scheduled transaction requires host control"));}
            if voice_txn.is_some(){return err_response(DriverError::bad_request("Voice turns require an existing native session"));}
            if let Some(id)=voice_txn.as_deref(){params["clientMessageId"]=json!(id);}
            let driver = match runtime.driver(provider) {
                Ok(d) => d,
                Err(e) => return err_response(e),
            };
            let home=runtime.store.sync().map(|s|s.home_dir());
            let key=SessionKey{profile:ctx.profile.clone(),provider,conversation_id:"pending-create".into()};
            let resource=match resources::stage_native(home,&key,None,&[],&mut params,true).await{Ok(v)=>v,Err(e)=>return err_response(DriverError::bad_request(e.to_string()))};
            if let Err(e)=runtime.voice.turns.admit_create(&ctx,voice_txn.as_deref()){resources::abort_native(home,resource,true).await;return err_response(e);}
            if !runtime.voice.turns.allow_dispatch(&ctx.profile,voice_txn.as_deref()){resources::abort_native(home,resource,true).await;return err_response(DriverError::conflict("Voice transaction ended before create"));}
            match driver.create_session(&ctx, params).await {
                Ok(snapshot) => {
                    let committed=resources::finish_native(home,resource,&snapshot.key,Some(&snapshot)).await;
                    Json(json!({ "success": true, "snapshot": snapshot,"resourcesPending":!committed })).into_response()
                }
                Err(e) => {runtime.voice.turns.fail(&ctx.profile,voice_txn.as_deref(),e.message.clone());resources::abort_native(home,resource,matches!(e.outcome,Some("notDispatched"|"notSupported"))).await;err_response(e)},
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
            // Background extraction preferences cannot change native send idempotency.
            let mut params = params;
            let extraction=memory_jobs::take_config(&mut params);
            let txn_id = match client_txn_id {
                Some(id) if !id.trim().is_empty() && id.len()<=128 && id.trim()==id && !id.chars().any(char::is_control) => Some(id),
                Some(_) => return err_response(DriverError::bad_request("Invalid client transaction ID")),
                None=>None,
            };
            // Fingerprint before memory expansion, host-resource staging and
            // native bind mutation: only the caller's transport/intent matters.
            if let Some(id)=txn_id.as_deref() {
                if params.get("clientTxnId").is_some_and(|v|v.as_str()!=Some(id)) {
                    return err_response(DriverError::bad_request("Conflicting client transaction ID"));
                }
            }
            let _session_guard = runtime.lock_session(&key).await;
            // CI repair uses the ordinary Send path, but its user-reviewed
            // target workspace must still be this exact non-archived session.
            // Remove the product-only fence before native params/fingerprint.
            if let Some(expected)=params.as_object_mut().and_then(|p|p.remove("agclioCiTargetCwd")){
                if !expected.as_str().is_some_and(|cwd|github_ci::target_matches(&runtime,&key,ctx.runtime_id.as_deref(),cwd)){
                    let mut error=DriverError::conflict("CI repair target workspace or owner changed");
                    error.outcome=None;
                    return err_response(error);
                }
            }
            let fingerprint=if let Some(id)=txn_id.as_deref(){
                let owner=runtime.store.inspect_snapshot(&key,|s|s.canonical_meta.runtime_id.clone()).flatten();
                let f=match turn_receipts::fingerprint(&key,ctx.runtime_id.as_deref().or(owner.as_deref()),
                    &ctx,&input,&attachments,&params,delivery_mode.as_ref()){
                    Ok(f)=>f,Err(_)=>return err_response(DriverError::bad_request("Cannot fingerprint send intent")),
                };
                match runtime.turn_receipts.lookup(&key,id,&f){
                    Ok(turn_receipts::Lookup::Missing)=>{},
                    Ok(turn_receipts::Lookup::Accepted(ack))=>return Json(json!({"success":true,"result":ack,
                        "deduplicated":true,"receiptRecovered":true,"resourcesPending":true})).into_response(),
                    Ok(turn_receipts::Lookup::Unconfirmed)=>return err_response(turn_receipts::unconfirmed()),
                    Ok(turn_receipts::Lookup::Mismatch)=>return err_response(turn_receipts::mismatched()),
                    Err(_)=>return err_response(turn_receipts::unconfirmed()),
                }
                Some(f)
            }else{None};
            // Fingerprint above covers the original frozen intent, not its provider-specific projection.
            if provider != ProviderId::Acp && params["agclioComposer"]["firstTurn"] == true {
                runtime.provider_defaults.merge_into_draft_controls(&ctx.profile, provider, ctx.runtime_id.as_deref(), &mut params);
            }
            if let Err(error) = draft_controls::turn(provider, &mut params) { return err_response(error); }
            // Application voice receipt binds to the exact existing native send.
            let voice_txn=match voice_turns::take_tracked(&mut params,runtime.host_requests.as_ref().is_some_and(|h|h.authorized(&headers))){Ok(v)=>v,Err(e)=>return err_response(e)};
            if voice_txn.as_deref().is_some_and(|id|runtime.voice.turns.is_scheduled(&ctx.profile,id))&&!runtime.host_requests.as_ref().is_some_and(|h|h.authorized(&headers)){return err_response(DriverError::bad_request("Scheduled transaction requires host control"));}
            if voice_txn.as_deref().is_some_and(|id|txn_id.as_deref()!=Some(id)){return err_response(DriverError::bad_request("Voice transaction must match send idempotency ID"));}
            let input = if params.get("agclioComposer").is_some() {
                let Some(text) = input.as_str() else { return err_response(DriverError::bad_request("Composer input must be text")); };
                match prepare_interactive_composer(&runtime, &key, &mut params, text, true).await {
                    Ok(Some(prepared)) => json!(prepared),
                    Ok(None) => input,
                    Err(e) => return err_response(e),
                }
            } else { input };
            // Optional Rust-owned lexical memory recall when requested or enabled on params.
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
            let ctx=if voice_txn.is_some(){match driver.pin_voice_owner(&ctx,&key,&params).await{Ok(v)=>v,Err(e)=>return err_response(e)}}else{ctx};
            let home=runtime.store.sync().map(|s|s.home_dir());
            let resource_snapshot=runtime.store.snapshot(&key);
            let resource=match resources::stage_native(home,&key,resource_snapshot.as_ref(),&attachments,&mut params,false).await{Ok(v)=>v,Err(e)=>return err_response(DriverError::bad_request(e.to_string()))};
            if let Err(e)=runtime.voice.turns.admit_send(&runtime.store,&key,voice_txn.as_deref(),&ctx){resources::abort_native(home,resource,true).await;return err_response(e);}
            if !runtime.voice.turns.allow_dispatch(&ctx.profile,voice_txn.as_deref()){resources::abort_native(home,resource,true).await;return err_response(DriverError::conflict("Voice transaction ended before send"));}
            // The durable admission must precede the first possible native write.
            // Dropping this HTTP future cannot erase uncertainty or permit a replay.
            if let (Some(id),Some(f))=(txn_id.as_deref(),fingerprint.as_deref()) {
                if let Err(_)=runtime.turn_receipts.reserve(&key,id,f) {
                    let error=turn_receipts::unconfirmed();
                    runtime.voice.turns.fail(&ctx.profile,voice_txn.as_deref(),error.message.clone());
                    resources::abort_native(home,resource,true).await;
                    return err_response(error);
                }
            }
            let memory_job=if voice_txn.is_none(){if let (Some(config),Some(txn))=(extraction,txn_id.as_deref()){
                runtime.memory_jobs.reserve(&runtime,&key,txn,config,&input).await
            }else{None}}else{None};
            match driver
                .submit_turn(&ctx, &key, input, attachments, params, timeout_ms)
                .await
            {
                Ok(result) => {
                    // Save native admission before any cancellable post-send work.
                    // A receipt records delivery, not a fabricated finished turn.
                    let durable=match (txn_id.as_deref(),fingerprint.as_deref()){
                        (Some(id),Some(f))=>runtime.turn_receipts.accept(&key,id,f,&result).is_ok(),
                        _=>true,
                    };
                    if durable{runtime.memory_jobs.accept(memory_job,&result);}else{runtime.memory_jobs.rejected(memory_job,false);}
                    let after=runtime.store.snapshot(&key);
                    let committed=resources::finish_native(home,resource,&key,after.as_ref().or(resource_snapshot.as_ref())).await;
                    if runtime.voice.turns.accept(&runtime.store,voice_txn.as_deref(),&key,&result){if let Some(id)=voice_txn.as_deref(){runtime.voice.turns.cancel_exact(&runtime,&key,id).await;}}
                    Json(json!({ "success": true, "result": result,"resourcesPending":!committed,"receiptDurable":durable })).into_response()
                }
                Err(e)=>{
                    let not_dispatched=matches!(e.outcome,Some("notDispatched"|"notSupported"));
                    runtime.memory_jobs.rejected(memory_job,not_dispatched);
                    if not_dispatched {
                        if let (Some(id),Some(f))=(txn_id.as_deref(),fingerprint.as_deref()) {
                            // Only a native-confirmed rejection permits identical retry.
                            // If removal is not confirmed, preserve unknown instead.
                            if runtime.turn_receipts.release_rejected(&key,id,f).is_err(){
                                runtime.voice.turns.fail(&ctx.profile,voice_txn.as_deref(),"Native send receipt is unconfirmed");
                                resources::abort_native(home,resource,true).await;
                                return err_response(turn_receipts::unconfirmed());
                            }
                        }
                    }
                    runtime.voice.turns.fail(&ctx.profile,voice_txn.as_deref(),e.message.clone());
                    resources::abort_native(home,resource,not_dispatched).await;
                    err_response(e)
                },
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
                        let acp_legacy = if provider==ProviderId::Acp && patch.get("configId").is_none() {
                            patch.get("modelId").map(|value|("session/set_model",value)).or_else(||patch.get("modeId").map(|value|("session/set_mode",value)))
                        } else{None};
                        if let Some(config_id) = patch.get("configId").and_then(|v| v.as_str()).or(acp_legacy.map(|(id,_)|id)) {
                            let value = patch.get("value").or(acp_legacy.map(|(_,value)|value)).cloned().unwrap_or(serde_json::Value::Null);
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
                            let runtime_id=acp_snapshot.as_ref().and_then(|snapshot|snapshot.native_ext["runtimeId"].as_str()).or(ctx.runtime_id.as_deref());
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
