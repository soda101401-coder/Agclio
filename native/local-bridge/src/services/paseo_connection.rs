//! Paseo connection configuration, manual remote endpoint resolution, and v2 control routes.
//! Supports both AUTO (local owned `paseo_host::Host`) and MANUAL (`ws://` remote daemon with
//! localCredential / password / loopback-only none auth) in local and remote bridge modes.

#[path = "paseo_directory.rs"]
mod directory;

use crate::{
    paseo_host::{self, DaemonEndpoint, PaseoAuth},
    protocols::paseo as paseo_proto,
    session_runtime::drivers::paseo::connection::{Connection, PaseoServerInfo, REQUEST_TIMEOUT},
};
use axum::{
    Json, Router,
    extract::{Query, State},
    http::StatusCode,
    routing::{get, post},
};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::{
    fs::{self, OpenOptions},
    io::{self, Read, Write},
    os::unix::fs::OpenOptionsExt,
    path::{Path, PathBuf},
    sync::{
        Arc, Mutex as StdMutex,
        atomic::{AtomicU64, Ordering},
    },
    time::Duration,
};
use tokio::sync::RwLock;

const CONFIG_FILENAME: &str = "paseo-connection.json";
const DEFAULT_ENDPOINT: &str = "ws://127.0.0.1:6767/ws";
const REFRESH_PROVIDERS_TIMEOUT: Duration = Duration::from_secs(120);

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum PaseoConnectionMode {
    #[default]
    Auto,
    Manual,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum PaseoAuthMode {
    #[default]
    LocalCredential,
    Password,
    None,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PaseoConnectionConfig {
    #[serde(default = "default_true")]
    pub enabled: bool,
    #[serde(default)]
    pub mode: PaseoConnectionMode,
    #[serde(default = "default_endpoint")]
    pub endpoint: String,
    #[serde(default)]
    pub auth_mode: PaseoAuthMode,
    #[serde(default)]
    pub data_directory: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub password: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub local_credential: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub(crate) password_endpoint: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub(crate) local_credential_endpoint: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub(crate) data_directory_endpoint: Option<String>,
}

fn default_true() -> bool {
    true
}

fn default_endpoint() -> String {
    DEFAULT_ENDPOINT.to_owned()
}

impl Default for PaseoConnectionConfig {
    fn default() -> Self {
        Self {
            enabled: true,
            mode: PaseoConnectionMode::Auto,
            endpoint: default_endpoint(),
            auth_mode: PaseoAuthMode::LocalCredential,
            data_directory: String::new(),
            password: None,
            local_credential: None,
            password_endpoint: None,
            local_credential_endpoint: None,
            data_directory_endpoint: None,
        }
    }
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct PaseoConnectionConfigView {
    pub enabled: bool,
    pub mode: PaseoConnectionMode,
    pub endpoint: String,
    pub auth_mode: PaseoAuthMode,
    pub data_directory: String,
    pub has_password: bool,
    pub has_local_credential: bool,
    pub console_url: Option<String>,
    pub local_host_available: bool,
}

#[derive(Debug, Clone, Default, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct PaseoStatusSnapshot {
    pub mode: PaseoConnectionMode,
    pub endpoint: String,
    pub enabled: bool,
    pub local_host_available: bool,
    pub daemon_online: bool,
    pub handshake_successful: bool,
    pub authentication_successful: bool,
    pub server_version: Option<String>,
    pub protocol_version: Option<u64>,
    pub server_features: Vec<String>,
    pub server_capabilities: Value,
    pub tools_injected: Option<bool>,
    pub provider_count: usize,
    pub error: Option<String>,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct UpdateConfigRequest {
    enabled: Option<bool>,
    mode: Option<PaseoConnectionMode>,
    endpoint: Option<String>,
    auth_mode: Option<PaseoAuthMode>,
    data_directory: Option<String>,
    password: Option<String>,
    clear_password: Option<bool>,
    local_credential: Option<String>,
    clear_local_credential: Option<bool>,
    #[serde(default)]
    import_android_legacy: bool,
}

#[derive(Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
struct ConnectRequest {
    #[serde(default)]
    probe_only: bool,
    #[serde(default)]
    refresh_providers: bool,
    runtime_id: Option<String>,
    cwd: Option<String>,
}

#[derive(Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
struct ProvidersQuery {
    cwd: Option<String>,
    #[serde(default)]
    refresh: bool,
    runtime_id: Option<String>,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct PrepareTeamRequest {
    provider_id: String,
    runtime_id: Option<String>,
    cwd: Option<String>,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct OrchestrationRequest {
    enabled: bool,
    runtime_id: Option<String>,
}

type EvictHook = Arc<dyn Fn() + Send + Sync>;

struct Inner {
    config_path: PathBuf,
    local_host: Option<paseo_host::Host>,
    generation: AtomicU64,
    config: RwLock<PaseoConnectionConfig>,
    status: RwLock<PaseoStatusSnapshot>,
    evict_hooks: StdMutex<Vec<EvictHook>>,
}

#[derive(Clone)]
pub(crate) struct PaseoConnectionManager {
    inner: Arc<Inner>,
}

impl PaseoConnectionManager {
    pub(crate) fn new(home_dir: PathBuf, local_host: Option<paseo_host::Host>) -> Self {
        let config_path = home_dir.join(CONFIG_FILENAME);
        let config = load_config(&config_path).unwrap_or_default();
        let status = PaseoStatusSnapshot {
            mode: config.mode,
            endpoint: config.endpoint.clone(),
            enabled: config.enabled,
            local_host_available: local_host.is_some(),
            ..Default::default()
        };
        Self {
            inner: Arc::new(Inner {
                config_path,
                local_host,
                generation: AtomicU64::new(1),
                config: RwLock::new(config),
                status: RwLock::new(status),
                evict_hooks: StdMutex::new(Vec::new()),
            }),
        }
    }

    pub(crate) fn register_evict_hook(&self, hook: EvictHook) {
        self.inner.evict_hooks.lock().unwrap().push(hook);
    }

    fn trigger_evict(&self) {
        self.inner.generation.fetch_add(1, Ordering::AcqRel);
        let hooks = self.inner.evict_hooks.lock().unwrap().clone();
        for hook in hooks {
            hook();
        }
    }

    pub(crate) fn routes<S: Clone + Send + Sync + 'static>(self) -> Router<S> {
        Router::new()
            .route("/api/v2/paseo/config", get(get_config).post(update_config))
            .route("/api/v2/paseo/status", get(get_status))
            .route("/api/v2/paseo/connect", post(connect))
            .route("/api/v2/paseo/disconnect", post(disconnect))
            .route("/api/v2/paseo/providers", get(get_providers))
            .route("/api/v2/paseo/directory", get(directory::get))
            .route("/api/v2/paseo/hosts", post(directory::change_host))
            .route("/api/v2/paseo/prepare-team", post(prepare_team))
            .route("/api/v2/paseo/orchestration", post(set_orchestration))
            .layer(axum::extract::DefaultBodyLimit::max(256 * 1024))
            .with_state(self)
    }

    pub(crate) async fn config_view(&self) -> PaseoConnectionConfigView {
        let cfg = self.inner.config.read().await;
        config_to_view(&cfg, self.inner.local_host.is_some())
    }

    pub(crate) async fn operation_generation(&self)->u64 {
        let _guard=self.inner.config.read().await;
        self.inner.generation.load(Ordering::Acquire)
    }
    pub(crate) async fn generation_guard(&self,generation:u64)->Result<tokio::sync::RwLockReadGuard<'_,PaseoConnectionConfig>,String>{
        let guard=self.inner.config.read().await;
        if self.inner.generation.load(Ordering::Acquire)!=generation{return Err("Paseo connection changed during the request".into());}
        Ok(guard)
    }

    pub(crate) async fn resolve_endpoint(
        &self,
        runtime_id: Option<&str>,
    ) -> io::Result<DaemonEndpoint> {
        let guard=self.inner.config.read().await;
        let cfg=guard.clone();let generation=self.inner.generation.load(Ordering::Acquire);drop(guard);
        if !cfg.enabled {
            return Err(io::Error::other("Paseo connection is disabled"));
        }
        let endpoint=match cfg.mode {
            PaseoConnectionMode::Auto => {
                let host = self.inner.local_host.as_ref().ok_or_else(|| {
                    io::Error::other(
                        "Local Paseo host is unavailable in this bridge mode; configure a MANUAL remote Paseo endpoint",
                    )
                })?;
                host.endpoint(runtime_id).await
            }
            PaseoConnectionMode::Manual => {
                resolve_manual_endpoint(&cfg, generation).await
            }
        }?;
        let _guard=self.generation_guard(generation).await.map_err(io::Error::other)?;
        Ok(endpoint)
    }

    async fn open_control_connection(
        &self,
        runtime_id: Option<&str>,
    ) -> Result<Connection, String> {
        let generation=self.operation_generation().await;
        let endpoint = self
            .resolve_endpoint(runtime_id)
            .await
            .map_err(|err| err.to_string())?;
        let conn=Connection::open(endpoint,None,None).await.map_err(|err|err.message)?;
        let _guard=self.generation_guard(generation).await?;
        Ok(conn)
    }
}

impl PaseoConnectionConfig {
    // Old single-endpoint configs implicitly owned the then-current endpoint.
    // Pin before editing so switching to another daemon never forwards its secret.
    fn bind_legacy_credentials(&mut self) {
        if self.password.is_some() && self.password_endpoint.is_none() { self.password_endpoint=Some(self.endpoint.clone()); }
        if self.local_credential.is_some() && self.local_credential_endpoint.is_none() { self.local_credential_endpoint=Some(self.endpoint.clone()); }
        if !self.data_directory.is_empty() && self.data_directory_endpoint.is_none() { self.data_directory_endpoint=Some(self.endpoint.clone()); }
    }
    fn owns(&self, endpoint: Option<&str>) -> bool {
        let prior=endpoint.unwrap_or(&self.endpoint).trim();let current=self.endpoint.trim();
        match (url::Url::parse(prior),url::Url::parse(current)) { (Ok(a),Ok(b))=>a==b,_=>prior==current }
    }
    fn active_password(&self)->Option<&str> { self.password.as_deref().filter(|_|self.owns(self.password_endpoint.as_deref())) }
    fn active_local_credential(&self)->Option<&str> { self.local_credential.as_deref().filter(|_|self.owns(self.local_credential_endpoint.as_deref())) }
    fn active_data_directory(&self)->&str { if self.owns(self.data_directory_endpoint.as_deref()) { &self.data_directory } else { "" } }
}

fn validate_config(cfg: &PaseoConnectionConfig) -> Result<(), String> {
    if cfg.mode == PaseoConnectionMode::Manual {
        let endpoint = cfg.endpoint.trim();
        let parsed = url::Url::parse(endpoint)
            .map_err(|_| "Invalid Paseo endpoint URL (expected ws:// or wss://)".to_owned())?;
        match parsed.scheme() {
            "ws" => {}
            "wss" => {
                return Err(
                    "wss:// TLS WebSocket endpoints are not yet supported by local-bridge; use ws:// over SSH tunnel or Tailscale/LAN".to_owned(),
                );
            }
            _ => {
                return Err("Paseo endpoint URL must start with ws:// or wss://".to_owned());
            }
        }
        if cfg.auth_mode == PaseoAuthMode::None && !is_loopback_host(parsed.host_str()) {
            return Err("Paseo authMode NONE is only permitted for loopback endpoints (127.0.0.1, localhost, ::1)".to_owned());
        }
        if cfg.auth_mode == PaseoAuthMode::Password
            && cfg.active_password().map(str::trim).unwrap_or("").is_empty()
        {
            return Err("Paseo password is required when authMode is PASSWORD".to_owned());
        }
        if cfg.auth_mode == PaseoAuthMode::LocalCredential {
            let has_inline = cfg
                .active_local_credential()
                .map(str::trim)
                .is_some_and(|s| !s.is_empty());
            let has_dir = !cfg.active_data_directory().trim().is_empty();
            if !has_inline && !has_dir {
                return Err(
                    "Paseo dataDirectory or localCredential is required when authMode is LOCAL_CREDENTIAL".to_owned(),
                );
            }
            if let Some(raw) = cfg.active_local_credential().map(str::trim).filter(|s| !s.is_empty()) {
                validate_local_credential(raw)?;
            }
        }
    }
    Ok(())
}

fn validate_local_credential(raw: &str) -> Result<(), String> {
    if raw.len() != 43
        || !raw
            .bytes()
            .all(|byte| byte.is_ascii_alphanumeric() || matches!(byte, b'-' | b'_'))
    {
        return Err("Invalid Paseo local credential format (expected 43-character base64url token)".to_owned());
    }
    Ok(())
}

fn is_loopback_host(host: Option<&str>) -> bool {
    matches!(
        host.map(|h| h.trim_matches(|c| c == '[' || c == ']').to_ascii_lowercase())
            .as_deref(),
        Some("127.0.0.1" | "localhost" | "::1")
    )
}

pub(crate) fn console_url_for(endpoint: &str) -> Option<String> {
    let trimmed = endpoint.trim();
    let http = if let Some(rest) = trimmed.strip_prefix("ws://") {
        format!("http://{rest}")
    } else if let Some(rest) = trimmed.strip_prefix("wss://") {
        format!("https://{rest}")
    } else {
        return None;
    };
    let base = http.trim_end_matches('/').strip_suffix("/ws").unwrap_or(&http);
    Some(format!("{}/", base.trim_end_matches('/')))
}

fn config_to_view(
    cfg: &PaseoConnectionConfig,
    local_host_available: bool,
) -> PaseoConnectionConfigView {
    PaseoConnectionConfigView {
        enabled: cfg.enabled,
        mode: cfg.mode,
        endpoint: cfg.endpoint.clone(),
        auth_mode: cfg.auth_mode,
        data_directory: cfg.active_data_directory().to_owned(),
        has_password: cfg
            .active_password()
            .is_some_and(|value| !value.trim().is_empty()),
        has_local_credential: cfg
            .active_local_credential()
            .is_some_and(|value| !value.trim().is_empty()),
        console_url: console_url_for(&cfg.endpoint),
        local_host_available,
    }
}

async fn resolve_manual_endpoint(
    cfg: &PaseoConnectionConfig,
    generation: u64,
) -> io::Result<DaemonEndpoint> {
    validate_config(cfg).map_err(io::Error::other)?;
    let url = cfg.endpoint.trim().to_owned();
    let auth = match cfg.auth_mode {
        PaseoAuthMode::None => PaseoAuth::None,
        PaseoAuthMode::Password => {
            let password = cfg
                .active_password()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .ok_or_else(|| io::Error::other("Paseo password is required"))?;
            PaseoAuth::Password(password.to_owned())
        }
        PaseoAuthMode::LocalCredential => {
            if let Some(token) = cfg
                .active_local_credential()
                .map(str::trim)
                .filter(|s| !s.is_empty())
            {
                validate_local_credential(token).map_err(io::Error::other)?;
                PaseoAuth::LocalCredential(token.to_owned())
            } else {
                let dir = PathBuf::from(cfg.active_data_directory().trim());
                let token = tokio::task::spawn_blocking(move || {
                    let mut raw = String::new();
                    paseo_host::open_private(&dir.join("local-credential"))?
                        .take(256)
                        .read_to_string(&mut raw)?;
                    let trimmed = raw.trim().to_owned();
                    validate_local_credential(&trimmed).map_err(io::Error::other)?;
                    Ok::<String, io::Error>(trimmed)
                })
                .await
                .map_err(io::Error::other)??;
                PaseoAuth::LocalCredential(token)
            }
        }
    };
    Ok(DaemonEndpoint {
        runtime_id: "manual".to_owned(),
        execution_id: format!("manual-{generation}"),
        url,
        auth,
    })
}

fn load_config(path: &Path) -> io::Result<PaseoConnectionConfig> {
    let raw = fs::read_to_string(path)?;
    serde_json::from_str(&raw).map_err(io::Error::other)
}

fn save_config(path: &Path, cfg: &PaseoConnectionConfig) -> io::Result<()> {
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent)?;
    }
    let tmp = path.with_extension("json.tmp");
    let bytes = serde_json::to_vec_pretty(cfg).map_err(io::Error::other)?;
    let mut file = OpenOptions::new()
        .write(true)
        .create(true)
        .truncate(true)
        .mode(0o600)
        .open(&tmp)?;
    file.write_all(&bytes)?;
    file.sync_all()?;
    fs::rename(&tmp, path)?;
    Ok(())
}

pub(crate) async fn fetch_providers(
    conn: &Connection,
    cwd: Option<&str>,
    refresh: bool,
) -> Result<Vec<Value>, String> {
    let supports_snapshot = conn
        .server_info
        .features
        .iter()
        .any(|feature| feature == "providersSnapshot");
    if supports_snapshot {
        if refresh {
            let _ = conn
                .call(
                    paseo_proto::refresh_providers_snapshot(cwd),
                    REFRESH_PROVIDERS_TIMEOUT,
                )
                .await
                .map_err(|err| err.message)?;
        }
        let resp = conn
            .call(paseo_proto::get_providers_snapshot(cwd), REQUEST_TIMEOUT)
            .await
            .map_err(|err| err.message)?;
        let entries = resp["entries"]
            .as_array()
            .cloned()
            .unwrap_or_default();
        return Ok(entries);
    }

    let list_resp = conn
        .call(paseo_proto::list_available_providers(), REQUEST_TIMEOUT)
        .await
        .map_err(|err| err.message)?;
    let raw_providers = list_resp["providers"]
        .as_array()
        .cloned()
        .unwrap_or_default();
    let mut out = Vec::with_capacity(raw_providers.len());
    for mut provider in raw_providers {
        let id = provider["id"]
            .as_str()
            .or_else(|| provider["provider"].as_str())
            .unwrap_or("")
            .to_owned();
        let available = provider["available"].as_bool().unwrap_or(false);
        if available && !id.is_empty() {
            if let Ok(models_resp) = conn
                .call(paseo_proto::list_provider_models(&id), REQUEST_TIMEOUT)
                .await
            {
                if let Some(models) = models_resp["models"].as_array() {
                    if let Some(obj) = provider.as_object_mut() {
                        obj.insert("models".into(), Value::Array(models.clone()));
                    }
                }
            }
        }
        out.push(provider);
    }
    Ok(out)
}

async fn fetch_tools_injected(conn: &Connection) -> Result<bool, String> {
    let resp = conn
        .call(paseo_proto::get_daemon_config(), REQUEST_TIMEOUT)
        .await
        .map_err(|err| err.message)?;
    Ok(resp["config"]["mcp"]["injectIntoAgents"]
        .as_bool()
        .unwrap_or(false))
}

fn update_status_from_info(
    snapshot: &mut PaseoStatusSnapshot,
    cfg: &PaseoConnectionConfig,
    local_host_available: bool,
    info: &PaseoServerInfo,
    tools_injected: Option<bool>,
    provider_count: Option<usize>,
) {
    snapshot.mode = cfg.mode;
    snapshot.endpoint = cfg.endpoint.clone();
    snapshot.enabled = cfg.enabled;
    snapshot.local_host_available = local_host_available;
    snapshot.daemon_online = true;
    snapshot.handshake_successful = true;
    snapshot.authentication_successful = true;
    snapshot.server_version = info.version.clone();
    snapshot.protocol_version = info.protocol_version;
    snapshot.server_features = info.features.clone();
    snapshot.server_capabilities = info.capabilities.clone();
    if let Some(injected) = tools_injected {
        snapshot.tools_injected = Some(injected);
    }
    if let Some(count) = provider_count {
        snapshot.provider_count = count;
    }
    snapshot.error = None;
}

async fn get_config(State(mgr): State<PaseoConnectionManager>) -> (StatusCode, Json<Value>) {
    let view = mgr.config_view().await;
    (StatusCode::OK, Json(json!({ "success": true, "config": view })))
}

async fn update_config(
    State(mgr): State<PaseoConnectionManager>,
    Json(req): Json<UpdateConfigRequest>,
) -> (StatusCode, Json<Value>) {
    let mut current = mgr.inner.config.write().await;
    if req.import_android_legacy && mgr.inner.config_path.exists() {
        let view=config_to_view(&current,mgr.inner.local_host.is_some());
        return (StatusCode::OK,Json(json!({"success":true,"config":view})));
    }
    let mut next = current.clone();
    next.bind_legacy_credentials();
    if let Some(enabled) = req.enabled {
        next.enabled = enabled;
    }
    if let Some(mode) = req.mode {
        next.mode = mode;
    }
    if let Some(endpoint) = req.endpoint {
        next.endpoint = endpoint.trim().to_owned();
    }
    if let Some(auth_mode) = req.auth_mode {
        next.auth_mode = auth_mode;
    }
    if let Some(data_directory) = req.data_directory {
        next.data_directory = data_directory.trim().to_owned();
        next.data_directory_endpoint=Some(next.endpoint.clone());
    }
    if req.clear_password == Some(true) {
        next.password = None;
        next.password_endpoint=None;
    } else if let Some(password) = req.password {
        let trimmed = password.trim();
        if !trimmed.is_empty() {
            next.password = Some(trimmed.to_owned());
            next.password_endpoint=Some(next.endpoint.clone());
        }
    }
    if req.clear_local_credential == Some(true) {
        next.local_credential = None;
        next.local_credential_endpoint=None;
    } else if let Some(cred) = req.local_credential {
        let trimmed = cred.trim();
        if !trimmed.is_empty() {
            next.local_credential = Some(trimmed.to_owned());
            next.local_credential_endpoint=Some(next.endpoint.clone());
        }
    }

    if let Err(err) = validate_config(&next) {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({ "success": false, "error": err })),
        );
    }

    if let Err(err) = save_config(&mgr.inner.config_path, &next) {
        return (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(json!({ "success": false, "error": format!("Failed to persist Paseo config: {err}") })),
        );
    }

    *current = next.clone();
    mgr.trigger_evict();

    {
        let mut status = mgr.inner.status.write().await;
        status.mode = next.mode;
        status.endpoint = next.endpoint.clone();
        status.enabled = next.enabled;
        status.local_host_available = mgr.inner.local_host.is_some();
        status.daemon_online = false;
        status.handshake_successful = false;
        status.authentication_successful = false;
        status.error = None;
    }

    let view = config_to_view(&next, mgr.inner.local_host.is_some());
    (StatusCode::OK, Json(json!({ "success": true, "config": view })))
}

