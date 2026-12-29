//! Built-in Team Orchestration MCP Server (`/api/mcp/team`) — JSON-RPC 2.0 Streamable HTTP.
//! Bridges team orchestration tool calls from agent sessions to the host controller via `WsHub`
//! and local token/pending/respond endpoints.

use super::mcp_protocol::negotiate_mcp_protocol_version;
use axum::{
    extract::State,
    http::{HeaderMap, StatusCode},
    response::{IntoResponse, Response},
    routing::{get, post},
    Json, Router,
};
use serde::Deserialize;
use serde_json::{json, Value};
use std::{
    collections::HashMap,
    net::SocketAddr,
    sync::{
        atomic::{AtomicU64, Ordering},
        Arc, Mutex,
    },
    time::{Duration, SystemTime, UNIX_EPOCH},
};
use tokio::sync::oneshot;

use super::ws_hub;

pub const TEAM_SESSION_HEADER: &str = "x-agclio-team-session";
pub const TEAM_TOKEN_HEADER: &str = "x-agclio-team-token";
const DEFAULT_TOOL_TIMEOUT_SECS: u64 = 30;

static REQUEST_COUNTER: AtomicU64 = AtomicU64::new(1);

#[derive(Clone)]
pub struct SessionTokenRecord {
    pub token: String,
    #[allow(dead_code)]
    pub depth: u32,
    pub allow_spawn: bool,
    native_root: Option<Arc<NativeRootBinding>>,
    native_member: Option<Arc<NativeMemberBinding>>,
}

type NativeRootGuard = Arc<dyn Fn(&crate::session_runtime::types::SessionKey, bool) -> bool + Send + Sync>;

struct NativeMemberBinding {
    key: crate::session_runtime::types::SessionKey,
    runtime_id: String,
    generation: String,
    guard: NativeRootGuard,
}
impl NativeMemberBinding {
    fn live(&self, requires_write:bool)->bool {(self.guard)(&self.key,requires_write)}
    fn receipt(&self)->Value{json!({"key":self.key,"runtimeId":self.runtime_id,"generation":self.generation,"executionId":(self.key.provider==crate::session_runtime::types::ProviderId::Acp).then_some(&self.generation)})}
}

struct NativeRootBinding {
    profile: String,
    provider: crate::session_runtime::types::ProviderId,
    generation: u64,
    key: Mutex<Option<crate::session_runtime::types::SessionKey>>,
    connected: std::sync::atomic::AtomicBool,
    guard: NativeRootGuard,
}

impl NativeRootBinding {
    fn bound_key(&self) -> Option<crate::session_runtime::types::SessionKey> {
        self.key.lock().unwrap_or_else(|e| e.into_inner()).clone()
    }
}

/// Only a locally admitted provider launch owns this in-memory credential.
/// Do not persist its token in a snapshot, log, or bridge event.
pub(crate) struct NativeTeamRootLease {
    state: TeamMcpState,
    actor: String,
    token: String,
    scope: Arc<NativeRootBinding>,
}

impl NativeTeamRootLease {
    pub(crate) fn actor(&self) -> &str { &self.actor }
    pub(crate) fn received_native_handshake(&self) -> bool { self.scope.connected.load(Ordering::Acquire) }
    pub(crate) fn is_bound_to(&self, key: &crate::session_runtime::types::SessionKey, generation: u64) -> bool {
        generation == self.scope.generation && self.scope.bound_key().as_ref() == Some(key)
            && (self.scope.guard)(key, false)
            && self.state.tokens.lock().unwrap_or_else(|e| e.into_inner())
                .get(&self.actor).and_then(|entry| entry.native_root.as_ref())
                .is_some_and(|scope| Arc::ptr_eq(scope, &self.scope))
    }
    pub(crate) fn token(&self) -> &str { &self.token }

    /// Thread-scoped native Codex overrides. Never replace a caller's existing
    /// Team config, and never write this transient credential to config.toml.
    pub(crate) fn codex_thread_config(
        &self,
        params: &Value,
        listener: SocketAddr,
    ) -> Option<Value> {
        if !listener.ip().is_loopback() || listener.port() == 0 { return None; }
        let team_url = format!("http://{listener}/api/mcp/team");
        let mut out = params.as_object().cloned()?;
        let mut config = match out.remove("config") {
            None | Some(Value::Null) => serde_json::Map::new(),
            Some(Value::Object(config)) => config,
            _ => return None,
        };
        if config.contains_key("mcp_servers.agclio_team") || config
            .get("mcp_servers")
            .and_then(Value::as_object)
            .is_some_and(|servers| servers.contains_key("agclio_team"))
        {
            return None;
        }
        let mut headers = serde_json::Map::new();
        headers.insert(TEAM_SESSION_HEADER.to_owned(), Value::String(self.actor().to_owned()));
        headers.insert(TEAM_TOKEN_HEADER.to_owned(), Value::String(self.token().to_owned()));
        config.insert("mcp_servers.agclio_team".to_owned(), json!({
            "url": team_url,
            "http_headers": headers,
        }));
        out.insert("config".to_owned(), Value::Object(config));
        Some(Value::Object(out))
    }

