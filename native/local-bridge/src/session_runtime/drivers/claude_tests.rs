use super::*;
use tokio::sync::watch;

#[test]
fn builds_image_document_text_and_path_attachment_blocks() {
    let img_b64 = base64::engine::general_purpose::STANDARD.encode(b"\x89PNGfake");
    let txt_b64 = base64::engine::general_purpose::STANDARD.encode(b"fn main() {}");
    let pdf_b64 = base64::engine::general_purpose::STANDARD.encode(b"%PDF-1.4");
    let atts = vec![
        SessionAttachment {
            name: "shot.png".into(),
            mime_type: Some("image/png".into()),
            base64: Some(img_b64.clone()),
            is_image: true,
            ..Default::default()
        },
        SessionAttachment {
            name: "spec.pdf".into(),
            mime_type: Some("application/pdf".into()),
            base64: Some(pdf_b64.clone()),
            ..Default::default()
        },
        SessionAttachment {
            name: "main.rs".into(),
            mime_type: Some("text/plain".into()),
            base64: Some(txt_b64),
            ..Default::default()
        },
        SessionAttachment {
            name: "notes.md".into(),
            path: "/workspace/notes.md".into(),
            reference: true,
            ..Default::default()
        },
    ];
    let blocks = build_user_content_blocks("Inspect these", &atts, None);
    assert_eq!(blocks[0]["type"], "image");
    assert_eq!(blocks[0]["source"]["media_type"], "image/png");
    assert_eq!(blocks[0]["source"]["data"], img_b64);
    assert_eq!(blocks[1]["type"], "document");
    assert_eq!(blocks[1]["source"]["data"], pdf_b64);
    assert_eq!(blocks[2]["type"], "text");
    assert!(blocks[2]["text"].as_str().unwrap().contains("fn main() {}"));
    assert!(blocks[3]["text"].as_str().unwrap().contains("/workspace/notes.md"));
    assert!(blocks[3]["text"].as_str().unwrap().contains("Inspect these"));
}

#[test]
fn builds_plan_always_allow_and_ask_user_question_approval_frames() {
    // 1. Plan approval with mode switch
    let plan_item = ApprovalItem {
        request_id: "req-plan".into(),
        kind: "can_use_tool".into(),
        title: "ExitPlanMode".into(),
        preview: None,
        options: Vec::new(),
        payload: json!({
            "subtype": "can_use_tool",
            "tool_name": "ExitPlanMode",
            "tool_use_id": "tu-plan",
            "input": { "plan": "Do X" }
        }),
    };
    let (resp, mode_req, mode) = build_approval_frames(
        Some(&plan_item),
        "req-plan",
        Some(json!({ "choiceId": "plan:acceptEdits" })),
        None,
    )
    .unwrap();
    assert_eq!(resp["response"]["response"]["behavior"], "allow");
    assert_eq!(resp["response"]["response"]["updatedPermissions"][0]["type"], "setMode");
    assert_eq!(resp["response"]["response"]["updatedPermissions"][0]["mode"], "acceptEdits");
    assert_eq!(mode_req.unwrap()["request"]["subtype"], "set_permission_mode");
    assert_eq!(mode.as_deref(), Some("acceptEdits"));

    // 2. Always-Allow suggestion update
    let bash_item = ApprovalItem {
        request_id: "req-bash".into(),
        kind: "can_use_tool".into(),
        title: "Bash".into(),
        preview: Some("cargo test".into()),
        options: Vec::new(),
        payload: json!({
            "subtype": "can_use_tool",
            "tool_name": "Bash",
            "tool_use_id": "tu-bash",
            "input": { "command": "cargo test" },
            "permission_suggestions": [
                { "type": "addRules", "rules": [{ "toolName": "Bash", "ruleContent": "cargo test:*" }], "behavior": "allow", "destination": "session" }
            ]
        }),
    };
    let (always_resp, _, _) = build_approval_frames(
        Some(&bash_item),
        "req-bash",
        Some(json!({ "alwaysAllow": true, "suggestionIndex": 0 })),
        None,
    )
    .unwrap();
    assert_eq!(always_resp["response"]["response"]["updatedPermissions"][0]["type"], "addRules");
    let (typed_resp, _, _) = build_approval_frames(
        Some(&bash_item),
        "req-bash",
        Some(json!({ "choiceId": "alwaysAllow", "decision": "alwaysAllow" })),
        None,
    )
    .unwrap();
    assert_eq!(typed_resp, always_resp);
    let mut without_suggestion = bash_item.clone();
    without_suggestion.payload["permission_suggestions"] = json!([]);
    assert!(build_approval_frames(
        Some(&without_suggestion),
        "req-bash",
        Some(json!({ "choiceId": "alwaysAllow" })),
        None,
    )
    .is_err());

    // 3. AskUserQuestion structured answers
    let ask_item = ApprovalItem {
        request_id: "req-ask".into(),
        kind: "can_use_tool".into(),
        title: "AskUserQuestion".into(),
        preview: None,
        options: Vec::new(),
        payload: json!({
            "subtype": "can_use_tool",
            "tool_name": "AskUserQuestion",
            "tool_use_id": "tu-ask",
            "input": {
                "questions": [
                    {
                        "question": "Pick target",
                        "multiSelect": false,
                        "options": [{ "id": "o1", "label": "Android" }, { "id": "o2", "label": "Linux" }]
                    }
                ]
            }
        }),
    };
    let (ask_resp, _, _) = build_approval_frames(
        Some(&ask_item),
        "req-ask",
        Some(json!({
            "responses": [{
                "question": "Pick target",
                "selectedOptionIds": ["o1"],
                "writeInResponse": "ARM64 only"
            }]
        })),
        None,
    )
    .unwrap();
    let updated = &ask_resp["response"]["response"]["updatedInput"];
    assert_eq!(updated["answers"]["Pick target"], "Android");
    assert_eq!(updated["annotations"]["Pick target"]["notes"], "ARM64 only");
}

