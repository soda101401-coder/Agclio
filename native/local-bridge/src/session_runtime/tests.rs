//! Deterministic unit tests for SessionRuntime isolation, replay, streaming, and Codex projection.

use super::{
    driver::{BoxFuture, DriverContext, DriverError, ProviderDriver},
    drivers::codex_projection::project_codex_bridge_frame,
    store::{ReplayResult, SessionStore},
    types::{
        ApprovalItem, ProviderId, RunPhase, RunState, SessionDelta, SessionKey, SessionSnapshot,
        SessionSummary, WsServerFrame,
    },
    SessionRuntime,
};
use serde_json::{json, Value};
use std::sync::Arc;

mod store_tests;

static MOCK_DELETES: std::sync::atomic::AtomicUsize = std::sync::atomic::AtomicUsize::new(0);

struct MockDriver {
    provider: ProviderId,
    store: SessionStore,
}

impl ProviderDriver for MockDriver {
    fn id(&self) -> ProviderId {
        self.provider
    }

    fn list_sessions<'a>(
        &'a self,
        ctx: &'a DriverContext,
    ) -> BoxFuture<'a, Result<Vec<SessionSummary>, DriverError>> {
        Box::pin(async move {
            let keys = self.store.list_keys_for(&ctx.profile, Some(self.provider));
            Ok(keys
                .into_iter()
                .map(|key| SessionSummary {
                    title: key.conversation_id.clone(),
                    key,
                    cwd: None,
                    updated_at_ms: 1,
                    phase: RunPhase::Idle,
                    native_ext: Value::Null,
                    pending_approval_count: 0,
                    canonical_meta: Default::default(),
                })
                .collect())
        })
    }

    fn create_session<'a>(
        &'a self,
        ctx: &'a DriverContext,
        params: Value,
    ) -> BoxFuture<'a, Result<SessionSnapshot, DriverError>> {
        Box::pin(async move {
            let id = params["id"].as_str().unwrap_or("conv-new");
            let key = SessionKey::validated(&ctx.profile, self.provider, id)
                .map_err(DriverError::bad_request)?;
            Ok(self.store.replace_snapshot(SessionSnapshot::empty(key)))
        })
    }

    fn resume_session<'a>(
        &'a self,
        _ctx: &'a DriverContext,
        key: &'a SessionKey,
        _params: Value,
    ) -> BoxFuture<'a, Result<SessionSnapshot, DriverError>> {
        Box::pin(async move { Ok(self.store.snapshot_or_empty(key)) })
    }

    fn send_turn<'a>(
        &'a self,
        _ctx: &'a DriverContext,
        key: &'a SessionKey,
        input: Value,
        _attachments: Vec<super::types::SessionAttachment>,
        _params: Value,
        _timeout_ms: Option<u64>,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            let text = input.as_str().unwrap_or("hello");
            self.store.apply_delta(
                key,
                SessionDelta::MessageAppend {
                    message_id: "m1".to_owned(),
                    role: "assistant".to_owned(),
                    turn_id: Some("t1".to_owned()),
                    delta: format!("echo:{text}"),
                },
            );
            Ok(json!({ "turnId": "t1" }))
        })
    }

    fn cancel_turn<'a>(
        &'a self,
        _ctx: &'a DriverContext,
        key: &'a SessionKey,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            self.store.apply_delta(
                key,
                SessionDelta::RunStateChanged {
                    run_state: RunState::default(),
                },
            );
            Ok(json!({ "status": "interrupted" }))
        })
    }

    fn respond_approval<'a>(
        &'a self,
        _ctx: &'a DriverContext,
        key: &'a SessionKey,
        request_id: &'a str,
        _result: Option<Value>,
        _error: Option<Value>,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            self.store.apply_delta(
                key,
                SessionDelta::ApprovalResolved {
                    request_id: request_id.to_owned(),
                },
            );
            Ok(json!({ "resolved": request_id }))
        })
    }

    fn delete_session<'a>(
        &'a self,
        _ctx: &'a DriverContext,
        key: &'a SessionKey,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move {
            MOCK_DELETES.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
            if key.conversation_id == "native-rejected" {
                return Err(DriverError::bad_request("provider denied the fixture request"));
            }
            Ok(json!({ "fixtureNativeAccepted": true }))
        })
    }

    fn set_config<'a>(
        &'a self,
        _ctx: &'a DriverContext,
        _key: &'a SessionKey,
        patch: Value,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move { Ok(patch) })
    }
}

