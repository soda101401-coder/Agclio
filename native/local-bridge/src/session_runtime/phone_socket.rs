//! Android host tool sockets. Phone and browser share framing, never connection state.
use super::{HostRequest, HostRequests};
use super::super::work_admission::WorkLease;
use axum::{
    Json, Router,
    extract::{
        State,
        ws::{Message, WebSocket, WebSocketUpgrade},
    },
    http::{HeaderMap, StatusCode},
    response::{IntoResponse, Response},
    routing::{get, post},
};
use base64::{Engine, engine::general_purpose::STANDARD};
use serde_json::{Value, json};
use std::{
    collections::HashMap,
    io::Read,
    sync::{
        Arc, Mutex,
        atomic::{AtomicBool, AtomicU64, Ordering},
    },
    time::{Duration, Instant},
};
use tokio::{
    sync::{mpsc, oneshot, watch},
    time::timeout,
};

const PHONE_CALL_LIMIT: Duration = Duration::from_secs(150);
// Browser handoffs preserve the existing ten-minute user interaction window.
const BROWSER_CALL_LIMIT: Duration = Duration::from_secs(615);
const MAX_FRAME: usize = 16 * 1024 * 1024;

pub(super) fn routes() -> Router<HostRequests> {
    Router::new()
        .route("/api/local/phone/ticket", post(ticket))
        .route("/api/local/phone/ws", get(upgrade))
        .route("/api/local/browser/ticket", post(browser_ticket))
        .route("/api/local/browser/ws", get(browser_upgrade))
}

struct Ticket {
    token: String,
    profile: String,
    issued: Instant,
    claimed: bool,
}

struct Link {
    profile: String,
    tools: Value,
    tx: mpsc::Sender<Call>,
    next_browser_call: AtomicU64,
    cancel_browser_call: mpsc::UnboundedSender<u64>,
}

struct Call {
    id: u64,
    browser_cancelled: Option<Arc<AtomicBool>>,
    request: HostRequest,
    reply: oneshot::Sender<Value>,
    work: WorkLease,
}

struct BrowserPending {
    internal_id: u64,
    reply: oneshot::Sender<Value>,
    _work: WorkLease,
    cancelled: bool,
}

// Dropping an owning adapter future revokes only that browser command.
struct BrowserCallCancel {
    id: u64,
    tx: mpsc::UnboundedSender<u64>,
    cancelled: Arc<AtomicBool>,
    active: bool,
}

impl Drop for BrowserCallCancel {
    fn drop(&mut self) {
        if self.active {
            self.cancelled.store(true, Ordering::Release);
            let _ = self.tx.send(self.id);
        }
    }
}

pub(super) struct DeviceSocket {
    ticket: Mutex<Option<Ticket>>,
    active: watch::Sender<Option<Arc<Link>>>,
}

impl Default for DeviceSocket {
    fn default() -> Self {
        Self {
            ticket: Mutex::new(None),
            active: watch::channel(None).0,
        }
    }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub(crate) enum DeviceCapability {
    Phone,
    Browser,
}

impl DeviceCapability {
    pub(crate) fn kind(self) -> &'static str {
        match self {
            Self::Phone => "androidPhone",
            Self::Browser => "androidBrowser",
        }
    }

    fn call_limit(self) -> Duration {
        match self {
            Self::Phone => PHONE_CALL_LIMIT,
            Self::Browser => BROWSER_CALL_LIMIT,
        }
    }

    fn ticket_header(self) -> &'static str {
        match self {
            Self::Phone => "x-agclio-phone-ticket",
            Self::Browser => "x-agclio-browser-ticket",
        }
    }

    fn socket(self, host: &HostRequests) -> &DeviceSocket {
        match self {
            Self::Phone => &host.inner.phone,
            Self::Browser => &host.inner.browser,
        }
    }
}

async fn ticket(
    State(host): State<HostRequests>,
    headers: HeaderMap,
    Json(body): Json<Value>,
) -> Response {
    issue_ticket(host, headers, body, DeviceCapability::Phone)
}

async fn browser_ticket(
    State(host): State<HostRequests>,
    headers: HeaderMap,
    Json(body): Json<Value>,
) -> Response {
    issue_ticket(host, headers, body, DeviceCapability::Browser)
}

