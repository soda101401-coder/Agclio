use axum::{
    extract::{
        ws::{Message, Utf8Bytes, WebSocket, WebSocketUpgrade},
        State,
    },
    response::IntoResponse,
};
use futures_util::{SinkExt, StreamExt};
use serde_json::{json, Value};
use tokio::sync::broadcast;

#[derive(Clone)]
pub struct WsHub {
    tx: broadcast::Sender<Utf8Bytes>,
}

impl WsHub {
    pub fn new() -> Self {
        let (tx, _) = broadcast::channel(256);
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
    ws.on_upgrade(move |socket| handle_socket(hub, socket))
}

async fn handle_socket(hub: WsHub, socket: WebSocket) {
    let (mut sender, mut receiver) = socket.split();
    let mut rx = hub.tx.subscribe();

    let hello = json!({
        "type": "connected",
        "backend": "rust",
        "timestamp": crate::timestamp(),
    })
    .to_string();
    let _ = sender.send(Message::Text(hello.into())).await;

    let mut send_task = tokio::spawn(async move {
        while let Ok(msg) = rx.recv().await {
            if sender.send(Message::Text(msg)).await.is_err() {
                break;
            }
        }
    });

    let mut recv_task = tokio::spawn(async move {
        while let Some(Ok(msg)) = receiver.next().await {
            match msg {
                Message::Text(text) => {
                    if let Ok(val) = serde_json::from_str::<Value>(&text) {
                        if val.get("type").and_then(Value::as_str) == Some("ping") {
                            hub.broadcast(&json!({
                                "type": "pong",
                                "timestamp": crate::timestamp(),
                            }));
                        }
                    }
                }
                Message::Close(_) => break,
                _ => {}
            }
        }
    });

    tokio::select! {
        _ = &mut send_task => recv_task.abort(),
        _ = &mut recv_task => send_task.abort(),
    }
}