#[test]
fn isolates_same_conversation_id_across_profiles_and_providers() {
    let store = SessionStore::new();
    let k1 = SessionKey::validated("work", ProviderId::Codex, "same-id").unwrap();
    let k2 = SessionKey::validated("personal", ProviderId::Codex, "same-id").unwrap();
    let k3 = SessionKey::validated("work", ProviderId::Claude, "same-id").unwrap();

    let (mut rx1, _) = store.subscribe(&k1, None);
    let (mut rx2, _) = store.subscribe(&k2, None);

    store.apply_delta(
        &k1,
        SessionDelta::MessageAppend {
            message_id: "m1".to_owned(),
            role: "assistant".to_owned(),
            turn_id: None,
            delta: "work-only".to_owned(),
        },
    );
    store.apply_delta(
        &k2,
        SessionDelta::MessageAppend {
            message_id: "m1".to_owned(),
            role: "assistant".to_owned(),
            turn_id: None,
            delta: "personal-only".to_owned(),
        },
    );
    store.apply_delta(
        &k3,
        SessionDelta::MessageAppend {
            message_id: "m1".to_owned(),
            role: "assistant".to_owned(),
            turn_id: None,
            delta: "claude-only".to_owned(),
        },
    );

    let ev1 = rx1.try_recv().unwrap();
    assert_eq!(ev1.key, k1);
    assert!(rx1.try_recv().is_err(), "k1 must not receive k2 or k3 events");

    let ev2 = rx2.try_recv().unwrap();
    assert_eq!(ev2.key, k2);
    assert!(rx2.try_recv().is_err(), "k2 must not receive k1 or k3 events");

    assert_eq!(store.snapshot(&k1).unwrap().messages[0].text, "work-only");
    assert_eq!(store.snapshot(&k2).unwrap().messages[0].text, "personal-only");
    assert_eq!(store.snapshot(&k3).unwrap().messages[0].text, "claude-only");
}

#[test]
fn replays_incremental_events_on_reconnect_and_falls_back_on_gap() {
    let store = SessionStore::new();
    let key = SessionKey::validated("default", ProviderId::Codex, "c-replay").unwrap();

    for i in 1..=5 {
        store.apply_delta(
            &key,
            SessionDelta::MessageAppend {
                message_id: "m1".to_owned(),
                role: "assistant".to_owned(),
                turn_id: Some("t1".to_owned()),
                delta: format!("{i}"),
            },
        );
    }

    // Reconnecting from revision 2 should replay exactly revisions 3, 4, 5.
    let (_rx, replay) = store.subscribe(&key, Some(2));
    match replay {
        ReplayResult::Events(events) => {
            let revs: Vec<u64> = events.iter().map(|e| e.revision).collect();
            assert_eq!(revs, vec![3, 4, 5]);
        }
        ReplayResult::FullSnapshot(_) => panic!("expected incremental replay"),
    }

    // Future revision (late/stale client cursor) falls back to full snapshot.
    let (_rx, future_replay) = store.subscribe(&key, Some(999));
    match future_replay {
        ReplayResult::FullSnapshot(snap) => {
            assert_eq!(snap.revision, 5);
            assert_eq!(snap.messages[0].text, "12345");
        }
        ReplayResult::Events(_) => panic!("expected full snapshot on future cursor"),
    }
}

#[test]
fn approval_lifecycle_transitions_run_phase_deterministically() {
    let store = SessionStore::new();
    let key = SessionKey::validated("default", ProviderId::Codex, "c-approve").unwrap();

    store.apply_delta(
        &key,
        SessionDelta::RunStateChanged {
            run_state: RunState {
                phase: RunPhase::Running,
                active_turn_id: Some("t1".to_owned()),
                status_text: None,
                error: None,
            },
        },
    );
    store.apply_delta(
        &key,
        SessionDelta::ApprovalAdded {
            approval: ApprovalItem {
                request_id: "req-1".to_owned(),
                kind: "item/commandExecution/requestApproval".to_owned(),
                title: "Run shell".to_owned(),
                preview: Some("ls".to_owned()),
                options: Vec::new(),
                payload: json!({"cmd": "ls"}),
            },
        },
    );
    let snap = store.snapshot(&key).unwrap();
    assert_eq!(snap.run_state.phase, RunPhase::WaitingApproval);
    assert_eq!(snap.pending_approvals.len(), 1);

    store.apply_delta(
        &key,
        SessionDelta::ApprovalResolved {
            request_id: "req-1".to_owned(),
        },
    );
    let snap = store.snapshot(&key).unwrap();
    assert_eq!(snap.run_state.phase, RunPhase::Running);
    assert!(snap.pending_approvals.is_empty());
}

#[test]
fn projects_codex_bridge_frames_into_session_store() {
    let store = SessionStore::new();
    let key = SessionKey::validated("default", ProviderId::Codex, "thr-1").unwrap();

    project_codex_bridge_frame(
        &store,
        "default",
        &json!({
            "type": "bridge_line",
            "payload": {
                "method": "turn/started",
                "params": { "threadId": "thr-1", "turn": { "id": "turn-1" } }
            }
        }),
    );
    project_codex_bridge_frame(
        &store,
        "default",
        &json!({
            "type": "bridge_line",
            "payload": {
                "method": "item/agentMessage/delta",
                "params": { "threadId": "thr-1", "turnId": "turn-1", "itemId": "msg-1", "delta": "Hello " }
            }
        }),
    );
    project_codex_bridge_frame(
        &store,
        "default",
        &json!({
            "type": "bridge_line",
            "payload": {
                "method": "item/agentMessage/delta",
                "params": { "threadId": "thr-1", "turnId": "turn-1", "itemId": "msg-1", "delta": "Rust" }
            }
        }),
    );
    project_codex_bridge_frame(
        &store,
        "default",
        &json!({
            "type": "bridge_line",
            "payload": {
                "method": "thread/tokenUsage/updated",
                "params": {
                    "threadId": "thr-1",
                    "tokenUsage": {
                        "modelContextWindow": 200000,
                        "last": { "inputTokens": 100, "outputTokens": 50, "cachedInputTokens": 20, "totalTokens": 150 },
                        "total": { "totalTokens": 150 }
                    }
                }
            }
        }),
    );
    project_codex_bridge_frame(
        &store,
        "default",
        &json!({
            "type": "bridge_line",
            "payload": {
                "method": "turn/completed",
                "params": { "threadId": "thr-1", "turn": { "id": "turn-1", "status": "completed" } }
            }
        }),
    );

    let snap = store.snapshot(&key).unwrap();
    assert_eq!(snap.run_state.phase, RunPhase::Idle);
    assert_eq!(snap.messages.len(), 1);
    assert_eq!(snap.messages[0].text, "Hello Rust");
    assert_eq!(snap.usage.total_tokens, 150);
    assert_eq!(snap.context_state.max_tokens, 200000);
}

