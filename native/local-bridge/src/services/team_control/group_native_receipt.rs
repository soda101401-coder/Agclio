//! Dot group receipts use the existing native Team dispatch and SessionRuntime
//! projections. A prompt's transport write alone is not native completion.

use super::dot_group_queue::{AttemptState, GroupNativeBinding, NativeDispatchEvidence};
use crate::session_runtime::{driver::DriverContext, types::{ProviderId, SessionKey, SessionSnapshot}};
use serde_json::Value;

pub(super) fn bind(ctx:&DriverContext,key:&SessionKey,snapshot:&SessionSnapshot)->Option<GroupNativeBinding> {
    if &snapshot.key!=key || ctx.profile!=key.profile {return None}
    // The driver has already pinned the actual execution owner. Preserve its
    // native generation/execution representation, not the current UI selection.
    let runtime_id=ctx.runtime_id.clone().or_else(||snapshot.native_ext["runtimeId"].as_str().map(str::to_owned))?;
    let generation=match key.provider {
        ProviderId::Codex=>ctx.codex_generation.map(|v|v.to_string()),
        ProviderId::Claude|ProviderId::Agy=>ctx.team_generation.map(|v|v.to_string()),
        ProviderId::Opencode=>ctx.opencode_generation.clone(),
        ProviderId::Dsh=>ctx.instance_id.clone(),
        _=>None,
    };
    let execution_id=(key.provider==ProviderId::Acp).then(||ctx.instance_id.clone()).flatten();
    if generation.is_none()&&execution_id.is_none(){return None}
    Some(GroupNativeBinding{profile:key.profile.clone(),provider:key.provider.as_str().to_owned(),
        session_id:key.conversation_id.clone(),runtime_id,generation,execution_id,
        bridge_epoch:snapshot.bridge_epoch,baseline_turn:snapshot.native_ext["teamTurnReceipt"]["turnId"].as_str().map(str::to_owned),
        expected_turn:None,transport_confirmed:false})
}

pub(super) fn evidence(provider:ProviderId,result:&Value)->NativeDispatchEvidence {
    let valid_id=|v:&Value|v.as_str().filter(|v|!v.is_empty()).map(str::to_owned);
    let (state,expected_turn)=match provider {
        // ACP accepts the prompt wire write; the exact native turn receipt
        // later supplies completion, including long-running prompts.
        ProviderId::Acp=>{
            let turn=valid_id(&result["turnId"]);
            let state=match result["stopReason"].as_str(){
                Some("end_turn")=>AttemptState::Completed,
                Some("cancelled")=>AttemptState::Cancelled,
                Some("max_tokens"|"max_turn_requests"|"refusal")=>AttemptState::Failed,
                _ if result["written"]==true && turn.is_some()=>AttemptState::Dispatched,
                _=>AttemptState::Unknown
            };
            (state,turn)
        },
        ProviderId::Codex=>{
            let turn=valid_id(&result["result"]["turn"]["id"]);
            (if turn.is_some()||result["accepted"]==true{AttemptState::Accepted}else{AttemptState::Dispatched},turn)
        }
        ProviderId::Dsh=>(if result["result"]["accepted"]==true{AttemptState::Accepted}else{AttemptState::Dispatched},None),
        // Claude's SDK pipe write is transport confirmation. Its terminal
        // projection is correlated with the admitted prompt UUID.
        ProviderId::Claude=>(AttemptState::Dispatched,valid_id(&result["uuid"])),
        ProviderId::Agy=>(AttemptState::Dispatched,valid_id(&result["clientMessageId"])),
        // OpenCode returns a native prompt/inbox receipt, and the existing SSE
        // path projects the actual terminal execution for this serialized session.
        _=>(AttemptState::Dispatched,None),
    };
    NativeDispatchEvidence{state,expected_turn}
}

