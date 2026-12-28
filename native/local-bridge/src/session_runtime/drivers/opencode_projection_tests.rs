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
    assert_eq!(snap.usage.output_tokens, 250);
    assert_eq!(snap.usage.cached_input_tokens, 300);
    assert_eq!(snap.usage.total_tokens, 1250);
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
