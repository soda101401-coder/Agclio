use super::*;
use tokio::sync::watch;

#[tokio::test]
async fn acp_account_button_uses_only_the_advertised_method_of_the_same_native_owner() {
    let store = SessionStore::new();
    let (_tx, rx) = watch::channel(false);
    let host = acp_host::Host::new(PathBuf::from("runtime-core"), rx);
    let mut wire = host.attach_ready_native_fixture("owner", "work", "android:linux", "provider", "/repo");
    host.seed_test_native_auth_negotiation("work", "owner", json!({"authMethods":[
        {"id":"native-login","name":"Agent sign-in"},
        {"id":"terminal-only","name":"Interactive","type":"terminal","args":["--login"]},
        {"id":"unknown","name":"Unknown","type":"extension"},
        {"id":"malformed","name":"Malformed","type":true}
    ]}));
    let driver = AcpDriver::with_host(host.clone(), store);
    let ctx = DriverContext { profile:"work".into(), runtime_id:Some("android:linux".into()), ..Default::default() };
    let login = |id: &str| json!({"providerId":"provider","cwd":"/repo","executionId":"owner","methodId":id});
    let directory = driver.auth_action(&ctx, "methods", json!({"providerId":"provider","cwd":"/repo"})).await.unwrap();
    assert_eq!(directory["executionId"], "owner");
    assert_eq!(directory["methods"].as_array().unwrap().len(), 1);
    assert_eq!(directory["methods"][0]["id"], "native-login");
    assert!(directory["state"].is_null());
    assert!(driver.auth_action(&ctx, "authenticate", login("terminal-only")).await.is_err());
    assert!(driver.auth_action(&ctx, "authenticate", login("unadvertised")).await.is_err());
    let other = DriverContext { profile:"personal".into(), ..ctx.clone() };
    assert!(driver.auth_action(&other, "authenticate", login("native-login")).await.is_err());
    assert!(wire.try_recv().is_err());
    let (result, ()) = tokio::join!(driver.auth_action(&ctx, "authenticate", login("native-login")), async {
        let frame: Value = serde_json::from_str(&wire.recv().await.unwrap()).unwrap();
        assert_eq!(frame["method"], "authenticate");
        assert_eq!(frame["params"], json!({"methodId":"native-login"}));
        assert!(host.inject_stdout_for_test("owner", "work", &json!({
            "jsonrpc":"2.0","id":frame["id"],"result":{}
        }).to_string()));
    });
    let result = result.unwrap();
    assert_eq!(result["accepted"], true);
    assert_eq!(result["state"], "authenticated", "ACP v1 authenticate returning empty object confirms sign-in");
    assert!(wire.try_recv().is_err(), "do not send optional auth/status to this provider");
}

#[tokio::test]
async fn acp_auth_recycle_stops_matching_provider_executions_only() {
    let store = SessionStore::new();
    let (_tx, rx) = watch::channel(false);
    let host = acp_host::Host::new(PathBuf::from("runtime-core"), rx);
    let _w1 = host.attach_ready_native_fixture("exec-target", "work", "android:linux", "gemini", "/repo");
    let _w2 = host.attach_ready_native_fixture("exec-other-provider", "work", "android:linux", "qwen", "/repo");
    let _w3 = host.attach_ready_native_fixture("exec-other-profile", "personal", "android:linux", "gemini", "/repo");
    let driver = AcpDriver::with_host(host.clone(), store);
    let ctx = DriverContext { profile: "work".into(), runtime_id: Some("android:linux".into()), ..Default::default() };

    let recycled = driver.auth_action(&ctx, "recycle", json!({"providerId": "gemini"})).await.unwrap();
    assert_eq!(recycled["recycled"], 1);
    assert!(host.native_ready_execution("work", "android:linux", "gemini", "/repo").is_err());
    assert_eq!(host.native_ready_execution("work", "android:linux", "qwen", "/repo").unwrap(), "exec-other-provider");
    assert_eq!(host.native_ready_execution("personal", "android:linux", "gemini", "/repo").unwrap(), "exec-other-profile");
}

#[tokio::test]
async fn acp_multi_provider_auth_catalog_tracks_each_engine_independently() {
    let catalog = crate::session_runtime::auth_catalog::AuthCatalog::new();
    let (_tx, rx) = watch::channel(false);
    let host = acp_host::Host::new(PathBuf::from("runtime-core"), rx);
    host.attach_auth_catalog(catalog.clone());
    let _w1 = host.attach_ready_native_fixture("exec-gemini", "work", "android:linux", "gemini", "/repo");
    let _w2 = host.attach_ready_native_fixture("exec-qwen", "work", "android:linux", "qwen", "/repo");

    host.record_acp_auth_status("work", "exec-gemini", &json!({
        "state": "authenticated",
        "accounts": [{ "label": "alice@gmail.com", "active": true }]
    }), None);
    host.record_acp_auth_status("work", "exec-qwen", &json!({
        "state": "unauthenticated"
    }), None);

    let row = catalog.get("work", ProviderId::Acp).unwrap();
    // Unscoped top-level ACP phase stays Unknown with multiple live engines...
    assert_eq!(row.phase, crate::session_runtime::auth_catalog::AuthPhase::Unknown);
    // ...while each engine keeps its own exact status in nativeExt.acpProviders.
    let providers = row.native_ext.get("acpProviders").and_then(Value::as_object).unwrap();
    assert_eq!(providers["gemini"]["phase"], "signedIn");
    assert_eq!(providers["gemini"]["accountLabel"], "alice@gmail.com");
    assert_eq!(providers["qwen"]["phase"], "signedOut");
    assert_eq!(providers["qwen"]["needsLogin"], true);
}

#[tokio::test]
async fn acp_auth_status_notification_supersedes_stale_query_generation() {
    let catalog = crate::session_runtime::auth_catalog::AuthCatalog::new();
    let (_tx, rx) = watch::channel(false);
    let host = acp_host::Host::new(PathBuf::from("runtime-core"), rx);
    host.attach_auth_catalog(catalog.clone());
    let _w1 = host.attach_ready_native_fixture("exec-gemini", "work", "android:linux", "gemini", "/repo");

    let stale_gen = host.acp_auth_generation("work", "exec-gemini");
    // Unsolicited notification arrives first and bumps generation.
    host.record_acp_auth_status("work", "exec-gemini", &json!({
        "state": "authenticated",
        "accounts": [{ "label": "fresh@gmail.com", "active": true }]
    }), None);
    // Stale in-flight auth/status query finishes later with older state — must be ignored.
    host.record_acp_auth_status_if_generation("work", "exec-gemini", stale_gen, &json!({
        "state": "unauthenticated"
    }), None);

    let row = catalog.get("work", ProviderId::Acp).unwrap();
    assert_eq!(row.phase, crate::session_runtime::auth_catalog::AuthPhase::SignedIn);
    assert_eq!(row.native_ext["acpProviders"]["gemini"]["accountLabel"], "fresh@gmail.com");
}

#[tokio::test]
async fn acp_auth_methods_exposes_terminal_methods_and_recycle_clears_needs_login() {
    let store = SessionStore::new();
    let catalog = crate::session_runtime::auth_catalog::AuthCatalog::new();
    let (_tx, rx) = watch::channel(false);
    let host = acp_host::Host::new(PathBuf::from("runtime-core"), rx);
    host.attach_auth_catalog(catalog.clone());
    let _wire = host.attach_ready_native_fixture("owner", "work", "android:linux", "gemini", "/repo");
    host.seed_test_native_auth_negotiation("work", "owner", json!({"authMethods":[
        {"id":"oauth-personal","name":"Google OAuth"},
        {"id":"terminal-login","name":"Terminal sign-in","type":"terminal","args":["auth","login"]}
    ]}));
    host.record_acp_auth_required("work", "owner", "Login required");
    assert_eq!(catalog.get("work", ProviderId::Acp).unwrap().native_ext["acpProviders"]["gemini"]["needsLogin"], true);

    let driver = AcpDriver::with_host(host.clone(), store);
    let ctx = DriverContext { profile: "work".into(), runtime_id: Some("android:linux".into()), ..Default::default() };
    let directory = driver.auth_action(&ctx, "methods", json!({"providerId":"gemini","cwd":"/repo"})).await.unwrap();
    assert_eq!(directory["methods"].as_array().unwrap().len(), 1);
    assert_eq!(directory["methods"][0]["id"], "oauth-personal");
    let terminal = directory["terminalMethods"].as_array().unwrap();
    assert_eq!(terminal.len(), 1);
    assert_eq!(terminal[0]["id"], "terminal-login");
    assert_eq!(terminal[0]["args"], json!(["auth", "login"]));

    driver.auth_action(&ctx, "recycle", json!({"providerId":"gemini"})).await.unwrap();
    let after = catalog.get("work", ProviderId::Acp).unwrap();
    assert_eq!(after.native_ext["acpProviders"]["gemini"]["needsLogin"], false);
    assert!(after.native_ext["acpProviders"]["gemini"]["error"].is_null());
}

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
                    "session/new" => json!({ "sessionId": "11111111-1111-1111-1111-111111111111", "configOptions": [{ "id": "thinking", "category": "reasoning", "name": "Thinking", "currentValue": true }], "availableCommands": [{ "name": "review", "description": "Review changes", "input": { "hint": "[branch]" } }], "modes": {"currentModeId":"default","availableModes":[{"id":"default","name":"Default"},{"id":"architect","name":"Architect"}] } }),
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
                    "session/close" | "session/delete" => json!({}),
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
    let legacy_mode = acp_catalog(&snap).config_options.into_iter().find(|option| option.id=="session/set_mode").unwrap();
    assert_eq!(legacy_mode.value, "default");
    assert_eq!(legacy_mode.choices[1]["value"], "architect");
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
        "params": { "sessionId": snap.key.conversation_id, "toolCall": { "title": "Run cargo" }, "options": [{"optionId":"allow_once","name":"Allow once","kind":"allow_once"}] }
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
    // Successful native close releases the session route. Deleting it without
    // a route may not guess an execution, even if the profile has just one.
    assert!(driver.delete_session(&ctx, &snap.key).await.is_err());
    let owner = DriverContext { instance_id: Some("exec-1".into()), ..ctx.clone() };
    driver.delete_session(&owner, &snap.key).await.unwrap();

    drop(driver);
    drop(host);
    let seen = responder.await.unwrap();
    assert!(seen.iter().any(|f| f["method"] == "session/prompt" && f["params"]["prompt"][1]["resource"]["blob"].is_string()));
    assert!(seen.iter().any(|f| f["id"] == "perm-7" && f["result"]["outcome"]["optionId"] == "allow_once"));
    assert!(seen.iter().any(|f| f["method"] == "session/cancel"));
    assert!(seen.iter().any(|f| f["method"] == "session/close"));
    assert!(seen.iter().any(|f| f["method"] == "session/set_mode"
        && f["params"]["modeId"] == "architect"
        && f["params"]["sessionId"] == "11111111-1111-1111-1111-111111111111"));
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
            "params": { "sessionId": key.conversation_id, "toolCall": { "title": "Read fixture" }, "options": [{"optionId":"native-option","name":"Allow once","kind":"allow_once"}] }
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
    assert!(driver.respond_approval(&ctx, &b, "7", Some(json!({ "choiceId": "unadvertised" })), None).await.is_err());
    assert!(two.try_recv().is_err());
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
    host.seed_fixture_restore_modes("ready", "work", json!({"protocolVersion":1,"agentCapabilities":{"loadSession":true,"sessionCapabilities":{"resume":{}}}}));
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
    // Focus and an explicitly pinned connection both read the already active owner.
    // The old implementation issued session/load again here.
    for params in [json!({}), json!({"ensureConnected":true,"executionId":"ready"})] {
        let actual = tokio::time::timeout(std::time::Duration::from_secs(1), driver.resume_session(&ctx, &key, params)).await.unwrap().unwrap();
        assert_eq!(actual.key, key);
        assert!(process.try_recv().is_err());
    }
    store.apply_delta(&key, SessionDelta::MessageAppend { message_id:"existing".into(), role:"assistant".into(), turn_id:None, delta:"retained".into() });
    let (updated, ()) = tokio::join!(
        driver.resume_session(&ctx, &key, json!({"ensureConnected":true,"executionId":"ready","mcpServers":[]})),
        async {
            let line = process.recv().await.unwrap();
            let req: Value = serde_json::from_str(&line).unwrap();
            assert_eq!(req["method"], "session/resume");
            assert_eq!(req["params"]["mcpServers"], json!([]));
            host.inject_stdout_for_test("ready","work",&json!({"jsonrpc":"2.0","id":req["id"],"result":{}}).to_string());
        }
    );
    let updated = updated.unwrap();
    assert_eq!(updated.messages.iter().find(|row| row.id == "existing").unwrap().text, "retained");
}

