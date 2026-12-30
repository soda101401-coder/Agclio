use axum::{
    extract::{Request, State},
    http::{header::{HOST, ORIGIN, RETRY_AFTER}, HeaderMap, HeaderName, StatusCode},
    middleware::Next,
    response::{IntoResponse, Response},
    Json,
};
use serde_json::json;
use std::{
    fs::File,
    io::{self, Read},
    path::Path,
    sync::{Arc, Mutex},
    time::{Duration, Instant},
};

const WINDOW: Duration = Duration::from_secs(300);
const MAX_FAILURES: u32 = 30;

struct Failures {
    first: Instant,
    count: u32,
    blocked_until: Option<Instant>,
}

#[derive(Clone)]
pub(crate) struct Auth {
    header: HeaderName,
    failures: Arc<Mutex<Failures>>,
}

pub(crate) fn read_framed_header(path: &Path) -> io::Result<HeaderName> {
    // The secret is read from a file; HeaderName validates HTTP field-name syntax.
    let mut value = String::new();
    File::open(path)?.take(65).read_to_string(&mut value)?;
    let token = value.trim();
    if value.len() > 64 || token.len() != 12 {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "invalid bridge token",
        ));
    }
    HeaderName::from_bytes(format!("x-ag{token}_9qx").as_bytes())
        .map_err(|_| io::Error::new(io::ErrorKind::InvalidData, "invalid bridge header"))
}

impl Auth {
    pub(crate) fn from_file(path: &Path) -> io::Result<Self> {
        Ok(Self {
            header: read_framed_header(path)?,
            failures: Arc::new(Mutex::new(Failures {
                first: Instant::now(),
                count: 0,
                blocked_until: None,
            })),
        })
    }

    pub(crate) fn header_name(&self) -> &HeaderName {
        &self.header
    }

    pub(crate) fn hub_token(&self) -> &str {
        &self.header.as_str()[4..16]
    }

    fn accepts(&self, headers: &HeaderMap) -> bool {
        headers
            .get(&self.header)
            .is_some_and(|value| !value.as_bytes().is_empty())
    }

    fn record_failure(&self, now: Instant) -> bool {
        // This bridge is loopback-only. Forwarded addresses are not trusted as limiter identities.
        let mut failures = self.failures.lock().unwrap_or_else(|e| e.into_inner());
        if failures.blocked_until.is_some_and(|until| now < until) {
            return true;
        }
        if now.duration_since(failures.first) > WINDOW {
            failures.first = now;
            failures.count = 0;
        }
        failures.count += 1;
        if failures.count == MAX_FAILURES {
            failures.first = now;
            failures.count = 0;
            failures.blocked_until = Some(now + WINDOW);
        }
        false
    }
}

/// Validates that an HTTP `Host` header targets a loopback host (`localhost`,
/// `127.0.0.1`, `[::1]`, or `::1`, with optional `:port`) to block DNS rebinding.
pub(crate) fn is_loopback_host(raw: &str) -> bool {
    let trimmed = raw.trim();
    if trimmed.is_empty() || trimmed.contains('/') || trimmed.contains('@') || trimmed.contains(' ') {
        return false;
    }
    let (host, port_part) = if let Some(rest) = trimmed.strip_prefix('[') {
        let Some((ipv6, after)) = rest.split_once(']') else {
            return false;
        };
        if after.is_empty() {
            (ipv6, None)
        } else if let Some(port) = after.strip_prefix(':') {
            (ipv6, Some(port))
        } else {
            return false;
        }
    } else if trimmed == "::1" {
        ("::1", None)
    } else if let Some((h, port)) = trimmed.rsplit_once(':') {
        (h, Some(port))
    } else {
        (trimmed, None)
    };
    if let Some(port) = port_part {
        if port.is_empty() || !port.bytes().all(|b| b.is_ascii_digit()) || port.parse::<u16>().ok().filter(|&p| p > 0).is_none() {
            return false;
        }
    }
    host.eq_ignore_ascii_case("localhost") || host == "127.0.0.1" || host == "::1"
}

pub(crate) async fn require_auth(
    State(auth): State<Auth>,
    request: Request,
    next: Next,
) -> Response {
    if request.headers().contains_key(ORIGIN) {
        return (
            StatusCode::FORBIDDEN,
            Json(json!({
                "error": "forbidden_origin",
                "message": "Cross-origin browser requests are not allowed on the local bridge"
            })),
        )
            .into_response();
    }
    if let Some(host_val) = request.headers().get(HOST) {
        if !host_val.to_str().is_ok_and(is_loopback_host) {
            return (
                StatusCode::FORBIDDEN,
                Json(json!({
                    "error": "forbidden_host",
                    "message": "Non-loopback Host header is not allowed on the local bridge"
                })),
            )
                .into_response();
        }
    }
    if auth.accepts(request.headers()) {
        return next.run(request).await;
    }
    if auth.record_failure(Instant::now()) {
        return (
            StatusCode::TOO_MANY_REQUESTS,
            [(RETRY_AFTER, "300")],
            Json(json!({
                "error": "too_many_attempts",
                "message": "Too many unauthorized requests. Try again later."
            })),
        )
            .into_response();
    }
    (
        StatusCode::UNAUTHORIZED,
        Json(json!({
            "error": "unauthorized",
            "message": "Missing or invalid Agclio security token header"
        })),
    )
        .into_response()
}

#[cfg(test)]
mod tests {
    use super::is_loopback_host;

    #[test]
    fn loopback_host_allows_only_local_literals() {
        assert!(is_loopback_host("localhost"));
        assert!(is_loopback_host("LOCALHOST:12345"));
        assert!(is_loopback_host("127.0.0.1"));
        assert!(is_loopback_host("127.0.0.1:8080"));
        assert!(is_loopback_host("[::1]"));
        assert!(is_loopback_host("[::1]:8080"));
        assert!(is_loopback_host("::1"));

        assert!(!is_loopback_host(""));
        assert!(!is_loopback_host("evil.com"));
        assert!(!is_loopback_host("evil.com:8080"));
        assert!(!is_loopback_host("localhost.evil.com:8080"));
        assert!(!is_loopback_host("127.0.0.1.evil.com"));
        assert!(!is_loopback_host("192.168.1.5:8080"));
        assert!(!is_loopback_host("127.0.0.1:0"));
        assert!(!is_loopback_host("127.0.0.1:notaport"));
        assert!(!is_loopback_host("localhost@evil.com"));
    }
}
