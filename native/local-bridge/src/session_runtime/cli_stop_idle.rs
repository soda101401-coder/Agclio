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
}

pub(crate) struct ResidentTarget<'a> {
    pub runtime: &'a str,
    pub generation: &'a str,
    pub profile: Option<&'a str>,
}

impl CliStopIdleState {
    fn has_live(&self, provider: ProviderId) -> bool {
        match provider {
            ProviderId::Codex => self.codex.as_ref().is_some_and(|host| host.active_count() > 0),
            ProviderId::Claude => self.claude.as_ref().is_some_and(|host| host.active_count() > 0),
            ProviderId::Opencode => self.opencode.as_ref().is_some_and(|host| host.active_count() > 0),
            ProviderId::Dsh => self.dsh.as_ref().is_some_and(|host| host.occupied_count() > 0),
            ProviderId::Agy => self.agy_hub.as_ref().is_some_and(|host| host.has_live()),
            _ => false,
        }
    }

    // The caller decides when to reap and checks work leases; both policies
    // use these same native stop operations and their provider-specific receipts.
    pub(crate) async fn reap(
        &self,
        provider: ProviderId,
        idle_after: Duration,
        target: Option<ResidentTarget<'_>>,
    ) -> usize {
        let store = self.store.as_ref();
        match provider {
            ProviderId::Codex => {
                let Some(host) = &self.codex else { return 0 };
                match target {
                    Some(t) => usize::from(host.reap_resident(t.runtime, t.generation, t.profile).await),
                    None => host.reap_idle(idle_after).await,
                }
            }
            ProviderId::Claude => {
                let Some(host) = &self.claude else { return 0 };
                match target {
                    Some(t) => usize::from(host.reap_resident(t.runtime, t.generation, t.profile, idle_after).await),
                    None => host.reap_idle(idle_after).await,
                }
            }
            ProviderId::Opencode => {
                let Some(host) = &self.opencode else { return 0 };
                match target {
                    Some(t) => usize::from(host.reap_resident(t.runtime, t.generation, t.profile, store).await),
                    None => host.reap_idle(idle_after, store).await,
                }
            }
            ProviderId::Dsh => {
                let Some(host) = &self.dsh else { return 0 };
                match target {
                    Some(ResidentTarget { runtime, generation, profile: Some(profile) }) => {
                        usize::from(host.reap_resident(profile, runtime, generation, idle_after, store).await)
                    }
                    Some(_) => 0,
                    None => host.reap_idle(idle_after, store).await,
                }
            }
            ProviderId::Agy => {
                let Some(host) = &self.agy_hub else { return 0 };
                match target {
                    Some(t) => usize::from(host.reap_resident(t.runtime, t.generation, t.profile, idle_after, store).await),
                    None => host.reap_idle(idle_after, store).await,
                }
            }
            _ => 0,
        }
    }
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

fn resolve_stop_target(req: &StopIdleRequest, android: bool) -> Result<Option<ResidentTarget<'_>>, &'static str> {
    let runtime = req.runtime_id.as_deref().filter(|s| !s.trim().is_empty());
    let generation = req.generation.as_deref().filter(|s| !s.trim().is_empty());
    let profile = req.profile.as_deref().filter(|s| super::types::valid_profile(s));
    match (runtime, generation, profile) {
        (Some(runtime), Some(generation), Some(profile)) => Ok(Some(ResidentTarget { runtime, generation, profile: Some(profile) })),
        (None, None, None) if !android && req.runtime_id.is_none() && req.generation.is_none() && req.profile.is_none() => Ok(None),
        _ => Err("Idle retirement requires the observed runtime, generation and profile"),
    }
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
    let target = match resolve_stop_target(&req, crate::bootstrap::android().is_some()) {
        Ok(target) => target,
        Err(error) => return (StatusCode::BAD_REQUEST, Json(json!({"success":false,"error":error}))),
    };
    let runtime_filter = target.as_ref().map(|t| t.runtime);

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

    let had_live = state.has_live(req.provider);
    let stopped = state.reap(req.provider, idle_after, target).await;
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
        }
    }

    #[test]
    fn scoped_stop_never_degrades_to_global_reap() {
        for incomplete in [json!({"provider":"codex"}),json!({"provider":"codex","runtimeId":"app:linux:a","profile":"work"}),json!({"provider":"codex","generation":"7","profile":"work"}),json!({"provider":"codex","runtimeId":"app:linux:a","generation":"7"})] {
            let req:StopIdleRequest=serde_json::from_value(incomplete).unwrap();
            assert!(resolve_stop_target(&req,true).is_err());
            if req.runtime_id.is_some() || req.generation.is_some() { assert!(resolve_stop_target(&req,false).is_err()); }
        }
        let req:StopIdleRequest=serde_json::from_value(json!({"provider":"codex","runtimeId":"app:linux:a","generation":"7","profile":"work"})).unwrap();
        let target=resolve_stop_target(&req,true).unwrap().unwrap();
        assert_eq!((target.runtime,target.generation,target.profile),("app:linux:a","7",Some("work")));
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