#[tokio::test]
async fn acp_load_error_after_route_notification_does_not_confirm_setup() {
    let store = SessionStore::new();
    let (_tx, rx) = watch::channel(false);
    let host = acp_host::Host::new(PathBuf::from("runtime-core"), rx);
    host.attach_session_store(store.clone());
    let ctx = DriverContext { profile:"work".into(), ..Default::default() };
    let driver = AcpDriver::with_host(host.clone(),store.clone());
    let key = SessionKey::validated("work",ProviderId::Acp,"partial-setup").unwrap();
    store.apply_delta(&key, SessionDelta::NativeExtPatched {patch:json!({"cwd":"/project","acpProvider":"custom-a","runtimeId":"app:linux:debian","executionId":"old"})});
    let mut process = host.attach_ready_native_fixture("ready","work","app:linux:debian","custom-a","/project");
    let (failed, ()) = tokio::join!(
        driver.resume_session(&ctx,&key,json!({"ensureConnected":true,"executionId":"ready"})),
        async {
            let req: Value = serde_json::from_str(&process.recv().await.unwrap()).unwrap();
            host.inject_stdout_for_test("ready","work",&json!({"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"partial-setup","update":{"sessionUpdate":"available_commands_update","availableCommands":[]}}}).to_string());
            host.inject_stdout_for_test("ready","work",&json!({"jsonrpc":"2.0","id":req["id"],"error":{"code":-32601,"message":"unsupported"}}).to_string());
        }
    );
    assert!(failed.is_err());
    assert!(host.has_live_session("work","partial-setup"));
    assert_eq!(host.confirmed_session_execution("work","partial-setup"),None);
    assert!(process.try_recv().is_err(), "must not probe unadvertised session/resume");
    let (recovered, ()) = tokio::join!(
        driver.resume_session(&ctx,&key,json!({"ensureConnected":true})),
        async {
            let req: Value = serde_json::from_str(&process.recv().await.unwrap()).unwrap();
            assert_eq!(req["method"],"session/load");
            host.inject_stdout_for_test("ready","work",&json!({"jsonrpc":"2.0","id":req["id"],"result":{}}).to_string());
        }
    );
    assert!(recovered.is_ok());
    assert_eq!(host.confirmed_session_execution("work","partial-setup").as_deref(),Some("ready"));
    // Retain another route so closing this receipt does not stop its whole process.
    assert!(host.register_session_route("work","other","ready"));
    host.release_session_route("work","partial-setup");
    assert!(host.register_session_route("work","partial-setup","ready"));
    assert_eq!(host.confirmed_session_execution("work","partial-setup"),None);
    assert_eq!(host.confirmed_session_execution("other","partial-setup"),None);
}

#[tokio::test]
async fn acp_resume_only_agent_uses_advertised_v1_method() {
    let store = SessionStore::new();
    let (_tx, rx) = watch::channel(false);
    let host = acp_host::Host::new(PathBuf::from("runtime-core"), rx);
    host.attach_session_store(store.clone());
    let ctx = DriverContext {profile:"work".into(),..Default::default()};
    let driver = AcpDriver::with_host(host.clone(),store.clone());
    let key = SessionKey::validated("work",ProviderId::Acp,"resume-only").unwrap();
    store.apply_delta(&key,SessionDelta::NativeExtPatched {patch:json!({"cwd":"/project","acpProvider":"custom-a","runtimeId":"app:linux:debian","executionId":"old"})});
    let mut process = host.attach_ready_native_fixture("ready","work","app:linux:debian","custom-a","/project");
    host.seed_fixture_restore_modes("ready","work",json!({"protocolVersion":1,"agentCapabilities":{"sessionCapabilities":{"resume":{}}}}));
    let (resumed, ()) = tokio::join!(
        driver.resume_session(&ctx,&key,json!({"ensureConnected":true,"executionId":"ready"})),
        async {
            let req: Value = serde_json::from_str(&process.recv().await.unwrap()).unwrap();
            assert_eq!(req["method"],"session/resume");
            host.inject_stdout_for_test("ready","work",&json!({"jsonrpc":"2.0","id":req["id"],"result":{}}).to_string());
        }
    );
    let snap=resumed.unwrap();
    assert!(snap.messages.is_empty(), "nonreplay capability does not manufacture missing history");
    assert_eq!(snap.native_ext["executionId"],"ready");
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


#[tokio::test]
async fn acp_auth_status_updates_and_auth_required_sync_auth_catalog() {
    use crate::session_runtime::auth_catalog::{AuthCatalog, AuthPhase};

    let store = SessionStore::new();
    let catalog = AuthCatalog::new();
    let (_tx, rx) = watch::channel(false);
    let host = acp_host::Host::new(PathBuf::from("runtime-core"), rx);
    host.attach_session_store(store.clone());
    host.attach_auth_catalog(catalog.clone());
    let mut stdin_rx = host.attach_test_channel("exec-auth", "work", None);

    // 1. Standard auth/status_update notification -> SignedIn with active account display info
    assert!(host.inject_stdout_for_test("exec-auth", "work", &json!({
        "jsonrpc": "2.0",
        "method": "auth/status_update",
        "params": {
            "state": "authenticated",
            "accounts": [
                { "label": "Fallback Key", "active": false },
                { "label": "Claude Max", "email": "dev@example.com", "active": true }
            ]
        }
    }).to_string()));
    let signed_in = catalog.get("work", ProviderId::Acp).unwrap();
    assert_eq!(signed_in.phase, AuthPhase::SignedIn);
    assert_eq!(signed_in.account_label.as_deref(), Some("Claude Max"));
    assert_eq!(signed_in.email.as_deref(), Some("dev@example.com"));
    assert_eq!(signed_in.native_ext["needsLogin"], false);

    // 2. Unauthenticated overrides accounts (spec: state decides, not accounts)
    assert!(host.inject_stdout_for_test("exec-auth", "work", &json!({
        "jsonrpc": "2.0",
        "method": "_auth/status_update",
        "params": {
            "state": "unauthenticated",
            "accounts": [{ "label": "Stale", "active": true }]
        }
    }).to_string()));
    let signed_out = catalog.get("work", ProviderId::Acp).unwrap();
    assert_eq!(signed_out.phase, AuthPhase::SignedOut);
    assert!(signed_out.account_label.is_none());
    assert_eq!(signed_out.native_ext["needsLogin"], true);

    // 3. Unknown / unrecognized state -> AuthPhase::Unknown
    assert!(host.inject_stdout_for_test("exec-auth", "work", &json!({
        "jsonrpc": "2.0",
        "method": "auth/status_update",
        "params": { "state": "future_vendor_state" }
    }).to_string()));
    assert_eq!(catalog.get("work", ProviderId::Acp).unwrap().phase, AuthPhase::Unknown);

    // 4. RPC -32000 (ERR_AUTH_REQUIRED) on session/new marks SignedOut + needsLogin
    let responder_host = host.clone();
    let responder = tokio::spawn(async move {
        while let Some(line) = stdin_rx.recv().await {
            let frame: Value = serde_json::from_str(&line).unwrap();
            let id = frame["id"].clone();
            let method = frame["method"].as_str().unwrap_or("");
            let resp = match method {
                "session/new" => json!({
                    "jsonrpc": "2.0", "id": id,
                    "error": { "code": -32000, "message": "Sign in required" }
                }),
                "auth/status" => json!({
                    "jsonrpc": "2.0", "id": id,
                    "result": { "state": "not_required" }
                }),
                "logout" => json!({
                    "jsonrpc": "2.0", "id": id,
                    "result": {}
                }),
                _ => continue,
            };
            assert!(responder_host.inject_stdout_for_test("exec-auth", "work", &resp.to_string()));
            if method == "logout" {
                break;
            }
        }
    });

    let driver = AcpDriver::with_host(host.clone(), store.clone());
    let ctx = DriverContext { profile: "work".into(), instance_id: Some("exec-auth".into()), ..Default::default() };
    let err = driver.create_session(&ctx, json!({ "cwd": "/repo", "executionId": "exec-auth" })).await.unwrap_err();
    assert!(err.message.contains("-32000"));
    let after_err = catalog.get("work", ProviderId::Acp).unwrap();
    assert_eq!(after_err.phase, AuthPhase::SignedOut);
    assert_eq!(after_err.error.as_deref(), Some("Sign in required"));

    // 5. native_action("auth_status") and native_action("logout") sync catalog
    let key = SessionKey::validated("work", ProviderId::Acp, "auth-probe").unwrap();
    driver.native_action(&ctx, &key, "auth_status", json!({ "executionId": "exec-auth" })).await.unwrap();
    assert_eq!(catalog.get("work", ProviderId::Acp).unwrap().phase, AuthPhase::SignedIn);

    driver.native_action(&ctx, &key, "logout", json!({ "executionId": "exec-auth" })).await.unwrap();
    let signed_out = catalog.get("work", ProviderId::Acp).unwrap();
    assert_eq!(signed_out.phase, AuthPhase::SignedOut);
    assert!(signed_out.native_ext.get("accounts").is_none());

    let _other = host.attach_test_channel("other-engine", "work", None);
    let _separate = host.attach_test_channel("separate-profile", "personal", None);
    host.record_acp_auth_status("work", "other-engine", &json!({ "state": "authenticated" }), None);
    assert_eq!(catalog.get("work", ProviderId::Acp).unwrap().phase, AuthPhase::Unknown);
    host.record_acp_auth_status("work", "separate-profile", &json!({ "state": "unauthenticated" }), None);
    assert!(catalog.get("personal", ProviderId::Acp).is_none());
    host.record_acp_auth_status("personal", "separate-profile", &json!({ "state": "authenticated" }), None);
    assert_eq!(catalog.get("personal", ProviderId::Acp).unwrap().phase, AuthPhase::SignedIn);

    drop(driver);
    drop(host);
    responder.await.unwrap();
}

#[tokio::test]
async fn acp_user_cancel_answers_pending_own_permission_before_native_turn_finishes() {
    let store = SessionStore::new();
    let (_shutdown, receiver) = watch::channel(false);
    let host = acp_host::Host::new(PathBuf::from("runtime-core"), receiver);
    host.attach_session_store(store.clone());
    let mut wire = host.attach_test_channel("owner", "work", Some("active"));
    let mut foreign_wire = host.attach_test_channel("other-owner", "work", Some("other"));
    let driver = AcpDriver::with_host(host.clone(), store.clone());
    let ctx = DriverContext { profile: "work".into(), ..Default::default() };
    let active = SessionKey::validated("work", ProviderId::Acp, "active").unwrap();
    let sibling = SessionKey::validated("work", ProviderId::Acp, "sibling").unwrap();
    let other = SessionKey::validated("work", ProviderId::Acp, "other").unwrap();
    let request_permission = |execution, session, id: Value| {
        host.inject_stdout_for_test(execution, "work", &json!({
            "jsonrpc":"2.0", "method":"session/request_permission", "id":id,
            "params":{"sessionId":session,"toolCall":{"title":"fixture read"},
                      "options":[{"optionId":"allow","name":"Allow","kind":"allow_once"}]}
        }).to_string());
    };
    let (result, ()) = tokio::join!(
        driver.send_turn(&ctx, &active, json!("start"), vec![], json!({}), Some(5000)),
        async {
            let prompt: Value = serde_json::from_str(&wire.recv().await.unwrap()).unwrap();
            assert_eq!(prompt["method"], "session/prompt");
            request_permission("owner", "active", json!(7));
            request_permission("owner", "sibling", json!("sibling-permission"));
            request_permission("other-owner", "other", json!(7));
            assert_eq!(store.snapshot(&active).unwrap().pending_approvals.len(), 1);
            let receipt = driver.cancel_turn(&ctx, &active).await.unwrap();
            assert_eq!(receipt["cancelRequested"], true);
            let first: Value = serde_json::from_str(&wire.try_recv().unwrap()).unwrap();
            assert_eq!(first["method"], "session/cancel");
            assert_eq!(first["params"]["sessionId"], "active");
            let answer: Value = serde_json::from_str(&wire.try_recv().expect(
                "stopping an ACP turn must reply to its pending permission over the same wire"
            )).unwrap();
            assert_eq!(answer, json!({"jsonrpc":"2.0","id":7,"result":{"outcome":{"outcome":"cancelled"}}}));
            assert!(wire.try_recv().is_err());
            assert!(foreign_wire.try_recv().is_err());
            let active_state = store.snapshot(&active).unwrap();
            assert_eq!(active_state.run_state.phase, RunPhase::Cancelling);
            assert!(active_state.pending_approvals.is_empty());
            assert_eq!(store.snapshot(&sibling).unwrap().pending_approvals[0].request_id, "sibling-permission");
            assert_eq!(store.snapshot(&other).unwrap().pending_approvals[0].request_id, "7");
            assert!(driver.respond_approval(&ctx, &active, "7", Some(json!({"optionId":"allow"})), None).await.is_err());
            request_permission("owner", "active", json!("late-permission"));
            let late: Value = serde_json::from_str(&wire.try_recv().expect(
                "a permission already in flight on the same turn must also receive cancellation"
            )).unwrap();
            assert_eq!(late, json!({"jsonrpc":"2.0","id":"late-permission","result":{"outcome":{"outcome":"cancelled"}}}));
            assert!(store.snapshot(&active).unwrap().pending_approvals.is_empty());
            // The agent deliberately waits until the client answers permission before ending.
            host.inject_stdout_for_test("owner", "work", &json!({
                "jsonrpc":"2.0", "id":prompt["id"], "result":{"stopReason":"cancelled"},
            }).to_string());
        },
    );
    assert_eq!(result.unwrap()["stopReason"], "cancelled");
    let snapshot = store.snapshot(&active).unwrap();
    assert_eq!(snapshot.run_state.phase, RunPhase::Idle);
    assert_eq!(snapshot.native_ext["lastPromptResult"]["stopReason"], "cancelled");
    assert!(snapshot.native_ext["lastPromptResult"]["turnId"].is_string());
}

#[tokio::test]
async fn acp_auth_status_notifications_and_err_auth_required_sync_auth_catalog() {
    use crate::session_runtime::auth_catalog::{AuthCatalog, AuthPhase};

    let store = SessionStore::new();
    let catalog = AuthCatalog::new();
    let (_shutdown, rx) = watch::channel(false);
    let host = acp_host::Host::new(PathBuf::from("runtime-core"), rx);
    host.attach_session_store(store.clone());
    host.attach_auth_catalog(catalog.clone());
    let mut wire = host.attach_test_channel("auth-exec", "work", Some("sess-auth"));
    let driver = AcpDriver::with_host(host.clone(), store.clone());
    let ctx = DriverContext { profile: "work".into(), ..Default::default() };
    let key = SessionKey::validated("work", ProviderId::Acp, "sess-auth").unwrap();

    // 1. Standard ACP `auth/status_update` notification populates active account fields.
    host.inject_stdout_for_test(
        "auth-exec",
        "work",
        &json!({
            "jsonrpc": "2.0",
            "method": "auth/status_update",
            "params": {
                "state": "authenticated",
                "accounts": [
                    { "label": "Personal", "email": "me@example.com", "active": false },
                    { "label": "Acme Pro", "email": "dev@acme.io", "description": "Team Plan", "active": true }
                ]
            }
        })
        .to_string(),
    );
    let status = catalog.get("work", ProviderId::Acp).unwrap();
    assert_eq!(status.phase, AuthPhase::SignedIn);
    assert_eq!(status.account_label.as_deref(), Some("Acme Pro"));
    assert_eq!(status.email.as_deref(), Some("dev@acme.io"));
    assert_eq!(status.plan.as_deref(), Some("Team Plan"));
    assert_eq!(status.native_ext["acpAuthState"], "authenticated");

    // 2. Spec compliance: unrecognized `state` maps to `Unknown` even if `accounts` is present.
    host.inject_stdout_for_test(
        "auth-exec",
        "work",
        &json!({
            "jsonrpc": "2.0",
            "method": "_auth/status_update",
            "params": {
                "state": "pending_future_state",
                "accounts": [{ "label": "Acme Pro", "active": true }]
            }
        })
        .to_string(),
    );
    assert_eq!(catalog.get("work", ProviderId::Acp).unwrap().phase, AuthPhase::Unknown);

    // 3. JSON-RPC -32000 (ERR_AUTH_REQUIRED) marks profile SignedOut with error message.
    let err_host = host.clone();
    let responder = tokio::spawn(async move {
        let req1: Value = serde_json::from_str(&wire.recv().await.unwrap()).unwrap();
        assert_eq!(req1["method"], "auth/status");
        err_host.inject_stdout_for_test(
            "auth-exec",
            "work",
            &json!({
                "jsonrpc": "2.0",
                "id": req1["id"],
                "error": { "code": -32000, "message": "Sign in required" }
            })
            .to_string(),
        );
        let req2: Value = serde_json::from_str(&wire.recv().await.unwrap()).unwrap();
        assert_eq!(req2["method"], "auth/status");
        err_host.inject_stdout_for_test(
            "auth-exec",
            "work",
            &json!({
                "jsonrpc": "2.0",
                "id": req2["id"],
                "result": { "state": "not_required" }
            })
            .to_string(),
        );
        let req3: Value = serde_json::from_str(&wire.recv().await.unwrap()).unwrap();
        assert_eq!(req3["method"], "logout");
        err_host.inject_stdout_for_test(
            "auth-exec",
            "work",
            &json!({ "jsonrpc": "2.0", "id": req3["id"], "result": {} }).to_string(),
        );
    });

    assert!(driver.native_action(&ctx, &key, "auth_status", json!({})).await.is_err());
    let after_err = catalog.get("work", ProviderId::Acp).unwrap();
    assert_eq!(after_err.phase, AuthPhase::SignedOut);
    assert_eq!(after_err.error.as_deref(), Some("Sign in required"));
    assert!(after_err.account_label.is_none());

    // 4. `auth_status` RPC returning `not_required` marks SignedIn with auth_mode.
    driver.native_action(&ctx, &key, "auth_status", json!({})).await.unwrap();
    let after_ok = catalog.get("work", ProviderId::Acp).unwrap();
    assert_eq!(after_ok.phase, AuthPhase::SignedIn);
    assert_eq!(after_ok.auth_mode.as_deref(), Some("not_required"));

    // 5. `logout` RPC clears AuthCatalog to SignedOut.
    driver.native_action(&ctx, &key, "logout", json!({})).await.unwrap();
    assert_eq!(catalog.get("work", ProviderId::Acp).unwrap().phase, AuthPhase::SignedOut);
    responder.await.unwrap();
}

#[tokio::test]
async fn acp_quota_status_notifications_and_native_action_sync_quota_windows() {
    use crate::session_runtime::auth_catalog::{AuthCatalog, AuthPhase};

    let store = SessionStore::new();
    let catalog = AuthCatalog::new();
    let (_shutdown, rx) = watch::channel(false);
    let host = acp_host::Host::new(PathBuf::from("runtime-core"), rx);
    host.attach_session_store(store.clone());
    host.attach_auth_catalog(catalog.clone());
    let mut wire = host.attach_test_channel("quota-exec", "work", Some("sess-quota"));
    let driver = AcpDriver::with_host(host.clone(), store.clone());
    let ctx = DriverContext { profile: "work".into(), ..Default::default() };
    let key = SessionKey::validated("work", ProviderId::Acp, "sess-quota").unwrap();

    // Seed SignedIn auth phase first and verify quota updates preserve it.
    host.record_acp_auth_status("work", "quota-exec", &json!({ "state": "authenticated", "accounts": [{ "label": "Pro", "active": true }] }), None);

    host.inject_stdout_for_test(
        "quota-exec",
        "work",
        &json!({
            "jsonrpc": "2.0",
            "method": "quota/status_update",
            "params": {
                "pools": [{
                    "poolId": "default",
                    "label": "Subscription",
                    "meters": [
                        {
                            "meterId": "5h",
                            "label": "5-hour window",
                            "usedPercent": 42.5,
                            "window": "PT5H",
                            "resetsAt": "2026-12-23T12:00:00Z"
                        },
                        {
                            "meterId": "7d",
                            "used": 25.0,
                            "limit": 100.0,
                            "window": "P7D"
                        }
                    ]
                }]
            }
        })
        .to_string(),
    );

    let snap = catalog.get("work", ProviderId::Acp).unwrap();
    assert_eq!(snap.phase, AuthPhase::SignedIn);
    assert_eq!(snap.quotas.len(), 2);
    assert_eq!(snap.quotas[0].id, "default:5h");
    assert_eq!(snap.quotas[0].label.as_deref(), Some("Subscription · 5-hour window"));
    assert_eq!(snap.quotas[0].used_percent, Some(42.5));
    assert_eq!(snap.quotas[0].remaining_percent, Some(57.5));
    assert_eq!(snap.quotas[0].window_duration_mins, Some(300));
    assert!(snap.quotas[0].resets_at_ms.is_some());
    assert_eq!(snap.quotas[1].id, "default:7d");
    assert_eq!(snap.quotas[1].used_percent, Some(25.0));
    assert_eq!(snap.quotas[1].remaining_percent, Some(75.0));
    assert_eq!(snap.quotas[1].window_duration_mins, Some(10_080));

    // Empty `pools: []` via `native_action("quota_status")` clears stale quota windows.
    let responder_host = host.clone();
    let responder = tokio::spawn(async move {
        let req: Value = serde_json::from_str(&wire.recv().await.unwrap()).unwrap();
        assert_eq!(req["method"], "quota/status");
        responder_host.inject_stdout_for_test(
            "quota-exec",
            "work",
            &json!({ "jsonrpc": "2.0", "id": req["id"], "result": { "pools": [] } }).to_string(),
        );
    });
    driver.native_action(&ctx, &key, "quota_status", json!({})).await.unwrap();
    responder.await.unwrap();

    let cleared = catalog.get("work", ProviderId::Acp).unwrap();
    assert_eq!(cleared.phase, AuthPhase::SignedIn);
    assert!(cleared.quotas.is_empty());
}

#[test]
fn acp_usage_update_projects_context_window_and_cost() {
    let store = SessionStore::new();
    let key = SessionKey::validated("work", ProviderId::Acp, "sess-usage").unwrap();
    project_acp_update(
        &store,
        &key,
        &json!({
            "sessionUpdate": "usage_update",
            "used": 50000,
            "size": 200000,
            "cost": { "amount": 0.045, "currency": "USD" }
        }),
    );
    let snap = store.snapshot(&key).unwrap();
    assert_eq!(snap.context_state.used_tokens, 50_000);
    assert_eq!(snap.context_state.max_tokens, 200_000);
    assert_eq!(snap.context_state.percent, Some(25.0));
    assert_eq!(snap.native_ext["cost"]["amount"], 0.045);
    assert_eq!(snap.native_ext["cost"]["currency"], "USD");
}

#[tokio::test]
async fn acp_rename_session_uses_remote_set_title_when_supported_and_falls_back_locally() {
    let dir = tempfile::tempdir().unwrap();
    let store = SessionStore::with_home_dir(dir.path().to_path_buf());
    let (_shutdown, rx) = watch::channel(false);
    let host = acp_host::Host::new(PathBuf::from("runtime-core"), rx);
    host.attach_session_store(store.clone());

    let mut caps_with_title = crate::session_runtime::provider_capabilities::acp();
    caps_with_title.supports_rename = true;
    let mut wire = host.attach_test_native_channel("rename-exec", "work", Some("sess-title"), caps_with_title);

    let driver = AcpDriver::with_host(host.clone(), store.clone());
    let ctx = DriverContext { profile: "work".into(), ..Default::default() };
    let key = SessionKey::validated("work", ProviderId::Acp, "sess-title").unwrap();
    store.replace_snapshot(SessionSnapshot::empty(key.clone()));

    let responder_host = host.clone();
    let responder = tokio::spawn(async move {
        let req: Value = serde_json::from_str(&wire.recv().await.unwrap()).unwrap();
        assert_eq!(req["method"], "session/set_title");
        assert_eq!(req["params"]["sessionId"], "sess-title");
        assert_eq!(req["params"]["title"], "Fix OAuth timeout");
        responder_host.inject_stdout_for_test(
            "rename-exec",
            "work",
            &json!({
                "jsonrpc": "2.0",
                "id": req["id"],
                "result": { "title": "Fix OAuth timeout (normalized)" }
            })
            .to_string(),
        );
    });

    let res = driver.rename_session(&ctx, &key, "  Fix OAuth timeout  ".to_owned()).await.unwrap();
    responder.await.unwrap();
    assert_eq!(res["title"], "Fix OAuth timeout (normalized)");
    assert_eq!(res["remote"], true);
    assert_eq!(store.snapshot(&key).unwrap().native_ext["title"], "Fix OAuth timeout (normalized)");

    // When negotiated capabilities do NOT advertise `session.title`, rename stays local with zero RPC.
    let mut caps_no_title = crate::session_runtime::provider_capabilities::acp();
    caps_no_title.supports_rename = false;
    let mut wire_local = host.attach_test_native_channel("local-exec", "personal", Some("sess-local"), caps_no_title);
    let local_ctx = DriverContext { profile: "personal".into(), ..Default::default() };
    let local_key = SessionKey::validated("personal", ProviderId::Acp, "sess-local").unwrap();
    let local_res = driver.rename_session(&local_ctx, &local_key, "Local Only".to_owned()).await.unwrap();
    assert_eq!(local_res["title"], "Local Only");
    assert_eq!(local_res["remote"], false);
    assert!(wire_local.try_recv().is_err());

    let mut caps_other_title = crate::session_runtime::provider_capabilities::acp();
    caps_other_title.supports_rename = true;
    let mut unrelated = host.attach_test_native_channel("only-live", "isolated", Some("other-session"), caps_other_title);
    let unbound_ctx = DriverContext { profile: "isolated".into(), ..Default::default() };
    let unbound = SessionKey::validated("isolated", ProviderId::Acp, "stored-session").unwrap();
    let result = driver.rename_session(&unbound_ctx, &unbound, "Stored Title".to_owned()).await.unwrap();
    assert_eq!(result["remote"], false);
    assert!(unrelated.try_recv().is_err());
}

#[tokio::test]
async fn acp_quota_exceeded_error_records_structured_reset_metadata_without_dropping_auth() {
    use crate::session_runtime::auth_catalog::{AuthCatalog, AuthPhase};

    let store = SessionStore::new();
    let catalog = AuthCatalog::new();
    let (_shutdown, rx) = watch::channel(false);
    let host = acp_host::Host::new(PathBuf::from("runtime-core"), rx);
    host.attach_session_store(store.clone());
    host.attach_auth_catalog(catalog.clone());
    let mut wire = host.attach_test_channel("quota-err-exec", "work", Some("sess-qerr"));
    let driver = AcpDriver::with_host(host.clone(), store.clone());
    let ctx = DriverContext { profile: "work".into(), ..Default::default() };
    let key = SessionKey::validated("work", ProviderId::Acp, "sess-qerr").unwrap();

    host.record_acp_auth_status("work", "quota-err-exec", &json!({ "state": "authenticated", "accounts": [{ "label": "Pro", "active": true }] }), None);

    let err_host = host.clone();
    let responder = tokio::spawn(async move {
        let req: Value = serde_json::from_str(&wire.recv().await.unwrap()).unwrap();
        err_host.inject_stdout_for_test(
            "quota-err-exec",
            "work",
            &json!({
                "jsonrpc": "2.0",
                "id": req["id"],
                "error": {
                    "code": -32003,
                    "message": "5-hour usage limit reached",
                    "data": {
                        "poolId": "default",
                        "meterId": "5h",
                        "resetsAt": "2026-12-23T15:00:00Z"
                    }
                }
            })
            .to_string(),
        );
    });

    assert!(driver.native_action(&ctx, &key, "quota_status", json!({})).await.is_err());
    responder.await.unwrap();

    let status = catalog.get("work", ProviderId::Acp).unwrap();
    assert_eq!(status.phase, AuthPhase::SignedIn);
    assert_eq!(status.account_label.as_deref(), Some("Pro"));
    assert_eq!(status.error.as_deref(), Some("5-hour usage limit reached"));
    assert_eq!(status.native_ext["acpErrorCode"], -32003);
    assert_eq!(status.native_ext["quotaExceeded"]["poolId"], "default");
    assert_eq!(status.native_ext["quotaExceeded"]["meterId"], "5h");
    assert_eq!(status.native_ext["quotaExceeded"]["resetsAt"], "2026-12-23T15:00:00Z");
    assert!(status.native_ext["quotaExceeded"]["resetsAtMs"].as_i64().is_some());
}

#[test]
fn acp_token_usage_update_projects_usage_summary_and_model_metadata() {
    let store = SessionStore::new();
    let key = SessionKey::validated("work", ProviderId::Acp, "sess-tok").unwrap();
    project_acp_update(
        &store,
        &key,
        &json!({
            "sessionUpdate": "token_usage",
            "model": "claude-opus-5-5",
            "usage": {
                "totalTokens": 20500,
                "inputTokens": 18000,
                "outputTokens": 2500,
                "cachedReadTokens": 12000,
                "thoughtTokens": 500
            }
        }),
    );
    let snap = store.snapshot(&key).unwrap();
    assert_eq!(snap.usage.total_tokens, 20_500);
    assert_eq!(snap.usage.input_tokens, 6_000);
    assert_eq!(snap.usage.output_tokens, 2_000);
    assert_eq!(snap.usage.cached_input_tokens, 12_000);
    assert_eq!(snap.native_ext["lastTokenUsage"]["model"], "claude-opus-5-5");
    assert_eq!(snap.native_ext["lastTokenUsage"]["usage"]["thoughtTokens"], 500);
}

#[tokio::test]
async fn accepting_team_steering_does_not_finish_the_original_acp_turn() {
    let store = SessionStore::new();
    let (_tx, rx) = watch::channel(false);
    let host = acp_host::Host::new(PathBuf::from("runtime-core"), rx);
    host.attach_session_store(store.clone());
    let mut subprocess = host.attach_ready_native_fixture("team-live", "work", "app:linux:debian", "custom-a", "/project");
    let driver = AcpDriver::with_host(host.clone(), store.clone());
    let ctx = DriverContext { profile: "work".into(), instance_id: Some("team-live".into()), ..Default::default() };
    let key = SessionKey::validated("work", ProviderId::Acp, "actual-team-child").unwrap();
    store.apply_delta(&key, SessionDelta::RunStateChanged {
        run_state: RunState {
            phase: RunPhase::WaitingApproval,
            active_turn_id: Some("primary-turn".into()),
            ..Default::default()
        },
    });
    let before = store.snapshot(&key).unwrap();
    let (reply, ()) = tokio::join!(
        driver.send_turn(&ctx, &key, json!("Follow up on the existing turn"), Vec::new(), json!({"steer":true}), None),
        async {
            let raw = subprocess.recv().await.unwrap();
            let req: Value = serde_json::from_str(&raw).unwrap();
            assert_eq!(req["method"], "_session/steering");
            assert_eq!(req["params"]["sessionId"], "actual-team-child");
            host.inject_stdout_for_test("team-live", "work", &json!({
                "jsonrpc":"2.0", "id":req["id"], "result": {"outcome":"injected"}
            }).to_string());
        }
    );
    assert!(reply.is_ok());
    let after = store.snapshot(&key).unwrap();
    assert_eq!(after.revision, before.revision);
    assert_eq!(after.run_state.phase, RunPhase::WaitingApproval);
    assert_eq!(after.run_state.active_turn_id.as_deref(), Some("primary-turn"));
}

#[tokio::test]
async fn advertised_acp_composer_steering_uses_native_extension_and_keeps_turn() {
    let store = SessionStore::new();
    let (_tx, rx) = watch::channel(false);
    let host = acp_host::Host::new(PathBuf::from("runtime-core"), rx);
    host.attach_session_store(store.clone());
    let mut caps = crate::session_runtime::provider_capabilities::acp();
    caps.supports_steer = true;
    let mut wire = host.attach_test_native_channel("steering-owner", "work", Some("session"), caps);
    assert_eq!(host.native_steering("work", "steering-owner"), Some(true));
    let driver = AcpDriver::with_host(host.clone(), store.clone());
    let ctx = DriverContext { profile: "work".into(), instance_id: Some("steering-owner".into()), ..Default::default() };
    let key = SessionKey::validated("work", ProviderId::Acp, "session").unwrap();
    store.apply_delta(&key, SessionDelta::RunStateChanged {
        run_state: RunState { phase: RunPhase::Running, active_turn_id: Some("original-turn".into()), ..Default::default() },
    });
    let before = store.snapshot(&key).unwrap();
    let (reply, ()) = tokio::join!(
        driver.submit_turn(&ctx, &key, json!("Use the updated requirement"), Vec::new(), json!({"deliveryMode":"steer"}), Some(1000)),
        async {
            let raw = tokio::time::timeout(Duration::from_secs(1), wire.recv()).await.unwrap().unwrap();
            let req: Value = serde_json::from_str(&raw).unwrap();
            assert_eq!(req["method"], "_session/steering");
            assert_eq!(req["params"]["sessionId"], "session");
            assert_eq!(req["params"]["_meta"]["steering"]["idleBehavior"], "promptRequired");
            host.inject_stdout_for_test("steering-owner", "work", &json!({
                "jsonrpc":"2.0", "id":req["id"], "result": {"outcome":"injected"}
            }).to_string());
        }
    );
    assert_eq!(reply.unwrap(), json!({"outcome":"injected"}));
    let after = store.snapshot(&key).unwrap();
    assert_eq!(after.revision, before.revision);
    assert_eq!(after.run_state.active_turn_id.as_deref(), Some("original-turn"));
}

#[tokio::test]
async fn acp_extension_prompt_required_never_claims_supplement_delivery_or_replays() {
    let store = SessionStore::new();
    let (_tx, rx) = watch::channel(false);
    let host = acp_host::Host::new(PathBuf::from("runtime-core"), rx);
    host.attach_session_store(store.clone());
    let mut caps = crate::session_runtime::provider_capabilities::acp();
    caps.supports_steer = true;
    let mut wire = host.attach_test_native_channel("steering-owner", "work", Some("session"), caps);
    let driver = AcpDriver::with_host(host.clone(), store.clone());
    let ctx = DriverContext { profile: "work".into(), instance_id: Some("steering-owner".into()), ..Default::default() };
    let key = SessionKey::validated("work", ProviderId::Acp, "session").unwrap();
    store.apply_delta(&key, SessionDelta::RunStateChanged { run_state: RunState {
        phase: RunPhase::Running, active_turn_id: Some("original-turn".into()), ..Default::default()
    }});
    let before = store.snapshot(&key).unwrap();
    let wrong_turn = driver.submit_turn(&ctx, &key, json!("stale user prompt"), vec![],
        json!({"deliveryMode":"steer","expectedTurnId":"old-turn"}),Some(1000)).await.unwrap_err();
    assert_eq!(wrong_turn.outcome,Some("notDispatched"));
    assert!(wire.try_recv().is_err());
    assert_eq!(store.snapshot(&key).unwrap().revision,before.revision);
    for (result, outcome) in [
        (json!({"outcome":"promptRequired","reason":"noRunningTurn"}), Some("notDispatched")),
        (json!({"outcome":"unknown"}), None),
        (json!({"outcome":"startedNewTurn"}), None),
    ] {
        let (reply, ()) = tokio::join!(
            driver.submit_turn(&ctx, &key, json!("new user prompt"), vec![],json!({"deliveryMode":"steer"}),Some(1000)),
            async {
                let req:Value=serde_json::from_str(&wire.recv().await.unwrap()).unwrap();
                assert_eq!(req["method"],"_session/steering");
                host.inject_stdout_for_test("steering-owner","work",&json!({"jsonrpc":"2.0","id":req["id"],"result":result}).to_string());
            }
        );
        assert_eq!(reply.unwrap_err().outcome,outcome);
        assert!(wire.try_recv().is_err());
        assert_eq!(store.snapshot(&key).unwrap().revision,before.revision);
    }
}

#[tokio::test]
async fn agy_standard_prompt_steering_writes_immediately_and_preserves_primary_until_all_replies() {
    let store = SessionStore::new();
    let (_tx, rx) = watch::channel(false);
    let host = acp_host::Host::new(PathBuf::from("runtime-core"), rx);
    host.attach_session_store(store.clone());
    let owner = "agy-native";
    let mut wire = host.attach_test_native_channel(owner, "work", Some("session"),
        crate::session_runtime::provider_capabilities::acp());
    host.enable_prompt_steering_for_test("work", owner);
    let driver = AcpDriver::with_host(host.clone(), store.clone());
    let ctx = DriverContext { profile: "work".into(), instance_id: Some(owner.into()), ..Default::default() };
    let key = SessionKey::validated("work", ProviderId::Acp, "session").unwrap();
    store.apply_delta(&key, SessionDelta::NativeExtPatched { patch: json!({"executionId": owner}) });
    let (initial, first) = tokio::join!(
        driver.submit_turn(&ctx, &key, json!("first"), vec![], json!({"clientTxnId":"first"}), Some(5000)),
        wire.recv(),
    );
    let first = serde_json::from_str::<Value>(&first.unwrap()).unwrap();
    let initial = initial.unwrap();
    assert_eq!(first["method"], "session/prompt");
    let turn = initial["turnId"].as_str().unwrap();
    let (steered, second) = tokio::join!(
        driver.submit_turn(&ctx, &key, json!("supplement"), vec![],
            json!({"deliveryMode":"steer","clientTxnId":"second","expectedTurnId":turn}), Some(5000)),
        wire.recv(),
    );
    let second = serde_json::from_str::<Value>(&second.unwrap()).unwrap();
    assert_eq!(second["method"], "session/prompt");
    assert_eq!(second["params"]["sessionId"], first["params"]["sessionId"]);
    assert_eq!(second["params"]["prompt"][0]["text"], "supplement");
    assert_eq!(steered.unwrap(), json!({"written":true,"turnId":turn,"steering":true}));
    let snapshot = store.snapshot(&key).unwrap();
    assert_eq!(snapshot.run_state.active_turn_id.as_deref(), Some(turn));
    // Native text is visible before either RPC completes. A second user
    // correction can also be written while the earlier supplement runs.
    // A normal notification is projected and remains forwardable to the
    // legacy client. The bool is "consume frame", not "projection succeeded".
    assert!(!host.inject_stdout_for_test(owner, "work", &json!({
        "jsonrpc":"2.0","method":"session/update","params":{"sessionId":"session",
            "update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Acknowledged the correction."}}}
    }).to_string()));
    let live = store.snapshot(&key).unwrap();
    assert_eq!(live.run_state.active_turn_id.as_deref(), Some(turn));
    assert!(live.messages.iter().any(|message| message.role=="assistant" && message.text=="Acknowledged the correction."));
    let (third_ack, third) = tokio::join!(
        driver.submit_turn(&ctx, &key, json!("new correction"), vec![],
            json!({"deliveryMode":"steer","clientTxnId":"third","expectedTurnId":turn}), Some(5000)),
        wire.recv(),
    );
    let third = serde_json::from_str::<Value>(&third.unwrap()).unwrap();
    assert_eq!(third["method"], "session/prompt");
    assert_eq!(third_ack.unwrap()["turnId"], turn);
    let stale = driver.submit_turn(&ctx, &key, json!("stale"), vec![],
        json!({"deliveryMode":"steer","expectedTurnId":"other"}), Some(1000)).await.unwrap_err();
    assert_eq!(stale.outcome, Some("notDispatched"));
    assert!(wire.try_recv().is_err());
    // Primary response first must not close the usage/phone/session while the
    // actual concurrent prompt has not settled.
    host.inject_stdout_for_test(owner, "work", &json!({"jsonrpc":"2.0","id":first["id"],"result":{"stopReason":"end_turn"}}).to_string());
    tokio::task::yield_now().await;
    assert_eq!(store.snapshot(&key).unwrap().run_state.active_turn_id.as_deref(), Some(turn));
    host.inject_stdout_for_test(owner, "work", &json!({"jsonrpc":"2.0","id":second["id"],"result":{"stopReason":"end_turn"}}).to_string());
    tokio::task::yield_now().await;
    assert_eq!(store.snapshot(&key).unwrap().run_state.active_turn_id.as_deref(), Some(turn));
    host.inject_stdout_for_test(owner, "work", &json!({"jsonrpc":"2.0","id":third["id"],"result":{"stopReason":"end_turn"}}).to_string());
    tokio::time::timeout(Duration::from_secs(2), async {
        while store.snapshot(&key).unwrap().run_state.phase != RunPhase::Idle {
            tokio::task::yield_now().await;
        }
    }).await.unwrap();
    tokio::time::timeout(Duration::from_secs(2), async {
        while { let ext = store.snapshot(&key).unwrap().native_ext;
            ext["acpSteerReceipts"]["second"]["stopReason"] != "end_turn" ||
                ext["acpSteerReceipts"]["third"]["stopReason"] != "end_turn"
        } {
            tokio::task::yield_now().await;
        }
    }).await.unwrap();
    assert!(wire.try_recv().is_err());
}

#[tokio::test]
async fn dot_priority_without_native_steer_waits_for_real_cancel_then_prompts_same_session() {
    let store=SessionStore::new();
    let (_tx,rx)=watch::channel(false);
    let host=acp_host::Host::new(PathBuf::from("runtime-core"),rx);
    host.attach_session_store(store.clone());
    let owner="generic-acp";
    let mut wire=host.attach_test_native_channel(owner,"work",Some("session"),crate::session_runtime::provider_capabilities::acp());
    let driver=AcpDriver::with_host(host.clone(),store.clone());
    let ctx=DriverContext{profile:"work".into(),instance_id:Some(owner.into()),team_dispatch:true,..Default::default()};
    let key=SessionKey::validated("work",ProviderId::Acp,"session").unwrap();
    store.apply_delta(&key,SessionDelta::NativeExtPatched{patch:json!({"executionId":owner,"runtimeId":"runtime"})});
    let (initial,first)=tokio::join!(driver.submit_turn(&ctx,&key,json!("original work"),vec![],
        json!({"clientTxnId":"main"}),Some(5000)),wire.recv());
    let first:Value=serde_json::from_str(&first.unwrap()).unwrap();
    let initial=initial.unwrap();
    let turn=initial["turnId"].as_str().unwrap();
    let (priority,next)=tokio::join!(
        driver.submit_turn(&ctx,&key,json!("answer my latest question"),vec![],
            json!({"deliveryMode":"steer","dotUserPriority":true,"clientTxnId":"priority","expectedTurnId":turn}),Some(5000)),
        async {
            let cancel:Value=serde_json::from_str(&wire.recv().await.unwrap()).unwrap();
            assert_eq!(cancel["method"],"session/cancel");
            assert_eq!(cancel["params"]["sessionId"],"session");
            assert!(wire.try_recv().is_err(),"replacement cannot be written before the native terminal");
            assert_eq!(store.snapshot(&key).unwrap().run_state.phase,RunPhase::Cancelling);
            assert!(host.inject_stdout_for_test(owner,"work",&json!({"jsonrpc":"2.0","id":first["id"],"result":{"stopReason":"cancelled"}}).to_string()));
            serde_json::from_str::<Value>(&wire.recv().await.unwrap()).unwrap()
        });
    assert_eq!(next["method"],"session/prompt");
    assert_eq!(next["params"]["sessionId"],"session");
    assert_eq!(next["params"]["prompt"][1]["text"],"answer my latest question");
    assert_eq!(priority.unwrap(),json!({"written":true,"turnId":turn,"steering":true,"priorityContinuation":true}));
    let active=store.snapshot(&key).unwrap();
    assert_eq!(active.run_state.phase,RunPhase::Running);
    assert_eq!(active.run_state.active_turn_id.as_deref(),Some(turn));
    assert!(active.native_ext["teamTurnReceipt"].is_null(),"original cancel must not close the logical DOT turn");
    // The projected notification remains forwardable; verify the actual text below.
    assert!(!host.inject_stdout_for_test(owner,"work",&json!({"jsonrpc":"2.0","method":"session/update",
        "params":{"sessionId":"session","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Here is your answer."}}}}).to_string()));
    assert!(store.snapshot(&key).unwrap().messages.iter().any(|m|m.role=="assistant"&&m.text=="Here is your answer."));
    assert!(host.inject_stdout_for_test(owner,"work",&json!({"jsonrpc":"2.0","id":next["id"],"result":{"stopReason":"end_turn"}}).to_string()));
    tokio::time::timeout(Duration::from_secs(2),async{
        while store.snapshot(&key).unwrap().run_state.phase!=RunPhase::Idle {tokio::task::yield_now().await;}
    }).await.unwrap();
    let final_state=store.snapshot(&key).unwrap();
    assert_eq!(final_state.native_ext["teamTurnReceipt"]["turnId"],turn);
    assert_eq!(final_state.native_ext["teamTurnReceipt"]["status"],"COMPLETED");
    assert!(wire.try_recv().is_err());
}

