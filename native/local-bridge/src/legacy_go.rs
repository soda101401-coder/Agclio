use crate::{auth, codex_account, legacy_ws, loopback_proxy, server_info};
use axum::{
    extract::{Request, State},
    http::{HeaderMap, HeaderName, StatusCode},
    response::{IntoResponse, Response},
    routing::any,
    Json, Router,
};
use reqwest::{Client, Url};
use serde::{de::DeserializeOwned, Deserialize};
use serde_json::{json, Map, Value};
use std::{
    error::Error,
    path::Path,
    sync::Arc,
    time::{Duration, Instant},
};

#[derive(Deserialize)]
struct ServerIdentity {
    pid: u32,
    port: String,
    generation: Option<String>,
    #[serde(flatten)]
    metadata: Option<RuntimeMetadata>,
}

#[derive(Deserialize, serde::Serialize)]
#[serde(rename_all = "camelCase")]
struct RuntimeMetadata {
    version: String,
    os: String,
    arch: String,
    hostname: String,
    home: String,
    workspace_dir: String,
    bind: String,
    hub_port: String,
    uptime: f64,
}

struct VerifiedRuntime {
    identity: ServerIdentity,
    observed: Instant,
}

const GENERATION_HEADER: &str = "x-agclio-bridge-generation";
const PROBE_TIMEOUT: Duration = Duration::from_secs(2);
const MAX_INFO: usize = 16 * 1024;

#[derive(Clone)]
pub(crate) struct LegacyGo {
    pub(crate) client: Client,
    header: HeaderName,
    pub(crate) login: Arc<tokio::sync::Mutex<()>>,
    port: u16,
    owner: Option<Arc<VerifiedRuntime>>,
}

impl LegacyGo {
    pub(crate) fn new(port: u16, token: &Path) -> Result<Self, Box<dyn Error>> {
        if port == 0 {
            return Err("invalid Go Bridge port".into());
        }
        Ok(Self {
            client: loopback_proxy::loopback_client()?,
            header: auth::read_framed_header(token)?,
            login: Arc::new(tokio::sync::Mutex::new(())),
            port,
            owner: None,
        })
    }

    pub(crate) fn port(&self) -> u16 {
        self.port
    }

    fn get(&self, path: &str) -> reqwest::RequestBuilder {
        self.client.get(self.url(path))
    }

    pub(crate) fn url(&self, path: &str) -> String {
        format!("http://127.0.0.1:{}{path}", self.port)
    }

    async fn probe(&self) -> Option<ServerIdentity> {
        let mut identity: ServerIdentity = read_json(
            self.get("/api/server/info")
                .header(self.header.clone(), "1"),
            MAX_INFO,
        )
        .await?;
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
    }

    pub(crate) async fn bind_owner(&mut self) -> Result<u32, &'static str> {
        let owner = self
            .probe()
            .await
            .ok_or("Go Bridge capability probe failed")?;
        let pid = owner.pid;
        self.owner = Some(Arc::new(VerifiedRuntime {
            identity: owner,
            observed: Instant::now(),
        }));
        Ok(pid)
    }

    pub(crate) fn authorize(&self, request: reqwest::RequestBuilder) -> reqwest::RequestBuilder {
        let request = request.header(self.header.clone(), "1");
        match self
            .owner
            .as_ref()
            .and_then(|owner| owner.identity.generation.as_ref())
        {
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
            .route("/api/server/info", any(runtime_info))
            .route("/api/status", any(runtime_status))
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
            .route(
                "/api/codex/account/rpc",
                axum::routing::post(codex_account::rpc),
            )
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

async fn read_json<T: DeserializeOwned>(
    request: reqwest::RequestBuilder,
    limit: usize,
) -> Option<T> {
    tokio::time::timeout(PROBE_TIMEOUT, async {
        let mut response = request.send().await.ok()?;
        if response.status() != StatusCode::OK {
            return None;
        }
        let mut data = Vec::new();
        while let Some(chunk) = response.chunk().await.ok()? {
            if chunk.len() > limit - data.len() {
                return None;
            }
            data.extend_from_slice(&chunk);
        }
        serde_json::from_slice(&data).ok()
    })
    .await
    .ok()
    .flatten()
}

#[derive(Deserialize)]
struct RuntimeStatus {
    status: String,
    version: String,
    uptime: f64,
    hub: Map<String, Value>,
    pool: Map<String, Value>,
}

async fn runtime_status(State(go): State<LegacyGo>) -> Response {
    const MAX_STATUS: usize = 1024 * 1024;
    let status: Option<RuntimeStatus> =
        read_json(go.authorize(go.get("/api/status")), MAX_STATUS).await;
    let Some(status) = status else {
        return (
            StatusCode::SERVICE_UNAVAILABLE,
            Json(json!({"status": "unavailable", "error": "Go Bridge status is unavailable"})),
        )
            .into_response();
    };
    Json(json!({
        "status": status.status,
        "version": status.version,
        "uptime": status.uptime,
        "timestamp": crate::timestamp(),
        "hub": status.hub,
        "pool": status.pool,
    }))
    .into_response()
}

async fn upstream_status(State(go): State<LegacyGo>) -> Response {
    let current = go.probe().await;
    let current_pid = current.as_ref().map(|owner| owner.pid);
    let expected_pid = go.owner.as_ref().map(|owner| owner.identity.pid);
    let ready = current
        .as_ref()
        .zip(go.owner.as_ref())
        .is_some_and(|(current, expected)| {
            current.pid == expected.identity.pid
                && current.generation == expected.identity.generation
        });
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
        Json(json!({"state": state, "pid": current_pid, "expectedPid": expected_pid})),
    )
        .into_response()
}

async fn runtime_info(State(go): State<LegacyGo>, headers: HeaderMap) -> Response {
    let Some(owner) = go.owner else {
        return StatusCode::SERVICE_UNAVAILABLE.into_response();
    };
    let Some(metadata) = owner.identity.metadata.as_ref() else {
        return (
            StatusCode::SERVICE_UNAVAILABLE,
            Json(json!({"success": false, "error": "Go runtime metadata is unavailable"})),
        )
            .into_response();
    };
    let (via_proxy, public_base) =
        server_info::request_address(&headers, &format!("127.0.0.1:{}", go.port));
    let mut result = serde_json::to_value(metadata).expect("runtime metadata is serializable");
    result["pid"] = json!(owner.identity.pid);
    result["port"] = json!(owner.identity.port);
    result["uptime"] = json!(metadata.uptime + owner.observed.elapsed().as_secs_f64());
    result["viaProxy"] = json!(via_proxy);
    result["publicBase"] = json!(public_base);
    if let Some(generation) = &owner.identity.generation {
        result["generation"] = json!(generation);
    }
    Json(result).into_response()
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
