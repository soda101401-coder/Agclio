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