/// A supplement is admitted to an existing native turn, not a new terminal reply.
/// Keep transport-only native receipts distinct from a completed group response.
pub(super) fn supplement_evidence(provider:ProviderId,result:&Value)->NativeDispatchEvidence {
    let accepted = match provider {
        ProviderId::Codex=>result["result"]["turnId"].as_str().is_some_and(|id|!id.is_empty()),
        ProviderId::Claude=>result["written"]==true,
        ProviderId::Dsh=>result["result"]["accepted"]==true,
        ProviderId::Agy=>result["cascadeId"].is_string()&&result["clientMessageId"].is_string()&&result.get("response").is_some(),
        ProviderId::Opencode=>result.is_object(),
        ProviderId::Acp=>if result["steering"]==true {
            // AGY's ordinary prompt is concurrently written. Delivered is
            // transport evidence, not a completed/native answer.
            result["written"]==true && result["turnId"].as_str().is_some_and(|id|!id.is_empty())
        } else {
            result["stopReason"].as_str().is_none_or(|reason|reason=="end_turn")
        },
    };
    NativeDispatchEvidence{ state:if accepted {AttemptState::Delivered}else{AttemptState::Unknown}, expected_turn:None }
}
pub(super) fn terminal(binding:&GroupNativeBinding,snapshot:&SessionSnapshot)->Option<AttemptState>{
    if !binding.transport_confirmed||snapshot.bridge_epoch!=binding.bridge_epoch||
        snapshot.key.profile!=binding.profile||snapshot.key.provider.as_str()!=binding.provider||snapshot.key.conversation_id!=binding.session_id {return None}
    let receipt=&snapshot.native_ext["teamTurnReceipt"];
    if receipt["runtimeId"].as_str()!=Some(binding.runtime_id.as_str()){return None}
    if let Some(execution)=binding.execution_id.as_deref(){
        if receipt["executionId"].as_str()!=Some(execution){return None}
    }else{
        let generation=receipt["generation"].as_str().map(str::to_owned).or_else(||receipt["generation"].as_u64().map(|g|g.to_string()));
        if binding.generation.is_none()||generation!=binding.generation{return None}
    }
    let turn=receipt["turnId"].as_str().filter(|v|!v.is_empty())?;
    if binding.baseline_turn.as_deref()==Some(turn)||binding.expected_turn.as_deref().is_some_and(|expected|expected!=turn){return None}
    match receipt["status"].as_str()?{"COMPLETED"=>Some(AttemptState::Completed),"FAILED"=>Some(AttemptState::Failed),"CANCELLED"=>Some(AttemptState::Cancelled),_=>None}
}

