//! Component repository read/mutation routes and job endpoints.
use super::{jobs, Store, ToolWorkspace, ALL_SHARED_TOOLS, ALL_CLI_TOOLS,
    build_http_client, current_component_releases, inventory_payload,
    known_tool, online_tool_versions, select_release, versioned_tool};
use axum::{
    extract::{rejection::JsonRejection, Query, State},
    http::StatusCode,
    response::{IntoResponse, Response},
    routing::{get, post},
    Json, Router,
};
use serde::Deserialize;
use std::{collections::HashMap, io, path::PathBuf, sync::{Arc, Mutex}};

#[derive(Clone)]
pub struct ComponentsState {
    pub store: Store,
    pub(super) jobs: Arc<Mutex<HashMap<String, jobs::JobEntry>>>,
}

impl ComponentsState {
    pub fn new(root: PathBuf, server_managed: bool) -> Self {
        let store = if server_managed { Store::for_server(root) } else { Store::new(root) };
        let jobs = jobs::restore(&store);
        Self { store, jobs: Arc::new(Mutex::new(jobs)) }
    }

    pub fn routes<S>(self) -> Router<S>
    where
        S: Clone + Send + Sync + 'static,
    {
        Router::new()
            .route("/api/components/inventory", get(http_inventory))
            .route("/api/components/versions", get(http_versions))
            .route("/api/components/latest", get(http_latest))
            .route("/api/components/select", post(http_select))
            .route("/api/components/clear-cache", post(http_clear_cache))
            .route("/api/components/install", post(jobs::install))
            .route("/api/components/jobs", get(jobs::list))
            .route("/api/components/jobs/{tool}", get(jobs::observe))
            .route("/api/components/jobs/{tool}/cancel", post(jobs::cancel))
            .with_state(self)
    }
}

async fn http_inventory(State(state): State<ComponentsState>) -> Json<serde_json::Value> {
    let store = state.store.clone();
    match tokio::task::spawn_blocking(move || inventory_payload(&store, ALL_SHARED_TOOLS.iter().chain(ALL_CLI_TOOLS.iter()).copied())).await {
        Ok(payload) => Json(payload),
        Err(error) => Json(serde_json::json!({
            "success": false,
            "error": error.to_string(),
        })),
    }
}

#[derive(Deserialize)]
struct VersionsQuery {
    tool: String,
}

async fn http_latest(State(state): State<ComponentsState>, Query(q): Query<VersionsQuery>) -> Response {
    if !known_tool(&q.tool) {
        return (StatusCode::BAD_REQUEST, Json(serde_json::json!({"success": false, "error": "unknown tool"}))).into_response();
    }
    let result = async {
        let client = build_http_client()?;
        let releases = current_component_releases(&client, &state.store, &q.tool).await?;
        releases.into_iter().next().map(|release| release.version).ok_or_else(|| "empty release".to_owned())
    }.await;
    match result {
        Ok(version) => Json(serde_json::json!({"success": true, "tool": q.tool, "version": version})).into_response(),
        Err(error) => (StatusCode::BAD_GATEWAY, Json(serde_json::json!({"success": false, "error": error}))).into_response(),
    }
}

async fn http_versions(Query(q): Query<VersionsQuery>) -> Response {
    if !versioned_tool(&q.tool) {
        return (
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({
                "success": false,
                "error": format!("online version selection is not supported for {}", q.tool),
            })),
        )
            .into_response();
    }
    let client = match build_http_client() {
        Ok(c) => c,
        Err(e) => {
            return (
                StatusCode::INTERNAL_SERVER_ERROR,
                Json(serde_json::json!({"success": false, "error": e})),
            )
                .into_response()
        }
    };
    match online_tool_versions(&client, &q.tool).await {
        Ok(choices) => {
            let versions: Vec<String> = choices.into_iter().map(|c| c.version).collect();
            Json(serde_json::json!({
                "success": true,
                "tool": q.tool,
                "versions": versions,
            }))
            .into_response()
        }
        Err(e) => (
            StatusCode::BAD_GATEWAY,
            Json(serde_json::json!({"success": false, "error": e})),
        )
            .into_response(),
    }
}

#[derive(Deserialize)]
struct SelectRequest {
    tool: String,
    version: serde_json::Value,
    #[serde(default)]
    target: Option<String>,
}

pub(super) fn invalid_body(error: JsonRejection) -> Response {
    (
        error.status(),
        Json(serde_json::json!({"success": false, "error": error.body_text()})),
    )
        .into_response()
}

async fn http_select(
    State(state): State<ComponentsState>,
    body: Result<Json<SelectRequest>, JsonRejection>,
) -> Response {
    let Json(req) = match body {
        Ok(body) => body,
        Err(error) => return invalid_body(error),
    };
    if !known_tool(&req.tool) {
        return (
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({"success": false, "error": "unknown tool"})),
        )
            .into_response();
    }
    let res = match &req.version {
        serde_json::Value::Null => select_release(&state.store, &req.tool, None, req.target.as_deref()),
        serde_json::Value::String(v) => select_release(&state.store, &req.tool, Some(v.as_str()), req.target.as_deref()),
        _ => Err(io::Error::other("version must be a string or null")),
    };
    match res {
        Ok(()) => Json(serde_json::json!({
            "success": true,
            "inventory": state.store.inventory_tool(&req.tool),
        }))
        .into_response(),
        Err(e) => (
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({"success": false, "error": e.to_string()})),
        )
            .into_response(),
    }
}

#[derive(Deserialize)]
struct ClearCacheRequest {
    tool: String,
}

async fn http_clear_cache(
    State(state): State<ComponentsState>,
    body: Result<Json<ClearCacheRequest>, JsonRejection>,
) -> Response {
    let Json(req) = match body {
        Ok(body) => body,
        Err(error) => return invalid_body(error),
    };
    if !known_tool(&req.tool) {
        return (
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({"success": false, "error": "unknown tool"})),
        )
            .into_response();
    }
    match ToolWorkspace::open(&state.store, &req.tool).and_then(|ws| ws.clear_archives()) {
        Ok(()) => Json(serde_json::json!({
            "success": true,
            "message": "Download cache cleared",
        }))
        .into_response(),
        Err(e) => (
            StatusCode::CONFLICT,
            Json(serde_json::json!({"success": false, "error": e.to_string()})),
        )
            .into_response(),
    }
}

