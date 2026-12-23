//! Shared SSE / NDJSON and gRPC-Web background stream pumps with exponential
//! backoff reconnect, cursor / Last-Event-ID resume, and cancellation.

use crate::agy_hub_rpc::{GrpcWebFrame, GrpcWebFrameDecoder};
use futures_util::StreamExt;
use reqwest::{RequestBuilder, Response};
use serde_json::Value;
use std::{
    collections::{HashMap, HashSet},
    future::Future,
    hash::Hash,
    pin::Pin,
    sync::{Arc, Mutex},
    time::Duration,
};
use tokio::sync::watch;

const MAX_GRPC_WEB_FRAME_BYTES: usize = 16 * 1024 * 1024;

#[derive(Debug, Clone, Copy)]
pub(crate) struct ReconnectPolicy {
    pub(crate) initial_delay: Duration,
    pub(crate) max_delay: Duration,
    pub(crate) max_consecutive_errors: u32,
}

impl Default for ReconnectPolicy {
    fn default() -> Self {
        Self {
            initial_delay: Duration::from_millis(250),
            max_delay: Duration::from_secs(15),
            max_consecutive_errors: 8,
        }
    }
}

impl ReconnectPolicy {
    pub(crate) fn delay_for(&self, attempt: u32) -> Duration {
        let shift = attempt.min(10);
        let mult = 1u32.checked_shl(shift).unwrap_or(u32::MAX);
        self.initial_delay.saturating_mul(mult).min(self.max_delay)
    }
}

/// Signals an active keyed stream pump to stop and removes its registry entry.
pub(crate) fn stop_keyed_stream<K: Eq + Hash>(
    active: &Arc<Mutex<HashMap<K, watch::Sender<bool>>>>,
    key: &K,
) {
    if let Some(stop_tx) = active.lock().unwrap_or_else(|e| e.into_inner()).remove(key) {
        let _ = stop_tx.send(true);
    }
}

// A stopped task may exit after a replacement is already registered for the same key.
fn remove_finished_keyed_stream<K: Eq + Hash>(
    active: &Arc<Mutex<HashMap<K, watch::Sender<bool>>>>,
    key: &K,
    receiver: &watch::Receiver<bool>,
) {
    let mut guard = active.lock().unwrap_or_else(|e| e.into_inner());
    if guard.get(key).is_some_and(|sender| receiver.same_channel(&sender.subscribe())) {
        guard.remove(key);
    }
}

/// Backward-compatible SSE / NDJSON line stream pump with exponential backoff
/// reconnect and `Last-Event-ID` cursor resume (when `RequestBuilder::try_clone` succeeds).
pub(crate) fn spawn_line_stream_pump<K, F>(
    dedup: Arc<Mutex<HashSet<K>>>,
    dedup_key: K,
    request: RequestBuilder,
    mut on_event: F,
) where
    K: Eq + Hash + Clone + Send + 'static,
    F: FnMut(&Value) + Send + 'static,
{
    {
        let mut guard = dedup.lock().unwrap_or_else(|e| e.into_inner());
        if !guard.insert(dedup_key.clone()) {
            return;
        }
    }
    let policy = ReconnectPolicy::default();
    tokio::spawn(async move {
        let template = request.try_clone();
        let mut first_req = Some(request);
        let mut last_event_id: Option<String> = None;
        let mut failures: u32 = 0;

        loop {
            let req = match first_req.take() {
                Some(r) => r,
                None => match template.as_ref().and_then(RequestBuilder::try_clone) {
                    Some(mut cloned) => {
                        if let Some(id) = last_event_id.as_deref() {
                            cloned = cloned.header("last-event-id", id);
                        }
                        cloned
                    }
                    None => break,
                },
            };

            match req.send().await {
                Ok(resp) if resp.status().is_success() => {
                    let received =
                        drain_line_stream(resp, &mut last_event_id, &mut on_event, None).await;
                    if received > 0 {
                        failures = 0;
                    } else {
                        failures = failures.saturating_add(1);
                    }
                }
                Ok(resp) if resp.status().is_client_error() => {
                    // 4xx indicates a non-retryable client/auth error.
                    break;
                }
                Ok(_) | Err(_) => {
                    failures = failures.saturating_add(1);
                }
            }

            if template.is_none() || failures >= policy.max_consecutive_errors {
                break;
            }
            tokio::time::sleep(policy.delay_for(failures.saturating_sub(1))).await;
        }
        dedup
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .remove(&dedup_key);
    });
}

