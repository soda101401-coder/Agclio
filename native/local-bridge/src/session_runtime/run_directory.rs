//! Lightweight profile-bound run observations. No CLI calls, stored transcript or polling.
use super::{store::SessionStore,types::{SessionSnapshot,ApprovalItem}};
use axum::extract::ws::{Message, WebSocket};
use serde_json::{json, Value};
use std::time::Duration;
use tokio::{sync::watch,time::timeout};

pub(super) fn observation_without_voice(source: &SessionSnapshot) -> SessionSnapshot {
    let mut row = SessionSnapshot::empty(source.key.clone());
    row.bridge_epoch = source.bridge_epoch;
    row.revision = source.revision;
    row.updated_at_ms = source.updated_at_ms;
    row.run_state = source.run_state.clone();
    row.canonical_meta.compacting = source.canonical_meta.compacting;
    row.canonical_meta.archived = source.canonical_meta.archived;
    row.canonical_meta.runtime_id = source.canonical_meta.runtime_id.clone();
    row.canonical_meta.run_projection = source.canonical_meta.run_projection.clone();
    // Only the run phase mapper's data; never send approval payloads, messages or tools.
    row.pending_approvals = source.pending_approvals.iter().map(|approval| ApprovalItem {
        request_id: approval.request_id.clone(), kind: approval.kind.clone(), title: String::new(),
        preview: None, options: Vec::new(), payload: Value::Null,
    }).collect();
    if let Some(ext)=source.native_ext.as_object() {
        let mut facts=serde_json::Map::new();
        for key in ["fullyIdle","compacting","runtimeId","executionId","openCodeRuntimeId"] {
            if let Some(value)=ext.get(key) { facts.insert(key.into(),value.clone()); }
        }
        for (key,fields) in [
            ("teamTurnReceipt",&["turnId","status","runtimeId","generation","executionId"][..]),
            ("agyHub",&["runtimeId","generation"][..]), ("codexOwner",&["runtimeId","generation"][..]),
            ("claudeOwner",&["runtimeId","generation"][..]), ("dshOwner",&["kind","runtimeId","generation"][..]),
            ("openCodeTerminal",&["generation","executionId"][..]), ("compaction",&["status"][..]),
        ] {
            if let Some(obj)=ext.get(key).and_then(Value::as_object) {
                facts.insert(key.into(),Value::Object(fields.iter().filter_map(|field|
                    obj.get(*field).map(|value| ((*field).to_owned(),value.clone()))).collect()));
            }
        }
        row.native_ext=Value::Object(facts);
    }
    row
}

pub(super) fn observation(source: &SessionSnapshot) -> SessionSnapshot {
    let mut row = observation_without_voice(source);
    if let Some((worker, operation)) = super::voice_worker_link::observation(source) {
        if let Some(facts) = row.native_ext.as_object_mut() {
            facts.insert("voiceWorker".into(), worker);
            facts.insert("voiceOperation".into(), operation);
        }
    }
    row
}

pub(super) fn same_observation(a:&SessionSnapshot,b:&SessionSnapshot)->bool {
    a.key==b.key && a.bridge_epoch==b.bridge_epoch && a.run_state==b.run_state &&
    a.pending_approvals==b.pending_approvals && a.canonical_meta==b.canonical_meta && a.native_ext==b.native_ext
}

async fn send(socket:&mut WebSocket,profile:&str,rows:&[SessionSnapshot])->bool {
    matches!(timeout(Duration::from_secs(30),socket.send(Message::Text(
        json!({"profile":profile,"runs":rows}).to_string().into()
    ))).await,Ok(Ok(())))
}

