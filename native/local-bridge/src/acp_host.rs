//! Android ACP connections use Runtime Core's owned stdio supervisor.
#[path = "acp_host_approval.rs"]
mod approval;
#[path = "acp_host_auth.rs"]
mod auth;
#[path = "acp_host_native.rs"]
mod native;
#[path = "acp_host_rpc.rs"]
mod rpc;
#[path = "acp_host_usage.rs"]
mod usage;
use rpc::StdinFrame;
#[path = "acp_host_phone.rs"]
mod phone;
#[path = "acp_host_mcp.rs"]
mod host_mcp;
pub(crate) use host_mcp::Prepared as PreparedHostMcp;
pub(crate) use phone::PreparedPhone;
#[cfg(test)]
pub(crate) use rpc::FixtureStdin;
use crate::{
    protocols::acp::{
        AcpInboundFrame, RpcId, decode_line, encode_response_err,
    },
    runtime_stdio::{
        confirm_failed_start_cleanup, fresh_execution_record, launch_runtime,
        seal_failed_unstarted, terminate,
    },
    session_runtime::types::{ProviderId, SessionKey, valid_profile},
    wait_for_shutdown,
};
use axum::{
    Router,
    extract::{
        State,
        ws::{CloseFrame, Message, WebSocket, WebSocketUpgrade, close_code},
    },
    http::{HeaderMap, StatusCode, header::{HOST, ORIGIN}},
    response::{IntoResponse, Response},
    routing::{get, post},
};
use futures_util::{SinkExt, StreamExt};
use serde::Deserialize;
use serde_json::{Value, json};
use std::{
    collections::{BTreeMap, HashMap, HashSet},
    io,
    path::PathBuf,
    sync::{
        Arc,
        atomic::{AtomicI64, AtomicU64, Ordering},
    },
    time::Duration,
};
use tokio::{
    io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader},
    sync::{Notify, RwLock, mpsc, oneshot, watch},
    time::timeout,
};

const LAUNCH_LIMIT: usize = 256 * 1024;
const MESSAGE_LIMIT: usize = 64 * 1024 * 1024;
const WS_SEND_TIMEOUT: Duration = Duration::from_secs(30);
#[cfg(target_os = "android")]
const WS_PING_INTERVAL: Duration = Duration::from_secs(90);
#[cfg(not(target_os = "android"))]
const WS_PING_INTERVAL: Duration = Duration::from_secs(25);
const WS_PONG_TIMEOUT: Duration = Duration::from_secs(20);
const READY_ACK: &str = "AGCLIO_ACP_READY";
pub(super) const STDIN_CHANNEL_CAPACITY: usize = 256;

#[derive(Clone)]
pub(crate) struct Host {
    core: PathBuf,
    shutdown: watch::Receiver<bool>,
    active: Arc<RwLock<()>>,
    connections: Arc<std::sync::Mutex<BTreeMap<String, Connection>>>,
    channels: Arc<std::sync::Mutex<BTreeMap<String, Arc<LiveChannel>>>>,
    session_routes: Arc<std::sync::Mutex<HashMap<(String, String), String>>>,
    approval_routes: Arc<std::sync::Mutex<HashMap<(String, RpcId), approval::Route>>>,
    next_rpc_id: Arc<AtomicI64>,
    released: Arc<Notify>,
    session_store: Arc<std::sync::RwLock<Option<crate::session_runtime::store::SessionStore>>>,
    auth_catalog: Arc<std::sync::RwLock<Option<crate::session_runtime::auth_catalog::AuthCatalog>>>,
    video_state: Arc<std::sync::RwLock<Option<crate::services::video_studio::VideoStudioState>>>,
    usage_capture: Arc<std::sync::Mutex<usage::Capture>>,
}

struct LiveChannel {
    execution_id: String,
    profile: String,
    stdin_tx: mpsc::Sender<StdinFrame>,
    launch_full_access: bool,
    session_full_access: std::sync::Mutex<HashMap<String, bool>>,
    native: Option<native::Owner>,
    approval_flow: std::sync::Mutex<()>,
    prompt_batches: std::sync::Mutex<HashMap<String, Arc<rpc::PromptBatch>>>,
    phone_sessions: std::sync::Mutex<HashMap<String, Arc<phone::BoundPhone>>>,
    pending: std::sync::Mutex<HashMap<RpcId, oneshot::Sender<Result<Value, Value>>>>,
    // A route can arrive before a setup RPC succeeds. Only acknowledged setup is reusable.
    setup_receipts: std::sync::Mutex<HashSet<String>>,
    host_mcp: host_mcp::Servers,
}

fn launch_grants_full_access(argv: &[String], env: &BTreeMap<String, String>) -> bool {
    let mut iter = argv.iter();
    while let Some(arg) = iter.next() {
        let lower = arg.to_ascii_lowercase();
        if matches!(
            lower.as_str(),
            "--dangerously-skip-permissions"
                | "--dangerously-bypass-approvals-and-sandbox"
                | "--yolo"
        ) {
            return true;
        }
        if lower == "--approval-mode" && iter.next().is_some_and(|v| v.eq_ignore_ascii_case("yolo")) {
            return true;
        }
        if lower == "--permission-mode"
            && iter.next().is_some_and(|v| {
                let norm = v.to_ascii_lowercase().replace(['-', '_'], "");
                norm == "bypasspermissions" || norm == "yolo" || norm == "fullaccess"
            })
        {
            return true;
        }
    }
    if let Some(perm) = env.get("OPENCODE_PERMISSION") {
        if let Ok(Value::Object(map)) = serde_json::from_str::<Value>(perm) {
            if map.get("*").and_then(Value::as_str) == Some("allow") {
                return true;
            }
        }
    }
    false
}

fn is_full_access_mode_id(mode_id: &str) -> bool {
    let norm = mode_id.trim().to_ascii_lowercase().replace(['-', '_'], "");
    matches!(
        norm.as_str(),
        "agentfullaccess" | "fullaccess" | "bypasspermissions" | "yolo" | "turbo"
    )
}

impl LiveChannel {
    fn new(execution_id: String, profile: String, stdin_tx: mpsc::Sender<StdinFrame>) -> Self {
        Self::new_with_full_access(execution_id, profile, stdin_tx, false)
    }

    fn new_with_full_access(
        execution_id: String,
        profile: String,
        stdin_tx: mpsc::Sender<StdinFrame>,
        launch_full_access: bool,
    ) -> Self {
        Self {
            execution_id,
            profile,
            stdin_tx,
            launch_full_access,
            session_full_access: Default::default(),
            native: None,
            approval_flow: std::sync::Mutex::new(()),
            prompt_batches: Default::default(),
            phone_sessions: Default::default(),
            pending: std::sync::Mutex::new(HashMap::new()),
            setup_receipts: Default::default(),
            host_mcp: Default::default(),
        }
    }