fn issue_ticket(
    host: HostRequests,
    headers: HeaderMap,
    body: Value,
    capability: DeviceCapability,
) -> Response {
    if !host.has_android_binding() || !host.authorized(&headers) {
        return StatusCode::FORBIDDEN.into_response();
    }
    let Some(profile) = body["profile"].as_str().filter(|s| super::valid_profile(s)) else {
        return StatusCode::BAD_REQUEST.into_response();
    };
    let mut bytes = [0; 32];
    if std::fs::File::open("/dev/urandom")
        .and_then(|mut f| f.read_exact(&mut bytes))
        .is_err()
    {
        return StatusCode::INTERNAL_SERVER_ERROR.into_response();
    }
    let token = hex::encode(bytes);
    let channel = capability.socket(&host);
    *channel.ticket.lock().unwrap() = Some(Ticket {
        token: token.clone(),
        profile: profile.into(),
        issued: Instant::now(),
        claimed: false,
    });
    Json(json!({"success":true,"ticket":token})).into_response()
}

async fn upgrade(
    State(host): State<HostRequests>,
    headers: HeaderMap,
    ws: WebSocketUpgrade,
) -> Response {
    upgrade_socket(host, headers, ws, DeviceCapability::Phone)
}

async fn browser_upgrade(
    State(host): State<HostRequests>,
    headers: HeaderMap,
    ws: WebSocketUpgrade,
) -> Response {
    upgrade_socket(host, headers, ws, DeviceCapability::Browser)
}

fn upgrade_socket(
    host: HostRequests,
    headers: HeaderMap,
    ws: WebSocketUpgrade,
    capability: DeviceCapability,
) -> Response {
    let Some(key) = headers
        .get(capability.ticket_header())
        .and_then(|v| v.to_str().ok())
    else {
        return StatusCode::FORBIDDEN.into_response();
    };
    let mut slot = capability.socket(&host).ticket.lock().unwrap();
    let Some(grant) = slot
        .as_ref()
        .filter(|g| !g.claimed && g.token == key && g.issued.elapsed() < Duration::from_secs(15))
    else {
        return StatusCode::FORBIDDEN.into_response();
    };
    let profile = grant.profile.clone();
    let token = grant.token.clone();
    // A later ticket invalidates a handshake still waiting for the catalog.
    slot.as_mut().unwrap().claimed = true;
    drop(slot);
    let cancel_receipts = capability == DeviceCapability::Browser
        && headers.get("x-agclio-browser-cancel-receipt").and_then(|h| h.to_str().ok()) == Some("1");
    ws.max_message_size(MAX_FRAME)
        .on_upgrade(move |socket| serve(host, profile, token, socket, capability, cancel_receipts))
}

impl HostRequests {
    pub(crate) fn phone_catalog_now(&self, profile: &str) -> Option<Value> {
        self.device_catalog_now(DeviceCapability::Phone, profile)
    }

    pub(crate) fn device_catalog_now(
        &self,
        capability: DeviceCapability,
        profile: &str,
    ) -> Option<Value> {
        let live = capability.socket(self).active.borrow();
        live.as_ref()
            .filter(|link| link.profile == profile)
            .map(|link| link.tools.clone())
    }

    pub(crate) async fn phone_catalog(&self, profile: &str) -> Option<Value> {
        let mut ready = self.inner.phone.active.subscribe();
        let live = ready
            .wait_for(|link| link.as_ref().is_some_and(|l| l.profile == profile))
            .await
            .ok()?;
        Some(live.as_ref()?.tools.clone())
    }

    pub(crate) async fn phone_call(&self, request: HostRequest) -> Option<Value> {
        self.device_call(DeviceCapability::Phone, request).await
    }

