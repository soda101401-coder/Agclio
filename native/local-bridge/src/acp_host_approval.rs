//! ACP approval routing on the existing stdio execution owner.

use super::{
    Host, LiveChannel, RpcId, Value, encode_response_err,
    io, json, rpc_id_string,
};
use crate::{
    protocols::acp::{encode_notification, encode_response_ok},
    session_runtime::{
        drivers::acp::{extract_acp_approval_preview, parse_acp_approval_options},
        store::SessionStore,
        types::{ApprovalItem, ProviderId, RunPhase, RunState, SessionDelta, SessionKey, SessionSnapshot},
    },
};

pub(super) struct Route {
    pub(super) profile: String,
    pub(super) session_id: String,
    permission: bool,
}

impl Host {
    pub(crate) fn rpc_respond(
        &self,
        profile: &str,
        session_id: Option<&str>,
        execution_id: Option<&str>,
        id: &RpcId,
        result: Option<Value>,
        error: Option<Value>,
    ) -> io::Result<()> {
        let channel = self.resolve_channel(profile, session_id, execution_id)?;
        let frame = if let Some(err) = error {
            encode_response_err(id, err["code"].as_i64().unwrap_or(-32603), err["message"].as_str().unwrap_or("Rejected"))
        } else {
            encode_response_ok(id, result.unwrap_or_else(|| json!({})))
        };
        let line = serde_json::to_string(&frame).map_err(io::Error::other)?;
        let key = (channel.execution_id.clone(), id.clone());
        let _flow = channel.approval_flow.lock().unwrap_or_else(|e| e.into_inner());
        let mut approvals = self.approval_routes.lock().unwrap_or_else(|e| e.into_inner());
        let owned = approvals.get(&key).is_some_and(|route| {
            route.profile == profile && session_id == Some(route.session_id.as_str())
        });
        if !owned {
            return Err(io::Error::new(io::ErrorKind::NotFound, "ACP approval is no longer pending for this session"));
        }
        channel.try_send_stdin(line)?;
        approvals.remove(&key);
        Ok(())
    }

    pub(crate) fn cancel_session_turn(
        &self, key: &SessionKey, execution_id: Option<&str>, store: &SessionStore,
    ) -> io::Result<()> {
        let channel = self.resolve_channel(&key.profile, Some(&key.conversation_id), execution_id)?;
        // Inbound approval publication, cancel and terminal state all use this
        // execution's ordering lock; unrelated CLI processes remain independent.
        let _flow = channel.approval_flow.lock().unwrap_or_else(|e| e.into_inner());
        // An explicit stop supersedes an uncommitted user-priority continuation.
        if let Some(batch) = channel.prompt_batches.lock().unwrap_or_else(|e| e.into_inner()).get(&key.conversation_id) {
            batch.cancel_priority();
        }
        self.cancel_session_turn_locked(&channel, key, store)
    }

    // Reused by cooperative priority cancellation while the same execution's
    // approval-flow lock is already held.
    pub(super) fn cancel_session_turn_locked(
        &self, channel: &LiveChannel, key: &SessionKey, store: &SessionStore,
    ) -> io::Result<()> {
        if let Some(batch)=channel.prompt_batches.lock().unwrap_or_else(|e|e.into_inner()).get(&key.conversation_id){
            batch.invalidate_timing();
        }
        channel.cancel_phone_turn(&key.conversation_id);
        send(&channel, encode_notification("session/cancel", json!({"sessionId": key.conversation_id})))?;
        if let Some(run_state) = store.inspect_snapshot(key, |snapshot| snapshot.run_state.clone())
            .filter(|state| matches!(state.phase, RunPhase::Starting | RunPhase::Running | RunPhase::WaitingApproval))
        {
            store.apply_delta(key, SessionDelta::RunStateChanged {
                run_state: RunState { phase: RunPhase::Cancelling, ..run_state },
            });
        }

        let mut resolved = Vec::new();
        let mut approvals = self.approval_routes.lock().unwrap_or_else(|e| e.into_inner());
        let pending: Vec<_> = approvals.iter().filter_map(|((execution, id), route)| {
            (execution == &channel.execution_id
                && route.profile == key.profile
                && route.session_id == key.conversation_id)
                .then_some((id.clone(), route.permission))
        }).collect();
        let mut outcome: io::Result<()> = Ok(());
        for (id, is_permission) in pending {
            let res = if is_permission {
                cancel_permission(&channel, &id)
            } else {
                send(&channel, encode_response_ok(&id, json!({ "action": "cancel" })))
            };
            match res {
                Ok(()) => {
                    let request_id = rpc_id_string(&id);
                    approvals.remove(&(channel.execution_id.clone(), id));
                    resolved.push(request_id);
                }
                Err(err) if outcome.is_ok() => outcome = Err(err),
                Err(_) => {}
            }
        }
        drop(approvals);
        for request_id in resolved {
            store.apply_delta(key, SessionDelta::ApprovalResolved { request_id });
        }
        outcome
    }

