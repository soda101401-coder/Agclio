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
fn interleaved_codex_tools_share_the_live_turn_message_when_history_reloads() {
    let store = SessionStore::new();
    let key = SessionKey::validated("default", ProviderId::Codex, "thr-interleaved").unwrap();
    let notify = |method: &str, data: Value| {
        let mut params = data;
        params["threadId"] = json!("thr-interleaved");
        project_codex_bridge_frame(&store, "default", &json!({
            "type": "bridge_line", "payload": {"method": method, "params": params}
        }));
    };
    let user = json!({"type":"userMessage","id":"prompt","content":[{"type":"text","text":"work"}]});
    let a = json!({"type":"commandExecution","id":"a","command":"printf a","status":"completed","aggregatedOutput":"a"});
    let note = json!({"type":"agentMessage","id":"note","text":"checking files","phase":"commentary"});
    let partial = json!({"type":"agentMessage","id":"partial","text":"First result","phase":"partial_answer"});
    let b = json!({"type":"commandExecution","id":"b","command":"printf b","status":"completed","aggregatedOutput":"b"});
    let answer = json!({"type":"agentMessage","id":"answer","text":"Done","phase":"final_answer"});
    notify("turn/started", json!({"turn":{"id":"t"}}));
    for item in [&user, &a, &note, &partial, &b, &answer] {
        if item["type"] == "agentMessage" {
            let mut started = item.clone();
            started["text"] = json!("");
            notify("item/started", json!({"turnId":"t","item":started}));
            notify("item/agentMessage/delta", json!({"turnId":"t","itemId":item["id"],"delta":item["text"]}));
            let mid = store.snapshot(&key).unwrap();
            let message = mid.messages.iter().find(|m| m.id == item["id"].as_str().unwrap()).unwrap();
            // app-server carries phase on item/started, not on text delta.
            assert_eq!(message.meta["phase"], item["phase"]);
        } else {
            notify("item/started", json!({"turnId":"t","item":item}));
        }
        notify("item/completed", json!({"turnId":"t","item":item}));
    }
    notify("turn/completed", json!({"turn":{"id":"t","status":"completed"}}));
    let live = store.snapshot(&key).unwrap();
    let history = build_codex_snapshot(&key, &json!({"turns":[
        {"id":"t","status":"completed","items":[user,a,note,partial,b,answer]}
    ]}));
    let ids = |snapshot: &SessionSnapshot| snapshot.messages.iter().map(|m| m.id.clone()).collect::<Vec<_>>();
    assert_eq!(ids(&live), ["prompt","turn:t","note","partial","answer"]);
    assert_eq!(ids(&history), ids(&live));
    for snap in [&live, &history] {
        let tools = &snap.messages.iter().find(|m| m.id == "turn:t").unwrap().tool_calls;
        assert_eq!(tools.iter().map(|tool|tool.id.as_str()).collect::<Vec<_>>(), ["a","b"]);
        assert_eq!(snap.messages.iter().filter(|m| m.meta["replyFinal"] == true).map(|m|m.id.as_str()).collect::<Vec<_>>(), ["answer"]);
    }

    // Silent tools have the same synthetic turn identity and never produce a duplicate.
    let silent = build_codex_snapshot(&key,&json!({"turns":[{"id":"s","status":"completed","items":[
        {"type":"userMessage","id":"prompt","content":[{"type":"text","text":"work"}]},
        {"type":"commandExecution","id":"a","command":"printf a","status":"completed"},
        {"type":"commandExecution","id":"b","command":"printf b","status":"completed"}
    ]}]}));
    assert_eq!(ids(&silent), ["prompt","turn:s"]);
    assert_eq!(silent.messages[1].tool_calls.len(), 2);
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


#[test]
fn native_async_questions_are_nonblocking_and_survive_only_the_latest_successful_turn() {
    let store = SessionStore::new();
    let key = SessionKey::validated("default", ProviderId::Codex, "async-thread").unwrap();
    let event = |method: &str, params: Value| {
        project_codex_bridge_frame(&store, "default", &json!({"type":"bridge_line","payload":{"method":method,"params":params}}));
    };
    event("turn/started", json!({"threadId":"async-thread","turn":{"id":"t1"}}));
    let native = json!({"type":"agentMessage","id":"q1","phase":"final_answer","delivery":"async",
        "text":"Choose\n- A\n- B","questions":[{"title":"Choose $tool @plugin","options":["A","B"]}]});
    event("item/completed", json!({"threadId":"async-thread","turnId":"t1","item":native}));
    let s = store.snapshot(&key).unwrap();
    assert_eq!(s.run_state.phase, RunPhase::Running);
    assert!(s.pending_approvals.is_empty());
    let request = &s.native_ext["interactionRequests"][0];
    assert_eq!(request["kind"], "codex_async_question");
    assert_eq!(request["payload"]["isBlocking"], false);
    assert_eq!(request["payload"]["questions"][0]["id"], r#"["request_user_input_async","q1",0]"#);
    assert_eq!(s.messages.last().unwrap().meta["codexAsyncQuestions"][0]["options"][1]["label"], "B");

    // Identical replay must not add a second chooser. Plain text with
    // Markdown options never becomes a question.
    event("item/completed", json!({"threadId":"async-thread","turnId":"t1","item":native}));
    event("item/completed", json!({"threadId":"async-thread","turnId":"t1","item":{"type":"agentMessage","id":"ordinary","text":"Choose\n- X\n- Y"}}));
    event("item/completed", json!({"threadId":"async-thread","turnId":"t1","item":{"type":"agentMessage","id":"q2","delivery":"async","text":"Other?","questions":[{"title":"Other?"}]}}));
    event("turn/completed", json!({"threadId":"async-thread","turn":{"id":"t1","status":"completed"}}));
    let s = store.snapshot(&key).unwrap();
    assert_eq!(s.run_state.phase, RunPhase::Idle);
    assert!(s.pending_approvals.is_empty());
    assert_eq!(s.native_ext["interactionRequests"].as_array().unwrap().len(), 2);

    let response = json!({"responses":[{"questionId":r#"["request_user_input_async","q1",0]"#,"selectedOptionIds":["1"]}]});
    let (turn, text, active) = async_questions::claim(&store, &key, None, "codex-async-question:q1", Some(&response), false).unwrap();
    assert_eq!(turn, "t1");
    assert!(!active);
    assert!(!text.contains("$tool"));
    assert!(!text.contains("@plugin"));
    assert_eq!(async_questions::native_reply(&[json!({"type":"text","text":text})]).unwrap()[0]["answer"], "B");
    assert!(async_questions::claim(&store, &key, None, "codex-async-question:q1", Some(&response), false).is_err());
    async_questions::release_not_dispatched(&store, &key, None, &turn, "codex-async-question:q1");
    assert_eq!(store.snapshot(&key).unwrap().native_ext["interactionRequests"].as_array().unwrap().len(), 2);
    event("turn/started", json!({"threadId":"async-thread","turn":{"id":"t2"}}));
    assert!(store.snapshot(&key).unwrap().native_ext["interactionRequests"].as_array().unwrap().is_empty());
    assert!(async_questions::claim(&store, &key, None, "codex-async-question:q1", Some(&response), false).is_err());
    assert!(store.snapshot(&key).unwrap().messages.iter().any(|m| m.meta["codexAsyncQuestions"].is_array()));
}

#[test]
fn async_history_uses_native_tagged_answer_not_a_markdown_guess_or_arbitrary_user_turn() {
    let key = SessionKey::validated("default", ProviderId::Codex, "async-history").unwrap();
    let q = json!({"type":"agentMessage","id":"q1","delivery":"async","text":"Which?",
        "questions":[{"title":"First?","options":["A","B"]},{"title":"Second?"}]});
    let result = json!({"thread":{"turns":[{"id":"t1","status":"completed","items":[q]}]}});
    let s = build_codex_snapshot(&key, &result);
    let request = &s.native_ext["interactionRequests"][0];
    let responses = json!({"responses":[
        {"questionId":r#"["request_user_input_async","q1",0]"#,"selectedOptionIds":["1"]},
        {"questionId":r#"["request_user_input_async","q1",1]"#,"selectedOptionIds":[],"customText":"自定义"}
    ]});
    let text = async_questions::answer_text(request, &responses).unwrap();
    assert!(async_questions::answer_text(request,&json!({"responses":[{"questionId":"foreign","selectedOptionIds":["1"]}]})).is_err());
    let tagged = async_questions::native_reply(&[json!({"type":"text","text":text})]).unwrap();
    assert_eq!(tagged[0]["answer"], "B");
    assert_eq!(tagged[1]["answer"], "自定义");
    assert!(async_questions::native_reply(&[json!({"type":"text","text":"Which?\n- B"})]).is_none());

    let mut answered = result.clone();
    answered["thread"]["turns"][0]["items"].as_array_mut().unwrap().push(json!({"type":"userMessage","id":"answer","content":[{"type":"text","text":text}]}));
    let s = build_codex_snapshot(&key,&answered);
    assert!(s.native_ext["interactionRequests"].as_array().unwrap().is_empty());
    assert_eq!(s.messages.last().unwrap().meta["codexAsyncQuestionAnswers"],tagged);
    let mut failed = result.clone();
    failed["thread"]["turns"][0]["status"] = json!("failed");
    assert!(build_codex_snapshot(&key,&failed).native_ext["interactionRequests"].is_null());
    let mut superseded = result;
    superseded["thread"]["turns"].as_array_mut().unwrap().push(json!({"id":"t2","status":"completed","items":[{"type":"userMessage","id":"ordinary","content":[{"type":"text","text":"A"}]}]}));
    let s = build_codex_snapshot(&key,&superseded);
    assert!(s.native_ext["interactionRequests"].is_null());
    assert!(s.messages[0].meta["codexAsyncQuestions"].is_array());
    assert!(s.messages[1].meta["codexAsyncQuestionAnswers"].is_null());
}


#[test]
fn codex_native_nonblocking_requests_do_not_stop_the_run_even_with_native_input_flag() {
    let store = SessionStore::new();
    let key = SessionKey::validated("default", ProviderId::Codex, "native-question").unwrap();
    let event = |method: &str, params: Value, request: Option<&str>| {
        project_codex_bridge_frame(&store, "default", &json!({"type":"bridge_line","requestKey":request,
            "payload":{"method":method,"params":params}}));
    };
    let status = |flags: Vec<&str>| event("thread/status/changed",
        json!({"threadId":"native-question","status":{"type":"active","activeFlags":flags}}), None);
    let question = |id: &str, blocking: bool| event("item/tool/requestUserInput",
        json!({"threadId":"native-question","turnId":"turn","itemId":id,"isBlocking":blocking,
            "questions":[{"id":"q","header":"Question","question":"Choose","isOther":false,"isSecret":false,"options":null}]}),Some(id));
    let resolve = |id: &str| event("serverRequest/resolved", json!({"threadId":"native-question"}), Some(id));
    event("turn/started", json!({"threadId":"native-question","turn":{"id":"turn"}}),None);
    // Native app-server can report the flag first, before the typed request.
    status(vec!["waitingOnUserInput"]);
    assert_eq!(store.snapshot(&key).unwrap().run_state.phase, RunPhase::WaitingApproval);
    question("nonblocking",false);
    let s=store.snapshot(&key).unwrap();
    assert_eq!(s.run_state.phase, RunPhase::Running);
    assert_eq!(s.pending_approvals.len(),1);
    assert_eq!(s.pending_approvals[0].payload["isBlocking"],false);
    status(vec!["waitingOnUserInput"]);
    assert_eq!(store.snapshot(&key).unwrap().run_state.phase,RunPhase::Running);

    question("blocking",true);
    status(vec!["waitingOnUserInput"]);
    assert_eq!(store.snapshot(&key).unwrap().run_state.phase,RunPhase::WaitingApproval);
    resolve("blocking");
    let s=store.snapshot(&key).unwrap();
    assert_eq!(s.run_state.phase,RunPhase::Running);
    assert_eq!(s.pending_approvals.len(),1);
    status(vec!["waitingOnUserInput","waitingOnApproval"]);
    assert_eq!(store.snapshot(&key).unwrap().run_state.phase,RunPhase::WaitingApproval);
    question("another-nonblocking",false);
    assert_eq!(store.snapshot(&key).unwrap().run_state.phase,RunPhase::WaitingApproval);
    resolve("another-nonblocking");
    assert_eq!(store.snapshot(&key).unwrap().run_state.phase,RunPhase::WaitingApproval);
    // Older protocol without isBlocking has its original blocking semantics.
    let old=codex_approval("old","item/tool/requestUserInput",&json!({}));
    assert!(crate::session_runtime::store::approval_blocks_run(ProviderId::Codex,&old));
    let native_nonblocking=store.snapshot(&key).unwrap().pending_approvals[0].clone();
    assert!(crate::session_runtime::store::approval_blocks_run(ProviderId::Dsh,&native_nonblocking));
}


#[test]
fn resumed_codex_projects_explicit_nonblocking_requests_without_waiting_phase() {
    let key = SessionKey::validated("default",ProviderId::Codex,"resume-native-question").unwrap();
    let result = json!({"thread":{"turns":[{"id":"turn","status":"inProgress","items":[]}]}});
    let question = json!({"key":"q","method":"item/tool/requestUserInput","params":{
        "threadId":"resume-native-question","turnId":"turn","isBlocking":false}});
    let permission = json!({"key":"p","method":"item/commandExecution/requestApproval","params":{
        "threadId":"resume-native-question","turnId":"turn"}});
    let mut s=build_codex_snapshot(&key,&result);
    restore_open_codex_requests(&mut s,vec![&question]);
    assert_eq!(s.run_state.phase,RunPhase::Running);
    assert_eq!(s.pending_approvals.len(),1);
    restore_open_codex_requests(&mut s,vec![&question,&permission]);
    assert_eq!(s.run_state.phase,RunPhase::WaitingApproval);
    assert_eq!(s.pending_approvals.len(),2);
}

#[test]
fn stale_or_nonterminal_codex_receipts_do_not_end_new_turn() {
    let store = SessionStore::new();
    let key = SessionKey::validated("default", ProviderId::Codex, "race").unwrap();
    let notify = |method:&str, mut params: Value| {
        params["threadId"] = json!("race");
        project_codex_bridge_frame(&store,"default",&json!({"type":"bridge_line","data":{"method":method,"params":params}}));
    };
    notify("turn/started",json!({"turn":{"id":"old"}}));
    notify("turn/started",json!({"turn":{"id":"new"}}));
    for (method,params) in [
        ("turn/completed",json!({"turn":{"id":"old","status":"completed"}})),
        ("turn/completed",json!({"turn":{"id":"new","status":"inProgress"}})),
        ("turn/completed",json!({"turn":{"id":"new"}})),
        ("error",json!({"turnId":"old","willRetry":false,"error":{"message":"old error"}})),
        ("error",json!({"turnId":"new","willRetry":true,"error":{"message":"retry"}})),
        ("error",json!({"turnId":"new","error":{"message":"unidentified" }})),
    ] {
        notify(method,params);
        let run=store.snapshot(&key).unwrap().run_state;
        assert_eq!(run.phase,RunPhase::Running);
        assert_eq!(run.active_turn_id.as_deref(),Some("new"));
    }
    notify("turn/completed",json!({"turn":{"id":"new","status":"completed"}}));
    assert_eq!(store.snapshot(&key).unwrap().run_state.phase,RunPhase::Idle);
}

#[test]
fn codex_actual_owner_exit_marks_only_lost_active_turn_as_unconfirmed() {
    let store=SessionStore::new();
    for (profile,id,runtime,generation,cloud) in [
        ("default","actual","r",1,false),("default","replacement","r",2,false),
        ("default","other-runtime","other",1,false),("other","actual","r",1,false),
        ("default","codex-cloud-x","r",1,true),
    ] {
        let key=SessionKey::validated(profile,ProviderId::Codex,id).unwrap();
        let mut snap=SessionSnapshot::empty(key);
        snap.native_ext=json!({"codexOwner":{"runtimeId":runtime,"generation":generation},"cloud":cloud});
        snap.run_state=RunState{phase:RunPhase::Running,active_turn_id:Some("turn".into()),status_text:None,error:None};
        store.replace_snapshot(snap);
    }
    project_codex_owner_exit(&store,"default",Some(("r",1)),"Codex protocol EOF");
    let snapshot=|profile,id|store.snapshot(&SessionKey::validated(profile,ProviderId::Codex,id).unwrap()).unwrap();
    let lost=snapshot("default","actual");
    assert_eq!(lost.run_state.phase,RunPhase::Error);
    assert!(lost.run_state.error.unwrap().contains("outcome is unconfirmed"));
    assert!(lost.native_ext.get("teamTurnReceipt").is_none());
    for (profile,id) in [("default","replacement"),("default","other-runtime"),("other","actual"),("default","codex-cloud-x")] {
        assert_eq!(snapshot(profile,id).run_state.phase,RunPhase::Running);
    }
}

#[test]
fn native_codex_history_reopen_uses_turn_time_not_read_time() {
    let key=SessionKey::validated("default",ProviderId::Codex,"historic").unwrap();
    let result=json!({"thread":{"createdAt":1600000000,"updatedAt":1600000002,"turns":[
        {"id":"t","status":"completed","startedAt":1600000000,"completedAt":1600000002,"items":[
            {"type":"userMessage","id":"user","content":[{"type":"text","text":"old prompt"}]},
            {"type":"agentMessage","id":"assistant","text":"old answer","phase":"final_answer"}
        ]}
    ]}});
    let snap=build_codex_snapshot(&key,&result);
    assert_eq!(snap.messages[0].updated_at_ms,1600000000000);
    assert_eq!(snap.messages[1].updated_at_ms,1600000002000);
    assert_eq!(snap.native_ext["createdAtMs"],1600000000000i64);
    assert_eq!(snap.native_ext["updatedAtMs"],1600000002000i64);
}

#[test]
fn delta_first_keeps_agent_message_and_plan_identity_distinct() {
    let store = SessionStore::new();
    let key = SessionKey::validated("default", ProviderId::Codex, "native-delta-kind").unwrap();
    let notify = |method: &str, mut params: Value| {
        params["threadId"] = json!("native-delta-kind");
        project_codex_bridge_frame(&store, "default", &json!({"type":"bridge_line","payload":{"method":method,"params":params}}));
    };
    notify("turn/started", json!({"turn":{"id":"t"}}));
    notify("item/agentMessage/delta", json!({"turnId":"t","itemId":"a","delta":"visible"}));
    notify("item/plan/delta", json!({"turnId":"t","itemId":"p","delta":"plan"}));
    notify("item/agentMessage/delta", json!({"turnId":"t","delta":"no native id"}));
    let snap = store.snapshot(&key).unwrap();
    assert_eq!(snap.messages.len(), 2);
    assert_eq!(snap.messages[0].meta["itemType"], "agentMessage");
    assert_eq!(snap.messages[0].text, "visible");
    assert_eq!(snap.messages[1].meta["itemType"], "plan");
    assert_eq!(snap.messages[1].text, "plan");
}


#[test]
fn live_realtime_handoff_provenance_is_exact_and_supplement_matches_replay() {
    let store = SessionStore::new();
    let key = SessionKey::validated("default", ProviderId::Codex, "realtime").unwrap();
    let frame = |method: &str, mut params: Value| {
        params["threadId"] = json!("realtime");
        project_codex_bridge_frame(&store, "default", &json!({"type":"bridge_line","payload":{"method":method,"params":params}}));
    };
    frame("turn/started",json!({"turn":{"id":"turn","status":"inProgress"}}));
    let item = |id:&str,text:&str,client:Option<&str>| json!({"id":id,"type":"userMessage","clientId":client,"content":[{"type":"text","text":text}]});
    frame("item/completed",json!({"turnId":"turn","item":item("first","start",None)}));
    let raw="<realtime_delegation>\n  <input>你好</input>\n  <transcript_delta>user: 你好</transcript_delta>\n</realtime_delegation>";
    // A literal user submission with a client ID must never consume the receipt.
    frame("item/completed",json!({"turnId":"turn","item":item("literal",raw,Some("client"))}));
    frame("thread/realtime/itemAdded",json!({"item":{"type":"handoff_request","handoff_id":"h","input_transcript":"你好","active_transcript":[{"role":"user","text":"你好"}]}}));
    frame("item/completed",json!({"turnId":"turn","item":item("native",raw,None)}));
    let snap=store.snapshot(&key).unwrap();
    let row=|id:&str| snap.messages.iter().find(|m|m.id==id).unwrap();
    assert_eq!(row("native").text,raw);
    assert_eq!(row("native").meta["codexRealtimePresentation"]["displayText"],"你好");
    assert_eq!(row("native").meta["isSupplement"],true);
    assert!(row("literal").meta["codexRealtimePresentation"].is_null());
    let restored=build_codex_snapshot_with_store(Some(&store),&key,&json!({"thread":{"turns":[{"id":"turn","status":"inProgress","items":[item("first","start",None),item("literal",raw,Some("client")),item("native",raw,None)]}]}}));
    let projected=restored.messages.iter().find(|m|m.id=="native").unwrap();
    assert_eq!(projected.meta["codexRealtimePresentation"]["displayText"],"你好");
    assert_eq!(projected.meta["isSupplement"],true);
}


#[test]
fn thread_resume_merges_top_level_mode_and_permission_with_thread_model_and_effort() {
    let key = SessionKey::validated("default", ProviderId::Codex, "resumed-settings").unwrap();
    let result = json!({
        "thread": {
            "id": "resumed-settings",
            "model": "gpt-6.3-astra",
            "effort": "high",
            "turns": []
        },
        "collaborationMode": { "mode": "default" },
        "activePermissionProfile": { "id": ":workspace" },
        "sandbox": { "type": "workspaceWrite" },
        "approvalPolicy": "on-request",
        "serviceTier": "default"
    });
    let snap = build_codex_snapshot_with_store(None, &key, &result);
    let val = |id: &str| snap.config_options.iter().find(|o| o.id == id).map(|o| o.value.clone());
    assert_eq!(val("model"), Some(json!("gpt-6.3-astra")));
    assert_eq!(val("effort"), Some(json!("high")));
    assert_eq!(val("collaborationMode"), Some(json!("default")));
    assert_eq!(val("permissionProfile"), Some(json!(":workspace")));
    assert_eq!(val("sandboxMode"), Some(json!("workspace-write")));
    assert_eq!(val("approvalPolicy"), Some(json!("on-request")));
    assert_eq!(val("serviceTier"), Some(json!("default")));
}

#[test]
fn sandbox_mode_normalizes_camel_case_and_kebab_case_to_canonical_kebab() {
    let key = SessionKey::validated("default", ProviderId::Codex, "sandbox-norm").unwrap();
    for (raw, expected) in [
        (json!({"type": "readOnly"}), "read-only"),
        (json!({"type": "workspaceWrite"}), "workspace-write"),
        (json!({"type": "dangerFullAccess"}), "danger-full-access"),
        (json!("readOnly"), "read-only"),
        (json!("danger-full-access"), "danger-full-access"),
    ] {
        let result = json!({
            "thread": { "id": "sandbox-norm", "turns": [] },
            "sandboxPolicy": raw
        });
        let snap = build_codex_snapshot_with_store(None, &key, &result);
        let val = snap
            .config_options
            .iter()
            .find(|o| o.id == "sandboxMode")
            .map(|o| o.value.clone());
        assert_eq!(val, Some(json!(expected)));
    }
}
