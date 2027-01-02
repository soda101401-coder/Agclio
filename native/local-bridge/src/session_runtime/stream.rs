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
use serde::{Deserialize, Serialize};
use serde_json::json;
use std::time::Duration;
use tokio::{
    sync::{broadcast, watch},
    time::timeout,
};

const WS_SEND_TIMEOUT: Duration = Duration::from_secs(30);
const WS_CLOSE_TIMEOUT: Duration = Duration::from_secs(1);
#[cfg(target_os = "android")]
const WS_PING_INTERVAL: Duration = Duration::from_secs(90);
#[cfg(not(target_os = "android"))]
const WS_PING_INTERVAL: Duration = Duration::from_secs(25);
const WS_PONG_TIMEOUT: Duration = Duration::from_secs(20);
const WS_MAX_MESSAGE: usize = 16 * 1024 * 1024;

#[derive(Clone)]
pub(super) struct StreamState {
    pub(super) runtime: super::SessionRuntime,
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
    pub preflight_runtime_id: Option<String>,
    pub since_revision: Option<u64>,
    pub since_epoch: Option<u64>,
    #[serde(default)]
    pub history_window: bool,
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
        let preflight_runtime = query
            .preflight_runtime_id
            .map(|value| value.trim().to_owned())
            .filter(|value| !value.is_empty())
            .or_else(|| ctx.runtime_id.clone());
        return ws.max_message_size(WS_MAX_MESSAGE).max_frame_size(WS_MAX_MESSAGE)
            .on_upgrade(move |socket| {
                super::auth_catalog::stream::serve(
                    state.runtime,
                    state.auth,
                    state.shutdown,
                    socket,
                    profile,
                    ctx.runtime_id,
                    preflight_runtime,
                    epoch,
                )
            });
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
            handle_socket(state.store, state.shutdown, socket, initial_key, since_revision, since_epoch, query.history_window)
        })
}

async fn send_frame(socket: &mut WebSocket, frame: &impl Serialize) -> bool {
    let Ok(text) = serde_json::to_string(frame) else {
        return false;
    };
    matches!(
        timeout(WS_SEND_TIMEOUT, socket.send(Message::Text(text.into()))).await,
        Ok(Ok(()))
    )
}