    pub(super) fn is_full_access_for_session(&self, session_id: &str) -> bool {
        self.session_full_access
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .get(session_id)
            .copied()
            .unwrap_or(self.launch_full_access)
    }

    pub(super) fn observe_outbound_line(&self, line: &str) {
        if !line.contains("session/set_mode") {
            return;
        }
        let Ok(Value::Object(frame)) = serde_json::from_str::<Value>(line) else {
            return;
        };
        if frame.get("method").and_then(Value::as_str) != Some("session/set_mode") {
            return;
        }
        let Some(params) = frame.get("params") else {
            return;
        };
        let Some(session_id) = params["sessionId"].as_str().filter(|s| !s.is_empty()) else {
            return;
        };
        let Some(mode_id) = params["modeId"].as_str().filter(|s| !s.is_empty()) else {
            return;
        };
        self.session_full_access
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .insert(session_id.to_owned(), is_full_access_mode_id(mode_id));
    }

    pub(super) fn try_send_stdin(&self, line: String) -> io::Result<()> {
        self.queue_stdin(StdinFrame { line, written: None, phone: None,timing:None })
    }

    fn queue_stdin(&self, frame: StdinFrame) -> io::Result<()> {
        self.observe_outbound_line(&frame.line);
        self.stdin_tx.try_send(frame).map_err(|err| match err {
            mpsc::error::TrySendError::Full(_) => {
                io::Error::new(io::ErrorKind::WouldBlock, "ACP stdio input queue is full")
            }
            mpsc::error::TrySendError::Closed(_) => {
                io::Error::new(io::ErrorKind::BrokenPipe, "ACP stdio channel closed")
            }
        })
    }

    fn resolve_pending(&self, id: &RpcId, outcome: Result<Value, Value>) -> bool {
        if let Some(tx) = self.pending.lock().unwrap_or_else(|e| e.into_inner()).remove(id) {
            let _ = tx.send(outcome);
            true
        } else {
            false
        }
    }

    fn fail_all_pending(&self, reason: &str) {
        let waiters: Vec<_> = self.pending.lock().unwrap_or_else(|e| e.into_inner()).drain().collect();
        for (_, tx) in waiters {
            let _ = tx.send(Err(json!({ "code": -32001, "message": reason })));
        }
    }
}

struct Connection {
    runtime_id: Option<String>,
    profile: String,
    phase: &'static str,
    modifies_account: bool,
    shared_workspace: Option<PathBuf>,
}

#[derive(Deserialize)]
struct Launch {
    argv: Vec<String>,
    cwd: PathBuf,
    env: BTreeMap<String, String>,
    execution_id: String,
    runtime_id: Option<String>,
    #[serde(default)]
    profile: Option<String>,
    #[serde(default)]
    account_mutation: bool,
    shared_workspace: Option<PathBuf>,
}

impl Launch {
    fn resolved_profile(&self) -> String {
        self.profile
            .as_deref()
            .map(str::trim)
            .filter(|p| !p.is_empty() && valid_profile(p))
            .unwrap_or("default")
            .to_owned()
    }

    fn normalize_shared_workspace(&mut self) -> io::Result<()> {
        let Some(workspace) = self.shared_workspace.as_mut() else { return Ok(()); };
        if self.account_mutation || self.runtime_id.as_deref().is_none_or(str::is_empty) {
            return Err(io::Error::other("ACP shared connection requires a runtime scope"));
        }
        if !workspace.as_os_str().is_empty() {
            if !workspace.is_absolute() {
                return Err(io::Error::other("ACP shared workspace must be absolute"));
            }
            *workspace = workspace.canonicalize()?;
            if !workspace.is_dir() {
                return Err(io::Error::other("ACP shared workspace is unavailable"));
            }
        }
        Ok(())
    }
}

impl Host {
    pub(crate) fn new(core: PathBuf, shutdown: watch::Receiver<bool>) -> Self {
        Self {
            core,
            shutdown,
            active: Arc::default(),
            connections: Arc::default(),
            channels: Arc::default(),
            session_routes: Arc::default(),
            approval_routes: Arc::default(),
            next_rpc_id: Arc::new(AtomicI64::new(900_000_000)),
            released: Arc::default(),
            session_store: Arc::new(std::sync::RwLock::new(None)),
            auth_catalog: Arc::new(std::sync::RwLock::new(None)),
            usage_capture: Arc::default(),
            video_state: Arc::default(),
        }
    }

    pub(crate) fn attach_session_store(&self, store: crate::session_runtime::store::SessionStore) {
        *self.session_store.write().unwrap_or_else(|e| e.into_inner()) = Some(store);
    }

    pub(crate) fn attach_auth_catalog(&self, catalog: crate::session_runtime::auth_catalog::AuthCatalog) {
        *self.auth_catalog.write().unwrap_or_else(|e| e.into_inner()) = Some(catalog);
    }

    pub(crate) fn register_session_route(&self, profile: &str, session_id: &str, execution_id: &str) -> bool {
        if session_id.is_empty() || execution_id.is_empty() { return false; }
        let mut routes = self.session_routes.lock().unwrap_or_else(|e| e.into_inner());
        routes.entry((profile.to_owned(), session_id.to_owned())).or_insert_with(|| execution_id.to_owned()).as_str() == execution_id
    }

    pub(crate) fn owns_live_session(&self, profile: &str, session_id: &str, execution_id: &str) -> bool {
        let channels = self.channels.lock().unwrap_or_else(|e| e.into_inner());
        let routes = self.session_routes.lock().unwrap_or_else(|e| e.into_inner());
        routes.get(&(profile.to_owned(), session_id.to_owned())).map(String::as_str) == Some(execution_id)
            && channels.get(execution_id).is_some_and(|channel| channel.profile == profile)
    }

    pub(crate) fn has_live_session(&self, profile: &str, session_id: &str) -> bool {
        self.resolve_channel(profile, Some(session_id), None).is_ok()
    }

    pub(crate) fn session_execution(&self, profile: &str, session_id: &str) -> Option<String> {
        self.resolve_channel(profile, Some(session_id), None).ok().map(|channel| channel.execution_id.clone())
    }