    pub(crate) async fn device_call(
        &self,
        capability: DeviceCapability,
        mut request: HostRequest,
    ) -> Option<Value> {
        if request.kind != capability.kind() {
            return None;
        }
        if capability == DeviceCapability::Browser
            && (!request
                .runtime_id
                .as_deref()
                .is_some_and(super::valid_conversation_id)
                || !request.intent["generation"]
                    .as_str()
                    .is_some_and(super::valid_conversation_id)
                || !request.intent["turnId"]
                    .as_str()
                    .is_some_and(super::valid_conversation_id)
                || !request.intent["args"].is_object())
        {
            return None;
        }
        let link = capability.socket(self).active.borrow().clone()?;
        // Route only tools actually advertised by this connection, independent of naming.
        let tool = request.intent["tool"].as_str()?;
        if !link
            .tools
            .as_array()?
            .iter()
            .any(|spec| spec["name"].as_str() == Some(tool))
            || request.profile != link.profile
            || !request
                .conversation_id
                .as_deref()
                .is_some_and(super::valid_conversation_id)
        {
            return None;
        }
        let dev_preview = if capability == DeviceCapability::Browser
            && tool.starts_with("dev_web_preview_")
        {
            let error = || json!({"isError":true,"content":[{"type":"text",
                "text":"No live development preview for this session. Open its development preview and try again."}]});
            let Some(resolver) = self.inner.dev_preview.get() else { return Some(error()); };
            let Some(binding) = resolver.resolve(&request) else { return Some(error()); };
            Some((resolver, binding))
        } else {
            None
        };
        if capability == DeviceCapability::Browser {
            let intent = request.intent.as_object_mut()?;
            // Only a native gateway lease is trusted. Normal browser calls
            // cannot impersonate a developer renderer.
            intent.remove("devPreview");
            if let Some((_, binding)) = &dev_preview {
                intent.insert("devPreview".into(), binding.wire());
            }
        }
        let id = if capability == DeviceCapability::Browser {
            link.next_browser_call.fetch_add(1, Ordering::Relaxed)
        } else {
            0
        };
        let (reply, rx) = oneshot::channel();
        let browser_cancelled =
            (capability == DeviceCapability::Browser).then(|| Arc::new(AtomicBool::new(false)));
        let work = self.inner.work.acquire()?;
        link.tx
            .try_send(Call {
                work,
                id,
                request,
                reply,
                browser_cancelled: browser_cancelled.clone(),
            })
            .ok()?;
        let mut cancel = browser_cancelled.map(|cancelled| BrowserCallCancel {
            id,
            tx: link.cancel_browser_call.clone(),
            cancelled,
            active: true,
        });
        let result = timeout(capability.call_limit(), rx).await.ok()?.ok()?;
        if let Some(cancel) = cancel.as_mut() {
            cancel.active = false;
        }
        if dev_preview.as_ref().is_some_and(|(resolver, binding)| !resolver.is_current(binding)) {
            return Some(json!({"isError":true,"content":[{"type":"text",
                "text":"Development preview ownership changed after dispatch; result no longer belongs to the selected owner. Do not automatically replay."}]}));
        }
        Some(result)
    }
}

async fn serve(
    host: HostRequests,
    profile: String,
    token: String,
    mut ws: WebSocket,
    capability: DeviceCapability,
    cancel_receipts: bool,
) {
    let Ok(Some(Ok(Message::Text(raw)))) = timeout(Duration::from_secs(5), ws.recv()).await else {
        return;
    };
    let Ok(tools @ Value::Array(_)) = serde_json::from_str::<Value>(&raw) else {
        return;
    };
    let (tx, mut rx) = mpsc::channel::<Call>(4);
    let (cancel_browser_call, mut cancels) = mpsc::unbounded_channel();
    let link = Arc::new(Link {
        profile,
        tools,
        tx,
        next_browser_call: AtomicU64::new(1),
        cancel_browser_call,
    });
    let channel = capability.socket(&host);
    let mut owner = channel.active.subscribe();
    {
        let mut slot = channel.ticket.lock().unwrap();
        if !slot
            .as_ref()
            .is_some_and(|grant| grant.claimed && grant.token == token)
        {
            return;
        }
        slot.take();
        channel.active.send_replace(Some(link.clone()));
        owner.borrow_and_update();
    }
    if capability == DeviceCapability::Browser {
        serve_browser(&mut ws, &mut owner, &mut rx, &mut cancels, cancel_receipts).await;
    } else {
        let mut id = 0u64;
        loop {
            let mut call = tokio::select! {
                _ = owner.changed() => break,
                frame = ws.recv() => match frame {
                    Some(Ok(Message::Ping(_) | Message::Pong(_))) => continue,
                    _ => break,
                },
                call = rx.recv() => match call { Some(call) => call, None => break },
            };
            if call.reply.is_closed() {
                continue;
            }
            id += 1;
            let command = json!({"id":id,"request":call.request}).to_string();
            let result = tokio::select! {
                _ = owner.changed() => break,
                _ = call.reply.closed() => break,
                result = timeout(PHONE_CALL_LIMIT, exchange(&mut ws, command, id)) => result,
            };
            let Ok(Some(value)) = result else { break };
            let _ = call.reply.send(value);
        }
    }
    channel.active.send_if_modified(|current| {
        if !current
            .as_ref()
            .is_some_and(|other| Arc::ptr_eq(other, &link))
        {
            return false;
        }
        *current = None;
        true
    });
}

