//! Single multiplexed WebSocket stream for SessionRuntime with hot session switching
//! and deterministic revision-based replay/resync.

use super::{
    store::{ReplayResult, SessionStore},
    types::{
        now_ms, ProviderId, SessionEventEnvelope, SessionKey, SessionSyncReceipt, WsClientFrame,
        WsServerFrame,
    },
};
use std::sync::Arc;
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

#[derive(Clone)]
pub(super) struct StreamState {
    pub(super) store: SessionStore,
    pub(super) auth: super::auth_catalog::AuthCatalog,
    pub(super) shutdown: Option<watch::Receiver<bool>>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct WsQuery {
    pub profile: Option<String>,
    pub provider: Option<String>,
    pub conversation_id: Option<String>,
    #[serde(default)]
    pub run_directory: bool,
    #[serde(default)]
    pub auth_catalog: bool,
    pub runtime_id: Option<String>,
    pub since_revision: Option<u64>,
    pub since_epoch: Option<u64>,
}

pub(super) async fn serve_ws(
    State(state): State<StreamState>,
    headers: HeaderMap,
    Query(query): Query<WsQuery>,
    ws: WebSocketUpgrade,
) -> Response {
    let runtime = if query.auth_catalog { query.runtime_id } else { None };
    let ctx = match super::transport_context(&headers, query.profile, runtime) {
        Ok(ctx) => ctx,
        Err(err) => return super::err_response(err),
    };
    let profile = ctx.profile;
    if query.auth_catalog {
        let epoch = state.store.bridge_epoch();
        return ws.max_message_size(WS_MAX_MESSAGE).max_frame_size(WS_MAX_MESSAGE)
            .on_upgrade(move |socket| super::auth_catalog::stream::serve(state.auth,state.shutdown,socket,profile,ctx.runtime_id,epoch));
    }
    if query.run_directory {
        return ws.max_message_size(WS_MAX_MESSAGE).max_frame_size(WS_MAX_MESSAGE)
            .on_upgrade(move |socket| super::run_directory::serve(state.store,state.shutdown,socket,profile,ctx.runtime_id));
    }
    let Some(provider) = query.provider.as_deref().and_then(ProviderId::parse) else {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({"success": false, "error": "Unsupported provider"})),
        )
            .into_response();
    };
    let initial_key = match SessionKey::validated(profile, provider, query.conversation_id.unwrap_or_default()) {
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

// Revisions are an exact replay cursor shared with clients. UI rendering may
// coalesce snapshots, but a wire delta must never hide an intermediate revision.
fn replay_events_after(events: Vec<Arc<SessionEventEnvelope>>, last_sent_revision: u64) -> Vec<Arc<SessionEventEnvelope>> {
    events.into_iter().filter(|ev| ev.revision > last_sent_revision).collect()
}

async fn deliver_initial(
    socket: &mut WebSocket,
    initial: ReplayResult,
    last_sent_revision: &mut u64,
    key: &SessionKey,
    bridge_epoch: u64,
) -> bool {
    match initial {
        ReplayResult::FullSnapshot(snapshot) => {
            *last_sent_revision = snapshot.revision;
            send_frame(socket, &WsServerFrame::Snapshot { snapshot }).await
        }
        ReplayResult::Events(events) => {
            let replay = replay_events_after(events, *last_sent_revision);
            if replay.is_empty() {
                // Older clients already accept pong. Add an exact cursor
                // receipt only when no snapshot/delta would otherwise be sent.
                return send_frame(socket, &WsServerFrame::Pong {
                    ts_ms: now_ms(),
                    synchronized: Some(SessionSyncReceipt {
                        key: key.clone(), bridge_epoch, revision: *last_sent_revision,
                    }),
                }).await;
            }
            for ev in replay {
                *last_sent_revision = ev.revision;
                if !send_frame(socket, &WsServerFrame::Delta { event: (*ev).clone() }).await {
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

pub(super) async fn wait_optional_shutdown(shutdown: Option<watch::Receiver<bool>>) {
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
    if !deliver_initial(&mut socket, initial, &mut last_sent_revision, &active_key, store.bridge_epoch()).await {
        return;
    }

    let mut ping = tokio::time::interval(WS_PING_INTERVAL);
    ping.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    ping.tick().await;
    let mut awaiting_pong_since: Option<tokio::time::Instant> = None;

    loop {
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
                            if !send_frame(&mut socket, &WsServerFrame::Pong { ts_ms: now_ms(), synchronized: None }).await {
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
                            let (next_rx, next_initial) = store.subscribe_with_epoch(&active_key, since_revision, since_epoch);
                            rx = next_rx;
                            last_sent_revision = since_revision.unwrap_or(0);
                            if !deliver_initial(&mut socket, next_initial, &mut last_sent_revision, &active_key, store.bridge_epoch()).await {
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
                    if !deliver_live_event(&mut socket, &active_key, &mut last_sent_revision, ev)
                    .await
                    {
                        return;
                    }
                }
                Err(broadcast::error::RecvError::Lagged(dropped)) => {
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
    socket: &mut WebSocket,
    active_key: &SessionKey,
    last_sent_revision: &mut u64,
    ev: Arc<SessionEventEnvelope>,
) -> bool {
    if ev.key != *active_key || ev.revision <= *last_sent_revision { return true; }
    *last_sent_revision = ev.revision;
    send_frame(socket, &WsServerFrame::Delta { event: (*ev).clone() }).await
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::session_runtime::types::SessionDelta;

    fn mk_env(revision: u64, ts_ms: i64, delta: SessionDelta) -> Arc<SessionEventEnvelope> {
        Arc::new(SessionEventEnvelope {
            key: SessionKey::validated("default", ProviderId::Codex, "c1").unwrap(),
            bridge_epoch: 7,
            revision,
            ts_ms,
            delta,
            canonical_meta: None,
        })
    }

    #[tokio::test]
    async fn empty_replay_confirms_exact_session_cursor_without_full_snapshot() {
        use futures_util::StreamExt;
        use tokio_tungstenite::{client_async,tungstenite::client::IntoClientRequest};
        let builder=crate::session_runtime::SessionRuntime::builder();
        let store=builder.store();
        let key=SessionKey::validated("work",ProviderId::Codex,"same").unwrap();
        let event=store.apply_delta(&key,SessionDelta::NativeExtPatched{patch:json!({"title":"fixture"})});
        let runtime=builder.build();
        let token_file=tempfile::NamedTempFile::new().unwrap();
        std::fs::write(token_file.path(),"123456789abc").unwrap();
        let auth=crate::auth::Auth::from_file(token_file.path()).unwrap();
        let app:axum::Router=runtime.routes();
        let app=app.layer(axum::middleware::from_fn_with_state(auth,crate::auth::require_auth));
        let listener=tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr=listener.local_addr().unwrap();
        let server=tokio::spawn(async move{axum::serve(listener,app).await.unwrap()});
        let url=format!("ws://{addr}/api/v2/sessions/ws?profile=work&provider=codex&conversationId=same&sinceRevision={}&sinceEpoch={}",
            event.revision,event.bridge_epoch);
        let mut request=url.into_client_request().unwrap();
        request.headers_mut().insert("x-ag123456789abc_9qx","1".parse().unwrap());
        let (mut ws,_)=client_async(request,tokio::net::TcpStream::connect(addr).await.unwrap()).await.unwrap();
        let first=timeout(Duration::from_secs(3),ws.next()).await.unwrap().unwrap().unwrap();
        let frame:serde_json::Value=serde_json::from_str(first.to_text().unwrap()).unwrap();
        assert_eq!(frame["type"],"pong");
        assert_eq!(frame["synchronized"],json!({"key":key,"bridgeEpoch":event.bridge_epoch,"revision":event.revision}));
        let _=ws.close(None).await;
        server.abort();
    }

    #[test]
    fn replay_preserves_every_revision_and_tool_chunk() {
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

        let coalesced = replay_events_after(batch, 0);
        assert_eq!(coalesced.len(), 5);
        assert_eq!(coalesced.iter().map(|ev| ev.revision).collect::<Vec<_>>(), vec![1, 2, 3, 4, 5]);
        assert!(matches!(&coalesced[3].delta, SessionDelta::ToolOutputAppend { delta, .. } if delta == "line1\n"));
        assert!(matches!(&coalesced[4].delta, SessionDelta::ToolOutputAppend { delta, .. } if delta == "line2\n"));
    }

    #[test]
    fn replay_keeps_large_appends_separate() {
        let half = "a".repeat(32 * 1024 + 1);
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
        let coalesced = replay_events_after(batch, 0);
        assert_eq!(coalesced.len(), 2);
        assert_eq!(coalesced[0].revision, 1);
        assert_eq!(coalesced[1].revision, 2);
    }
}