#[tokio::test]
async fn runtime_dispatches_driver_commands_with_profile_isolation() {
    let builder = SessionRuntime::builder();
    let driver = Arc::new(MockDriver {
        provider: ProviderId::Codex,
        store: builder.store(),
    });
    let runtime = builder.register_driver(driver).build();

    let ctx = DriverContext {
        profile: "dev".to_owned(),
        ..Default::default()
    };
    let drv = runtime.driver(ProviderId::Codex).unwrap();
    let created = drv.create_session(&ctx, json!({"id": "s1"})).await.unwrap();
    assert_eq!(created.key.profile, "dev");
    assert_eq!(created.key.conversation_id, "s1");

    drv.send_turn(&ctx, &created.key, json!("ping"), Vec::new(), json!({}), None)
        .await
        .unwrap();
    let snap = runtime.store().snapshot(&created.key).unwrap();
    assert_eq!(snap.messages[0].text, "echo:ping");
}

#[test]
fn projects_claude_opencode_and_acp_native_events() {
    use super::drivers::{
        acp::project_acp_update, claude_projection::project_claude_stream_event,
        opencode_projection::parse_opencode_messages,
    };

    let store = SessionStore::new();

    // 1. Claude stream-json projection
    let claude_key = SessionKey::validated("default", ProviderId::Claude, "cl-1").unwrap();
    project_claude_stream_event(
        &store,
        &claude_key,
        &json!({
            "type": "stream_event",
            "uuid": "u1",
            "event": { "type": "content_block_delta", "delta": { "type": "text_delta", "text": "Hi Claude" } }
        }),
    );
    project_claude_stream_event(
        &store,
        &claude_key,
        &json!({
            "type": "result",
            "is_error": false,
            "usage": { "input_tokens": 10, "output_tokens": 5, "cache_read_input_tokens": 2 }
        }),
    );
    let cl_snap = store.snapshot(&claude_key).unwrap();
    assert_eq!(cl_snap.messages[0].text, "Hi Claude");
    assert_eq!(cl_snap.usage.total_tokens, 15);
    assert_eq!(cl_snap.run_state.phase, RunPhase::Idle);

    // 2. OpenCode native message list projection
    let oc_key = SessionKey::validated("default", ProviderId::Opencode, "oc-1").unwrap();
    let oc_snap = parse_opencode_messages(
        &oc_key,
        &[json!({
            "info": { "id": "m1", "role": "assistant", "time": { "created": 123 } },
            "parts": [{ "type": "text", "text": "Direct OpenCode" }]
        })],
    );
    assert_eq!(oc_snap.messages.len(), 1);
    assert_eq!(oc_snap.messages[0].text, "Direct OpenCode");

    // 3. ACP session/update projection
    let acp_key = SessionKey::validated("default", ProviderId::Acp, "acp-1").unwrap();
    project_acp_update(
        &store,
        &acp_key,
        &json!({
            "sessionUpdate": "agent_message_chunk",
            "messageId": "a1",
            "content": { "type": "text", "text": "Native ACP" }
        }),
    );
    project_acp_update(
        &store,
        &acp_key,
        &json!({
            "sessionUpdate": "config_option_update",
            "configOptions": [{ "id": "model", "category": "model", "name": "Model", "currentValue": "gemini" }]
        }),
    );
    let acp_snap = store.snapshot(&acp_key).unwrap();
    assert_eq!(acp_snap.messages[0].text, "Native ACP");
    assert_eq!(acp_snap.config_options[0].id, "model");
}

