//! AGY Hub exposes its native protobuf methods as framed gRPC-Web JSON.
use reqwest::{header::HeaderName, Client};
use serde_json::Value;
use sha2::{Digest, Sha256};
use std::{io, sync::OnceLock, time::Duration};

const BODY_LIMIT: usize = 1024 * 1024;

pub(crate) fn header(token: &str) -> io::Result<HeaderName> {
    HeaderName::from_bytes(&crate::agy_hub::framed_header(token)?).map_err(io::Error::other)
}

pub(crate) async fn auth(port: u16, framed: HeaderName, csrf: &str, include_identity: bool)
    -> Result<(Option<bool>, Option<String>, Vec<String>), ()> {
    let status = unary(port, framed.clone(), csrf, "GetAuthStatus", b"{}", Duration::from_secs(5)).await?;
    let logged_in = auth_result(&status);
    let identity = if logged_in == Some(true) && include_identity {
        account_identity(port, framed, csrf).await
    } else { None };
    let scopes = status["authResult"]["grantedScopes"].as_array().into_iter().flatten()
        .filter_map(Value::as_str).map(str::to_owned).collect();
    Ok((logged_in, identity, scopes))
}

// Proto3 JSON omits default scalar values. An actual AuthResult with no
// hasValidAuth is a confirmed false; a missing result is still unknown.
fn auth_result(status: &Value) -> Option<bool> {
    let result = status.get("authResult")?.as_object()?;
    match result.get("hasValidAuth") {
        None | Some(Value::Null) => Some(false),
        Some(value) => value.as_bool(),
    }
}

/// A successful native local-info RPC proves the transport is usable without
/// waiting for OAuth/keyring restoration or network authentication.
pub(crate) async fn local_ready(port: u16, framed: HeaderName, csrf: &str) -> bool {
    unary(port, framed, csrf, "GetLocalUserInfo", b"{}", Duration::from_secs(5)).await.is_ok()
}

