use super::*;
use tokio::sync::watch;

#[tokio::test]
async fn acp_driver_jsonrpc_roundtrips_with_real_profile_and_history() {
    let dir = tempfile::tempdir().unwrap();
    let store = SessionStore::with_home_dir(dir.path().to_path_buf());
    let (_tx, rx) = watch::channel(false);
    let host = acp_host::Host::new(PathBuf::from("runtime-core"), rx);
    host.attach_session_store(store.clone());
    let mut stdin_rx = host.attach_test_channel("exec-1", "work", None);

    // Mock ACP stdio responder loop
    let responder_host = host.clone();
    let responder = tokio::spawn(async move {
        let mut seen = Vec::new();
        while let Some(line) = stdin_rx.recv().await {
            let frame: Value = serde_json::from_str(&line).unwrap();
            let method = frame["method"].as_str().unwrap_or("").to_owned();
            seen.push(frame.clone());
            if let Some(id) = frame.get("id").filter(|v| !v.is_null()) {
                let result = match method.as_str() {
                    "session/new" => json!({ "sessionId": "11111111-1111-1111-1111-111111111111", "configOptions": [{ "id": "thinking", "category": "reasoning", "name": "Thinking", "currentValue": true }], "availableCommands": [{ "name": "review", "description": "Review changes", "input": { "hint": "[branch]" } }] }),
                    "session/list" => json!({ "sessions": [{ "sessionId": "11111111-1111-1111-1111-111111111111", "title": "Work Chat", "cwd": "/repo" }] }),
                    "session/prompt" => {
                        // Emit a session/update notification under real profile "work"
                        responder_host.inject_stdout_for_test("exec-1", "work", &json!({
                            "jsonrpc": "2.0", "method": "session/update",
                            "params": { "sessionId": "11111111-1111-1111-1111-111111111111", "update": { "sessionUpdate": "agent_message_chunk", "messageId": "m1", "content": { "type": "text", "text": "ACP Live!" } } }
                        }).to_string());
                        json!({ "stopReason": "end_turn" })
                    }
                    "session/set_config_option" => json!({ "configOptions": [{ "id": "thinking", "category": "reasoning", "name": "Thinking", "currentValue": false }] }),
                    "session/set_mode" => json!({ "ok": true }),
                    "session/set_model" => json!({ "models": { "currentModelId": "vendor/model-canonical", "availableModels": [{ "modelId": "vendor/model-canonical", "name": "Canonical" }] } }),
                    "session/fork" => json!({ "sessionId": "22222222-2222-2222-2222-222222222222" }),
                    "session/delete" => json!({}),
                    _ => continue,
                };
                let resp = json!({ "jsonrpc": "2.0", "id": id, "result": result }).to_string();
                assert!(responder_host.inject_stdout_for_test("exec-1", "work", &resp));
                if method == "session/delete" {
                    break;
                }
            }
        }
        seen
    });

    let driver = AcpDriver::with_host(host.clone(), store.clone());
    let ctx = DriverContext { profile: "work".into(), ..Default::default() };

    // 1. session/new
    let snap = driver.create_session(&ctx, json!({ "cwd": "/repo", "executionId": "exec-1" })).await.unwrap();
    assert_eq!(snap.key.profile, "work");
    assert_eq!(snap.key.conversation_id, "11111111-1111-1111-1111-111111111111");
    assert_eq!(snap.config_options[0].value, json!(true));
    assert_eq!(snap.slash_commands.len(), 1);
    assert_eq!(snap.slash_commands[0].name, "review");
    assert_eq!(snap.slash_commands[0].argument_hint.as_deref(), Some("[branch]"));

    // 2. session/list
    let sessions = driver.list_sessions(&ctx).await.unwrap();
    assert_eq!(sessions.len(), 1);
    assert_eq!(sessions[0].title, "Work Chat");

    // 3. session/prompt with attachment + streamed update under "work" (not hardcoded "default")
    let att = SessionAttachment {
        name: "doc.pdf".into(),
        mime_type: Some("application/pdf".into()),
        base64: Some(BASE64.encode(b"%PDF-1.4")),
        ..Default::default()
    };
    let prompt_res = driver.send_turn(&ctx, &snap.key, json!("Inspect PDF"), vec![att], json!({}), Some(5000)).await.unwrap();
    assert_eq!(prompt_res["stopReason"], "end_turn");
    assert_eq!(store.snapshot(&snap.key).unwrap().messages[0].text, "ACP Live!");
    assert!(store.snapshot(&SessionKey::validated("default", ProviderId::Acp, &snap.key.conversation_id).unwrap()).is_none());

    // 4. Inbound permission request -> respond_approval sends JSON-RPC response
    host.inject_stdout_for_test("exec-1", "work", &json!({
        "jsonrpc": "2.0", "id": "perm-7", "method": "session/request_permission",
        "params": { "sessionId": snap.key.conversation_id, "toolCall": { "title": "Run cargo" } }
    }).to_string());
    assert_eq!(store.snapshot(&snap.key).unwrap().pending_approvals.len(), 1);
    driver.respond_approval(&ctx, &snap.key, "perm-7", Some(json!({ "optionId": "allow_once" })), None).await.unwrap();
    assert!(store.snapshot(&snap.key).unwrap().pending_approvals.is_empty());

    // 5. set_config + fork + cancel + rename/archive + delete
    driver.set_config(&ctx, &snap.key, json!({ "configId": "thinking", "value": false, "modeId": "architect" })).await.unwrap();
    assert_eq!(store.snapshot(&snap.key).unwrap().native_ext["currentMode"], "architect");
    driver.set_config(&ctx, &snap.key, json!({ "modelId": "vendor/model" })).await.unwrap();
    assert_eq!(store.snapshot(&snap.key).unwrap().native_ext["models"]["currentModelId"], "vendor/model-canonical");
    let forked = driver.fork_session(&ctx, &snap.key, json!({ "cwd": "/repo", "agyForkStep": "step-42" })).await.unwrap();
    assert_eq!(forked.key.conversation_id, "22222222-2222-2222-2222-222222222222");
    driver.cancel_turn(&ctx, &snap.key).await.unwrap();
    driver.rename_session(&ctx, &snap.key, "Renamed".into()).await.unwrap();
    driver.archive_session(&ctx, &snap.key, true).await.unwrap();
    driver.delete_session(&ctx, &snap.key).await.unwrap();

    drop(driver);
    drop(host);
    let seen = responder.await.unwrap();
    assert!(seen.iter().any(|f| f["method"] == "session/prompt" && f["params"]["prompt"][1]["resource"]["blob"].is_string()));
    assert!(seen.iter().any(|f| f["id"] == "perm-7" && f["result"]["outcome"]["optionId"] == "allow_once"));
    assert!(seen.iter().any(|f| f["method"] == "session/cancel"));
    assert!(seen.iter().any(|f| f["method"] == "session/set_model"
        && f["params"]["modelId"] == "vendor/model"
        && f["params"]["sessionId"] == "11111111-1111-1111-1111-111111111111"));
    assert!(seen.iter().any(|f| f["method"] == "session/fork" && f["params"]["_meta"]["jetbrains"]["air"]["fork"]["messageId"] == "step-42"));
}

