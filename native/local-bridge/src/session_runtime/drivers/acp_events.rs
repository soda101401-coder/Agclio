//! Stable ACP v1 compaction entities and live notices.
use super::*;

fn merge_compaction(previous: Option<&Value>, update: &Value) -> Option<Value> {
    let id = update["compactionId"].as_str().filter(|s| !s.is_empty())?;
    let mut next = previous.cloned().filter(Value::is_object)
        .unwrap_or_else(|| json!({"compactionId": id, "status": "in_progress"}));
    match update["sessionUpdate"].as_str()? {
        "compaction_update" => {
            let status = update["status"].as_str().filter(|s| !s.is_empty())?;
            next["status"] = json!(status);
            for field in ["summary", "error", "_meta"] {
                if let Some(value) = update.get(field) {
                    next[field] = value.clone();
                }
            }
        }
        "compaction_summary_chunk" => {
            let block = update.get("content").filter(|v| v.is_object())?;
            if !next["summary"].is_array() { next["summary"] = json!([]); }
            next["summary"].as_array_mut()?.push(block.clone());
        }
        _ => return None,
    }
    Some(next)
}

fn compaction_text(entity: &Value) -> String {
    entity["summary"].as_array().into_iter().flatten().filter_map(|block| match block["type"].as_str() {
        Some("text") => block["text"].as_str(),
        Some("resource_link") => block["uri"].as_str(),
        _ => None,
    }).collect::<Vec<_>>().join("")
}

#[cfg(test)]
fn project_compaction(store: &SessionStore, key: &SessionKey, update: &Value, turn: Option<&str>) {
    project_compaction_owned(store,key,update,turn,None)
}
pub(super) fn project_compaction_owned(store: &SessionStore, key: &SessionKey, update: &Value, turn: Option<&str>, execution:Option<&str>) {
    let Some(id) = update["compactionId"].as_str().filter(|s| !s.is_empty()) else {
        // Legacy providers emitted the progress-only variant without an entity ID.
        if update["sessionUpdate"] == "compaction_update" {
            store.apply_delta(key, SessionDelta::NativeExtPatched { patch: json!({"compaction": update}) });
        }
        return;
    };
    let message_id = format!("acp-compaction:{id}");
    // ACP updates are ordered on one channel. Preserve the first timeline position
    // and use the existing summary/system presentation instead of assistant message chunks.
    for _ in 0..3 {
        let prior = store.inspect_snapshot(key, |snap| snap.messages.iter().find(|m| m.id == message_id).cloned()).flatten();
        if prior.as_ref().is_some_and(|m| !m.meta["acpCompaction"].is_object()) { return; }
        let Some(entity) = merge_compaction(prior.as_ref().map(|m| &m.meta["acpCompaction"]), update) else { return; };
        let status = entity["status"].as_str().unwrap_or("unknown");
        if update["sessionUpdate"]=="compaction_update" && update["status"]=="completed" && entity["error"].is_null() {
            if let Some(execution)=execution {
                crate::session_runtime::memory_context_boundary::commit(store,key,id,None,
                    |s|s.native_ext["executionId"].as_str()==Some(execution),
                    |s|s.messages.iter().any(|m|m.id==message_id&&m.meta["acpCompaction"]["status"]=="completed"));
            }
        }
        let summary = compaction_text(&entity);
        let streaming = status == "in_progress";
        let role = if streaming || (status == "completed" && !summary.is_empty()) { "summary" } else { "system" };
        let text = if role == "summary" { summary } else if let Some(err) = entity["error"].as_str().filter(|s| !s.is_empty()) {
            format!("Context compaction ({status}): {err}")
        } else if summary.is_empty() { format!("Context compaction: {status}") }
        else { format!("Context compaction ({status})\n{summary}") };
        let next = SessionMessage {
            id: message_id.clone(), role: role.into(), text, thought: None,
            tool_calls: vec![], blocks: vec![], content_rev: 0,
            turn_id: prior.as_ref().and_then(|m| m.turn_id.clone()).or_else(|| turn.map(str::to_owned)),
            streaming, meta: json!({"acpCompaction":entity,"nativeEventId":id}),
            updated_at_ms: prior.as_ref().map(|m| m.updated_at_ms).unwrap_or_else(now_ms),
        };
        if prior.as_ref().is_some_and(|m| m.meta == next.meta && m.text == next.text && m.streaming == next.streaming) { return; }
        if store.apply_delta_if(key,SessionDelta::MessageUpsert { message: next },|snap|
            snap.and_then(|s|s.messages.iter().find(|m|m.id==message_id)) == prior.as_ref()).is_some() {
            let compacting = store.inspect_snapshot(key,|s|s.messages.iter().any(|m|m.meta["acpCompaction"]["status"]=="in_progress")).unwrap_or(false);
            store.apply_delta(key,SessionDelta::NativeExtPatched { patch:json!({
                "compacting":compacting,
                "compaction":{"compactionId":id,"status":if compacting {"in_progress"}else{status}}
            })});
            return;
        }
    }
}