    pub(crate) fn bind(&self, key: &crate::session_runtime::types::SessionKey, generation: u64) -> bool {
        if key.profile != self.scope.profile || key.provider != self.scope.provider ||
            key.conversation_id.is_empty() || generation != self.scope.generation || !(self.scope.guard)(key, false)
        {
            return false;
        }
        let mut current = self.scope.key.lock().unwrap_or_else(|e| e.into_inner());
        match current.as_ref() {
            Some(owned) => *owned == *key,
            None => { *current = Some(key.clone()); true }
        }
    }
}

impl Drop for NativeTeamRootLease {
    fn drop(&mut self) {
        let mut tokens = self.state.tokens.lock().unwrap_or_else(|e| e.into_inner());
        let is_owner = tokens.get(&self.actor).and_then(|entry| entry.native_root.as_ref())
            .is_some_and(|scope| Arc::ptr_eq(scope, &self.scope));
        if is_owner {
            tokens.remove(&self.actor);
            let mut pending = self.state.pending.lock().unwrap_or_else(|e| e.into_inner());
            pending.retain(|_, call| call.caller_session_id != self.actor);
        }
    }
}

#[derive(Debug, Clone)]
pub struct TeamToolReply {
    pub ok: bool,
    pub text: String,
    pub structured: Option<Value>,
}

struct PendingToolCall {
    request_id: String,
    jsonrpc_id: Option<Value>,
    caller_session_id: String,
    tool: String,
    arguments: Value,
    native_root: Option<Value>,
    created_at_ms: u64,
    tx: Option<oneshot::Sender<TeamToolReply>>,
}

#[derive(Clone)]
pub struct TeamMcpState {
    provider_hosts: Arc<Mutex<HashMap<String, Arc<ProviderHostScope>>>>,
    ws_hub: ws_hub::WsHub,
    tokens: Arc<Mutex<HashMap<String, SessionTokenRecord>>>,
    pending: Arc<Mutex<HashMap<String, PendingToolCall>>>,
    timeout: Duration,
    control: Arc<std::sync::OnceLock<std::sync::Weak<super::team_control::TeamControlPlane>>>,
}

impl TeamMcpState {
    pub(crate) fn attach_control_plane(&self, plane:&Arc<super::team_control::TeamControlPlane>){ let _=self.control.set(Arc::downgrade(plane)); }
    pub(crate) fn has_pending_tool_calls(&self)->bool{self.pending.try_lock().map_or(true,|p|!p.is_empty())}
    pub fn new(ws_hub: ws_hub::WsHub) -> Self {
        Self::with_timeout(ws_hub, Duration::from_secs(DEFAULT_TOOL_TIMEOUT_SECS))
    }

    pub(crate) fn claim_native_root(
        &self,
        actor: &str,
        profile: &str,
        provider: crate::session_runtime::types::ProviderId,
        generation: u64,
        guard: NativeRootGuard,
    ) -> Option<NativeTeamRootLease> {
        let mut tokens = self.tokens.lock().unwrap_or_else(|e| e.into_inner());
        let record = tokens.get_mut(actor)?;
        if record.depth != 0 || !record.allow_spawn || record.native_root.is_some() || record.native_member.is_some() {
            return None;
        }
        let scope = Arc::new(NativeRootBinding {
            profile: profile.to_owned(), provider, generation, key: Mutex::new(None), guard,
            connected: std::sync::atomic::AtomicBool::new(false),
        });
        record.native_root = Some(scope.clone());
        Some(NativeTeamRootLease {
            state: self.clone(), actor: actor.to_owned(), token: record.token.clone(), scope,
        })
    }

    /// Claim an already-enrolled actor only for its actual published native member.
    /// No actor identity or token is synthesized by an Adapter; existing TeamControl enrollment is the authority.
    pub(crate) fn bind_native_member(&self,actor:&str, token:&str,key:crate::session_runtime::types::SessionKey,runtime_id:&str,generation:&str,guard:NativeRootGuard)->bool {
        if runtime_id.is_empty()||generation.is_empty()||!(guard)(&key,false){return false}
        let mut tokens=self.tokens.lock().unwrap_or_else(|e|e.into_inner());
        if tokens.iter().any(|(other,r)|other!=actor&&r.native_member.as_ref().is_some_and(|m|m.key==key&&m.runtime_id==runtime_id&&m.generation==generation)){return false}
        let Some(record)=tokens.get_mut(actor) else{return false};
        if record.native_root.is_some()||!constant_time_eq(record.token.as_bytes(),token.as_bytes()){return false}
        if let Some(old)=record.native_member.as_ref(){return old.key==key&&old.runtime_id==runtime_id&&old.generation==generation&&old.live(false)}
        record.native_member=Some(Arc::new(NativeMemberBinding{key,runtime_id:runtime_id.to_owned(),generation:generation.to_owned(),guard}));true
    }
    pub(crate) fn retire_native_member(&self,key:&crate::session_runtime::types::SessionKey,runtime_id:&str,generation:&str){
        let mut tokens=self.tokens.lock().unwrap_or_else(|e|e.into_inner());
        let actors:Vec<_>=tokens.iter().filter_map(|(actor,r)|r.native_member.as_ref().filter(|m|m.key==*key&&m.runtime_id==runtime_id&&m.generation==generation).map(|_|actor.clone())).collect();
        for actor in &actors{tokens.remove(actor);}
        self.pending.lock().unwrap_or_else(|e|e.into_inner()).retain(|_,p|!actors.contains(&p.caller_session_id));
    }
    pub fn with_timeout(ws_hub: ws_hub::WsHub, timeout: Duration) -> Self {
        Self {
            ws_hub,
            provider_hosts: Arc::new(Mutex::new(HashMap::new())),
            tokens: Arc::new(Mutex::new(HashMap::new())),
            pending: Arc::new(Mutex::new(HashMap::new())),
            control: Arc::default(),
            timeout,
        }
    }
}