#[tokio::test]
async fn acp_permission_requests_are_isolated_per_stdio_execution() {
    let store = SessionStore::new();
    let (_tx, rx) = watch::channel(false);
    let host = acp_host::Host::new(PathBuf::from("runtime-core"), rx);
    host.attach_session_store(store.clone());
    let mut one = host.attach_test_channel("one", "work", Some("session-one"));
    let mut two = host.attach_test_channel("two", "work", Some("session-two"));
    let ctx = DriverContext { profile: "work".into(), ..Default::default() };
    let driver = AcpDriver::with_host(host.clone(), store.clone());
    let a = SessionKey::validated("work", ProviderId::Acp, "session-one").unwrap();
    let b = SessionKey::validated("work", ProviderId::Acp, "session-two").unwrap();

    for (execution, key) in [("one", &a), ("two", &b)] {
        host.inject_stdout_for_test(execution, "work", &json!({
            "jsonrpc": "2.0", "id": 7, "method": "session/request_permission",
            "params": { "sessionId": key.conversation_id, "toolCall": { "title": "Read fixture" } }
        }).to_string());
        assert_eq!(store.snapshot(key).unwrap().pending_approvals.len(), 1);
    }
    host.inject_stdout_for_test("one", "work", &json!({
        "jsonrpc": "2.0", "method": "$/cancel_request", "params": { "requestId": 7 }
    }).to_string());
    assert!(store.snapshot(&a).unwrap().pending_approvals.is_empty());
    assert_eq!(store.snapshot(&b).unwrap().pending_approvals.len(), 1);
    assert!(driver.respond_approval(&ctx, &a, "7", None, None).await.is_err());
    assert!(one.try_recv().is_err());
    driver.respond_approval(&ctx, &b, "7", Some(json!({ "optionId": "native-option" })), None).await.unwrap();
    let line = two.try_recv().unwrap();
    let sent: Value = serde_json::from_str(&line).unwrap();
    assert_eq!(sent["result"]["outcome"]["optionId"], "native-option");
    assert!(store.snapshot(&b).unwrap().pending_approvals.is_empty());
}

