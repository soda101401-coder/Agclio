use axum::{
    extract::{
        ws::{Message, Utf8Bytes, WebSocket, WebSocketUpgrade},
        State,
    },
    response::IntoResponse,
};
use futures_util::{SinkExt, StreamExt};
use serde_json::{json, Value};
use std::time::Duration;
use tokio::{sync::{broadcast, mpsc}, time::timeout};

const WS_SEND_TIMEOUT: Duration = Duration::from_secs(30);
const WS_PING_INTERVAL: Duration = Duration::from_secs(25);
const WS_MAX_MESSAGE: usize = 16 * 1024 * 1024;

#[derive(Clone)]
pub struct WsHub {
    tx: broadcast::Sender<Utf8Bytes>,
}

impl WsHub {
    pub fn new() -> Self {
        let (tx, _) = broadcast::channel(2048);
        Self { tx }
    }

    pub fn broadcast(&self, event: &Value) {
        if self.tx.receiver_count() == 0 { return; }
        if let Ok(text) = serde_json::to_string(event) {
            let _ = self.tx.send(text.into());
        }
    }
}

pub async fn serve_ws(State(hub): State<WsHub>, ws: WebSocketUpgrade) -> impl IntoResponse {
    ws.max_message_size(WS_MAX_MESSAGE).max_frame_size(WS_MAX_MESSAGE).on_upgrade(move |socket| handle_socket(hub, socket))
}

async fn handle_socket(hub: WsHub, socket: WebSocket) {
    let (mut sender, mut receiver) = socket.split();
    let mut rx = hub.tx.subscribe();
    let (direct_tx, mut direct_rx) = mpsc::channel::<Utf8Bytes>(16);

    let hello = json!({
        "type": "connected",
        "backend": "rust",
        "timestamp": crate::timestamp(),
    })
    .to_string();
    if !matches!(timeout(WS_SEND_TIMEOUT, sender.send(Message::Text(hello.into()))).await, Ok(Ok(()))) {
        return;
    }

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
                    Err(broadcast::error::RecvError::Lagged(_)) => continue,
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
