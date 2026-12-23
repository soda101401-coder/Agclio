//! Single multiplexed WebSocket stream for SessionRuntime with hot session switching
//! and deterministic revision-based replay/resync.

use super::{
    store::{ReplayResult, SessionStore},
    types::{
        now_ms, ProviderId, SessionDelta, SessionEventEnvelope, SessionKey, WsClientFrame,
        WsServerFrame,
    },
};
use std::sync::Arc;
use crate::services::storage::resolve_profile;
use axum::{
    extract::{
        ws::{close_code, CloseFrame, Message, WebSocket, WebSocketUpgrade},
        Query, State,
    },
    http::{HeaderMap, StatusCode},
    response::{IntoResponse, Response},
    Json,
};
use serde::Deserialize;
use serde_json::json;
use std::time::Duration;
use tokio::{
    sync::{broadcast, watch},
    time::timeout,
};

const WS_SEND_TIMEOUT: Duration = Duration::from_secs(30);
const WS_CLOSE_TIMEOUT: Duration = Duration::from_secs(1);
const WS_PING_INTERVAL: Duration = Duration::from_secs(25);
const WS_PONG_TIMEOUT: Duration = Duration::from_secs(20);
const WS_MAX_MESSAGE: usize = 16 * 1024 * 1024;
const MAX_COALESCED_APPEND_BYTES: usize = 64 * 1024;

#[derive(Clone)]
pub(super) struct StreamState {
    pub(super) store: SessionStore,
    pub(super) shutdown: Option<watch::Receiver<bool>>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct WsQuery {
    pub profile: Option<String>,
    pub provider: String,
    pub conversation_id: String,
    pub since_revision: Option<u64>,
    pub since_epoch: Option<u64>,
}

pub(super) async fn serve_ws(
    State(state): State<StreamState>,
    headers: HeaderMap,
    Query(query): Query<WsQuery>,
    ws: WebSocketUpgrade,
) -> Response {
    let default_profile = match resolve_profile(&headers) {
        Ok(p) => p,
        Err(err) => {
            return (
                StatusCode::BAD_REQUEST,
                Json(json!({"success": false, "error": err.to_string()})),
            )
                .into_response();
        }
    };
    let profile = query.profile.unwrap_or(default_profile);
    let Some(provider) = ProviderId::parse(&query.provider) else {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({"success": false, "error": "Unsupported provider"})),
        )
            .into_response();
    };
    let initial_key = match SessionKey::validated(profile, provider, query.conversation_id) {
        Ok(k) => k,
        Err(err) => {
            return (
                StatusCode::BAD_REQUEST,
                Json(json!({"success": false, "error": err})),
            )
                .into_response();
        }
    };
    let since_revision = query.since_revision;
    let since_epoch = query.since_epoch;
    ws.max_message_size(WS_MAX_MESSAGE)
        .max_frame_size(WS_MAX_MESSAGE)
        .on_upgrade(move |socket| {
            handle_socket(state.store, state.shutdown, socket, initial_key, since_revision, since_epoch)
        })
}

async fn send_frame(socket: &mut WebSocket, frame: &WsServerFrame) -> bool {
    let Ok(text) = serde_json::to_string(frame) else {
        return false;
    };
    matches!(
        timeout(WS_SEND_TIMEOUT, socket.send(Message::Text(text.into()))).await,
        Ok(Ok(()))
    )
}

fn is_coalescable_append(delta: &SessionDelta) -> bool {
    matches!(
        delta,
        SessionDelta::MessageAppend { .. }
            | SessionDelta::ThoughtAppend { .. }
            | SessionDelta::ToolOutputAppend { .. }
    )
}

