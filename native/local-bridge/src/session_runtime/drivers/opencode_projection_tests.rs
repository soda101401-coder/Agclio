use super::*;

#[test]
fn projects_v2_execution_step_reasoning_usage_context_and_compaction() {
    let store = SessionStore::new();
    let key = SessionKey::validated("default", ProviderId::Opencode, "ses-v2").unwrap();

    project_opencode_sse_event(
        &store,
        "default",
        &json!({
            "id": "exec-1",
            "type": "session.execution.started",
            "data": { "sessionID": "ses-v2" }
        }),
    );
    assert_eq!(store.snapshot(&key).unwrap().run_state.phase, RunPhase::Running);

    project_opencode_sse_event(
        &store,
        "default",
        &json!({
            "type": "session.reasoning.delta",
            "data": { "sessionID": "ses-v2", "assistantMessageID": "msg-1", "delta": "Thinking..." }
        }),
    );
    project_opencode_sse_event(
        &store,
        "default",
        &json!({
            "type": "session.text.delta",
            "data": { "sessionID": "ses-v2", "assistantMessageID": "msg-1", "delta": "Answer" }
        }),
    );
    project_opencode_sse_event(
        &store,
        "default",
        &json!({
            "type": "session.step.ended",
            "data": {
                "sessionID": "ses-v2",
                "assistantMessageID": "msg-1",
                "contextWindow": 200000,
                "tokens": { "input": 1000, "output": 200, "reasoning": 50, "cache": { "read": 300, "write": 100 } }
            }
        }),
    );
    project_opencode_sse_event(
        &store,
        "default",
        &json!({
            "type": "session.compaction.ended",
            "data": { "sessionID": "ses-v2", "summary": "Trimmed history" }
        }),
    );
    project_opencode_sse_event(
        &store,
        "default",
        &json!({
            "type": "session.execution.succeeded",
            "data": { "sessionID": "ses-v2" }
        }),
    );

    let snap = store.snapshot(&key).unwrap();
    assert_eq!(snap.run_state.phase, RunPhase::Idle);
    let msg = snap.messages.iter().find(|m| m.id == "msg-1").unwrap();
    assert_eq!(msg.thought.as_deref(), Some("Thinking..."));
    assert_eq!(msg.text, "Answer");
    assert!(!msg.streaming);
    assert_eq!(snap.usage.input_tokens, 1000);
    assert_eq!(snap.usage.output_tokens, 200);
    assert_eq!(snap.usage.reasoning_tokens, 50);
    assert_eq!(snap.usage.cache_write_input_tokens,100);
    assert_eq!(snap.usage.cached_input_tokens, 300);
    assert_eq!(snap.usage.total_tokens, 1650);
    assert_eq!(snap.context_state.used_tokens, 1400);
    assert_eq!(snap.context_state.max_tokens, 200000);
    assert!(snap.messages.iter().any(|m| m.role == "summary" && m.text == "Trimmed history"));
}

#[test]
fn projects_permissions_questions_and_inbox_events() {
    let store = SessionStore::new();
    let key = SessionKey::validated("default", ProviderId::Opencode, "ses-int").unwrap();

    project_opencode_sse_event(
        &store,
        "default",
        &json!({
            "type": "permission.asked",
            "data": { "sessionID": "ses-int", "id": "perm-1", "action": "shell" }
        }),
    );
    project_opencode_sse_event(
        &store,
        "default",
        &json!({
            "type": "question.asked",
            "data": { "sessionID": "ses-int", "id": "q-1", "question": "Proceed?" }
        }),
    );
    assert_eq!(store.snapshot(&key).unwrap().pending_approvals.len(), 2);

    project_opencode_sse_event(
        &store,
        "default",
        &json!({
            "type": "permission.replied",
            "data": { "sessionID": "ses-int", "requestID": "perm-1", "reply": "once" }
        }),
    );
    project_opencode_sse_event(
        &store,
        "default",
        &json!({
            "type": "question.replied",
            "data": { "sessionID": "ses-int", "requestID": "q-1" }
        }),
    );
    assert!(store.snapshot(&key).unwrap().pending_approvals.is_empty());

    project_opencode_sse_event(
        &store,
        "default",
        &json!({
            "type": "session.inbox.enqueued",
            "data": {
                "sessionID": "ses-int",
                "inboxID": "inb-1",
                "item": { "type": "user", "delivery": "queue", "payload": { "text": "next" } }
            }
        }),
    );
    assert_eq!(store.snapshot(&key).unwrap().native_ext["inbox"]["inb-1"]["delivery"], "queue");

    project_opencode_sse_event(
        &store,
        "default",
        &json!({
            "type": "session.inbox.delivered",
            "data": { "sessionID": "ses-int", "inboxID": "inb-1" }
        }),
    );
    assert!(store.snapshot(&key).unwrap().native_ext["inbox"].get("inb-1").is_none());
}