#[path = "mcp_provider_phone.rs"]
mod provider_phone;
pub(crate) use provider_phone::OpenCodePhoneHost;

type ProviderHostGuard = Arc<dyn Fn() -> bool + Send + Sync>;
struct ProviderHostScope {
    profile:String,
    provider:crate::session_runtime::types::ProviderId,
    runtime:String,
    generation:String,
    published:std::sync::atomic::AtomicBool,
    registered:Mutex<std::collections::HashSet<String>>,
    guard:ProviderHostGuard,
    phone:Mutex<Option<Arc<provider_phone::ProviderPhone>>>,
}
impl ProviderHostScope {
    fn live(&self)->bool { self.published.load(Ordering::Acquire) && (self.guard)() }
    fn owns(&self,member:&NativeMemberBinding)->bool { member.key.profile==self.profile && member.key.provider==self.provider && member.runtime_id==self.runtime && member.generation==self.generation }
}
pub(crate) struct ProviderHostLease { state:TeamMcpState, token:String, scope:Arc<ProviderHostScope> }
impl ProviderHostLease {
    pub(crate) fn token(&self)->&str { &self.token }
    pub(crate) fn publish(&self){self.scope.published.store(true,Ordering::Release)}
    pub(crate) fn attach_phone_host(&self, host:OpenCodePhoneHost) { *self.scope.phone.lock().unwrap_or_else(|e|e.into_inner())=Some(Arc::new(provider_phone::ProviderPhone::new(host))); }
}
impl Drop for ProviderHostLease {
    fn drop(&mut self){
        self.scope.published.store(false,Ordering::Release);
        if let Some(phone)=self.scope.phone.lock().unwrap_or_else(|e|e.into_inner()).take(){phone.revoke();}
        {let mut hosts=self.state.provider_hosts.lock().unwrap_or_else(|e|e.into_inner());if hosts.get(&self.token).is_some_and(|scope|Arc::ptr_eq(scope,&self.scope)){hosts.remove(&self.token);}}
        let mut tokens=self.state.tokens.lock().unwrap_or_else(|e|e.into_inner());
        let actors:Vec<_>=tokens.iter().filter_map(|(actor,record)|record.native_member.as_ref().filter(|member|self.scope.owns(member)).map(|_|actor.clone())).collect();
        for actor in &actors{tokens.remove(actor);}
        self.state.pending.lock().unwrap_or_else(|e|e.into_inner()).retain(|_,call|!actors.contains(&call.caller_session_id));
    }
}
impl TeamMcpState {
    pub(crate) fn register_provider_host(&self,profile:&str,provider:crate::session_runtime::types::ProviderId,runtime:&str,generation:&str,guard:ProviderHostGuard)->std::io::Result<ProviderHostLease>{
        use std::io::Read as _;
        let mut entropy=[0u8;32];std::fs::File::open("/dev/urandom")?.read_exact(&mut entropy)?;
        let token=hex::encode(entropy);
        let scope=Arc::new(ProviderHostScope{profile:profile.into(),provider,runtime:runtime.into(),generation:generation.into(),published:false.into(),registered:Mutex::new(std::collections::HashSet::new()),guard,phone:Mutex::new(None)});
        self.provider_hosts.lock().unwrap_or_else(|e|e.into_inner()).insert(token.clone(),scope.clone());
        Ok(ProviderHostLease{state:self.clone(),token,scope})
    }
    pub(crate) fn provider_host_ready(&self,profile:&str,provider:crate::session_runtime::types::ProviderId,runtime:&str,generation:&str,directory:&str)->bool{
        self.provider_hosts.lock().unwrap_or_else(|e|e.into_inner()).values().any(|h|h.profile==profile&&h.provider==provider&&h.runtime==runtime&&h.generation==generation&&h.live()&&h.registered.lock().unwrap_or_else(|e|e.into_inner()).contains(directory))
    }
    pub(crate) fn cancel_provider_phone(&self,key:&crate::session_runtime::types::SessionKey,runtime:&str,generation:&str){
        let hosts=self.provider_hosts.lock().unwrap_or_else(|e|e.into_inner());
        for host in hosts.values().filter(|h|h.profile==key.profile&&h.provider==key.provider&&h.runtime==runtime&&h.generation==generation){
            if let Some(phone)=host.phone.lock().unwrap_or_else(|e|e.into_inner()).as_ref(){phone.cancel_session(&key.conversation_id);}
        }
    }
    fn provider_actor(&self,host:&ProviderHostScope,session:&str)->Option<(String,SessionTokenRecord)>{
        if !host.live()||host.registered.lock().unwrap_or_else(|e|e.into_inner()).is_empty(){return None}
        let tokens=self.tokens.lock().unwrap_or_else(|e|e.into_inner());
        let mut matching=tokens.iter().filter(|(_,r)|r.native_member.as_ref().is_some_and(|m|host.owns(m)&&m.key.conversation_id==session&&m.live(false)));
        let (actor,record)=matching.next()?;if matching.next().is_some(){return None} Some((actor.clone(),record.clone()))
    }
}
async fn provider_host_rpc(State(state):State<TeamMcpState>,headers:HeaderMap,Json(req):Json<Value>)->Response{
    let denied=|| (StatusCode::FORBIDDEN,Json(json!({"ok":false}))).into_response();
    if headers.contains_key(axum::http::header::ORIGIN)||!headers.get(axum::http::header::HOST).and_then(|h|h.to_str().ok()).is_some_and(crate::auth::is_loopback_host){return denied()}
    let Some(token)=headers.get("x-agclio-provider-host").and_then(|h|h.to_str().ok()).filter(|v|v.len()==64) else{return denied()};
    let host={let hosts=state.provider_hosts.lock().unwrap_or_else(|e|e.into_inner());hosts.iter().find(|(candidate,_)|constant_time_eq(candidate.as_bytes(),token.as_bytes())).map(|(_,h)|h.clone())};
    let Some(host)=host else{return denied()};
    let action=req["action"].as_str().unwrap_or_default();
    if matches!(action,"phone-catalog"|"phone-call"|"phone-cancel") {
        return provider_phone::dispatch(&host,&req).await;
    }
    if action=="register"{let Some(directory)=req["directory"].as_str().filter(|v|!v.is_empty())else{return denied()};host.registered.lock().unwrap_or_else(|e|e.into_inner()).insert(directory.to_owned());return Json(json!({"ok":true})).into_response()}
    if action=="catalog"&&req["sessionId"].is_null(){return Json(mcp_team_tools_schema(true)).into_response()}
    let Some(session)=req["sessionId"].as_str().filter(|v|!v.is_empty()) else{return denied()};
    let authority=state.provider_actor(&host,session);
    if action=="catalog"{return Json(authority.map(|(_,r)|mcp_team_tools_schema(r.allow_spawn)).unwrap_or_else(||json!({"tools":[]}))).into_response()}
    let Some((actor,record))=authority else{return denied()};
    let mut authorized=HeaderMap::new();
    let Ok(actor_header)=actor.parse::<axum::http::HeaderValue>() else{return denied()};let Ok(token_header)=record.token.parse::<axum::http::HeaderValue>() else{return denied()};
    authorized.insert(TEAM_SESSION_HEADER,actor_header);authorized.insert(TEAM_TOKEN_HEADER,token_header);
    let rpc=match action{
        "call" if req["requestId"].is_string()&&req["name"].is_string()=>json!({"jsonrpc":"2.0","id":req["requestId"],"method":"tools/call","params":{"name":req["name"],"arguments":req["arguments"]}}),
        "cancel" if req["requestId"].is_string()=>json!({"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":req["requestId"]}}),
        _=>return denied(),
    };
    team_mcp(State(state),authorized,Json(rpc)).await
}

