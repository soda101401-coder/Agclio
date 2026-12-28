//! Android main process owns Accessibility. Only connection setup passes through :runtime.
use super::{HostRequest, HostRequests};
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
    io::Read,
    sync::{Arc, Mutex},
    time::{Duration, Instant},
};
use tokio::{
    sync::{mpsc, oneshot, watch},
    time::timeout,
};

const CALL_LIMIT: Duration = Duration::from_secs(150);
const MAX_FRAME: usize = 16 * 1024 * 1024;

pub(super) fn routes() -> Router<HostRequests> {
    Router::new()
        .route("/api/local/phone/ticket", post(ticket))
        .route("/api/local/phone/ws", get(upgrade))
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
}

struct Call {
    request: HostRequest,
    reply: oneshot::Sender<Value>,
}

pub(super) struct PhoneSocket {
    ticket: Mutex<Option<Ticket>>,
    active: watch::Sender<Option<Arc<Link>>>,
}

impl Default for PhoneSocket {
    fn default() -> Self {
        Self {
            ticket: Mutex::new(None),
            active: watch::channel(None).0,
        }
    }
}

async fn ticket(
    State(host): State<HostRequests>,
    headers: HeaderMap,
    Json(body): Json<Value>,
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
    let phone = &host.inner.phone;
    *phone.ticket.lock().unwrap() = Some(Ticket {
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
    let Some(key) = headers
        .get("x-agclio-phone-ticket")
        .and_then(|v| v.to_str().ok())
    else {
        return StatusCode::FORBIDDEN.into_response();
    };
    let mut slot = host.inner.phone.ticket.lock().unwrap();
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
    ws.max_message_size(MAX_FRAME)
        .on_upgrade(move |socket| serve(host, profile, token, socket))
}

impl HostRequests {
    pub(crate) fn phone_catalog_now(&self, profile: &str) -> Option<Value> {
        let live = self.inner.phone.active.borrow();
        live.as_ref().filter(|link| link.profile == profile).map(|link| link.tools.clone())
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
        let link = self.inner.phone.active.borrow().clone()?;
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
        let (reply, rx) = oneshot::channel();
        link.tx.try_send(Call { request, reply }).ok()?;
        timeout(CALL_LIMIT, rx).await.ok()?.ok()
    }
}

async fn serve(host: HostRequests, profile: String, token: String, mut ws: WebSocket) {
    let Ok(Some(Ok(Message::Text(raw)))) = timeout(Duration::from_secs(5), ws.recv()).await else {
        return;
    };
    let Ok(tools @ Value::Array(_)) = serde_json::from_str::<Value>(&raw) else {
        return;
    };
    let (tx, mut rx) = mpsc::channel::<Call>(4);
    let link = Arc::new(Link { profile, tools, tx });
    let phone = &host.inner.phone;
    let mut owner = phone.active.subscribe();
    {
        let mut slot = phone.ticket.lock().unwrap();
        if !slot
            .as_ref()
            .is_some_and(|grant| grant.claimed && grant.token == token)
        {
            return;
        }
        slot.take();
        phone.active.send_replace(Some(link.clone()));
        owner.borrow_and_update();
    }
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
            result = timeout(CALL_LIMIT, exchange(&mut ws, command, id)) => result,
        };
        let Ok(Some(value)) = result else { break };
        let _ = call.reply.send(value);
    }
    phone.active.send_if_modified(|current| {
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
    let mut result: Value = serde_json::from_slice(header).ok()?;
    if result["id"].as_u64()? != id {
        return None;
    }
    let content = result["content"].as_array_mut()?;
    if !jpeg.is_empty() {
        let mut url = String::from("data:image/jpeg;base64,");
        STANDARD.encode_string(jpeg, &mut url);
        let mut image = json!({"type":"inputImage"});
        image["imageUrl"] = Value::String(url);
        content.insert(0, image);
    }
    Some(result)
}
