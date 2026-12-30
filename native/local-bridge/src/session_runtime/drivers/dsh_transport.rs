//! DSH's HTTP and HTTPS transports share reqwest's endpoint, TLS, and cookie policy.

use super::{
    DshDriver, DshEndpoint, DriverError, EndpointOwner, HOST_EVENTS_ENDPOINT,
    MuxHandle, REMOTE_MUX_PATH, encode_mux_open, handle_mux_frame, next_id,
};
use crate::protocols::dsh::decode_mux_frame;
use futures_util::{SinkExt, StreamExt};
use serde_json::json;
use std::{collections::HashMap, sync::{Arc, Mutex}, time::Duration};
use tokio::sync::{mpsc, watch};
use tokio_tungstenite::tungstenite::Message as WsMessage;
use reqwest::{Client, StatusCode, Upgraded, Version, header};
use std::io;
use tokio_tungstenite::{WebSocketStream, tungstenite::{
    handshake::{client::generate_key, derive_accept_key},
    protocol::{Role, WebSocketConfig},
}};

pub(super) type MuxSocket = WebSocketStream<Upgraded>;

pub(super) async fn connect_mux(
    client: &Client,
    url: &str,
    authority: &str,
    cookie: Option<&str>,
) -> io::Result<MuxSocket> {
    let key = generate_key();
    let mut req = client.get(url)
        .version(Version::HTTP_11)
        .header(header::HOST, authority)
        .header(header::CONNECTION, "Upgrade")
        .header(header::UPGRADE, "websocket")
        .header(header::SEC_WEBSOCKET_KEY, &key)
        .header(header::SEC_WEBSOCKET_VERSION, "13");
    if let Some(cookie) = cookie {
        req = req.header(header::COOKIE, cookie);
    }
    let resp = req.send().await.map_err(|err| io::Error::other(err.without_url()))?;
    if resp.status() != StatusCode::SWITCHING_PROTOCOLS {
        return Err(io::Error::other(format!("WebSocket upgrade rejected: {}", resp.status())));
    }
    let headers = resp.headers();
    let has_token = |name: header::HeaderName, token: &str| {
        headers.get_all(name).iter().filter_map(|value| value.to_str().ok())
            .any(|line| line.split(',').any(|word| word.trim().eq_ignore_ascii_case(token)))
    };
    let expected = derive_accept_key(key.as_bytes());
    if !has_token(header::UPGRADE, "websocket")
        || !has_token(header::CONNECTION, "upgrade")
        || headers.get(header::SEC_WEBSOCKET_ACCEPT).and_then(|value| value.to_str().ok()) != Some(expected.as_str())
        || headers.contains_key(header::SEC_WEBSOCKET_EXTENSIONS)
        || headers.contains_key(header::SEC_WEBSOCKET_PROTOCOL)
    {
        return Err(io::Error::other("Invalid WebSocket upgrade response"));
    }

    let socket = resp.upgrade().await.map_err(|err| io::Error::other(err.without_url()))?;
    let config = WebSocketConfig::default().max_frame_size(Some(32 * 1024 * 1024));
    Ok(WebSocketStream::from_raw_socket(socket, Role::Client, Some(config)).await)
}

impl DshDriver {
    pub(super) async fn open_mux_socket(&self, ep: &DshEndpoint) -> Result<MuxSocket, DriverError> {
        let cookie = self.ensure_cookie(ep).await?;
        let url = format!("{}{REMOTE_MUX_PATH}", ep.base_url);
        self.check_endpoint_live(ep).await?;
        connect_mux(&self.no_redirect_client, &url, &ep.authority, cookie.as_deref())
            .await
            .map_err(|e| DriverError::unavailable(format!("DSH /api/remote.mux connect failed: {e}")))
    }