pub(super) fn model_routes<S: Clone + Send + Sync + 'static>(state: TeamMcpState) -> Router<S> {
    Router::new()
        .route("/api/mcp/team", post(team_mcp).layer(axum::extract::DefaultBodyLimit::max(64 * 1024)))
        .route("/api/mcp/team/provider", post(provider_host_rpc).layer(axum::extract::DefaultBodyLimit::max(64 * 1024)))
        .with_state(state)
}

pub(super) fn app_routes<S: Clone + Send + Sync + 'static>(state: TeamMcpState) -> Router<S> {
    Router::new()
        .route("/api/local/team/tokens", post(manage_tokens))
        .route("/api/local/team/pending", get(list_pending))
        .route("/api/local/team/respond", post(respond_pending))
        .with_state(state)
}

fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

fn next_request_id() -> String {
    let seq = REQUEST_COUNTER.fetch_add(1, Ordering::Relaxed);
    let ts = now_ms();
    let pid = std::process::id();
    format!("teamreq-{ts}-{pid}-{seq}")
}

fn constant_time_eq(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    let mut diff = 0u8;
    for (&x, &y) in a.iter().zip(b.iter()) {
        diff |= x ^ y;
    }
    diff == 0
}

fn mcp_json_ok(id: Value, result: Value) -> Response {
    (
        StatusCode::OK,
        Json(json!({ "jsonrpc": "2.0", "id": id, "result": result })),
    )
        .into_response()
}

fn mcp_json_ok_with_version(id: Value, protocol_version: &'static str, result: Value) -> Response {
    (
        StatusCode::OK,
        [("mcp-protocol-version", protocol_version)],
        Json(json!({ "jsonrpc": "2.0", "id": id, "result": result })),
    )
        .into_response()
}

fn mcp_http_err(status: StatusCode, id: Value, code: i64, message: &str) -> Response {
    (
        status,
        Json(json!({
            "jsonrpc": "2.0",
            "id": id,
            "error": { "code": code, "message": message }
        })),
    )
        .into_response()
}