fn try_merge_append(base: &mut SessionEventEnvelope, next: &SessionEventEnvelope) -> bool {
    if base.key != next.key || base.bridge_epoch != next.bridge_epoch {
        return false;
    }
    let merged = match (&mut base.delta, &next.delta) {
        (
            SessionDelta::MessageAppend {
                message_id: a_id,
                role: a_role,
                turn_id: a_turn,
                delta: a_delta,
            },
            SessionDelta::MessageAppend {
                message_id: b_id,
                role: b_role,
                turn_id: b_turn,
                delta: b_delta,
            },
        ) if a_id == b_id
            && a_role == b_role
            && a_turn == b_turn
            && a_delta.len().saturating_add(b_delta.len()) <= MAX_COALESCED_APPEND_BYTES =>
        {
            a_delta.push_str(b_delta);
            true
        }
        (
            SessionDelta::ThoughtAppend {
                message_id: a_id,
                turn_id: a_turn,
                delta: a_delta,
            },
            SessionDelta::ThoughtAppend {
                message_id: b_id,
                turn_id: b_turn,
                delta: b_delta,
            },
        ) if a_id == b_id
            && a_turn == b_turn
            && a_delta.len().saturating_add(b_delta.len()) <= MAX_COALESCED_APPEND_BYTES =>
        {
            a_delta.push_str(b_delta);
            true
        }
        (
            SessionDelta::ToolOutputAppend {
                message_id: a_msg,
                tool_id: a_tool,
                delta: a_delta,
            },
            SessionDelta::ToolOutputAppend {
                message_id: b_msg,
                tool_id: b_tool,
                delta: b_delta,
            },
        ) if a_msg == b_msg
            && a_tool == b_tool
            && a_delta.len().saturating_add(b_delta.len()) <= MAX_COALESCED_APPEND_BYTES =>
        {
            a_delta.push_str(b_delta);
            true
        }
        _ => false,
    };
    if merged {
        base.revision = next.revision;
        base.ts_ms = next.ts_ms;
    }
    merged
}

fn coalesce_event_batch(
    events: Vec<Arc<SessionEventEnvelope>>,
    last_sent_revision: u64,
) -> Vec<SessionEventEnvelope> {
    let mut out: Vec<SessionEventEnvelope> = Vec::with_capacity(events.len());
    let mut max_rev = last_sent_revision;
    for ev in events {
        if ev.revision <= max_rev {
            continue;
        }
        max_rev = ev.revision;
        if let Some(prev) = out.last_mut() {
            if try_merge_append(prev, &ev) {
                continue;
            }
        }
        out.push((*ev).clone());
    }
    out
}

async fn deliver_initial(
    socket: &mut WebSocket,
    initial: ReplayResult,
    last_sent_revision: &mut u64,
) -> bool {
    match initial {
        ReplayResult::FullSnapshot(snapshot) => {
            *last_sent_revision = snapshot.revision;
            send_frame(socket, &WsServerFrame::Snapshot { snapshot }).await
        }
        ReplayResult::Events(events) => {
            for ev in coalesce_event_batch(events, *last_sent_revision) {
                *last_sent_revision = ev.revision;
                if !send_frame(socket, &WsServerFrame::Delta { event: ev }).await {
                    return false;
                }
            }
            true
        }
    }
}

async fn send_close(socket: &mut WebSocket, code: u16, reason: &'static str) {
    let _ = timeout(
        WS_CLOSE_TIMEOUT,
        socket.send(Message::Close(Some(CloseFrame {
            code,
            reason: reason.into(),
        }))),
    )
    .await;
}

async fn wait_optional_shutdown(shutdown: Option<watch::Receiver<bool>>) {
    match shutdown {
        Some(rx) => crate::wait_for_shutdown(rx).await,
        None => std::future::pending().await,
    }
}