async fn get_status(State(mgr): State<PaseoConnectionManager>) -> (StatusCode, Json<Value>) {
    let status = mgr.inner.status.read().await.clone();
    (StatusCode::OK, Json(json!({ "success": true, "status": status })))
}

fn stale_paseo_result()->(StatusCode,Json<Value>){(StatusCode::CONFLICT,Json(json!({"success":false,"error":"Paseo connection changed during the request","code":"CONNECTION_CHANGED","outcome":"unknown"})))}

async fn connect(
    State(mgr): State<PaseoConnectionManager>,
    body: Option<Json<ConnectRequest>>,
) -> (StatusCode, Json<Value>) {
    let req = body.map(|Json(v)| v).unwrap_or_default();
    let generation=mgr.operation_generation().await;
    match mgr.open_control_connection(req.runtime_id.as_deref()).await {
        Ok(conn) => {
            let info = conn.server_info.clone();
            let providers = if req.refresh_providers {
                fetch_providers(&conn, req.cwd.as_deref(), true).await.ok()
            } else {
                None
            };
            let tools_injected = fetch_tools_injected(&conn).await.ok();
            let Ok(cfg)=mgr.generation_guard(generation).await else{return stale_paseo_result()};
            let status_snapshot = if req.probe_only {
                let mut temp = PaseoStatusSnapshot::default();
                update_status_from_info(
                    &mut temp,
                    &cfg,
                    mgr.inner.local_host.is_some(),
                    &info,
                    tools_injected,
                    providers.as_ref().map(Vec::len),
                );
                temp
            } else {
                let mut guard = mgr.inner.status.write().await;
                update_status_from_info(
                    &mut guard,
                    &cfg,
                    mgr.inner.local_host.is_some(),
                    &info,
                    tools_injected,
                    providers.as_ref().map(Vec::len),
                );
                guard.clone()
            };
            (
                StatusCode::OK,
                Json(json!({
                    "success": true,
                    "probeOnly": req.probe_only,
                    "status": status_snapshot,
                    "serverInfo": info,
                    "providers": providers,
                })),
            )
        }
        Err(err) => {
            let Ok(cfg)=mgr.generation_guard(generation).await else{return stale_paseo_result()};
            if !req.probe_only {
                let mut guard = mgr.inner.status.write().await;
                guard.mode = cfg.mode;
                guard.endpoint = cfg.endpoint.clone();
                guard.enabled = cfg.enabled;
                guard.daemon_online = false;
                guard.handshake_successful = false;
                guard.authentication_successful = false;
                guard.error = Some(err.clone());
            }
            (
                StatusCode::SERVICE_UNAVAILABLE,
                Json(json!({ "success": false, "error": err })),
            )
        }
    }
}