fn mcp_json_err(id: Value, code: i64, message: &str) -> Response {
    mcp_http_err(StatusCode::OK, id, code, message)
}

fn mcp_tool_result(
    id: Value,
    text: String,
    structured: Option<Value>,
    is_error: bool,
) -> Response {
    let mut result = json!({
        "content": [{ "type": "text", "text": text }],
        "isError": is_error,
    });
    if let Some(structured_content) = structured
        && !structured_content.is_null()
        && let Some(obj) = result.as_object_mut()
    {
        obj.insert("structuredContent".to_owned(), structured_content);
    }
    mcp_json_ok(id, result)
}

fn authenticate(
    state: &TeamMcpState,
    headers: &HeaderMap,
) -> Option<(String, SessionTokenRecord)> {
    let session_id = headers
        .get(TEAM_SESSION_HEADER)
        .and_then(|v| v.to_str().ok())
        .map(str::trim)
        .filter(|v| !v.is_empty())?;
    let provided_token = headers
        .get(TEAM_TOKEN_HEADER)
        .and_then(|v| v.to_str().ok())
        .map(str::trim)
        .filter(|v| !v.is_empty())?;

    let record = {
        let tokens = state.tokens.lock().unwrap_or_else(|e| e.into_inner());
        tokens.get(session_id).cloned()?
    };

    if constant_time_eq(record.token.as_bytes(), provided_token.as_bytes()) {
        let retired = record.native_root.as_ref().is_some_and(|scope| {
            scope.bound_key().is_some_and(|key| !(scope.guard)(&key, false))
        });
        if retired || record.native_member.as_ref().is_some_and(|member|!member.live(false)) { return None; }
        Some((session_id.to_owned(), record))
    } else {
        None
    }
}

fn mcp_team_instructions(allow_spawn: bool) -> &'static str {
    if allow_spawn {
        concat!(
            "agclio-team: coordinate specialist agents with list_profiles, create_child_agent, ",
            "send_to_agent, get_agent_status, and cancel_agent. Check profile capabilities in list_profiles ",
            "before setting read_only or choosing steer/interrupt delivery. Pass handoff_context for structured ",
            "cross-model handoffs, set a unique idempotency_key for each new child (reuse it after an uncertain ",
            "response to recover the original receipt without starting another child), and wait for automatic ",
            "[Team Child Update] delivery instead of polling get_agent_status in a loop."
        )
    } else {
        concat!(
            "agclio-team: inspect profiles and coordinate existing agents with list_profiles, ",
            "send_to_agent, get_agent_status, and cancel_agent. Check profile capabilities in list_profiles ",
            "before choosing steer or interrupt delivery, and rely on automatic [Team Child Update] delivery ",
            "instead of polling get_agent_status in a loop. Spawning child agents is disabled for this session."
        )
    }
}

fn mcp_team_tools_schema(allow_spawn: bool) -> Value {
    let mut tools = vec![json!({
        "name": "list_profiles",
        "description": "List available agent profiles configured for team orchestration.",
        "annotations": {
            "readOnlyHint": true,
            "destructiveHint": false,
            "idempotentHint": true,
            "openWorldHint": false
        },
        "inputSchema": {
            "type": "object",
            "properties": {
                "provider": {
                    "type": "string",
                    "description": "Optional AgentKind filter (e.g. CODEX, CLAUDE, OPENCODE, DSH, AGY)"
                },
                "include_unavailable": {
                    "type": "boolean",
                    "description": "Whether to include currently unavailable profiles (default false)"
                }
            }
        }
    })];

    if allow_spawn {
        tools.push(json!({
            "name": "create_child_agent",
            "description": "Spawn a new child agent session from a profile with an initial task.",
            "annotations": {
                "readOnlyHint": false,
                "destructiveHint": true,
                "idempotentHint": false,
                "openWorldHint": true
            },
            "inputSchema": {
                "type": "object",
                "properties": {
                    "profile_id": {
                        "type": "string",
                        "description": "Profile identifier returned by list_profiles"
                    },
                    "task": {
                        "type": "string",
                        "description": "Initial task prompt for the child agent"
                    },
                    "name": {
                        "type": "string",
                        "description": "Optional display name for the child agent"
                    },
                    "role_instructions": {
                        "type": "string",
                        "description": "Optional responsibilities for this child. Overrides the profile instructions for this session only."
                    },
                    "handoff_context": {
                        "type": ["string", "object"],
                        "description": "Optional structured handoff context for cross-model delegation (plain string or JSON object with summary, decisions, files, constraints, open_questions)"
                    },
                    "workspace": {
                        "type": "string",
                        "description": "Optional working directory or worktree path"
                    },
                    "worktree_path": {
                        "type": "string",
                        "description": "Alias for workspace: optional working directory or git worktree path"
                    },
                    "idempotency_key": {
                        "type": "string",
                        "pattern": "^[A-Za-z0-9._-]{1,128}$",
                        "description": "Stable key for this dispatch. Reusing it returns the original receipt without starting another child, even after restart."
                    },
                    "read_only": {
                        "type": "boolean",
                        "description": "When true, restricts the child agent to read-only inspection (requires capabilities.read_only = true)"
                    }
                },
                "required": ["profile_id", "task"]
            }
        }));
    }

    tools.push(json!({
        "name": "send_to_agent",
        "description": "Send a message or follow-up instruction to an existing team agent session.",
        "annotations": {
            "readOnlyHint": false,
            "destructiveHint": true,
            "idempotentHint": false,
            "openWorldHint": true
        },
        "inputSchema": {
            "type": "object",
            "properties": {
                "agent_id": {
                    "type": "string",
                    "description": "Target agent session identifier"
                },
                "message": {
                    "type": "string",
                    "description": "Message content to deliver to the agent. Required unless role_instructions is supplied."
                },
                "role_instructions": {
                    "type": "string",
                    "description": "Replace this active descendant's responsibilities for the current team session. An empty string clears them."
                },
                "mode": {
                    "type": "string",
                    "enum": ["steer", "queue", "interrupt"],
                    "description": "Delivery mode (default queue, or steer for a role update). Unsupported steer/interrupt automatically falls back to queue when supported."
                }
            },
            "required": ["agent_id"],
            "anyOf": [{"required": ["message"]}, {"required": ["role_instructions"]}]
        }
    }));

    tools.push(json!({
        "name": "get_agent_status",
        "description": "Retrieve the status and summary of a team agent, or the full team tree when agent_id is omitted.",
        "annotations": {
            "readOnlyHint": true,
            "destructiveHint": false,
            "idempotentHint": true,
            "openWorldHint": false
        },
        "inputSchema": {
            "type": "object",
            "properties": {
                "agent_id": {
                    "type": "string",
                    "description": "Optional target agent session identifier; omit to inspect the whole team tree"
                }
            }
        }
    }));

    tools.push(json!({
        "name": "cancel_agent",
        "description": "Cancel a running team agent session.",
        "annotations": {
            "readOnlyHint": false,
            "destructiveHint": true,
            "idempotentHint": true,
            "openWorldHint": false
        },
        "inputSchema": {
            "type": "object",
            "properties": {
                "agent_id": {
                    "type": "string",
                    "description": "Target agent session identifier"
                },
                "reason": {
                    "type": "string",
                    "description": "Optional cancellation reason"
                }
            },
            "required": ["agent_id"]
        }
    }));

    json!({ "tools": tools })
}