#[test]
fn projects_opencode_todo_updated_and_todowrite_into_typed_plans() {
    let store = SessionStore::new();
    let key = SessionKey::validated("default", ProviderId::Opencode, "ses-todo").unwrap();

    // 1. SSE todo.updated
    project_opencode_sse_event(
        &store,
        "default",
        &json!({
            "type": "todo.updated",
            "properties": {
                "sessionID": "ses-todo",
                "todos": [
                    { "content": "Inspect server", "status": "completed", "priority": "medium" },
                    { "content": "Patch projector", "status": "in-progress", "priority": "high" }
                ]
            }
        }),
    );
    let snap = store.snapshot(&key).unwrap();
    let plan = snap.plans.iter().find(|p| p.plan_id == "opencode-todos").unwrap();
    assert_eq!(plan.entries.len(), 2);
    assert_eq!(plan.entries[0].status, "completed");
    assert_eq!(plan.entries[1].status, "in_progress");
    assert_eq!(plan.entries[1].priority.as_deref(), Some("high"));

    // 2. v2 live todowrite tool event replaces todos
    project_opencode_sse_event(
        &store,
        "default",
        &json!({
            "type": "session.tool.success",
            "data": {
                "sessionID": "ses-todo",
                "assistantMessageID": "msg-2",
                "id": "call_todo",
                "name": "todowrite",
                "input": {
                    "todos": [
                        { "content": "Verify build", "status": "pending" },
                        { "content": "Drop obsolete", "status": "cancelled" }
                    ]
                }
            }
        }),
    );
    let snap = store.snapshot(&key).unwrap();
    let plan = snap.plans.iter().find(|p| p.plan_id == "opencode-todos").unwrap();
    assert_eq!(plan.entries.len(), 2);
    assert_eq!(plan.entries[0].content, "Verify build");
    assert_eq!(plan.entries[0].status, "pending");
    assert_eq!(plan.entries[1].status, "cancelled");

    // 3. History hydration via parse_opencode_messages
    let hydrated = parse_opencode_messages(
        &key,
        &[json!({
            "id": "msg_hist",
            "type": "assistant",
            "content": [{
                "type": "tool",
                "id": "call_1",
                "name": "todowrite",
                "state": {
                    "status": "completed",
                    "input": {
                        "todos": [
                            { "content": "Write changelog", "status": "completed" },
                            { "content": "Tag release", "status": "in_progress" }
                        ]
                    }
                }
            }]
        })],
    );
    assert_eq!(hydrated.plans.len(), 1);
    assert_eq!(hydrated.plans[0].plan_id, "opencode-todos");
    assert_eq!(hydrated.plans[0].entries.len(), 2);
    assert_eq!(hydrated.plans[0].entries[1].status, "in_progress");
}