/// Resumable SSE / NDJSON pump with explicit cancellation handle and custom cursor builder.
#[allow(dead_code)]
pub(crate) fn spawn_resumable_line_stream_pump<K, B, F>(
    active: Arc<Mutex<HashMap<K, watch::Sender<bool>>>>,
    dedup_key: K,
    policy: ReconnectPolicy,
    build_request: B,
    mut on_event: F,
) where
    K: Eq + Hash + Clone + Send + 'static,
    B: Fn(Option<&str>) -> Option<RequestBuilder> + Send + 'static,
    F: FnMut(&Value) + Send + 'static,
{
    let (stop_tx, mut stop_rx) = watch::channel(false);
    {
        let mut guard = active.lock().unwrap_or_else(|e| e.into_inner());
        if guard.contains_key(&dedup_key) {
            return;
        }
        guard.insert(dedup_key.clone(), stop_tx);
    }
    tokio::spawn(async move {
        let mut last_event_id: Option<String> = None;
        let mut failures: u32 = 0;
        loop {
            if *stop_rx.borrow() {
                break;
            }
            let Some(req) = build_request(last_event_id.as_deref()) else {
                break;
            };
            let sent = tokio::select! {
                res = req.send() => res,
                _ = wait_stopped(&mut stop_rx) => break,
            };
            match sent {
                Ok(resp) if resp.status().is_success() => {
                    let received =
                        drain_line_stream(resp, &mut last_event_id, &mut on_event, Some(&mut stop_rx))
                            .await;
                    if *stop_rx.borrow() {
                        break;
                    }
                    if received > 0 {
                        failures = 0;
                    } else {
                        failures = failures.saturating_add(1);
                    }
                }
                Ok(resp) if resp.status().is_client_error() => break,
                Ok(_) | Err(_) => {
                    failures = failures.saturating_add(1);
                }
            }
            if failures >= policy.max_consecutive_errors {
                break;
            }
            let delay = policy.delay_for(failures.saturating_sub(1));
            tokio::select! {
                _ = tokio::time::sleep(delay) => {}
                _ = wait_stopped(&mut stop_rx) => break,
            }
        }
        remove_finished_keyed_stream(&active, &dedup_key, &stop_rx);
    });
}

