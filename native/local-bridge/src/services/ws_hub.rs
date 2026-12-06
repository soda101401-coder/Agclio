use axum::{
    extract::{
        ws::{Message, Utf8Bytes, WebSocket, WebSocketUpgrade},
        State,
    },
    response::IntoResponse,
};
use futures_util::{SinkExt, StreamExt};
use serde_json::{json, Value};
use tokio::sync::{broadcast, mpsc};

#[derive(Clone)]
pub struct WsHub {
    tx: broadcast::Sender<Utf8Bytes>,
}

impl WsHub {
    pub fn new() -> Self {
        let (tx, _) = broadcast::channel(512);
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
    let (direct_tx, mut direct_rx) = mpsc::channel::<Utf8Bytes>(16);

    let hello = json!({
        "type": "connected",
        "backend": "rust",
        "timestamp": crate::timestamp(),
    })
    .to_string();
    let _ = sender.send(Message::Text(hello.into())).await;

    let send = async move {
        loop {
            tokio::select! {
                Some(direct) = direct_rx.recv() => {
                    if sender.send(Message::Text(direct)).await.is_err() {
                        break;
                    }
                }
                event = rx.recv() => match event {
                    Ok(msg) => {
                        if sender.send(Message::Text(msg)).await.is_err() {
                            break;
                        }
                    }
                    Err(broadcast::error::RecvError::Lagged(_)) => continue,
                    Err(broadcast::error::RecvError::Closed) => break,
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