    pub(super) async fn ensure_mux(&self, ep: &DshEndpoint) -> Result<Arc<MuxHandle>, DriverError> {
        self.check_endpoint_live(ep).await?;
        let owner_key = ep.transport_key();
        {
            let pool = self.mux_pool.lock().await;
            if let Some(existing) = pool.get(&owner_key) {
                if !existing.tx.is_closed() {
                    return Ok(existing.clone());
                }
            }
        }
        let socket = self.open_mux_socket(ep).await?;
        let (mut writer, mut reader) = socket.split();

        let events_stream_id = next_id("events");
        let open_events = encode_mux_open(&events_stream_id, HOST_EVENTS_ENDPOINT, json!({}))
            .map_err(|e| DriverError::internal(e.to_string()))?;
        writer
            .send(WsMessage::Text(open_events.into()))
            .await
            .map_err(|e| DriverError::unavailable(format!("DSH $events subscribe failed: {e}")))?;

        let control_stream_id = next_id("control");
        let open_control = encode_mux_open(&control_stream_id, "session/control", json!({}))
            .map_err(|e| DriverError::internal(e.to_string()))?;
        writer.send(WsMessage::Text(open_control.into())).await
            .map_err(|e| DriverError::unavailable(format!("DSH session/control subscribe failed: {e}")))?;

        let (tx, mut rx) = mpsc::unbounded_channel::<String>();
        let (client_id_tx, client_id_rx) = watch::channel(None::<String>);
        let (stop, mut stopped) = watch::channel(false);
        let streams = Arc::new(Mutex::new(HashMap::new()));
        let native_watchers=Arc::new(Mutex::new(HashMap::<String,mpsc::Sender<crate::protocols::dsh::DshMuxFrame>>::new()));
        let handle = Arc::new(MuxHandle {
            video: tokio::sync::OnceCell::new(),
            tx,
            client_id: client_id_rx,
            stop,
            streams: streams.clone(),
            native_watchers:native_watchers.clone(),
        });
        {
            let mut pool = self.mux_pool.lock().await;
            if let Some(existing) = pool.get(&owner_key) {
                if !existing.tx.is_closed() {
                    let _ = handle.stop.send(true);
                    return Ok(existing.clone());
                }
            }
            pool.insert(owner_key.clone(), handle.clone());
        }

        let store = self.store.clone();
        let hosted = self.host.clone();
        let mux_lease = match (&hosted, &ep.owner) {
            (Some(h), EndpointOwner::Hosted { runtime_id, generation }) => {
                Some(h.acquire_mux_lease(runtime_id, generation))
            }
            _ => None,
        };
        let owner_commit = self.owner_commit.clone();
        let pool_ref = self.mux_pool.clone();
        let direct_endpoints = self.direct_endpoints.clone();
        let owner = Arc::downgrade(&handle);
        tokio::spawn(async move {
            let _mux_lease = mux_lease;
            let mut children = super::subagents::Children::default();
            loop {
                tokio::select! {
                    _ = async { let _ = stopped.wait_for(|value| *value).await; } => break,
                    outbound = rx.recv() => match outbound {
                        Some(text) => {
                            if *stopped.borrow() { break; }
                            if writer.send(WsMessage::Text(text.into())).await.is_err() { break; }
                        }
                        None => break,
                    },
                    inbound = reader.next() => match inbound {
                        Some(Ok(WsMessage::Ping(_))) => {
                            // The established framer queues the RFC-required Pong while reading.
                            if writer.flush().await.is_err() { break; }
                        }
                        Some(Ok(WsMessage::Text(text))) => {
                            if let Ok(frame) = decode_mux_frame(&text) {
                                let _commit = owner_commit.lock().unwrap_or_else(|e| e.into_inner());
                                if matches!(owner_key.1, EndpointOwner::Direct { .. })
                                    && !direct_endpoints.lock().unwrap_or_else(|e| e.into_inner()).contains_key(&owner_key) {
                                    break;
                                }
                                use crate::protocols::dsh::DshMuxFrame;
                                let (stream_id,end)=match &frame {DshMuxFrame::Item{stream_id,..}=>(stream_id.clone(),false),DshMuxFrame::End{stream_id}|DshMuxFrame::Error{stream_id,..}=>(stream_id.clone(),true)};
                                let native= {
                                    let mut watches=native_watchers.lock().unwrap_or_else(|e|e.into_inner());
                                    if end{watches.remove(&stream_id)}else{watches.get(&stream_id).cloned()}
                                };
                                if let Some(native)=native{
                                    if native.try_send(frame).is_err(){
                                        native_watchers.lock().unwrap_or_else(|e|e.into_inner()).remove(&stream_id);
                                        if let Some(owner)=owner.upgrade(){let _=owner.tx.send(super::encode_mux_cancel(&stream_id));}
                                    }
                                    continue;
                                }
                                handle_mux_frame(
                                    &mut children, frame, &events_stream_id, &control_stream_id,
                                    &owner_key, &store, &client_id_tx, &streams, hosted.as_ref(),
                                );
                            }
                        }
                        Some(Ok(WsMessage::Close(_))) | None | Some(Err(_)) => break,
                        Some(Ok(_)) => {},
                    }
                }
            }
            native_watchers.lock().unwrap_or_else(|e|e.into_inner()).clear();
            streams.lock().unwrap_or_else(|e| e.into_inner()).clear();
            client_id_tx.send_replace(None);
            let mut pool = pool_ref.lock().await;
            if owner.upgrade().is_some_and(|old| pool.get(&owner_key).is_some_and(|current| Arc::ptr_eq(&old, current))) {
                pool.remove(&owner_key);
            }
        });

        let mut cid_wait = handle.client_id.clone();
        let _ = tokio::time::timeout(Duration::from_secs(5), cid_wait.wait_for(|v| v.is_some())).await;
        Ok(handle)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use axum::{Router, extract::ws::{Message, WebSocketUpgrade}, http::HeaderMap, routing::get};
    use futures_util::{SinkExt, StreamExt};
    use tokio::net::TcpListener;
    use tokio_tungstenite::tungstenite::Message as ClientMessage;

    #[tokio::test]
    async fn connects_custom_path_host_and_cookie_without_cross_origin_header() {
        let app = Router::new().route("/dsh/api/remote.mux", get(|headers: HeaderMap, ws: WebSocketUpgrade| async move {
            assert_eq!(headers[header::HOST], "dsh.internal:8443");
            assert_eq!(headers[header::COOKIE], "synthetic=authority-bound");
            assert!(!headers.contains_key(header::ORIGIN));
            ws.on_upgrade(|mut socket| async move {
                assert_eq!(socket.recv().await.unwrap().unwrap(), Message::Text("open".into()));
                socket.send(Message::Text("ready".into())).await.unwrap();
            })
        }));
        let listen = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let url = format!("http://{}/dsh/api/remote.mux", listen.local_addr().unwrap());
        let server = tokio::spawn(async move { axum::serve(listen, app).await.unwrap() });
        let http = Client::builder().no_proxy().redirect(reqwest::redirect::Policy::none()).build().unwrap();
        let mut socket = connect_mux(&http, &url, "dsh.internal:8443", Some("synthetic=authority-bound")).await.unwrap();
        socket.send(ClientMessage::Text("open".into())).await.unwrap();
        assert_eq!(socket.next().await.unwrap().unwrap(), ClientMessage::Text("ready".into()));
        server.abort();
    }

    #[tokio::test]
    async fn rejects_invalid_accept_without_admitting_mux() {
        let app = Router::new().route("/api/remote.mux", get(|| async {
            (StatusCode::SWITCHING_PROTOCOLS, [
                (header::CONNECTION, "upgrade"), (header::UPGRADE, "websocket"),
                (header::SEC_WEBSOCKET_ACCEPT, "invalid"),
            ])
        }));
        let listen = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listen.local_addr().unwrap();
        let server = tokio::spawn(async move { axum::serve(listen, app).await.unwrap() });
        let http = Client::builder().no_proxy().redirect(reqwest::redirect::Policy::none()).build().unwrap();
        let url = format!("http://{addr}/api/remote.mux");
        assert!(connect_mux(&http, &url, &addr.to_string(), None).await.is_err());
        server.abort();
    }
}