#[tokio::test]
async fn dot_priority_cancel_timeout_or_explicit_stop_never_writes_late_replacement() {
    for explicit_stop in [false,true] {
        let store=SessionStore::new();
        let (_tx,rx)=watch::channel(false);
        let host=acp_host::Host::new(PathBuf::from("runtime-core"),rx);
        host.attach_session_store(store.clone());
        let owner="generic-acp";
        let mut wire=host.attach_test_native_channel(owner,"work",Some("session"),crate::session_runtime::provider_capabilities::acp());
        let driver=AcpDriver::with_host(host.clone(),store.clone());
        let ctx=DriverContext{profile:"work".into(),instance_id:Some(owner.into()),team_dispatch:true,..Default::default()};
        let key=SessionKey::validated("work",ProviderId::Acp,"session").unwrap();
        store.apply_delta(&key,SessionDelta::NativeExtPatched{patch:json!({"executionId":owner,"runtimeId":"runtime"})});
        let (initial,first)=tokio::join!(driver.submit_turn(&ctx,&key,json!("old"),vec![],json!({}),Some(5000)),wire.recv());
        let first:Value=serde_json::from_str(&first.unwrap()).unwrap();
        let initial=initial.unwrap();
        let turn=initial["turnId"].as_str().unwrap();
        let (priority,())=tokio::join!(
            driver.submit_turn(&ctx,&key,json!("latest"),vec![],json!({"deliveryMode":"steer","dotUserPriority":true,"expectedTurnId":turn}),Some(if explicit_stop{5000}else{60})),
            async {
                let cancel:Value=serde_json::from_str(&wire.recv().await.unwrap()).unwrap();
                assert_eq!(cancel["method"],"session/cancel");
                if explicit_stop {
                    driver.cancel_turn(&ctx,&key).await.unwrap();
                    let stop:Value=serde_json::from_str(&wire.recv().await.unwrap()).unwrap();
                    assert_eq!(stop["method"],"session/cancel");
                }
            });
        assert!(priority.is_err(),"no actual replacement write occurred");
        assert!(host.inject_stdout_for_test(owner,"work",&json!({"jsonrpc":"2.0","id":first["id"],"result":{"stopReason":"cancelled"}}).to_string()));
        tokio::time::timeout(Duration::from_secs(2),async {
            while store.snapshot(&key).unwrap().run_state.phase!=RunPhase::Idle{tokio::task::yield_now().await;}
        }).await.unwrap();
        assert!(wire.try_recv().is_err(),"a withdrawn priority must not be replayed");
        assert_eq!(store.snapshot(&key).unwrap().native_ext["teamTurnReceipt"]["status"],"CANCELLED");
    }
}

