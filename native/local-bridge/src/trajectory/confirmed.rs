//! Latest confirmed projection per conversation, shared by HTTP and scoped sockets.

use crate::services::storage::resolve_profile;
use axum::{
    extract::{ws::{Message, Utf8Bytes, WebSocket, WebSocketUpgrade}, DefaultBodyLimit, Query, State},
    http::{HeaderMap, StatusCode},
    response::{IntoResponse, Response},
    routing::get,
    Json, Router,
};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::{collections::HashMap, sync::{Arc, Mutex}, time::Duration};
use tokio::{sync::watch, time::timeout};

pub(crate) const CAPABILITY: &str = "confirmed-projection-v1";
const MAX_SESSIONS: usize = 32;
const MAX_FRAME_BYTES: usize = 8 * 1024 * 1024;
const MAX_CACHED_BYTES: usize = 32 * 1024 * 1024;

#[derive(Clone, PartialEq, Eq, Hash)]
struct Key {
    profile: String,
    provider: String,
    conversation_id: String,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct Selection {
    provider: String,
    conversation_id: String,
}

impl Key {
    fn new(headers: &HeaderMap, selection: Selection) -> Option<Self> {
        let profile = resolve_profile(headers).ok()?;
        let provider = selection.provider.trim().to_ascii_lowercase();
        let conversation_id = selection.conversation_id.trim().to_owned();
        if provider.is_empty() || provider.len() > 64 ||
            !provider.bytes().all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || matches!(b, b'-' | b'_' | b':')) ||
            conversation_id.is_empty() || conversation_id.len() > 256 || conversation_id.chars().any(char::is_control) {
            return None;
        }
        Some(Self { profile, provider, conversation_id })
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct ConfirmedUpdate {
    provider: String,
    conversation_id: String,
    source_revision: u64,
    snapshot: Value,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct ConfirmedFrame<'a> {
    profile: &'a str,
    provider: &'a str,
    conversation_id: &'a str,
    revision: u64,
    snapshot: Value,
}

struct Entry {
    revision: u64,
    last_write: u64,
    bytes: usize,
    sender: watch::Sender<Option<Utf8Bytes>>,
}

impl Default for Entry {
    fn default() -> Self {
        Self { revision: 0, last_write: 0, bytes: 0, sender: watch::channel(None).0 }
    }
}

#[derive(Default)]
struct Inner {
    entries: HashMap<Key, Entry>,
    bytes: usize,
    revision: u64,
}

impl Inner {
    fn reserve(&mut self, key: &Key, size: usize) -> bool {
        let existing = self.entries.get(key).map_or(0, |entry| entry.bytes);
        while self.bytes - existing + size > MAX_CACHED_BYTES ||
            (!self.entries.contains_key(key) && self.entries.len() >= MAX_SESSIONS)
        {
            let victim = self.entries.iter()
                .filter(|(other, entry)| *other != key && entry.sender.receiver_count() == 0)
                .min_by_key(|(_, entry)| entry.last_write)
                .map(|(other, _)| other.clone());
            let Some(victim) = victim else { return false };
            if let Some(entry) = self.entries.remove(&victim) {
                self.bytes -= entry.bytes;
            }
        }
        true
    }
}

#[derive(Clone, Default)]
struct Store(Arc<Mutex<Inner>>);

pub(super) fn routes<S: Clone + Send + Sync + 'static>() -> Router<S> {
    Router::new()
        .route("/api/trajectory/confirmed", get(snapshot).post(publish))
        .route("/api/trajectory/confirmed/ws", get(subscribe))
        .layer(DefaultBodyLimit::max(MAX_FRAME_BYTES))
        .with_state(Store::default())
}

fn error(status: StatusCode, message: &str) -> Response {
    (status, Json(json!({"success": false, "error": message}))).into_response()
}

async fn publish(State(store): State<Store>, headers: HeaderMap, Json(update): Json<ConfirmedUpdate>) -> Response {
    let selection = Selection { provider: update.provider, conversation_id: update.conversation_id };
    let Some(key) = Key::new(&headers, selection) else {
        return error(StatusCode::BAD_REQUEST, "invalid projection identity");
    };
    if update.source_revision == 0 || !update.snapshot.is_object() {
        return error(StatusCode::BAD_REQUEST, "invalid confirmed snapshot");
    }
    let revision = update.source_revision;
    let frame = ConfirmedFrame {
        profile: &key.profile, provider: &key.provider, conversation_id: &key.conversation_id,
        revision, snapshot: update.snapshot,
    };
    let Ok(text) = serde_json::to_string(&frame) else {
        return error(StatusCode::BAD_REQUEST, "could not encode snapshot");
    };
    let mut inner = store.0.lock().unwrap_or_else(|e| e.into_inner());
    if let Some(entry) = inner.entries.get(&key) {
        if revision <= entry.revision {
            return Json(json!({"success": true, "revision": entry.revision})).into_response();
        }
    }
    if text.len() > MAX_FRAME_BYTES || !inner.reserve(&key, text.len()) {
        return error(StatusCode::SERVICE_UNAVAILABLE, "projection cache is full");
    }
    let size = text.len();
    let last_write = inner.revision.saturating_add(1);
    let previous = {
        let entry = inner.entries.entry(key).or_default();
        let previous = entry.bytes;
        entry.bytes = size;
        entry.revision = revision;
        entry.last_write = last_write;
        entry.sender.send_replace(Some(text.into()));
        previous
    };
    inner.bytes = inner.bytes - previous + size;
    inner.revision = last_write;
    Json(json!({"success": true, "revision": revision})).into_response()
}

async fn snapshot(State(store): State<Store>, headers: HeaderMap, Query(selection): Query<Selection>) -> Response {
    let Some(key) = Key::new(&headers, selection) else {
        return error(StatusCode::BAD_REQUEST, "invalid projection identity");
    };
    let frame = store.0.lock().unwrap_or_else(|e| e.into_inner()).entries.get(&key)
        .and_then(|entry| entry.sender.borrow().clone());
    match frame {
        Some(frame) => ([(axum::http::header::CONTENT_TYPE, "application/json")], frame.as_str().to_owned()).into_response(),
        None => error(StatusCode::NOT_FOUND, "confirmed projection not found"),
    }
}

async fn subscribe(
    State(store): State<Store>, headers: HeaderMap, Query(selection): Query<Selection>,
    ws: WebSocketUpgrade,
) -> Response {
    let Some(key) = Key::new(&headers, selection) else {
        return error(StatusCode::BAD_REQUEST, "invalid projection identity");
    };
    let rx = {
        let mut inner = store.0.lock().unwrap_or_else(|e| e.into_inner());
        if !inner.reserve(&key, 0) {
            return error(StatusCode::SERVICE_UNAVAILABLE, "projection cache is full");
        }
        inner.entries.entry(key).or_default().sender.subscribe()
    };
    ws.max_message_size(1024).max_frame_size(1024)
        .on_upgrade(move |socket| send_latest(socket, rx))
}

async fn send_latest(mut socket: WebSocket, mut rx: watch::Receiver<Option<Utf8Bytes>>) {
    loop {
        let latest = rx.borrow_and_update().clone();
        if let Some(frame) = latest {
            if !matches!(timeout(Duration::from_secs(15), socket.send(Message::Text(frame))).await, Ok(Ok(()))) {
                return;
            }
        }
        loop {
            tokio::select! {
                changed = rx.changed() => {
                    if changed.is_err() { return; }
                    break;
                }
                incoming = socket.recv() => match incoming {
                    None | Some(Err(_)) | Some(Ok(Message::Close(_))) => return,
                    _ => {}
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::services::storage::ENV_HEADER;

    #[test]
    fn profile_comes_from_the_bound_header_and_provider_is_part_of_the_key() {
        let mut headers = HeaderMap::new();
        let selection = |provider: &str| Selection { provider: provider.into(), conversation_id: "same-id".into() };
        let default = Key::new(&headers, selection("agy")).unwrap();
        headers.insert(ENV_HEADER, "shared:work".parse().unwrap());
        let work = Key::new(&headers, selection("agy")).unwrap();
        let other = Key::new(&headers, selection("Codex")).unwrap();
        assert!(default != work && work != other);
        assert_eq!(other.provider, "codex");
        assert!(serde_json::from_value::<Selection>(json!({
            "provider": "agy", "conversationId": "same-id", "profile": "other"
        })).is_err());
    }

    #[tokio::test]
    async fn snapshot_read_is_scoped_and_a_late_update_cannot_replace_it() {
        let store = Store::default();
        let mut headers = HeaderMap::new();
        headers.insert(ENV_HEADER, "shared:work".parse().unwrap());
        for (revision, content) in [(10, "confirmed"), (9, "late")] {
            let response = publish(State(store.clone()), headers.clone(), Json(ConfirmedUpdate {
                provider: "agy".into(), conversation_id: "same-id".into(),
                source_revision: revision, snapshot: json!({"content": content}),
            })).await;
            assert_eq!(response.status(), StatusCode::OK);
        }
        let selection = || Query(Selection { provider: "agy".into(), conversation_id: "same-id".into() });
        let response = snapshot(State(store.clone()), headers, selection()).await;
        let bytes = axum::body::to_bytes(response.into_body(), 4096).await.unwrap();
        let body: Value = serde_json::from_slice(&bytes).unwrap();
        assert_eq!(body["revision"], 10);
        assert_eq!(body["snapshot"]["content"], "confirmed");
        let other = snapshot(State(store), HeaderMap::new(), selection()).await;
        assert_eq!(other.status(), StatusCode::NOT_FOUND);
    }

}
