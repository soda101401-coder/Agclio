//! Route protected Team Control dispatch to an existing, pinned native session.
//! The receipt reports delivery, not a synthetic change to the Team node phase.

use super::*;
use crate::session_runtime::{err_response, extract_context, types::{ProviderId, SessionAttachment, SessionKey}};
use axum::http::HeaderMap;

#[derive(Debug, Deserialize)]
pub(super) struct DispatchRequest {
    session_id: String,
    provider: ProviderId,
    profile: String,
    #[serde(flatten)]
    action: DispatchAction,
}

#[derive(Debug, Deserialize)]
#[serde(tag = "action", rename_all = "snake_case")]
enum DispatchAction {
    Send {
        input: Value,
        #[serde(default)]
        params: Value,
        #[serde(default)]
        attachments: Vec<SessionAttachment>,
        #[serde(default)]
        timeout_ms: Option<u64>,
    },
    Cancel,
}

pub(super) async fn handle_dispatch(
    State(plane): State<TeamControlPlane>,
    headers: HeaderMap,
    Json(req): Json<DispatchRequest>,
) -> Response {
    let Some(runtime) = plane.session_runtime() else {
        return err_json(StatusCode::SERVICE_UNAVAILABLE, "SessionRuntime is not attached to TeamControlPlane");
    };
    // A Team node's profile_id identifies a role, not a storage profile.
    let ctx = match extract_context(&headers, Some(req.profile)) {
        Ok(ctx) => ctx,
        Err(err) => return err_response(err),
    };
    let key = match SessionKey::validated(&ctx.profile, req.provider, &req.session_id) {
        Ok(key) => key,
        Err(err) => return err_json(StatusCode::BAD_REQUEST, err),
    };
    let driver = match runtime.driver(key.provider) {
        Ok(driver) => driver,
        Err(err) => return err_response(err),
    };
    if let Err(err) = driver.verify_dispatch_owner(&ctx, &key) {
        return err_response(err);
    }
    let result = match req.action {
        DispatchAction::Send { input, params, attachments, timeout_ms } => {
            // ACP's ordinary session API accepts executionId as an override.
            // Do not let it replace the execution just admitted for Team.
            if params.get("executionId").is_some_and(|id|
                id.as_str().is_none() || id.as_str() != ctx.instance_id.as_deref())
            {
                return err_json(StatusCode::BAD_REQUEST, "Team dispatch cannot replace its native execution");
            }
            driver.send_turn(&ctx, &key, input, attachments, params, timeout_ms).await
        }
        DispatchAction::Cancel => driver.cancel_turn(&ctx, &key).await,
    };
    match result {
        Ok(result) => ok_json(json!({
            "session_id": key.conversation_id,
            "provider": key.provider,
            "result": result,
        })),
        Err(err) => err_response(err),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::session_runtime::{drivers::acp::AcpDriver, types::RunPhase, SessionRuntime};

    async fn request(plane: &TeamControlPlane, profile: &str, execution: Option<&str>, action: Value) -> Response {
        let mut headers = HeaderMap::new();
        if let Some(id) = execution {
            headers.insert("x-agclio-instance-id", id.parse().unwrap());
        }
        let mut payload = action;
        payload["profile"] = json!(profile);
        payload["provider"] = json!("acp");
        payload["session_id"] = json!("worker-1");
        handle_dispatch(State(plane.clone()), headers, Json(serde_json::from_value(payload).unwrap())).await
    }

    #[tokio::test]
    async fn team_control_dispatches_and_cancels_the_exact_native_owner() {
        let dir = tempfile::tempdir().unwrap();
        let plane = TeamControlPlane::new(dir.path().to_path_buf(), WsHub::new());
        plane.load_and_recover().unwrap();
        let builder = SessionRuntime::builder();
        let store = builder.store();
        let (_shutdown, shutdown) = tokio::sync::watch::channel(false);
        let host = crate::acp_host::Host::new("runtime-core".into(), shutdown);
        host.attach_session_store(store.clone());
        let mut stdin = host.attach_test_channel("worker-exec", "team-a", Some("worker-1"));
        let mut other = host.attach_test_channel("other-exec", "team-b", Some("worker-1"));
        let mut unrelated = host.attach_test_channel("extra-exec", "team-a", None);
        let driver = AcpDriver::with_host(host.clone(), store);
        let rt = builder.register_driver(Arc::new(driver)).build();
        plane.attach_session_runtime(rt.clone());
        let send = json!({"action":"send","input":"run tests"});
        for (profile, execution, status) in [
            ("team-a", None, StatusCode::BAD_REQUEST),
            ("team-b", Some("worker-exec"), StatusCode::CONFLICT),
            ("team-a", Some("old-exec"), StatusCode::CONFLICT),
            ("team-a", Some("extra-exec"), StatusCode::CONFLICT),
        ] {
            assert_eq!(request(&plane, profile, execution, send.clone()).await.status(), status);
        }
        assert_eq!(request(&plane, "team-a", Some("worker-exec"), json!({
            "action":"send","input":"wrong","params":{"executionId":"extra-exec"}
        })).await.status(), StatusCode::BAD_REQUEST);
        assert!(stdin.try_recv().is_err() && other.try_recv().is_err() && unrelated.try_recv().is_err());
        let key = SessionKey::validated("team-a", ProviderId::Acp, "worker-1").unwrap();
        assert!(rt.store().snapshot(&key).is_none());

        let responder = tokio::spawn(async move {
            let prompt: Value = serde_json::from_str(&stdin.recv().await.unwrap()).unwrap();
            assert_eq!(prompt["method"], "session/prompt");
            assert_eq!(prompt["params"]["sessionId"], "worker-1");
            assert!(host.inject_stdout_for_test("worker-exec", "team-a", &json!({
                "jsonrpc":"2.0","id":prompt["id"],"result":{"stopReason":"end_turn"},
            }).to_string()));
            let cancel: Value = serde_json::from_str(&stdin.recv().await.unwrap()).unwrap();
            assert_eq!(cancel["method"], "session/cancel");
            assert_eq!(cancel["params"]["sessionId"], "worker-1");
            host.release_session_route("team-a", "worker-1");
        });
        assert_eq!(request(&plane, "team-a", Some("worker-exec"), send.clone()).await.status(), StatusCode::OK);
        assert_eq!(rt.store().snapshot(&key).unwrap().run_state.phase, RunPhase::Idle);
        let receipt = request(&plane, "team-a", Some("worker-exec"), json!({"action":"cancel"})).await;
        assert_eq!(receipt.status(), StatusCode::OK);
        let raw = axum::body::to_bytes(receipt.into_body(), 1024).await.unwrap();
        assert_eq!(serde_json::from_slice::<Value>(&raw).unwrap()["result"]["cancelRequested"], true);
        responder.await.unwrap();
        assert_eq!(rt.store().snapshot(&key).unwrap().run_state.phase, RunPhase::Idle);
        assert_eq!(request(&plane, "team-a", Some("worker-exec"), send).await.status(), StatusCode::CONFLICT);
        assert!(other.try_recv().is_err());
    }
}