#[tokio::test]
async fn history_lifecycle_list_resume_rename_archive_fork_rewind_delete() {
    let tmp = tempfile::tempdir().unwrap();
    let config_dir = tmp.path().join(".claude");
    let project_dir = config_dir.join("projects").join("-workspace");
    std::fs::create_dir_all(&project_dir).unwrap();
    let sid = "11111111-1111-4111-8111-111111111111";
    let u1 = "22222222-2222-4222-8222-222222222222";
    let a1 = "33333333-3333-4333-8333-333333333333";
    let u2 = "44444444-4444-4444-8444-444444444444";
    let transcript = format!(
        "{}\n{}\n{}\n",
        json!({"uuid": u1, "type": "user", "cwd": "/workspace", "sessionId": sid, "message": {"role": "user", "content": "First prompt"}}),
        json!({"uuid": a1, "parentUuid": u1, "type": "assistant", "sessionId": sid, "message": {"id": a1, "role": "assistant", "content": [{"type": "text", "text": "First reply"}]}}),
        json!({"uuid": u2, "parentUuid": a1, "type": "user", "sessionId": sid, "message": {"role": "user", "content": "Second prompt"}}),
    );
    std::fs::write(project_dir.join(format!("{sid}.jsonl")), transcript).unwrap();

    let (_tx, rx) = watch::channel(false);
    let host = claude_stdio::Host::new_for_test(rx);
    let store = SessionStore::new();
    let driver = ClaudeDriver::with_config_dir(host, config_dir.clone(), store.clone());
    let ctx = DriverContext { profile: "default".into(), ..Default::default() };
    let key = SessionKey::validated("default", ProviderId::Claude, sid).unwrap();

    // List & Resume
    let listed = driver.list_sessions(&ctx).await.unwrap();
    assert_eq!(listed.len(), 1);
    assert_eq!(listed[0].title, "First prompt");
    let resumed = driver.resume_session(&ctx, &key, json!({})).await.unwrap();
    assert_eq!(resumed.messages.len(), 3);

    // Rename & Archive
    driver.rename_session(&ctx, &key, "Renamed Chat".into()).await.unwrap();
    driver.archive_session(&ctx, &key, true).await.unwrap();
    let listed_after = driver.list_sessions(&ctx).await.unwrap();
    assert_eq!(listed_after[0].title, "Renamed Chat");
    assert_eq!(listed_after[0].native_ext["archived"], true);

    // Fork
    let fork_id = "55555555-5555-4555-8555-555555555555";
    let forked = driver
        .fork_session(&ctx, &key, json!({ "newId": fork_id, "title": "Forked Chat" }))
        .await
        .unwrap();
    assert_eq!(forked.key.conversation_id, fork_id);
    assert_eq!(forked.messages.len(), 3);

    // A stopped local session cannot attest a native file checkpoint.
    // Neither a preview nor a requested file restore may truncate its transcript.
    for params in [json!({ "before": u2, "dryRun": true }), json!({ "before": u2, "restoreCode": true })] {
        let unchanged = std::fs::read(project_dir.join(format!("{sid}.jsonl"))).unwrap();
        assert!(driver.revert_session(&ctx, &key, params).await.is_err());
        assert_eq!(store.snapshot(&key).unwrap().messages.len(), 3);
        assert_eq!(std::fs::read(project_dir.join(format!("{sid}.jsonl"))).unwrap(), unchanged);
    }

    // Revert (rewind before u2 -> keeps u1 and a1)
    driver.revert_session(&ctx, &key, json!({ "before": u2 })).await.unwrap();
    let after_rewind = store.snapshot(&key).unwrap();
    assert_eq!(after_rewind.messages.len(), 2);

    // Delete
    driver.delete_session(&ctx, &key).await.unwrap();
    assert!(!project_dir.join(format!("{sid}.jsonl")).exists());
}

