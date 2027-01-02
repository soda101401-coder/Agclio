use axum::{
    extract::{
        ws::{Message, Utf8Bytes, WebSocket, WebSocketUpgrade},
        State,
    },
    http::{header::{HOST, ORIGIN}, HeaderMap, StatusCode},
    response::{IntoResponse, Response},
};
use chrono::Utc;
use futures_util::{SinkExt, StreamExt};
use serde::Serialize;
use serde_json::{json, Value};
use std::{
    sync::{Arc, Mutex},
    time::{Duration, SystemTime, UNIX_EPOCH},
};
use tokio::{
    sync::{broadcast, mpsc},
    time::timeout,
};

const WS_SEND_TIMEOUT: Duration = Duration::from_secs(30);
#[cfg(target_os = "android")]
const WS_PING_INTERVAL: Duration = Duration::from_secs(90);
#[cfg(not(target_os = "android"))]
const WS_PING_INTERVAL: Duration = Duration::from_secs(25);
const WS_MAX_MESSAGE: usize = 16 * 1024 * 1024;
const WS_ENVELOPE_VERSION: u32 = 1;

#[derive(Clone)]
pub struct WsHub {
    tx: broadcast::Sender<Utf8Bytes>,
    seq: Arc<Mutex<u64>>,
    epoch: u64,
}

impl WsHub {
    pub fn new() -> Self {
        let capacity = if crate::bootstrap::android().is_some() { 256 } else { 2048 };
        let (tx, _) = broadcast::channel(capacity);
        let epoch = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_millis() as u64)
            .unwrap_or(1)
            .max(1);
        Self {
            tx,
            seq: Arc::new(Mutex::new(0)),
            epoch,
        }
    }

    pub fn epoch(&self) -> u64 {
        self.epoch
    }

    #[cfg(test)]
    pub(crate) fn subscribe_for_test(&self) -> broadcast::Receiver<Utf8Bytes> {
        self.tx.subscribe()
    }

    pub fn current_seq(&self) -> u64 {
        *self.seq.lock().unwrap_or_else(|e| e.into_inner())
    }

    pub fn broadcast(&self, event: &Value) {
        if self.tx.receiver_count() == 0 {
            return;
        }
        if let Ok(text) = serde_json::to_string(event) {
            let _ = self.tx.send(text.into());
        }
    }

    /// Broadcasts a versioned v1 event envelope with a monotonically increasing sequence number.
    /// Returns the assigned sequence number even when no subscribers are currently connected.
    pub fn broadcast_v1<T: Serialize>(&self, profile: &str, event_type: &str, payload: &T) -> u64 {
        let mut seq_guard = self.seq.lock().unwrap_or_else(|e| e.into_inner());
        *seq_guard = seq_guard.saturating_add(1);
        let seq = *seq_guard;
        if self.tx.receiver_count() == 0 {
            return seq;
        }
        let envelope = build_v1_envelope(self.epoch, seq, profile, event_type, payload);
        if let Ok(text) = serde_json::to_string(&envelope) {
            let _ = self.tx.send(text.into());
        }
        seq
    }
}

fn build_v1_envelope<T: Serialize>(
    epoch: u64,
    seq: u64,
    profile: &str,
    event_type: &str,
    payload: &T,
) -> Value {
    json!({
        "v": WS_ENVELOPE_VERSION,
        "epoch": epoch,
        "seq": seq,
        "ts_ms": Utc::now().timestamp_millis(),
        "profile": profile,
        "type": event_type,
        "payload": payload,
    })
}

pub async fn serve_ws(
    State(hub): State<WsHub>,
    headers: HeaderMap,
    ws: WebSocketUpgrade,
) -> Response {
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
    ws.max_message_size(WS_MAX_MESSAGE)
        .max_frame_size(WS_MAX_MESSAGE)
        .on_upgrade(move |socket| handle_socket(hub, socket))
}