#[tokio::test]
async fn http_submission_acknowledges_the_write_while_the_native_prompt_is_still_running() {
    let (_shutdown, receiver) = tokio::sync::watch::channel(false);
    let host = acp_host::Host::new("/unused".into(), receiver);
    let store = SessionStore::new();
    host.attach_session_store(store.clone());
    let mut wire = host.attach_test_channel("wire-owner", "work", Some("wired"));
    let driver = AcpDriver::with_host(host.clone(), store.clone());
    let ctx = DriverContext { profile: "work".into(), ..Default::default() };
    let key = SessionKey::validated("work", ProviderId::Acp, "wired").unwrap();
    let (accepted, frame) = tokio::join!(
        tokio::time::timeout(Duration::from_secs(2), driver.submit_turn(
            &ctx, &key, json!("first"), vec![], json!({}), Some(5000),
        )),
        wire.recv(),
    );
    assert_eq!(accepted.unwrap().unwrap()["written"], true);
    let active = store.snapshot(&key).unwrap().run_state;
    assert_eq!(active.phase, RunPhase::Running);
    let second = driver.submit_turn(&ctx, &key, json!("second"), vec![], json!({}), None).await.unwrap_err();
    assert_eq!(second.outcome, Some("notDispatched"));
    assert!(wire.try_recv().is_err());

    let request: Value = serde_json::from_str(&frame.unwrap()).unwrap();
    assert!(host.inject_stdout_for_test("wire-owner", "work", &json!({
        "jsonrpc": "2.0", "id": request["id"], "result": {"stopReason": "max_tokens"}
    }).to_string()));
    tokio::time::timeout(Duration::from_secs(2), async {
        while store.snapshot(&key).unwrap().run_state.phase != RunPhase::Idle {
            tokio::task::yield_now().await;
        }
    }).await.unwrap();
    assert_eq!(store.snapshot(&key).unwrap().native_ext["lastPromptResult"], json!({
        "turnId": active.active_turn_id, "stopReason": "max_tokens",
    }));
}

