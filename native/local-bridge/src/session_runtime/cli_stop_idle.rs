//! Host-triggered, busy-checked safe-stop valve for local CLI processes.
//!
//! Android App owns the lifecycle of its Linux environment, Rust Bridge, and child
//! CLI processes (start, wake, and idle-reap triggers). Rust never autonomously
//! kills Android CLIs on its own timer; instead, the host calls
//! `POST /api/local/cli/stop-idle` when its own lifecycle policy decides to reclaim
//! an idle provider, and Rust atomically verifies that no turn, mux/WS stream,
//! OAuth/auth flow, or host reservation is active before stopping the child CLI.

use std::time::Duration;

use axum::{
    extract::{DefaultBodyLimit, State},
    http::StatusCode,
    response::IntoResponse,
    routing::post,
    Json, Router,
};
use serde::Deserialize;
use serde_json::json;

use super::store::SessionStore;
use super::types::ProviderId;
use super::SessionRuntime;

#[derive(Clone)]
pub(crate) struct CliStopIdleState {
    pub runtime: Option<SessionRuntime>,
    pub store: Option<SessionStore>,
    pub codex: Option<crate::codex_host::Host>,
    pub claude: Option<crate::claude_stdio::Host>,
    pub opencode: Option<crate::opencode_host::Host>,
    pub dsh: Option<crate::dsh_host::Host>,
    pub agy_hub: Option<crate::agy_hub_host::LocalInventory>,
    pub paseo: Option<crate::paseo_host::Host>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub(crate) struct StopIdleRequest {
    pub provider: ProviderId,
    #[serde(default)]
    pub runtime_id: Option<String>,
    #[serde(default)]
    pub generation: Option<String>,
    #[serde(default)]
    pub profile: Option<String>,
    #[serde(default)]
    pub idle_after_ms: Option<u64>,
}

pub(crate) fn routes<S: Clone + Send + Sync + 'static>(state: CliStopIdleState) -> Router<S> {
    Router::new()
        .route("/api/local/cli/stop-idle", post(stop_idle))
        .layer(DefaultBodyLimit::max(64 * 1024))
        .with_state(state)
}