/// Only a terminal, quiescent original owner can relinquish its work. This
/// check is for explicit group handoffs, not ordinary completion receipts.
pub(super) fn handoff_ready(binding: &GroupNativeBinding, snapshot: &SessionSnapshot) -> bool {
    terminal(binding,snapshot)==Some(AttemptState::Completed) &&
        snapshot.run_state.phase==crate::session_runtime::types::RunPhase::Idle &&
        snapshot.run_state.active_turn_id.is_none() && snapshot.pending_approvals.is_empty() &&
        snapshot.subagents.iter().all(|child| matches!(child.status.as_str(),
            "completed"|"done"|"success"|"succeeded"|"failed"|"error"|"canceled"|"cancelled"))
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn terminal_is_bound_to_native_identity_generation_epoch_and_turn() {
        let key=SessionKey::validated("default",ProviderId::Codex,"native").unwrap();
        let mut snapshot=SessionSnapshot::empty(key.clone());
        snapshot.bridge_epoch=2;
        snapshot.native_ext=json!({"teamTurnReceipt":{"turnId":"old","status":"COMPLETED","runtimeId":"runtime","generation":"4"}});
        let ctx=DriverContext{profile:"default".into(),runtime_id:Some("runtime".into()),codex_generation:Some(4),..Default::default()};
        let mut binding=bind(&ctx,&key,&snapshot).unwrap();
        binding.expected_turn=Some("new".into());
        assert_eq!(terminal(&binding,&snapshot),None);
        snapshot.native_ext["teamTurnReceipt"]["turnId"]=json!("new");
        assert_eq!(terminal(&binding,&snapshot),None);
        binding.transport_confirmed=true;
        assert_eq!(terminal(&binding,&snapshot),Some(AttemptState::Completed));
        snapshot.native_ext["teamTurnReceipt"]["generation"]=json!("5");
        assert_eq!(terminal(&binding,&snapshot),None);
        snapshot.native_ext["teamTurnReceipt"]["generation"]=json!("4");
        snapshot.bridge_epoch=3;
        assert_eq!(terminal(&binding,&snapshot),None);
    }
    #[test]
    fn handoff_requires_exact_terminal_and_no_unfinished_native_work() {
        let key=SessionKey::validated("default",ProviderId::Codex,"native").unwrap();
        let mut snapshot=SessionSnapshot::empty(key.clone());
        snapshot.bridge_epoch=2;
        let ctx=DriverContext{profile:"default".into(),runtime_id:Some("runtime".into()),codex_generation:Some(4),..Default::default()};
        let mut binding=bind(&ctx,&key,&snapshot).unwrap();
        binding.transport_confirmed=true;
        binding.expected_turn=Some("new".into());
        snapshot.native_ext=json!({"teamTurnReceipt":{"turnId":"new","status":"COMPLETED","runtimeId":"runtime","generation":"4"}});
        assert!(handoff_ready(&binding,&snapshot));
        snapshot.run_state.phase=crate::session_runtime::types::RunPhase::Running;
        assert!(!handoff_ready(&binding,&snapshot));
        snapshot.run_state.phase=crate::session_runtime::types::RunPhase::Idle;
        snapshot.subagents.push(serde_json::from_value(json!({"subagentId":"child","status":"running"})).unwrap());
        assert!(!handoff_ready(&binding,&snapshot));
        snapshot.subagents[0].status="completed".into();
        assert!(handoff_ready(&binding,&snapshot));
        snapshot.native_ext["teamTurnReceipt"]["generation"]=json!("5");
        assert!(!handoff_ready(&binding,&snapshot));
    }
    #[test]
    fn supplement_receipts_are_delivery_not_a_new_terminal_turn() {
        assert_eq!(supplement_evidence(ProviderId::Codex,&json!({"result":{"turnId":"same"}})).state,AttemptState::Delivered);
        assert_eq!(supplement_evidence(ProviderId::Codex,&json!({})).state,AttemptState::Unknown);
        assert_eq!(supplement_evidence(ProviderId::Claude,&json!({"written":false})).state,AttemptState::Unknown);
        assert_eq!(supplement_evidence(ProviderId::Dsh,&json!({"result":{"accepted":true}})).state,AttemptState::Delivered);
        assert_eq!(supplement_evidence(ProviderId::Acp,&json!({"steering":true,"written":true,"turnId":"same"})).state,AttemptState::Delivered);
        assert_eq!(supplement_evidence(ProviderId::Acp,&json!({"steering":true,"written":false,"turnId":"same"})).state,AttemptState::Unknown);
        assert_eq!(supplement_evidence(ProviderId::Acp,&json!({"steering":true,"written":true})).state,AttemptState::Unknown);
        assert_eq!(supplement_evidence(ProviderId::Acp,&json!({"stopReason":"cancelled"})).state,AttemptState::Unknown);
    }
    #[test]
    fn actual_native_receipts_do_not_turn_pipe_writes_into_completion() {
        assert_eq!(evidence(ProviderId::Claude,&json!({"written":true,"uuid":"prompt"})).state,AttemptState::Dispatched);
        assert_eq!(evidence(ProviderId::Dsh,&json!({"result":{"accepted":true}})).state,AttemptState::Accepted);
        assert_eq!(evidence(ProviderId::Acp,&json!({"stopReason":"end_turn"})).state,AttemptState::Completed);
        let dispatched=evidence(ProviderId::Acp,&json!({"written":true,"turnId":"active"}));
        assert_eq!(dispatched.state,AttemptState::Dispatched);
        assert_eq!(dispatched.expected_turn.as_deref(),Some("active"));
        assert_eq!(evidence(ProviderId::Acp,&json!({"written":true})).state,AttemptState::Unknown);
        assert_eq!(evidence(ProviderId::Acp,&json!({"stopReason":"refusal"})).state,AttemptState::Failed);
        assert_eq!(evidence(ProviderId::Acp,&json!({})).state,AttemptState::Unknown);
    }
}