async fn disconnect(State(mgr): State<PaseoConnectionManager>) -> (StatusCode, Json<Value>) {
    let _config=mgr.inner.config.write().await;
    mgr.trigger_evict();
    let cfg=_config.clone();
    let mut status = mgr.inner.status.write().await;
    *status = PaseoStatusSnapshot {
        mode: cfg.mode,
        endpoint: cfg.endpoint,
        enabled: cfg.enabled,
        local_host_available: mgr.inner.local_host.is_some(),
        ..Default::default()
    };
    (
        StatusCode::OK,
        Json(json!({ "success": true, "status": status.clone() })),
    )
}

async fn get_providers(
    State(mgr): State<PaseoConnectionManager>,
    Query(query): Query<ProvidersQuery>,
) -> (StatusCode, Json<Value>) {
    let generation=mgr.operation_generation().await;
    let conn = match mgr.open_control_connection(query.runtime_id.as_deref()).await {
        Ok(conn) => conn,
        Err(err) => {
            return (
                StatusCode::SERVICE_UNAVAILABLE,
                Json(json!({ "success": false, "error": err })),
            );
        }
    };
    match fetch_providers(&conn, query.cwd.as_deref(), query.refresh).await {
        Ok(providers) => {
            let Ok(cfg)=mgr.generation_guard(generation).await else{return stale_paseo_result()};
            let mut status = mgr.inner.status.write().await;
            update_status_from_info(
                &mut status,
                &cfg,
                mgr.inner.local_host.is_some(),
                &conn.server_info,
                None,
                Some(providers.len()),
            );
            (
                StatusCode::OK,
                Json(json!({ "success": true, "providers": providers })),
            )
        }
        Err(err) => (
            StatusCode::BAD_GATEWAY,
            Json(json!({ "success": false, "error": err })),
        ),
    }
}