#[tokio::test]
async fn deferred_acp_options_keep_last_native_observation_until_applied(){
    use crate::session_runtime::types::ConfigOption;
    let store=SessionStore::new();let driver=AcpDriver::new(store.clone());
    let key=SessionKey::validated("work",ProviderId::Acp,"prepared").unwrap();
    store.apply_delta(&key,SessionDelta::ConfigUpdated{config_options:vec![ConfigOption{id:"thinking".into(),category:"reasoning".into(),label:"Thinking".into(),description:None,control_type:Some("boolean".into()),value:json!(false),choices:vec![]}]});
    let ctx=DriverContext{profile:"work".into(),..Default::default()};
    let response=driver.set_config(&ctx,&key,json!({"configId":"thinking","value":true})).await.unwrap();
    assert_eq!(response["deferred"],true);
    let mut snapshot=store.snapshot(&key).unwrap();
    assert_eq!(snapshot.config_options[0].value,false);
    assert_eq!(snapshot.native_ext["pendingConfig"]["configOptions"]["thinking"],true);
    driver.hydrate_offline_snapshot(&mut snapshot);assert_eq!(snapshot.config_options[0].value,false);
}

#[tokio::test]
async fn native_acp_draft_preview_reuses_one_hidden_session_and_applies_controls_before_first_prompt() {
    use std::{collections::BTreeMap, sync::{Arc, Mutex}};
    let store = SessionStore::new();
    let (_tx, rx) = watch::channel(false);
    let host = acp_host::Host::new(PathBuf::from("runtime-core"), rx);
    host.attach_session_store(store.clone());
    let mut legacy_caps=crate::session_runtime::provider_capabilities::acp();
    legacy_caps.native_actions.retain(|a|a!="session_options");
    let mut stdin = host.attach_test_native_channel("draft-owner", "work", None, legacy_caps);
    let mut foreign = host.attach_test_native_channel(
        "foreign-owner", "other", None, crate::session_runtime::provider_capabilities::acp(),
    );
    let driver = AcpDriver::with_host(host.clone(), store);
    let context = DriverContext { profile:"work".into(), runtime_id:Some("test-runtime".into()), ..Default::default() };
    let feed: Arc<Mutex<Vec<(String, String)>>> = Default::default();
    let observed = feed.clone();
    let responder_host = host.clone();
    let responder = tokio::spawn(async move {
        let mut sessions = BTreeMap::new();
        let mut next = 0;
        while let Some(line) = stdin.recv().await {
            let frame: Value = serde_json::from_str(&line).unwrap();
            let method = frame["method"].as_str().unwrap();
            let id = frame["params"]["sessionId"].as_str().unwrap_or("");
            observed.lock().unwrap().push((method.to_owned(), id.to_owned()));
            let result = match method {
                "session/new" => {
                    next += 1;
                    let new = format!("native-draft-{next}");
                    sessions.insert(new.clone(), true);
                    json!({"sessionId":new, "configOptions":[{"id":"reasoning","category":"thought_level",
                        "name":"Thinking","type":"boolean","currentValue":true}]})
                }
                "session/list" => json!({"sessions":sessions.keys().map(|id| json!({"sessionId":id,
                    "title":id,"cwd":"/repo"})).collect::<Vec<_>>() }),
                "session/set_config_option" => {
                    assert_eq!(frame["params"]["configId"], "reasoning");
                    assert_eq!(frame["params"]["value"], false);
                    *sessions.get_mut(id).expect("same native draft") = false;
                    json!({"configOptions":[{"id":"reasoning","category":"thought_level","name":"Thinking",
                        "type":"boolean","currentValue":false}]})
                }
                "session/prompt" => {
                    assert_eq!(sessions.get(id), Some(&false), "control confirmed before prompt");
                    json!({"stopReason":"end_turn"})
                }
                // Leave the empty row in native history even after close, as
                // a provider may persist the native session/new metadata.
                "session/close" => json!({}),
                _ => panic!("unexpected ACP operation {method}"),
            };
            assert!(responder_host.inject_stdout_for_test("draft-owner", "work", &json!({
                "jsonrpc":"2.0","id":frame["id"],"result":result
            }).to_string()));
        }
    });
    let first = "acp-new-11111111-1111-1111-1111-111111111111";
    let second = "acp-new-22222222-2222-2222-2222-222222222222";
    let params = |id: &str, preview: bool| json!({
        "cwd":"/repo","providerId":"test-acp","agclioAcpDraft":{"id":id,"preview":preview}
    });
    let (a, b) = tokio::join!(
        driver.create_session(&context, params(first, true)),
        driver.create_session(&context, params(first, true))
    );
    let prepared = a.unwrap();
    assert_eq!(b.unwrap().key, prepared.key);
    assert_eq!(prepared.config_options[0].value, true);
    assert!(driver.list_sessions(&context).await.unwrap().is_empty());
    assert!(driver.send_turn(&context, &prepared.key, json!("must not send"), vec![], json!({}), Some(5000)).await.is_err());

    let mut wrong_cwd = params(first, false);
    wrong_cwd["cwd"] = json!("/different");
    assert!(driver.create_session(&context, wrong_cwd).await.is_err());
    let mut wrong_runtime = params(first, false);
    wrong_runtime["runtimeId"] = json!("different");
    assert!(driver.create_session(&context, wrong_runtime).await.is_err());
    let foreign_profile = DriverContext { profile:"other".into(), ..context.clone() };
    assert!(driver.send_turn(&foreign_profile, &prepared.key, json!("must not cross account"), vec![], json!({}), Some(5000)).await.is_err());
    assert!(foreign.try_recv().is_err());

    let mut adopted_params = params(first, false);
    adopted_params["agclioAcpInitialControls"] = json!({"reasoning":false});
    let adopted = driver.create_session(&context, adopted_params).await.unwrap();
    assert_eq!(prepared.key, adopted.key);
    assert_eq!(adopted.config_options[0].value, false);
    assert!(driver.require_adopted_draft_before_prompt(&context,&adopted.key,None).is_ok());
    assert!(driver.require_adopted_draft_before_prompt(&context,&adopted.key,Some("different-owner")).is_err());
    assert!(driver.require_adopted_draft_before_prompt(&foreign_profile,&adopted.key,None).is_err());
    let mismatched_runtime=DriverContext{runtime_id:Some("different".into()),..context.clone()};
    assert!(driver.require_adopted_draft_before_prompt(&mismatched_runtime,&adopted.key,None).is_err());
    assert!(driver.list_sessions(&context).await.unwrap().is_empty());
    assert!(driver.send_turn(&context, &adopted.key, json!("wrong execution"), vec![], json!({"executionId":"other"}), Some(5000)).await.is_err());
    let submitted = driver.submit_turn(&context, &adopted.key, json!("first actual input"), vec![], json!({}), Some(5000)).await.unwrap();
    assert!(submitted["written"] == true || submitted["stopReason"] == "end_turn");
    assert_eq!(driver.list_sessions(&context).await.unwrap()[0].key, prepared.key);
    assert!(driver.create_session(&context, params(first, false)).await.is_err());

    let abandoned = driver.create_session(&context, params(second, true)).await.unwrap();
    let mut discard = params(second, true);
    discard["agclioAcpDraft"]["discard"] = json!(true);
    assert_eq!(driver.create_session(&context, discard).await.unwrap().key, abandoned.key);
    assert!(driver.send_turn(&context, &abandoned.key, json!("no send after discard"), vec![], json!({}), Some(5000)).await.is_err());
    assert_eq!(driver.list_sessions(&context).await.unwrap().len(), 1);
    let calls = feed.lock().unwrap().clone();
    assert_eq!(calls.iter().filter(|(name, _)| name == "session/new").count(), 2);
    assert_eq!(calls.iter().filter(|(name, _)| name == "session/prompt").count(), 1);
    assert!(calls.iter().any(|(name, id)| name == "session/close" && id == &abandoned.key.conversation_id));
    let option = calls.iter().position(|(name, _)| name == "session/set_config_option").unwrap();
    let prompt = calls.iter().position(|(name, _)| name == "session/prompt").unwrap();
    assert!(option < prompt);
    assert_eq!(calls[prompt].1, prepared.key.conversation_id);
    responder.abort();
}