#[tokio::test]
async fn acp_driver_rejects_dispatch_without_host_no_fake_stub() {
    let store = SessionStore::new();
    let driver = AcpDriver::new(store);
    let ctx = DriverContext { profile: "default".into(), ..Default::default() };
    let key = SessionKey::validated("default", ProviderId::Acp, "s1").unwrap();
    assert!(driver.send_turn(&ctx, &key, json!("hi"), vec![], json!({}), None).await.is_err());
    assert!(driver.cancel_turn(&ctx, &key).await.is_err());
}

#[tokio::test]
async fn cold_acp_resume_reuses_registered_native_owner_and_reports_no_fake_session() {
    let store = SessionStore::new();
    let (_tx, rx) = watch::channel(false);
    let host = acp_host::Host::new(PathBuf::from("runtime-core"), rx);
    host.attach_session_store(store.clone());
    let ctx = DriverContext { profile: "work".into(), ..Default::default() };
    let driver = AcpDriver::with_host(host.clone(), store.clone());
    let key = SessionKey::validated("work", ProviderId::Acp, "saved-session").unwrap();
    store.apply_delta(&key, SessionDelta::NativeExtPatched {
        patch: json!({"cwd":"/project","acpProvider":"custom-a","runtimeId":"app:linux:debian","executionId":"old"}),
    });
    let error = driver.resume_session(&ctx, &key, json!({"ensureConnected":true})).await.unwrap_err();
    assert_eq!(error.outcome, Some("notConnected"));
    let mut wrong = host.attach_ready_native_fixture("wrong", "work", "app:linux:ubuntu", "custom-a", "/project");
    assert!(driver.resume_session(&ctx, &key, json!({"ensureConnected":true,"executionId":"wrong"})).await.is_err());
    assert!(wrong.try_recv().is_err());

    let mut process = host.attach_ready_native_fixture("ready", "work", "app:linux:debian", "custom-a", "/project");
    let (resumed, rpc) = tokio::join!(
        driver.resume_session(&ctx, &key, json!({"ensureConnected":true,"executionId":"ready"})),
        async {
            let line = process.recv().await.unwrap();
            let req = serde_json::from_str::<Value>(&line).unwrap();
            assert_eq!(req["method"], "session/load");
            assert_eq!(req["params"]["sessionId"], "saved-session");
            assert_eq!(req["params"]["cwd"], "/project");
            host.inject_stdout_for_test("ready", "work", &json!({
                "jsonrpc":"2.0", "id":req["id"],"result":{"models":{"currentModelId":"ready-model"}},
            }).to_string());
        }
    );
    let _ = rpc;
    let snap = resumed.unwrap();
    assert_eq!(snap.native_ext["executionId"], "ready");
    assert_eq!(snap.native_ext["models"]["currentModelId"], "ready-model");
    let warm = driver.resume_session(&ctx, &key, json!({"ensureConnected":true})).await.unwrap();
    assert_eq!(warm.key, key);
    assert!(process.try_recv().is_err());
}