fn is_known_tool(name: &str) -> bool {
    matches!(
        name,
        "list_profiles"
            | "create_child_agent"
            | "send_to_agent"
            | "get_agent_status"
            | "cancel_agent"
    )
}

struct PendingCleanupGuard {
    pending: Arc<Mutex<HashMap<String, PendingToolCall>>>,
    request_id: String,
}

impl Drop for PendingCleanupGuard {
    fn drop(&mut self) {
        let mut pending = self.pending.lock().unwrap_or_else(|e| e.into_inner());
        pending.remove(&self.request_id);
    }
}

pub async fn team_mcp(
    State(state): State<TeamMcpState>,
    headers: HeaderMap,
    Json(req): Json<Value>,
) -> Response {
    let method = req.get("method").and_then(Value::as_str).unwrap_or("");
    let id = req.get("id").cloned();

    if headers.contains_key(axum::http::header::ORIGIN) {
        return mcp_http_err(
            StatusCode::FORBIDDEN,
            id.unwrap_or(Value::Null),
            -32001,
            "Browser origins are not accepted",
        );
    }
    if let Some(host_val) = headers.get(axum::http::header::HOST) {
        if !host_val.to_str().is_ok_and(crate::auth::is_loopback_host) {
            return mcp_http_err(
                StatusCode::FORBIDDEN,
                id.unwrap_or(Value::Null),
                -32001,
                "Non-loopback Host header is not accepted",
            );
        }
    }

    if id.is_none() || method.starts_with("notifications/") {
        if method == "notifications/cancelled" {
            if let Some((caller_session_id, _)) = authenticate(&state, &headers) {
                if let Some(cancel_id) = req
                    .get("params")
                    .and_then(|p| p.get("requestId"))
                    .filter(|v| !v.is_null())
                {
                    let cancelled = {
                        let mut pending = state.pending.lock().unwrap_or_else(|e| e.into_inner());
                        let keys: Vec<String> = pending
                            .iter()
                            .filter(|(_, call)| {
                                call.caller_session_id == caller_session_id
                                    && call.jsonrpc_id.as_ref() == Some(cancel_id)
                            })
                            .map(|(k, _)| k.clone())
                            .collect();
                        keys.into_iter()
                            .filter_map(|k| pending.remove(&k))
                            .collect::<Vec<_>>()
                    };
                    for mut call in cancelled {
                        if let Some(tx) = call.tx.take() {
                            let _ = tx.send(TeamToolReply {
                                ok: false,
                                text: "Team tool request cancelled by client".to_owned(),
                                structured: Some(json!({ "cancelled": true })),
                            });
                        }
                    }
                }
            }
        }
        return StatusCode::ACCEPTED.into_response();
    }
    let id = id.unwrap_or(Value::Null);

    let Some((caller_session_id, session)) = authenticate(&state, &headers) else {
        return mcp_http_err(
            StatusCode::UNAUTHORIZED,
            id,
            -32001,
            "Unauthorized team MCP session",
        );
    };
    let protocol_version = negotiate_mcp_protocol_version(&req, &headers);

    if method == "initialize" {
        if let Some(scope) = &session.native_root { scope.connected.store(true, Ordering::Release); }
    }
    match method {
        "initialize" => mcp_json_ok_with_version(
            id,
            protocol_version,
            json!({
                "protocolVersion": protocol_version,
                "capabilities": { "tools": {} },
                "serverInfo": { "name": "agclio-team", "version": "1.0.0" },
                "instructions": mcp_team_instructions(session.allow_spawn),
            }),
        ),
        "ping" => mcp_json_ok(id, json!({})),
        "tools/list" => mcp_json_ok(id, mcp_team_tools_schema(session.allow_spawn)),
        "tools/call" => {
            let params = req.get("params").cloned().unwrap_or_else(|| json!({}));
            let tool_name = params
                .get("name")
                .and_then(Value::as_str)
                .unwrap_or("")
                .trim()
                .to_owned();
            let arguments = params
                .get("arguments")
                .cloned()
                .unwrap_or_else(|| json!({}));

            if !is_known_tool(&tool_name) {
                return mcp_tool_result(id, format!("Unknown tool: {tool_name}"), None, true);
            }
            if tool_name == "create_child_agent" && !session.allow_spawn {
                return mcp_tool_result(
                    id,
                    "create_child_agent is disabled for this session".to_owned(),
                    None,
                    true,
                );
            }

            let native_root = if let Some(scope) = session.native_root.as_ref() {
                let requires_write = matches!(tool_name.as_str(), "create_child_agent" | "send_to_agent");
                let Some(key) = scope.bound_key().filter(|key| (scope.guard)(key, requires_write)) else {
                    return mcp_tool_result(id, "The native team caller is not bound or permitted for this operation.".to_owned(), None, true);
                };
                Some(json!({ "key": key, "generation": scope.generation }))
            } else if let Some(member)=session.native_member.as_ref(){
                let write=matches!(tool_name.as_str(),"create_child_agent"|"send_to_agent");
                if !member.live(write){return mcp_tool_result(id,"The native team member is not live or permitted for this operation.".to_owned(),None,true)}
                Some(member.receipt())
            } else { None };

            if tool_name == "send_to_agent" {
                if let (Some(binding),Some(plane))=(native_root.as_ref(),state.control.get().and_then(|weak|weak.upgrade())) {
                    let current={
                        let tokens=state.tokens.lock().unwrap_or_else(|e|e.into_inner());
                        tokens.get(&caller_session_id).is_some_and(|r|
                            session.native_root.as_ref().is_none_or(|scope|r.native_root.as_ref().is_some_and(|owned|Arc::ptr_eq(owned,scope))) &&
                            session.native_member.as_ref().is_none_or(|scope|r.native_member.as_ref().is_some_and(|owned|Arc::ptr_eq(owned,scope))))
                    };
                    if !current {return mcp_tool_result(id,"The native team caller has retired.".to_owned(),None,true);}
                    if let Some(reply)=super::team_control::direct_mail::try_send_native_mail(&plane,binding,&arguments).await {
                        return mcp_tool_result(id,reply.text,reply.structured,!reply.ok);
                    }
                }
            }

            let request_id = next_request_id();
            let created_at_ms = now_ms();
            let (tx, rx) = oneshot::channel::<TeamToolReply>();

            {
                // Drop/revoke uses the same locks in this order. A request authenticated just
                // before a native owner retires cannot enter the queue afterward.
                let tokens = state.tokens.lock().unwrap_or_else(|e| e.into_inner());
                if let Some(scope) = session.native_root.as_ref()
                    && !tokens.get(&caller_session_id).and_then(|r| r.native_root.as_ref())
                        .is_some_and(|owned| Arc::ptr_eq(owned, scope))
                {
                    return mcp_tool_result(id, "The native team caller has retired.".to_owned(), None, true);
                }
                if let Some(member)=session.native_member.as_ref() && !tokens.get(&caller_session_id).and_then(|r|r.native_member.as_ref()).is_some_and(|owned|Arc::ptr_eq(owned,member)) {return mcp_tool_result(id,"The native team member has retired.".to_owned(),None,true)}
                let mut pending = state.pending.lock().unwrap_or_else(|e| e.into_inner());
                pending.insert(
                    request_id.clone(),
                    PendingToolCall {
                        request_id: request_id.clone(),
                        jsonrpc_id: Some(id.clone()),
                        caller_session_id: caller_session_id.clone(),
                        tool: tool_name.clone(),
                        arguments: arguments.clone(),
                        native_root: native_root.clone(),
                        created_at_ms,
                        tx: Some(tx),
                    },
                );
            }

            let cleanup = PendingCleanupGuard {
                pending: state.pending.clone(),
                request_id: request_id.clone(),
            };

            let mut event = json!({
                "type": "team_mcp_request",
                "request_id": request_id,
                "caller_session_id": caller_session_id,
                "tool": tool_name,
                "arguments": arguments,
            });
            if let Some(owner) = native_root {
                event["native_root"] = owner;
            }
            state.ws_hub.broadcast(&event);

            let awaited = tokio::time::timeout(state.timeout, rx).await;
            drop(cleanup);

            match awaited {
                Ok(Ok(reply)) => mcp_tool_result(id, reply.text, reply.structured, !reply.ok),
                Ok(Err(_)) => mcp_tool_result(
                    id,
                    "Team tool request closed before a response was delivered".to_owned(),
                    None,
                    true,
                ),
                Err(_) => mcp_tool_result(
                    id,
                    format!(
                        "Team tool '{tool_name}' timed out after {}s",
                        state.timeout.as_secs()
                    ),
                    None,
                    true,
                ),
            }
        }
        _ => mcp_json_err(id, -32601, "Method not found"),
    }
}

