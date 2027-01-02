//! Scoped device-tool MCP for providers without native client-tool callbacks.
//! Phone and browser have separate host transports under the same real native owner/turn lease.
use super::{
    DeviceCapability, HostRequest, HostRequests, ProviderId, SessionKey, valid_conversation_id, valid_profile,
};
use axum::{
    Json, Router,
    extract::State,
    http::{HeaderMap, StatusCode},
    response::{IntoResponse, Response},
    routing::post,
};
use serde_json::{Value, json};
use std::{
    collections::{HashMap, HashSet},
    io::Read,
    net::SocketAddr,
    sync::{
        Arc, Mutex, OnceLock, Weak,
        atomic::{AtomicBool, AtomicU64, Ordering},
    },
};
use tokio::sync::watch;

pub(crate) const PHONE_MCP_INSTRUCTIONS: &str = "Phone control workflow:\n\
- Discover: if the Android tools are not listed, use the advertised agclio_phone discovery/call tool or native tool search. For background phone work, use android_display(action=start) yourself when advertised, launch the app there, then stop your display when done unless asked to keep it. Never fall back to main on failure. Use the UI tools for screen reading and actions; never substitute Shizuku, ADB or shell commands.\n\
- Start: open a known app/link directly via android_launch_app or android_open_intent (required first when the secondary display is empty); otherwise call android_get_ui_tree(compact=true).\n\
- Read: use android_screenshot for visual details (pass its frame_id with image_coordinates=true for pixel taps/swipes/drags, or frame_id on android_scroll; pass include_final_screenshot=true on supported actions for one-turn visual feedback), android_get_status for display mode and screen state, android_list_apps to find package names.\n\
- Act: chain same-screen steps with android_batch; use single actions for navigation, android_drag for continuous multi-step drags on the selected display, and back via android_global_action(action=\"back\") or android_press_key(key=\"BACK\").\n\
- Continue: reuse the latest compact snapshot and fresh element ids for the next step or batch. For a continuous drag, pass the gesture_id from down to move, up or cancel.\n\
- Memory: saved app notes appear automatically on launch; use android_app_note(action=\"save\") only for reusable navigation paths, direct intents, or recurring quirks.\n\
- Finish: for a final text check, pass expected_text with include_final_snapshot=false. On [screen_changed_look_again], [stale_element], [duplicate_scroll_on_frame] or [human_touch_interrupt], re-read the screen before retrying. On pause, stop or unconfirmed outcome, report progress without replaying.";

type OwnerGuard = Arc<dyn Fn(&SessionKey) -> bool + Send + Sync>;
const SCOPE_HEADER: &str = "x-agclio-phone-scope";
const MCP_PATH: &str = "/api/local/phone/mcp";
const UNKNOWN: &str = "Device tool unavailable or outcome unconfirmed. Stop and do not replay.";

#[derive(Default)]
pub(super) struct PhoneMcpRegistry {
    url: OnceLock<String>,
    scopes: Mutex<HashMap<String, Weak<Scope>>>,
}

struct Scope {
    profile: String,
    provider: ProviderId,
    runtime: String,
    generation: String,
    capabilities: &'static [DeviceCapability],
    url: String,
    token: String,
    key: Mutex<Option<SessionKey>>,
    guard: OwnerGuard,
    revoked: AtomicBool,
    next_turn: AtomicU64,
    turn: watch::Sender<Option<Turn>>,
    calls: Mutex<(u64, HashSet<String>)>,
}

#[derive(Clone, PartialEq, Eq)]
struct Turn {
    sequence: u64,
    id: String,
}

/// Lifetime belongs to the provider's native session/process; never persist or log its token.
#[derive(Clone)]
pub(crate) struct PhoneGrant(Arc<GrantHandle>);

struct GrantHandle(Arc<Scope>);

impl Drop for GrantHandle {
    fn drop(&mut self) {
        self.0.revoked.store(true, Ordering::Release);
        self.0.turn.send_replace(None);
    }
}

pub(crate) struct PhoneTurnLease {
    scope: Arc<Scope>,
    sequence: u64,
}

impl PhoneGrant {
    pub(crate) fn token(&self) -> &str {
        &self.0.0.token
    }
    pub(crate) fn url(&self) -> &str {
        &self.0.0.url
    }

    pub(crate) fn bind(&self, key: &SessionKey) -> bool {
        let s = &self.0.0;
        if s.revoked.load(Ordering::Acquire)
            || key.profile != s.profile
            || key.provider != s.provider
            || !valid_conversation_id(&key.conversation_id)
            || !(s.guard)(key)
        {
            return false;
        }
        let mut bound = s.key.lock().unwrap_or_else(|e| e.into_inner());
        if s.revoked.load(Ordering::Acquire) {
            return false;
        }
        match bound.as_ref() {
            Some(previous) => previous == key,
            None => {
                *bound = Some(key.clone());
                true
            }
        }
    }