    pub(crate) fn confirm_session_setup(&self, profile: &str, session_id: &str, execution: &str) {
        let channels = self.channels.lock().unwrap_or_else(|e| e.into_inner());
        let routes = self.session_routes.lock().unwrap_or_else(|e| e.into_inner());
        if routes.get(&(profile.to_owned(), session_id.to_owned())).map(String::as_str) != Some(execution) { return; }
        if let Some(channel) = channels.get(execution).filter(|channel| channel.profile == profile) {
            channel.setup_receipts.lock().unwrap_or_else(|e| e.into_inner()).insert(session_id.to_owned());
        }
    }

    pub(crate) fn confirmed_session_execution(&self, profile: &str, session_id: &str) -> Option<String> {
        let channels = self.channels.lock().unwrap_or_else(|e| e.into_inner());
        let routes = self.session_routes.lock().unwrap_or_else(|e| e.into_inner());
        let execution = routes.get(&(profile.to_owned(), session_id.to_owned()))?;
        let channel = channels.get(execution).filter(|channel| channel.profile == profile)?;
        if !channel.setup_receipts.lock().unwrap_or_else(|e| e.into_inner()).contains(session_id) {
            return None;
        }
        Some(channel.execution_id.clone())
    }

    pub(crate) fn release_session_route(&self, profile: &str, session_id: &str) {
        let (channel, last_route) = {
            let channels = self.channels.lock().unwrap_or_else(|e| e.into_inner());
            let mut routes = self.session_routes.lock().unwrap_or_else(|e| e.into_inner());
            let Some(execution) = routes.remove(&(profile.to_owned(), session_id.to_owned())) else { return };
            let channel = channels.get(&execution).filter(|channel| channel.profile == profile).cloned();
            if let Some(store) = self.session_store.read().unwrap_or_else(|e| e.into_inner()).clone() {
                if let Ok(key) = SessionKey::validated(profile, ProviderId::Acp, session_id) {
                    store.clear_acp_child_activity(&key, &execution);
                }
            }
            if let Some(channel) = channel.as_ref() {
                channel.setup_receipts.lock().unwrap_or_else(|e| e.into_inner()).remove(session_id);
            }
            (channel, !routes.values().any(|owner| owner == &execution))
        };
        if let Some(channel) = channel {
            channel.replace_phone(session_id, None);
            channel.host_mcp.remove_session(session_id);
            if last_route {
                if let Some(owner) = channel.native.as_ref() { owner.request_stop(); }
            }
        }
    }

    pub(crate) fn has_live_channel(&self, profile: &str) -> bool {
        let channels = self.channels.lock().unwrap_or_else(|e| e.into_inner());
        channels.values().any(|ch| ch.profile == profile)
    }

    fn usage_statistics_root(&self) -> Option<PathBuf> {
        if let Some(no_backup) = crate::bootstrap::usage_statistics_no_backup() {
            return Some(no_backup);
        }
        if crate::bootstrap::android().is_some() {
            return None;
        }
        Some(
            self.core
                .canonicalize()
                .unwrap_or_else(|_| self.core.clone())
                .join("agent-data"),
        )
    }

    pub(crate) fn begin_usage_turn(
        &self,
        profile: &str,
        session_id: &str,
        execution_hint: Option<&str>,
        turn_id: &str,
    ) {
        let Some(root) = self.usage_statistics_root() else {
            return;
        };
        let Ok(ch) = self.resolve_channel(profile, Some(session_id), execution_hint) else {
            return;
        };
        let native_model = ch.native.as_ref().filter(|owner| owner.provider_id() == "agy")
            .and_then(|_| self.session_store.read().unwrap_or_else(|e| e.into_inner()).clone())
            .and_then(|store| {
                let key = SessionKey::validated(profile, ProviderId::Acp, session_id).ok()?;
                let snap = store.snapshot(&key)?;
                if snap.native_ext["executionId"].as_str() != Some(ch.execution_id.as_str()) { return None; }
                snap.config_options.iter().find(|option| option.category == "model")
                    .and_then(|option| option.value.as_str())
                    .or_else(|| snap.native_ext["models"]["currentModelId"].as_str())
                    .map(str::to_owned)
            });
        let mut capture = self.usage_capture.lock().unwrap_or_else(|e| e.into_inner());
        capture.begin_turn(&root, &ch.execution_id, profile, session_id, turn_id,
            crate::session_runtime::types::now_ms());
        capture.note_confirmed_model(&ch.execution_id, profile, session_id, native_model.as_deref());
    }

    pub(crate) fn finish_usage_turn(
        &self,
        profile: &str,
        session_id: &str,
        execution_hint: Option<&str>,
        turn_id: &str,
    ) {
        let execution_id = execution_hint
            .filter(|s| !s.is_empty())
            .map(str::to_owned)
            .or_else(|| {
                self.resolve_channel(profile, Some(session_id), None)
                    .ok()
                    .map(|ch| ch.execution_id.clone())
            });
        if let Some(execution_id) = execution_id {
            self.usage_capture
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .finish_turn(&execution_id, profile, session_id, turn_id);
        }
    }

    pub(crate) fn capture_acp_usage(&self, execution_id: &str, profile: &str, session_id: &str, update: &Value) {
        if update["sessionUpdate"] != "token_usage"
            && update.pointer("/_meta/antigravity/turnUsage").is_none()
            && update["sessionUpdate"] != "config_option_update"
            && !(update["stopReason"].as_str().is_some_and(|s| !s.is_empty()) && update.get("usage").is_some()) {
            return;
        }
        let Some(root) = self.usage_statistics_root() else {
            return;
        };
        let ch = self
            .channels
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .get(execution_id)
            .cloned();
        let (provider_id, runtime_id, home) = match ch.as_ref().and_then(|c| c.native.as_ref()) {
            Some(owner) => (
                Some(owner.provider_id().to_owned()),
                owner.runtime_id().to_owned(),
                owner.cwd().to_owned(),
            ),
            None => (
                None,
                "acp:bridge".to_owned(),
                self.core.to_string_lossy().into_owned(),
            ),
        };
        let now = crate::session_runtime::types::now_ms();
        let mut capture = self.usage_capture.lock().unwrap_or_else(|e| e.into_inner());
        if provider_id.as_deref() == Some("agy") && update["sessionUpdate"] == "config_option_update" {
            if let Some(option) = update["configOptions"].as_array().into_iter().flatten()
                .find(|option| option["category"] == "model") {
                capture.note_confirmed_model(execution_id, profile, session_id, option["currentValue"].as_str());
            }
            return;
        }
        if let Some(obs) = capture.accept(
            execution_id, profile, session_id, provider_id.as_deref(),
            &runtime_id, &home, update, now,
        ) {
            capture.enqueue(root, obs);
        }
    }