#[derive(Deserialize)]
struct TokenRequest {
    action: String,
    session_id: String,
    #[serde(default)]
    token: Option<String>,
    #[serde(default)]
    depth: u32,
    #[serde(default = "default_allow_spawn")]
    allow_spawn: bool,
}

fn default_allow_spawn() -> bool {
    true
}

async fn manage_tokens(
    State(state): State<TeamMcpState>,
    Json(req): Json<TokenRequest>,
) -> Response {
    let session_id = req.session_id.trim();
    if session_id.is_empty() {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({ "ok": false, "error": "session_id is required" })),
        )
            .into_response();
    }

    match req.action.trim() {
        "register" => {
            let Some(token) = req
                .token
                .as_deref()
                .map(str::trim)
                .filter(|t| !t.is_empty())
            else {
                return (
                    StatusCode::BAD_REQUEST,
                    Json(json!({ "ok": false, "error": "token is required for register" })),
                )
                    .into_response();
            };
            let mut tokens = state.tokens.lock().unwrap_or_else(|e| e.into_inner());
            if tokens.get(session_id).is_some_and(|record| record.native_root.is_some()||record.native_member.is_some()) {
                return (StatusCode::CONFLICT, Json(json!({ "ok": false, "error": "Native team root is owned by SessionRuntime" }))).into_response();
            }
            tokens.insert(
                session_id.to_owned(),
                SessionTokenRecord {
                    token: token.to_owned(),
                    depth: req.depth,
                    allow_spawn: req.allow_spawn,
                    native_root: None,
                    native_member: None,
                },
            );
            (
                StatusCode::OK,
                Json(json!({
                    "ok": true,
                    "success": true,
                    "session_id": session_id,
                })),
            )
                .into_response()
        }
        "revoke" => {
            let mut tokens = state.tokens.lock().unwrap_or_else(|e| e.into_inner());
            if tokens.remove(session_id).is_some() {
                let mut pending = state.pending.lock().unwrap_or_else(|e| e.into_inner());
                pending.retain(|_, call| call.caller_session_id != session_id);
            }
            (
                StatusCode::OK,
                Json(json!({
                    "ok": true,
                    "success": true,
                    "session_id": session_id,
                })),
            )
                .into_response()
        }
        _ => (
            StatusCode::BAD_REQUEST,
            Json(json!({
                "ok": false,
                "error": "Unsupported action; expected 'register' or 'revoke'",
            })),
        )
            .into_response(),
    }
}

