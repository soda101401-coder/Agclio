//! Native DSH compaction: the optional command returns a real execution receipt;
//! the durable journal, not a local timer, owns progress and committed checkpoints.
use super::*;

pub(super) fn command_args(session_id: &str) -> Value {
    json!({"agentId": session_id, "line": "/compact", "submittedAttachments": []})
}

pub(super) fn confirm_command(reply: &Value) -> Result<(), DriverError> {
    if reply["commandId"].as_str().is_some_and(|id| !id.is_empty()) &&
        reply["result"]["kind"] == "success" {
        return Ok(());
    }
    if reply.is_null() {
        return Err(DriverError::not_implemented("DSH native /compact command is unavailable"));
    }
    // A matched command failure may have changed history before persistence failed.
    Err(DriverError::internal(reply["result"]["text"].as_str()
        .unwrap_or("DSH did not confirm the native /compact command")))
}

fn data(ev: &Value) -> &Value { ev.get("data").unwrap_or(ev) }
fn native_id(ev: &Value) -> Option<&str> {
    data(ev)["compactionId"].as_str().filter(|id| !id.is_empty())
}

fn checkpoint_id(ev: &Value) -> Option<&str> {
    if ev["type"] != "user/message" || ev["surfaceOp"]["op"] != "replace" { return None; }
    let source = &data(ev)["source"];
    (source["kind"] == "compact-checkpoint").then(|| source["compactionId"].as_str()).flatten().filter(|id| !id.is_empty())
}

fn active_after(records: &[Value]) -> Option<Option<String>> {
    let mut active: Option<Option<String>> = None;
    let mut owner_turn = None;
    for rec in records {
        let ev = rec.get("event").unwrap_or(rec);
        match ev["type"].as_str() {
            Some("compaction/start") => {
                if let Some(id) = native_id(ev) {
                    active = Some(Some(id.to_owned()));
                    owner_turn = data(ev)["turn"].as_u64();
                }
            }
            Some("compaction/summary") => {
                if let Some(id) = native_id(ev) { active = Some(Some(id.to_owned())); }
            }
            Some("compaction/end") => {
                if let Some(id) = native_id(ev) {
                    if active.as_ref().and_then(|value| value.as_deref()).is_none_or(|open| open == id) {
                        active = Some(None);
                        owner_turn = None;
                    }
                }
            }
            Some("session/end-seed") => { active = Some(None); owner_turn = None; }
            Some("turn/end") if owner_turn.is_some() && owner_turn == data(ev)["turn"].as_u64() => {
                active = Some(None); owner_turn = None;
            }
            _ => {
                if let Some(id) = checkpoint_id(ev) { active = Some(Some(id.to_owned())); }
            }
        }
    }
    active
}

fn set_active(store: &SessionStore, key: &SessionKey, id: Option<&str>) {
    store.apply_delta_if(key, SessionDelta::NativeExtPatched { patch:json!({
        "compacting":id.is_some(),"dshCompactionId":id
    })}, |current| current.is_some_and(|snap| snap.native_ext["compacting"].as_bool()!=Some(id.is_some()) ||
        snap.native_ext["dshCompactionId"].as_str()!=id));
}

pub(super) fn note_checkpoint(store:&SessionStore,key:&SessionKey,ev:&Value,owner:&EndpointOwner) {
    let Some(id)=checkpoint_id(ev) else{return};
    let sequence=ev["seq"].as_u64();
    let owner=serde_json::to_value(owner).expect("DSH native owner serializes");
    let row_id=format!("dsh-compact-{id}");
    crate::session_runtime::memory_context_boundary::commit(store,key,id,sequence,
        |s|s.native_ext["dshOwner"]==owner,
        |s|s.messages.iter().any(|m|m.id==row_id&&m.meta["itemType"]=="compaction"&&m.meta["seq"]==ev["seq"]));
}

pub(super) fn note_baseline_checkpoint(store:&SessionStore,key:&SessionKey,records:&[Value],owner:&EndpointOwner) {
    if let Some(ev)=records.iter().rev().map(|r|r.get("event").unwrap_or(r))
        .find(|ev|checkpoint_id(ev).is_some()&&ev["seq"].as_u64().is_some()) {
        note_checkpoint(store,key,ev,owner);
    }
}

pub(super) fn project_baseline(store: &SessionStore, key: &SessionKey, records: &[Value]) {
    if let Some(active) = active_after(records) { set_active(store,key,active.as_deref()); }
}

pub(super) fn project_event(store: &SessionStore, key: &SessionKey, ev: &Value, live: bool) {
    if ev["type"] == "session/end-seed" {
        if live { set_active(store, key, None); }
        return;
    }
    let Some(id) = native_id(ev) else { return; };
    match ev["type"].as_str() {
        Some("compaction/start") => if live { set_active(store, key, Some(id)); },
        // Summary generation alone is not a committed surface replacement.
        Some("compaction/summary") => {}
        Some("compaction/end") => {
            if live && store.inspect_snapshot(key, |snap| snap.native_ext["dshCompactionId"].as_str().is_none_or(|open| open == id)).unwrap_or(false) {
                set_active(store, key, None);
            }
            if let Some(error) = data(ev)["error"].as_str().filter(|value| !value.is_empty()) {
                let row_id = format!("dsh-compact-{id}");
                let existing = store.inspect_snapshot(key, |snap| snap.messages.iter().find(|row| row.id==row_id).cloned()).flatten();
                let message = match existing {
                    Some(mut message) => {
                        message.meta["status"] = json!("failed");
                        message.meta["error"] = json!(error);
                        message
                    }
                    None => summary_row(ev, id, error.to_owned(), "failed")
                };
                store.apply_delta(key, SessionDelta::MessageUpsert { message });
            }
        }
        _ => {}
    }
}