async fn handle_socket(
    store: SessionStore,
    shutdown: Option<watch::Receiver<bool>>,
    mut socket: WebSocket,
    mut active_key: SessionKey,
    since_revision: Option<u64>,
    since_epoch: Option<u64>,
) {
    let (mut rx, initial) = store.subscribe_with_epoch(&active_key, since_revision, since_epoch);
    let mut last_sent_revision = since_revision.unwrap_or(0);
    if !deliver_initial(&mut socket, initial, &mut last_sent_revision).await {
        return;
    }

    let mut ping = tokio::time::interval(WS_PING_INTERVAL);
    ping.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    ping.tick().await;
    let mut awaiting_pong_since: Option<tokio::time::Instant> = None;
    let mut deferred_event: Option<Arc<SessionEventEnvelope>> = None;

    loop {
        if let Some(ev) = deferred_event.take() {
            if !deliver_live_event(
                &store,
                &mut socket,
                &mut rx,
                &active_key,
                &mut last_sent_revision,
                &mut deferred_event,
                ev,
            )
            .await
            {
                return;
            }
            continue;
        }
        let pong_deadline = awaiting_pong_since.map(|since| since + WS_PONG_TIMEOUT);
        tokio::select! {
            _ = wait_optional_shutdown(shutdown.clone()) => {
                send_close(&mut socket, close_code::AWAY, "bridge shutting down").await;
                return;
            }
            incoming = socket.recv() => match incoming {
                None | Some(Err(_)) => return,
                Some(Ok(Message::Close(_))) => {
                    let _ = timeout(WS_CLOSE_TIMEOUT, socket.send(Message::Close(None))).await;
                    return;
                }
                Some(Ok(Message::Pong(_))) => {
                    awaiting_pong_since = None;
                }
                Some(Ok(Message::Text(text))) => {
                    awaiting_pong_since = None;
                    let Ok(ctrl) = serde_json::from_str::<WsClientFrame>(text.as_str()) else {
                        if !send_frame(&mut socket, &WsServerFrame::Error {
                            message: "Invalid WebSocket control frame".to_owned(),
                        }).await {
                            return;
                        }
                        continue;
                    };
                    match ctrl {
                        WsClientFrame::Ping => {
                            if !send_frame(&mut socket, &WsServerFrame::Pong { ts_ms: now_ms() }).await {
                                return;
                            }
                        }
                        WsClientFrame::Switch { profile, provider, conversation_id, since_revision, since_epoch } => {
                            let target_profile = profile.unwrap_or_else(|| active_key.profile.clone());
                            let next_key = match SessionKey::validated(target_profile, provider, conversation_id) {
                                Ok(k) => k,
                                Err(message) => {
                                    if !send_frame(&mut socket, &WsServerFrame::Error { message }).await {
                                        return;
                                    }
                                    continue;
                                }
                            };
                            active_key = next_key;
                            deferred_event = None;
                            let (next_rx, next_initial) = store.subscribe_with_epoch(&active_key, since_revision, since_epoch);
                            rx = next_rx;
                            last_sent_revision = since_revision.unwrap_or(0);
                            if !deliver_initial(&mut socket, next_initial, &mut last_sent_revision).await {
                                return;
                            }
                        }
                    }
                }
                _ => {
                    awaiting_pong_since = None;
                }
            },
            event = rx.recv() => match event {
                Ok(ev) => {
                    if !deliver_live_event(
                        &store,
                        &mut socket,
                        &mut rx,
                        &active_key,
                        &mut last_sent_revision,
                        &mut deferred_event,
                        ev,
                    )
                    .await
                    {
                        return;
                    }
                }
                Err(broadcast::error::RecvError::Lagged(dropped)) => {
                    deferred_event = None;
                    let snapshot = store.snapshot_or_empty(&active_key);
                    last_sent_revision = snapshot.revision;
                    if !send_frame(&mut socket, &WsServerFrame::Resync {
                        key: active_key.clone(),
                        reason: format!("lagged:{dropped}"),
                        snapshot,
                    }).await {
                        return;
                    }
                }
                Err(broadcast::error::RecvError::Closed) => {
                    send_close(&mut socket, close_code::NORMAL, "session stream closed").await;
                    return;
                }
            },
            _ = async {
                match pong_deadline {
                    Some(deadline) => tokio::time::sleep_until(deadline).await,
                    None => std::future::pending::<()>().await,
                }
            } => {
                send_close(&mut socket, close_code::AWAY, "heartbeat timeout").await;
                return;
            }
            _ = ping.tick() => {
                if awaiting_pong_since.is_some() {
                    send_close(&mut socket, close_code::AWAY, "heartbeat timeout").await;
                    return;
                }
                if !matches!(
                    timeout(WS_SEND_TIMEOUT, socket.send(Message::Ping(axum::body::Bytes::new()))).await,
                    Ok(Ok(()))
                ) {
                    return;
                }
                awaiting_pong_since = Some(tokio::time::Instant::now());
            }
        }
    }
}