    /// Acquire at a genuine native prompt/turn receipt, not at an optimistic UI event.
    pub(crate) fn begin_turn(&self, turn_id: &str) -> Option<PhoneTurnLease> {
        let s = &self.0.0;
        let key = s.key.lock().unwrap_or_else(|e| e.into_inner()).clone()?;
        if !valid_conversation_id(turn_id) || s.revoked.load(Ordering::Acquire) || !(s.guard)(&key)
        {
            return None;
        }
        let sequence = s.next_turn.fetch_add(1, Ordering::Relaxed);
        if !s.turn.send_if_modified(|current| {
            if current.is_some() || s.revoked.load(Ordering::Acquire) {
                return false;
            }
            *current = Some(Turn {
                sequence,
                id: turn_id.to_owned(),
            });
            true
        }) {
            return None;
        }
        Some(PhoneTurnLease {
            scope: s.clone(),
            sequence,
        })
    }

    pub(crate) fn revoke_turn(&self) {
        self.0.0.turn.send_replace(None);
    }

    pub(crate) fn revoke(&self) {
        self.0.0.revoked.store(true, Ordering::Release);
        self.revoke_turn();
    }
}

impl Drop for PhoneTurnLease {
    fn drop(&mut self) {
        self.scope.turn.send_if_modified(|current| {
            if current
                .as_ref()
                .is_some_and(|turn| turn.sequence == self.sequence)
            {
                *current = None;
                true
            } else {
                false
            }
        });
    }
}

impl HostRequests {
    /// The only unauthenticated-by-app-header endpoint here is scoped by the native private token.
    /// The listener is loopback-only, separate from the protected host ticket/connection.
    pub(crate) fn phone_model_routes<S: Clone + Send + Sync + 'static>(
        &self,
        address: SocketAddr,
    ) -> Router<S> {
        if !self.has_android_binding() || !address.ip().is_loopback() || address.port() == 0 {
            return Router::new();
        }
        let url = format!("http://{address}{MCP_PATH}");
        if self.inner.phone_mcp.url.get_or_init(|| url.clone()) != &url {
            return Router::new();
        }
        Router::new()
            .route(MCP_PATH, post(rpc))
            .with_state(self.clone())
    }

    /// A provider may prepare a grant before native session/new, but cannot execute until bound.
    /// The runtime/generation and guard are supplied by the confirmed native adapter.
    pub(crate) fn phone_grant(
        &self,
        profile: &str,
        provider: ProviderId,
        runtime: &str,
        generation: &str,
        guard: OwnerGuard,
    ) -> Option<PhoneGrant> {
        self.grant_devices(profile, provider, runtime, generation, guard, &[DeviceCapability::Phone])
    }

    /// Native adapters with the scoped MCP transport can advertise both independent catalogs.
    /// The grant authenticates the provider/session, never the host's phone or browser readiness.
    pub(crate) fn device_grant(
        &self,
        profile: &str,
        provider: ProviderId,
        runtime: &str,
        generation: &str,
        guard: OwnerGuard,
    ) -> Option<PhoneGrant> {
        self.grant_devices(profile, provider, runtime, generation, guard,
            &[DeviceCapability::Phone, DeviceCapability::Browser])
    }

    fn grant_devices(
        &self,
        profile: &str,
        provider: ProviderId,
        runtime: &str,
        generation: &str,
        guard: OwnerGuard,
        capabilities: &'static [DeviceCapability],
    ) -> Option<PhoneGrant> {
        if !self.has_android_binding()
            || !valid_profile(profile)
            || !valid_conversation_id(runtime)
            || !valid_conversation_id(generation)
        {
            return None;
        }
        let registry = &self.inner.phone_mcp;
        let url = registry.url.get()?.clone();
        let mut random = [0; 32];
        std::fs::File::open("/dev/urandom")
            .ok()?
            .read_exact(&mut random)
            .ok()?;
        let token = hex::encode(random);
        let scope = Arc::new(Scope {
            profile: profile.into(),
            provider,
            runtime: runtime.into(),
            generation: generation.into(),
            capabilities,
            url,
            token: token.clone(),
            key: Mutex::new(None),
            guard,
            revoked: AtomicBool::new(false),
            next_turn: AtomicU64::new(1),
            turn: watch::channel(None).0,
            calls: Mutex::new((0, HashSet::new())),
        });
        let mut scopes = registry.scopes.lock().unwrap_or_else(|e| e.into_inner());
        scopes.retain(|_, value| value.strong_count() != 0);
        scopes.insert(token, Arc::downgrade(&scope));
        Some(PhoneGrant(Arc::new(GrantHandle(scope))))
    }

    /// Native callbacks call this only after confirming ownership and the live turn.
    /// Their own native cancellation signal must drop the future when that turn ends.
    pub(crate) async fn phone_call_owned(
        &self,
        key: &SessionKey,
        runtime: &str,
        generation: &str,
        turn_id: &str,
        tool: &str,
        args: Value,
    ) -> Option<Value> {
        self.device_call_owned(DeviceCapability::Phone, key, runtime, generation, turn_id, tool, args).await
    }

    pub(crate) async fn device_call_owned(
        &self,
        capability: DeviceCapability,
        key: &SessionKey,
        runtime: &str,
        generation: &str,
        turn_id: &str,
        tool: &str,
        args: Value,
    ) -> Option<Value> {
        if !self.has_android_binding()
            || !valid_profile(&key.profile)
            || !valid_conversation_id(&key.conversation_id)
            || !valid_conversation_id(runtime)
            || !valid_conversation_id(generation)
            || !valid_conversation_id(turn_id)
            || !args.is_object()
        {
            return None;
        }
        self.device_call(capability, HostRequest {
            provider: key.provider,
            profile: key.profile.clone(),
            runtime_id: Some(runtime.to_owned()),
            conversation_id: Some(key.conversation_id.clone()),
            kind: capability.kind().into(),
            intent: json!({"generation":generation,"turnId":turn_id,"tool":tool,"args":args}),
        })
        .await
    }
}