#[test]
fn native_failure_survives_legacy_idle_until_new_execution() {
    let store = SessionStore::new();
    let key = SessionKey::validated("default", ProviderId::Opencode, "ses-fail").unwrap();
    for frame in [
        json!({"type":"session.execution.started","data":{"sessionID":"ses-fail"}}),
        json!({"type":"session.execution.failed","data":{"sessionID":"ses-fail","error":{"message":"Native model rejected request"}}}),
        json!({"type":"session.idle","properties":{"sessionID":"ses-fail"}}),
        json!({"type":"session.status","properties":{"sessionID":"ses-fail","status":{"type":"idle"}}}),
    ] {
        project_opencode_sse_event(&store,"default",&frame);
    }
    let failed=store.snapshot(&key).unwrap();
    assert_eq!(failed.run_state.phase,RunPhase::Error);
    assert_eq!(failed.run_state.error.as_deref(),Some("Native model rejected request"));
    project_opencode_sse_event(&store,"default",&json!({"type":"session.execution.started","data":{"sessionID":"ses-fail"}}));
    assert_eq!(store.snapshot(&key).unwrap().run_state.phase,RunPhase::Running);
    assert!(store.snapshot(&key).unwrap().run_state.error.is_none());
}

#[test]
fn v1_step_receipts_replace_duplicate_and_message_summary_and_match_hydration() {
    let store=SessionStore::new();
    let key=SessionKey::validated("default",ProviderId::Opencode,"ses-usage").unwrap();
    let tokens=json!({"input":100,"output":20,"reasoning":5,"cache":{"read":30,"write":10}});
    let info=json!({"sessionID":"ses-usage","id":"msg-1","role":"assistant","tokens":tokens,"cost":0.01});
    let text=json!({"sessionID":"ses-usage","messageID":"msg-1","id":"text","type":"text","text":"reply"});
    project_opencode_sse_event(&store,"default",&json!({"type":"message.part.updated","properties":{"part":text}}));
    let mut items=Vec::new();
    for id in ["step-a","step-b"] {
        let part=json!({"sessionID":"ses-usage","messageID":"msg-1","id":id,"type":"step-finish","tokens":tokens,"cost":0.01});
        for event in [
            json!({"type":"message.updated","properties":{"info":info}}),
            json!({"type":"message.part.updated","properties":{"part":part}}),
            json!({"type":"message.part.updated","properties":{"part":part}}),
        ] {project_opencode_sse_event(&store,"default",&event);}
        items.push(part);
    }
    let snapshot=store.snapshot(&key).unwrap();
    let hydrated=parse_opencode_messages(&key,&[json!({"info":info,"parts":items})]);
    assert_eq!(snapshot.usage.total_tokens,330);
    assert_eq!(snapshot.usage.input_tokens,200);
    assert_eq!(snapshot.usage.output_tokens,40);
    assert_eq!(snapshot.usage.reasoning_tokens,10);
    assert_eq!(snapshot.usage.cached_input_tokens,60);
    assert_eq!(snapshot.usage.cache_write_input_tokens,20);
    assert_eq!(snapshot.usage.total_requests,2);
    assert_eq!(snapshot.usage,hydrated.usage);
}

#[test]
fn v2_replayed_terminal_and_absolute_usage_do_not_double_count() {
    let store=SessionStore::new();
    let key=SessionKey::validated("default",ProviderId::Opencode,"ses-usage").unwrap();
    let tokens=json!({"input":100,"output":20,"reasoning":5,"cache":{"read":30,"write":10}});
    project_opencode_sse_event(&store,"default",&json!({"type":"session.text.delta","data":{"sessionID":"ses-usage","assistantMessageID":"msg-1","delta":"x"}}));
    let step=json!({"type":"session.step.ended","id":"evt-1","data":{"sessionID":"ses-usage","assistantMessageID":"msg-1","tokens":tokens,"cost":0.01}});
    let aggregate=json!({"type":"session.usage.updated","data":{"sessionID":"ses-usage","tokens":{"input":120,"output":25,"reasoning":5,"cache":{"read":30,"write":10}},"cost":0.015}});
    for e in [&step,&step,&aggregate,&aggregate,&step] {project_opencode_sse_event(&store,"default",e);}
    let snap=store.snapshot(&key).unwrap();
    assert_eq!(snap.usage.total_tokens,190);
    assert_eq!(snap.usage.total_requests,1);
    assert_eq!(snap.usage.cost_usd,Some(0.015));
    assert_eq!(snap.messages[0].meta["turnUsage"]["totalTokens"],165);
}