#[test]
fn projects_agy_dsh_and_paseo_native_events_preserving_extensions() {
    use super::drivers::{
        agy::project_agy_event, dsh::project_dsh_event, paseo::project_paseo_event,
    };

    let store = SessionStore::new();

    // 1. AGY message + usage projection
    let agy_key = SessionKey::validated("default", ProviderId::Agy, "cas-1").unwrap();
    project_agy_event(
        &store,
        &agy_key,
        &json!({ "type": "message", "id": "m1", "role": "assistant", "text": "AGY direct" }),
    );
    project_agy_event(
        &store,
        &agy_key,
        &json!({ "type": "usage", "inputTokens": 40, "outputTokens": 60, "maxTokens": 1000 }),
    );
    let agy_snap = store.snapshot(&agy_key).unwrap();
    assert_eq!(agy_snap.messages[0].text, "AGY direct");
    assert_eq!(agy_snap.usage.total_tokens, 100);
    assert_eq!(agy_snap.context_state.max_tokens, 1000);

    // 2. DSH delta + suggestedActions + planMode preserved in nativeExt
    let dsh_key = SessionKey::validated("default", ProviderId::Dsh, "dsh-1").unwrap();
    project_dsh_event(
        &store,
        &dsh_key,
        &json!({ "type": "message_delta", "messageId": "dm1", "delta": "DSH live" }),
    );
    project_dsh_event(
        &store,
        &dsh_key,
        &json!({ "type": "suggested_actions", "actions": [{ "id": "run_tests", "label": "Run tests" }] }),
    );
    project_dsh_event(
        &store,
        &dsh_key,
        &json!({ "type": "plan_mode", "state": "active" }),
    );
    let dsh_snap = store.snapshot(&dsh_key).unwrap();
    assert_eq!(dsh_snap.messages[0].text, "DSH live");
    assert_eq!(dsh_snap.native_ext["suggestedActions"][0]["id"], "run_tests");
    assert_eq!(dsh_snap.native_ext["planMode"], "active");

    // 3. Paseo message + status projection
    let paseo_key = SessionKey::validated("default", ProviderId::Paseo, "ps-1").unwrap();
    project_paseo_event(
        &store,
        &paseo_key,
        &json!({ "type": "message", "id": "pm1", "role": "assistant", "text": "Paseo direct" }),
    );
    project_paseo_event(
        &store,
        &paseo_key,
        &json!({ "type": "status", "status": "running", "detail": "working" }),
    );
    let paseo_snap = store.snapshot(&paseo_key).unwrap();
    assert_eq!(paseo_snap.messages[0].text, "Paseo direct");
    assert_eq!(paseo_snap.run_state.phase, RunPhase::Running);
}

#[test]
fn projects_opencode_sse_stream_and_unified_ingest_across_all_providers() {
    let runtime = SessionRuntime::builder().build();

    let oc_key = SessionKey::validated("work", ProviderId::Opencode, "oc-live").unwrap();
    runtime.ingest_native_event(
        &oc_key,
        &json!({
            "type": "session.status",
            "properties": { "sessionID": "oc-live", "status": { "type": "busy" } }
        }),
    );
    runtime.ingest_native_event(
        &oc_key,
        &json!({
            "type": "message.part.updated",
            "properties": {
                "part": { "sessionID": "oc-live", "messageID": "m1", "type": "text" },
                "delta": "Streaming SSE"
            }
        }),
    );
    runtime.ingest_native_event(
        &oc_key,
        &json!({
            "type": "permission.updated",
            "properties": { "sessionID": "oc-live", "id": "perm-1", "type": "bash", "title": "Run bash" }
        }),
    );
    let snap = runtime.store().snapshot(&oc_key).unwrap();
    assert_eq!(snap.messages[0].text, "Streaming SSE");
    assert_eq!(snap.run_state.phase, RunPhase::WaitingApproval);
    assert_eq!(snap.pending_approvals.len(), 1);

    runtime.ingest_native_event(
        &oc_key,
        &json!({ "type": "session.idle", "properties": { "sessionID": "oc-live" } }),
    );
    assert_eq!(runtime.store().snapshot(&oc_key).unwrap().run_state.phase, RunPhase::Idle);
}

#[test]
fn projects_codex_reasoning_tools_hooks_and_goals_without_loss() {
    let store = SessionStore::new();
    let key = SessionKey::validated("default", ProviderId::Codex, "thr-full").unwrap();

    // Reasoning delta
    project_codex_bridge_frame(
        &store,
        "default",
        &json!({
            "type": "bridge_line",
            "payload": {
                "method": "item/reasoning/summaryTextDelta",
                "params": { "threadId": "thr-full", "turnId": "t1", "delta": "Checking files..." }
            }
        }),
    );
    // Command execution started + streaming output + completed
    project_codex_bridge_frame(
        &store,
        "default",
        &json!({
            "type": "bridge_line",
            "payload": {
                "method": "item/started",
                "params": {
                    "threadId": "thr-full",
                    "turnId": "t1",
                    "item": { "id": "cmd-1", "type": "commandExecution", "command": "ls -la", "status": "inProgress" }
                }
            }
        }),
    );
    project_codex_bridge_frame(
        &store,
        "default",
        &json!({
            "type": "bridge_line",
            "payload": {
                "method": "item/commandExecution/outputDelta",
                "params": { "threadId": "thr-full", "turnId": "t1", "itemId": "cmd-1", "delta": "Cargo.toml\n" }
            }
        }),
    );
    project_codex_bridge_frame(
        &store,
        "default",
        &json!({
            "type": "bridge_line",
            "payload": {
                "method": "item/completed",
                "params": {
                    "threadId": "thr-full",
                    "turnId": "t1",
                    "item": { "id": "cmd-1", "type": "commandExecution", "command": "ls -la", "status": "completed", "exitCode": 0 }
                }
            }
        }),
    );
    // Hook started then completed updates the same record by native hookId
    project_codex_bridge_frame(
        &store,
        "default",
        &json!({
            "type": "bridge_line",
            "payload": {
                "method": "hook/started",
                "params": { "threadId": "thr-full", "turnId": "t1", "hookId": "h1", "hookName": "pre-commit" }
            }
        }),
    );
    project_codex_bridge_frame(
        &store,
        "default",
        &json!({
            "type": "bridge_line",
            "payload": {
                "method": "hook/completed",
                "params": { "threadId": "thr-full", "turnId": "t1", "hookId": "h1", "hookName": "pre-commit", "status": "completed", "output": "ok" }
            }
        }),
    );
    // Goal updated preserved in nativeExt
    project_codex_bridge_frame(
        &store,
        "default",
        &json!({
            "type": "bridge_line",
            "payload": {
                "method": "thread/goal/updated",
                "params": { "threadId": "thr-full", "status": "active", "goal": "Migrate to Rust" }
            }
        }),
    );

    let snap = store.snapshot(&key).unwrap();
    let turn_msg = snap.messages.iter().find(|m| m.id == "turn:t1").unwrap();
    assert_eq!(turn_msg.thought.as_deref(), Some("Checking files..."));
    assert_eq!(turn_msg.tool_calls.len(), 2);
    assert_eq!(turn_msg.tool_calls[0].id, "cmd-1");
    assert_eq!(turn_msg.tool_calls[0].status, "SUCCESS");
    assert_eq!(turn_msg.tool_calls[0].output, "Cargo.toml\n");
    assert_eq!(turn_msg.tool_calls[0].exit_code, Some(0));
    assert_eq!(turn_msg.tool_calls[1].id, "hook:h1");
    assert_eq!(turn_msg.tool_calls[1].status, "SUCCESS");
    assert_eq!(turn_msg.tool_calls[1].output, "ok");
    assert_eq!(snap.native_ext["goal"]["goal"], "Migrate to Rust");
}

