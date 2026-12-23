//! DSH's HTTP and HTTPS transports share reqwest's endpoint, TLS, and cookie policy.

use super::{DshDriver, DshEndpoint, DriverError, REMOTE_MUX_PATH};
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