async fn list_pending(State(state): State<TeamMcpState>) -> Response {
    let mut items: Vec<(u64, String, Value)> = {
        let pending = state.pending.lock().unwrap_or_else(|e| e.into_inner());
        pending
            .values()
            .map(|entry| {
                let mut pending = json!({
                    "request_id": entry.request_id,
                    "caller_session_id": entry.caller_session_id,
                    "tool": entry.tool,
                    "arguments": entry.arguments,
                    "created_at_ms": entry.created_at_ms,
                });
                if let Some(owner) = entry.native_root.as_ref() {
                    pending["native_root"] = owner.clone();
                }
                (entry.created_at_ms, entry.request_id.clone(), pending)
            })
            .collect()
    };
    items.sort_by(|a, b| a.0.cmp(&b.0).then_with(|| a.1.cmp(&b.1)));
    let requests: Vec<Value> = items.into_iter().map(|(_, _, val)| val).collect();

    (
        StatusCode::OK,
        Json(json!({
            "ok": true,
            "success": true,
            "requests": requests,
        })),
    )
        .into_response()
}

#[derive(Deserialize)]
struct RespondRequest {
    request_id: String,
    #[serde(default = "default_reply_ok")]
    ok: bool,
    #[serde(default)]
    text: String,
    #[serde(default)]
    structured: Option<Value>,
}

fn default_reply_ok() -> bool {
    true
}

async fn respond_pending(
    State(state): State<TeamMcpState>,
    Json(req): Json<RespondRequest>,
) -> Response {
    let request_id = req.request_id.trim();
    let entry = {
        let mut pending = state.pending.lock().unwrap_or_else(|e| e.into_inner());
        pending.remove(request_id)
    };

    if let Some(mut pending_call) = entry
        && let Some(tx) = pending_call.tx.take()
        && tx
            .send(TeamToolReply {
                ok: req.ok,
                text: req.text,
                structured: req.structured,
            })
            .is_ok()
    {
        return (
            StatusCode::OK,
            Json(json!({ "ok": true, "success": true })),
        )
            .into_response();
    }

    (
        StatusCode::NOT_FOUND,
        Json(json!({ "ok": false, "error": "Pending request not found" })),
    )
        .into_response()
}

#[cfg(test)]
#[path = "mcp_team_tests.rs"]
mod tests;

