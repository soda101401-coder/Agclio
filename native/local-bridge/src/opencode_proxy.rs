use axum::{
    body::{Body, HttpBody},
    extract::{Request, State},
    http::{header::CONNECTION, HeaderMap, HeaderName, StatusCode},
    response::{IntoResponse, Response},
    routing::any,
    Json, Router,
};
use reqwest::{redirect::Policy, Client, Url};
use serde_json::json;
use std::{error::Error, fs::File, io::Read, path::Path, sync::Arc, time::Duration};

const PREFIX: &str = "/api/opencode/x";
const HOP_HEADERS: &[&str] = &[
    "connection",
    "keep-alive",
    "proxy-authenticate",
    "proxy-authorization",
    "proxy-connection",
    "te",
    "trailer",
    "transfer-encoding",
    "upgrade",
];

#[derive(Clone)]
pub(crate) struct OpenCodeProxy {
    client: Client,
    port: u16,
    password: Arc<str>,
}

impl OpenCodeProxy {
    pub(crate) fn new(port: u16, password_file: &Path) -> Result<Self, Box<dyn Error>> {
        if port == 0 {
            return Err("invalid OpenCode upstream port".into());
        }
        let mut value = String::new();
        File::open(password_file)?
            .take(4097)
            .read_to_string(&mut value)?;
        let password = value.trim_end_matches(['\r', '\n']);
        if value.len() > 4096 || password.is_empty() {
            return Err("invalid OpenCode password file".into());
        }
        Ok(Self {
            port,
            password: Arc::from(password),
            client: Client::builder()
                .no_proxy()
                .redirect(Policy::none())
                .retry(reqwest::retry::never())
                .connect_timeout(Duration::from_secs(5))
                .build()?,
        })
    }

    pub(crate) fn port(&self) -> u16 {
        self.port
    }

    fn target(&self, request: &Request) -> Option<Url> {
        let incoming = request.uri().path_and_query()?.as_str();
        let suffix = incoming.strip_prefix(PREFIX)?;
        let target = Url::parse(&format!("http://127.0.0.1:{}/api{suffix}", self.port)).ok()?;
        // Refuse paths that normalize outside OpenCode's API namespace.
        if target.path() == "/api" || target.path().starts_with("/api/") {
            Some(target)
        } else {
            None
        }
    }
}

pub(crate) fn routes<S>(upstream: OpenCodeProxy) -> Router<S>
where
    S: Clone + Send + Sync + 'static,
{
    Router::new()
        .route(PREFIX, any(forward))
        .route("/api/opencode/x/", any(forward))
        .route("/api/opencode/x/{*rest}", any(forward))
        .with_state(upstream)
}

fn strip_hop_headers(headers: &mut HeaderMap) {
    let named: Vec<_> = headers
        .get_all(CONNECTION)
        .iter()
        .filter_map(|value| value.to_str().ok())
        .flat_map(|value| value.split(','))
        .filter_map(|name| HeaderName::from_bytes(name.trim().as_bytes()).ok())
        .collect();
    for name in named {
        headers.remove(name);
    }
    for name in HOP_HEADERS {
        headers.remove(*name);
    }
}

fn failure(status: StatusCode, error: &str) -> Response {
    (
        status,
        Json(json!({
            "success": false,
            "error": error,
            "opencode_unavailable": status == StatusCode::BAD_GATEWAY
        })),
    )
        .into_response()
}

async fn forward(State(upstream): State<OpenCodeProxy>, request: Request) -> Response {
    let Some(target) = upstream.target(&request) else {
        return failure(StatusCode::BAD_REQUEST, "Invalid OpenCode API path");
    };
    let (mut parts, body) = request.into_parts();
    strip_hop_headers(&mut parts.headers);
    let private: Vec<_> = parts
        .headers
        .keys()
        .filter(|name| {
            name.as_str().starts_with("x-ag") || name.as_str().starts_with("x-forwarded-")
        })
        .cloned()
        .collect();
    for name in private {
        parts.headers.remove(name);
    }
    for name in [
        "host",
        "authorization",
        "cookie",
        "origin",
        "referer",
        "forwarded",
    ] {
        parts.headers.remove(name);
    }
    let outbound = upstream
        .client
        .request(parts.method, target)
        .headers(parts.headers)
        .basic_auth("opencode", Some(upstream.password.as_ref()));
    let outbound = if body.is_end_stream() {
        outbound
    } else {
        outbound.body(reqwest::Body::wrap_stream(body.into_data_stream()))
    };
    let response = outbound.send().await;
    let Ok(response) = response else {
        return failure(StatusCode::BAD_GATEWAY, "OpenCode did not answer");
    };

    let status = response.status();
    let mut headers = response.headers().clone();
    strip_hop_headers(&mut headers);
    let mut downstream = Response::new(Body::from_stream(response.bytes_stream()));
    *downstream.status_mut() = status;
    *downstream.headers_mut() = headers;
    downstream
}