pub(crate) async fn account_identity(port: u16, framed: HeaderName, csrf: &str) -> Option<String> {
    unary(port, framed, csrf, "GetUserStatus", br#"{"metadata":{}}"#, Duration::from_secs(5)).await.ok()
        .and_then(|status| {
            let email = status["userStatus"]["email"].as_str()?.trim().to_lowercase();
            (!email.is_empty() && email != "null").then(|| hex::encode(Sha256::digest(email.as_bytes())))
        })
}

pub(crate) async fn login(port: u16, framed: HeaderName, csrf: &str) -> Result<Value, ()> {
    unary(port, framed, csrf, "Login", b"{}", Duration::from_secs(120)).await
}

pub(crate) async fn logout(port: u16, framed: HeaderName, csrf: &str) -> Result<Value, ()> {
    unary(port, framed, csrf, "AuthLogout", b"{}", Duration::from_secs(25)).await
}

pub(crate) async fn cancel_login(port: u16, framed: HeaderName, csrf: &str) {
    let _ = unary(port, framed, csrf, "CancelLogin", b"{}", Duration::from_secs(5)).await;
}

async fn unary(port: u16, framed: HeaderName, csrf: &str, method: &str, json: &[u8], timeout: Duration) -> Result<Value, ()> {
    static CLIENT: OnceLock<Result<Client, reqwest::Error>> = OnceLock::new();
    let client = CLIENT.get_or_init(crate::loopback_proxy::loopback_client).as_ref().map_err(|_| ())?;
    let mut frame = Vec::with_capacity(5 + json.len());
    frame.push(0);
    frame.extend((json.len() as u32).to_be_bytes());
    frame.extend(json);
    let mut response = client
        .post(format!("http://127.0.0.1:{port}/exa.language_server_pb.LanguageServerService/{method}"))
        .header("content-type", "application/grpc-web+json")
        .header("x-grpc-web", "1")
        .header("user-agent", "antiGem-Android-Native")
        .header(framed, csrf)
        .timeout(timeout)
        .body(frame).send().await.map_err(|_| ())?.error_for_status().map_err(|_| ())?;
    let mut body = Vec::new();
    while let Some(chunk) = response.chunk().await.map_err(|_| ())? {
        if body.len() + chunk.len() > BODY_LIMIT { return Err(()); }
        body.extend_from_slice(&chunk);
    }
    decode(&body)
}

fn decode(mut body: &[u8]) -> Result<Value, ()> {
    let mut data = None;
    while let Some(frame) = body.get(..5) {
        let size = u32::from_be_bytes(frame[1..].try_into().map_err(|_| ())?) as usize;
        let payload = body.get(5..5 + size).ok_or(())?;
        body = &body[5 + size..];
        match frame[0] {
            0 if data.is_none() => data = Some(serde_json::from_slice(payload).map_err(|_| ())?),
            128 if body.is_empty() => {
                let trailers = std::str::from_utf8(payload).map_err(|_| ())?;
                return trailers.lines().any(|line| line.trim().eq_ignore_ascii_case("grpc-status: 0"))
                    .then_some(data).flatten().ok_or(());
            }
            _ => return Err(()),
        }
    }
    Err(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn managed_auth_calls_native_methods_and_preserves_the_login_result() {
        use axum::{Router, body::Bytes, extract::Path, http::HeaderMap, routing::post};
        let listener = tokio::net::TcpListener::bind(("127.0.0.1", 0)).await.unwrap();
        let port = listener.local_addr().unwrap().port();
        let app = Router::new().route("/exa.language_server_pb.LanguageServerService/{method}", post(
            |Path(method): Path<String>, headers: HeaderMap, body: Bytes| async move {
                assert_eq!(headers["x-agabcdefghijkl_9qx"], "fixture-csrf");
                assert_eq!(headers["content-type"], "application/grpc-web+json");
                assert_eq!(&body[..], b"\0\0\0\0\x02{}");
                let payload: &[u8] = match method.as_str() {
                    "Login" => br#"{"authResult":{"hasValidAuth":false,"verificationRequired":{"verificationUrl":"https://example.invalid"}}}"#,
                    "AuthLogout" => b"{}",
                    "GetLocalUserInfo" => br#"{"username":"fixture"}"#,
                    "GetAuthStatus" => br#"{"authResult":{"hasValidAuth":true,"grantedScopes":["scope-a"]}}"#,
                    _ => panic!("Unexpected native method"),
                };
                let mut frame = vec![0];
                frame.extend_from_slice(&(payload.len() as u32).to_be_bytes());
                frame.extend_from_slice(payload);
                frame.extend_from_slice(b"\x80\0\0\0\x10grpc-status: 0\r\n");
                frame
            }
        ));
        let server = tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
        let framed = header("abcdefghijkl").unwrap();
        assert!(local_ready(port, framed.clone(), "fixture-csrf").await);
        assert_eq!(auth(port, framed.clone(), "fixture-csrf", false).await.unwrap(),
            (Some(true), None, vec!["scope-a".to_owned()]));
        let response = login(port, framed.clone(), "fixture-csrf").await.unwrap();
        assert_eq!(response["authResult"]["hasValidAuth"], false);
        assert_eq!(response["authResult"]["verificationRequired"]["verificationUrl"], "https://example.invalid");
        assert_eq!(logout(port, framed, "fixture-csrf").await.unwrap(), serde_json::json!({}));
        server.abort();
    }

    #[test]
    fn auth_result_distinguishes_default_false_from_no_result() {
        assert_eq!(auth_result(&serde_json::json!({"authResult": {}})), Some(false));
        assert_eq!(auth_result(&serde_json::json!({"authResult": {"hasValidAuth": false}})), Some(false));
        assert_eq!(auth_result(&serde_json::json!({"authResult": {"hasValidAuth": true}})), Some(true));
        assert_eq!(auth_result(&serde_json::json!({})), None);
        assert_eq!(auth_result(&serde_json::json!({"authResult": null})), None);
        assert_eq!(auth_result(&serde_json::json!({"authResult": {"hasValidAuth": "false"}})), None);
    }

    #[test]
    fn unary_status_comes_from_the_native_trailer() {
        let status = br#"{"authResult":{"hasValidAuth":true}}"#;
        let mut response = vec![0, 0, 0, 0, status.len() as u8];
        response.extend(status);
        response.extend(b"\x80\0\0\0\x10grpc-status: 0\r\n");
        assert_eq!(decode(&response).unwrap()["authResult"]["hasValidAuth"], true);
        let grpc_status = response.len() - 3;
        response[grpc_status] = b'7';
        assert!(decode(&response).is_err());
    }
}