/// Different browser owners can be active together; the Android host
/// serializes only operations that share a real rendering session.
async fn serve_browser(
    ws: &mut WebSocket,
    owner: &mut watch::Receiver<Option<Arc<Link>>>,
    rx: &mut mpsc::Receiver<Call>,
    cancels: &mut mpsc::UnboundedReceiver<u64>,
    cancel_receipts: bool,
) {
    let mut pending = HashMap::<u64, BrowserPending>::new();
    let mut highest_sent = 0u64;
    loop {
        tokio::select! {
            _ = owner.changed() => break,
            cancel = cancels.recv() => {
                let Some(internal_id) = cancel else { break };
                if let Some(id) = pending.iter_mut().find_map(|(&id, entry)| {
                    if entry.internal_id != internal_id || entry.cancelled { return None; }
                    entry.cancelled = true;
                    Some(id)
                }) {
                    if ws.send(Message::Text(json!({"cancel":id}).to_string().into())).await.is_err() { break; }
                }
            }
            call = rx.recv(), if pending.len() < 16 => {
                let Some(call) = call else { break };
                if call.reply.is_closed()
                    || call.browser_cancelled.as_ref().is_some_and(|flag| flag.load(Ordering::Acquire)) {
                    continue;
                }
                // Allocate wire IDs only on issuance, not when different adapter
                // tasks race to enqueue or a queued request is cancelled.
                highest_sent += 1;
                let command = json!({"id":highest_sent,"request":call.request});
                pending.insert(highest_sent, BrowserPending { internal_id: call.id, reply: call.reply, _work: call.work, cancelled: false });
                if ws.send(Message::Text(command.to_string().into())).await.is_err() { break; }
            }
            frame = ws.recv() => {
                let Some(Ok(frame)) = frame else { break };
                let result = match frame {
                    Message::Ping(_) | Message::Pong(_) => continue,
                    Message::Text(raw) => decode_frame(raw.as_bytes(), &[]),
                    Message::Binary(raw) => {
                        let Some(len) = raw.get(..4).and_then(|b| b.try_into().ok()).map(u32::from_be_bytes) else { break };
                        let Some((header, jpeg)) = raw.get(4..).and_then(|b| b.split_at_checked(len as usize)) else { break };
                        if jpeg.is_empty() { break; }
                        decode_frame(header, jpeg)
                    }
                    _ => break,
                };
                let Some((id, value)) = result else { break };
                let Some(entry) = pending.remove(&id) else {
                    // A late reply for a cancelled/completed id does not belong
                    // to any new request and must not tear down other owners.
                    if id == 0 || id > highest_sent { break; }
                    continue;
                };
                let Some(value) = normalize_browser_result(value) else { break };
                if !entry.cancelled { let _ = entry.reply.send(value); }
            }
        }
        // Legacy hosts discard canceled receipts. Retire only when no other
        // issued operation remains, then release leases on this link teardown.
        if !cancel_receipts && !pending.is_empty() && pending.values().all(|entry| entry.cancelled) { break; }
    }
}

async fn exchange(ws: &mut WebSocket, command: String, id: u64) -> Option<Value> {
    ws.send(Message::Text(command.into())).await.ok()?;
    loop {
        match ws.recv().await?.ok()? {
            Message::Ping(_) | Message::Pong(_) => continue,
            Message::Text(raw) => return decode(id, raw.as_bytes(), &[]),
            Message::Binary(raw) => {
                let len = u32::from_be_bytes(raw.get(..4)?.try_into().ok()?) as usize;
                let (header, jpeg) = raw.get(4..)?.split_at_checked(len)?;
                if jpeg.is_empty() {
                    return None;
                }
                return decode(id, header, jpeg);
            }
            _ => return None,
        }
    }
}

fn decode(id: u64, header: &[u8], jpeg: &[u8]) -> Option<Value> {
    let (actual, result) = decode_frame(header, jpeg)?;
    (actual == id).then_some(result)
}

fn decode_frame(header: &[u8], jpeg: &[u8]) -> Option<(u64, Value)> {
    let mut result: Value = serde_json::from_slice(header).ok()?;
    let id = result["id"].as_u64()?;
    let content = result["content"].as_array_mut()?;
    if !jpeg.is_empty() {
        let mut url = String::from("data:image/jpeg;base64,");
        STANDARD.encode_string(jpeg, &mut url);
        let mut image = json!({"type":"inputImage"});
        image["imageUrl"] = Value::String(url);
        content.insert(0, image);
    }
    Some((id, result))
}

/// The browser engine produces MCP content; adapt it only at the trusted host boundary.
fn normalize_browser_result(mut value: Value) -> Option<Value> {
    let content = value["content"].as_array_mut()?;
    for part in content {
        match part["type"].as_str()? {
            "text" if part["text"].is_string() => {}
            // Binary frames already have this native form.
            "inputImage" if part["imageUrl"].is_string() => {}
            "image" => {
                let mime = part["mimeType"].as_str()?;
                let data = part["data"].as_str()?;
                if mime != "image/jpeg" || data.is_empty() {
                    return None;
                }
                *part =
                    json!({"type": "inputImage", "imageUrl": format!("data:{mime};base64,{data}")});
            }
            _ => return None,
        }
    }
    Some(value)
}