fn result(id: Value, value: Value) -> Response {
    Json(json!({"jsonrpc":"2.0","id":id,"result":value})).into_response()
}

fn error(id: Value, code: i32, message: &str) -> Response {
    Json(json!({"jsonrpc":"2.0","id":id,"error":{"code":code,"message":message}})).into_response()
}

fn unavailable() -> Value {
    json!({"isError":true,"content":[{"type":"text","text":UNKNOWN}]})
}

/// The Android socket receipt stays native (including binary frames); only the MCP adapter
/// converts the image data URL at its protocol boundary.
pub(crate) fn phone_mcp_result(mut value: Value) -> Option<Value> {
    let Value::Array(mut content) = value["content"].take() else {
        return None;
    };
    if content.is_empty() {
        return None;
    }
    for item in &mut content {
        match item["type"].as_str()? {
            "text" if item["text"].is_string() => {}
            "inputImage" => {
                let data = item["imageUrl"]
                    .as_str()?
                    .strip_prefix("data:image/jpeg;base64,")?;
                if data.is_empty() {
                    return None;
                }
                *item = json!({"type":"image","mimeType":"image/jpeg","data":data});
            }
            _ => return None,
        }
    }
    Some(json!({"isError":value["isError"] == true,"content":content}))
}

/// A catalog belongs to its live host link and profile. Never route by a guessed prefix.
fn scoped_catalog(host: &HostRequests, scope: &Scope) -> Vec<(DeviceCapability, Value)> {
    let mut tools = Vec::new();
    let mut counts = HashMap::<String, usize>::new();
    for capability in scope.capabilities.iter().copied() {
        let live = host.device_catalog_now(capability, &scope.profile);
        let catalog = match capability {
            DeviceCapability::Phone => super::phone_catalog_with_discovery(live),
            DeviceCapability::Browser => super::browser_catalog_with_discovery(live),
        };
        if let Value::Array(catalog) = catalog {
            for item in catalog {
                if let Some(name) = item["name"].as_str().filter(|name| !name.is_empty()) {
                    *counts.entry(name.to_owned()).or_default() += 1;
                    tools.push((capability, item));
                }
            }
        }
    }
    // A name advertised by both links is ambiguous. Don't guess which host owns it.
    tools.retain(|(_, item)| item["name"].as_str().and_then(|name| counts.get(name)) == Some(&1));
    tools
}

fn scoped_instructions(host: &HostRequests, scope: &Scope) -> String {
    if scope.capabilities == [DeviceCapability::Phone] {
        return PHONE_MCP_INSTRUCTIONS.to_owned();
    }
    super::device_discovery_instructions(
        host.device_catalog_now(DeviceCapability::Phone, &scope.profile).is_some()
    )
}