async fn prepare_team(
    State(mgr): State<PaseoConnectionManager>,
    Json(req): Json<PrepareTeamRequest>,
) -> (StatusCode, Json<Value>) {
    let provider_id = req.provider_id.trim();
    if provider_id.is_empty() {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({ "success": false, "error": "providerId is required" })),
        );
    }
    let generation=mgr.operation_generation().await;
    let conn = match mgr.open_control_connection(req.runtime_id.as_deref()).await {
        Ok(conn) => conn,
        Err(err) => {
            return (
                StatusCode::SERVICE_UNAVAILABLE,
                Json(json!({ "success": false, "error": err })),
            );
        }
    };
    let providers = match fetch_providers(&conn, req.cwd.as_deref(), false).await {
        Ok(list) => list,
        Err(err) => {
            return (
                StatusCode::BAD_GATEWAY,
                Json(json!({ "success": false, "error": err })),
            );
        }
    };
    let matched = providers.iter().find(|entry| {
        entry["id"].as_str() == Some(provider_id)
            || entry["provider"].as_str() == Some(provider_id)
    });
    let provider_available = matched
        .and_then(|entry| entry["available"].as_bool())
        .unwrap_or(false);
    let models = matched
        .and_then(|entry| entry["models"].as_array())
        .cloned()
        .unwrap_or_default();
    let tools_injected = match fetch_tools_injected(&conn).await {
        Ok(val) => val,
        Err(err) => {
            return (
                StatusCode::BAD_GATEWAY,
                Json(json!({ "success": false, "error": err })),
            );
        }
    };
    let Ok(cfg)=mgr.generation_guard(generation).await else{return stale_paseo_result()};
    {
        let mut status = mgr.inner.status.write().await;
        update_status_from_info(
            &mut status,
            &cfg,
            mgr.inner.local_host.is_some(),
            &conn.server_info,
            Some(tools_injected),
            Some(providers.len()),
        );
    }
    let ready = provider_available && !models.is_empty() && tools_injected;
    (
        StatusCode::OK,
        Json(json!({
            "success": true,
            "providerId": provider_id,
            "providerAvailable": provider_available,
            "toolsInjected": tools_injected,
            "ready": ready,
            "models": models,
        })),
    )
}