async fn handle_socket(hub: WsHub, socket: WebSocket) {
    let (mut sender, mut receiver) = socket.split();
    let mut rx = hub.tx.subscribe();
    let (direct_tx, mut direct_rx) = mpsc::channel::<Utf8Bytes>(16);

    let hello = json!({
        "v": WS_ENVELOPE_VERSION,
        "epoch": hub.epoch(),
        "seq": hub.current_seq(),
        "type": "connected",
        "backend": "rust",
        "timestamp": crate::timestamp(),
    })
    .to_string();
    if !matches!(
        timeout(WS_SEND_TIMEOUT, sender.send(Message::Text(hello.into()))).await,
        Ok(Ok(()))
    ) {
        return;
    }

    let send_hub = hub.clone();
    let send = async move {
        let mut ping = tokio::time::interval(WS_PING_INTERVAL);
        ping.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
        ping.tick().await;
        loop {
            tokio::select! {
                Some(direct) = direct_rx.recv() => {
                    if !matches!(timeout(WS_SEND_TIMEOUT, sender.send(Message::Text(direct))).await, Ok(Ok(()))) {
                        break;
                    }
                }
                event = rx.recv() => match event {
                    Ok(msg) => {
                        if !matches!(timeout(WS_SEND_TIMEOUT, sender.send(Message::Text(msg))).await, Ok(Ok(()))) {
                            break;
                        }
                    }
                    Err(broadcast::error::RecvError::Lagged(skipped)) => {
                        let resync = json!({
                            "v": WS_ENVELOPE_VERSION,
                            "epoch": send_hub.epoch(),
                            "seq": send_hub.current_seq(),
                            "ts_ms": Utc::now().timestamp_millis(),
                            "type": "WsResyncRequired",
                            "payload": { "dropped": skipped },
                        })
                        .to_string();
                        if !matches!(timeout(WS_SEND_TIMEOUT, sender.send(Message::Text(resync.into()))).await, Ok(Ok(()))) {
                            break;
                        }
                    }
                    Err(broadcast::error::RecvError::Closed) => break,
                },
                _ = ping.tick() => {
                    if !matches!(timeout(WS_SEND_TIMEOUT, sender.send(Message::Ping(axum::body::Bytes::new()))).await, Ok(Ok(()))) {
                        break;
                    }
                }
            }
        }
    };

    let receive = async move {
        while let Some(Ok(msg)) = receiver.next().await {
            match msg {
                Message::Text(text) => {
                    if let Ok(val) = serde_json::from_str::<Value>(&text) {
                        if val.get("type").and_then(Value::as_str) == Some("ping") {
                            let pong = json!({
                                "type": "pong",
                                "timestamp": crate::timestamp(),
                            })
                            .to_string();
                            let _ = direct_tx.try_send(pong.into());
                        }
                    }
                }
                Message::Close(_) => break,
                _ => {}
            }
        }
    };

    // Both halves belong to this connection; dropping the losing future closes it.
    tokio::select! {
        _ = send => {},
        _ = receive => {},
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn broadcast_v1_emits_monotonic_versioned_envelopes() {
        let hub = WsHub::new();
        let mut rx = hub.tx.subscribe();

        let s1 = hub.broadcast_v1("default", "ConversationCatalogSnapshot", &json!({ "provider": "codex" }));
        let s2 = hub.broadcast_v1("default", "UsageSummary", &json!({ "conversationId": "c1" }));

        assert_eq!(s1, 1);
        assert_eq!(s2, 2);
        assert_eq!(hub.current_seq(), 2);

        let f1: Value = serde_json::from_str(rx.try_recv().unwrap().as_str()).unwrap();
        let f2: Value = serde_json::from_str(rx.try_recv().unwrap().as_str()).unwrap();

        assert_eq!(f1["v"], 1);
        assert_eq!(f1["seq"], 1);
        assert_eq!(f1["profile"], "default");
        assert_eq!(f1["type"], "ConversationCatalogSnapshot");
        assert_eq!(f1["payload"]["provider"], "codex");
        assert!(f1["ts_ms"].as_i64().unwrap_or_default() > 0);

        assert_eq!(f2["v"], 1);
        assert_eq!(f2["seq"], 2);
        assert_eq!(f2["type"], "UsageSummary");
    }
}