pub(super) fn project_notice(store: &SessionStore, key: &SessionKey, update: &Value) {
    let Some(title) = update["title"].as_str().filter(|s| !s.trim().is_empty()) else { return; };
    let Some(severity) = update["severity"].as_str().filter(|s| !s.is_empty()) else { return; };
    // Event presentation only. Even a severity of error does not change run state.
    store.apply_delta(key, SessionDelta::NativeExtPatched { patch: json!({"lastNotice":{
        "sessionUpdate":"notice","title":title,"severity":severity,
        "description":update["description"],"_meta":update["_meta"],"text":null,"message":null
    }})});
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn native_compaction_chunks_replace_clear_and_keep_timeline_order() {
        let store = SessionStore::new();
        let key = SessionKey::validated("work", ProviderId::Acp, "fixture").unwrap();
        project_compaction(&store,&key,&json!({"sessionUpdate":"compaction_update","compactionId":"one","status":"in_progress"}),None);
        project_compaction(&store,&key,&json!({"sessionUpdate":"compaction_summary_chunk","compactionId":"one","content":{"type":"text","text":"draft"}}),None);
        store.apply_delta(&key,SessionDelta::MessageAppend {message_id:"after".into(),role:"assistant".into(),turn_id:None,delta:"later".into()});
        project_compaction(&store,&key,&json!({"sessionUpdate":"compaction_update","compactionId":"one","status":"completed","summary":[{"type":"text","text":"final"}]}),None);
        let snapshot=store.snapshot(&key).unwrap();
        assert_eq!(snapshot.messages.len(),2);
        assert_eq!(snapshot.messages[0].id,"acp-compaction:one");
        assert_eq!(snapshot.messages[0].role,"summary");
        assert_eq!(snapshot.messages[0].text,"final");
        assert_eq!(snapshot.messages[1].id,"after");
        assert!(!snapshot.canonical_meta.compacting);
        project_compaction(&store,&key,&json!({"sessionUpdate":"compaction_update","compactionId":"one","status":"completed","summary":null}),None);
        let snapshot=store.snapshot(&key).unwrap();
        assert_eq!(snapshot.messages.len(),2);
        assert_eq!(snapshot.messages[0].role,"system");
        assert!(snapshot.messages[0].meta["acpCompaction"]["summary"].is_null());
    }

    #[test]
    fn recall_context_uses_only_native_completed_owned_compactions() {
        use crate::session_runtime::memory_context_boundary::current;
        let store=SessionStore::new();
        let key=SessionKey::validated("work",ProviderId::Acp,"recall").unwrap();
        store.apply_delta(&key,SessionDelta::NativeExtPatched{patch:json!({"executionId":"current"})});
        let event=|id:&str,status:&str|json!({"sessionUpdate":"compaction_update","compactionId":id,"status":status});
        let project=|id:&str,status:&str,owner:&str|project_compaction_owned(&store,&key,&event(id,status),Some("turn"),Some(owner));
        project("stale","completed","old");
        project("start","in_progress","current");
        project("failed","failed","current");
        assert_eq!(current(&store,&key),None);
        project("one","completed","current");
        let first=current(&store,&key);assert!(first.is_some());
        project("one","completed","current");
        assert_eq!(current(&store,&key),first);
        project("two","completed","current");
        assert_ne!(current(&store,&key),first);
        let second=current(&store,&key);
        project("one","completed","current");
        assert_eq!(current(&store,&key),second);
    }

    #[test]
    fn notice_does_not_create_message_or_change_run_state() {
        let store=SessionStore::new();
        let key=SessionKey::validated("work",ProviderId::Acp,"fixture").unwrap();
        project_notice(&store,&key,&json!({"sessionUpdate":"notice","severity":"error","title":"MCP unavailable","description":"continuing"}));
        let snap=store.snapshot(&key).unwrap();
        assert_eq!(snap.run_state.phase,RunPhase::Idle);
        assert!(snap.messages.is_empty());
        assert_eq!(snap.native_ext["lastNotice"]["title"],"MCP unavailable");
        assert_eq!(snap.native_ext["lastNotice"]["description"],"continuing");
        project_notice(&store,&key,&json!({"sessionUpdate":"notice","severity":"info","title":"Recovered"}));
        assert!(store.snapshot(&key).unwrap().native_ext["lastNotice"]["description"].is_null());
    }
}
