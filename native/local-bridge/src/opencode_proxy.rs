use axum::{
    body::{Body, HttpBody},
    extract::{Request, State},
    http::{header::CONNECTION, HeaderMap, HeaderName, StatusCode},
    response::{IntoResponse, Response},
    routing::any,
    Json, Router,
};
use reqwest::{redirect::Policy, Client, Url};
use serde::Deserialize;
use serde_json::json;
use std::{
    error::Error,
    fs::{File, OpenOptions},
    io::Read,
    os::unix::fs::{OpenOptionsExt, PermissionsExt},
    path::{Path, PathBuf},
    sync::Arc,
    time::Duration,
};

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

#[derive(Deserialize)]
struct Endpoint {
    port: u16,
    password: String,
}

impl Endpoint {
    fn read(path: &Path) -> Option<Self> {
        let file = OpenOptions::new()
            .read(true)
            .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
            .open(path)
            .ok()?;
        let stat = file.metadata().ok()?;
        if !stat.is_file() || stat.permissions().mode() & 0o077 != 0 {
            return None;
        }
        let mut bytes = Vec::new();
        file.take(4097).read_to_end(&mut bytes).ok()?;
        if bytes.len() > 4096 {
            return None;
        }
        let endpoint: Self = serde_json::from_slice(&bytes).ok()?;
        if endpoint.port == 0 || endpoint.password.is_empty() {
            return None;
        }
        Some(endpoint)
    }
}

#[derive(Clone)]
enum Upstream {
    Fixed(Arc<Endpoint>),
    Published(PathBuf),
}

#[derive(Clone)]
pub(crate) struct OpenCodeProxy {
    client: Client,
    upstream: Upstream,
    listener_port: u16,
}

impl OpenCodeProxy {
    pub(crate) fn new(port: u16, password_file: &Path) -> Result<Self, Box<dyn Error>> {
        let mut value = String::new();
        File::open(password_file)?
            .take(4097)
            .read_to_string(&mut value)?;
        let password = value.trim_end_matches(['\r', '\n']);
        if port == 0 || value.len() > 4096 || password.is_empty() {
            return Err("invalid OpenCode upstream credentials".into());
        }
        Self::with_upstream(Upstream::Fixed(Arc::new(Endpoint {
            port,
            password: password.to_owned(),
        })))
    }

    pub(crate) fn published(path: PathBuf) -> Result<Self, Box<dyn Error>> {
        if !path.is_absolute() {
            return Err("OpenCode endpoint file must be absolute".into());
        }
        Self::with_upstream(Upstream::Published(path))
    }

    fn with_upstream(upstream: Upstream) -> Result<Self, Box<dyn Error>> {
        Ok(Self {
            upstream,
            listener_port: 0,
            client: Client::builder()
                .no_proxy()
                .redirect(Policy::none())
                .retry(reqwest::retry::never())
                .connect_timeout(Duration::from_secs(5))
                .build()?,
        })
    }

    pub(crate) fn bind_listener(&mut self, port: u16) -> Result<(), &'static str> {
        if matches!(&self.upstream, Upstream::Fixed(endpoint) if endpoint.port == port) {
            return Err("OpenCode upstream cannot be the bridge itself");
        }
        self.listener_port = port;
        Ok(())
    }

    fn endpoint(&self) -> Option<Arc<Endpoint>> {
        let endpoint = match &self.upstream {
            Upstream::Fixed(endpoint) => endpoint.clone(),
            Upstream::Published(path) => Arc::new(Endpoint::read(path)?),
        };
        (endpoint.port != self.listener_port).then_some(endpoint)
    }
}

fn target(request: &Request, port: u16) -> Option<Url> {
    let incoming = request.uri().path_and_query()?.as_str();
    let suffix = incoming.strip_prefix(PREFIX)?;
    let target = Url::parse(&format!("http://127.0.0.1:{port}/api{suffix}")).ok()?;
    (target.path() == "/api" || target.path().starts_with("/api/")).then_some(target)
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
            "opencode_unavailable": status.is_server_error()
        })),
    )
        .into_response()
}

async fn forward(State(upstream): State<OpenCodeProxy>, request: Request) -> Response {
    let Some(endpoint) = upstream.endpoint() else {
        return failure(StatusCode::SERVICE_UNAVAILABLE, "OpenCode is not ready");
    };
    let Some(target) = target(&request, endpoint.port) else {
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
        .basic_auth("opencode", Some(&endpoint.password));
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