    fn resolve_channel(
        &self,
        profile: &str,
        session_id: Option<&str>,
        execution_id: Option<&str>,
    ) -> io::Result<Arc<LiveChannel>> {
        let channels = self.channels.lock().unwrap_or_else(|e| e.into_inner());
        let unavailable = || io::Error::new(io::ErrorKind::NotConnected, "No matching ACP stdio session available");
        if let Some(id) = execution_id.filter(|s| !s.is_empty()) {
            if let Some(sid) = session_id.filter(|sid| !sid.is_empty()) {
                let routes = self.session_routes.lock().unwrap_or_else(|e| e.into_inner());
                if routes.get(&(profile.to_owned(), sid.to_owned())).is_some_and(|owner| owner != id) {
                    return Err(unavailable());
                }
            }
            return channels.get(id).filter(|ch| ch.profile == profile).cloned().ok_or_else(unavailable);
        }
        if let Some(sid) = session_id.filter(|s| !s.is_empty()) {
            let routes = self.session_routes.lock().unwrap_or_else(|e| e.into_inner());
            return routes.get(&(profile.to_owned(), sid.to_owned()))
                .and_then(|id| channels.get(id))
                .filter(|ch| ch.profile == profile)
                .cloned()
                .ok_or_else(unavailable);
        }
        let mut candidates = channels.values().filter(|ch| ch.profile == profile);
        let found = candidates.next().cloned().ok_or_else(unavailable)?;
        if candidates.next().is_some() {
            return Err(io::Error::other("ACP request requires an explicit execution"));
        }
        Ok(found)
    }

    fn project_acp_stdout(&self, execution_id: &str, profile: &str, line: &str) -> bool {
        let Ok(frame) = decode_line(line) else { return false };
        match frame {
            AcpInboundFrame::ResponseOk { id, result } => {
                let ch = self.channels.lock().unwrap_or_else(|e| e.into_inner()).get(execution_id).cloned();
                return ch.is_some_and(|c| c.resolve_pending(&id, Ok(result)));
            }
            AcpInboundFrame::ResponseErr { id, error } => {
                let ch = self.channels.lock().unwrap_or_else(|e| e.into_inner()).get(execution_id).cloned();
                return ch.is_some_and(|c| c.resolve_pending(&id, Err(error)));
            }
            AcpInboundFrame::ResponseMissingResult { id } => {
                let ch = self.channels.lock().unwrap_or_else(|e| e.into_inner()).get(execution_id).cloned();
                return ch.is_some_and(|c| c.resolve_pending(&id, Ok(Value::Null)));
            }
            AcpInboundFrame::Notification { method, raw } if method == "session/update" => {
                let Some(params) = raw.get("params") else { return false };
                let Some(session_id) = params["sessionId"].as_str().filter(|s| !s.is_empty()) else { return false };
                if params["update"]["sessionUpdate"] == "subagent_update" {
                    // A child activity receipt needs the already live, exact
                    // parent route. A late frame must not recreate that route
                    // after close or detach. Hold the existing connection lock
                    // through this small projection so its cleanup wins races.
                    let channels = self.channels.lock().unwrap_or_else(|e| e.into_inner());
                    if !channels.get(execution_id).is_some_and(|channel| channel.profile == profile) { return false; }
                    let routes = self.session_routes.lock().unwrap_or_else(|e| e.into_inner());
                    if routes.get(&(profile.to_owned(),session_id.to_owned())).map(String::as_str) != Some(execution_id) {
                        return false;
                    }
                    drop(routes);
                    let Some(store) = self.session_store.read().unwrap_or_else(|e| e.into_inner()).clone() else { return false; };
                    let Ok(key) = SessionKey::validated(profile, ProviderId::Acp, session_id) else { return false; };
                    use crate::session_runtime::types::SessionDelta;
                    let delta = SessionDelta::NativeExtPatched { patch: json!({"lastSubagentUpdate":params["update"]}) };
                    if store.apply_delta_if(&key, delta.clone(), |s| s.is_some_and(|s|
                        s.native_ext["executionId"].as_str() == Some(execution_id))).is_some() {
                        crate::session_runtime::drivers::subagent_projection::project_acp_subagent_owned(
                            &store,&key,&params["update"],Some(execution_id));
                    } else if store.apply_delta_if(&key, delta, |s|
                        s.is_none_or(|s| s.native_ext["executionId"].as_str().is_none())).is_some() {
                        // Pre-setup/replay display has no confirmed execution.
                        crate::session_runtime::drivers::subagent_projection::project_acp_subagent(&store,&key,&params["update"]);
                    }
                    return true;
                }
                if !self.register_session_route(profile, session_id, execution_id) { return false; }
                let Some(store) = self.session_store.read().unwrap_or_else(|e| e.into_inner()).clone() else { return false };
                if let Ok(key) = SessionKey::validated(profile, ProviderId::Acp, session_id) {
                    let turn=store.inspect_snapshot(&key,|s|if s.native_ext["executionId"].as_str()==Some(execution_id){s.run_state.active_turn_id.clone().filter(|id|id.starts_with("acp-prompt-"))}else{None}).flatten();
                    if let Some(text)=params["update"]["content"]["text"].as_str().filter(|text|!text.trim().is_empty()){
                        if params["update"]["sessionUpdate"]=="agent_message_chunk"&&params["update"]["content"]["type"]=="text" {
                            if let Some(turn_id)=turn.as_deref(){
                                let observed=std::time::Instant::now();
                                if let Ok(channel)=self.resolve_channel(profile,Some(session_id),Some(execution_id)){
                                    if let Some(batch)=channel.prompt_batches.lock().unwrap_or_else(|e|e.into_inner()).get(session_id){
                                        batch.observe_text(turn_id,store.bridge_epoch(),text,observed);
                                    }
                                }
                            }
                        }
                    }
                    crate::session_runtime::drivers::acp::project_acp_update_turn_owned(&store, &key, &params["update"],turn.as_deref(),Some(execution_id));
                }
                self.capture_acp_usage(execution_id, profile, session_id, &params["update"]);
            }
            AcpInboundFrame::Notification { method, raw }
                if method == "auth/status_update" || method == "_auth/status_update" =>
            {
                let params = raw.get("params").unwrap_or(&Value::Null);
                self.record_acp_auth_status(profile, execution_id, params, None);
                return true;
            }
            AcpInboundFrame::Notification { method, raw } if method == "quota/status_update" => {
                if let Some(params) = raw.get("params") {
                    self.record_acp_quota_status(profile, execution_id, params);
                }
                return true;
            }
            AcpInboundFrame::Request { id, method, raw } if method == "mcp/message" => {
                return self.project_host_mcp(execution_id,profile,id,&raw);
            }
            AcpInboundFrame::Request { id, method, raw }
                if method == "session/request_permission" || method.contains("elicitation") =>
            {
                return self.project_approval_request(execution_id, profile, id, &method, &raw);
            }
            AcpInboundFrame::CancelRequest { request_id } => {
                if self.resolve_channel(profile,None,Some(execution_id)).is_ok_and(|channel|channel.host_mcp.cancel(&request_id)) {
                    return true;
                }
                self.project_approval_cancelled(execution_id, request_id);
            }
            _ => {}
        }
        false
    }