#[tokio::test]
async fn dispatches_config_compact_and_live_approval_over_host() {
    let (_tx, rx) = watch::channel(false);
    let host = claude_stdio::Host::new_for_test(rx);
    let sid = "66666666-6666-4666-8666-666666666666";
    let (mut written_rx, inject_tx) = host.insert_test_session(sid).await.unwrap();
    let store = SessionStore::new();
    let driver = ClaudeDriver::new(host, store.clone());
    let ctx = DriverContext { profile: "default".into(), ..Default::default() };
    let key = SessionKey::validated("default", ProviderId::Claude, sid).unwrap();

    // set_config dispatches set_model, set_permission_mode, set_max_thinking_tokens
    let (result, mut frames) = tokio::join!(
        driver.set_config(
            &ctx, &key, json!({ "model": "claude-opus-4-6", "permissionMode": "plan", "thinkingBudget": 16000 })
        ),
        async {
            let mut frames = Vec::new();
            for _ in 0..3 {
                let frame = written_rx.recv().await.unwrap();
                inject_tx.send(json!({"type":"control_response","response":{
                    "request_id":frame["request_id"],"subtype":"success","response":{}
                }})).await.unwrap();
                frames.push(frame);
            }
            frames.into_iter()
        },
    );
    result.unwrap();
    let f1 = frames.next().unwrap();
    let f2 = frames.next().unwrap();
    let f3 = frames.next().unwrap();
    assert_eq!(f1["request"]["subtype"], "set_model");
    assert_eq!(f2["request"]["subtype"], "set_permission_mode");
    assert_eq!(f3["request"]["subtype"], "set_max_thinking_tokens");
    assert_eq!(f3["request"]["max_thinking_tokens"], 16000);

    // compact_session dispatches /compact
    driver
        .compact_session(&ctx, &key, json!({ "instructions": "keep tests" }))
        .await
        .unwrap();
    let cmp = written_rx.recv().await.unwrap();
    assert_eq!(cmp["type"], "user");
    assert_eq!(cmp["message"]["content"], "/compact keep tests");

    // Live Plan approval dispatches control_response + set_permission_mode
    let req_ev = json!({
        "type": "control_request",
        "request_id": "req-live-1",
        "request": { "subtype": "can_use_tool", "tool_name": "ExitPlanMode", "tool_use_id": "tu-1", "input": {} }
    });
    inject_tx.send(req_ev.clone()).await.unwrap();
    project_claude_stream_event(&store, &key, &req_ev);
    tokio::time::sleep(Duration::from_millis(30)).await;
    let (receipt, (approval_resp, mode_ctrl)) = tokio::join!(
        driver.respond_approval(&ctx, &key, "req-live-1", Some(json!({ "nextMode": "acceptEdits" })), None),
        async {
            let approval = written_rx.recv().await.unwrap();
            let mode = written_rx.recv().await.unwrap();
            inject_tx.send(json!({"type":"control_response","response":{
                "request_id": mode["request_id"], "subtype": "success", "response": {"permissionMode":"acceptEdits"}
            }})).await.unwrap();
            (approval, mode)
        },
    );
    receipt.unwrap();
    assert_eq!(approval_resp["type"], "control_response");
    assert_eq!(approval_resp["response"]["response"]["updatedPermissions"][0]["mode"], "acceptEdits");
    assert_eq!(mode_ctrl["request"]["subtype"], "set_permission_mode");
    assert_eq!(mode_ctrl["request"]["mode"], "acceptEdits");

    // Quota requests may not impersonate a native CLI receipt with client-supplied usage.
    let quota = driver
        .native_action(
            &ctx,
            &key,
            "usage",
            json!({
                "usage": {
                    "rate_limits": {
                        "five_hour": { "utilization": 25.0, "resets_at": "2026-12-23T00:00:00Z" },
                        "seven_day": { "utilization": 40.0, "resets_at": "2026-12-29T00:00:00Z" },
                        "seven_day_opus": { "utilization": 60.0, "resets_at": "2026-12-29T00:00:00Z" }
                    }
                }
            }),
        )
        .await
        .unwrap_err();
    assert_eq!(quota.status, axum::http::StatusCode::BAD_REQUEST);
    assert_eq!(quota.outcome, Some("notDispatched"));
    assert_eq!(quota.message, "Claude quota requires a native usage receipt");
    assert!(store.snapshot(&key).unwrap().native_ext["quotaGroups"].is_null());
    assert!(written_rx.try_recv().is_err());
}