    pub(crate) fn publish_turn_state(
        &self,
        store: &SessionStore,
        key: &SessionKey,
        execution_id: Option<&str>,
        turn_id: &str,
        run_state: RunState,
        stop_reason: Option<&str>,
    ) {
        let channel = self.resolve_channel(&key.profile, Some(&key.conversation_id), execution_id).ok();
        // The terminal update and cancel cannot leave an already-ended turn Cancelling.
        let _flow = channel.as_ref().map(|channel| channel.approval_flow.lock().unwrap_or_else(|e| e.into_inner()));
        let owns_turn = |snapshot: Option<&SessionSnapshot>| {
            snapshot.is_some_and(|snap| snap.run_state.active_turn_id.as_deref() == Some(turn_id))
        };
        if let Some(stop_reason)=stop_reason {
            if let (Some(execution),Some(status))=(execution_id,match stop_reason{"end_turn"=>Some("COMPLETED"),"cancelled"=>Some("CANCELLED"),"max_tokens"|"max_turn_requests"|"refusal"=>Some("FAILED"),_=>None}) {
                if let Some((runtime,summary))=store.inspect_snapshot(key,|snap|{
                    if snap.native_ext["executionId"].as_str()!=Some(execution)||!owns_turn(Some(snap)){return None}
                    let runtime=snap.native_ext["runtimeId"].as_str()?.to_owned();
                    let summary=snap.messages.iter().rev().find(|m|m.role=="assistant"&&!m.streaming&&m.turn_id.as_deref()==Some(turn_id)).map(|m|m.text.chars().take(4000).collect::<String>());
                    Some((runtime,summary))
                }).flatten(){
                    let receipt=json!({"turnId":turn_id,"status":status,"summary":summary,"runtimeId":runtime,"executionId":execution});
                    store.apply_delta_if(key,SessionDelta::NativeExtPatched{patch:json!({"teamTurnReceipt":receipt})},|snap|owns_turn(snap)&&snap.is_some_and(|s|s.native_ext["runtimeId"]==runtime&&s.native_ext["executionId"]==execution));
                }
            }
        }
        if let Some(stop_reason) = stop_reason {
            store.apply_delta_if(
                key,
                SessionDelta::NativeExtPatched {
                    patch: json!({"lastPromptResult": {"turnId": turn_id, "stopReason": stop_reason}}),
                },
                owns_turn,
            );
        }
        store.settle_native_turn(key,turn_id,run_state,owns_turn);
    }

