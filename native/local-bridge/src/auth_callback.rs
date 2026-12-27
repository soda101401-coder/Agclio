//! Forward the login callback to the CLI's existing loopback listener.
//!
//! Enforces RFC 8252 §7.3 loopback IP literals (preserving IPv6 `[::1]`),
//! restricts forwarding to OAuth callback paths carrying `code`/`error`, and
//! validates active pending-login `(port, path, state)` registrations with
//! constant-time state comparison and one-time consumption.
use axum::{
    http::{header, StatusCode},
    response::{IntoResponse, Response},
    routing::post,
    Json, Router,
};
use serde::Deserialize;
use serde_json::{json, Value};
use std::{
    collections::HashMap,
    sync::{
        atomic::{AtomicU64, Ordering},
        Mutex, OnceLock,
    },
    time::{Duration, Instant},
};
use url::Url;

const DEFAULT_PENDING_TTL: Duration = Duration::from_secs(300);
const MAX_PENDING_ENTRIES: usize = 64;

#[derive(Clone, Debug)]
struct PendingCallback {
    port: u16,
    path: Option<String>,
    state: Option<String>,
    expires_at: Instant,
}

static PENDING_CALLBACKS: OnceLock<Mutex<HashMap<String, PendingCallback>>> = OnceLock::new();
static NEXT_ATTEMPT_ID: AtomicU64 = AtomicU64::new(1);

fn registry() -> &'static Mutex<HashMap<String, PendingCallback>> {
    PENDING_CALLBACKS.get_or_init(|| Mutex::new(HashMap::new()))
}

fn constant_time_eq(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    let mut diff = 0u8;
    for (&x, &y) in a.iter().zip(b.iter()) {
        diff |= x ^ y;
    }
    diff == 0
}

fn prune_expired(map: &mut HashMap<String, PendingCallback>, now: Instant) {
    map.retain(|_, entry| entry.expires_at > now);
}

/// Registers an expected loopback OAuth callback so `/api/auth/forward-callback`
/// enforces port/path/state allowlisting and one-time consumption.
#[allow(dead_code)]
pub(crate) fn register_pending_callback(
    port: u16,
    path: Option<String>,
    state: Option<String>,
    ttl: Duration,
) -> String {
    let now = Instant::now();
    let id = format!("cb-{}", NEXT_ATTEMPT_ID.fetch_add(1, Ordering::Relaxed));
    let mut guard = registry().lock().unwrap_or_else(|e| e.into_inner());
    prune_expired(&mut guard, now);
    while guard.len() >= MAX_PENDING_ENTRIES {
        if let Some(oldest) = guard
            .iter()
            .min_by_key(|(_, v)| v.expires_at)
            .map(|(k, _)| k.clone())
        {
            guard.remove(&oldest);
        } else {
            break;
        }
    }
    guard.insert(
        id.clone(),
        PendingCallback {
            port,
            path: path.map(|p| p.trim().to_owned()).filter(|p| !p.is_empty()),
            state: state.map(|s| s.trim().to_owned()).filter(|s| !s.is_empty()),
            expires_at: now + ttl.min(Duration::from_secs(900)),
        },
    );
    id
}

#[allow(dead_code)]
pub(crate) fn cancel_pending_callback(attempt_id: &str) {
    let mut guard = registry().lock().unwrap_or_else(|e| e.into_inner());
    guard.remove(attempt_id);
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct ForwardCallbackRequest {
    url: String,
    #[serde(default)]
    attempt_id: Option<String>,
}

fn is_allowed_callback_path(path: &str) -> bool {
    matches!(
        path,
        "/callback"
            | "/oauth2callback"
            | "/auth/callback"
            | "/oauth/callback"
            | "/mcp/oauth/callback"
            | "/cb"
    )
}

fn query_param<'a>(url: &'a Url, key: &str) -> Option<String> {
    url.query_pairs()
        .find(|(k, _)| k == key)
        .map(|(_, v)| v.into_owned())
        .filter(|v| !v.is_empty())
}