#[tokio::test]
async fn claude_interrupt_waits_for_native_receipt_and_preserves_uncancelled_queue() {
    let (_tx, rx) = watch::channel(false);
    let host = claude_stdio::Host::new_for_test(rx);
    let sid = "73333333-6666-4666-8666-666666666667";
    let (mut written_rx, inject_tx) = host.insert_test_session(sid).await.unwrap();
    let store = SessionStore::new();
    let driver = ClaudeDriver::new(host, store.clone());
    let ctx = DriverContext { profile: "default".into(), ..Default::default() };
    let key = SessionKey::validated("default", ProviderId::Claude, sid).unwrap();
    store.apply_delta(&key, SessionDelta::NativeExtPatched { patch: json!({
        "queuedMessages": {"queued-a":{"id":"queued-a","text":"keep it","state":"queued"}}
    }) });
    let (failed, ()) = tokio::join!(driver.cancel_turn(&ctx, &key), async {
        let wire = written_rx.recv().await.unwrap();
        assert_eq!(wire["request"]["subtype"], "interrupt");
        inject_tx.send(json!({"type":"control_response","response":{
            "request_id":wire["request_id"],"subtype":"error","error":"native refusal"
        }})).await.unwrap();
    });
    assert!(failed.is_err());
    let (accepted, ()) = tokio::join!(driver.cancel_turn(&ctx, &key), async {
        let wire = written_rx.recv().await.unwrap();
        assert_eq!(wire["request"]["subtype"], "interrupt");
        assert!(wire["request"].get("cancel_queued").is_none());
        inject_tx.send(json!({"type":"control_response","response":{
            "request_id":wire["request_id"],"subtype":"success","response":{
                "still_queued":["queued-a", "unknown-native-uuid"]
            }
        }})).await.unwrap();
    });
    let receipt = accepted.unwrap();
    assert_eq!(receipt["interruptConfirmed"], true);
    assert_eq!(receipt["interruptReceipt"]["still_queued"][0], "queued-a");
    let queue = store.snapshot(&key).unwrap().native_ext["queuedMessages"].clone();
    assert_eq!(queue["queued-a"]["text"], "keep it");
    assert!(queue.get("unknown-native-uuid").is_none());
}

#[tokio::test]
async fn claude_stop_task_sends_exact_native_task_id() {
    let (_tx, rx) = watch::channel(false);
    let host = claude_stdio::Host::new_for_test(rx);
    let sid = "73333333-6666-4666-8666-666666666668";
    let (mut written_rx, inject_tx) = host.insert_test_session(sid).await.unwrap();
    let driver = ClaudeDriver::new(host, SessionStore::new());
    let ctx = DriverContext { profile: "default".into(), ..Default::default() };
    let key = SessionKey::validated("default", ProviderId::Claude, sid).unwrap();
    let (result, ()) = tokio::join!(
        driver.native_action(&ctx, &key, "stop_task", json!({"taskId":"native-bg-task"})),
        async {
            let wire = written_rx.recv().await.unwrap();
            assert_eq!(wire["request"], json!({"subtype":"stop_task","task_id":"native-bg-task"}));
            inject_tx.send(json!({"type":"control_response","response":{
                "request_id":wire["request_id"],"subtype":"success","response":{}
            }})).await.unwrap();
        }
    );
    assert_eq!(result.unwrap()["taskId"], "native-bg-task");
}

