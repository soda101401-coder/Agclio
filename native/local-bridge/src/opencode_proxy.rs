use crate::loopback_proxy::{loopback_client, relay};
use axum::{
    extract::{Request, State},
    http::{HeaderMap, StatusCode},
    response::{IntoResponse, Response},
    routing::{any, get},
    Json, Router,
};
use reqwest::{Client, Url};
use serde::Deserialize;
use serde_json::json;
use std::{
    error::Error,
    fs::OpenOptions,
    io::Read,
    os::unix::fs::{MetadataExt, OpenOptionsExt, PermissionsExt},
    path::{Path, PathBuf},
    sync::Arc,
};

const PREFIX: &str = "/api/opencode/x";
#[derive(Deserialize)]
struct Endpoint {
    port: u16,
    password: String,
    #[serde(default)]
    generation: Option<String>,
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
        let file = OpenOptions::new().read(true)
            .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK).open(password_file)?;
        let stat = file.metadata()?;
        if !stat.is_file() || stat.permissions().mode() & 0o077 != 0 ||
            stat.uid() != unsafe { libc::geteuid() } {
            return Err("OpenCode password file must be private and owned by the service user".into());
        }
        let mut value = String::new();
        file.take(4097).read_to_string(&mut value)?;
        let password = value.trim_end_matches(['\r', '\n']);
        if port == 0 || value.len() > 4096 || password.is_empty() {
            return Err("invalid OpenCode upstream credentials".into());
        }
        Self::with_upstream(Upstream::Fixed(Arc::new(Endpoint {
            port,
            password: password.to_owned(),
            generation: None,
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
            client: loopback_client()?,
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
        .route("/api/opencode/status", get(status))
        .route(PREFIX, any(forward))
        .route("/api/opencode/x/", any(forward))
        .route("/api/opencode/x/{*rest}", any(forward))
        .with_state(upstream)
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

fn info_version(info: &serde_json::Value) -> Option<&str> {
    let version = info.get("version")?.as_str()?;
    let base = version.split(['-', '+']).next()?;
    let mut parts = base.split('.');
    if parts.next()? != "2" || parts.next()?.parse::<u64>().is_err() ||
        parts.next()?.parse::<u64>().is_err() || parts.next().is_some() ||
        info.get("pid")?.as_u64()? == 0 ||
        !info.get("urls")?.is_array() || !info.get("paths")?.is_object() {
        return None;
    }
    Some(version)
}

async fn status(State(upstream): State<OpenCodeProxy>, headers: HeaderMap) -> Response {
    let Some(endpoint) = upstream.endpoint() else {
        return failure(StatusCode::SERVICE_UNAVAILABLE, "OpenCode is not configured");
    };
    if let Some(generation) = endpoint.generation.as_deref() {
        if headers.get("x-agclio-opencode-generation").and_then(|v| v.to_str().ok()) != Some(generation) {
            return failure(StatusCode::CONFLICT, "OpenCode runtime binding changed; retry the request");
        }
    }
    let response = upstream.client.get(format!("http://127.0.0.1:{}/api/info", endpoint.port))
        .basic_auth("opencode", Some(&endpoint.password))
        .timeout(std::time::Duration::from_secs(5)).send().await;
    if let Ok(mut response) = response {
        if response.status().is_success() {
            let mut body = Vec::new();
            loop {
                match response.chunk().await {
                    Ok(Some(chunk)) if body.len() + chunk.len() <= 64 * 1024 => body.extend_from_slice(&chunk),
                    Ok(None) => break,
                    _ => return failure(StatusCode::BAD_GATEWAY, "Invalid OpenCode identity response"),
                }
            }
            if let Ok(info) = serde_json::from_slice::<serde_json::Value>(&body) {
                if let Some(version) = info_version(&info) {
                    return Json(json!({"success": true, "installed": true, "running": true, "version": version})).into_response();
                }
            }
        }
    }
    failure(StatusCode::SERVICE_UNAVAILABLE, "OpenCode v2 did not pass authenticated readiness")
}

async fn forward(State(upstream): State<OpenCodeProxy>, request: Request) -> Response {
    let Some(endpoint) = upstream.endpoint() else {
        return failure(StatusCode::SERVICE_UNAVAILABLE, "OpenCode is not ready");
    };
    if let Some(generation) = endpoint.generation.as_deref() {
        if request.headers().get("x-agclio-opencode-generation").and_then(|v| v.to_str().ok()) != Some(generation) {
            return failure(StatusCode::CONFLICT, "OpenCode runtime binding changed; retry the request");
        }
    }
    let Some(target) = target(&request, endpoint.port) else {
        return failure(StatusCode::BAD_REQUEST, "Invalid OpenCode API path");
    };
    relay(&upstream.client, request, target, |outbound| {
        outbound.basic_auth("opencode", Some(&endpoint.password))
    })
    .await
    .unwrap_or_else(|_| failure(StatusCode::BAD_GATEWAY, "OpenCode did not answer"))
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn readiness_requires_native_v2_identity() {
        let mut info = json!({"version":"2.1.3-beta.1","pid":42,"urls":[],"paths":{}});
        assert_eq!(info_version(&info), Some("2.1.3-beta.1"));
        info["pid"] = json!(0);
        assert_eq!(info_version(&info), None);
        info["pid"] = json!(42);
        info["version"] = json!("1.2.3");
        assert_eq!(info_version(&info), None);
        assert_eq!(info_version(&json!({"version":"2.1.3"})), None);
    }
}
