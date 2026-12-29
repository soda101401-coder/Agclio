use super::*;

#[test]
fn projects_auto_approval_mcp_progress_file_patch_reroute_compacted_and_config() {
    let store = SessionStore::new();
    let key = SessionKey::validated("default", ProviderId::Codex, "thr-up").unwrap();

    project_codex_bridge_frame(
        &store,
        "default",
        &json!({
            "type": "bridge_line",
            "payload": {
                "method": "item/autoApprovalReview/started",
                "params": {
                    "threadId": "thr-up", "turnId": "t1",
                    "reviewId": "rev-1", "targetItemId": "cmd-1",
                    "action": { "command": "rm -rf build" }
                }
            }
        }),
    );
    assert_eq!(
        store.snapshot(&key).unwrap().native_ext["autoApprovalReviews"]["rev-1"]["status"],
        "running"
    );
    project_codex_bridge_frame(
        &store,
        "default",
        &json!({
            "type": "bridge_line",
            "payload": {
                "method": "item/autoApprovalReview/completed",
                "params": {
                    "threadId": "thr-up", "turnId": "t1",
                    "reviewId": "rev-1", "decision": "approved"
                }
            }
        }),
    );
    assert!(store.snapshot(&key).unwrap().native_ext["autoApprovalReviews"]
        .get("rev-1")
        .is_none());

    project_codex_bridge_frame(
        &store,
        "default",
        &json!({
            "type": "bridge_line",
            "payload": {
                "method": "item/mcpToolCall/progress",
                "params": { "threadId": "thr-up", "turnId": "t1", "itemId": "mcp-1", "message": "Step 1" }
            }
        }),
    );
    project_codex_bridge_frame(
        &store,
        "default",
        &json!({
            "type": "bridge_line",
            "payload": {
                "method": "item/mcpToolCall/progress",
                "params": { "threadId": "thr-up", "turnId": "t1", "itemId": "mcp-1", "message": "Step 2" }
            }
        }),
    );
    project_codex_bridge_frame(
        &store,
        "default",
        &json!({
            "type": "bridge_line",
            "payload": {
                "method": "item/fileChange/patchUpdated",
                "params": {
                    "threadId": "thr-up", "turnId": "t1", "itemId": "fc-1",
                    "changes": [{ "path": "src/lib.rs" }],
                    "diff": "+pub fn ok() {}"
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
                "method": "thread/settings/updated",
                "params": {
                    "threadId": "thr-up",
                    "threadSettings": {
                        "model": "gpt-5-codex",
                        "effort": "high",
                        "approvalPolicy": "on-request",
                        "sandboxPolicy": { "type": "workspaceWrite" }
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
                "method": "model/rerouted",
                "params": {
                    "threadId": "thr-up", "turnId": "t1",
                    "fromModel": "gpt-5-codex", "toModel": "gpt-5-mini", "reason": "capacity"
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
                "method": "thread/compacted",
                "params": { "threadId": "thr-up", "turnId": "t1" }
            }
        }),
    );

    let snap = store.snapshot(&key).unwrap();
    let turn_msg = snap.messages.iter().find(|m| m.id == "turn:t1").unwrap();
    let mcp = turn_msg.tool_calls.iter().find(|t| t.id == "mcp-1").unwrap();
    assert_eq!(mcp.output, "Step 1\nStep 2\n");
    let fc = turn_msg.tool_calls.iter().find(|t| t.id == "fc-1").unwrap();
    assert_eq!(fc.command.as_deref(), Some("src/lib.rs"));
    assert_eq!(fc.output, "+pub fn ok() {}");
    assert_eq!(
        snap.config_options.iter().find(|c| c.id == "model").unwrap().value,
        json!("gpt-5-mini")
    );
    assert_eq!(
        snap.config_options.iter().find(|c| c.id == "effort").unwrap().value,
        json!("high")
    );
    assert!(snap.messages.iter().any(|m| m.role == "summary"));
}

#[test]
fn deduplicates_collab_and_subagent_activity_for_same_child_thread() {
    let store = SessionStore::new();
    let key = SessionKey::validated("default", ProviderId::Codex, "thr-parent").unwrap();

    project_codex_bridge_frame(
        &store,
        "default",
        &json!({
            "type": "bridge_line",
            "payload": {
                "method": "item/started",
                "params": {
                    "threadId": "thr-parent", "turnId": "t1",
                    "item": {
                        "id": "call-1", "type": "collabAgentToolCall", "tool": "spawnAgent",
                        "status": "inProgress", "receiverThreadIds": ["child-42"],
                        "prompt": "Audit auth"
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
                "method": "item/completed",
                "params": {
                    "threadId": "thr-parent", "turnId": "t1",
                    "item": {
                        "id": "act-9", "type": "subAgentActivity", "kind": "completed",
                        "agentThreadId": "child-42", "agentRole": "reviewer", "result": "All good"
                    }
                }
            }
        }),
    );

    let snap = store.snapshot(&key).unwrap();
    let turn_msg = snap.messages.iter().find(|m| m.id == "turn:t1").unwrap();
    assert_eq!(turn_msg.tool_calls.len(), 1);
    assert_eq!(turn_msg.tool_calls[0].id, "subagent:child-42");
    assert_eq!(turn_msg.tool_calls[0].kind, "subagent");
    assert_eq!(turn_msg.tool_calls[0].status, "SUCCESS");
    assert_eq!(turn_msg.tool_calls[0].output, "All good");
}

#[test]
fn projects_codex_approval_preview_and_available_decisions() {
    let approval = codex_approval(
        "req-cmd-1",
        "item/commandExecution/requestApproval",
        &json!({
            "command": "cargo test --workspace",
            "cwd": "/repo",
            "availableDecisions": ["accept", "acceptForSession", "decline", "cancel"]
        }),
    );
    assert_eq!(approval.title, "Run command");
    assert_eq!(approval.preview.as_deref(), Some("cargo test --workspace"));
    let ids: Vec<&str> = approval.options.iter().map(|o| o.id.as_str()).collect();
    assert_eq!(ids, vec!["accept", "acceptForSession", "decline", "cancel"]);
    assert_eq!(approval.options[0].kind.as_deref(), Some("allow_once"));
    assert_eq!(approval.options[1].kind.as_deref(), Some("allow_always"));
    assert_eq!(approval.options[2].kind.as_deref(), Some("reject_once"));
    assert_eq!(approval.options[3].kind.as_deref(), Some("reject_always"));
}

#[test]
fn native_compaction_started_and_terminal_events_keep_status_truthful() {
    let store = SessionStore::new();
    let key = SessionKey::validated("default", ProviderId::Codex, "thread").unwrap();
    let other = SessionKey::validated("other", ProviderId::Codex, "thread").unwrap();
    let notify = |method: &str, mut params: Value| {
        params["threadId"] = json!("thread");
        project_codex_bridge_frame(&store, "default", &json!({
            "type": "bridge_line", "payload": {"method": method, "params": params}
        }));
    };
    notify("item/started", json!({"turnId":"t","item":{"id":"compact","type":"contextCompaction"}}));
    assert_eq!(store.snapshot(&key).unwrap().native_ext["compacting"], true);
    notify("item/completed", json!({"turnId":"t","item":{"id":"compact","type":"contextCompaction"}}));
    assert_eq!(store.snapshot(&key).unwrap().native_ext["compacting"], false);

    notify("item/started", json!({"turnId":"t","item":{"id":"compact2","type":"contextCompaction"}}));
    notify("turn/completed", json!({"turn":{"id":"t","status":"failed"}}));
    assert_eq!(store.snapshot(&key).unwrap().native_ext["compacting"], false);
    assert_eq!(store.snapshot(&key).unwrap().run_state.phase, RunPhase::Error);
    assert!(store.snapshot(&other).is_none());
}

#[test]
fn only_turn_completion_settles_the_codex_reply() {
    let store = SessionStore::new();
    let key = SessionKey::validated("default", ProviderId::Codex, "thr").unwrap();
    let notify = |method: &str, mut params: Value| {
        params["threadId"] = json!("thr");
        project_codex_bridge_frame(
            &store,
            "default",
            &json!({"type":"bridge_line", "payload":{"method":method, "params":params}}),
        );
    };
    notify("turn/started", json!({"turn":{"id":"t"}}));
    notify(
        "item/started",
        json!({"turnId":"t","item":{"id":"note","type":"agentMessage","phase":"commentary"}}),
    );
    notify(
        "item/agentMessage/delta",
        json!({"turnId":"t","itemId":"note","delta":"checking"}),
    );
    let live = store.snapshot(&key).unwrap();
    assert_eq!(live.messages[0].meta["phase"], "commentary");
    assert_eq!(live.messages[0].text, "checking");
    for (id, phase) in [
        ("note", "commentary"),
        ("partial", "partial_answer"),
        ("answer", "final_answer"),
    ] {
        notify(
            "item/completed",
            json!({"turnId":"t","item":{"id":id,"type":"agentMessage","text":id,"phase":phase}}),
        );
    }
    let pending = store.snapshot(&key).unwrap();
    assert!(pending.messages.iter().all(|m| m.meta["replyFinal"] == false
        && m.meta["responseDurationMs"].is_null()));
    notify(
        "turn/completed",
        json!({"turn":{"id":"t","status":"completed","durationMs":4210,"startedAt":10,"completedAt":14}}),
    );
    let done = store.snapshot(&key).unwrap();
    let mut replies = done.messages.iter().filter(|m| m.meta["replyFinal"] == true);
    let reply = replies.next().unwrap();
    assert_eq!(reply.id, "answer");
    assert_eq!(reply.meta["responseDurationMs"], 4210);
    assert!(replies.next().is_none());
}

#[test]
fn history_settles_only_a_finished_turn_with_an_answer() {
    let key = SessionKey::validated("default", ProviderId::Codex, "thr").unwrap();
    let snapshot = build_codex_snapshot(
        &key,
        &json!({"turns":[
            {"id":"a","status":"completed","startedAt":10,"completedAt":15,"items":[
                {"type":"agentMessage","id":"first","text":"one"},
                {"type":"agentMessage","id":"second","text":"two"}
            ]},
            {"id":"b","status":"interrupted","items":[
                {"type":"agentMessage","id":"note","text":"checking","phase":"commentary"}
            ]},
            {"id":"c","status":"inProgress","items":[
                {"type":"agentMessage","id":"pending","text":"writing","phase":"final_answer"}
            ]}
        ]}),
    );
    assert_eq!(snapshot.messages.len(), 4);
    for message in &snapshot.messages {
        assert_eq!(message.meta["replyFinal"], message.id == "second");
    }
    assert_eq!(snapshot.messages[1].meta["responseDurationMs"], 5000);
}

#[test]
fn active_thread_flags_keep_native_wait_state_without_inventing_completion() {
    let store = SessionStore::new();
    let key = SessionKey::validated("default", ProviderId::Codex, "thr-flags").unwrap();
    let notify = |method: &str, data: Value| {
        let mut params = data;
        params["threadId"] = json!("thr-flags");
        project_codex_bridge_frame(&store, "default", &json!({
            "type": "bridge_line", "payload": {"method": method, "params": params}
        }));
    };
    notify("turn/started", json!({"turn":{"id":"turn-1"}}));
    notify("thread/status/changed", json!({"status":{"type":"active","activeFlags":["waitingOnUserInput"]}}));
    let s = store.snapshot(&key).unwrap();
    assert_eq!(s.run_state.phase, RunPhase::WaitingApproval);
    assert_eq!(s.run_state.status_text.as_deref(), Some("waitingOnUserInput"));
    assert_eq!(s.run_state.active_turn_id.as_deref(), Some("turn-1"));
    assert!(s.native_ext.get("teamTurnReceipt").is_none());
    notify("thread/status/changed", json!({"status":{"type":"idle"}}));
    assert_eq!(store.snapshot(&key).unwrap().run_state.phase, RunPhase::WaitingApproval);
    notify("turn/completed", json!({"turn":{"id":"turn-1","status":"completed"}}));
    notify("thread/status/changed", json!({"status":{"type":"active"}}));
    assert_eq!(store.snapshot(&key).unwrap().run_state.phase, RunPhase::Idle);
}

#[test]
fn native_effort_null_is_observed_while_omission_is_not() {
    let store = SessionStore::new();
    let key = SessionKey::validated("default", ProviderId::Codex, "effort-null").unwrap();
    let notify = |settings: Value| {
        project_codex_bridge_frame(&store, "default", &json!({"type":"bridge_line","payload":{
            "method":"thread/settings/updated","params":{"threadId":"effort-null","threadSettings":settings}
        }}));
    };
    let value = || store.snapshot(&key).unwrap().config_options.into_iter().find(|o|o.id=="effort").unwrap().value;
    notify(json!({"model":"wire","effort":"medium"}));
    notify(json!({"model":"wire-new"}));
    assert_eq!(value(), "medium");
    notify(json!({"model":"wire-new","effort":null}));
    assert_eq!(value(), Value::Null);
}

#[test]
fn codex_public_summary_live_and_history_preserve_native_part_identity() {
    let store = SessionStore::new();
    let key = SessionKey::validated("default", ProviderId::Codex, "summary").unwrap();
    let notify = |method: &str, mut params: Value| {
        params["threadId"] = json!("summary"); params["turnId"] = json!("t");
        project_codex_bridge_frame(&store, "default", &json!({"type":"bridge_line","payload":{"method":method,"params":params}}));
    };
    notify("item/reasoning/summaryPartAdded", json!({"itemId":"r","summaryIndex":0}));
    notify("item/reasoning/summaryTextDelta", json!({"itemId":"r","summaryIndex":0,"delta":"One"}));
    notify("item/reasoning/textDelta", json!({"itemId":"r","contentIndex":0,"delta":"not public summary"}));
    notify("item/reasoning/summaryTextDelta", json!({"itemId":"r","summaryIndex":1,"delta":"Two"}));
    notify("item/reasoning/summaryTextDelta", json!({"itemId":"r","summaryIndex":0,"delta":"!"}));
    let item = json!({"id":"r","type":"reasoning","summary":["One!","Two"],"content":["not public summary"]});
    notify("item/completed", json!({"item":item}));
    let history = build_codex_snapshot(&key, &json!({"turns":[{"id":"t","items":[item]}]}));
    let projection = |messages: &[SessionMessage]| messages.iter().map(|m| (m.id.clone(), m.thought.clone())).collect::<Vec<_>>();
    assert_eq!(projection(&store.snapshot(&key).unwrap().messages), projection(&history.messages));
    assert_eq!(projection(&history.messages), vec![
        ("reasoning:r:summary:0".into(),Some("One!".into())),
        ("reasoning:r:summary:1".into(),Some("Two".into())),
    ]);
}

#[test]
fn image_generation_receipt_uses_existing_workspace_delivery_without_image_payload() {
    let key = SessionKey::validated("default", ProviderId::Codex, "image").unwrap();
    let item = json!({"id":"i","type":"imageGeneration","status":"completed","revisedPrompt":"Blue square",
        "savedPath":"/project/output.png","result":"private-image-bytes"});
    let history = build_codex_snapshot(&key, &json!({"thread":{"cwd":"/project","turns":[{"id":"t","items":[item]}]}}));
    let msg = &history.messages[0];
    assert_eq!(msg.tool_calls[0].status, "SUCCESS");
    assert_eq!(msg.tool_calls[0].kind, "generate_image");
    assert_eq!(msg.meta["presentedFiles"][0]["path"], "/project/output.png");
    assert!(!serde_json::to_string(msg).unwrap().contains("private-image-bytes"));
    {
        let mut altered = item.clone();
        let path = altered["savedPath"].clone();
        altered["savedPathUri"] = json!("env://foreign/project/output.png");
        let m = image_receipt::message(&altered,Some("t"),Some("/project"),false).unwrap();
        assert!(m.meta["presentedFiles"].is_null());
        altered["savedPathUri"] = Value::Null;
        altered["savedPath"] = json!("/project/../secret.png");
        assert!(image_receipt::message(&altered,Some("t"),Some("/project"),false).unwrap().meta["presentedFiles"].is_null());
        altered["savedPath"] = path;
        altered["failure"] = json!({"type":"usageLimitExceeded","limitId":"image","resetsAt":123});
        let m = image_receipt::message(&altered,Some("t"),Some("/project"),false).unwrap();
        assert_eq!(m.tool_calls[0].status,"FAILED");
        assert!(m.meta["presentedFiles"].is_null());
    }
}

#[test]
fn image_generation_live_receipt_replaces_started_item() {
    let store = SessionStore::new();
    let key = SessionKey::validated("default", ProviderId::Codex, "image-live").unwrap();
    let mut snap = SessionSnapshot::empty(key.clone());
    snap.native_ext = json!({"cwd":"/project"});
    store.replace_snapshot(snap);
    let emit = |method: &str, item: Value| project_codex_bridge_frame(&store, "default",
        &json!({"type":"bridge_line","payload":{"method":method,"params":{"threadId":"image-live","turnId":"t","item":item}}}));
    emit("item/started", json!({"type":"imageGeneration","id":"img","status":""}));
    assert_eq!(store.snapshot(&key).unwrap().messages[0].tool_calls[0].status,"RUNNING");
    let item = json!({"type":"imageGeneration","id":"img","status":"completed","savedPath":"/project/img.png","result":"opaque"});
    emit("item/completed", item.clone()); emit("item/completed",item);
    let snapshot = store.snapshot(&key).unwrap();
    assert_eq!(snapshot.messages.len(), 1);
    assert_eq!(snapshot.messages[0].tool_calls[0].status,"SUCCESS");
    assert_eq!(snapshot.messages[0].meta["presentedFiles"][0]["path"],"/project/img.png");
}


#[test]
fn native_auth_recovery_updates_only_its_exact_active_turn() {
    let store = SessionStore::new();
    let key = SessionKey::validated("default", ProviderId::Codex, "auth-recovery").unwrap();
    let notify = |method: &str, mut params: Value| {
        params["threadId"] = json!("auth-recovery");
        project_codex_bridge_frame(&store, "default", &json!({"type":"bridge_line","payload":{"method":method,"params":params}}));
    };
    notify("turn/started", json!({"turn":{"id":"current"}}));
    notify("modelProvider/authRecoveryStarted", json!({"turnId":"old","provider":"openai"}));
    assert!(store.snapshot(&key).unwrap().run_state.status_text.is_none());
    notify("modelProvider/authRecoveryStarted", json!({"turnId":"current","provider":"openai"}));
    let state = store.snapshot(&key).unwrap().run_state;
    assert_eq!(state.phase, RunPhase::Running);
    assert_eq!(state.active_turn_id.as_deref(), Some("current"));
    assert_eq!(state.status_text.as_deref(), Some("正在恢复模型认证"));
    notify("thread/status/changed", json!({"status":{"type":"active"}}));
    assert!(store.snapshot(&key).unwrap().run_state.status_text.is_some());
    notify("modelProvider/authRecoveryCompleted", json!({"turnId":"old","provider":"openai"}));
    assert!(store.snapshot(&key).unwrap().run_state.status_text.is_some());
    notify("modelProvider/authRecoveryCompleted", json!({"turnId":"current","provider":"openai"}));
    assert!(store.snapshot(&key).unwrap().run_state.status_text.is_none());
    notify("turn/completed", json!({"turn":{"id":"current","status":"completed"}}));
    notify("modelProvider/authRecoveryStarted", json!({"turnId":"current","provider":"openai"}));
    assert!(store.snapshot(&key).unwrap().run_state.status_text.is_none());
}