#[tokio::test]
async fn claude_session_controls_do_not_project_before_native_receipt() {
    let (_tx, rx) = watch::channel(false);
    let host = claude_stdio::Host::new_for_test(rx);
    let sid = "73333333-6666-4666-8666-666666666666";
    let (mut written_rx, inject_tx) = host.insert_test_session(sid).await.unwrap();
    let store = SessionStore::new();
    let driver = ClaudeDriver::new(host, store.clone());
    let ctx = DriverContext { profile: "default".into(), ..Default::default() };
    let key = SessionKey::validated("default", ProviderId::Claude, sid).unwrap();
    let mode = || store.snapshot(&key).unwrap().config_options.iter()
        .find(|o| o.id == "permission_mode").unwrap().value.clone();
    project_claude_stream_event(&store, &key, &json!({
        "type":"system","subtype":"init","model":"claude","permissionMode":"acceptEdits",
    }));
    assert_eq!(mode(), "acceptEdits");
    let (failed, ()) = tokio::join!(
        driver.set_config(&ctx, &key, json!({"planEnabled":true})),
        async {
            let wire = written_rx.recv().await.unwrap();
            assert_eq!(wire["request"]["mode"], "plan");
            assert_eq!(mode(), "acceptEdits");
            inject_tx.send(json!({"type":"control_response","response":{
                "request_id":wire["request_id"],"subtype":"error","error":"not allowed"
            }})).await.unwrap();
        },
    );
    assert!(failed.is_err());
    assert_eq!(mode(), "acceptEdits");

    let (entered, ()) = tokio::join!(
        driver.set_config(&ctx, &key, json!({"configId":"permission_mode","value":"plan"})),
        async {
            let wire = written_rx.recv().await.unwrap();
            assert_eq!(mode(), "acceptEdits");
            inject_tx.send(json!({"type":"control_response","response":{
                "request_id":wire["request_id"],"subtype":"success","response":{}
            }})).await.unwrap();
        },
    );
    entered.unwrap();
    assert_eq!(mode(), "plan");
    assert!(driver.set_config(&ctx, &key, json!({"configId":"permission_mode","value":"not-offered"})).await.is_err());
    assert!(written_rx.try_recv().is_err());

    let (left, ()) = tokio::join!(
        driver.set_config(&ctx, &key, json!({"planEnabled":false})),
        async {
            let wire = written_rx.recv().await.unwrap();
            assert_eq!(wire["request"]["mode"], "acceptEdits");
            assert_eq!(mode(), "plan");
            inject_tx.send(json!({"type":"control_response","response":{
                "request_id":wire["request_id"],"subtype":"success","response":{"permissionMode":"default"}
            }})).await.unwrap();
        },
    );
    left.unwrap();
    assert_eq!(mode(), "default");
}