#[tokio::test]
async fn modern_acp_options_preview_does_not_create_native_session() {
    let store=SessionStore::new();
    let (_tx,rx)=watch::channel(false);
    let host=acp_host::Host::new(PathBuf::from("runtime-core"),rx);
    host.attach_session_store(store.clone());
    let mut stdin=host.attach_test_native_channel("draft-owner","work",None,crate::session_runtime::provider_capabilities::acp());
    let driver=AcpDriver::with_host(host.clone(),store.clone());
    let ctx=DriverContext{profile:"work".into(),runtime_id:Some("test-runtime".into()),..Default::default()};
    let id="acp-new-11111111-1111-1111-1111-111111111111";
    let preview_params=json!({"cwd":"/repo","providerId":"test-acp","agclioAcpDraft":{"id":id,"preview":true}});
    let (preview,())=tokio::join!(driver.create_session(&ctx,preview_params.clone()), async {
        let line=stdin.recv().await.unwrap();let rpc:Value=serde_json::from_str(&line).unwrap();
        assert_eq!(rpc["method"],"session/options");
        assert_eq!(rpc["params"],json!({"cwd":"/repo"})); // no mcpServers / sessionId
        assert!(host.inject_stdout_for_test("draft-owner","work",&json!({"jsonrpc":"2.0","id":rpc["id"],"result":{
            "configOptions":[{"id":"reasoning","category":"thought_level","name":"Thinking","type":"boolean","currentValue":true}]
        }}).to_string()));
    });
    let preview=preview.unwrap();assert_eq!(preview.key.conversation_id,id);
    assert!(preview.native_ext["acpOptionsPreview"].is_object());
    assert_eq!(preview.config_options[0].value,true);
    assert!(stdin.try_recv().is_err());
    assert!(driver.send_turn(&ctx,&preview.key,json!("not a native session"),vec![],json!({}),Some(500)).await.is_err());
    assert!(stdin.try_recv().is_err());
    let mut params=preview_params;params["agclioAcpDraft"]["preview"]=json!(false);
    params["configOptions"]=json!([{"configId":"reasoning","value":false}]);
    params["agclioAcpInitialControls"]=json!({"reasoning":false});
    let (created,())=tokio::join!(driver.create_session(&ctx,params),async {
        let line=stdin.recv().await.unwrap();let rpc:Value=serde_json::from_str(&line).unwrap();
        assert_eq!(rpc["method"],"session/new");
        assert_eq!(rpc["params"]["configOptions"][0]["configId"],"reasoning");
        assert_eq!(rpc["params"]["configOptions"][0]["value"],false);
        assert!(host.inject_stdout_for_test("draft-owner","work",&json!({"jsonrpc":"2.0","id":rpc["id"],"result":{
            "sessionId":"created-session","configOptions":[{"id":"reasoning","category":"thought_level","name":"Thinking","type":"boolean","currentValue":false}]
        }}).to_string()));
    });
    assert_eq!(created.unwrap().key.conversation_id,"created-session");
    assert!(stdin.try_recv().is_err()); // native accepted at setup, no extra set_config_option
}