async fn set_orchestration(
    State(mgr): State<PaseoConnectionManager>,
    Json(req): Json<OrchestrationRequest>,
) -> (StatusCode, Json<Value>) {
    let generation=mgr.operation_generation().await;
    let conn = match mgr.open_control_connection(req.runtime_id.as_deref()).await {
        Ok(conn) => conn,
        Err(err) => {
            return (
                StatusCode::SERVICE_UNAVAILABLE,
                Json(json!({ "success": false, "error": err })),
            );
        }
    };
    match conn
        .call(
            paseo_proto::set_daemon_config_inject_into_agents(req.enabled),
            REQUEST_TIMEOUT,
        )
        .await
    {
        Ok(_) => {
            let Ok(_guard)=mgr.generation_guard(generation).await else{return stale_paseo_result()};
            let mut status = mgr.inner.status.write().await;
            status.tools_injected = Some(req.enabled);
            (
                StatusCode::OK,
                Json(json!({ "success": true, "toolsInjected": req.enabled })),
            )
        }
        Err(err) => (
            StatusCode::BAD_GATEWAY,
            Json(json!({ "success": false, "error": err.message })),
        ),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn committed_config_rejects_old_handshake_and_repeated_android_import() {
        let home=tempfile::tempdir().unwrap();let mgr=PaseoConnectionManager::new(home.path().into(),None);
        let import=|enabled:bool|Json(serde_json::from_value::<UpdateConfigRequest>(json!({"importAndroidLegacy":true,"enabled":enabled})).unwrap());
        let old=mgr.operation_generation().await;
        let (status,Json(first))=update_config(State(mgr.clone()),import(false)).await;
        assert_eq!(status,StatusCode::OK);assert_eq!(first["config"]["enabled"],false);
        assert!(mgr.generation_guard(old).await.is_err());
        let saved=mgr.operation_generation().await;
        let (_,Json(second))=update_config(State(mgr.clone()),import(true)).await;
        assert_eq!(second["config"]["enabled"],false);assert_eq!(mgr.operation_generation().await,saved);
        assert!(!load_config(&home.path().join(CONFIG_FILENAME)).unwrap().enabled);
        let _=disconnect(State(mgr.clone())).await;assert!(mgr.generation_guard(saved).await.is_err());
    }

    #[test]
    fn saved_paseo_secret_not_forwarded_to_another_endpoint() {
        let mut cfg=PaseoConnectionConfig { mode:PaseoConnectionMode::Manual, endpoint:"ws://127.0.0.1:6767/ws".into(), auth_mode:PaseoAuthMode::Password,password:Some("old-secret".into()), ..Default::default() };
        cfg.bind_legacy_credentials();assert!(validate_config(&cfg).is_ok());cfg.endpoint="ws://127.0.0.1:9898/ws".into();assert!(cfg.active_password().is_none());assert!(validate_config(&cfg).is_err());assert_eq!(cfg.password.as_deref(),Some("old-secret"));cfg.endpoint="ws://127.0.0.1:6767/ws".into();assert_eq!(cfg.active_password(),Some("old-secret"));
    }

    #[test]
    fn rejects_non_loopback_none_auth() {
        let cfg = PaseoConnectionConfig {
            enabled: true,
            mode: PaseoConnectionMode::Manual,
            endpoint: "ws://192.168.1.20:6767/ws".into(),
            auth_mode: PaseoAuthMode::None,
            ..Default::default()
        };
        assert!(validate_config(&cfg).is_err());
    }

    #[test]
    fn allows_loopback_none_auth() {
        let cfg = PaseoConnectionConfig {
            enabled: true,
            mode: PaseoConnectionMode::Manual,
            endpoint: "ws://127.0.0.1:6767/ws".into(),
            auth_mode: PaseoAuthMode::None,
            ..Default::default()
        };
        assert!(validate_config(&cfg).is_ok());
    }

    #[test]
    fn rejects_wss_explicitly_without_downgrade() {
        let cfg = PaseoConnectionConfig {
            enabled: true,
            mode: PaseoConnectionMode::Manual,
            endpoint: "wss://remote.example.com/ws".into(),
            auth_mode: PaseoAuthMode::Password,
            password: Some("secret".into()),
            ..Default::default()
        };
        let err = validate_config(&cfg).unwrap_err();
        assert!(err.contains("wss://"));
    }

    #[test]
    fn redacts_secrets_in_view_and_derives_console_url() {
        let cfg = PaseoConnectionConfig {
            enabled: true,
            mode: PaseoConnectionMode::Manual,
            endpoint: "ws://10.0.0.5:6767/ws".into(),
            auth_mode: PaseoAuthMode::Password,
            password: Some("super-secret".into()),
            ..Default::default()
        };
        let view = config_to_view(&cfg, false);
        assert!(view.has_password);
        assert!(!view.has_local_credential);
        assert_eq!(view.console_url.as_deref(), Some("http://10.0.0.5:6767/"));
    }
}
