//! Direct Rust-to-Rust team task dispatch backed by `SessionRuntime`.
//! Eliminates the Kotlin TeamOrchestrator round-trip while preserving all
//! team node tree, mailbox, room, and checkpoint semantics.

use super::*;
use crate::session_runtime::{
    driver::DriverContext,
    types::{ProviderId, SessionKey},
};
use serde_json::{json, Value};

#[derive(Debug, Deserialize)]
#[serde(tag = "action", rename_all = "snake_case")]
pub(super) enum DispatchAction {
    Send {
        session_id: String,
        #[serde(default)]
        provider: Option<String>,
        #[serde(default)]
        profile: Option<String>,
        input: Value,
        #[serde(default)]
        params: Value,
        #[serde(default)]
        timeout_ms: Option<u64>,
    },
    Cancel {
        session_id: String,
        #[serde(default)]
        provider: Option<String>,
        #[serde(default)]
        profile: Option<String>,
    },
}

fn resolve_provider(explicit: Option<&str>, node_kind: Option<&str>) -> Option<ProviderId> {
    let raw = explicit
        .filter(|s| !s.trim().is_empty())
        .or_else(|| node_kind.filter(|s| !s.trim().is_empty()))?;
    ProviderId::parse(raw)
}

pub(super) async fn handle_dispatch(
    State(plane): State<TeamControlPlane>,
    Json(req): Json<DispatchAction>,
) -> Response {
    let Some(runtime) = plane.session_runtime() else {
        return err_json(
            StatusCode::SERVICE_UNAVAILABLE,
            "SessionRuntime is not attached to TeamControlPlane",
        );
    };

    match req {
        DispatchAction::Send {
            session_id,
            provider,
            profile,
            input,
            params,
            timeout_ms,
        } => {
            let (node_kind, node_profile, root_id) = {
                let guard = plane.inner.lock().unwrap_or_else(|e| e.into_inner());
                let node = guard.state.nodes.get(&session_id);
                (
                    node.map(|n| n.agent_kind.clone()),
                    node.map(|n| n.profile_id.clone()),
                    node.map(|n| n.root_session_id.clone()),
                )
            };
            let Some(provider_id) = resolve_provider(provider.as_deref(), node_kind.as_deref()) else {
                return err_json(
                    StatusCode::BAD_REQUEST,
                    "Unable to resolve provider for team node dispatch",
                );
            };
            let resolved_profile = profile
                .filter(|s| !s.trim().is_empty())
                .or_else(|| node_profile.filter(|s| !s.trim().is_empty()))
                .unwrap_or_else(|| "default".to_owned());
            let key = match SessionKey::validated(&resolved_profile, provider_id, &session_id) {
                Ok(k) => k,
                Err(msg) => return err_json(StatusCode::BAD_REQUEST, &msg),
            };
            let driver = match runtime.driver(provider_id) {
                Ok(d) => d,
                Err(err) => return err_json(err.status, &err.message),
            };
            let ctx = DriverContext {
                profile: resolved_profile,
                ..Default::default()
            };
            match driver.send_turn(&ctx, &key, input, Vec::new(), params, timeout_ms).await {
                Ok(result) => {
                    let ts = now_ms();
                    let mut guard = plane.inner.lock().unwrap_or_else(|e| e.into_inner());
                    if let Some(node) = guard.state.nodes.get_mut(&session_id) {
                        node.status = TeamNodeStatus::Running;
                        node.updated_at_ms = ts;
                        node.last_heartbeat_ms = ts;
                        guard.mark_dirty();
                    }
                    guard.events.emit(
                        "node_dispatched",
                        root_id,
                        json!({
                            "session_id": session_id,
                            "provider": provider_id.as_str(),
                        }),
                        ts,
                        Some(&plane.ws_hub),
                    );
                    (
                        StatusCode::OK,
                        Json(json!({
                            "success": true,
                            "session_id": session_id,
                            "provider": provider_id.as_str(),
                            "result": result,
                        })),
                    )
                        .into_response()
                }
                Err(err) => err_json(err.status, &err.message),
            }
        }
        DispatchAction::Cancel {
            session_id,
            provider,
            profile,
        } => {
            let (node_kind, node_profile, root_id) = {
                let guard = plane.inner.lock().unwrap_or_else(|e| e.into_inner());
                let node = guard.state.nodes.get(&session_id);
                (
                    node.map(|n| n.agent_kind.clone()),
                    node.map(|n| n.profile_id.clone()),
                    node.map(|n| n.root_session_id.clone()),
                )
            };
            let Some(provider_id) = resolve_provider(provider.as_deref(), node_kind.as_deref()) else {
                return err_json(
                    StatusCode::BAD_REQUEST,
                    "Unable to resolve provider for team node cancel",
                );
            };
            let resolved_profile = profile
                .filter(|s| !s.trim().is_empty())
                .or_else(|| node_profile.filter(|s| !s.trim().is_empty()))
                .unwrap_or_else(|| "default".to_owned());
            let key = match SessionKey::validated(&resolved_profile, provider_id, &session_id) {
                Ok(k) => k,
                Err(msg) => return err_json(StatusCode::BAD_REQUEST, &msg),
            };
            let driver = match runtime.driver(provider_id) {
                Ok(d) => d,
                Err(err) => return err_json(err.status, &err.message),
            };
            let ctx = DriverContext {
                profile: resolved_profile,
                ..Default::default()
            };
            match driver.cancel_turn(&ctx, &key).await {
                Ok(result) => {
                    let ts = now_ms();
                    let mut guard = plane.inner.lock().unwrap_or_else(|e| e.into_inner());
                    if let Some(node) = guard.state.nodes.get_mut(&session_id) {
                        node.status = TeamNodeStatus::Cancelled;
                        node.updated_at_ms = ts;
                        guard.mark_dirty();
                    }
                    guard.events.emit(
                        "node_cancelled",
                        root_id,
                        json!({
                            "session_id": session_id,
                            "provider": provider_id.as_str(),
                        }),
                        ts,
                        Some(&plane.ws_hub),
                    );
                    (
                        StatusCode::OK,
                        Json(json!({
                            "success": true,
                            "session_id": session_id,
                            "provider": provider_id.as_str(),
                            "result": result,
                        })),
                    )
                        .into_response()
                }
                Err(err) => err_json(err.status, &err.message),
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::session_runtime::{
        drivers::acp::AcpDriver,
        types::RunPhase,
        SessionRuntime,
    };

    #[tokio::test]
    async fn team_control_dispatches_and_cancels_directly_via_session_runtime() {
        let dir = tempfile::tempdir().unwrap();
        let ws_hub = WsHub::new();
        let plane = TeamControlPlane::new(dir.path().to_path_buf(), ws_hub);
        plane.load_and_recover().unwrap();

        let builder = SessionRuntime::builder();
        let acp_store = builder.store();
        let (_shutdown, shutdown) = tokio::sync::watch::channel(false);
        let host = crate::acp_host::Host::new("runtime-core".into(), shutdown);
        host.attach_session_store(acp_store.clone());
        let mut stdin = host.attach_test_channel("worker-exec", "team-a", Some("worker-1"));
        let driver = AcpDriver::with_host(host.clone(), acp_store);
        let rt = builder.register_driver(Arc::new(driver)).build();
        plane.attach_session_runtime(rt.clone());
        let responder = tokio::spawn(async move {
            let prompt: Value = serde_json::from_str(&stdin.recv().await.unwrap()).unwrap();
            assert_eq!(prompt["method"], "session/prompt");
            assert_eq!(prompt["params"]["sessionId"], "worker-1");
            assert!(host.inject_stdout_for_test("worker-exec", "team-a", &json!({
                "jsonrpc": "2.0", "id": prompt["id"], "result": { "stopReason": "end_turn" },
            }).to_string()));
            let cancel: Value = serde_json::from_str(&stdin.recv().await.unwrap()).unwrap();
            assert_eq!(cancel["method"], "session/cancel");
            assert_eq!(cancel["params"]["sessionId"], "worker-1");
        });

        let send_resp = handle_dispatch(
            State(plane.clone()),
            Json(DispatchAction::Send {
                session_id: "worker-1".to_owned(),
                provider: Some("acp".to_owned()),
                profile: Some("team-a".to_owned()),
                input: json!("run tests"),
                params: json!({}),
                timeout_ms: None,
            }),
        )
        .await;
        assert_eq!(send_resp.status(), StatusCode::OK);

        let key = SessionKey::validated("team-a", ProviderId::Acp, "worker-1").unwrap();
        assert_eq!(rt.store().snapshot(&key).unwrap().run_state.phase, RunPhase::Idle);

        let cancel_resp = handle_dispatch(
            State(plane.clone()),
            Json(DispatchAction::Cancel {
                session_id: "worker-1".to_owned(),
                provider: Some("acp".to_owned()),
                profile: Some("team-a".to_owned()),
            }),
        )
        .await;
        assert_eq!(cancel_resp.status(), StatusCode::OK);
        responder.await.unwrap();
        assert_eq!(rt.store().snapshot(&key).unwrap().run_state.phase, RunPhase::Idle);
    }
}