#[tokio::test]
async fn acp_native_directory_uses_same_cursor_and_iso_time_boundary() {
    let (_tx, rx)=watch::channel(false);
    let host=acp_host::Host::new(PathBuf::from("runtime-core"),rx);
    let mut wire=host.attach_test_channel("owner","work",None);
    let driver=AcpDriver::with_host(host.clone(),SessionStore::new());
    let ctx=DriverContext{profile:"work".into(),instance_id:Some("owner".into()),..Default::default()};
    let (result,())=tokio::join!(driver.list_sessions(&ctx),async{
        for (cursor,id,next) in [(Value::Null,"a",json!("next")),(json!("next"),"b",Value::Null)]{
            let request:Value=serde_json::from_str(&wire.recv().await.unwrap()).unwrap();
            assert_eq!(request["method"],"session/list");
            assert_eq!(request["params"]["cursor"],cursor);
            assert!(host.inject_stdout_for_test("owner","work",&json!({"jsonrpc":"2.0","id":request["id"],
                "result":{"sessions":[{"sessionId":id,"cwd":"/repo","updatedAt":"2023-11-14T22:13:20Z"}],"nextCursor":next}}).to_string()));
        }
    });
    let rows=result.unwrap();
    assert_eq!(rows.len(),2);
    assert!(rows.iter().all(|row|row.updated_at_ms==1700000000000));
}