pub(super) async fn serve(store:SessionStore,shutdown:Option<watch::Receiver<bool>>,mut socket:WebSocket,
    profile:String,runtime:Option<String>) {
    let mut changes=store.subscribe_run_changes();
    let mut last=store.run_directory(&profile,runtime.as_deref());
    if !send(&mut socket,&profile,&last).await {return}
    loop {
        tokio::select! {
            _=super::stream::wait_optional_shutdown(shutdown.clone())=>return,
            input=socket.recv()=>match input {
                None|Some(Err(_))|Some(Ok(Message::Close(_)))=>return,
                _=>{}
            },
            changed=changes.changed()=>{
                if changed.is_err(){return}
                let rows=store.run_directory(&profile,runtime.as_deref());
                if rows.len()==last.len() && rows.iter().zip(last.iter()).all(|(a,b)| same_observation(a,b)){continue}
                if !send(&mut socket,&profile,&rows).await{return}
                last=rows;
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::session_runtime::types::{ProviderId,SessionKey,RunState,RunPhase,SessionDelta};
    #[test]
    fn directory_is_profile_scoped_and_observes_native_completion_without_focused_subscriber(){
        let store=SessionStore::new();
        let mut change=store.subscribe_run_changes();
        let a=SessionKey::validated("work",ProviderId::Codex,"one").unwrap();
        let b=SessionKey::validated("other",ProviderId::Codex,"two").unwrap();
        for key in [&a,&b] {
            store.apply_delta(key,SessionDelta::RunStateChanged{run_state:RunState{phase:RunPhase::Running,..Default::default()}});
        }
        assert!(change.has_changed().unwrap());
        change.borrow_and_update();
        assert_eq!(store.run_directory("work",None).len(),1);
        let running=store.run_directory("work",None).pop().unwrap();
        assert_eq!(running.run_state.phase,RunPhase::Running);
        store.apply_delta(&a,SessionDelta::RunStateChanged{run_state:RunState::default()});
        assert!(change.has_changed().unwrap());
        let done=store.run_directory("work",None).pop().unwrap();
        assert_eq!(done.run_state.phase,RunPhase::Idle);
        assert!(done.messages.is_empty());
    }
    #[test]
    fn linked_worker_card_uses_directory_events_not_streaming_text_and_revokes_on_account_change(){
        use crate::session_runtime::types::ToolRecord;
        let store=SessionStore::new();
        let key=SessionKey::validated("work",ProviderId::Codex,"operator").unwrap();
        let main=SessionKey::validated("work",ProviderId::Codex,"main").unwrap();
        let epoch=store.bridge_epoch();
        let mut worker=SessionSnapshot::empty(key.clone());
        worker.native_ext=json!({
            "codexOwner":{"runtimeId":"rt","generation":2},
            "voiceWorker":{"purpose":"operation","runtimeId":"rt","generation":2,"bridgeEpoch":epoch,"accountEpoch":0,"source":{"key":main,"runtimeId":"rt"}},
            "voiceOperation":{"transactionId":"tx","operationName":"open file","sourceEpoch":epoch,"sourceGeneration":2,"sourceAccountEpoch":0,"sourceRevision":3,"workerTurnId":"turn","phase":"accepted","submittedAtMs":10}
        });
        worker.run_state=RunState{phase:RunPhase::Running,active_turn_id:Some("turn".into()),..Default::default()};
        store.replace_snapshot(worker);
        let mut changes=store.subscribe_run_changes();
        let card=store.run_directory("work",Some("rt")).pop().unwrap();
        assert_eq!(card.native_ext["voiceOperation"]["phase"],"running");
        assert!(card.messages.is_empty());
        store.apply_delta(&key,SessionDelta::MessageAppend{message_id:"reply".into(),role:"assistant".into(),turn_id:Some("turn".into()),delta:"streaming text".into()});
        assert!(!changes.has_changed().unwrap());
        store.apply_delta(&key,SessionDelta::ToolRecordUpsert{message_id:"reply".into(),turn_id:Some("turn".into()),tool:ToolRecord{id:"tool".into(),kind:"phone".into(),name:"android_tap".into(),status:"RUNNING".into(),command:None,output:String::new(),exit_code:None,meta:Value::Null}});
        assert!(changes.has_changed().unwrap());changes.borrow_and_update();
        let card=store.run_directory("work",Some("rt")).pop().unwrap();
        assert_eq!(card.native_ext["voiceOperation"]["lastStep"]["name"],"android_tap");
        assert!(card.native_ext["voiceOperation"]["result"].is_null());
        store.apply_delta(&key,SessionDelta::NativeExtPatched{patch:json!({"teamTurnReceipt":{"turnId":"turn","status":"COMPLETED","runtimeId":"rt","generation":"2"}})});
        assert!(changes.has_changed().unwrap());changes.borrow_and_update();
        let current=store.snapshot(&key).unwrap();
        assert_eq!(current.native_ext["voiceOperation"]["terminalReceipt"]["status"],"COMPLETED");
        store.invalidate_voice_worker_account("work","rt");
        assert!(changes.has_changed().unwrap());
        let revoked=store.run_directory("work",Some("rt")).pop().unwrap();
        assert!(revoked.native_ext["voiceOperation"].is_null());
        assert!(revoked.native_ext["voiceWorker"].is_null());
        assert!(store.snapshot(&key).unwrap().native_ext["voiceOperation"].is_object());
        assert!(store.snapshot(&main).is_none());
    }

}
