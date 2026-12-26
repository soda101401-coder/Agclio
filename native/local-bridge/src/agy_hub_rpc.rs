//! AGY Hub exposes its native protobuf methods as framed gRPC-Web JSON.
use futures_util::StreamExt;
use reqwest::{header::HeaderName, Client};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::{io, sync::OnceLock, time::Duration};

const BODY_LIMIT: usize = 1024 * 1024;
const GENERIC_BODY_LIMIT: usize = 16 * 1024 * 1024;

pub(crate) fn header(token: &str) -> io::Result<HeaderName> {
    HeaderName::from_bytes(&crate::agy_hub::framed_header(token)?).map_err(io::Error::other)
}

pub(crate) fn client() -> Result<&'static Client, String> {
    static CLIENT: OnceLock<Result<Client, reqwest::Error>> = OnceLock::new();
    CLIENT
        .get_or_init(crate::loopback_proxy::loopback_client)
        .as_ref()
        .map_err(|e| format!("AGY HTTP client unavailable: {e}"))
}

pub(crate) fn encode_grpc_web_frame(json_bytes: &[u8]) -> Vec<u8> {
    let mut frame = Vec::with_capacity(5 + json_bytes.len());
    frame.push(0);
    frame.extend_from_slice(&(json_bytes.len() as u32).to_be_bytes());
    frame.extend_from_slice(json_bytes);
    frame
}

#[derive(Debug, Clone, PartialEq)]
pub(crate) enum GrpcWebFrame {
    Data(Value),
    Trailer {
        status: Option<i32>,
        message: Option<String>,
        raw: String,
    },
}

pub(crate) struct GrpcWebFrameDecoder {
    buf: Vec<u8>,
    max_frame_bytes: usize,
}

impl GrpcWebFrameDecoder {
    pub(crate) fn new(max_frame_bytes: usize) -> Self {
        Self {
            buf: Vec::new(),
            max_frame_bytes,
        }
    }

    pub(crate) fn push(&mut self, chunk: &[u8]) -> Result<(), String> {
        if self.buf.len().saturating_add(chunk.len()) > self.max_frame_bytes.saturating_add(5) {
            return Err("AGY gRPC-Web frame buffer exceeded limit".to_owned());
        }
        self.buf.extend_from_slice(chunk);
        Ok(())
    }

    pub(crate) fn next_frame(&mut self) -> Result<Option<GrpcWebFrame>, String> {
        let Some(header) = self.buf.get(..5) else {
            return Ok(None);
        };
        let flag = header[0];
        let size = u32::from_be_bytes([header[1], header[2], header[3], header[4]]) as usize;
        if size > self.max_frame_bytes {
            return Err(format!("AGY gRPC-Web frame size {size} exceeds limit"));
        }
        let total = 5usize
            .checked_add(size)
            .ok_or_else(|| "AGY gRPC-Web frame length overflow".to_owned())?;
        if self.buf.len() < total {
            return Ok(None);
        }
        let payload = self.buf[5..total].to_vec();
        self.buf.drain(..total);
        match flag {
            0x00 => {
                let value = if payload.is_empty() {
                    json!({})
                } else {
                    serde_json::from_slice(&payload)
                        .map_err(|e| format!("Invalid AGY gRPC-Web JSON payload: {e}"))?
                };
                Ok(Some(GrpcWebFrame::Data(value)))
            }
            0x80 => {
                let raw = String::from_utf8(payload)
                    .map_err(|e| format!("Invalid AGY gRPC-Web trailer UTF-8: {e}"))?;
                let (status, message) = parse_trailers(&raw);
                Ok(Some(GrpcWebFrame::Trailer {
                    status,
                    message,
                    raw,
                }))
            }
            other => Err(format!("Unsupported AGY gRPC-Web frame flag: 0x{other:02x}")),
        }
    }

    pub(crate) fn is_empty(&self) -> bool {
        self.buf.is_empty()
    }
}

fn parse_trailers(raw: &str) -> (Option<i32>, Option<String>) {
    let mut status = None;
    let mut message = None;
    for line in raw.lines() {
        let trimmed = line.trim();
        let Some((name, value)) = trimmed.split_once(':') else {
            continue;
        };
        let key = name.trim();
        let val = value.trim();
        if key.eq_ignore_ascii_case("grpc-status") {
            status = val.parse::<i32>().ok();
        } else if key.eq_ignore_ascii_case("grpc-message") && !val.is_empty() {
            message = Some(val.to_owned());
        }
    }
    (status, message)
}

fn header_grpc_status(headers: &reqwest::header::HeaderMap) -> (Option<i32>, Option<String>) {
    let status = headers
        .get("grpc-status")
        .and_then(|v| v.to_str().ok())
        .and_then(|s| s.trim().parse::<i32>().ok());
    let message = headers
        .get("grpc-message")
        .and_then(|v| v.to_str().ok())
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_owned);
    (status, message)
}

pub(crate) async fn unary_rpc(
    base_url: &str,
    framed: HeaderName,
    csrf: &str,
    method: &str,
    body: &Value,
    timeout: Duration,
) -> Result<Value, String> {
    unary_rpc_impl(base_url, framed, csrf, method, body, timeout, false).await
}

/// Read-only commands need a protobuf response message, even when it encodes
/// only default values as an empty JSON object. Status 0 alone is not a receipt.
pub(crate) async fn unary_rpc_with_body(
    base_url: &str,
    framed: HeaderName,
    csrf: &str,
    method: &str,
    body: &Value,
    timeout: Duration,
) -> Result<Value, String> {
    unary_rpc_impl(base_url, framed, csrf, method, body, timeout, true).await
}