    #[cfg(test)]
    pub(crate) fn attach_test_channel(&self, execution_id: &str, profile: &str, session_id: Option<&str>) -> FixtureStdin {
        let (tx, rx) = mpsc::channel(STDIN_CHANNEL_CAPACITY);
        self.channels.lock().unwrap_or_else(|e| e.into_inner())
            .insert(execution_id.to_owned(), Arc::new(LiveChannel::new(execution_id.to_owned(), profile.to_owned(), tx)));
        if let Some(sid) = session_id { self.register_session_route(profile, sid, execution_id); }
        FixtureStdin(rx)
    }

    #[cfg(test)]
    pub(crate) fn inject_stdout_for_test(&self, execution_id: &str, profile: &str, line: &str) -> bool {
        self.project_acp_stdout(execution_id, profile, line)
    }

    pub(crate) fn routes<S: Clone + Send + Sync + 'static>(&self) -> Router<S> {
        Router::new()
            .route("/api/local/acp/socket", get(upgrade))
            .route("/api/local/acp/bind", post(native::bind))
            .route("/api/local/acp/release", post(native::release))
            .layer(axum::extract::DefaultBodyLimit::max(LAUNCH_LIMIT))
            .with_state(self.clone())
    }

    pub(crate) fn snapshot(&self) -> Value {
        let connections = self.connections.lock().unwrap();
        let instances: Vec<_> = connections.iter().map(|(id, connection)| json!({
            "executionId": id, "runtimeId": connection.runtime_id,
            "profile": connection.profile, "phase": connection.phase
        })).collect();
        json!({"success": true, "instances": instances})
    }

    fn admit(&self, plan: &Launch) -> io::Result<()> {
        let mut connections = self.connections.lock().unwrap();
        if connections.contains_key(&plan.execution_id) {
            return Err(io::Error::new(io::ErrorKind::AlreadyExists, "ACP execution already admitted"));
        }
        if plan.shared_workspace.is_some() {
            if let Some(owner) = connections.values().find(|connection|
                connection.runtime_id == plan.runtime_id && connection.shared_workspace == plan.shared_workspace)
            {
                return Err(if owner.phase == "failed" {
                    io::Error::other("Previous shared ACP connection cleanup is unconfirmed")
                } else {
                    io::Error::new(io::ErrorKind::WouldBlock, "Shared ACP connection already active")
                });
            }
        }
        let modifies_account = plan.account_mutation;
        if modifies_account && connections.values().any(|connection|
            connection.modifies_account && connection.runtime_id == plan.runtime_id
        ) {
            return Err(io::Error::other("ACP account operation already active in this runtime"));
        }
        connections.insert(plan.execution_id.clone(), Connection {
            runtime_id: plan.runtime_id.clone(),
            profile: plan.resolved_profile(),
            phase: "starting",
            modifies_account,
            shared_workspace: plan.shared_workspace.clone(),
        });
        Ok(())
    }

    async fn launch_admitted(&self, plan: Launch) -> io::Result<(native::Pipes, String, String)> {
        let profile = plan.resolved_profile();
        let mut started_supervisor = false;
        let result = async {
            let record = fresh_execution_record(&plan.execution_id)?;
            let frame = serde_json::to_vec(&json!({"argv": plan.argv, "env": plan.env, "owned_tree": true}))
                .map_err(io::Error::other)?;
            if frame.len() > LAUNCH_LIMIT || *self.shutdown.borrow() {
                return Err(io::Error::other("ACP launch plan unavailable"));
            }
            started_supervisor = true;
            let child = launch_runtime(&self.core, &plan.cwd, &frame, Some(&record)).await?;
            self.set_phase(&plan.execution_id, "live");
            Ok::<_, io::Error>((child, plan.execution_id.clone(), profile))
        }.await;
        if result.is_err() {
            if !started_supervisor {
                seal_failed_unstarted(&self.core, &plan.execution_id).await;
                self.remove(&plan.execution_id);
            } else if confirm_failed_start_cleanup(&self.core, &plan.execution_id).await {
                self.remove(&plan.execution_id);
            } else {
                self.finish(&plan.execution_id, None);
            }
        }
        result
    }

    async fn wait_for_admission(&self, plan: &Launch) -> io::Result<()> {
        let pending = async {
            loop {
                let released = self.released.notified();
                tokio::pin!(released);
                // Subscribe before admission to avoid missing a concurrent release.
                released.as_mut().enable();
                match self.admit(plan) {
                    Err(error) if error.kind() == io::ErrorKind::WouldBlock => released.await,
                    result => return result,
                }
            }
        };
        timeout(Duration::from_secs(4), pending).await
            .map_err(|_| io::Error::other("Previous shared ACP connection is still active"))?
    }

    fn detach_channel(&self, id: &str) {
        self.usage_capture.lock().unwrap_or_else(|e| e.into_inner()).drop_execution(id);
        if let Some(ch) = self.channels.lock().unwrap_or_else(|e| e.into_inner()).remove(id) {
            ch.revoke_phones();
            ch.fail_all_pending("ACP stdio connection closed");
        }
        let mut detached_sessions: Vec<(String, String)> = Vec::new();
        {
            let mut routes = self.session_routes.lock().unwrap_or_else(|e| e.into_inner());
            routes.retain(|(profile, session_id), exec_id| {
                if exec_id == id {
                    detached_sessions.push((profile.clone(), session_id.clone()));
                    false
                } else {
                    true
                }
            });
        }
        let mut detached_approvals: Vec<(String, String, String)> = Vec::new();
        {
            let mut approvals = self.approval_routes.lock().unwrap_or_else(|e| e.into_inner());
            approvals.retain(|(execution_id, rpc_id), route| {
                if execution_id == id {
                    detached_approvals.push((
                        route.profile.clone(),
                        route.session_id.clone(),
                        rpc_id_string(rpc_id),
                    ));
                    false
                } else {
                    true
                }
            });
        }
        if let Some(store) = self.session_store.read().unwrap_or_else(|e| e.into_inner()).clone() {
            use crate::session_runtime::types::{RunPhase, RunState, SessionDelta};
            for (profile, session_id, request_id) in detached_approvals {
                if let Ok(key) = SessionKey::validated(profile, ProviderId::Acp, session_id) {
                    store.apply_delta(&key, SessionDelta::ApprovalResolved { request_id });
                }
            }
            for (profile, session_id) in detached_sessions {
                let Ok(key) = SessionKey::validated(profile, ProviderId::Acp, session_id) else {
                    continue;
                };
                store.clear_acp_child_activity(&key, id);
                store.apply_delta_if(&key, SessionDelta::RunStateChanged {
                    run_state: RunState {
                        phase: RunPhase::Error,
                        active_turn_id: None,
                        status_text: None,
                        error: Some("ACP stdio connection closed".to_owned()),
                    },
                }, |snapshot| snapshot.is_some_and(|s|
                    s.native_ext["executionId"].as_str().is_none_or(|execution| execution == id) && matches!(
                        s.run_state.phase, RunPhase::Starting | RunPhase::Running |
                            RunPhase::WaitingApproval | RunPhase::Cancelling)));

            }
        }
    }

    fn remove(&self, id: &str) {
        self.detach_channel(id);
        let removed = self.connections.lock().unwrap().remove(id);
        if removed.is_some() { self.released.notify_waiters(); }
    }

    fn set_phase(&self, id: &str, phase: &'static str) {
        if let Some(connection) = self.connections.lock().unwrap().get_mut(id) {
            connection.phase = phase;
        }
    }

    fn finish(&self, id: &str, exit: Option<&std::process::ExitStatus>) -> bool {
        self.detach_channel(id);
        let confirmed = exit.and_then(|status| status.code()).is_some_and(|code| code != 125);
        if confirmed {
            self.remove(id);
        } else {
            self.set_phase(id, "failed");
            self.released.notify_waiters();
        }
        confirmed
    }

    pub(crate) async fn wait_idle(&self) -> io::Result<()> {
        let _idle = self.active.write().await;
        if !self.connections.lock().unwrap().is_empty() {
            return Err(io::Error::other("ACP process cleanup not confirmed"));
        }
        Ok(())
    }
}