    pub(super) fn project_approval_request(
        &self, execution_id: &str, profile: &str, id: RpcId, method: &str, raw: &serde_json::Map<String, Value>,
    ) -> bool {
        let params = raw.get("params").cloned().unwrap_or(Value::Null);
        let Some(session_id) = params["sessionId"].as_str().filter(|s| !s.is_empty()) else {
            if method.contains("elicitation") {
                if let Ok(channel) = self.resolve_channel(profile, None, Some(execution_id)) {
                    let error = encode_response_err(
                        &id,
                        -32602,
                        "Request-scoped ACP elicitation without sessionId is not supported",
                    );
                    let _ = channel.try_send_stdin(error.to_string());
                    return true;
                }
            }
            return false;
        };
        if !self.register_session_route(profile, session_id, execution_id) { return false; }
        let Ok(channel) = self.resolve_channel(profile, Some(session_id), Some(execution_id)) else { return false };
        let Ok(key) = SessionKey::validated(profile, ProviderId::Acp, session_id) else { return false };
        let permission = method == "session/request_permission";
        let store = self.session_store.read().unwrap_or_else(|e| e.into_inner()).clone();
        let _flow = channel.approval_flow.lock().unwrap_or_else(|e| e.into_inner());
        if permission && store.as_ref().and_then(|store|
            store.inspect_snapshot(&key, |snapshot| snapshot.run_state.phase == RunPhase::Cancelling)
        ) == Some(true) {
            // A permission can already be in flight when the user clicks stop.
            return cancel_permission(&channel, &id).is_ok();
        }

        // Orca-style full-access host safety net: when the ACP session is confirmed in
        // full-access mode, auto-select an allow option for `session/request_permission`
        // so stray engine-native tool/MCP prompts do not leak to chat, while preserving
        // non-permission elicitations/questions for the user.
        if permission && channel.is_full_access_for_session(session_id) {
            let options = parse_acp_approval_options(params.get("options"));
            if let Some(option) = options
                .iter()
                .find(|opt| opt.kind.as_deref() == Some("allow_once"))
                .or_else(|| options.iter().find(|opt| opt.kind.as_deref() == Some("allow_always")))
            {
                if send(
                    &channel,
                    encode_response_ok(
                        &id,
                        json!({"outcome": {"outcome": "selected", "optionId": option.id}}),
                    ),
                )
                .is_ok()
                {
                    return true;
                }
            }
        }

        let request_id = rpc_id_string(&id);
        let rpc_id = id.to_value();
        self.approval_routes.lock().unwrap_or_else(|e| e.into_inner()).insert(
            (execution_id.to_owned(), id),
            Route { profile: profile.to_owned(), session_id: session_id.to_owned(), permission },
        );
        if let Some(store) = store {
            let title = params["toolCall"]["title"].as_str()
                .or_else(|| params["message"].as_str())
                .or_else(|| params["title"].as_str())
                .unwrap_or(if permission { "Permission" } else { "Elicitation" })
                .to_owned();
            let preview = extract_acp_approval_preview(&params);
            let options = if permission { parse_acp_approval_options(params.get("options")) } else { Vec::new() };
            store.apply_delta(&key, SessionDelta::ApprovalAdded {
                approval: ApprovalItem {
                    request_id,
                    kind: if permission { "acp_permission" } else { "acp_elicitation" }.to_owned(),
                    title,
                    preview,
                    options,
                    payload: json!({ "executionId": execution_id, "rpcId": rpc_id, "method": method, "params": params }),
                },
            });
        }
        // The compatibility WebSocket still sees ordinary native requests.
        false
    }

    pub(super) fn project_approval_cancelled(&self, execution_id: &str, id: RpcId) {
        let channel = self.channels.lock().unwrap_or_else(|e| e.into_inner()).get(execution_id).cloned();
        let _flow = channel.as_ref().map(|channel| channel.approval_flow.lock().unwrap_or_else(|e| e.into_inner()));
        let target = self.approval_routes.lock().unwrap_or_else(|e| e.into_inner())
            .remove(&(execution_id.to_owned(), id.clone()));
        let store = self.session_store.read().unwrap_or_else(|e| e.into_inner()).clone();
        if let (Some(route), Some(store)) = (target, store) {
            if let Ok(key) = SessionKey::validated(route.profile, ProviderId::Acp, route.session_id) {
                store.apply_delta(&key, SessionDelta::ApprovalResolved { request_id: rpc_id_string(&id) });
            }
        }
    }
}

fn send(channel: &LiveChannel, frame: Value) -> io::Result<()> {
    channel.try_send_stdin(frame.to_string())
}

fn cancel_permission(channel: &LiveChannel, id: &RpcId) -> io::Result<()> {
    send(channel, encode_response_ok(id, json!({"outcome": {"outcome": "cancelled"}})))
}