// The store already shares an immutable Arc envelope among subscriptions.
// Borrow that envelope through serialization instead of deep-cloning its
// message blocks, native JSON, and tool results for each socket.
#[derive(Serialize)]
struct BorrowedDeltaFrame<'a> {
    #[serde(rename = "type")]
    kind: &'static str,
    event: &'a SessionEventEnvelope,
}
fn delta_frame(event: &SessionEventEnvelope) -> BorrowedDeltaFrame<'_> {
    BorrowedDeltaFrame { kind: "delta", event }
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
    windowed: bool,
    partial: &mut bool,
) -> bool {
    match initial {
        ReplayResult::FullSnapshot(snapshot) => {
            let snapshot = if windowed { super::history_window::bounded(snapshot) } else { snapshot };
            *partial = snapshot.history_window.is_some();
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
                if !send_frame(socket, &delta_frame(&ev)).await {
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
    windowed: bool,
) {
    let mut partial = false;
    let (mut rx, initial) = store.subscribe_with_epoch(&active_key, since_revision, since_epoch);
    let mut last_sent_revision = since_revision.unwrap_or(0);
    if !deliver_initial(&mut socket, initial, &mut last_sent_revision, &active_key, store.bridge_epoch(), windowed, &mut partial).await {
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
                        WsClientFrame::HistoryBefore { key, bridge_epoch, revision, before_message_id, before_count } => {
                            if !windowed || !partial || key != active_key { continue; }
                            let snapshot = store.snapshot_or_empty(&active_key);
                            let page = (last_sent_revision == revision).then(||
                                super::history_window::older(&snapshot, bridge_epoch, revision, &before_message_id, before_count)).flatten();
                            let frame = if let Some(page) = page {
                                partial = page.before_count != 0;
                                WsServerFrame::HistoryPage { page }
                            } else { WsServerFrame::HistoryPageStale { key: active_key.clone() } };
                            if !send_frame(&mut socket, &frame).await { return; }
                        }
                        WsClientFrame::HistoryFull { key } => {
                            if !windowed || !partial || key != active_key { continue; }
                            let snapshot = store.snapshot_or_empty(&active_key);
                            last_sent_revision = snapshot.revision;
                            partial = false;
                            if !send_frame(&mut socket, &WsServerFrame::Snapshot { snapshot }).await { return; }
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
                            partial = false;
                            let (next_rx, next_initial) = store.subscribe_with_epoch(&active_key, since_revision, since_epoch);
                            rx = next_rx;
                            last_sent_revision = since_revision.unwrap_or(0);
                            if !deliver_initial(&mut socket, next_initial, &mut last_sent_revision, &active_key, store.bridge_epoch(), windowed, &mut partial).await {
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
                    if partial && ev.key == active_key && ev.revision > last_sent_revision &&
                        (ev.canonical_meta.is_some() || !matches!(&ev.delta,
                        super::types::SessionDelta::UsageUpdated{..} | super::types::SessionDelta::ContextUpdated{..}
                        | super::types::SessionDelta::ConfigUpdated{..} | super::types::SessionDelta::SlashCommandsUpdated{..})) {
                        // Do not manufacture an old message from a partial
                        // reducer base. A live mutation restores complete
                        // authoritative history once, then resumes deltas.
                        let snapshot = store.snapshot_or_empty(&active_key);
                        last_sent_revision = snapshot.revision;
                        partial = false;
                        if !send_frame(&mut socket, &WsServerFrame::Snapshot { snapshot }).await {return;}
                        continue;
                    }
                    if !deliver_live_event(&mut socket, &active_key, &mut last_sent_revision, ev)
                    .await
                    {
                        return;
                    }
                }
                Err(broadcast::error::RecvError::Lagged(dropped)) => {
                    let snapshot = store.snapshot_or_empty(&active_key);
                    last_sent_revision = snapshot.revision;
                    partial = false;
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
    send_frame(socket, &delta_frame(&ev)).await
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
            markdown_block_patch: None,
            resolved_plans: None,
            subagent_resolved: false,
            resolved_subagents: None,
            folded_children: Vec::new(),
        })
    }

    #[test]
    fn borrowed_live_and_replay_delta_serializes_identically_to_owned_wire() {
        let event = mk_env(42, 1234, SessionDelta::NativeExtPatched {
            patch: json!({"nested":{"output":"payload".repeat(40_000)}}),
        });
        let borrowed = serde_json::to_string(&delta_frame(&event)).unwrap();
        let owned = serde_json::to_string(&WsServerFrame::Delta { event: (*event).clone() }).unwrap();
        assert_eq!(borrowed, owned);
        assert!(matches!(serde_json::from_str::<WsServerFrame>(&borrowed).unwrap(),
            WsServerFrame::Delta {event} if event.revision==42 && event.bridge_epoch==7));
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

    #[tokio::test]
    async fn negotiated_settled_history_pages_and_live_fallback_preserve_native_snapshot() {
        use futures_util::{SinkExt,StreamExt};
        use tokio_tungstenite::{client_async,tungstenite::{client::IntoClientRequest,Message as ClientMessage}};
        let builder=crate::session_runtime::SessionRuntime::builder();
        let store=builder.store();
        let key=SessionKey::validated("work",ProviderId::Codex,"window").unwrap();
        let mut original=store.snapshot_or_empty(&key);
        for i in 0..240 {
            original.messages.push(serde_json::from_value(json!({"id":format!("m{i}"),
                "role":if i%2==0{"user"}else{"assistant"},"text":"sample".repeat(3000)})).unwrap());
        }
        let canonical=store.replace_snapshot(original);
        let runtime=builder.build();
        let token_file=tempfile::NamedTempFile::new().unwrap();
        std::fs::write(token_file.path(),"123456789abc").unwrap();
        let auth=crate::auth::Auth::from_file(token_file.path()).unwrap();
        let app:axum::Router=runtime.routes();
        let app=app.layer(axum::middleware::from_fn_with_state(auth,crate::auth::require_auth));
        let listener=tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr=listener.local_addr().unwrap();
        let server=tokio::spawn(async move{axum::serve(listener,app).await.unwrap()});
        let url=format!("ws://{addr}/api/v2/sessions/ws?profile=work&provider=codex&conversationId=window");
        let mut legacy_req=url.clone().into_client_request().unwrap();
        legacy_req.headers_mut().insert("x-ag123456789abc_9qx","1".parse().unwrap());
        let (mut legacy,_)=client_async(legacy_req,tokio::net::TcpStream::connect(addr).await.unwrap()).await.unwrap();
        let legacy_first=timeout(Duration::from_secs(5),legacy.next()).await.unwrap().unwrap().unwrap();
        let legacy_frame:serde_json::Value=serde_json::from_str(legacy_first.to_text().unwrap()).unwrap();
        assert!(legacy_frame["snapshot"].get("historyWindow").is_none());
        assert_eq!(legacy_frame["snapshot"]["messages"].as_array().unwrap().len(),240);
        let _=legacy.close(None).await;

        let mut request=format!("{url}&historyWindow=true").into_client_request().unwrap();
        request.headers_mut().insert("x-ag123456789abc_9qx","1".parse().unwrap());
        let (mut ws,_)=client_async(request,tokio::net::TcpStream::connect(addr).await.unwrap()).await.unwrap();
        let first=timeout(Duration::from_secs(5),ws.next()).await.unwrap().unwrap().unwrap();
        let frame:serde_json::Value=serde_json::from_str(first.to_text().unwrap()).unwrap();
        let cursor=frame["snapshot"]["historyWindow"].clone();
        let before=cursor["beforeCount"].as_u64().unwrap();
        assert!(before>0);
        assert_eq!(store.snapshot_or_empty(&key),canonical);
        let request=json!({"type":"historyBefore","key":key,"bridgeEpoch":canonical.bridge_epoch,
            "revision":canonical.revision,"beforeMessageId":cursor["firstMessageId"],"beforeCount":before});
        let mut stale=request.clone();stale["revision"]=json!(canonical.revision+1);
        ws.send(ClientMessage::Text(stale.to_string().into())).await.unwrap();
        let response=timeout(Duration::from_secs(5),ws.next()).await.unwrap().unwrap().unwrap();
        assert_eq!(serde_json::from_str::<serde_json::Value>(response.to_text().unwrap()).unwrap()["type"],"historyPageStale");
        ws.send(ClientMessage::Text(request.to_string().into())).await.unwrap();
        let response=timeout(Duration::from_secs(5),ws.next()).await.unwrap().unwrap().unwrap();
        let page:serde_json::Value=serde_json::from_str(response.to_text().unwrap()).unwrap();
        assert_eq!(page["type"],"historyPage");
        assert!(page["page"]["beforeCount"].as_u64().unwrap()<before);

        // A native mutation on an omitted row must never become a fake append.
        store.apply_delta(&key,SessionDelta::MessageUpsert{message:serde_json::from_value(json!({"id":"m0","role":"user","text":"updated older row"})).unwrap()});
        let response=timeout(Duration::from_secs(5),ws.next()).await.unwrap().unwrap().unwrap();
        let full:serde_json::Value=serde_json::from_str(response.to_text().unwrap()).unwrap();
        assert_eq!(full["type"],"snapshot");
        assert!(full["snapshot"].get("historyWindow").is_none());
        assert_eq!(full["snapshot"]["messages"].as_array().unwrap().len(),240);
        assert_eq!(full["snapshot"]["messages"][0]["text"],"updated older row");
        store.apply_delta(&key,SessionDelta::MessageAppend{message_id:"new".into(),role:"assistant".into(),turn_id:None,delta:"new".into()});
        let response=timeout(Duration::from_secs(5),ws.next()).await.unwrap().unwrap().unwrap();
        let delta:serde_json::Value=serde_json::from_str(response.to_text().unwrap()).unwrap();
        assert_eq!(delta["type"],"delta");
        assert_eq!(delta["event"]["revision"].as_u64(),full["snapshot"]["revision"].as_u64().map(|r|r+1));
        let _=ws.close(None).await;server.abort();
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