#[test]
fn projects_claude_tools_thinking_compaction_and_opencode_tools_patches() {
    let runtime = SessionRuntime::builder().build();

    // Claude: thinking_delta + assistant tool_use + user tool_result correlation + compact_boundary
    let cl_key = SessionKey::validated("default", ProviderId::Claude, "cl-rich").unwrap();
    runtime.ingest_native_event(
        &cl_key,
        &json!({
            "type": "stream_event",
            "uuid": "msg-c1",
            "event": { "type": "content_block_delta", "delta": { "type": "thinking_delta", "thinking": "Plan first" } }
        }),
    );
    runtime.ingest_native_event(
        &cl_key,
        &json!({
            "type": "assistant",
            "message": {
                "id": "msg-c1",
                "content": [
                    { "type": "thinking", "thinking": "Plan first" },
                    { "type": "tool_use", "id": "tu-1", "name": "Bash", "input": { "command": "pwd" } },
                    { "type": "text", "text": "Done" }
                ]
            }
        }),
    );
    runtime.ingest_native_event(
        &cl_key,
        &json!({
            "type": "user",
            "message": {
                "content": [
                    { "type": "tool_result", "tool_use_id": "tu-1", "content": "/workspace", "is_error": false }
                ]
            }
        }),
    );
    runtime.ingest_native_event(
        &cl_key,
        &json!({
            "type": "system",
            "uuid": "cmp-1",
            "subtype": "compact_boundary",
            "compact_metadata": { "trigger": "auto" }
        }),
    );
    let cl_snap = runtime.store().snapshot(&cl_key).unwrap();
    let cl_msg = cl_snap.messages.iter().find(|m| m.id == "msg-c1").unwrap();
    assert_eq!(cl_msg.thought.as_deref(), Some("Plan first"));
    assert_eq!(cl_msg.tool_calls[0].id, "tu-1");
    assert_eq!(cl_msg.tool_calls[0].status, "SUCCESS");
    assert_eq!(cl_msg.tool_calls[0].output, "/workspace");
    assert!(cl_snap.messages.iter().any(|m| m.id == "cmp-1" && m.role == "summary"));

    // OpenCode: reasoning + tool + patch + permission.replied
    let oc_key = SessionKey::validated("default", ProviderId::Opencode, "oc-rich").unwrap();
    runtime.ingest_native_event(
        &oc_key,
        &json!({
            "type": "message.part.updated",
            "properties": {
                "part": { "sessionID": "oc-rich", "messageID": "om1", "type": "reasoning", "text": "Analyzing..." }
            }
        }),
    );
    runtime.ingest_native_event(
        &oc_key,
        &json!({
            "type": "message.part.updated",
            "properties": {
                "part": {
                    "sessionID": "oc-rich",
                    "messageID": "om1",
                    "type": "tool",
                    "callID": "call-1",
                    "tool": "bash",
                    "state": { "status": "completed", "input": { "command": "ls" }, "output": "ok" }
                }
            }
        }),
    );
    runtime.ingest_native_event(
        &oc_key,
        &json!({
            "type": "permission.updated",
            "properties": { "sessionID": "oc-rich", "id": "p-9", "title": "Allow" }
        }),
    );
    runtime.ingest_native_event(
        &oc_key,
        &json!({
            "type": "permission.replied",
            "properties": { "sessionID": "oc-rich", "permissionID": "p-9" }
        }),
    );
    let oc_snap = runtime.store().snapshot(&oc_key).unwrap();
    let oc_msg = oc_snap.messages.iter().find(|m| m.id == "om1").unwrap();
    assert_eq!(oc_msg.thought.as_deref(), Some("Analyzing..."));
    assert_eq!(oc_msg.tool_calls[0].id, "call-1");
    assert_eq!(oc_msg.tool_calls[0].status, "SUCCESS");
    assert!(oc_snap.pending_approvals.is_empty());
}