fn validate_loopback_callback(raw: &str) -> Result<Url, String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Err("Missing callback URL".to_owned());
    }
    let mut parsed = Url::parse(trimmed).map_err(|_| "Invalid callback URL".to_owned())?;
    if parsed.scheme() != "http" {
        return Err("Callback URL must use http://".to_owned());
    }
    let host = parsed.host_str().unwrap_or("");
    if !matches!(host, "localhost" | "127.0.0.1" | "::1" | "[::1]") {
        return Err("Callback URL must target localhost/127.0.0.1/[::1]".to_owned());
    }
    if !parsed.username().is_empty() || parsed.password().is_some() {
        return Err("Callback URL must not include credentials".to_owned());
    }
    let Some(port) = parsed.port().filter(|&p| p > 0) else {
        return Err("Callback URL must include a valid port".to_owned());
    };
    for env_key in ["PORT", "AGCLIO_BRIDGE_PORT"] {
        if std::env::var(env_key)
            .ok()
            .and_then(|v| v.trim().parse::<u16>().ok())
            .is_some_and(|bridge_port| bridge_port == port)
        {
            return Err("Callback URL cannot target the local bridge port".to_owned());
        }
    }
    if !is_allowed_callback_path(parsed.path()) {
        return Err("Callback URL path is not an allowed OAuth callback route".to_owned());
    }
    if query_param(&parsed, "code").is_none() && query_param(&parsed, "error").is_none() {
        return Err("Callback URL must include an OAuth code or error parameter".to_owned());
    }
    // RFC 8252 §7.3: normalize `localhost` to IPv4 loopback literal while preserving `[::1]`.
    if host == "localhost" {
        parsed
            .set_host(Some("127.0.0.1"))
            .map_err(|_| "Failed to normalize loopback host".to_owned())?;
    }
    Ok(parsed)
}

fn verify_and_consume_pending(target: &Url, attempt_id: Option<&str>) -> Result<(), String> {
    let now = Instant::now();
    let port = target.port().unwrap_or(0);
    let path = target.path();
    let state = query_param(target, "state");

    let mut guard = registry().lock().unwrap_or_else(|e| e.into_inner());
    prune_expired(&mut guard, now);

    if let Some(id) = attempt_id.map(str::trim).filter(|s| !s.is_empty()) {
        let Some(entry) = guard.get(id) else {
            return Err("Unknown or expired OAuth login attempt".to_owned());
        };
        if entry.port != port {
            return Err("Callback port does not match pending login attempt".to_owned());
        }
        if let Some(expected_path) = &entry.path {
            if expected_path != path {
                return Err("Callback path does not match pending login attempt".to_owned());
            }
        }
        if let Some(expected_state) = &entry.state {
            let Some(actual_state) = state.as_deref() else {
                return Err("Missing OAuth state parameter".to_owned());
            };
            if !constant_time_eq(expected_state.as_bytes(), actual_state.as_bytes()) {
                return Err("OAuth state mismatch".to_owned());
            }
        }
        guard.remove(id);
        return Ok(());
    }

    if guard.is_empty() {
        // Legacy callers (e.g. external CLI loopback listeners not registered via the bridge)
        // are still guarded by strict loopback, non-bridge-port, OAuth path, and code/error checks.
        return Ok(());
    }

    let matched_key = guard
        .iter()
        .find(|(_, entry)| {
            entry.port == port
                && entry.path.as_deref().is_none_or(|p| p == path)
                && entry.state.as_deref().is_none_or(|expected| {
                    state
                        .as_deref()
                        .is_some_and(|actual| constant_time_eq(expected.as_bytes(), actual.as_bytes()))
                })
        })
        .map(|(k, _)| k.clone());

    match matched_key {
        Some(key) => {
            guard.remove(&key);
            Ok(())
        }
        None => Err("Callback does not match any active pending login".to_owned()),
    }
}

fn no_store_json(status: StatusCode, body: Value) -> Response {
    (
        status,
        [
            (header::CACHE_CONTROL, "no-store, private"),
            (header::X_CONTENT_TYPE_OPTIONS, "nosniff"),
            (
                header::CONTENT_SECURITY_POLICY,
                "default-src 'none'; frame-ancestors 'none'",
            ),
        ],
        Json(body),
    )
        .into_response()
}