async fn deliver_live_event(
    store: &SessionStore,
    socket: &mut WebSocket,
    rx: &mut broadcast::Receiver<Arc<SessionEventEnvelope>>,
    active_key: &SessionKey,
    last_sent_revision: &mut u64,
    deferred_event: &mut Option<Arc<SessionEventEnvelope>>,
    ev: Arc<SessionEventEnvelope>,
) -> bool {
    // Strict isolation: drop any late or foreign-key envelope.
    if ev.key != *active_key || ev.revision <= *last_sent_revision {
        return true;
    }
    let mut pending = (*ev).clone();
    *last_sent_revision = pending.revision;
    if is_coalescable_append(&pending.delta) {
        loop {
            match rx.try_recv() {
                Ok(next) => {
                    if next.key != *active_key || next.revision <= *last_sent_revision {
                        continue;
                    }
                    if try_merge_append(&mut pending, &next) {
                        *last_sent_revision = next.revision;
                    } else {
                        *deferred_event = Some(next);
                        break;
                    }
                }
                Err(broadcast::error::TryRecvError::Lagged(dropped)) => {
                    *deferred_event = None;
                    let snapshot = store.snapshot_or_empty(active_key);
                    *last_sent_revision = snapshot.revision;
                    return send_frame(
                        socket,
                        &WsServerFrame::Resync {
                            key: active_key.clone(),
                            reason: format!("lagged:{dropped}"),
                            snapshot,
                        },
                    )
                    .await;
                }
                Err(broadcast::error::TryRecvError::Empty)
                | Err(broadcast::error::TryRecvError::Closed) => break,
            }
        }
    }
    send_frame(socket, &WsServerFrame::Delta { event: pending }).await
}

#[cfg(test)]
mod tests {
    use super::*;

    fn mk_env(revision: u64, ts_ms: i64, delta: SessionDelta) -> Arc<SessionEventEnvelope> {
        Arc::new(SessionEventEnvelope {
            key: SessionKey::validated("default", ProviderId::Codex, "c1").unwrap(),
            bridge_epoch: 7,
            revision,
            ts_ms,
            delta,
        })
    }

    #[test]
    fn coalesces_adjacent_same_target_appends_and_preserves_boundaries() {
        let batch = vec![
            mk_env(
                1,
                100,
                SessionDelta::MessageAppend {
                    message_id: "m1".into(),
                    role: "assistant".into(),
                    turn_id: Some("t1".into()),
                    delta: "Hel".into(),
                },
            ),
            mk_env(
                2,
                105,
                SessionDelta::MessageAppend {
                    message_id: "m1".into(),
                    role: "assistant".into(),
                    turn_id: Some("t1".into()),
                    delta: "lo!".into(),
                },
            ),
            mk_env(
                3,
                110,
                SessionDelta::MessageFinish {
                    message_id: "m1".into(),
                    final_text: Some("Hello!".into()),
                },
            ),
            mk_env(
                4,
                120,
                SessionDelta::ToolOutputAppend {
                    message_id: "m1".into(),
                    tool_id: "tool-1".into(),
                    delta: "line1\n".into(),
                },
            ),
            mk_env(
                5,
                125,
                SessionDelta::ToolOutputAppend {
                    message_id: "m1".into(),
                    tool_id: "tool-1".into(),
                    delta: "line2\n".into(),
                },
            ),
        ];

        let coalesced = coalesce_event_batch(batch, 0);
        assert_eq!(coalesced.len(), 3);
        assert_eq!(coalesced[0].revision, 2);
        assert_eq!(coalesced[0].ts_ms, 105);
        assert_eq!(
            coalesced[0].delta,
            SessionDelta::MessageAppend {
                message_id: "m1".into(),
                role: "assistant".into(),
                turn_id: Some("t1".into()),
                delta: "Hello!".into(),
            }
        );
        assert_eq!(coalesced[1].revision, 3);
        assert_eq!(coalesced[2].revision, 5);
        assert_eq!(
            coalesced[2].delta,
            SessionDelta::ToolOutputAppend {
                message_id: "m1".into(),
                tool_id: "tool-1".into(),
                delta: "line1\nline2\n".into(),
            }
        );
    }

    #[test]
    fn respects_max_coalesced_append_budget() {
        let half = "a".repeat((MAX_COALESCED_APPEND_BYTES / 2) + 1);
        let batch = vec![
            mk_env(
                1,
                10,
                SessionDelta::ThoughtAppend {
                    message_id: "m1".into(),
                    turn_id: None,
                    delta: half.clone(),
                },
            ),
            mk_env(
                2,
                20,
                SessionDelta::ThoughtAppend {
                    message_id: "m1".into(),
                    turn_id: None,
                    delta: half,
                },
            ),
        ];
        let coalesced = coalesce_event_batch(batch, 0);
        assert_eq!(coalesced.len(), 2);
        assert_eq!(coalesced[0].revision, 1);
        assert_eq!(coalesced[1].revision, 2);
    }
}