#[test]
fn claude_projects_todowrite_and_task_lifecycle_into_typed_plans() {
    use crate::session_runtime::drivers::claude_projection::project_claude_stream_event;

    let store = SessionStore::new();
    let key = SessionKey::validated("default", ProviderId::Claude, "claude-plan-1").unwrap();

    // 1. Legacy/opt-in TodoWrite tool_use
    project_claude_stream_event(
        &store,
        &key,
        &json!({
            "type": "assistant",
            "message": {
                "id": "msg-todo",
                "content": [{
                    "type": "tool_use",
                    "id": "tu-todo-1",
                    "name": "TodoWrite",
                    "input": {
                        "todos": [
                            { "content": "Audit schema", "status": "completed", "activeForm": "Auditing schema" },
                            { "content": "Wire projection", "status": "in_progress", "activeForm": "Wiring projection", "priority": "high" }
                        ]
                    }
                }]
            }
        }),
    );
    let snap = store.snapshot(&key).unwrap();
    let todo_plan = snap.plans.iter().find(|p| p.plan_id == "claude-todos").unwrap();
    assert_eq!(todo_plan.entries.len(), 2);
    assert_eq!(todo_plan.entries[0].content, "Audit schema");
    assert_eq!(todo_plan.entries[0].status, "completed");
    assert_eq!(todo_plan.entries[1].content, "Wiring projection");
    assert_eq!(todo_plan.entries[1].status, "in_progress");
    assert_eq!(todo_plan.entries[1].priority.as_deref(), Some("high"));

    // 2. TaskCreate -> tool_result canonical ID remap -> TaskUpdate -> deleted
    project_claude_stream_event(
        &store,
        &key,
        &json!({
            "type": "assistant",
            "message": {
                "id": "msg-task-1",
                "content": [{
                    "type": "tool_use",
                    "id": "tu-task-create-1",
                    "name": "TaskCreate",
                    "input": {
                        "subject": "Ship Wave 10",
                        "activeForm": "Shipping Wave 10",
                        "metadata": { "priority": "high" }
                    }
                }]
            }
        }),
    );
    project_claude_stream_event(
        &store,
        &key,
        &json!({
            "type": "user",
            "tool_use_result": { "task": { "id": "task-42", "subject": "Ship Wave 10" } },
            "message": {
                "content": [{
                    "type": "tool_result",
                    "tool_use_id": "tu-task-create-1",
                    "content": "Created task #task-42"
                }]
            }
        }),
    );
    project_claude_stream_event(
        &store,
        &key,
        &json!({
            "type": "assistant",
            "message": {
                "id": "msg-task-2",
                "content": [{
                    "type": "tool_use",
                    "id": "tu-task-update-1",
                    "name": "TaskUpdate",
                    "input": { "taskId": "task-42", "status": "in_progress" }
                }]
            }
        }),
    );
    let snap = store.snapshot(&key).unwrap();
    let task_plan = snap.plans.iter().find(|p| p.plan_id == "claude-tasks").unwrap();
    assert_eq!(task_plan.entries.len(), 1);
    assert_eq!(task_plan.entries[0].content, "Shipping Wave 10");
    assert_eq!(task_plan.entries[0].status, "in_progress");
    assert_eq!(task_plan.entries[0].priority.as_deref(), Some("high"));

    project_claude_stream_event(
        &store,
        &key,
        &json!({
            "type": "assistant",
            "message": {
                "id": "msg-task-3",
                "content": [{
                    "type": "tool_use",
                    "id": "tu-task-update-2",
                    "name": "TaskUpdate",
                    "input": { "taskId": "task-42", "status": "deleted" }
                }]
            }
        }),
    );
    let snap = store.snapshot(&key).unwrap();
    assert!(snap.plans.iter().all(|p| p.plan_id != "claude-tasks"));
}


#[tokio::test]
async fn deferred_control_keeps_native_rejection_and_does_not_repeat_it() {
    let (_tx, rx) = watch::channel(false);
    let host = claude_stdio::Host::new_for_test(rx);
    let sid = "73333333-6666-4666-8666-666666666667";
    let store = SessionStore::new();
    let driver = ClaudeDriver::new(host.clone(), store.clone());
    let ctx = DriverContext { profile:"default".into(), ..Default::default() };
    let key = SessionKey::validated("default", ProviderId::Claude, sid).unwrap();
    project_claude_stream_event(&store,&key,&json!({"type":"system","subtype":"init",
        "model":"claude","permissionMode":"acceptEdits"}));
    let staged = driver.set_config(&ctx,&key,json!({"model":"claude-opus-4-6","permissionMode":"plan"})).await.unwrap();
    assert_eq!(staged["deferred"],true);
    let mode = || store.snapshot(&key).unwrap().config_options.iter()
        .find(|o|o.id=="permission_mode").unwrap().value.clone();
    assert_eq!(mode(),"acceptEdits");
    let (mut written_rx, inject_tx) = host.insert_test_session(sid).await.unwrap();
    let (sent, ()) = tokio::join!(
        driver.send_turn(&ctx,&key,json!("hello"),vec![],json!({}),None),
        async {
            for _ in 0..2 {
                let frame = written_rx.recv().await.unwrap();
                assert_eq!(frame["type"],"control_request");
                let response = if frame["request"]["subtype"] == "set_permission_mode" {
                    json!({"request_id":frame["request_id"],"subtype":"error","error":"not allowed"})
                } else {
                    assert_eq!(frame["request"]["subtype"],"set_model");
                    json!({"request_id":frame["request_id"],"subtype":"success","response":{}})
                };
                inject_tx.send(json!({"type":"control_response","response":response})).await.unwrap();
            }
        },
    );
    sent.unwrap();
    assert_eq!(written_rx.recv().await.unwrap()["type"],"user");
    let ext = store.snapshot(&key).unwrap().native_ext;
    assert!(ext["pendingConfig"]["set_model"].is_null());
    assert!(ext["pendingConfig"]["set_permission_mode"].is_null());
    assert_eq!(ext["pendingConfigRejected"]["set_permission_mode"]["error"],"not allowed");
    assert_eq!(ext["pendingConfigRejected"]["set_permission_mode"]["request"]["mode"],"plan");
    assert_eq!(mode(),"acceptEdits");
    driver.send_turn(&ctx,&key,json!("next"),vec![],json!({}),None).await.unwrap();
    assert_eq!(written_rx.recv().await.unwrap()["type"],"user");
}