#[test]
fn projects_acp_agy_dsh_paseo_thoughts_tools_compaction_and_commands() {
    let runtime = SessionRuntime::builder().build();

    // ACP: thought + tool_call + available_commands_update + current_mode_update
    let acp_key = SessionKey::validated("default", ProviderId::Acp, "acp-full").unwrap();
    runtime.ingest_native_event(
        &acp_key,
        &json!({ "sessionUpdate": "agent_thought_chunk", "messageId": "m1", "content": { "text": "Thinking" } }),
    );
    runtime.ingest_native_event(
        &acp_key,
        &json!({
            "sessionUpdate": "tool_call_update",
            "messageId": "m1",
            "toolCallId": "tc-1",
            "kind": "execute",
            "title": "cargo test",
            "status": "completed",
            "rawOutput": "passed"
        }),
    );
    runtime.ingest_native_event(
        &acp_key,
        &json!({
            "sessionUpdate": "available_commands_update",
            "availableCommands": [
                { "name": "review", "description": "Review diff", "input": { "hint": "file" } }
            ]
        }),
    );
    runtime.ingest_native_event(
        &acp_key,
        &json!({ "sessionUpdate": "current_mode_update", "currentModeId": "architect" }),
    );
    let acp_snap = runtime.store().snapshot(&acp_key).unwrap();
    assert_eq!(acp_snap.messages[0].thought.as_deref(), Some("Thinking"));
    assert_eq!(acp_snap.messages[0].tool_calls[0].status, "SUCCESS");
    assert_eq!(acp_snap.slash_commands.len(), 1);
    assert_eq!(acp_snap.slash_commands[0].name, "review");
    assert_eq!(acp_snap.slash_commands[0].argument_hint.as_deref(), Some("file"));
    assert_eq!(acp_snap.native_ext["currentMode"], "architect");

    // DSH: thinking_delta + tool_call + compaction
    let dsh_key = SessionKey::validated("default", ProviderId::Dsh, "dsh-full").unwrap();
    runtime.ingest_native_event(
        &dsh_key,
        &json!({ "type": "thinking_delta", "messageId": "dm1", "delta": "DeepSeek reasoning" }),
    );
    runtime.ingest_native_event(
        &dsh_key,
        &json!({ "type": "tool_call", "messageId": "dm1", "toolId": "dt1", "kind": "bash", "name": "shell", "status": "SUCCESS", "output": "ok" }),
    );
    runtime.ingest_native_event(
        &dsh_key,
        &json!({ "type": "compaction", "id": "dc1", "summary": "Compacted 50k -> 8k", "beforeTokens": 50000, "afterTokens": 8000 }),
    );
    let dsh_snap = runtime.store().snapshot(&dsh_key).unwrap();
    assert_eq!(dsh_snap.messages[0].thought.as_deref(), Some("DeepSeek reasoning"));
    assert_eq!(dsh_snap.messages[0].tool_calls[0].id, "dt1");
    assert!(dsh_snap.messages.iter().any(|m| m.id == "dc1" && m.role == "summary"));

    // Paseo: reasoning + tool_call + permission_request
    let paseo_key = SessionKey::validated("default", ProviderId::Paseo, "ps-full").unwrap();
    runtime.ingest_native_event(
        &paseo_key,
        &json!({ "type": "reasoning", "messageId": "pm1", "text": "Planning" }),
    );
    runtime.ingest_native_event(
        &paseo_key,
        &json!({ "type": "tool_call", "messageId": "pm1", "callId": "pc1", "name": "edit", "status": "SUCCESS" }),
    );
    runtime.ingest_native_event(
        &paseo_key,
        &json!({ "type": "permission_request", "requestId": "pr1", "title": "Allow write" }),
    );
    let ps_snap = runtime.store().snapshot(&paseo_key).unwrap();
    assert_eq!(ps_snap.messages[0].thought.as_deref(), Some("Planning"));
    assert_eq!(ps_snap.messages[0].tool_calls[0].id, "pc1");
    assert_eq!(ps_snap.run_state.phase, RunPhase::WaitingApproval);
}