async fn stop_idle(
    State(state): State<CliStopIdleState>,
    Json(req): Json<StopIdleRequest>,
) -> impl IntoResponse {
    if state
        .runtime
        .as_ref()
        .is_some_and(|r| r.independent_host_work())
    {
        return (
            StatusCode::OK,
            Json(json!({
                "success": true,
                "provider": req.provider.as_str(),
                "stopped": 0,
                "busy": true,
            })),
        );
    }

    let idle_after = Duration::from_millis(req.idle_after_ms.unwrap_or(0));
    let runtime_filter = req.runtime_id.as_deref().filter(|s| !s.trim().is_empty());
    let generation_filter = req.generation.as_deref().filter(|s| !s.trim().is_empty());

    if let Some(rt) = runtime_filter {
        if state
            .store
            .as_ref()
            .is_some_and(|s| s.runtime_has_active_work(req.provider, rt))
        {
            return (
                StatusCode::OK,
                Json(json!({
                    "success": true,
                    "provider": req.provider.as_str(),
                    "stopped": 0,
                    "busy": true,
                })),
            );
        }
    }

    let (stopped, had_live) = match req.provider {
        ProviderId::Codex => match &state.codex {
            Some(host) => {
                let had_live = host.active_count() > 0;
                let stopped = match (runtime_filter, generation_filter) {
                    (Some(rt), Some(generation)) => usize::from(host.reap_resident(rt, generation).await),
                    _ => host.reap_idle(idle_after).await,
                };
                (stopped, had_live)
            }
            None => (0, false),
        },
        ProviderId::Claude => match &state.claude {
            Some(host) => {
                let had_live = host.active_count() > 0;
                let stopped = match (runtime_filter, generation_filter) {
                    (Some(rt), Some(generation)) => {
                        usize::from(host.reap_resident(rt, generation, idle_after).await)
                    }
                    _ => host.reap_idle(idle_after).await,
                };
                (stopped, had_live)
            }
            None => (0, false),
        },
        ProviderId::Opencode => match &state.opencode {
            Some(host) => {
                let had_live = host.active_count() > 0;
                let stopped = match (runtime_filter, generation_filter) {
                    (Some(rt), Some(generation)) => {
                        usize::from(host.reap_resident(rt, generation, state.store.as_ref()).await)
                    }
                    _ => host.reap_idle(idle_after, state.store.as_ref()).await,
                };
                (stopped, had_live)
            }
            None => (0, false),
        },
        ProviderId::Dsh => match &state.dsh {
            Some(host) => {
                let had_live = host.occupied_count() > 0;
                let stopped = match (
                    req.profile.as_deref().filter(|s| !s.trim().is_empty()),
                    runtime_filter,
                    generation_filter,
                ) {
                    (Some(profile), Some(rt), Some(generation)) => usize::from(
                        host.reap_resident(profile, rt, generation, idle_after, state.store.as_ref())
                            .await,
                    ),
                    _ => host.reap_idle(idle_after, state.store.as_ref()).await,
                };
                (stopped, had_live)
            }
            None => (0, false),
        },
        ProviderId::Agy => match &state.agy_hub {
            Some(host) => {
                let had_live = host.has_live();
                let stopped = match (runtime_filter, generation_filter) {
                    (Some(rt), Some(generation)) => usize::from(
                        host.reap_resident(rt, generation, idle_after, state.store.as_ref())
                            .await,
                    ),
                    _ => host.reap_idle(idle_after, state.store.as_ref()).await,
                };
                (stopped, had_live)
            }
            None => (0, false),
        },
        ProviderId::Paseo => match &state.paseo {
            Some(host) => {
                let had_live = host.occupied_count() > 0;
                let stopped = match (runtime_filter, generation_filter) {
                    (Some(rt), Some(generation)) => usize::from(
                        host.reap_resident(rt, generation, idle_after, state.store.as_ref())
                            .await,
                    ),
                    _ => host.reap_idle(idle_after, state.store.as_ref()).await,
                };
                (stopped, had_live)
            }
            None => (0, false),
        },
        _ => (0, false),
    };

    let busy = had_live && stopped == 0;
    (
        StatusCode::OK,
        Json(json!({
            "success": true,
            "provider": req.provider.as_str(),
            "stopped": stopped,
            "busy": busy,
        })),
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    fn empty_state() -> CliStopIdleState {
        CliStopIdleState {
            runtime: None,
            store: None,
            codex: None,
            claude: None,
            opencode: None,
            dsh: None,
            agy_hub: None,
            paseo: None,
        }
    }

    #[tokio::test]
    async fn stop_idle_reports_idle_when_no_host_is_running() {
        let state = empty_state();
        let router = routes::<()>(state);
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let server = tokio::spawn(async move {
            let _ = axum::serve(listener, router).await;
        });
        let client = reqwest::Client::builder().no_proxy().build().unwrap();
        let resp = client
            .post(format!("http://{addr}/api/local/cli/stop-idle"))
            .json(&json!({ "provider": "opencode", "idleAfterMs": 0 }))
            .send()
            .await
            .unwrap();
        assert_eq!(resp.status(), reqwest::StatusCode::OK);
        let body: serde_json::Value = resp.json().await.unwrap();
        assert_eq!(body["success"], true);
        assert_eq!(body["provider"], "opencode");
        assert_eq!(body["stopped"], 0);
        assert_eq!(body["busy"], false);
        server.abort();
    }

    #[tokio::test]
    async fn stop_idle_reports_busy_when_host_work_is_active() {
        let runtime = SessionRuntime::builder()
            .with_host_work(std::sync::Arc::new(|| true))
            .build();
        let mut state = empty_state();
        state.runtime = Some(runtime);
        let router = routes::<()>(state);
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let server = tokio::spawn(async move {
            let _ = axum::serve(listener, router).await;
        });
        let client = reqwest::Client::builder().no_proxy().build().unwrap();
        let resp = client
            .post(format!("http://{addr}/api/local/cli/stop-idle"))
            .json(&json!({ "provider": "codex" }))
            .send()
            .await
            .unwrap();
        assert_eq!(resp.status(), reqwest::StatusCode::OK);
        let body: serde_json::Value = resp.json().await.unwrap();
        assert_eq!(body["success"], true);
        assert_eq!(body["stopped"], 0);
        assert_eq!(body["busy"], true);
        server.abort();
    }
}