/// gRPC-Web server-streaming pump (e.g. AGY `StreamAgentStateUpdates`) with
/// exponential backoff reconnect, resume cursor propagation, and cancellation.
pub(crate) fn spawn_grpc_web_stream_pump<K, B, F>(
    active: Arc<Mutex<HashMap<K, watch::Sender<bool>>>>,
    dedup_key: K,
    policy: ReconnectPolicy,
    connect: B,
    mut on_frame: F,
) where
    K: Eq + Hash + Clone + Send + 'static,
    B: Fn(Option<String>) -> Pin<Box<dyn Future<Output = Result<Response, String>> + Send>>
        + Send
        + 'static,
    F: FnMut(&Value) -> Option<String> + Send + 'static,
{
    let (stop_tx, mut stop_rx) = watch::channel(false);
    {
        let mut guard = active.lock().unwrap_or_else(|e| e.into_inner());
        if guard.contains_key(&dedup_key) {
            return;
        }
        guard.insert(dedup_key.clone(), stop_tx);
    }
    tokio::spawn(async move {
        let mut cursor: Option<String> = None;
        let mut failures: u32 = 0;

        loop {
            if *stop_rx.borrow() {
                break;
            }
            let connected = tokio::select! {
                res = connect(cursor.clone()) => res,
                _ = wait_stopped(&mut stop_rx) => break,
            };
            let resp = match connected {
                Ok(resp) => resp,
                Err(err) => {
                    if is_terminal_grpc_error(&err) {
                        break;
                    }
                    failures = failures.saturating_add(1);
                    if failures >= policy.max_consecutive_errors {
                        break;
                    }
                    let delay = policy.delay_for(failures.saturating_sub(1));
                    tokio::select! {
                        _ = tokio::time::sleep(delay) => continue,
                        _ = wait_stopped(&mut stop_rx) => break,
                    }
                }
            };

            let outcome =
                drain_grpc_web_stream(resp, &mut cursor, &mut on_frame, &mut stop_rx).await;
            if *stop_rx.borrow() {
                break;
            }
            match outcome {
                GrpcStreamOutcome::TerminalStatus => break,
                GrpcStreamOutcome::Ended { frames_received } => {
                    if frames_received > 0 {
                        failures = 0;
                    } else {
                        failures = failures.saturating_add(1);
                    }
                }
                GrpcStreamOutcome::TransientError => {
                    failures = failures.saturating_add(1);
                }
            }
            if failures >= policy.max_consecutive_errors {
                break;
            }
            let delay = policy.delay_for(failures.saturating_sub(1));
            tokio::select! {
                _ = tokio::time::sleep(delay) => {}
                _ = wait_stopped(&mut stop_rx) => break,
            }
        }

        remove_finished_keyed_stream(&active, &dedup_key, &stop_rx);
    });
}

enum GrpcStreamOutcome {
    Ended { frames_received: usize },
    TransientError,
    TerminalStatus,
}

async fn drain_grpc_web_stream<F>(
    resp: Response,
    cursor: &mut Option<String>,
    on_frame: &mut F,
    stop_rx: &mut watch::Receiver<bool>,
) -> GrpcStreamOutcome
where
    F: FnMut(&Value) -> Option<String>,
{
    let mut stream = resp.bytes_stream();
    let mut decoder = GrpcWebFrameDecoder::new(MAX_GRPC_WEB_FRAME_BYTES);
    let mut frames_received = 0usize;

    loop {
        let next = tokio::select! {
            chunk = stream.next() => chunk,
            _ = wait_stopped(stop_rx) => return GrpcStreamOutcome::Ended { frames_received },
        };
        let Some(chunk_res) = next else {
            return GrpcStreamOutcome::Ended { frames_received };
        };
        let Ok(chunk) = chunk_res else {
            return GrpcStreamOutcome::TransientError;
        };
        if decoder.push(&chunk).is_err() {
            return GrpcStreamOutcome::TransientError;
        }
        loop {
            match decoder.next_frame() {
                Ok(Some(GrpcWebFrame::Data(val))) => {
                    frames_received += 1;
                    if let Some(next_cursor) = on_frame(&val) {
                        *cursor = Some(next_cursor);
                    }
                }
                Ok(Some(GrpcWebFrame::Trailer { status, .. })) => {
                    return match status {
                        Some(0) | None => GrpcStreamOutcome::Ended { frames_received },
                        Some(code) if is_non_retryable_grpc_code(code) => {
                            GrpcStreamOutcome::TerminalStatus
                        }
                        Some(_) => GrpcStreamOutcome::TransientError,
                    };
                }
                Ok(None) => break,
                Err(_) => return GrpcStreamOutcome::TransientError,
            }
        }
    }
}