#[test]
fn dot_native_message_marker_distinguishes_opencode_message_and_part_ids() {
    let store = SessionStore::new();
    let key = SessionKey::validated("default", ProviderId::Opencode, "ses-native-message-id").unwrap();
    let notify = |event: Value| project_opencode_sse_event(&store, "default", &event);
    notify(json!({"type":"session.text.delta","data":{"sessionID":"ses-native-message-id","assistantMessageID":"msg-a","delta":"part A"}}));
    notify(json!({"type":"session.text.delta","data":{"sessionID":"ses-native-message-id","delta":"missing id"}}));
    notify(json!({"type":"message.part.updated","properties":{"part":{"sessionID":"ses-native-message-id","id":"part-only","type":"text","text":"part only"}}}));
    let snap=store.snapshot(&key).unwrap();
    let a=snap.messages.iter().find(|m|m.id=="msg-a").unwrap();
    assert_eq!(a.meta["nativeMessageId"],"msg-a");
    assert_eq!(a.text,"part A");
    assert!(snap.messages.iter().find(|m|m.id=="opencode-live").unwrap().meta["nativeMessageId"].is_null());
    assert!(snap.messages.iter().find(|m|m.id=="part-only").unwrap().meta["nativeMessageId"].is_null());
}

#[test]
fn replay_native_opencode_denial_inbox_and_reconnect() {
    use crate::session_runtime::store::ReplayResult;
    let store = SessionStore::new();
    let key = SessionKey::validated("work", ProviderId::Opencode, "fixture-session").unwrap();
    let mut disconnected = None;
    for row in include_str!("../../../fixtures/session_runtime_v2/native_transcripts/opencode_reconnect.ndjson")
        .lines().map(|line| serde_json::from_str::<Value>(line).unwrap()) {
        let label = row["label"].as_str().unwrap();
        project_opencode_sse_event(&store, "work", &row["frame"]);
        let snap = store.snapshot(&key).unwrap();
        let phase = match label {
            "permission" | "question" | "queued" | "denied" => RunPhase::WaitingApproval,
            "failed" | "legacy_idle" => RunPhase::Error,
            _ => RunPhase::Running,
        };
        assert_eq!(snap.run_state.phase, phase, "{label}");
        let pending: Vec<_> = snap.pending_approvals.iter().map(|a| a.request_id.as_str()).collect();
        match label {
            "permission" => assert_eq!(pending, vec!["p1"]),
            "question" | "queued" => assert_eq!(pending, vec!["p1", "q1"]),
            "denied" => assert_eq!(pending, vec!["q1"]),
            _ => assert!(pending.is_empty(), "{label}"),
        }
        if label == "queued" {
            assert_eq!(snap.native_ext["inbox"]["queue1"]["delivery"], "queue");
            disconnected = Some((snap.bridge_epoch, snap.revision));
        }
        if matches!(label, "denied" | "question_rejected") {
            assert_eq!(snap.native_ext["inbox"]["queue1"]["delivery"], "queue",
                "approval response must not consume an unrelated supplement");
        }
        if matches!(label, "delivered" | "text_after_disconnect" | "failed" | "legacy_idle") {
            assert!(snap.native_ext["inbox"].get("queue1").is_none());
        }
        if label == "legacy_idle" {
            assert_eq!(snap.run_state.error.as_deref(), Some("Permission denied"));
            assert_eq!(snap.messages.iter().find(|m| m.id == "reply").unwrap().text, "Checking done.");
        }
    }
    let (epoch, revision) = disconnected.unwrap();
    let final_snap = store.snapshot(&key).unwrap();
    let (_rx, replay) = store.subscribe_with_epoch(&key, Some(revision), Some(epoch));
    match replay {
        ReplayResult::Events(rows) => {
            let revisions: Vec<u64> = rows.iter().map(|ev| ev.revision).collect();
            assert_eq!(revisions, ((revision + 1)..=final_snap.revision).collect::<Vec<_>>());
            assert!(rows.iter().all(|event| event.key == key && event.bridge_epoch == epoch));
        }
        _ => panic!("retained same-epoch cursor must receive incremental frames"),
    }
    let (_rx, replay) = store.subscribe_with_epoch(&key, Some(revision), Some(epoch.wrapping_add(1)));
    match replay {
        ReplayResult::FullSnapshot(snap) => {
            assert_eq!(snap.revision, final_snap.revision);
            assert_eq!(snap.run_state.phase, RunPhase::Error);
            assert!(snap.pending_approvals.is_empty());
        }
        _ => panic!("wrong-epoch cursor must not receive stale deltas"),
    }
}