async fn upgrade(State(host): State<Host>, headers: HeaderMap, ws: WebSocketUpgrade) -> Response {
    if headers.contains_key(ORIGIN) {
        return (StatusCode::FORBIDDEN, "Cross-origin WebSocket upgrades are not allowed")
            .into_response();
    }
    if let Some(host_val) = headers.get(HOST) {
        if !host_val.to_str().is_ok_and(crate::auth::is_loopback_host) {
            return (StatusCode::FORBIDDEN, "Non-loopback Host header is not allowed")
                .into_response();
        }
    }
    let Ok(guard) = host.active.clone().try_read_owned() else {
        return StatusCode::SERVICE_UNAVAILABLE.into_response();
    };
    if *host.shutdown.borrow() { return StatusCode::SERVICE_UNAVAILABLE.into_response(); }
    ws.max_message_size(MESSAGE_LIMIT).max_frame_size(MESSAGE_LIMIT).on_upgrade(move |socket| async move {
        let _guard = guard;
        serve(host, socket).await;
    })
}

async fn serve(host: Host, mut socket: WebSocket) {
    let initial = tokio::select! {
        received = timeout(Duration::from_secs(10), socket.recv()) => received.ok().flatten(),
        _ = wait_for_shutdown(host.shutdown.clone()) => None,
    };
    let Some(Ok(Message::Text(plan))) = initial else { return };
    let launched = async {
        if plan.len() > LAUNCH_LIMIT {
            return Err(io::Error::other("ACP launch plan too large"));
        }
        let mut plan: Launch = serde_json::from_str(plan.as_str()).map_err(io::Error::other)?;
        let admission = async {
            plan.normalize_shared_workspace()?;
            if plan.shared_workspace.is_none() {
                return host.admit(&plan);
            }
            tokio::select! {
                biased;
                _ = wait_for_shutdown(host.shutdown.clone()) => Err(io::Error::other("Bridge stopping")),
                _ = async {
                    while matches!(socket.recv().await, Some(Ok(Message::Ping(_) | Message::Pong(_)))) {}
                } => Err(io::Error::other("ACP connection closed before admission")),
                result = host.wait_for_admission(&plan) => result,
            }
        }.await;
        if let Err(error) = admission {
            if error.kind() != io::ErrorKind::AlreadyExists {
                seal_failed_unstarted(&host.core, &plan.execution_id).await;
            }
            return Err(error);
        }
        let launch_full_access = launch_grants_full_access(&plan.argv, &plan.env);
        host.launch_admitted(plan).await.map(|launched| (launched, launch_full_access))
    }.await;
    let (((mut child, mut stdin, stdout, stderr), execution_id, profile), launch_full_access) = match launched {
        Ok(child) => child,
        Err(error) => {
            let _ = timeout(Duration::from_secs(1), socket.send(Message::Close(Some(CloseFrame {
                code: close_code::ERROR,
                reason: close_reason(&format!("ACP launch failed: {error}")).into(),
            })))).await;
            return;
        }
    };

    if !matches!(
        timeout(WS_SEND_TIMEOUT, socket.send(Message::Text(READY_ACK.into()))).await, Ok(Ok(()))
    ) {
        host.set_phase(&execution_id, "stopping");
        drop(stdin);
        let exit = terminate(&mut child).await.ok();
        host.finish(&execution_id, exit.as_ref());
        return;
    }

    let (stdin_tx, mut stdin_rx) = mpsc::channel(STDIN_CHANNEL_CAPACITY);
    let live_channel = Arc::new(LiveChannel::new_with_full_access(
        execution_id.clone(),
        profile.clone(),
        stdin_tx,
        launch_full_access,
    ));
    host.channels
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .insert(execution_id.clone(), live_channel.clone());

    let (mut sender, mut receiver) = socket.split();
    let exit = {
        let inbound_seq = AtomicU64::new(0);
        let write = async {
            loop {
                tokio::select! {
                    ws_msg = receiver.next() => match ws_msg {
                        Some(Ok(Message::Text(line))) => {
                            inbound_seq.fetch_add(1, Ordering::Relaxed);
                            live_channel.observe_outbound_line(line.as_str());
                            timeout(Duration::from_secs(30), async {
                                stdin.write_all(line.as_bytes()).await?;
                                stdin.write_all(b"\n").await
                            }).await??;
                        }
                        Some(Ok(Message::Close(_))) | None => break,
                        Some(Ok(_)) => {
                            inbound_seq.fetch_add(1, Ordering::Relaxed);
                        }
                        Some(Err(err)) => return Err(io::Error::other(err)),
                    },
                    rpc_line = stdin_rx.recv() => match rpc_line {
                        Some(frame) => frame.write(&mut stdin).await?,
                        None => break,
                    }
                }
            }
            Ok::<(), io::Error>(())
        };
        let relay = async {
            let mut stdout = stdout;
            let mut stdout_buf = Vec::new();
            let mut stderr = BufReader::new(stderr).split(b'\n');
            let mut diagnostics_open = true;
            let mut ping = tokio::time::interval(WS_PING_INTERVAL);
            ping.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
            ping.tick().await;
            let mut awaiting_pong: Option<(tokio::time::Instant, u64)> = None;
            loop {
                let pong_deadline = awaiting_pong.map(|(since, _)| since + WS_PONG_TIMEOUT);
                let remaining = (MESSAGE_LIMIT + 1).saturating_sub(stdout_buf.len()) as u64;
                let message = tokio::select! {
                    read_res = async {
                        let mut bounded = (&mut stdout).take(remaining);
                        bounded.read_until(b'\n', &mut stdout_buf).await
                    } => match read_res? {
                        0 if stdout_buf.is_empty() => break,
                        _ => {
                            if stdout_buf.len() > MESSAGE_LIMIT {
                                return Err(io::Error::new(
                                    io::ErrorKind::InvalidData,
                                    "ACP stdout frame exceeded limit",
                                ));
                            }
                            let line = String::from_utf8_lossy(&stdout_buf)
                                .trim_end_matches(['\r', '\n'])
                                .to_owned();
                            crate::runtime_stdio::reset_protocol_read_buffer(&mut stdout_buf);
                            if line.is_empty() {
                                continue;
                            }
                            if host.project_acp_stdout(&execution_id, &profile, &line) {
                                continue;
                            }
                            Message::Text(line.into())
                        }
                    },
                    line = stderr.next_segment(), if diagnostics_open => match line? {
                        Some(line) => Message::Binary(line.into()),
                        None => { diagnostics_open = false; continue; },
                    },
                    _ = async {
                        match pong_deadline {
                            Some(deadline) => tokio::time::sleep_until(deadline).await,
                            None => std::future::pending::<()>().await,
                        }
                    } => {
                        if let Some((_, seq)) = awaiting_pong {
                            if inbound_seq.load(Ordering::Relaxed) == seq {
                                return Err(io::Error::other("ACP WebSocket heartbeat timed out"));
                            }
                        }
                        awaiting_pong = None;
                        continue;
                    },
                    _ = ping.tick() => {
                        let current_seq = inbound_seq.load(Ordering::Relaxed);
                        if awaiting_pong.is_some_and(|(_, seq)| current_seq == seq) {
                            return Err(io::Error::other("ACP WebSocket heartbeat timed out"));
                        }
                        awaiting_pong = Some((tokio::time::Instant::now(), current_seq));
                        Message::Ping(axum::body::Bytes::new())
                    },
                };
                timeout(WS_SEND_TIMEOUT, sender.send(message))
                    .await
                    .map_err(|_| io::Error::other("ACP WebSocket send timed out"))?
                    .map_err(io::Error::other)?;
            }
            Ok::<(), io::Error>(())
        };
        tokio::pin!(relay);
        tokio::select! {
            status = child.wait() => {
                // A descendant can keep the pipes open after exit. Drain final
                // messages briefly without letting it retain the connection.
                let _ = timeout(Duration::from_secs(2), &mut relay).await;
                status.ok()
            },
            result = &mut relay => {
                if result.is_ok() {
                    timeout(Duration::from_millis(750), child.wait()).await.ok().and_then(Result::ok)
                } else {
                    None
                }
            },
            _ = write => None,
            _ = wait_for_shutdown(host.shutdown.clone()) => None,
        }
    };
    host.set_phase(&execution_id, "stopping");
    drop(stdin);
    let exit = match exit {
        Some(exit) => Some(exit),
        None => terminate(&mut child).await.ok(),
    };
    let confirmed = host.finish(&execution_id, exit.as_ref());
    let reason = if confirmed {
        format!("ACP CLI exited (code {})", exit.and_then(|exit| exit.code()).unwrap_or_default())
    } else {
        "ACP process cleanup not confirmed".into()
    };
    let _ = timeout(Duration::from_secs(1), sender.send(Message::Close(Some(CloseFrame {
        code: if confirmed { close_code::NORMAL } else { close_code::ERROR },
        reason: reason.into(),
    })))).await;
}