async fn drain_line_stream<F>(
    resp: Response,
    last_event_id: &mut Option<String>,
    on_event: &mut F,
    mut stop_rx: Option<&mut watch::Receiver<bool>>,
) -> usize
where
    F: FnMut(&Value),
{
    let mut stream = resp.bytes_stream();
    let mut buf = String::new();
    let mut received = 0usize;

    loop {
        let next = match stop_rx.as_deref_mut() {
            Some(rx) => tokio::select! {
                chunk = stream.next() => chunk,
                _ = wait_stopped(rx) => return received,
            },
            None => stream.next().await,
        };
        let Some(Ok(chunk)) = next else {
            break;
        };
        if let Ok(text) = std::str::from_utf8(&chunk) {
            buf.push_str(text);
            while let Some(pos) = buf.find('\n') {
                let line = buf[..pos].trim_end_matches('\r').trim().to_owned();
                buf.drain(..=pos);
                if line.is_empty() || line.starts_with(':') {
                    continue;
                }
                if let Some(id) = line.strip_prefix("id:").map(str::trim) {
                    if !id.is_empty() {
                        *last_event_id = Some(id.to_owned());
                    }
                    continue;
                }
                let payload = line.strip_prefix("data:").map(str::trim).unwrap_or(&line);
                if payload.is_empty() || payload == "[DONE]" {
                    continue;
                }
                if let Ok(ev) = serde_json::from_str::<Value>(payload) {
                    received += 1;
                    on_event(&ev);
                }
            }
        }
    }
    received
}

async fn wait_stopped(stop_rx: &mut watch::Receiver<bool>) {
    if *stop_rx.borrow() {
        return;
    }
    let _ = stop_rx.wait_for(|v| *v).await;
}

fn is_non_retryable_grpc_code(code: i32) -> bool {
    // INVALID_ARGUMENT(3), NOT_FOUND(5), PERMISSION_DENIED(7), UNIMPLEMENTED(12), UNAUTHENTICATED(16)
    matches!(code, 3 | 5 | 7 | 12 | 16)
}

fn is_terminal_grpc_error(err: &str) -> bool {
    err.contains("HTTP 401")
        || err.contains("HTTP 403")
        || err.contains("HTTP 404")
        || err.contains("gRPC status 3")
        || err.contains("gRPC status 5")
        || err.contains("gRPC status 7")
        || err.contains("gRPC status 12")
        || err.contains("gRPC status 16")
}

#[cfg(test)]
mod owner_tests {
    use super::*;
    use std::future::pending;
    use tokio::sync::{Notify, oneshot};

    struct Done(Option<oneshot::Sender<()>>);
    impl Drop for Done {
        fn drop(&mut self) { if let Some(tx) = self.0.take() { let _ = tx.send(()); } }
    }

    #[tokio::test(flavor = "current_thread")]
    async fn stopped_pump_cleanup_does_not_remove_successor() {
        let active = Arc::new(Mutex::new(HashMap::new()));
        let old_started = Arc::new(Notify::new());
        let started = old_started.clone();
        let (old_finished, old_done) = oneshot::channel();
        let old = Done(Some(old_finished));
        spawn_grpc_web_stream_pump(active.clone(), "same", ReconnectPolicy::default(), move |_| {
            let _ = &old;
            started.notify_one();
            Box::pin(pending())
        }, |_| None);
        tokio::time::timeout(Duration::from_secs(2), old_started.notified()).await.unwrap();
        stop_keyed_stream(&active, &"same");
        let (next_finished, next_done) = oneshot::channel();
        let next = Done(Some(next_finished));
        spawn_grpc_web_stream_pump(active.clone(), "same", ReconnectPolicy::default(), move |_| {
            let _ = &next;
            Box::pin(pending())
        }, |_| None);
        let mut next_stop = active.lock().unwrap().get("same").unwrap().subscribe();
        tokio::time::timeout(Duration::from_secs(2), old_done).await.unwrap().unwrap();
        assert!(active.lock().unwrap().contains_key("same"), "stopped task must not remove its successor");
        stop_keyed_stream(&active, &"same");
        assert!(*next_stop.wait_for(|v| *v).await.unwrap());
        tokio::time::timeout(Duration::from_secs(2), next_done).await.unwrap().unwrap();
        assert!(active.lock().unwrap().is_empty());
    }
}
