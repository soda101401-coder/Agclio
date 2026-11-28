use crate::{auth, legacy_ws, loopback_proxy};
use axum::{
    extract::{Request, State},
    http::{HeaderName, StatusCode},
    response::{IntoResponse, Response},
    routing::any,
    Json, Router,
};
use reqwest::{Client, Url};
use serde_json::json;
use std::{error::Error, path::Path};

#[derive(Clone)]
pub(crate) struct LegacyGo {
    pub(crate) client: Client,
    pub(crate) header: HeaderName,
    port: u16,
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
        })
    }

    pub(crate) fn port(&self) -> u16 {
        self.port
    }

    pub(crate) fn routes<S>(self) -> Router<S>
    where
        S: Clone + Send + Sync + 'static,
    {
        Router::new()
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

async fn forward(State(go): State<LegacyGo>, request: Request) -> Response {
    let Some(target) = go.target(&request) else {
        return StatusCode::BAD_REQUEST.into_response();
    };
    loopback_proxy::relay(&go.client, request, target, |outbound| {
        outbound.header(go.header, "1")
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