async fn call(host: &HostRequests, scope: &Scope, id: &Value, params: &Value) -> Option<Value> {
    let tool = params["name"].as_str()?;
    let args = params
        .get("arguments")
        .cloned()
        .unwrap_or_else(|| json!({}));
    let key = scope
        .key
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .clone()?;
    let mut signal = scope.turn.subscribe();
    let active = signal.borrow_and_update().clone()?;
    if scope.revoked.load(Ordering::Acquire) || !(scope.guard)(&key) {
        return None;
    }
    let catalog = scoped_catalog(host, scope);
    let capability = catalog.iter().find(|(_, spec)| spec["name"].as_str() == Some(tool))?.0;
    // A duplicate HTTP request must not replay a potentially completed operation.
    // Keep receipt identity only for this native turn, not as a global provider limit.
    if !(id.is_number() || id.is_string()) {
        return None;
    }
    {
        let mut calls = scope.calls.lock().unwrap_or_else(|e| e.into_inner());
        if calls.0 != active.sequence {
            if calls.0 > active.sequence {
                return None;
            }
            calls.0 = active.sequence;
            calls.1.clear();
        }
        if !calls.1.insert(id.to_string()) {
            return None;
        }
    }
    // Exclude ambiguous catalog names from discovery as well as direct calls.
    // A cold host retains the discovery entry, not any invented tool schema.
    let live = || host.device_catalog_now(capability, &scope.profile).map(|_| Value::Array(
        catalog.into_iter().filter_map(|(owner, spec)| {
            (owner == capability && spec["name"] != super::PHONE_DISCOVERY &&
                spec["name"] != super::BROWSER_DISCOVERY).then_some(spec)
        }).collect()
    ));
    let request = super::resolve_device_request(capability, live, tool, args)?;
    let value = match request {
        super::PhoneDiscoveryRequest::Reply(reply) => reply,
        super::PhoneDiscoveryRequest::Call(tool, args) => tokio::select! {
            biased;
            _ = signal.changed() => return None,
            value = host.device_call_owned(capability,&key,&scope.runtime,&scope.generation,&active.id,&tool,args) => value?,
        },
    };
    if scope.revoked.load(Ordering::Acquire)
        || !(scope.guard)(&key)
        || signal.borrow().as_ref() != Some(&active)
    {
        return None;
    }
    phone_mcp_result(value)
}

async fn rpc(
    State(host): State<HostRequests>,
    headers: HeaderMap,
    Json(req): Json<Value>,
) -> Response {
    let denied = || StatusCode::FORBIDDEN.into_response();
    if headers.contains_key(axum::http::header::ORIGIN)
        || !headers
            .get(axum::http::header::HOST)
            .and_then(|value| value.to_str().ok())
            .is_some_and(crate::auth::is_loopback_host)
    {
        return denied();
    }
    let Some(token) = headers
        .get(SCOPE_HEADER)
        .and_then(|value| value.to_str().ok())
        .filter(|value| value.len() == 64)
    else {
        return denied();
    };
    let grant = host
        .inner
        .phone_mcp
        .scopes
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .get(token)
        .and_then(Weak::upgrade);
    let Some(scope) = grant.filter(|s| !s.revoked.load(Ordering::Acquire)) else {
        return denied();
    };
    let id = req["id"].clone();
    if req["jsonrpc"] != "2.0" || !req["method"].is_string() {
        return error(id, -32600, "Invalid Request");
    }
    let method = req["method"].as_str().unwrap();
    if req.get("id").is_none() {
        // Notifications never execute tools; normal MCP initialized notifications have no reply.
        return StatusCode::ACCEPTED.into_response();
    }
    if !(id.is_string() || id.is_number()) {
        return error(id, -32600, "Invalid Request id");
    }
    let bound = scope.key.lock().unwrap_or_else(|e| e.into_inner()).clone();
    if bound.as_ref().is_some_and(|key| !(scope.guard)(key)) {
        return denied();
    }
    match method {
        "initialize" => {
            let version = crate::services::mcp_protocol::negotiate_phone_mcp_version(&req);
            result(
                id,
                json!({"protocolVersion":version,"capabilities":{"tools":{}},"serverInfo":{"name":"agclio-phone","version":"1"},"instructions":scoped_instructions(&host,&scope)}),
            )
        }
        "ping" => result(id, json!({})),
        "tools/list" => {
            let tools: Vec<Value> = scoped_catalog(&host, &scope).into_iter().map(|(_, mut spec)| {
                // AGY ACP >= 1.5.26 loads client-provided MCP tools lazily by default.
                // Keep only our existing small discovery entry points directly visible
                // using the upstream per-tool hint. Live tool schemas remain lazy;
                // this does not change the host readiness or scoped turn authority.
                if matches!(spec["name"].as_str(), Some(super::PHONE_DISCOVERY | super::BROWSER_DISCOVERY)) {
                    spec["_meta"]["antigravity/alwaysLoad"] = json!(true);
                }
                spec
            }).collect();
            result(id, json!({"tools":tools}))
        }
        "tools/call" => {
            let value = call(&host, &scope, &id, &req["params"])
                .await
                .unwrap_or_else(unavailable);
            result(id, value)
        }
        _ => error(id, -32601, "Method not found"),
    }
}
