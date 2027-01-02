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
mod typed_submission_tests;

static MOCK_DELETES: std::sync::atomic::AtomicUsize = std::sync::atomic::AtomicUsize::new(0);
static MOCK_RECEIPT_SENDS: std::sync::atomic::AtomicUsize = std::sync::atomic::AtomicUsize::new(0);
static MOCK_RECEIPT_ENTERED: tokio::sync::Notify = tokio::sync::Notify::const_new();

fn fixture_effort(value: Value) -> super::types::ConfigOption { super::types::ConfigOption { id:"effort".into(),category:"thought_level".into(),label:"Effort".into(),description:None,control_type:Some("select".into()),value,choices:vec![json!({"id":"low","value":"low","label":"Low"}),json!({"id":"high","value":"high","label":"High"})] } }

struct MockDriver {
    provider: ProviderId,
    store: SessionStore,
}

impl ProviderDriver for MockDriver {
    fn id(&self) -> ProviderId {
        self.provider
    }

    fn control_catalog<'a>(&'a self,_ctx:&'a DriverContext,key:Option<&'a SessionKey>,_cwd:Option<&'a str>)->BoxFuture<'a,Result<super::types::ProviderControlCatalog,DriverError>> {
        Box::pin(async move { let value=key.and_then(|k|self.store.snapshot(k)).and_then(|s|s.config_options.into_iter().find(|o|o.id=="effort")).map(|o|o.value).unwrap_or(json!("low")); Ok(super::types::ProviderControlCatalog{provider:self.provider,config_options:vec![fixture_effort(value)],native_ext:Value::Null,model_bound_controls:Default::default(),model_control_meta:Default::default()}) })
    }
    fn probe_auth<'a>(&'a self,ctx:&'a DriverContext)->BoxFuture<'a,Result<super::auth_catalog::ProviderAuthStatus,DriverError>> {
        Box::pin(async move { let mut status=super::auth_catalog::ProviderAuthStatus::unknown(&ctx.profile,self.provider); status.runtime_id=ctx.runtime_id.clone(); status.phase=super::auth_catalog::AuthPhase::SignedIn; status.account_label=ctx.runtime_id.clone(); Ok(status) })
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
            let mut snapshot=SessionSnapshot::empty(key);
            if let Some(id)=ctx.runtime_id.as_ref() {snapshot.native_ext=match self.provider {ProviderId::Codex=>json!({"codexOwner":{"runtimeId":id}}),ProviderId::Claude=>json!({"claudeOwner":{"runtimeId":id}}),ProviderId::Agy=>json!({"agyHub":{"runtimeId":id}}),ProviderId::Dsh=>json!({"dshOwner":{"runtimeId":id}}),ProviderId::Opencode=>json!({"openCodeRuntimeId":id}),ProviderId::Acp=>json!({"runtimeId":id,"acpProvider":"fixture-agent","cwd":"/work"})}; snapshot.config_options=vec![fixture_effort(json!("low"))];}
            Ok(self.store.replace_snapshot(snapshot))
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
            if text=="__receipt_disconnect_test" {
                MOCK_RECEIPT_SENDS.fetch_add(1,std::sync::atomic::Ordering::SeqCst);
                MOCK_RECEIPT_ENTERED.notify_one();
                // Model simulated the first native write, and has not produced
                // its admission reply by the time the HTTP future is dropped.
                std::future::pending::<()>().await;
            }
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
        key: &'a SessionKey,
        patch: Value,
    ) -> BoxFuture<'a, Result<Value, DriverError>> {
        Box::pin(async move { if patch["configId"]=="effort" { let value=patch["value"].clone(); self.store.apply_delta(key,SessionDelta::ConfigUpdated{config_options:vec![fixture_effort(value)]}); } Ok(patch) })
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
    assert_eq!(cl_snap.usage.input_tokens, 10);
    assert_eq!(cl_snap.usage.cached_input_tokens, 2);
    assert_eq!(cl_snap.usage.output_tokens, 5);
    assert_eq!(cl_snap.usage.total_tokens, 17);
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
fn projects_agy_dsh_native_events_preserving_extensions() {
    use super::drivers::{
        agy::project_agy_event, dsh::project_dsh_event,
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
                "params": { "threadId": "thr-full", "turnId": "t1", "itemId": "reason-1", "summaryIndex": 0, "delta": "Checking files..." }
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
    let reasoning = snap.messages.iter().find(|m| m.id == "reasoning:reason-1:summary:0").unwrap();
    assert_eq!(reasoning.thought.as_deref(), Some("Checking files..."));
    assert_eq!(reasoning.turn_id.as_deref(), Some("t1"));
    assert!(turn_msg.thought.is_none());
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
fn projects_acp_agy_dsh_thoughts_tools_compaction_and_commands() {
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
fn native_history_title_is_not_rewritten_by_legacy_provisional_seed() {
    let store=SessionStore::new();
    let key=SessionKey::validated("work",ProviderId::Agy,"legacy-seed").unwrap();
    store.apply_delta(&key,SessionDelta::NativeExtPatched{patch:json!({"agclioAutoTitleSeed":"截断首消息"})});
    let mut summary=SessionSummary {
        key, title:"Native AI title".into(), cwd:None, updated_at_ms:1000,
        phase:RunPhase::Idle, native_ext:json!({"titleSource":"summary"}),
        pending_approval_count:0, canonical_meta:Default::default(),
    };
    super::enrich_session_summary(&store,&mut summary);
    assert_eq!(summary.title,"Native AI title");
    summary.title="用户手工设置的名字".into();
    summary.native_ext["titleSource"]=json!("annotation");
    super::enrich_session_summary(&store,&mut summary);
    assert_eq!(summary.title,"用户手工设置的名字");
}

#[test]
fn enrich_session_summary_projects_canonical_summary_meta_for_cold_and_live_rows() {
    let store = SessionStore::new();
    // Cold codexStateSqlite row still gets summary_meta + archived without live approval state.
    let mut cold = SessionSummary {
        key: SessionKey::validated("work", ProviderId::Codex, "cold-1").unwrap(),
        title: "Cold".into(),
        cwd: None,
        updated_at_ms: 2000,
        phase: RunPhase::Idle,
        pending_approval_count: 0,
        canonical_meta: Default::default(),
        native_ext: json!({
            "historySource": "codexStateSqlite",
            "createdAtMs": 1500,
            "preview": "Saved preview",
            "pinned": true,
            "archived": true,
            "hideFromConversationList": true
        }),
    };
    super::enrich_session_summary(&store, &mut cold);
    assert!(cold.canonical_meta.archived);
    let sm = cold.canonical_meta.summary_meta.as_ref().unwrap();
    assert_eq!(sm.created_at_ms, Some(1500));
    assert_eq!(sm.preview.as_deref(), Some("Saved preview"));
    assert!(sm.pinned && sm.hide_from_conversation_list);

    // Claude parentId + OpenCode parentID both normalize to parent_conversation_id.
    let mut claude_child = SessionSummary {
        key: SessionKey::validated("work", ProviderId::Claude, "child-1").unwrap(),
        title: "Sub".into(),
        cwd: None,
        updated_at_ms: 2000,
        phase: RunPhase::Idle,
        pending_approval_count: 0,
        canonical_meta: Default::default(),
        native_ext: json!({ "parentId": "root-claude", "agentType": "explore" }),
    };
    super::enrich_session_summary(&store, &mut claude_child);
    let csm = claude_child.canonical_meta.summary_meta.as_ref().unwrap();
    assert_eq!(csm.parent_conversation_id.as_deref(), Some("root-claude"));
    assert_eq!(csm.subagent_role.as_deref(), Some("explore"));

    // AGY cloud + notFullyIdle + waitingStepCount project cleanly; live snapshot archived=false overrides stale native_ext.
    let agy_key = SessionKey::validated("work", ProviderId::Agy, "agy-1").unwrap();
    store.apply_delta(&agy_key, SessionDelta::NativeExtPatched { patch: json!({ "archived": false, "cloud": true }) });
    let mut agy_summary = SessionSummary {
        key: agy_key,
        title: "Cloud".into(),
        cwd: None,
        updated_at_ms: 2000,
        phase: RunPhase::Idle,
        pending_approval_count: 0,
        canonical_meta: Default::default(),
        native_ext: json!({ "archived": true, "cloud": true, "notFullyIdle": true, "waitingStepCount": 2 }),
    };
    super::enrich_session_summary(&store, &mut agy_summary);
    assert!(!agy_summary.canonical_meta.archived);
    assert_eq!(agy_summary.pending_approval_count, 2);
    assert_eq!(agy_summary.canonical_meta.provider_presentation.as_ref().unwrap().cloud, Some(true));
    assert!(agy_summary.canonical_meta.summary_meta.as_ref().unwrap().not_fully_idle);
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
fn in_flight_tool_upsert_coalesces_until_completion_or_flush() {
    let dir = std::env::temp_dir().join(format!(
        "agclio_inflight_tool_test_{}_{}",
        std::process::id(),
        super::types::now_ms()
    ));
    let _ = std::fs::remove_dir_all(&dir);
    let key = SessionKey::validated("work", ProviderId::Codex, "thr-tool-coalesce").unwrap();
    {
        let store = SessionStore::with_home_dir(dir.clone());
        store.apply_delta(
            &key,
            SessionDelta::ToolRecordUpsert {
                message_id: "m-tool".to_owned(),
                turn_id: Some("t1".to_owned()),
                tool: super::types::ToolRecord {
                    id: "call-1".to_owned(),
                    kind: "bash".to_owned(),
                    name: "shell".to_owned(),
                    status: "running".to_owned(),
                    command: Some("git status".to_owned()),
                    output: String::new(),
                    exit_code: None,
                    meta: Value::Null,
                },
            },
        );
        // Running update stays dirty in memory without blocking on an immediate SQLite write.
        assert_eq!(store.flush_dirty(), 1);
        assert_eq!(store.flush_dirty(), 0);

        // Terminal tool update persists immediately (no pending dirty flush left behind).
        store.apply_delta(
            &key,
            SessionDelta::ToolRecordUpsert {
                message_id: "m-tool".to_owned(),
                turn_id: Some("t1".to_owned()),
                tool: super::types::ToolRecord {
                    id: "call-1".to_owned(),
                    kind: "bash".to_owned(),
                    name: "shell".to_owned(),
                    status: "completed".to_owned(),
                    command: Some("git status".to_owned()),
                    output: "clean".to_owned(),
                    exit_code: Some(0),
                    meta: Value::Null,
                },
            },
        );
        assert_eq!(store.flush_dirty(), 0);
    }
    let reopened = SessionStore::with_home_dir(dir.clone());
    let snap = reopened.snapshot(&key).expect("completed tool snapshot should survive restart");
    assert_eq!(snap.messages.len(), 1);
    assert_eq!(snap.messages[0].tool_calls.len(), 1);
    assert_eq!(snap.messages[0].tool_calls[0].status, "completed");
    assert_eq!(snap.messages[0].tool_calls[0].exit_code, Some(0));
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
                markdown_blocks: vec![super::types::CanonicalMarkdownBlock::Paragraph {
                    text: "Step 1 done.".to_owned(),
                }],
            },
            super::types::MessageBlock::ToolCall {
                tool_id: "tool-2".to_owned(),
            },
            super::types::MessageBlock::Text {
                text: "All finished.".to_owned(),
                markdown_blocks: vec![super::types::CanonicalMarkdownBlock::Paragraph {
                    text: "All finished.".to_owned(),
                }],
            },
        ]
    );
}

#[test]
fn canonical_meta_updated_delta_and_durable_turn_receipts() {
    let rt = SessionRuntime::default();
    let key = SessionKey::validated("work", ProviderId::Codex, "conv-meta").unwrap();
    let meta = super::types::SessionCanonicalMeta {
        runtime_id: None,
        title: Some("Renamed".to_owned()),
        cwd: Some("/repo".to_owned()),
        archived: false,
        compacting: true,
        plan_mode: true,
        can_steer: true,
        queued_count: 2,
        queued_items: vec![],
        queue_details_complete: false,
        plan_projection_complete: true,
        subagent_projection_complete: true,
        ..Default::default()
    };
    rt.store().apply_delta(
        &key,
        SessionDelta::CanonicalMetaUpdated {
            canonical_meta: meta.clone(),
        },
    );
    assert_eq!(rt.store().snapshot(&key).unwrap().canonical_meta, meta);

    use super::turn_receipts::Lookup;
    let fingerprint="a".repeat(64);
    assert!(matches!(rt.turn_receipts.lookup(&key,"txn-1",&fingerprint).unwrap(),Lookup::Missing));
    rt.turn_receipts.reserve(&key,"txn-1",&fingerprint).unwrap();
    rt.turn_receipts.accept(&key,"txn-1",&fingerprint,&json!({"turnId":"t-99"})).unwrap();
    assert!(matches!(rt.turn_receipts.lookup(&key,"txn-1",&fingerprint).unwrap(),Lookup::Accepted(v) if v["turnId"]=="t-99"));
    rt.turn_receipts.clear_session(&key).unwrap();
    assert!(matches!(rt.turn_receipts.lookup(&key,"txn-1",&fingerprint).unwrap(),Lookup::Missing));
}

#[test]
fn public_transport_scope_and_host_header_must_agree() {
    use axum::http::HeaderMap;
    let mut headers = HeaderMap::new();
    let public = super::transport_context(&headers, Some("work".into()), Some("app:linux:debian".into())).unwrap();
    assert_eq!(public.profile, "work");
    assert_eq!(public.runtime_id.as_deref(), Some("app:linux:debian"));
    assert_eq!(public.instance_id, None);
    headers.insert(crate::services::storage::ENV_HEADER, "shared:work".parse().unwrap());
    headers.insert("x-agclio-instance-id", "app:linux:debian".parse().unwrap());
    assert!(super::transport_context(&headers, Some("work".into()), Some("app:linux:debian".into())).is_ok());
    assert!(super::transport_context(&headers, Some("other".into()), None).is_err());
    let distinct = super::transport_context(&headers, None, Some("app:linux:other".into())).unwrap();
    assert_eq!(distinct.runtime_id.as_deref(), Some("app:linux:other"));
    assert_eq!(distinct.instance_id.as_deref(), Some("app:linux:debian"));
    assert_eq!(super::transport_context(&headers, None, None).unwrap().profile, "work");
}

#[test]
fn server_owner_projection_is_carried_in_same_revision_and_not_guessed() {
    let store = SessionStore::new();
    let key = SessionKey::validated("work", ProviderId::Codex, "owned").unwrap();
    let event = store.apply_delta(&key, SessionDelta::NativeExtPatched { patch: json!({"codexOwner":{"runtimeId":"app:linux:debian"},"title":"x"}) });
    let snapshot = store.snapshot(&key).unwrap();
    assert_eq!(snapshot.revision, event.revision);
    assert_eq!(event.canonical_meta.as_ref(), Some(&snapshot.canonical_meta));
    assert_eq!(snapshot.canonical_meta.runtime_id.as_deref(), Some("app:linux:debian"));
    let event = store.apply_delta(&key, SessionDelta::NativeExtPatched { patch: json!({"codexOwner":null}) });
    assert_eq!(event.canonical_meta.as_ref().unwrap().runtime_id, None);
    assert_eq!(store.snapshot(&key).unwrap().canonical_meta.runtime_id, None);
    assert!(super::store::canonical_runtime_id(ProviderId::Dsh, &json!({"runtimeId":"not-owner"})).is_none());
}

#[tokio::test]
async fn shell_independent_wire_contract_all_six_providers() {
    use futures_util::{SinkExt, StreamExt};
    use tokio_tungstenite::{client_async, tungstenite::{client::IntoClientRequest, Message}};
    use std::time::Duration;
    let providers=[ProviderId::Codex,ProviderId::Claude,ProviderId::Opencode,ProviderId::Acp,ProviderId::Agy,ProviderId::Dsh];
    let mut builder=SessionRuntime::builder(); let store=builder.store();
    for provider in providers {builder=builder.register_driver(Arc::new(MockDriver{provider,store:store.clone()}));}
    let runtime=builder.build(); let file=tempfile::NamedTempFile::new().unwrap(); std::fs::write(file.path(),"123456789abc").unwrap();
    let auth=crate::auth::Auth::from_file(file.path()).unwrap();
    let app:axum::Router=runtime.routes(); let app=app.layer(axum::middleware::from_fn_with_state(auth,crate::auth::require_auth));
    let listener=tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap(); let addr=listener.local_addr().unwrap();
    let server=tokio::spawn(async move {axum::serve(listener,app).await.unwrap();});
    let http=reqwest::Client::builder().no_proxy().timeout(Duration::from_secs(5)).build().unwrap();
    let url=format!("http://{addr}"); let token="x-ag123456789abc_9qx";
    assert_eq!(http.get(format!("{url}/api/v2/providers")).send().await.unwrap().status().as_u16(),401);
    let get=|path:&str|http.get(format!("{url}{path}")).header(token,"1");
    let post=|scope:&str,body:Value|http.post(format!("{url}/api/v2/sessions/command?{scope}")).header(token,"1").json(&body);
    let capabilities:Value=get("/api/v2/providers").send().await.unwrap().error_for_status().unwrap().json().await.unwrap();
    assert_eq!(capabilities["providers"].as_array().unwrap().len(), providers.len());
    assert!(ProviderId::parse("unknown-provider").is_none());
    for provider in providers {let wire=provider.as_str(); for profile in ["work","personal"] {
        let scope=format!("profile={profile}&runtimeId=rt-{profile}");
        let body=json!({"command":"create","provider":wire,"params":{"id":"same-id"}});
        let created:Value=post(&scope,body).send().await.unwrap().error_for_status().unwrap().json().await.unwrap();
        assert_eq!(created["snapshot"]["key"]["profile"],profile);assert_eq!(created["snapshot"]["canonicalMeta"]["runtimeId"],format!("rt-{profile}"));
    }}
    let target=format!("ws://{addr}/api/v2/sessions/ws?profile=work&provider=codex&conversationId=same-id");
    let mut req=target.into_client_request().unwrap();req.headers_mut().insert(token, "1".parse().unwrap());
    let tcp=tokio::net::TcpStream::connect(addr).await.unwrap(); let (mut ws,_)=client_async(req,tcp).await.unwrap();
    for (index,provider) in providers.into_iter().enumerate(){let wire=provider.as_str();
        if index>0 {ws.send(Message::Text(json!({"type":"switch","profile":"work","provider":wire,"conversationId":"same-id"}).to_string().into())).await.unwrap();}
        let initial=tokio::time::timeout(Duration::from_secs(5),ws.next()).await.unwrap().unwrap().unwrap(); let initial:Value=serde_json::from_str(initial.to_text().unwrap()).unwrap(); assert_eq!(initial["type"],"snapshot");assert_eq!(initial["snapshot"]["key"]["provider"],wire);
        let path=format!("/api/v2/providers/controls?profile=work&runtimeId=rt-work&provider={wire}&conversationId=same-id&cwd=%2Fwork");
        // The driver's fixture always returns a nonempty native catalog. An
        // empty cache-only reply therefore proves that a MISS did not call it.
        let draft_path = format!("/api/v2/providers/controls?profile=work&runtimeId=rt-work&provider={wire}&cwd=%2Fwork");
        let passive = format!("{draft_path}&cacheOnly=true&wake=true");
        let miss:Value=get(&passive).send().await.unwrap().error_for_status().unwrap().json().await.unwrap();
        assert_eq!(miss["source"],"atRestMiss");
        assert_eq!(miss["catalog"]["configOptions"],json!([]));
        // Existing sessions have an observed value even before their provider
        // directory has ever been opened. Probe cacheOnly with wake=true to
        // ensure this is served by persistence, never the driver's native read.
        let cold:Value=get(&format!("{path}&cacheOnly=true&wake=true")).send().await.unwrap().error_for_status().unwrap().json().await.unwrap();
        assert_eq!(cold["source"],"sessionCached");
        assert_eq!(cold["catalog"]["configOptions"][0]["value"],"low");
        assert_eq!(cold["snapshotValues"]["effort"],"low");
        let catalog:Value=get(&path).send().await.unwrap().error_for_status().unwrap().json().await.unwrap(); assert_eq!(catalog["source"],if provider==ProviderId::Acp{"sessionCached"}else{"native"});assert_eq!(catalog["catalog"]["configOptions"][0]["choices"][1]["value"],"high");
        let still_miss:Value=get(&passive).send().await.unwrap().error_for_status().unwrap().json().await.unwrap();
        assert_eq!(still_miss["source"],"atRestMiss", "a live session cannot seed draft permissions or selected model");
        if provider==ProviderId::Acp {
            // ACP catalogs come from a genuinely negotiated session; a generic
            // provider-only read must not populate an agent/account-less cache.
            let generic:Value=get(&draft_path).send().await.unwrap().error_for_status().unwrap().json().await.unwrap();
            assert_eq!(generic["source"],"atRestMiss");
            let native_key=SessionKey::validated("work",provider,"native-preview").unwrap();
            let draft_key=SessionKey::validated("work",provider,"draft-preview").unwrap();
            let mut native=SessionSnapshot::empty(native_key);
            native.native_ext=json!({"runtimeId":"rt-work","acpProvider":"fixture-agent","cwd":"/work","executionId":"exec-preview",
                "acpDraftLifecycle":{"draftId":"draft-preview","state":"prepared"}});
            native.config_options=vec![fixture_effort(json!("low"))];
            store.replace_snapshot(native);
            let mut draft=SessionSnapshot::empty(draft_key);
            draft.native_ext=json!({"acpNativeDraftAlias":{"nativeId":"native-preview","runtimeId":"rt-work",
                "providerId":"fixture-agent","cwd":"/work","executionId":"exec-preview"}});
            store.replace_snapshot(draft);
            let draft_path=format!("{draft_path}&conversationId=draft-preview&acpProviderId=fixture-agent&cacheOnly=true");
            let hit:Value=get(&draft_path).send().await.unwrap().error_for_status().unwrap().json().await.unwrap();
            assert_eq!(hit["source"],"atRestCached");
            assert_eq!(hit["catalog"]["configOptions"][0]["id"],"effort");
            for wrong in [draft_path.replace("fixture-agent","another-agent"),draft_path.replace("%2Fwork","%2Felsewhere"),draft_path.replace("&acpProviderId=fixture-agent",""),draft_path.replace("profile=work","profile=personal")] {
                let miss:Value=get(&wrong).send().await.unwrap().error_for_status().unwrap().json().await.unwrap();
                assert_eq!(miss["source"],"atRestMiss");
                assert_eq!(miss["catalog"]["configOptions"],json!([]));
            }
        }else{
            get(&draft_path).send().await.unwrap().error_for_status().unwrap();
            let other_cwd = format!("/api/v2/providers/controls?profile=work&runtimeId=rt-work&provider={wire}&cwd=%2Felsewhere&cacheOnly=true");
            let other_cwd:Value=get(&other_cwd).send().await.unwrap().error_for_status().unwrap().json().await.unwrap();
            assert_eq!(other_cwd["source"], "atRestMiss");
            let hit:Value=get(&passive).send().await.unwrap().error_for_status().unwrap().json().await.unwrap();
            assert_eq!(hit["source"],"atRestCached");
            assert_eq!(hit["catalog"]["configOptions"][0]["id"],"effort");
        }
        for (other_profile, other_runtime) in [("personal","rt-work"),("work","rt-personal")] {
            let other=format!("/api/v2/providers/controls?profile={other_profile}&runtimeId={other_runtime}&provider={wire}&cwd=%2Fwork&cacheOnly=true");
            let miss:Value=get(&other).send().await.unwrap().error_for_status().unwrap().json().await.unwrap();
            assert_eq!(miss["source"],"atRestMiss");
            assert_eq!(miss["catalog"]["configOptions"],json!([]));
        }
        let scope="profile=work&runtimeId=rt-work";
        let keyed=|cmd:&str,extra:Value|{let mut body=json!({"command":cmd,"provider":wire,"conversationId":"same-id"});body.as_object_mut().unwrap().extend(extra.as_object().unwrap().clone());body};
        let cfg=keyed("setConfig",json!({"patch":{"configId":"effort","value":"high"}}));post(scope,cfg).send().await.unwrap().error_for_status().unwrap();
        let updated:Value=get(&path).send().await.unwrap().error_for_status().unwrap().json().await.unwrap();assert_eq!(updated["catalog"]["configOptions"][0]["value"],"high");
        post(scope,keyed("resume",json!({}))).send().await.unwrap().error_for_status().unwrap();
        let send=keyed("send",json!({"input":wire,"clientTxnId":"same-txn"}));post(scope,send.clone()).send().await.unwrap().error_for_status().unwrap();
        let retry:Value=post(scope,send.clone()).send().await.unwrap().error_for_status().unwrap().json().await.unwrap();assert_eq!(retry["deduplicated"],true);
        let mut changed=send.clone();changed["input"]=json!("different prompt");
        let rejected=post(scope,changed).send().await.unwrap();assert_eq!(rejected.status(),reqwest::StatusCode::CONFLICT);
        let wrong=post("profile=work&runtimeId=rt-personal",send).send().await.unwrap();assert_eq!(wrong.status().as_u16(),409);
        let work=SessionKey::validated("work",provider,"same-id").unwrap();
        store.apply_delta(&work,SessionDelta::ApprovalAdded{approval:ApprovalItem{request_id:"approve-1".into(),kind:"fixture".into(),title:"test".into(),preview:None,options:vec![],payload:Value::Null}});
        post(scope,keyed("approve",json!({"requestId":"approve-1","result":{"allow":true}}))).send().await.unwrap().error_for_status().unwrap();
        post(scope,keyed("cancel",json!({}))).send().await.unwrap().error_for_status().unwrap();
        let mut seen=std::collections::HashSet::new();let mut saw_text=false;
        tokio::time::timeout(Duration::from_secs(5),async {loop{let msg=ws.next().await.unwrap().unwrap();let frame:Value=serde_json::from_str(msg.to_text().unwrap()).unwrap();assert_eq!(frame["type"],"delta");assert_eq!(frame["event"]["key"]["provider"],wire);assert_eq!(frame["event"]["key"]["profile"],"work"); let delta=&frame["event"]["delta"];if delta["kind"]=="messageAppend"{saw_text=delta["delta"]==format!("echo:{wire}");}let kind=delta["kind"].as_str().unwrap().to_owned();seen.insert(kind.clone());if kind=="runStateChanged"{break;}}}).await.unwrap();
        assert!(saw_text);assert!(seen.contains("configUpdated"));assert!(seen.contains("approvalAdded"));assert!(seen.contains("approvalResolved"));
        let snapshot:Value=get(&format!("/api/v2/sessions/snapshot?profile=work&provider={wire}&conversationId=same-id")).send().await.unwrap().error_for_status().unwrap().json().await.unwrap();assert_eq!(snapshot["snapshot"]["messages"][0]["text"],format!("echo:{wire}"));
        let other:Value=get(&format!("/api/v2/sessions/snapshot?profile=personal&provider={wire}&conversationId=same-id")).send().await.unwrap().error_for_status().unwrap().json().await.unwrap();assert_eq!(other["snapshot"]["messages"].as_array().unwrap().len(),0);
        for id in ["rt-work","rt-personal"] {let p=format!("{url}/api/v2/auth/status?profile=work&runtimeId={id}");let result:Value=http.post(&p).header(token,"1").json(&json!({"provider":wire,"probeOnly":true})).send().await.unwrap().error_for_status().unwrap().json().await.unwrap();assert_eq!(result["status"]["runtimeId"],id);}
        for id in ["rt-work","rt-personal"] {let account:Value=get(&format!("/api/v2/auth/status?profile=work&provider={wire}&runtimeId={id}")).send().await.unwrap().error_for_status().unwrap().json().await.unwrap();assert_eq!(account["status"]["accountLabel"],id);}
    }
    let _=ws.close(None).await;server.abort();
}

#[tokio::test]
async fn resource_index_http_uses_native_receipts_and_scopes(){
    let home=tempfile::tempdir().unwrap();let builder=SessionRuntime::builder_with_home(home.path().to_owned());let store=builder.store();
    let runtime=builder.register_driver(Arc::new(MockDriver{provider:ProviderId::Codex,store:store.clone()})).register_driver(Arc::new(MockDriver{provider:ProviderId::Claude,store})).build();
    let token_file=tempfile::NamedTempFile::new().unwrap();std::fs::write(token_file.path(),"123456789abc").unwrap();let auth=crate::auth::Auth::from_file(token_file.path()).unwrap();
    let app:axum::Router=runtime.routes();let app=app.layer(axum::middleware::from_fn_with_state(auth,crate::auth::require_auth));
    let listener=tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();let url=format!("http://{}",listener.local_addr().unwrap());let server=tokio::spawn(async move{axum::serve(listener,app).await.unwrap();});
    let http=reqwest::Client::builder().no_proxy().timeout(std::time::Duration::from_secs(5)).build().unwrap();let token="x-ag123456789abc_9qx";
    assert_eq!(http.get(format!("{url}/api/v2/resources?provider=codex&conversationId=same")).send().await.unwrap().status().as_u16(),401);
    for (profile,provider,path) in [("work","codex","/tmp/a"),("work","claude","/tmp/b"),("personal","codex","/tmp/c")]{
        let endpoint=format!("{url}/api/v2/sessions/command?profile={profile}");
        http.post(&endpoint).header(token,"1").json(&json!({"command":"create","provider":provider,"params":{"id":"same"}})).send().await.unwrap().error_for_status().unwrap();
        let body=json!({"command":"send","provider":provider,"conversationId":"same","input":"hello","attachments":[{"id":"file-1","path":path,"reference":true}],"clientTxnId":"txn"});
        let sent:Value=http.post(&endpoint).header(token,"1").json(&body).send().await.unwrap().error_for_status().unwrap().json().await.unwrap();assert_eq!(sent["resourcesPending"],false);
        let again:Value=http.post(&endpoint).header(token,"1").json(&body).send().await.unwrap().error_for_status().unwrap().json().await.unwrap();assert_eq!(again["deduplicated"],true);
        let result:Value=http.get(format!("{url}/api/v2/resources?profile={profile}&provider={provider}&conversationId=same")).header(token,"1").send().await.unwrap().error_for_status().unwrap().json().await.unwrap();assert_eq!(result["references"],json!([format!("external:{path}"),"native-id:file-1"]));
    }
    http.post(format!("{url}/api/v2/sessions/command?profile=work")).header(token,"1").json(&json!({"command":"delete","provider":"codex","conversationId":"same"})).send().await.unwrap().error_for_status().unwrap();
    for (profile,provider,expected) in [("work","codex",json!([])),("work","claude",json!(["external:/tmp/b","native-id:file-1"])),("personal","codex",json!(["external:/tmp/c","native-id:file-1"]))]{let result:Value=http.get(format!("{url}/api/v2/resources?profile={profile}&provider={provider}&conversationId=same")).header(token,"1").send().await.unwrap().error_for_status().unwrap().json().await.unwrap();assert_eq!(result["references"],expected);}
    server.abort();
}

#[tokio::test]
async fn lifecycle_host_idle_is_authenticated_fresh_and_native_work_protected(){
 let home=tempfile::tempdir().unwrap();let builder=super::SessionRuntime::builder_with_home(home.path().to_path_buf());let broker=super::host_requests::HostRequests::new("a".repeat(64)).unwrap();let runtime=builder.with_host_requests(broker.clone()).build();
 let app:axum::Router<()>=runtime.routes();let listener=tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();let base=format!("http://{}",listener.local_addr().unwrap());let server=tokio::spawn(async move{axum::serve(listener,app).await.unwrap()});let http=reqwest::Client::builder().no_proxy().build().unwrap();
 let activity=json!({"profile":"default","foreground":false,"pressure":false,"backgroundAgeMs":0,"externalWork":false});let read=||http.get(format!("{base}/api/v2/runtime/lifecycle"));
 assert_eq!(read().send().await.unwrap().json::<Value>().await.unwrap()["hostIdle"]["canRelease"],false);
 let path=format!("{base}/api/local/session-host/activity");assert_eq!(http.post(&path).json(&activity).send().await.unwrap().status().as_u16(),403);
 assert!(http.post(&path).header("x-agclio-host-control","a".repeat(64)).json(&activity).send().await.unwrap().status().is_success());assert_eq!(read().send().await.unwrap().json::<Value>().await.unwrap()["hostIdle"]["canRelease"],true);
 let lease=runtime.command_lease().unwrap();assert_eq!(read().send().await.unwrap().json::<Value>().await.unwrap()["hostIdle"]["canRelease"],false);drop(lease);
 let lease=broker.work_admission().acquire().unwrap(); assert!(runtime.independent_host_work()); assert_eq!(read().send().await.unwrap().json::<Value>().await.unwrap()["hostIdle"]["canRelease"],false); drop(lease);
 let key=SessionKey::validated("default",ProviderId::Codex,"fixture-native-turn").unwrap();let mut snap=SessionSnapshot::empty(key.clone());snap.run_state.phase=RunPhase::Running;runtime.store().replace_snapshot(snap);assert_eq!(read().send().await.unwrap().json::<Value>().await.unwrap()["hostIdle"]["canRelease"],false);let mut snap=runtime.store().snapshot(&key).unwrap();snap.run_state.phase=RunPhase::Idle;runtime.store().replace_snapshot(snap);
 let mut auth=super::auth_catalog::ProviderAuthStatus::unknown("default",ProviderId::Codex);auth.phase=super::auth_catalog::AuthPhase::SigningIn;runtime.auth.upsert(auth.clone());assert_eq!(read().send().await.unwrap().json::<Value>().await.unwrap()["hostIdle"]["canRelease"],false);auth.phase=super::auth_catalog::AuthPhase::SignedOut;runtime.auth.upsert(auth);
 let policy=http.post(format!("{base}/api/v2/runtime/lifecycle")).json(&json!({"strategy":"memory"})).send().await.unwrap().json::<Value>().await.unwrap();assert_eq!(policy["lifecycle"]["strategy"],"memory");let ignored=http.post(format!("{base}/api/v2/runtime/lifecycle")).json(&json!({"importLegacyStrategy":"fast"})).send().await.unwrap().json::<Value>().await.unwrap();assert_eq!(ignored["lifecycle"]["strategy"],"memory");server.abort();let _=server.await;
 let restarted=super::SessionRuntime::builder_with_home(home.path().to_path_buf()).build();assert_eq!(restarted.lifecycle_handle().read().unwrap().strategy,Some(super::residency::Strategy::Memory));
}

#[tokio::test]
async fn native_send_disconnect_and_bridge_restart_cannot_repeat_same_transaction() {
    use axum::{extract::{State,Query},http::{HeaderMap,StatusCode},Json};
    use std::sync::atomic::Ordering;
    use super::{dispatch_command,CommandQuery,types::SessionCommand};
    use std::time::Duration;

    let home=tempfile::tempdir().unwrap();
    let make_runtime=||{
        let b=SessionRuntime::builder_with_home(home.path().to_owned());
        let store=b.store();
        b.register_driver(Arc::new(MockDriver{provider:ProviderId::Codex,store})).build()
    };
    let command=||serde_json::from_value::<SessionCommand>(json!({
        "command":"send","provider":"codex","conversationId":"uncertain",
        "clientTxnId":"stable-client-id","input":"__receipt_disconnect_test"
    })).unwrap();
    let query=||Query(CommandQuery{profile:Some("work".into()),runtime_id:Some("rt-work".into())});
    MOCK_RECEIPT_SENDS.store(0,Ordering::SeqCst);
    let runtime=make_runtime();
    let first=tokio::spawn(dispatch_command(State(runtime.clone()),HeaderMap::new(),query(),Json(command())));
    tokio::time::timeout(Duration::from_secs(3),MOCK_RECEIPT_ENTERED.notified()).await.unwrap();
    first.abort();
    assert!(first.await.unwrap_err().is_cancelled());
    drop(runtime);
    let recovered=make_runtime();
    let retry=tokio::time::timeout(Duration::from_secs(3),dispatch_command(
        State(recovered),HeaderMap::new(),query(),Json(command()))).await.unwrap();
    assert_eq!(retry.status(),StatusCode::CONFLICT);
    let bytes=axum::body::to_bytes(retry.into_body(),10240).await.unwrap();
    let body:Value=serde_json::from_slice(&bytes).unwrap();
    assert!(body.get("outcome").is_none(),"must not report native send not dispatched");
    assert_eq!(MOCK_RECEIPT_SENDS.load(Ordering::SeqCst),1);
}

#[tokio::test]
async fn native_message_preview_serves_only_the_exact_authenticated_scope() {
    let home=tempfile::tempdir().unwrap();
    let runtime=SessionRuntime::builder_with_home(home.path().into()).build();
    let key=SessionKey::validated("work",ProviderId::Claude,"same").unwrap();
    runtime.ingest_native_event(&key,&json!({"type":"user","uuid":"u","message":{"content":[{"type":"image","source":{"type":"base64","media_type":"image/png","data":"YQ=="}}]}}));
    runtime.ingest_native_event(&key,&json!({"type":"assistant","message":{"id":"a","content":[{"type":"document","title":"demo.txt","source":{"type":"base64","media_type":"text/plain","data":"Yg=="}}]}}));
    let snap=runtime.store().snapshot(&key).unwrap();
    let u=snap.messages[0].meta["attachments"][0]["resourceId"].as_str().unwrap().to_owned();
    let a=snap.messages[1].meta["attachments"][0]["resourceId"].as_str().unwrap().to_owned();
    assert!(!snap.messages[0].meta.to_string().contains("YQ=="));
    let token_file=tempfile::NamedTempFile::new().unwrap();std::fs::write(token_file.path(),"123456789abc").unwrap();
    let auth=crate::auth::Auth::from_file(token_file.path()).unwrap();
    let app:axum::Router=runtime.routes();
    let app=app.layer(axum::middleware::from_fn_with_state(auth,crate::auth::require_auth));
    let listener=tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();let url=format!("http://{}",listener.local_addr().unwrap());
    let server=tokio::spawn(async move{axum::serve(listener,app).await.unwrap();});
    let http=reqwest::Client::builder().no_proxy().timeout(std::time::Duration::from_secs(5)).build().unwrap();
    let get=|profile:&str,provider:&str,conversation:&str,message:&str,resource:&str|http.get(format!("{url}/api/v2/resources/content?profile={profile}&provider={provider}&conversationId={conversation}&messageId={message}&resourceId={resource}"));
    let token="x-ag123456789abc_9qx";
    assert_eq!(get("work","claude","same","u",&u).send().await.unwrap().status().as_u16(),401);
    for (message,id,bytes) in [("u",&u,"a"),("a",&a,"b")]{
        let response=get("work","claude","same",message,id).header(token,"1").send().await.unwrap().error_for_status().unwrap();
        assert_eq!(response.headers()[reqwest::header::CACHE_CONTROL],"no-store");
        assert_eq!(response.text().await.unwrap(),bytes);
    }
    for (profile,provider,conversation,message) in [("personal","claude","same","u"),("work","codex","same","u"),("work","claude","other","u"),("work","claude","same","a")]{
        assert_eq!(get(profile,provider,conversation,message,&u).header(token,"1").send().await.unwrap().status().as_u16(),404);
    }
    let range=get("work","claude","same","u",&u).header(token,"1").header(reqwest::header::RANGE,"bytes=0-0").send().await.unwrap();
    assert_eq!(range.status().as_u16(),206);
    assert_eq!(range.text().await.unwrap(),"a");
    server.abort();
}

#[tokio::test]
async fn composer_http_dispatch_keeps_session_owned_slash_and_expands_on_other_profile() {
    let dir=tempfile::tempdir().unwrap();
    let prompts=crate::services::prompt_pipeline::PromptPipelineService::new(dir.path().to_owned());
    for profile in ["work","other"] {
        prompts.mutate_slash(profile,crate::services::prompt_pipeline::SlashMutationRequest::Direct(
            crate::services::prompt_pipeline::SlashCommandEntry{
                name:"review".into(),description:"Custom".into(),template:"Review: $ARGUMENTS".into(),
                builtin:false,provider_scope:None,plugin_id:String::new(),skill:String::new(),
            },
        )).await.unwrap();
    }
    let builder=SessionRuntime::builder_with_home(dir.path().to_owned());
    let store=builder.store();
    let runtime=builder.register_driver(Arc::new(MockDriver{provider:ProviderId::Acp,store:store.clone()})).build();
    let work=SessionKey::validated("work",ProviderId::Acp,"same").unwrap();
    let other=SessionKey::validated("other",ProviderId::Acp,"same").unwrap();
    store.apply_delta(&work,SessionDelta::SlashCommandsUpdated{slash_commands:vec![super::types::SlashCommand{
        name:"review".into(),description:"Owned".into(),argument_hint:None,source:None,
    }]});
    let app:axum::Router=runtime.routes();
    let listener=tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let base=format!("http://{}",listener.local_addr().unwrap());
    let server=tokio::spawn(async move{axum::serve(listener,app).await.unwrap()});
    let http=reqwest::Client::builder().no_proxy().build().unwrap();
    let raw="  /review  keep exact args  ";
    for profile in ["work","other"] {
        http.post(format!("{base}/api/v2/sessions/command?profile={profile}")).json(&json!({
            "command":"send","provider":"acp","conversationId":"same","input":raw,
            "params":{"agclioComposer":{"firstTurn":false}},
        })).send().await.unwrap().error_for_status().unwrap();
    }
    assert_eq!(store.snapshot(&work).unwrap().messages[0].text,format!("echo:{raw}"));
    assert!(store.snapshot(&other).unwrap().messages[0].text.contains("<antigem-expansion command="));
    server.abort();
}

#[tokio::test]
async fn outbox_receipt_query_never_dispatches_and_preserves_scope_after_restart() {
    use axum::{extract::{State,Query},http::{HeaderMap,StatusCode},Json};
    use super::{turn_submission::read_send_receipt,CommandQuery,types::SessionCommand,turn_receipts};
    let home=tempfile::tempdir().unwrap();
    let make=||SessionRuntime::builder_with_home(home.path().to_owned()).build();
    let key=SessionKey::validated("work",ProviderId::Codex,"offline-thread").unwrap();
    let body=|text:&str|serde_json::from_value::<SessionCommand>(json!({"command":"send","provider":"codex","conversationId":"offline-thread","clientTxnId":"offline-intent","input":text})).unwrap();
    async fn read(runtime:SessionRuntime,profile:&str,runtime_id:&str,cmd:SessionCommand)->(StatusCode,Value){
        let response=read_send_receipt(State(runtime),HeaderMap::new(),Query(CommandQuery{profile:Some(profile.into()),runtime_id:Some(runtime_id.into())}),Json(cmd)).await;
        let status=response.status();
        let value=serde_json::from_slice(&axum::body::to_bytes(response.into_body(),16384).await.unwrap()).unwrap();
        (status,value)
    }
    let runtime=make();
    let ctx=DriverContext::default();
    let fp=turn_receipts::fingerprint(&key,Some("runtime-a"),&ctx,&json!("original"),&[],&Value::Null,None).unwrap();
    let (_,missing)=read(runtime.clone(),"work","runtime-a",body("original")).await;
    assert_eq!(missing["receiptStatus"],"missing");
    runtime.turn_receipts.reserve(&key,"offline-intent",&fp).unwrap();
    let (_,reserved)=read(runtime.clone(),"work","runtime-a",body("original")).await;
    assert_eq!(reserved["receiptStatus"],"unconfirmed");
    assert!(runtime.turn_receipts.reserve(&key,"offline-intent",&fp).is_err());
    assert_eq!(read(runtime.clone(),"work","runtime-a",body("different")).await.0,StatusCode::CONFLICT);
    assert_eq!(read(runtime.clone(),"work","runtime-b",body("original")).await.0,StatusCode::CONFLICT);
    assert_eq!(read(runtime.clone(),"other","runtime-a",body("original")).await.1["receiptStatus"],"missing");
    runtime.turn_receipts.accept(&key,"offline-intent",&fp,&json!({"turnId":"native-turn"})).unwrap();
    drop(runtime);
    let restored=make();
    let (_,accepted)=read(restored.clone(),"work","runtime-a",body("original")).await;
    assert_eq!(accepted["receiptStatus"],"accepted");
    assert_eq!(accepted["result"]["turnId"],"native-turn");
    restored.turn_receipts.clear_session(&key).unwrap();
    assert_eq!(read(restored,"work","runtime-a",body("original")).await.1["receiptStatus"],"missing");
}

#[tokio::test]
async fn outbox_resource_confirmation_requires_original_runtime() {
    use axum::{extract::{State,Query},http::{HeaderMap,StatusCode}};
    use super::{get_resources,SnapshotQuery};
    let home=tempfile::tempdir().unwrap();
    let runtime=SessionRuntime::builder_with_home(home.path().to_owned()).build();
    let key=SessionKey::validated("work",ProviderId::Codex,"resource-thread").unwrap();
    let mut snap=SessionSnapshot::empty(key);
    snap.native_ext=json!({"codexOwner":{"runtimeId":"runtime-a"}});
    runtime.store().replace_snapshot(snap);
    let query=|id:&str|Query(SnapshotQuery{profile:Some("work".into()),provider:"codex".into(),
        conversation_id:"resource-thread".into(),runtime_id:Some(id.into())});
    assert_eq!(get_resources(State(runtime.clone()),HeaderMap::new(),query("runtime-b")).await.status(),StatusCode::CONFLICT);
    assert_eq!(get_resources(State(runtime),HeaderMap::new(),query("runtime-a")).await.status(),StatusCode::OK);
}

#[tokio::test]
async fn native_history_list_returns_the_same_partial_catalog_projection_and_exact_tombstone(){
    use axum::{body::to_bytes,extract::{Query,State},http::HeaderMap};
    let home=tempfile::tempdir().unwrap();
    let builder=SessionRuntime::builder_with_home(home.path().to_owned());
    let store=builder.store();
    let runtime=builder.register_driver(Arc::new(MockDriver{provider:ProviderId::Codex,store})).build();
    for (profile,provider,id) in [
        ("default",ProviderId::Codex,"visible"),
        ("default",ProviderId::Codex,"removed"),
        ("default",ProviderId::Claude,"visible"),
        ("other",ProviderId::Codex,"foreign"),
    ]{
        crate::services::unified_history::sync_thread_snapshot(home.path(),profile,provider,id.into(),id.into(),provider.as_str().into(),"/native".into(),200,vec![],false).unwrap();
    }
    crate::services::conversation_catalog::sync_mutate_row(home.path(),"default",ProviderId::Codex,"removed".into(),crate::services::conversation_catalog::ConversationMutation::Delete).unwrap();
    // Native driver's real list is legitimately empty: no live in-memory
    // sessions. Rust's shared directory still returns the durable projection.
    let query:super::ListQuery=serde_json::from_value(json!({"profile":"default","provider":"codex"})).unwrap();
    let response=super::list_sessions(State(runtime),HeaderMap::new(),Query(query)).await;
    assert_eq!(response.status(),axum::http::StatusCode::OK);
    let raw=to_bytes(response.into_body(),1024*1024).await.unwrap();
    let body:Value=serde_json::from_slice(&raw).unwrap();
    let rows=body["sessions"].as_array().unwrap();
    assert_eq!(rows.len(),1);
    assert_eq!(rows[0]["key"]["conversationId"],"visible");
    assert_eq!(rows[0]["key"]["provider"],"codex");
    assert_eq!(rows[0]["phase"],"idle");
    assert_eq!(rows[0]["nativeExt"]["historySource"],"appCatalogProjection");
    assert_eq!(rows[0]["nativeExt"]["updatedAtMs"],200);
}