#[test]
fn golden_wire_contract_fixtures_round_trip() {
    let dir = std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("fixtures")
        .join("session_runtime_v2");

    for frame_file in ["ws_snapshot.json", "ws_resync.json", "ws_error.json", "ws_pong.json"] {
        let raw = std::fs::read_to_string(dir.join(frame_file))
            .unwrap_or_else(|e| panic!("failed to read {frame_file}: {e}"));
        let expected: serde_json::Value = serde_json::from_str(&raw)
            .unwrap_or_else(|e| panic!("invalid JSON in {frame_file}: {e}"));
        let parsed: WsServerFrame = serde_json::from_value(expected.clone())
            .unwrap_or_else(|e| panic!("failed to deserialize WsServerFrame from {frame_file}: {e}"));
        let actual = serde_json::to_value(&parsed)
            .unwrap_or_else(|e| panic!("failed to re-serialize {frame_file}: {e}"));
        assert_eq!(actual, expected, "golden wire drift in {frame_file}");
    }

    let raw_deltas = std::fs::read_to_string(dir.join("ws_deltas.json"))
        .expect("failed to read ws_deltas.json");
    let expected_deltas: serde_json::Value =
        serde_json::from_str(&raw_deltas).expect("invalid JSON in ws_deltas.json");
    let parsed_deltas: Vec<WsServerFrame> = serde_json::from_value(expected_deltas.clone())
        .expect("failed to deserialize ws_deltas.json");
    assert_eq!(parsed_deltas.len(), 18, "expected all 18 SessionDelta variants");
    let actual_deltas =
        serde_json::to_value(&parsed_deltas).expect("failed to re-serialize ws_deltas.json");
    assert_eq!(actual_deltas, expected_deltas, "golden wire drift in ws_deltas.json");

    let raw_summary = std::fs::read_to_string(dir.join("session_summary.json"))
        .expect("failed to read session_summary.json");
    let expected_summary: serde_json::Value =
        serde_json::from_str(&raw_summary).expect("invalid JSON in session_summary.json");
    let parsed_summary: SessionSummary = serde_json::from_value(expected_summary.clone())
        .expect("failed to deserialize session_summary.json");
    let actual_summary =
        serde_json::to_value(&parsed_summary).expect("failed to re-serialize session_summary.json");
    assert_eq!(actual_summary, expected_summary, "golden wire drift in session_summary.json");
}

#[test]
fn golden_provider_capabilities_fixture_round_trips() {
    let path = std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("fixtures")
        .join("session_runtime_v2")
        .join("provider_capabilities.json");
    let raw = std::fs::read_to_string(&path).expect("failed to read provider_capabilities.json");
    let expected: serde_json::Value =
        serde_json::from_str(&raw).expect("invalid JSON in provider_capabilities.json");
    let parsed: Vec<super::types::ProviderCapabilities> =
        serde_json::from_value(expected.clone())
            .expect("failed to deserialize ProviderCapabilities");
    assert_eq!(parsed.len(), 3);
    assert_eq!(parsed[0].provider, ProviderId::Codex);
    assert_eq!(parsed[0].permission_model, "codex_sandbox_and_policy");
    assert!(parsed[0].supports_steer);
    assert_eq!(parsed[2].provider, ProviderId::Acp);
    assert!(!parsed[2].supports_compact);
    let actual = serde_json::to_value(&parsed).expect("failed to re-serialize ProviderCapabilities");
    assert_eq!(actual, expected, "golden wire drift in provider_capabilities.json");
}

#[test]
fn enrich_session_summary_surfaces_waiting_approval_and_pending_count() {
    let store = SessionStore::new();
    let key = SessionKey::validated("work", ProviderId::Codex, "thr-approve").unwrap();
    store.apply_delta(
        &key,
        SessionDelta::ApprovalAdded {
            approval: ApprovalItem {
                request_id: "req-1".to_owned(),
                kind: "command".to_owned(),
                title: "Run cargo test".to_owned(),
                preview: Some("cargo test".to_owned()),
                options: Vec::new(),
                payload: json!({}),
            },
        },
    );
    let mut summary = SessionSummary {
        key: key.clone(),
        title: "Build fix".to_owned(),
        cwd: Some("/repo".to_owned()),
        updated_at_ms: 1000,
        phase: RunPhase::Idle,
        native_ext: json!({ "source": "disk" }),
        pending_approval_count: 0,
        canonical_meta: Default::default(),
    };
    super::enrich_session_summary(&store, &mut summary);
    assert_eq!(summary.phase, RunPhase::WaitingApproval);
    assert_eq!(summary.pending_approval_count, 1);
    assert_eq!(summary.native_ext["pendingApprovalCount"], 1);
    assert_eq!(summary.native_ext["source"], "disk");

    // Once resolved while running, live Running phase is surfaced without pendingApprovalCount.
    store.apply_delta(&key, SessionDelta::ApprovalResolved { request_id: "req-1".to_owned() });
    store.apply_delta(
        &key,
        SessionDelta::RunStateChanged {
            run_state: RunState { phase: RunPhase::Running, active_turn_id: Some("t1".into()), status_text: None, error: None },
        },
    );
    let mut running_summary = SessionSummary {
        key,
        title: "Build fix".to_owned(),
        cwd: Some("/repo".to_owned()),
        updated_at_ms: 1001,
        phase: RunPhase::Idle,
        native_ext: Value::Null,
        pending_approval_count: 0,
        canonical_meta: Default::default(),
    };
    super::enrich_session_summary(&store, &mut running_summary);
    assert_eq!(running_summary.phase, RunPhase::Running);
    assert!(running_summary.native_ext.is_null());
}

