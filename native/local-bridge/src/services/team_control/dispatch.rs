//! Route protected Team Control dispatch to an existing, pinned native session.
//! The receipt reports delivery, not a synthetic change to the Team node phase.

use super::*;
use crate::session_runtime::{err_response, transport_context, types::{ProviderId, SessionAttachment, SessionKey}};
use axum::http::HeaderMap;

#[derive(Debug, Deserialize)]
pub(super) struct DispatchRequest {
    session_id: String,
    provider: ProviderId,
    profile: String,
    #[serde(default, alias="runtimeId")]
    runtime_id: Option<String>,
    #[serde(flatten)]
    action: DispatchAction,
    #[serde(default)]
    dot_memory: Option<Value>,
    #[serde(default)]
    group_attempt: Option<super::dot_group_queue::GroupDispatchRef>,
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

/// The host's user-memory intent belongs to the exact queued group message
/// and room. A missing/mismatched optional intent never blocks native delivery.
fn matching_dot_memory(memory: Option<Value>, group: Option<&super::dot_group_queue::GroupDispatchRef>) -> Option<Value> {
    let memory=memory?;
    if let Some(group)=group {
        if memory["txn"].as_str()!=Some(group.message_id.as_str()) ||
            memory.get("roomId").is_some_and(|id|id.as_str()!=Some(group.room_id.as_str())) {
            return None;
        }
    }
    Some(memory)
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
    let mut ctx = match transport_context(&headers, Some(req.profile),req.runtime_id) {
        Ok(ctx) => ctx,
        Err(err) => return err_response(err),
    };
    // Only this trusted Team endpoint accepts a previously admitted generation, never ordinary UI transport.
    if let Some(raw)=headers.get("x-agclio-team-generation") {
        let Some(generation)=raw.to_str().ok().and_then(|s|s.parse::<u64>().ok()).filter(|g|*g>0) else {return err_json(StatusCode::BAD_REQUEST,"Invalid Team generation");};
        ctx.team_generation=Some(generation);
    }
    let key = match SessionKey::validated(&ctx.profile, req.provider, &req.session_id) {
        Ok(key) => key,
        Err(err) => return err_json(StatusCode::BAD_REQUEST, err),
    };
    let driver = match runtime.driver(key.provider) {
        Ok(driver) => driver,
        Err(err) => return err_response(err),
    };
    // Serialize sends with ordinary native commands. Cancel must not wait for an active send.
    let is_supplement=matches!(&req.action,DispatchAction::Send{params,..} if
        params["deliveryMode"]=="steer" || params["teamDeliveryMode"]=="steer" ||
        params["mode"]=="steer" || params["steer"]==true || params["isSupplement"]==true);
    // ACP writes a real prompt receipt asynchronously. Steering remains
    // independently scoped to its active execution rather than a queued send.
    let _guard=if matches!(&req.action,DispatchAction::Send{..}) && !(is_supplement&&key.provider==ProviderId::Acp){Some(runtime.lock_session(&key).await)}else{None};
    let mut ctx=match driver.pin_dispatch_owner(&ctx,&key).await {Ok(pinned)=>pinned,Err(err)=>return err_response(err)};
    ctx.team_dispatch=true;
    ctx.host_requests=None;
    let result = match req.action {
        DispatchAction::Send { input, mut params, attachments, timeout_ms } => {
            if let Err(err)=runtime.ensure_no_voice_dispatch(&key,&ctx){return err_response(err);}
            if is_supplement && !runtime.store().inspect_snapshot(&key,|s|matches!(s.run_state.phase, crate::session_runtime::types::RunPhase::Running | crate::session_runtime::types::RunPhase::WaitingApproval)).unwrap_or(false) {
                return err_response(crate::session_runtime::driver::DriverError::conflict("Native active turn ended before supplement dispatch"));
            }
            // ACP's ordinary session API accepts executionId as an override.
            // Do not let it replace the execution just admitted for Team.
            if params.get("executionId").is_some_and(|id|
                id.as_str().is_none() || id.as_str() != ctx.instance_id.as_deref())
            {
                return err_json(StatusCode::BAD_REQUEST, "Team dispatch cannot replace its native execution");
            }
            let (input, memory) = runtime.prepare_team_dot_memory(&ctx, &key, input, matching_dot_memory(req.dot_memory, req.group_attempt.as_ref())).await;
            let result=match runtime.stage_team_attachment_input(&key,&input,&attachments,&mut params).await{
                Ok((native_input,txn,snapshot))=>{
                    // Bind the existing reservation to the actual pinned native owner
                    // before the one irreversible send. Never issue a second send after
                    // an ambiguous group journal response.
                    let group_binding=if let Some(reference)=req.group_attempt.as_ref(){
                        let binding=runtime.store().inspect_snapshot(&key,|s|super::group_native_receipt::bind(&ctx,&key,s)).flatten();
                        let admitted=match binding{
                            Some(binding)=>super::dot_store::bind_native_group(&plane,reference,binding.clone()).await.map(|()|binding),
                            None=>Err(crate::session_runtime::driver::DriverError::conflict("Group member native owner unavailable")),
                        };
                        match admitted {
                            Ok(binding)=>Some(binding),
                            Err(error)=>{
                                let result=Err(error);
                                runtime.settle_team_attachment_input(&key,txn,snapshot,&result).await;
                                runtime.finish_team_dot_memory(memory,&result);
                                return err_response(result.unwrap_err());
                            }
                        }
                    }else{None};
                    // ACP's shared native write receipt separates admission from
                    // execution. Team observes the exact existing terminal projection
                    // on its event stream instead of holding an HTTP request open.
                    let body=native_input.unwrap_or(input);
                    let result=if key.provider==ProviderId::Acp {
                        driver.submit_turn(&ctx,&key,body,attachments,params,timeout_ms).await
                    } else {
                        driver.send_turn(&ctx,&key,body,attachments,params,timeout_ms).await
                    };
                    if let (Some(reference),Some(binding),Ok(receipt))=(req.group_attempt.as_ref(),group_binding.as_ref(),&result){
                        let evidence=if is_supplement {super::group_native_receipt::supplement_evidence(key.provider,receipt)} else {super::group_native_receipt::evidence(key.provider,receipt)};
                        if let Err(error)=super::dot_store::record_native_group(&plane,reference,binding,evidence).await{
                            // The native request has already occurred. Do not return a
                            // retryable failure or issue another native request.
                            eprintln!("group native receipt journal: {}",error.message);
                        }
                    }
                    runtime.settle_team_attachment_input(&key,txn,snapshot,&result).await;
                    result
                }
                Err(error)=>Err(error),
            };
            runtime.finish_team_dot_memory(memory, &result);
            result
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

    #[test]
    fn group_memory_intent_must_match_the_real_dispatch_room_and_user_message() {
        let group=super::super::dot_group_queue::GroupDispatchRef {
            room_id:"room-a".into(),message_id:"msg-1".into(),worker:"host".into(),
            claim_id:"claim".into(),attempt_id:"attempt".into(),member_id:"member".into(),
        };
        let memory=json!({"roomId":"room-a","txn":"msg-1","namespace":"default"});
        assert_eq!(matching_dot_memory(Some(memory.clone()),Some(&group)),Some(memory.clone()));
        let mut wrong=memory.clone();wrong["roomId"]=json!("room-b");
        assert!(matching_dot_memory(Some(wrong),Some(&group)).is_none());
        let mut wrong=memory;wrong["txn"]=json!("peer-text");
        assert!(matching_dot_memory(Some(wrong),Some(&group)).is_none());
    }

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

    #[tokio::test]
    async fn team_cancel_bypasses_active_send_lock_and_preserves_native_owner() {
        use std::time::Duration;
        let dir=tempfile::tempdir().unwrap();
        let plane=TeamControlPlane::new(dir.path().to_path_buf(),WsHub::new());plane.load_and_recover().unwrap();
        let builder=SessionRuntime::builder();let store=builder.store();let (_shutdown,shutdown)=tokio::sync::watch::channel(false);
        let host=crate::acp_host::Host::new("runtime-core".into(),shutdown);host.attach_session_store(store.clone());
        let mut stdin=host.attach_test_channel("worker-exec","team-a",Some("worker-1"));
        let mut other=host.attach_test_channel("other-exec","team-b",Some("worker-1"));
        plane.attach_session_runtime(builder.register_driver(Arc::new(AcpDriver::with_host(host.clone(),store))).build());
        let mut conflicted=HeaderMap::new();conflicted.insert("x-agclio-instance-id","worker-exec".parse().unwrap());conflicted.insert(crate::services::storage::ENV_HEADER,"team-b".parse().unwrap());
        let body=json!({"session_id":"worker-1","provider":"acp","profile":"team-a","action":"send","input":"wrong-profile"});
        assert_eq!(handle_dispatch(State(plane.clone()),conflicted,Json(serde_json::from_value(body).unwrap())).await.status(),StatusCode::CONFLICT);
        let p=plane.clone();let sending=tokio::spawn(async move{request(&p,"team-a",Some("worker-exec"),json!({"action":"send","input":"long task"})).await});
        let prompt:Value=serde_json::from_str(&tokio::time::timeout(Duration::from_secs(2),stdin.recv()).await.unwrap().unwrap()).unwrap();assert_eq!(prompt["method"],"session/prompt");
        let cancelled=tokio::time::timeout(Duration::from_secs(2),request(&plane,"team-a",Some("worker-exec"),json!({"action":"cancel"}))).await.unwrap();assert_eq!(cancelled.status(),StatusCode::OK);
        let notify:Value=serde_json::from_str(&tokio::time::timeout(Duration::from_secs(2),stdin.recv()).await.unwrap().unwrap()).unwrap();assert_eq!(notify["method"],"session/cancel");assert_eq!(notify["params"]["sessionId"],"worker-1");
        assert!(host.inject_stdout_for_test("worker-exec","team-a",&json!({"jsonrpc":"2.0","id":prompt["id"],"result":{"stopReason":"cancelled"}}).to_string()));
        assert_eq!(tokio::time::timeout(Duration::from_secs(2),sending).await.unwrap().unwrap().status(),StatusCode::OK);assert!(other.try_recv().is_err());
    }

}