// The actual native replacement is the commit point. This is never shown as a
// user's message, and the model's compressed context is not duplicated in chat.
pub(super) fn project_checkpoint(store: &SessionStore, key: &SessionKey, ev: &Value) -> bool {
    let Some(id) = checkpoint_id(ev) else { return false; };
    let row_id = format!("dsh-compact-{id}");
    let existing = store.inspect_snapshot(key, |snap| snap.messages.iter().find(|row| row.id==row_id).cloned()).flatten();
    let mut message = summary_row(ev, id, "Context compacted".to_owned(), "completed");
    // Reopening a truncated history must not erase a later native error already observed.
    if let Some(previous) = existing.filter(|row| row.meta["status"]=="failed") {
        message.meta["status"] = previous.meta["status"].clone();
        message.meta["error"] = previous.meta["error"].clone();
    }
    store.apply_delta(key, SessionDelta::MessageUpsert{message});
    true
}

fn summary_row(ev: &Value, id: &str, text: String, status: &str) -> SessionMessage {
    SessionMessage {
        id: format!("dsh-compact-{id}"), role:"summary".to_owned(),text,thought:None,tool_calls:Vec::new(),
        turn_id:data(ev)["turn"].as_u64().map(|turn|turn.to_string()),streaming:false,
        meta:json!({"itemType":"compaction","compactionId":id,"status":status,"seq":ev["seq"]}),
        updated_at_ms:ev["time"].as_i64().unwrap_or_else(now_ms),blocks:Vec::new(),content_rev:0,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn native_compaction_command_and_committed_replacement() {
        assert_eq!(command_args("s"),json!({"agentId":"s","line":"/compact","submittedAttachments":[]}));
        assert!(confirm_command(&json!({"commandId":"r","result":{"kind":"success","text":"No compactable history yet."}})).is_ok());
        assert!(confirm_command(&json!({"commandId":"r","result":{"kind":"error","text":"Compaction cancelled."}})).is_err());
        assert!(confirm_command(&Value::Null).is_err());

        let store = SessionStore::new();
        let key = SessionKey::validated("default",ProviderId::Dsh,"s").unwrap();
        store.apply_delta(&key,SessionDelta::NativeExtPatched{patch:json!({})});
        let started=json!({"type":"compaction/start","seq":2,"data":{"turn":null,"compactionId":"c"}});
        let summary=json!({"type":"compaction/summary","seq":3,"data":{"compactionId":"c","summary":[{"type":"text","text":"private context"}],"shadowedTokenCount":40}});
        let checkpoint=json!({"type":"user/message","seq":4,"surfaceOp":{"op":"replace","startSeq":0,"endSeq":1},"data":{"source":{"kind":"compact-checkpoint","compactionId":"c"},"content":[{"type":"text","text":"private context"}]}});
        let ended=json!({"type":"compaction/end","seq":5,"data":{"turn":null,"compactionId":"c"}});
        project_event(&store,&key,&started,true);
        project_event(&store,&key,&summary,true);
        assert!(store.snapshot(&key).unwrap().canonical_meta.compacting);
        assert!(store.snapshot(&key).unwrap().messages.is_empty());
        assert!(project_checkpoint(&store,&key,&checkpoint));
        assert_eq!(store.snapshot(&key).unwrap().messages[0].text,"Context compacted");
        assert!(store.snapshot(&key).unwrap().canonical_meta.compacting);
        project_event(&store,&key,&ended,true);
        assert!(!store.snapshot(&key).unwrap().canonical_meta.compacting);
        assert_eq!(active_after(&[started.clone(),summary,checkpoint,ended]),Some(None));
        assert_eq!(active_after(&[started]),Some(Some("c".into())));
    }
    #[test]
    fn recall_context_requires_the_native_committed_replacement_and_owner() {
        use crate::session_runtime::memory_context_boundary::current;
        let store=SessionStore::new();
        let key=SessionKey::validated("work",ProviderId::Dsh,"recall").unwrap();
        let owner=EndpointOwner::Hosted{runtime_id:"linux".into(),generation:"2".into()};
        let other=EndpointOwner::Hosted{runtime_id:"linux".into(),generation:"1".into()};
        store.apply_delta(&key,SessionDelta::NativeExtPatched{patch:json!({"dshOwner":owner})});
        let cp=|id:&str,seq:u64|json!({"type":"user/message","seq":seq,"surfaceOp":{"op":"replace","startSeq":0,"endSeq":1},"data":{"source":{"kind":"compact-checkpoint","compactionId":id}}});
        note_checkpoint(&store,&key,&cp("stale",1),&other);
        note_checkpoint(&store,&key,&json!({"type":"compaction/end","data":{"compactionId":"not-committed"}}),&owner);
        assert_eq!(current(&store,&key),None);
        note_checkpoint(&store,&key,&cp("a",2),&owner);
        let first=current(&store,&key);assert!(first.is_some());
        note_checkpoint(&store,&key,&cp("b",4),&owner);
        let second=current(&store,&key);assert_ne!(first,second);
        note_baseline_checkpoint(&store,&key,&[cp("old",1),cp("a",2)],&owner);
        assert_eq!(current(&store,&key),second);
    }

    #[test]
    fn old_end_or_seed_does_not_invent_a_completion() {
        let start=json!({"type":"compaction/start","data":{"turn":null,"compactionId":"current"}});
        let old=json!({"type":"compaction/end","data":{"turn":null,"compactionId":"old"}});
        assert_eq!(active_after(&[start.clone(),old]),Some(Some("current".into())));
        assert_eq!(active_after(&[start,json!({"type":"session/end-seed"})]),Some(None));
    }
}