#[test]
fn flush_dirty_persists_unflushed_streaming_deltas_on_shutdown() {
    let dir = std::env::temp_dir().join(format!(
        "agclio_flush_dirty_test_{}_{}",
        std::process::id(),
        super::types::now_ms()
    ));
    let _ = std::fs::remove_dir_all(&dir);
    let key = SessionKey::validated("work", ProviderId::Codex, "thr-flush").unwrap();
    {
        let store = SessionStore::with_home_dir(dir.clone());
        store.apply_delta(
            &key,
            SessionDelta::MessageAppend {
                message_id: "m-stream".to_owned(),
                role: "assistant".to_owned(),
                turn_id: None,
                delta: "partial streaming answer".to_owned(),
            },
        );
        let flushed = store.flush_dirty();
        assert_eq!(flushed, 1, "expected dirty streaming session to be flushed");
        assert_eq!(store.flush_dirty(), 0, "second flush should be a no-op");
    }
    let reopened = SessionStore::with_home_dir(dir.clone());
    let snap = reopened.snapshot(&key).expect("flushed snapshot should survive restart");
    assert_eq!(snap.messages.len(), 1);
    assert_eq!(snap.messages[0].text, "partial streaming answer");
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn session_runtime_initializes_lock_shards_and_tracks_shutdown_flag() {
    let (tx, rx) = tokio::sync::watch::channel(false);
    let rt = SessionRuntime::builder().with_shutdown(rx).build();
    let key_a = SessionKey::validated("default", ProviderId::Codex, "s-a").unwrap();
    let key_b = SessionKey::validated("default", ProviderId::Claude, "s-b").unwrap();
    assert!(rt.session_lock_shard(&key_a) < 64);
    assert!(rt.session_lock_shard(&key_b) < 64);
    assert!(!rt.is_shutting_down());
    tx.send_replace(true);
    assert!(rt.is_shutting_down());

    let default_rt = SessionRuntime::default();
    assert!(default_rt.session_lock_shard(&key_a) < 64);
    assert!(!default_rt.is_shutting_down());
}

#[test]
fn message_blocks_preserve_interleaved_order_and_bump_content_rev() {
    let store = SessionStore::new();
    let key = SessionKey::validated("work", ProviderId::Claude, "conv-blocks").unwrap();
    store.apply_delta(
        &key,
        SessionDelta::ThoughtAppend {
            message_id: "m1".to_owned(),
            turn_id: Some("t1".to_owned()),
            delta: "Plan first".to_owned(),
        },
    );
    store.apply_delta(
        &key,
        SessionDelta::ToolRecordUpsert {
            message_id: "m1".to_owned(),
            turn_id: Some("t1".to_owned()),
            tool: super::types::ToolRecord {
                id: "tool-1".to_owned(),
                kind: "bash".to_owned(),
                name: "shell".to_owned(),
                status: "running".to_owned(),
                command: Some("ls".to_owned()),
                output: String::new(),
                exit_code: None,
                meta: Value::Null,
            },
        },
    );
    store.apply_delta(
        &key,
        SessionDelta::MessageAppend {
            message_id: "m1".to_owned(),
            role: "assistant".to_owned(),
            turn_id: Some("t1".to_owned()),
            delta: "Step 1 done. ".to_owned(),
        },
    );
    store.apply_delta(
        &key,
        SessionDelta::ToolRecordUpsert {
            message_id: "m1".to_owned(),
            turn_id: Some("t1".to_owned()),
            tool: super::types::ToolRecord {
                id: "tool-2".to_owned(),
                kind: "edit".to_owned(),
                name: "apply_patch".to_owned(),
                status: "completed".to_owned(),
                command: None,
                output: "ok".to_owned(),
                exit_code: Some(0),
                meta: Value::Null,
            },
        },
    );
    store.apply_delta(
        &key,
        SessionDelta::MessageAppend {
            message_id: "m1".to_owned(),
            role: "assistant".to_owned(),
            turn_id: Some("t1".to_owned()),
            delta: "All finished.".to_owned(),
        },
    );

    let snap = store.snapshot(&key).unwrap();
    let msg = &snap.messages[0];
    assert_eq!(msg.content_rev, 5);
    assert_eq!(
        msg.blocks,
        vec![
            super::types::MessageBlock::Reasoning {
                text: "Plan first".to_owned(),
            },
            super::types::MessageBlock::ToolCall {
                tool_id: "tool-1".to_owned(),
            },
            super::types::MessageBlock::Text {
                text: "Step 1 done. ".to_owned(),
            },
            super::types::MessageBlock::ToolCall {
                tool_id: "tool-2".to_owned(),
            },
            super::types::MessageBlock::Text {
                text: "All finished.".to_owned(),
            },
        ]
    );
}

#[test]
fn canonical_meta_updated_delta_and_txn_idempotency_cache() {
    let rt = SessionRuntime::default();
    let key = SessionKey::validated("work", ProviderId::Codex, "conv-meta").unwrap();
    let meta = super::types::SessionCanonicalMeta {
        title: Some("Renamed".to_owned()),
        cwd: Some("/repo".to_owned()),
        archived: false,
        compacting: true,
        plan_mode: true,
        can_steer: true,
        queued_count: 2,
    };
    rt.store().apply_delta(
        &key,
        SessionDelta::CanonicalMetaUpdated {
            canonical_meta: meta.clone(),
        },
    );
    assert_eq!(rt.store().snapshot(&key).unwrap().canonical_meta, meta);

    assert!(rt.lookup_txn(&key, "txn-1").is_none());
    rt.record_txn(&key, "txn-1".to_owned(), json!({ "turnId": "t-99" }));
    assert_eq!(rt.lookup_txn(&key, "txn-1"), Some(json!({ "turnId": "t-99" })));
    rt.clear_txns_for_session(&key);
    assert!(rt.lookup_txn(&key, "txn-1").is_none());
}
