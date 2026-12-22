//! Shared SSE / NDJSON background stream pump for HTTP-backed native CLI daemons.
//! Zero extra dependencies: streams chunks via `reqwest` + `futures_util::StreamExt`,
//! parses both `data: {...}` (SSE) and raw `{...}` (NDJSON) lines, and deduplicates
//! active pumps per key.

use futures_util::StreamExt;
use reqwest::RequestBuilder;
use serde_json::Value;
use std::{
    collections::HashSet,
    hash::Hash,
    sync::{Arc, Mutex},
};

pub(crate) fn spawn_line_stream_pump<K, F>(
    dedup: Arc<Mutex<HashSet<K>>>,
    dedup_key: K,
    request: RequestBuilder,
    on_event: F,
) where
    K: Eq + Hash + Clone + Send + 'static,
    F: Fn(&Value) + Send + 'static,
{
    {
        let mut guard = dedup.lock().unwrap_or_else(|e| e.into_inner());
        if !guard.insert(dedup_key.clone()) {
            return;
        }
    }
    tokio::spawn(async move {
        if let Ok(resp) = request.send().await {
            if resp.status().is_success() {
                let mut stream = resp.bytes_stream();
                let mut buf = String::new();
                while let Some(Ok(chunk)) = stream.next().await {
                    if let Ok(text) = std::str::from_utf8(&chunk) {
                        buf.push_str(text);
                        while let Some(pos) = buf.find('\n') {
                            let line = buf[..pos].trim_end_matches('\r').trim().to_owned();
                            buf.drain(..=pos);
                            if line.is_empty() || line.starts_with(':') {
                                continue;
                            }
                            let payload = line.strip_prefix("data:").map(str::trim).unwrap_or(&line);
                            if payload.is_empty() || payload == "[DONE]" {
                                continue;
                            }
                            if let Ok(ev) = serde_json::from_str::<Value>(payload) {
                                on_event(&ev);
                            }
                        }
                    }
                }
            }
        }
        dedup.lock().unwrap_or_else(|e| e.into_inner()).remove(&dedup_key);
    });
}