#[tokio::test]
async fn native_acp_first_visible_latency_is_published_only_for_successful_visible_turn(){
    for (visible,stop,expect_timing) in [(true,"end_turn",true),(false,"end_turn",false),(true,"cancelled",false)] {
        let store=SessionStore::new();
        let (_tx,rx)=watch::channel(false);
        let host=acp_host::Host::new(PathBuf::from("runtime-core"),rx);
        host.attach_session_store(store.clone());
        let owner="timing-native";
        let mut wire=host.attach_test_native_channel(owner,"work",Some("session"),
            crate::session_runtime::provider_capabilities::acp());
        let driver=AcpDriver::with_host(host.clone(),store.clone());
        let ctx=DriverContext{profile:"work".into(),instance_id:Some(owner.into()),..Default::default()};
        let key=SessionKey::validated("work",ProviderId::Acp,"session").unwrap();
        store.apply_delta(&key,SessionDelta::NativeExtPatched{patch:json!({"executionId":owner})});
        let (initial,request)=tokio::join!(
            driver.submit_turn(&ctx,&key,json!("answer"),vec![],json!({}),Some(5000)),wire.recv()
        );
        let initial=initial.unwrap();
        let turn=initial["turnId"].as_str().unwrap();
        let request:Value=serde_json::from_str(&request.unwrap()).unwrap();
        assert_eq!(request["method"],"session/prompt");
        let notify=|update:Value|{
            // Ordinary projected ACP notifications remain forwardable.
            host.inject_stdout_for_test(owner,"work",&json!({"jsonrpc":"2.0","method":"session/update",
                "params":{"sessionId":"session","update":update}}).to_string());
        };
        notify(json!({"sessionUpdate":"agent_thought_chunk","content":{"type":"text","text":"thinking"}}));
        notify(json!({"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":" "}}));
        if visible{
            notify(json!({"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"first visible"}}));
            notify(json!({"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":" later"}}));
        }
        notify(json!({"sessionUpdate":"token_usage","model":"gpt-5.4","usage":{
            "inputTokens":100,"outputTokens":20,"cachedReadTokens":0,"cachedWriteTokens":0,"thoughtTokens":0,"totalTokens":120
        }}));
        assert!(host.inject_stdout_for_test(owner,"work",&json!({"jsonrpc":"2.0","id":request["id"],
            "result":{"stopReason":stop}}).to_string()));
        tokio::time::timeout(Duration::from_secs(2),async {
            while store.snapshot(&key).unwrap().run_state.phase!=RunPhase::Idle{tokio::task::yield_now().await;}
        }).await.unwrap();
        let snapshot=store.snapshot(&key).unwrap();
        let message=snapshot.messages.iter().find(|m|m.turn_id.as_deref()==Some(turn)&&m.meta["turnUsage"].is_object()).unwrap();
        assert_eq!(message.meta["turnUsage"]["totalTokens"],120);
        assert_eq!(message.meta["turnUsage"]["firstTokenLatencyMs"].as_u64().is_some(),expect_timing);
        assert_eq!(message.meta["turnUsage"]["firstTokenLatencySource"]==crate::session_runtime::first_visible_timing::SOURCE,expect_timing);
        assert!(message.meta["turnUsage"]["tokensPerSecond"].is_null());
    }
}

#[tokio::test]
async fn acp_probe_cli_auth_action_updates_auth_catalog_for_local_and_remote() {
    let dir = tempfile::tempdir().unwrap();
    let gemini_dir = dir.path().join(".gemini");
    std::fs::create_dir_all(&gemini_dir).unwrap();
    std::fs::write(gemini_dir.join("oauth_creds.json"), r#"{"access_token":"tok"}"#).unwrap();

    let (_tx, rx) = tokio::sync::watch::channel(false);
    let catalog = crate::session_runtime::auth_catalog::AuthCatalog::new();
    let host = crate::acp_host::Host::new(dir.path().to_path_buf(), rx);
    host.attach_auth_catalog(catalog.clone());
    let driver = AcpDriver::with_host(host, SessionStore::new());
    let ctx = DriverContext {
        profile: "default".into(),
        runtime_id: Some("rt-remote".into()),
        ..DriverContext::default()
    };

    let res = driver
        .auth_action(
            &ctx,
            "probe_cli_auth",
            json!({
                "providerId": "gemini",
                "registryId": "gemini",
                "name": "Gemini CLI",
                "command": ["gemini", "--acp"],
                "homePath": dir.path().to_str().unwrap(),
                "hostOnly": true,
            }),
        )
        .await
        .unwrap();

    assert_eq!(res["state"], "authenticated");
    assert_eq!(res["accountLabel"], "Google");

    let rows = catalog.list_for_profile("default", Some(ProviderId::Acp));
    let acp = rows.first().unwrap();
    assert_eq!(acp.native_ext["acpProviders"]["gemini"]["phase"], "signedIn");
    assert_eq!(acp.native_ext["acpProviders"]["gemini"]["state"], "authenticated");
    assert_eq!(acp.native_ext["acpProviders"]["gemini"]["accountLabel"], "Google");
}

#[tokio::test]
async fn acp_list_summary_preserves_scope_drafts_and_first_user_title() {
    let store = SessionStore::new();
    let driver = AcpDriver::new(store.clone());
    let make = |profile: &str, id: &str, time: i64, ext: Value| {
        let mut snapshot = SessionSnapshot::empty(SessionKey::validated(profile, ProviderId::Acp, id).unwrap());
        snapshot.updated_at_ms = time;
        snapshot.native_ext = ext;
        snapshot
    };
    let mut history = make("work", "history", 30, json!({"acpProvider":"one","cwd":"/repo","title":""}));
    for (i, role, body) in [
        (0, "assistant", "ignored".to_owned()),
        (1, "user", String::new()),
        (2, "user", "界".repeat(100)),
        (3, "assistant", "large history".repeat(100_000)),
    ] {
        history.messages.push(SessionMessage {
            id: i.to_string(), role: role.into(), text: body, thought: None,
            tool_calls: vec![], blocks: vec![], content_rev: 0, turn_id: None,
            streaming: false, meta: Value::Null, updated_at_ms: 30,
        });
    }
    store.replace_snapshot(history);
    for snapshot in [
        make("work", "empty", 10, json!({"acpProvider":"two"})),
        make("work", "explicit", 20, json!({"acpProvider":"one","title":"Explicit title","cwd":"/other"})),
        make("work", "hidden", 50, json!({"acpProvider":"one","acpDraftLifecycle":{"state":"prepared"}})),
        make("work", "unidentified", 60, json!({"title":"not ACP metadata"})),
        make("personal", "history", 70, json!({"acpProvider":"one","title":"Other profile"})),
    ] {
        store.replace_snapshot(snapshot);
    }
    let ctx = DriverContext { profile: "work".into(), ..Default::default() };
    let rows = driver.list_sessions(&ctx).await.unwrap();
    let mut expected = ["empty", "explicit", "history"].map(|id| {
        let key = SessionKey::validated("work", ProviderId::Acp, id).unwrap();
        (id, store.inspect_snapshot(&key, |s| s.updated_at_ms).unwrap())
    });
    expected.sort_by(|a, b| b.1.cmp(&a.1));
    assert_eq!(rows.iter().map(|row| (row.key.conversation_id.as_str(), row.updated_at_ms)).collect::<Vec<_>>(), expected);
    let row = |id: &str| rows.iter().find(|row| row.key.conversation_id == id).unwrap();
    assert_eq!(row("history").title, "界".repeat(80));
    assert_eq!(row("history").cwd.as_deref(), Some("/repo"));
    assert_eq!(row("explicit").title, "Explicit title");
    assert_eq!(row("empty").title, "two");
    assert!(rows.iter().all(|row| row.key.profile == "work"));
    let other = DriverContext { profile: "personal".into(), ..Default::default() };
    let rows = driver.list_sessions(&other).await.unwrap();
    assert_eq!(rows.len(), 1);
    assert_eq!(rows[0].title, "Other profile");
}

#[test]
fn draft_prompt_gate_long_history_keeps_lifecycle_errors_and_normal_sent_receipt() {
    let store=SessionStore::new();
    let driver=AcpDriver::new(store.clone());
    let key=SessionKey::validated("work",ProviderId::Acp,"long-history").unwrap();
    let ctx=DriverContext{profile:"work".into(),runtime_id:Some("runtime".into()),..Default::default()};
    assert!(driver.require_adopted_draft_before_prompt(&ctx,&key,None).is_ok());
    let mut snapshot=SessionSnapshot::empty(key.clone());
    snapshot.messages=(0..10_000).map(|i|serde_json::from_value(json!({
        "id":format!("old-{i}"),"role":"assistant","text":"historical content"
    })).unwrap()).collect();
    for (ext,ok,message) in [
        (json!({}),true,""),
        (json!({"acpDraftLifecycle":{"state":"sent"}}),true,""),
        (json!({"acpDraftLifecycle":{"state":"prepared"}}),false,"ACP draft has not been adopted by its scope"),
        (json!({"acpNativeDraftAlias":{},"acpDraftLifecycle":{"state":"sent"}}),false,"ACP draft alias cannot receive a prompt"),
        (json!({"acpOptionsPreview":{}}),false,"ACP draft alias cannot receive a prompt"),
        (json!({"acpDraftLifecycle":{"state":"adopted"}}),false,"ACP draft execution is missing"),
    ] {
        snapshot.native_ext=ext;
        store.replace_snapshot(snapshot.clone());
        let result=driver.require_adopted_draft_before_prompt(&ctx,&key,None);
        assert_eq!(result.is_ok(),ok);
        if !ok {assert_eq!(result.unwrap_err().message,message);}
    }
    assert_eq!(store.inspect_snapshot(&key,|s|s.messages.len()),Some(10_000));
}

#[tokio::test]
async fn acp_authenticate_without_status_projects_identity_and_rejects_success_false() {
    let store = SessionStore::new();
    let (_tx, rx) = watch::channel(false);
    let catalog = crate::session_runtime::auth_catalog::AuthCatalog::new();
    let host = crate::acp_host::Host::new(std::env::temp_dir(), rx);
    host.attach_auth_catalog(catalog.clone());
    let mut wire = host.attach_ready_native_fixture("owner", "work", "android:linux", "gemini", "/repo");
    host.seed_test_native_auth_negotiation("work", "owner", json!({"authMethods":[
        {"id":"oauth-personal","name":"Google Sign-In"}
    ]}));
    let driver = AcpDriver::with_host(host.clone(), store);
    let ctx = DriverContext { profile: "work".into(), runtime_id: Some("android:linux".into()), ..Default::default() };

    let (failed, ()) = tokio::join!(
        driver.auth_action(&ctx, "authenticate", json!({
            "providerId": "gemini",
            "cwd": "/repo",
            "executionId": "owner",
            "methodId": "oauth-personal"
        })),
        async {
            let frame: Value = serde_json::from_str(&wire.recv().await.unwrap()).unwrap();
            assert!(host.inject_stdout_for_test("owner", "work", &json!({
                "jsonrpc": "2.0", "id": frame["id"], "result": {"success": false, "message": "Token expired"}
            }).to_string()));
        }
    );
    assert!(failed.is_err());

    let (ok, ()) = tokio::join!(
        driver.auth_action(&ctx, "authenticate", json!({
            "providerId": "gemini",
            "cwd": "/repo",
            "executionId": "owner",
            "methodId": "oauth-personal"
        })),
        async {
            let frame: Value = serde_json::from_str(&wire.recv().await.unwrap()).unwrap();
            assert!(host.inject_stdout_for_test("owner", "work", &json!({
                "jsonrpc": "2.0", "id": frame["id"], "result": {"email": "dev@example.com"}
            }).to_string()));
        }
    );
    let ok = ok.unwrap();
    assert_eq!(ok["accepted"], true);
    assert_eq!(ok["state"], "authenticated");
    assert_eq!(ok["accountLabel"], "dev@example.com");

    let rows = catalog.list_for_profile("work", Some(ProviderId::Acp));
    let acp = rows.first().unwrap();
    assert_eq!(acp.native_ext["acpProviders"]["gemini"]["phase"], "signedIn");
    assert_eq!(acp.native_ext["acpProviders"]["gemini"]["state"], "authenticated");
    assert_eq!(acp.native_ext["acpProviders"]["gemini"]["accountLabel"], "dev@example.com");
}

#[tokio::test]
async fn acp_probe_cli_auth_uses_host_mapped_extra_dirs_over_guest_home() {
    let dir = tempfile::tempdir().unwrap();
    let host_qwen_dir = dir.path().join("host-qwen");
    std::fs::create_dir_all(&host_qwen_dir).unwrap();
    std::fs::write(host_qwen_dir.join("oauth_creds.json"), r#"{"access_token":"tok"}"#).unwrap();

    let (_tx, rx) = tokio::sync::watch::channel(false);
    let catalog = crate::session_runtime::auth_catalog::AuthCatalog::new();
    let host = crate::acp_host::Host::new(dir.path().to_path_buf(), rx);
    host.attach_auth_catalog(catalog.clone());
    let driver = AcpDriver::with_host(host, SessionStore::new());
    let ctx = DriverContext {
        profile: "default".into(),
        runtime_id: Some("android:linux".into()),
        ..DriverContext::default()
    };

    let res = driver
        .auth_action(
            &ctx,
            "probe_cli_auth",
            json!({
                "providerId": "qwen",
                "registryId": "qwen-code",
                "name": "Qwen Code",
                "command": ["qwen", "--acp"],
                "homePath": "/nonexistent-guest-home",
                "extraDirs": [host_qwen_dir.to_str().unwrap()],
                "hostOnly": true,
            }),
        )
        .await
        .unwrap();

    assert_eq!(res["state"], "authenticated");
    assert_eq!(res["accountLabel"], "Qwen");
    let rows = catalog.list_for_profile("default", Some(ProviderId::Acp));
    let acp = rows.first().unwrap();
    assert_eq!(acp.native_ext["acpProviders"]["qwen"]["phase"], "signedIn");
}