fn rpc_id_string(id: &RpcId) -> String {
    match id {
        RpcId::Number(n) => n.to_string(),
        RpcId::String(s) => s.clone(),
    }
}

// WebSocket close frames allow 123 UTF-8 bytes for the reason.
fn close_reason(reason: &str) -> String {
    let mut end = reason.len().min(123);
    while !reason.is_char_boundary(end) { end -= 1; }
    reason[..end].to_owned()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn live_native_child_receipt_survives_parent_prompt_then_releases_with_parent_route() {
        use crate::session_runtime::{store::SessionStore, types::{SessionDelta, RunState, RunPhase}};
        let (_shutdown, receiver) = watch::channel(false);
        let host = Host::new(PathBuf::from("runtime-core"), receiver);
        let store = SessionStore::new();
        host.attach_session_store(store.clone());
        let key = SessionKey::validated("work", ProviderId::Acp, "parent").unwrap();
        let _old = host.attach_test_channel("old","work",Some("parent"));
        store.apply_delta(&key, SessionDelta::NativeExtPatched {patch:json!({"executionId":"old","runtimeId":"runtime"})});
        store.apply_delta(&key, SessionDelta::RunStateChanged {run_state:RunState{phase:RunPhase::Running,active_turn_id:Some("turn".into()),..Default::default()}});
        let frame = json!({"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"parent",
            "update":{"sessionUpdate":"subagent_update","sessionId":"child","state":{"state":"running"}}}}).to_string();
        assert!(host.inject_stdout_for_test("old","work",&frame));
        host.publish_turn_state(&store,&key,Some("old"),"turn",RunState::default(),Some("end_turn"));
        assert_eq!(store.snapshot(&key).unwrap().run_state.phase,RunPhase::Idle);
        assert!(store.any_active_work());
        host.release_session_route("work","parent");
        assert!(!store.any_active_work());
        assert!(!host.inject_stdout_for_test("old","work",&frame));
        let _new = host.attach_test_channel("new","work",Some("parent"));
        store.apply_delta(&key,SessionDelta::NativeExtPatched{patch:json!({"executionId":"new"})});
        assert!(host.inject_stdout_for_test("new","work",&frame));
        assert!(store.any_active_work());
        host.detach_channel("old");
        assert!(store.any_active_work());
        host.detach_channel("new");
        assert!(!store.any_active_work());
        assert_eq!(store.snapshot(&key).unwrap().subagents[0].status,"unknown");
    }

    #[tokio::test]
    async fn abandoned_non_prompt_rpc_does_not_retain_waiter_until_native_eof() {
        let (_shutdown, receiver) = watch::channel(false);
        let host = Host::new(PathBuf::from("runtime-core"), receiver);
        let mut outbound = host.attach_test_channel("owner", "work", None);
        let worker = host.clone();
        let request = tokio::spawn(async move {
            worker.rpc_request("work", None, Some("owner"), "session/list", json!({}), Duration::from_secs(60)).await
        });
        let frame: Value = serde_json::from_str(&outbound.recv().await.unwrap()).unwrap();
        assert_eq!(frame["method"], "session/list");
        let channel = host.resolve_channel("work", None, Some("owner")).unwrap();
        assert_eq!(channel.pending.lock().unwrap().len(), 1);
        request.abort();
        assert!(request.await.unwrap_err().is_cancelled());
        assert!(channel.pending.lock().unwrap().is_empty(), "dropped client retained its native waiter");
    }

    #[tokio::test]
    async fn native_owner_inventory_and_shutdown_preserve_unconfirmed_cleanup() {
        use std::os::unix::process::ExitStatusExt;
        let (_shutdown, receiver) = watch::channel(false);
        let host = Host::new(PathBuf::from("runtime-core"), receiver);
        for (id, runtime) in [("first", "app:termux"), ("second", "app:linux:ubuntu")] {
            host.connections.lock().unwrap().insert(id.into(), Connection {
                runtime_id: Some(runtime.into()), profile: "default".into(), phase: "live", modifies_account: false, shared_workspace: None,
            });
        }
        assert_eq!(host.snapshot()["instances"].as_array().unwrap().len(), 2);
        host.set_phase("first", "stopping");
        assert_eq!(host.snapshot()["instances"][0]["phase"], "stopping");
        assert_eq!(host.snapshot()["instances"][1]["phase"], "live");
        assert!(host.finish("first", Some(&std::process::ExitStatus::from_raw(143 << 8))));
        assert!(!host.finish("second", Some(&std::process::ExitStatus::from_raw(125 << 8))));
        let inventory = host.snapshot();
        assert_eq!(inventory["instances"][0]["runtimeId"], "app:linux:ubuntu");
        assert_eq!(inventory["instances"][0]["phase"], "failed");
        assert!(host.wait_idle().await.is_err());
    }

    #[test]
    fn native_account_writes_hold_the_runtime_until_cleanup() {
        use std::os::unix::process::ExitStatusExt;
        let (_shutdown, receiver) = watch::channel(false);
        let host = Host::new(PathBuf::from("runtime-core"), receiver);
        let plan = |id: &str, runtime: &str| Launch {
            argv: vec!["agy".into(), "acp".into()],
            cwd: PathBuf::from("/"),
            env: BTreeMap::new(),
            execution_id: id.into(),
            runtime_id: Some(runtime.into()),
            profile: None,
            account_mutation: true, shared_workspace: None,
        };
        let login = plan("first", "app:termux");
        let logout = plan("second", "app:termux");
        host.admit(&login).unwrap();
        assert_eq!(host.snapshot()["instances"][0]["phase"], "starting");
        assert_eq!(host.admit(&login).unwrap_err().kind(), io::ErrorKind::AlreadyExists);
        assert!(host.admit(&logout).is_err());
        host.admit(&plan("third", "app:linux:ubuntu")).unwrap();
        host.set_phase("first", "stopping");
        assert!(host.admit(&logout).is_err());
        assert!(host.finish("first", Some(&std::process::ExitStatus::from_raw(143 << 8))));
        host.admit(&logout).unwrap();
    }

    #[tokio::test]
    async fn shared_workspace_owner_releases_only_after_confirmed_cleanup() {
        use std::os::unix::process::ExitStatusExt;
        let directory = tempfile::tempdir().unwrap();
        let project = directory.path().join("project");
        let alias = directory.path().join("alias");
        std::fs::create_dir(&project).unwrap();
        std::os::unix::fs::symlink(&project, &alias).unwrap();
        let (_shutdown, receiver) = watch::channel(false);
        let host = Host::new(PathBuf::from("runtime-core"), receiver);

        let plan = |id: &str, runtime: &str, workspace: PathBuf| {
            let mut plan = Launch {
                argv: vec!["agy".into(), "acp".into()], cwd: "/".into(), env: BTreeMap::new(),
                execution_id: id.into(), runtime_id: Some(runtime.into()), profile: Some("work".into()),
                account_mutation: false,
                shared_workspace: Some(workspace),
            };
            plan.normalize_shared_workspace().unwrap();
            plan
        };
        let first = plan("first", "app:linux:ubuntu", project.clone());
        let next = plan("next", "app:linux:ubuntu", alias);
        host.admit(&first).unwrap();
        assert_eq!(host.admit(&next).unwrap_err().kind(), io::ErrorKind::WouldBlock);
        host.admit(&plan("other-runtime", "app:linux:debian", project)).unwrap();
        host.admit(&plan("default-workspace", "app:linux:ubuntu", PathBuf::new())).unwrap();

        host.set_phase("first", "stopping");
        let owner = host.clone();
        let replacement = tokio::spawn(async move { owner.wait_for_admission(&next).await });
        tokio::task::yield_now().await;
        assert!(!replacement.is_finished());
        assert!(host.finish("first", Some(&std::process::ExitStatus::from_raw(143 << 8))));
        timeout(Duration::from_secs(1), replacement).await.unwrap().unwrap().unwrap();

        assert!(!host.finish("next", None));
        assert!(host.wait_for_admission(&first).await.unwrap_err().to_string().contains("cleanup is unconfirmed"));
    }

    #[test]
    fn native_launch_error_fits_websocket_close_reason() {
        let reason = "运行环境不可用".repeat(30);
        let shortened = close_reason(&reason);
        assert!(shortened.len() <= 123);
        assert!(reason.starts_with(&shortened));
        assert_eq!(close_reason("CLI not found"), "CLI not found");
    }
}