#[test]
fn claude_void_effort_ack_is_not_native_observation() {
    let req=json!({"subtype":"apply_flag_settings","settings":{"effortLevel":"high"}});
    let ack=acknowledged_claude_control(&req,&json!({"subtype":"success","response":{}})).unwrap();
    assert!(ack["settings"].get("effortLevel").is_none());
    let actual=acknowledged_claude_control(&req,&json!({"subtype":"success","response":{"applied":{"effortLevel":"medium"}}})).unwrap();
    assert_eq!(actual["settings"]["effortLevel"], "medium");
}

#[test]
fn ultracode_native_toggle_keeps_effort_and_requires_native_observation() {
    let req=build_config_control_requests(&json!({"ultracode":true})).unwrap().remove(0);
    assert_eq!(req,json!({"subtype":"apply_flag_settings","settings":{"ultracode":true}}));
    let ack=acknowledged_claude_control(&req,&json!({"subtype":"success","response":{}})).unwrap();
    assert!(ack["settings"].get("ultracode").is_none());
    let observed=acknowledged_claude_control(&req,&json!({"subtype":"success","response":{"applied":{"ultracodeRequested":false,"effortLevel":"high"}}})).unwrap();
    assert_eq!(observed["settings"]["ultracode"],false);
    assert!(observed["settings"].get("effortLevel").is_none());
}
#[test]
fn unsupported_inline_audio_video_keep_the_existing_file_reference() {
    let media:Vec<_> = [("audio/mpeg","/uploads/song.mp3"), ("video/mp4","/uploads/clip.mp4")]
        .into_iter().map(|(mime,path)|SessionAttachment {
            path:path.into(),mime_type:Some(mime.into()),reference:true,base64:Some("AA==".into()),..Default::default()
        }).collect();
    let blocks=build_user_content_blocks("Inspect",&media,None);
    let text=blocks.last().unwrap()["text"].as_str().unwrap();
    assert!(text.contains("/uploads/song.mp3") && text.contains("/uploads/clip.mp4"));
    assert!(!text.contains("could not be sent"));
}

#[tokio::test]
async fn latest_claude_steer_sends_one_priority_frame_without_interrupt() {
    let (_tx, rx) = watch::channel(false);
    let host = claude_stdio::Host::new_for_test(rx);
    let sid = "73333333-6666-4666-8666-666666666667";
    let (mut written_rx, _inject_tx) = host.insert_test_session(sid).await.unwrap();
    let store = SessionStore::new();
    let driver = ClaudeDriver::new(host, store.clone());
    let ctx = DriverContext { profile: "default".into(), ..Default::default() };
    let key = SessionKey::validated("default", ProviderId::Claude, sid).unwrap();
    project_claude_stream_event(&store, &key, &json!({"type":"system","subtype":"init","claude_code_version":"2.1.358"}));
    store.apply_delta(&key, SessionDelta::RunStateChanged { run_state: RunState {
        phase: RunPhase::Running, active_turn_id: Some("old".into()), ..RunState::default()
    }});
    let reply = tokio::time::timeout(Duration::from_secs(2), driver.send_turn(&ctx,&key,json!("interrupt me"),vec![],json!({"deliveryMode":"steer","uuid":"new"}),None)).await.unwrap().unwrap();
    let frame = written_rx.recv().await.unwrap();
    assert_eq!(frame["priority"], "now");
    assert_eq!(frame["uuid"], "new");
    assert!(written_rx.try_recv().is_err());
    assert_eq!(reply["written"], true);
    assert_eq!(reply["priorityRequested"], "now");
    assert_eq!(reply["queued"], false);
    assert!(!reply["steered"].as_bool().unwrap_or(false));
    assert!(reply["interruptConfirmed"].is_null());
}
