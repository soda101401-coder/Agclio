use crate::{auth, legacy_ws, loopback_proxy};
use axum::{
    extract::{Request, State},
    http::{HeaderName, StatusCode},
    response::{IntoResponse, Response},
    routing::any,
    Json, Router,
};
use reqwest::{Client, Url};
use serde::Deserialize;
use serde_json::json;
use std::{error::Error, path::Path, time::Duration};

#[derive(Deserialize)]
struct ServerIdentity {
    pid: u32,
    port: String,
    generation: Option<String>,
}

const GENERATION_HEADER: &str = "x-agclio-bridge-generation";
const PROBE_TIMEOUT: Duration = Duration::from_secs(2);
const MAX_INFO: usize = 16 * 1024;

#[derive(Clone)]
pub(crate) struct LegacyGo {
    pub(crate) client: Client,
    header: HeaderName,
    port: u16,
    owner_pid: Option<u32>,
    generation: Option<String>,
}

impl LegacyGo {
    pub(crate) fn new(port: u16, token: &Path) -> Result<Self, Box<dyn Error>> {
        if port == 0 {
            return Err("invalid Go Bridge port".into());
        }
        Ok(Self {
            client: loopback_proxy::loopback_client()?,
            header: auth::read_framed_header(token)?,
            port,
            owner_pid: None,
            generation: None,
        })
    }

    pub(crate) fn port(&self) -> u16 {
        self.port
    }

    async fn probe(&self) -> Option<ServerIdentity> {
        tokio::time::timeout(PROBE_TIMEOUT, async {
            let mut response = self
                .client
                .get(format!("http://127.0.0.1:{}/api/server/info", self.port))
                .header(self.header.clone(), "1")
                .send()
                .await
                .ok()?;
            if response.status() != StatusCode::OK {
                return None;
            }
            let mut data = Vec::new();
            while let Some(chunk) = response.chunk().await.ok()? {
                if chunk.len() > MAX_INFO - data.len() {
                    return None;
                }
                data.extend_from_slice(&chunk);
            }
            let mut identity: ServerIdentity = serde_json::from_slice(&data).ok()?;
            // Old Go builds omit the generation. An advertised malformed one is not trusted.
            if identity.generation.as_deref() == Some("") {
                identity.generation = None;
            }
            if identity.generation.as_deref().is_some_and(|value| {
                value.len() != 32 || !value.bytes().all(|byte| byte.is_ascii_hexdigit())
            }) {
                return None;
            }
            (identity.pid > 1 && identity.port.parse::<u16>().ok() == Some(self.port))
                .then_some(identity)
        })
        .await
        .ok()
        .flatten()
    }

    pub(crate) async fn bind_owner(&mut self) -> Result<u32, &'static str> {
        let owner = self
            .probe()
            .await
            .ok_or("Go Bridge capability probe failed")?;
        self.owner_pid = Some(owner.pid);
        self.generation = owner.generation;
        Ok(owner.pid)
    }

    pub(crate) fn authorize(&self, request: reqwest::RequestBuilder) -> reqwest::RequestBuilder {
        let request = request.header(self.header.clone(), "1");
        match &self.generation {
            Some(generation) => request.header(GENERATION_HEADER, generation),
            None => request,
        }
    }

    pub(crate) fn routes<S>(self) -> Router<S>
    where
        S: Clone + Send + Sync + 'static,
    {
        Router::new()
            .route("/api/bridge/upstream", axum::routing::get(upstream_status))
            .route("/ws", any(legacy_ws::forward))
            .route("/api/codex/ws", any(legacy_ws::forward))
            .route("/api/claude/session", any(legacy_ws::forward))
            .route("/api/claude/voice", any(legacy_ws::forward))
            .route("/api/agy/accounts", any(forward))
            .route("/api/agy/accounts/{*rest}", any(forward))
            .route("/api/agy/hub/diag", any(forward))
            .route("/api/auth/{*rest}", any(forward))
            .route("/api/codex/status", any(forward))
            .route("/api/codex/rpc", any(forward))
            .route("/api/codex/requests", any(forward))
            .route("/api/codex/requests/{*rest}", any(forward))
            .route("/api/codex/turns-meta", any(forward))
            .route("/api/claude/status", any(forward))
            .route("/api/claude/usage", any(forward))
            .route("/api/claude/auth/{*rest}", any(forward))
            .route("/api/claude/sessions", any(forward))
            .route("/api/claude/sessions/{*rest}", any(forward))
            .with_state(self)
    }
}

impl LegacyGo {
    pub(crate) fn target(&self, request: &Request) -> Option<Url> {
        let uri = request.uri();
        let path = uri.path();
        let lower = path.to_ascii_lowercase();
        if lower.contains("%2f") || lower.contains("%5c") {
            return None;
        }
        let target = Url::parse(&format!(
            "http://127.0.0.1:{}{}",
            self.port,
            uri.path_and_query()?
        ))
        .ok()?;
        (target.path() == path).then_some(target)
    }
}

async fn upstream_status(State(go): State<LegacyGo>) -> Response {
    let current = go.probe().await;
    let current_pid = current.as_ref().map(|owner| owner.pid);
    let ready = current
        .as_ref()
        .is_some_and(|owner| Some(owner.pid) == go.owner_pid && owner.generation == go.generation);
    let state = if ready {
        "ready"
    } else if current.is_some() {
        "changed"
    } else {
        "unavailable"
    };
    (
        if ready {
            StatusCode::OK
        } else {
            StatusCode::SERVICE_UNAVAILABLE
        },
        Json(json!({"state": state, "pid": current_pid, "expectedPid": go.owner_pid})),
    )
        .into_response()
}

async fn forward(State(go): State<LegacyGo>, request: Request) -> Response {
    let Some(target) = go.target(&request) else {
        return StatusCode::BAD_REQUEST.into_response();
    };
    loopback_proxy::relay(&go.client, request, target, |outbound| {
        go.authorize(outbound)
    })
    .await
    .unwrap_or_else(|_| {
        (
            StatusCode::BAD_GATEWAY,
            Json(json!({"success": false, "error": "Go Bridge did not answer"})),
        )
            .into_response()
    })
}
