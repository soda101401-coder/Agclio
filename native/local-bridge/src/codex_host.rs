//! One independently running host; Codex is a replaceable child binding.
use crate::codex_stdio::{self, Codex, LaunchPlan};
use axum::{
    extract::{Request, State},
    http::StatusCode,
    middleware::{self, Next},
    response::{IntoResponse, Response},
    routing::post,
    Json, Router,
};
use serde::Deserialize;
use serde_json::{json, Value};
use std::{io, path::PathBuf, sync::Arc};
use tokio::sync::{Mutex, watch};

#[derive(Clone)]
struct Host {
    core: Arc<str>,
    active: Arc<Mutex<Option<Codex>>>,
    operations: Arc<Mutex<()>>,
    shutdown: watch::Receiver<bool>,
}

impl Host {
    async fn stop_locked(&self, expected: Option<u64>) -> io::Result<()> {
        let current = self.active.lock().await.clone();
        if let Some(codex) = current {
            if expected.is_some_and(|generation| generation != codex.generation()) {
                return Err(io::Error::new(io::ErrorKind::InvalidInput, "Codex binding changed before stop"));
            }
            codex.stop().await?;
            self.active.lock().await.take();
        }
        Ok(())
    }

    async fn bind(&self, plan: LaunchPlan) -> io::Result<u64> {
        let _operation = self.operations.lock().await;
        if *self.shutdown.borrow() {
            return Err(io::Error::other("Bridge is stopping"));
        }
        self.stop_locked(None).await?;
        let (stop, _) = watch::channel(false);
        let codex = Codex::start(&self.core, plan, stop).await?;
        if *self.shutdown.borrow() {
            codex.stop().await?;
            return Err(io::Error::other("Bridge is stopping"));
        }
        let generation = codex.generation();
        *self.active.lock().await = Some(codex);
        Ok(generation)
    }

    async fn stop(&self, generation: Option<u64>) -> io::Result<()> {
        let _operation = self.operations.lock().await;
        self.stop_locked(generation).await
    }
}

fn outcome(result: io::Result<()>) -> (StatusCode, Json<Value>) {
    match result {
        Ok(()) => (StatusCode::OK, Json(json!({"success": true}))),
        Err(error) => (StatusCode::SERVICE_UNAVAILABLE,
            Json(json!({"success": false, "error": error.to_string()}))),
    }
}

async fn bind(State(host): State<Host>, Json(plan): Json<LaunchPlan>) -> (StatusCode, Json<Value>) {
    // A disconnected Android request must not cancel a partially started process.
    match tokio::spawn(async move { host.bind(plan).await }).await
        .unwrap_or_else(|_| Err(io::Error::other("Codex binding task stopped"))) {
        Ok(generation) => (StatusCode::OK, Json(json!({"success": true, "generation": generation}))),
        Err(error) => outcome(Err(error)),
    }
}

#[derive(Deserialize)]
struct StopRequest {
    generation: u64,
}

async fn stop(State(host): State<Host>, Json(request): Json<StopRequest>) -> (StatusCode, Json<Value>) {
    let result = tokio::spawn(async move { host.stop(Some(request.generation)).await }).await
        .unwrap_or_else(|_| Err(io::Error::other("Codex stop task stopped")));
    if let Err(error) = &result {
        if error.kind() == io::ErrorKind::InvalidInput {
            return (StatusCode::CONFLICT, Json(json!({"success": false, "error": error.to_string()})));
        }
    }
    outcome(result)
}

async fn select(State(host): State<Host>, mut request: Request, next: Next) -> Response {
    let current = host.active.lock().await.clone();
    // Optional for legacy callers, required by the current direct Android client.
    // Check against the captured instance, not a second read of the active binding.
    if let Some(expected) = request.headers().get("x-agclio-codex-generation") {
        let matches = expected.to_str().ok().and_then(|value| value.parse::<u64>().ok())
            .zip(current.as_ref().map(Codex::generation))
            .is_some_and(|(expected, actual)| expected == actual);
        if !matches {
            return (StatusCode::CONFLICT, Json(json!({
                "success": false, "error": "Codex binding changed; reconnect before retrying",
                "outcome": "notDispatched", "codex_unavailable": true
            }))).into_response();
        }
    }
    if let Some(codex) = current {
        request.extensions_mut().insert(codex);
        return next.run(request).await;
    }
    if request.uri().path() == "/api/codex/status" {
        // Do not report an idle host while a bind/stop operation is in flight.
        let Ok(_operation) = host.operations.try_lock() else {
            return (StatusCode::SERVICE_UNAVAILABLE, Json(json!({
                "success": false, "error": "Codex binding is changing"
            }))).into_response();
        };
        // Recheck after the operation gate: a bind may have completed since
        // the initial captured selection.
        if host.active.lock().await.is_some() {
            return (StatusCode::SERVICE_UNAVAILABLE, Json(json!({
                "success": false, "error": "Codex binding changed"
            }))).into_response();
        }
        return Json(json!({"success": true, "running": false, "bound": false})).into_response();
    }
    (StatusCode::SERVICE_UNAVAILABLE, Json(json!({
        "success": false, "codex_unavailable": true, "error": "Codex has no active runtime binding"
    }))).into_response()
}

pub(crate) fn routes<S: Clone + Send + Sync + 'static>(
    core: PathBuf, shutdown: watch::Receiver<bool>,
) -> io::Result<Router<S>> {
    if !core.is_absolute() || !core.is_file() {
        return Err(io::Error::other("Invalid runtime core path"));
    }
    let core: Arc<str> = core.into_os_string().into_string()
        .map_err(|_| io::Error::other("Invalid runtime core path encoding"))?.into();
    let host = Host {
        core, active: Arc::new(Mutex::new(None)),
        operations: Arc::new(Mutex::new(())), shutdown,
    };
    let stopping = host.clone();
    tokio::spawn(async move {
        crate::wait_for_shutdown(stopping.shutdown.clone()).await;
        let _ = stopping.stop(None).await;
    });
    Ok(codex_stdio::protocol_routes()
        .route_layer(middleware::from_fn_with_state(host.clone(), select))
        .merge(Router::new()
            .route("/api/local/codex/bind", post(bind))
            .route("/api/local/codex/stop", post(stop))
            .layer(axum::extract::DefaultBodyLimit::max(256 * 1024))
            .with_state(host)))
}