#[test]
fn native_model_info_before_or_after_step_receipt_preserves_exact_usage(){
    for model_first in [true,false]{
        let store=SessionStore::new();
        let key=SessionKey::validated("default",ProviderId::Opencode,"ses-model").unwrap();
        let send=|event:Value|project_opencode_sse_event(&store,"default",&event);
        send(json!({"type":"message.part.updated","properties":{"part":{"sessionID":"ses-model","messageID":"reply","id":"text","type":"text","text":"reply"}}}));
        let info=json!({"type":"message.updated","properties":{"info":{"sessionID":"ses-model","id":"reply","role":"assistant","providerID":"openai","modelID":"gpt-5.4"}}});
        let step=json!({"type":"message.part.updated","properties":{"part":{"sessionID":"ses-model","messageID":"reply","id":"step","type":"step-finish","tokens":{"input":100,"output":20,"reasoning":5,"cache":{"read":30,"write":10}},"cost":0.01}}});
        if model_first{send(info.clone());}
        send(step.clone());
        if !model_first{
            assert!(store.snapshot(&key).unwrap().messages[0].meta["turnUsage"]["model"].is_null());
            // Different message-level totals must not replace the step sum.
            let mut late=info.clone();late["properties"]["info"]["tokens"]=json!({"input":999,"output":999});
            send(late);
        }
        send(info.clone());send(step);
        let snapshot=store.snapshot(&key).unwrap();
        let usage=&snapshot.messages[0].meta["turnUsage"];
        assert_eq!(usage["model"],"openai/gpt-5.4");
        assert_eq!(usage["totalTokens"],165);
        assert_eq!(snapshot.usage.total_tokens,165);
        assert_eq!(snapshot.usage.total_requests,1);
    }
}

#[test]
fn reasoning_ended_long_history_uses_final_only_without_prior_delta() {
    let store=SessionStore::new();
    let key=SessionKey::validated("default",ProviderId::Opencode,"long-reasoning").unwrap();
    let mut snapshot=SessionSnapshot::empty(key.clone());
    snapshot.messages=(0..10_000).map(|i|serde_json::from_value(json!({
        "id":format!("old-{i}"),"role":"assistant","text":"historical content"
    })).unwrap()).collect();
    store.replace_snapshot(snapshot);
    let send=|kind:&str,id:&str,body:Value|{
        let mut data=body;
        data["sessionID"]=json!("long-reasoning");
        data["assistantMessageID"]=json!(id);
        project_opencode_sse_event(&store,"default",&json!({"type":kind,"data":data}));
    };
    send("session.reasoning.started","stream",json!({}));
    send("session.reasoning.delta","stream",json!({"delta":"streamed"}));
    send("session.reasoning.ended","stream",json!({"text":"streamed"}));
    send("reasoning.ended","final",json!({"text":"final only"}));
    send("reasoning.ended","final",json!({"text":"final only"}));
    let observed=store.inspect_snapshot(&key,|s|{
        let text=|id:&str|s.messages.iter().find(|m|m.id==id).and_then(|m|m.thought.clone());
        (s.messages.len(),text("stream"),text("final"))
    }).unwrap();
    assert_eq!(observed,(10_002,Some("streamed".into()),Some("final only".into())));
}