async fn handle_forward_callback(
    headers: axum::http::HeaderMap,
    Json(body): Json<ForwardCallbackRequest>,
) -> Response {
    if let Some(host_val) = headers.get(header::HOST) {
        if !host_val.to_str().is_ok_and(crate::auth::is_loopback_host) {
            return no_store_json(
                StatusCode::FORBIDDEN,
                json!({ "success": false, "error_code": "AUTH_CALLBACK_NON_LOOPBACK", "error": "Non-loopback Host header is not allowed" }),
            );
        }
    }
    let target = match validate_loopback_callback(&body.url) {
        Ok(url) => url,
        Err(err) => return no_store_json(StatusCode::OK, json!({ "success": false, "error_code": "AUTH_CALLBACK_INVALID_URL", "error": err })),
    };
    if let Err(err) = verify_and_consume_pending(&target, body.attempt_id.as_deref()) {
        return no_store_json(StatusCode::OK, json!({ "success": false, "error_code": "AUTH_CALLBACK_INVALID_URL", "error": err }));
    }
    let client = match crate::loopback_proxy::loopback_client() {
        Ok(c) => c,
        Err(err) => {
            return no_store_json(
                StatusCode::OK,
                json!({ "success": false, "error_code": "AUTH_CALLBACK_CLIENT_ERROR", "error": format!("HTTP client error: {err}") }),
            )
        }
    };
    match client.get(target).timeout(Duration::from_secs(15)).send().await {
        Ok(resp) => {
            let status = resp.status().as_u16();
            if resp.status().is_success() || resp.status().is_redirection() {
                no_store_json(
                    StatusCode::OK,
                    json!({ "success": true, "status": status, "status_code": "AUTH_CALLBACK_FORWARDED", "message": "Sign-in forwarded" }),
                )
            } else {
                no_store_json(
                    StatusCode::OK,
                    json!({ "success": false, "status": status, "error_code": "AUTH_CALLBACK_UPSTREAM_ERROR", "error": format!("Callback endpoint returned HTTP {status}") }),
                )
            }
        }
        Err(err) => no_store_json(
            StatusCode::OK,
            json!({ "success": false, "error_code": "AUTH_CALLBACK_UNREACHABLE", "error": format!("Failed to reach local callback: {err}") }),
        ),
    }
}

pub(crate) fn routes<S: Clone + Send + Sync + 'static>() -> Router<S> {
    Router::new().route("/api/auth/forward-callback", post(handle_forward_callback))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn validates_only_loopback_callback_urls() {
        let ok = validate_loopback_callback("http://localhost:54321/oauth2callback?code=abc").unwrap();
        assert_eq!(ok.host_str(), Some("127.0.0.1"));
        assert_eq!(ok.port(), Some(54321));

        let ipv6 = validate_loopback_callback("http://[::1]:54321/callback?code=abc&state=s1").unwrap();
        assert_eq!(ipv6.host_str(), Some("[::1]"));
        assert_eq!(ipv6.port(), Some(54321));

        assert!(validate_loopback_callback("https://example.com:443/cb?code=abc").is_err());
        assert!(validate_loopback_callback("http://192.168.1.2:8080/cb?code=abc").is_err());
        assert!(validate_loopback_callback("http://localhost/callback?code=abc").is_err());
        assert!(validate_loopback_callback("http://localhost:0/callback?code=abc").is_err());
        assert!(validate_loopback_callback("http://user:pass@localhost:54321/callback?code=abc").is_err());
        assert!(validate_loopback_callback("http://127.0.0.1:54321/api/v2/sessions?code=abc").is_err());
        assert!(validate_loopback_callback("http://127.0.0.1:54321/callback").is_err());
    }

    #[test]
    fn pending_login_registry_enforces_state_and_one_time_use() {
        let id = register_pending_callback(
            54322,
            Some("/oauth2callback".to_owned()),
            Some("csrf-nonce-42".to_owned()),
            DEFAULT_PENDING_TTL,
        );
        let wrong_state = validate_loopback_callback(
            "http://127.0.0.1:54322/oauth2callback?code=abc&state=wrong",
        )
        .unwrap();
        assert!(verify_and_consume_pending(&wrong_state, Some(&id)).is_err());

        let valid = validate_loopback_callback(
            "http://127.0.0.1:54322/oauth2callback?code=abc&state=csrf-nonce-42",
        )
        .unwrap();
        assert!(verify_and_consume_pending(&valid, Some(&id)).is_ok());
        // Replay must fail after one-time consumption.
        assert!(verify_and_consume_pending(&valid, Some(&id)).is_err());
    }
}