#[test]
fn projects_acp_v2_config_id_boolean_and_grouped_select_options() {
    let store = SessionStore::new();
    let key = SessionKey::validated("work", ProviderId::Acp, "acp-v2-cfg").unwrap();
    project_acp_update(
        &store,
        &key,
        &json!({
            "sessionUpdate": "config_option_update",
            "configOptions": [
                {
                    "configId": "model",
                    "name": "Model",
                    "description": "Primary reasoning model",
                    "category": "model",
                    "type": "select",
                    "currentValue": "claude-opus-4-6",
                    "options": [
                        {
                            "groupId": "anthropic",
                            "name": "Anthropic",
                            "options": [
                                { "value": "claude-opus-4-6", "name": "Claude Opus 4.6" }
                            ]
                        }
                    ]
                },
                {
                    "configId": "fast_mode",
                    "name": "Fast Mode",
                    "description": "Prioritize lower response latency",
                    "category": "speed",
                    "type": "boolean",
                    "currentValue": true
                }
            ]
        }),
    );
    let snap = store.snapshot(&key).unwrap();
    assert_eq!(snap.config_options.len(), 2);
    assert_eq!(snap.config_options[0].id, "model");
    assert_eq!(snap.config_options[0].description.as_deref(), Some("Primary reasoning model"));
    assert_eq!(snap.config_options[0].control_type.as_deref(), Some("select"));
    assert_eq!(snap.config_options[1].id, "fast_mode");
    assert_eq!(snap.config_options[1].control_type.as_deref(), Some("boolean"));
    assert_eq!(snap.config_options[1].value, json!(true));
}

#[test]
fn acp_plan_operations_project_legacy_items_markdown_and_removal() {
    let store = SessionStore::new();
    let key = SessionKey::validated("default", ProviderId::Acp, "acp-plans").unwrap();
    project_acp_update(
        &store,
        &key,
        &json!({
            "sessionUpdate": "plan",
            "entries": [
                { "content": "Audit schema", "priority": "high", "status": "completed" }
            ]
        }),
    );
    project_acp_update(
        &store,
        &key,
        &json!({
            "sessionUpdate": "plan_update",
            "plan": {
                "type": "items",
                "planId": "plan-1",
                "entries": [
                    { "content": "Implement Wave 8", "priority": "high", "status": "in_progress" },
                    { "content": "Run contract tests", "priority": "medium", "status": "pending" }
                ]
            }
        }),
    );
    project_acp_update(
        &store,
        &key,
        &json!({
            "sessionUpdate": "plan_update",
            "plan": {
                "type": "markdown",
                "planId": "design-doc",
                "content": "## Steps\n- [x] Typed plans",
                "path": "/repo/PLAN.md"
            }
        }),
    );
    let snap = store.snapshot(&key).unwrap();
    assert_eq!(snap.plans.len(), 3);
    assert_eq!(snap.plans[0].plan_id, "default");
    assert_eq!(snap.plans[1].plan_id, "plan-1");
    assert_eq!(snap.plans[1].entries.len(), 2);
    assert_eq!(snap.plans[1].entries[0].status, "in_progress");
    assert_eq!(snap.plans[2].kind, "markdown");
    assert_eq!(snap.plans[2].path.as_deref(), Some("/repo/PLAN.md"));

    project_acp_update(
        &store,
        &key,
        &json!({ "sessionUpdate": "plan_removed", "planId": "plan-1" }),
    );
    let after = store.snapshot(&key).unwrap();
    assert_eq!(after.plans.len(), 2);
    assert!(after.plans.iter().all(|p| p.plan_id != "plan-1"));
}