async fn unary_rpc_impl(
    base_url: &str,
    framed: HeaderName,
    csrf: &str,
    method: &str,
    body: &Value,
    timeout: Duration,
    require_body: bool,
) -> Result<Value, String> {
    let client = client()?;
    let json_bytes =
        serde_json::to_vec(body).map_err(|e| format!("AGY {method} request encode failed: {e}"))?;
    let frame = encode_grpc_web_frame(&json_bytes);
    let url = format!(
        "{}/exa.language_server_pb.LanguageServerService/{method}",
        base_url.trim_end_matches('/')
    );
    let mut response = client
        .post(&url)
        .header("content-type", "application/grpc-web+json")
        .header("x-grpc-web", "1")
        .header("user-agent", "antiGem-Android-Native")
        .header(framed, csrf)
        .timeout(timeout)
        .body(frame)
        .send()
        .await
        .map_err(|e| format!("AGY {method} transport error: {e}"))?;
    let status = response.status();
    if !status.is_success() {
        return Err(format!("AGY {method} HTTP {}", status.as_u16()));
    }
    let (hdr_status, hdr_msg) = header_grpc_status(response.headers());
    let mut decoder = GrpcWebFrameDecoder::new(GENERIC_BODY_LIMIT);
    let mut total_bytes = 0usize;
    let mut data: Option<Value> = None;
    let mut trailer_status: Option<i32> = None;
    let mut trailer_msg: Option<String> = None;
    while let Some(chunk) = response
        .chunk()
        .await
        .map_err(|e| format!("AGY {method} body read error: {e}"))?
    {
        total_bytes = total_bytes.saturating_add(chunk.len());
        if total_bytes > GENERIC_BODY_LIMIT {
            return Err(format!("AGY {method} response exceeded size limit"));
        }
        decoder.push(&chunk)?;
        while let Some(frame) = decoder.next_frame()? {
            match frame {
                GrpcWebFrame::Data(val) => {
                    if data.is_none() {
                        data = Some(val);
                    }
                }
                GrpcWebFrame::Trailer {
                    status, message, ..
                } => {
                    trailer_status = status;
                    if message.is_some() {
                        trailer_msg = message;
                    }
                }
            }
        }
    }
    if !decoder.is_empty() {
        return Err(format!("AGY {method} truncated gRPC-Web frame"));
    }
    let final_status = trailer_status.or(hdr_status);
    let final_msg = trailer_msg.or(hdr_msg);
    match final_status {
        Some(0) if require_body => data.ok_or_else(|| format!("AGY {method} missing response message")),
        Some(0) => Ok(data.unwrap_or_else(|| json!({}))),
        Some(code) => Err(match final_msg {
            Some(msg) => format!("AGY {method} gRPC status {code}: {msg}"),
            None => format!("AGY {method} gRPC status {code}"),
        }),
        None => Err(format!("AGY {method} missing grpc-status trailer")),
    }
}

pub(crate) async fn open_stream_rpc(
    base_url: &str,
    framed: HeaderName,
    csrf: &str,
    method: &str,
    body: &Value,
) -> Result<reqwest::Response, String> {
    let client = client()?;
    let json_bytes =
        serde_json::to_vec(body).map_err(|e| format!("AGY {method} request encode failed: {e}"))?;
    let frame = encode_grpc_web_frame(&json_bytes);
    let url = format!(
        "{}/exa.language_server_pb.LanguageServerService/{method}",
        base_url.trim_end_matches('/')
    );
    let response = client
        .post(&url)
        .header("content-type", "application/grpc-web+json")
        .header("x-grpc-web", "1")
        .header("user-agent", "antiGem-Android-Native")
        .header(framed, csrf)
        .body(frame)
        .send()
        .await
        .map_err(|e| format!("AGY {method} stream connect error: {e}"))?;
    let status = response.status();
    if !status.is_success() {
        return Err(format!("AGY {method} stream HTTP {}", status.as_u16()));
    }
    let (hdr_status, hdr_msg) = header_grpc_status(response.headers());
    if let Some(code) = hdr_status.filter(|&c| c != 0) {
        return Err(match hdr_msg {
            Some(msg) => format!("AGY {method} stream gRPC status {code}: {msg}"),
            None => format!("AGY {method} stream gRPC status {code}"),
        });
    }
    Ok(response)
}

pub(crate) async fn first_stream_frame(
    base_url: &str,
    framed: HeaderName,
    csrf: &str,
    method: &str,
    body: &Value,
    timeout: Duration,
) -> Result<Value, String> {
    let resp = tokio::time::timeout(timeout, open_stream_rpc(base_url, framed, csrf, method, body))
        .await
        .map_err(|_| format!("AGY {method} stream connect timed out"))??;
    let mut stream = resp.bytes_stream();
    let mut decoder = GrpcWebFrameDecoder::new(GENERIC_BODY_LIMIT);
    tokio::time::timeout(timeout, async {
        while let Some(chunk) = stream.next().await {
            let chunk = chunk.map_err(|e| format!("AGY {method} stream read error: {e}"))?;
            decoder.push(&chunk)?;
            while let Some(frame) = decoder.next_frame()? {
                match frame {
                    GrpcWebFrame::Data(val) => return Ok(val),
                    GrpcWebFrame::Trailer {
                        status, message, ..
                    } => {
                        return match status {
                            Some(0) => Ok(json!({})),
                            Some(code) => Err(match message {
                                Some(msg) => format!("AGY {method} gRPC status {code}: {msg}"),
                                None => format!("AGY {method} gRPC status {code}"),
                            }),
                            None => Err(format!("AGY {method} stream closed without data")),
                        };
                    }
                }
            }
        }
        Err(format!("AGY {method} stream ended before first frame"))
    })
    .await
    .map_err(|_| format!("AGY {method} first frame timed out"))?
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
pub(crate) fn auth_result(status: &Value) -> Option<bool> {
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
