use super::*;

#[tokio::test]
async fn exercises_codex_lifecycle_attachments_config_and_native_actions() {
    let tmp = tempfile::tempdir().unwrap();
    let rollout = RolloutPaths {
        host: tmp.path().to_path_buf(),
        guest: tmp.path().to_path_buf(),
    };
    let calls: Arc<Mutex<Vec<(String, Value)>>> = Arc::new(Mutex::new(Vec::new()));
    let rec = calls.clone();
    let handler: MockRpcFn = Arc::new(move |method, params| {
        rec.lock().unwrap().push((method.to_owned(), params));
        match method {
            "turn/start" => json!({"success":true,"result":{"turn":{"id":"thr-turn","items":[],"status":"inProgress"}}}),
            "thread/turns/list" => json!({"success":true,"result":{"data":[{"id":"recent","status":"completed"}],"nextCursor":null}}),
            "thread/fork" => json!({ "success": true, "result": { "thread": { "id": "thr-forked" } } }),
            "thread/goal/get" => json!({"success":true,"result":{"goal":null}}),
            "thread/goal/set" => json!({"success":true,"result":{"goal":{"threadId":"thr-1","objective":"Ship","status":"active","tokenBudget":null,"tokensUsed":0,"timeUsedSeconds":0}}}),
            "thread/goal/clear" => json!({"success":true,"result":{"cleared":true}}),
            "thread/settings/update" => json!({
                "success": true,
                "result": {
                    "threadSettings": {
                        "model": "gpt-5-codex",
                        "effort": "high",
                        "approvalPolicy": "on-request",
                        "sandboxPolicy": { "type": "workspaceWrite" }
                    }
                }
            }),
            _ => json!({ "success": true, "result": { "ok": true } }),
        }
    });
    let store = SessionStore::new();
    let driver = CodexDriver::new(CodexSource::Mock(handler, Some(rollout)), store.clone());
    let ctx = DriverContext {
        profile: "default".to_owned(),
        ..Default::default()
    };
    let key = SessionKey::validated("default", ProviderId::Codex, "thr-1").unwrap();

    driver
        .send_turn(
            &ctx,
            &key,
            json!("Inspect these"),
            vec![
                SessionAttachment {
                    name: "pic.png".to_owned(),
                    path: "/tmp/pic.png".to_owned(),
                    is_image: true,
                    ..Default::default()
                },
                SessionAttachment {
                    name: "bin.dat".to_owned(),
                    mime_type: Some("application/octet-stream".to_owned()),
                    base64: Some(base64::engine::general_purpose::STANDARD.encode([0u8, 1, 2, 3])),
                    ..Default::default()
                },
            ],
            json!({}),
            None,
        )
        .await
        .unwrap();
    driver
        .set_config(
            &ctx,
            &key,
            json!({ "model": "gpt-5-codex", "effort": "high", "permissionMode": "auto" }),
        )
        .await
        .unwrap();
    driver.rename_session(&ctx, &key, "New Title".to_owned()).await.unwrap();
    driver.archive_session(&ctx, &key, true).await.unwrap();
    driver.archive_session(&ctx, &key, false).await.unwrap();
    let forked = driver.fork_session(&ctx, &key, json!({})).await.unwrap();
    assert_eq!(forked.key.conversation_id, "thr-forked");
    driver.compact_session(&ctx, &key, json!({})).await.unwrap();
    store.apply_delta(&key, SessionDelta::RunStateChanged { run_state: RunState::default() });
    driver.revert_session(&ctx, &key, json!({ "numTurns": 1 })).await.unwrap();

    for (act, p) in [
        ("account/read", json!({})),
        ("account/login/start", json!({ "deviceCode": true })),
        ("account/logout", json!({})),
        ("account/rateLimits/read", json!({})),
        ("model/list", json!({})),
        ("thread/queue/add", json!({ "input": [{ "type": "text", "text": "queued" }] })),
        ("thread/queue/list", json!({})),
        ("thread/queue/start", json!({})),
        ("review/start", json!({ "instructions": "Check SQL" })),
        ("hooks/list", json!({ "cwd": "/work" })),
        ("thread/goal/get", json!({})),
        ("thread/goal/set", json!({ "objective": "Ship", "status": "active" })),
        ("thread/goal/clear", json!({})),
        ("thread/memory/read", json!({})),
        ("mcpServer/oauth/login", json!({ "name": "github" })),
        ("skills/list", json!({ "cwd": "/work" })),
    ] {
        driver.native_action(&ctx, &key, act, p).await.unwrap();
    }
    driver.delete_session(&ctx, &key).await.unwrap();

    let recorded = calls.lock().unwrap().clone();
    let methods: Vec<&str> = recorded.iter().map(|(m, _)| m.as_str()).collect();
    for expected in [
        "turn/start",
        "thread/settings/update",
        "thread/name/set",
        "thread/archive",
        "thread/unarchive",
        "thread/fork",
        "thread/compact/start",
        "thread/revert",
        "account/read",
        "account/login/start",
        "account/logout",
        "account/rateLimits/read",
        "model/list",
        "thread/queue/add",
        "thread/queue/list",
        "thread/queue/start",
        "review/start",
        "hooks/list",
        "thread/goal/get",
        "thread/goal/set",
        "thread/goal/clear",
        "thread/memory/read",
        "mcpServer/oauth/login",
        "skills/list",
        "thread/delete",
    ] {
        assert!(methods.contains(&expected), "missing RPC {expected}");
    }

    let revert_call = recorded.iter().find(|(m, _)| m == "thread/revert").unwrap();
    assert_eq!(revert_call.1, json!({"threadId":"thr-1","beforeTurnId":"recent"}));
    assert!(recorded.iter().all(|(m, _)| m != "thread/rollback"));

    let turn_call = recorded.iter().find(|(m, _)| m == "turn/start").unwrap();
    let input_arr = turn_call.1["input"].as_array().unwrap();
    assert!(input_arr.iter().any(|i| i["type"] == "localImage" && i["path"] == "/tmp/pic.png"));
    assert!(input_arr[0]["text"].as_str().unwrap().contains("agclio-attachments"));

    let login_call = recorded.iter().find(|(m, _)| m == "account/login/start").unwrap();
    assert_eq!(login_call.1["type"], "chatgptDeviceCode");

    let cfg_call = recorded.iter().find(|(m, _)| m == "thread/settings/update").unwrap();
    assert_eq!(cfg_call.1["approvalPolicy"], "on-request");
    assert_eq!(cfg_call.1["sandboxPolicy"]["type"], "workspaceWrite");
}

#[tokio::test]
async fn codex_send_receipt_requires_native_turn_id_and_never_resends_unknown() {
    use crate::session_runtime::{dispatch_command, turn_submission::read_send_receipt, CommandQuery, SessionRuntime,
        types::SessionCommand};
    use axum::{extract::{State, Query}, http::{HeaderMap, StatusCode}, Json};

    for (native, expected) in [
        (json!({"success":true,"result":{"turn":{"id":"native-turn","items":[],"status":"inProgress"}}}), Some("native-turn")),
        (json!({"success":true,"result":null}), None),
        (json!({"success":true}), None),
        (json!({"success":true,"result":{}}), None),
        (json!({"success":true,"result":{"turn":{}}}), None),
        (json!({"success":true,"result":{"turn":{"id":42}}}), None),
        (json!({"success":true,"result":{"turn":{"id":""}}}), None),
        (json!({"success":true,"result":{"turn":{"id":"  "}}}), None),
    ] {
        let home = tempfile::tempdir().unwrap();
        let builder = SessionRuntime::builder_with_home(home.path().to_owned());
        let store = builder.store();
        let calls = Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let recorded = calls.clone();
        let fixture = CodexSource::Mock(Arc::new(move |method, params| {
            assert_eq!(method, "turn/start");
            assert_eq!(params["threadId"], "thread-wire");
            assert_eq!(params["input"][0]["text"], "first prompt");
            recorded.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
            native.clone()
        }), None);
        let runtime = builder.register_driver(Arc::new(CodexDriver::new(fixture, store))).build();
        let command = || serde_json::from_value::<SessionCommand>(json!({
            "command":"send","provider":"codex","conversationId":"thread-wire",
            "clientTxnId":"first-send","input":"first prompt"
        })).unwrap();
        let query = || Query(CommandQuery{profile:Some("work".into()),runtime_id:Some("runtime-a".into())});
        let first = dispatch_command(State(runtime.clone()), HeaderMap::new(), query(), Json(command())).await;
        let first_status = first.status();
        let first_body: Value = serde_json::from_slice(&axum::body::to_bytes(first.into_body(), 16384).await.unwrap()).unwrap();

        let read = read_send_receipt(State(runtime.clone()), HeaderMap::new(), query(), Json(command())).await;
        assert_eq!(read.status(), StatusCode::OK);
        let receipt: Value = serde_json::from_slice(&axum::body::to_bytes(read.into_body(), 16384).await.unwrap()).unwrap();

        let repeat = dispatch_command(State(runtime), HeaderMap::new(), query(), Json(command())).await;
        match expected {
            Some(id) => {
                assert_eq!(first_status, StatusCode::OK);
                assert_eq!(first_body["result"]["result"]["turn"]["id"], id);
                assert_eq!(receipt["receiptStatus"], "accepted");
                assert_eq!(receipt["result"]["turnId"], id);
                assert_eq!(repeat.status(), StatusCode::OK);
            }
            None => {
                assert_eq!(first_status, StatusCode::INTERNAL_SERVER_ERROR);
                assert_eq!(first_body["success"], false);
                assert!(first_body.get("outcome").is_none(), "an incomplete native reply is not a rejection");
                assert_eq!(receipt["receiptStatus"], "unconfirmed");
                assert_eq!(repeat.status(), StatusCode::CONFLICT);
            }
        }
        assert_eq!(calls.load(std::sync::atomic::Ordering::SeqCst), 1);
    }
}

#[tokio::test]
async fn exports_native_history_in_order_with_rollout_metadata_without_touching_live_store() {
    let dir = tempfile::tempdir().unwrap();
    let rollout = dir.path().join("sessions/rollout.jsonl");
    std::fs::create_dir_all(rollout.parent().unwrap()).unwrap();
    std::fs::write(&rollout, concat!(
        "{\"type\":\"turn_context\",\"payload\":{\"turn_id\":\"old\",\"model\":\"gpt-codex\",\"effort\":\"high\"}}\n",
        "{\"type\":\"token_usage_record\",\"payload\":{\"turn_id\":\"old\",\"turn_token_usage\":{\"input_tokens\":17,\"cached_input_tokens\":3,\"output_tokens\":8,\"total_tokens\":25}}}\n",
        "{\"type\":\"event_msg\",\"payload\":{\"type\":\"task_complete\",\"turn_id\":\"old\",\"duration_ms\":731}}\n",
        "{\"type\":\"turn_context\",\"payload\":{\"turn_id\":\"unlisted\",\"model\":\"unlisted\",\"effort\":\"low\"}}\n",
    )).unwrap();
    let calls = Arc::new(Mutex::new(Vec::<String>::new()));
    let records = calls.clone();
    let store = SessionStore::new();
    let key = SessionKey::validated("profile-a", ProviderId::Codex, "thread").unwrap();
    let other = SessionKey::validated("profile-a", ProviderId::Codex, "other").unwrap();
    let driver = CodexDriver::new(
        CodexSource::Mock(Arc::new(move |method, params| {
            records.lock().unwrap().push(method.to_owned());
            match method {
                "thread/turns/list" => {
                    assert_eq!(params["limit"], 100);
                    assert_eq!(params["itemsView"], "full");
                    assert_eq!(params["sortDirection"], "desc");
                    json!({"success": true, "result": {"data": [
                        {"id":"new","items":[{"type":"agentMessage","text":"done"}]},
                        {"id":"old","items":[{"type":"userMessage","content":[{"type":"localImage","path":"/work/ui.png"}]}]},
                    ]}})
                }
                "thread/read" => json!({"success": true, "result": {"thread": {
                    "id": "thread", "path": "/guest/codex/sessions/rollout.jsonl"
                }}}),
                _ => panic!("Unexpected native operation: {method}"),
            }
        }), Some(RolloutPaths { host: dir.path().to_owned(), guest: "/guest/codex".into() })),
        store.clone(),
    );
    let ctx = DriverContext { profile: key.profile.clone(), ..Default::default() };
    let response = driver.native_action(&ctx, &key, history::EXPORT_ACTION, json!({"limit":1})).await.unwrap();
    assert_eq!(response["key"], json!(key));
    assert_eq!(response["turns"][0]["id"], "old");
    assert_eq!(response["turns"][1]["id"], "new");
    assert_eq!(response["turns"][0]["items"][0]["content"][0]["path"], "/work/ui.png");
    assert_eq!(response["turnsMeta"]["old"]["model"], "gpt-codex");
    assert_eq!(response["turnsMeta"]["old"]["effort"], "high");
    assert_eq!(response["turnsMeta"]["old"]["duration_ms"], 731);
    assert_eq!(response["turnsMeta"]["old"]["usage"]["total_tokens"], 25);
    assert_eq!(response["turnsMeta"].as_object().unwrap().len(), 1);

    let mismatched = driver.native_action(&ctx, &other, history::EXPORT_ACTION, json!({})).await.unwrap();
    assert_eq!(mismatched["turns"][0]["id"], "old");
    assert_eq!(mismatched["turnsMeta"], json!({}));
    assert_eq!(*calls.lock().unwrap(), ["thread/turns/list", "thread/read", "thread/turns/list", "thread/read"]);
    assert!(store.snapshot(&key).is_none() && store.snapshot(&other).is_none());
}

#[tokio::test]
async fn codex_history_export_rejects_a_malformed_page_without_restoring_a_thread() {
    let store = SessionStore::new();
    let key = SessionKey::validated("profile-a", ProviderId::Codex, "malformed").unwrap();
    let driver = CodexDriver::new(CodexSource::Mock(Arc::new(|method, _| {
        assert_eq!(method, "thread/turns/list");
        json!({"success":true,"result":{"data":["not a turn"]}})
    }), None), store.clone());
    let ctx = DriverContext { profile: key.profile.clone(), ..Default::default() };
    assert!(driver.native_action(&ctx, &key, history::EXPORT_ACTION, json!({})).await.is_err());
    assert!(store.snapshot(&key).is_none());
}

#[tokio::test]
async fn codex_edit_reverts_only_the_validated_native_user_turn() {
    let key = SessionKey::validated("profile-a", ProviderId::Codex, "thread").unwrap();
    let store = SessionStore::new();
    let records = Arc::new(Mutex::new(Vec::<(String, Value)>::new()));
    let calls = records.clone();
    let state = Arc::new(std::sync::atomic::AtomicBool::new(false));
    let busy = state.clone();
    let outcomes = Arc::new(std::sync::atomic::AtomicUsize::new(0));
    let native = outcomes.clone();
    let driver = CodexDriver::new(CodexSource::Mock(Arc::new(move |method, params| {
        calls.lock().unwrap().push((method.to_owned(), params));
        match method {
            "thread/turns/list" => json!({"success":true,"result":{"data":[
                {"id":"new","status":if busy.load(std::sync::atomic::Ordering::SeqCst) {"inProgress"} else {"completed"},
                 "items":[{"id":"reply","type":"agentMessage","text":"done"}]},
                {"id":"old","status":"completed","items":[{"id":"user","type":"userMessage",
                 "content":[{"type":"text","text":"first line"},{"type":"localImage","path":"/img.png"},{"type":"text","text":"second line"}]}]},
            ]}}),
            "thread/revert" if native.load(std::sync::atomic::Ordering::SeqCst) == 2 =>
                json!({"success":true,"result":{"thread":{"id":"other-thread"}}}),
            "thread/revert" => json!({"success":true,"result":{"thread":{"id":"thread"}}}),
            "thread/resume" if native.load(std::sync::atomic::Ordering::SeqCst) == 1 =>
                json!({"success":false,"error":"native refresh failed"}),
            "thread/resume" => json!({"success":true,"result":{"thread":{"id":"thread","turns":[]}}}),
            _ => panic!("Unexpected Codex RPC: {method}"),
        }
    }), None), store.clone());
    let ctx = DriverContext { profile: key.profile.clone(), ..Default::default() };
    let result = driver.native_action(&ctx, &key, history::EDIT_ACTION,
        json!({"messageId":"user","beforeTurnId":"do-not-trust"})).await.unwrap();
    assert_eq!(result["key"], json!(key));
    assert_eq!(result["text"], "first line\nsecond line");
    assert_eq!(records.lock().unwrap()[1], ("thread/revert".into(),json!({"threadId":"thread","beforeTurnId":"old"})));
    assert_eq!(records.lock().unwrap()[2], ("thread/resume".into(),json!({"threadId":"thread","excludeTurns":true})));
    assert!(result.get("refreshError").is_none());
    assert!(store.snapshot(&key).is_some());
    native_test_edit_receipts(&driver, &ctx, &key, &outcomes).await;

    assert!(driver.native_action(&ctx, &key, history::EDIT_ACTION, json!({"messageId":"reply"})).await.is_err());
    state.store(true,std::sync::atomic::Ordering::SeqCst);
    assert!(driver.native_action(&ctx, &key, history::EDIT_ACTION, json!({"messageId":"user"})).await.is_err());
    let calls = records.lock().unwrap();
    assert_eq!(calls.iter().filter(|(method, _)| method == "thread/revert").count(), 3);
    assert_eq!(calls.iter().filter(|(method, _)| method == "thread/resume").count(), 2);
}

async fn native_test_edit_receipts(driver: &CodexDriver, ctx: &DriverContext, key: &SessionKey,
    outcome: &std::sync::atomic::AtomicUsize) {
    outcome.store(1, std::sync::atomic::Ordering::SeqCst);
    let refreshed = driver.native_action(ctx, key, history::EDIT_ACTION, json!({"messageId":"user"})).await.unwrap();
    assert_eq!(refreshed["text"], "first line\nsecond line");
    assert_eq!(refreshed["refreshError"], "native refresh failed");

    outcome.store(2, std::sync::atomic::Ordering::SeqCst);
    let error = driver.native_action(ctx, key, history::EDIT_ACTION, json!({"messageId":"user"})).await.unwrap_err();
    assert!(error.message.contains("unexpected thread"));
    outcome.store(0, std::sync::atomic::Ordering::SeqCst);
}

#[tokio::test]
async fn codex_edit_does_not_fall_back_to_count_based_rollback() {
    let key = SessionKey::validated("default", ProviderId::Codex, "thread").unwrap();
    let driver = CodexDriver::new(CodexSource::Mock(Arc::new(move |method, _| match method {
        "thread/turns/list" => json!({"success":true,"result":{"data":[
            {"id":"t","items":[{"id":"u","type":"userMessage","content":[{"type":"text","text":"one"}]}]}
        ]}}),
        "thread/revert" => json!({"success":false,"error":"method not found"}),
        _ => panic!("Unsupported revert must not guess another native mutation: {method}"),
    }), None), SessionStore::new());
    let ctx = DriverContext { profile: key.profile.clone(), ..Default::default() };
    assert!(driver.native_action(&ctx, &key, history::EDIT_ACTION, json!({"messageId":"u"})).await.is_err());
}

#[tokio::test]
async fn compact_dispatch_never_synthesizes_running_or_clears_a_live_turn() {
    let key = SessionKey::validated("profile-a", ProviderId::Codex, "thread").unwrap();
    let store = SessionStore::new();
    let mut snapshot = SessionSnapshot::empty(key.clone());
    snapshot.run_state.phase = RunPhase::Running;
    snapshot.run_state.active_turn_id = Some("original-turn".to_owned());
    let previous_revision = store.replace_snapshot(snapshot).revision;
    let fail = Arc::new(std::sync::atomic::AtomicBool::new(false));
    let reject = fail.clone();
    let driver = CodexDriver::new(CodexSource::Mock(Arc::new(move |method, params| {
        assert_eq!(method, "thread/compact/start");
        assert_eq!(params, json!({"threadId":"thread"}));
        if reject.load(std::sync::atomic::Ordering::SeqCst) {
            json!({"success":false,"error":"native rejected request"})
        } else {
            json!({"success":true,"result":{}})
        }
    }), None), store.clone());
    let ctx = DriverContext { profile: key.profile.clone(), ..Default::default() };

    driver.compact_session(&ctx, &key, json!({"threadId":"foreign","text":"/compact"})).await.unwrap();
    fail.store(true, std::sync::atomic::Ordering::SeqCst);
    assert!(driver.compact_session(&ctx, &key, json!({})).await.is_err());
    let retained = store.snapshot(&key).unwrap();
    assert_eq!(retained.revision, previous_revision);
    assert_eq!(retained.run_state.active_turn_id.as_deref(), Some("original-turn"));
}

#[test]
fn semantic_controls_use_native_start_shape_and_explicit_plan_only() {
    let mut start = json!({"permissionMode":"auto","model":"model-a"});
    apply_permission_overrides(&mut start,false).unwrap();
    assert_eq!(start["sandbox"],"workspace-write");
    assert!(start.get("sandboxPolicy").is_none() && start.get("collaborationMode").is_none());
    let mut turn = json!({"permissionMode":"auto","model":"model-a"});
    apply_permission_overrides(&mut turn,true).unwrap();
    assert_eq!(turn["sandboxPolicy"]["type"],"workspaceWrite");
    assert!(turn.get("collaborationMode").is_none());
    let mut plan=json!({"permissionMode":"inherit","model":"model-a","planMode":true});
    apply_permission_overrides(&mut plan,true).unwrap();
    assert_eq!(plan["collaborationMode"]["mode"],"plan");
    assert!(plan.get("approvalPolicy").is_none());
    let mut no_model=json!({"planMode":false});
    assert!(apply_permission_overrides(&mut no_model,true).is_err());
    let mut named=json!({"permissionMode":"native::read-only","sandboxPolicy":{"type":"dangerFullAccess"}});
    apply_permission_overrides(&mut named,true).unwrap();
    assert_eq!(named["permissions"],":read-only");
    assert!(named.get("sandboxPolicy").is_none());
}

#[test]
fn native_catalog_extensions_preserve_vendor_arguments() {
    let payload=json!({"pluginId":"example","cwds":["/workspace"]});
    for action in ["plugin/list","plugin/install","marketplace/add","config/read","config/batchWrite","skills/config/write","config/mcpServer/reload"] {
        let (method,params,_)=resolve_codex_native_action(action,"catalog",payload.clone()).unwrap();
        assert_eq!(method,action);assert_eq!(params,payload);
    }
    let (_,params,_)=resolve_codex_native_action("mcpServer/oauth/login","catalog",json!({"name":"sample"})).unwrap();
    assert!(params.get("threadId").is_none());
}

#[tokio::test]
async fn product_defaults_are_durable_and_profile_isolated(){
 let dir=tempfile::tempdir().unwrap();let handler:MockRpcFn=Arc::new(|_,_|json!({"success":true,"result":{}}));
 let ctx=DriverContext{profile:"default".into(),..Default::default()};let key=SessionKey::validated("default",ProviderId::Codex,"provider-defaults").unwrap();
 let driver=CodexDriver::new(CodexSource::Mock(handler.clone(),None),SessionStore::with_home_dir(dir.path().to_owned()));
 let value=driver.native_action(&ctx,&key,"chat/defaults/importAndroidLegacy",json!({"model":"m1","effort":"high","permissionMode":"full"})).await.unwrap();assert_eq!(value["model"],"m1");assert!(value.get("permissionMode").is_none());
 let driver=CodexDriver::new(CodexSource::Mock(handler,None),SessionStore::with_home_dir(dir.path().to_owned()));let reread=driver.native_action(&ctx,&key,"chat/defaults/read",json!({})).await.unwrap();assert_eq!(reread["effort"],"high");
 let other=DriverContext{profile:"other".into(),..ctx};let other_key=SessionKey::validated("other",ProviderId::Codex,"provider-defaults").unwrap();let empty=driver.native_action(&other,&other_key,"chat/defaults/read",json!({})).await.unwrap();assert!(empty["model"].is_null());
}

#[tokio::test]
async fn goal_dispatch_only_accepts_native_receipts_and_never_repeats_mutations() {
    let calls = Arc::new(Mutex::new(Vec::<(String,Value)>::new()));
    let replies = Arc::new(Mutex::new(std::collections::VecDeque::<Value>::new()));
    let rec = calls.clone();
    let wire = replies.clone();
    let driver = CodexDriver::new(CodexSource::Mock(Arc::new(move |method,params| {
        rec.lock().unwrap().push((method.to_owned(),params));
        wire.lock().unwrap().pop_front().expect("unexpected RPC or duplicate mutation")
    }),None),SessionStore::new());
    let ctx = DriverContext { profile:"default".into(), ..Default::default() };
    let key=SessionKey::validated("default",ProviderId::Codex,"real-thread").unwrap();
    for (argument,method,params,result) in [
        ("status","thread/goal/get",json!({"threadId":"real-thread"}),json!({"goal":null})),
        ("Ship","thread/goal/set",json!({"threadId":"real-thread","origin":"user","objective":"Ship","status":"active"}),json!({"goal":{"threadId":"real-thread","objective":"Ship","status":"active","tokenBudget":null,"tokensUsed":5,"timeUsedSeconds":2}})),
        ("pause","thread/goal/set",json!({"threadId":"real-thread","origin":"user","status":"paused"}),json!({"goal":{"threadId":"real-thread","objective":"Ship","status":"paused","tokenBudget":null,"tokensUsed":5,"timeUsedSeconds":2}})),
        ("resume","thread/goal/set",json!({"threadId":"real-thread","origin":"user","status":"active"}),json!({"goal":{"threadId":"real-thread","objective":"Ship","status":"active","tokenBudget":null,"tokensUsed":5,"timeUsedSeconds":2}})),
        ("budget 50","thread/goal/set",json!({"threadId":"real-thread","origin":"user","tokenBudget":50}),json!({"goal":{"threadId":"real-thread","objective":"Ship","status":"active","tokenBudget":50,"tokensUsed":5,"timeUsedSeconds":2}})),
    ] {
        replies.lock().unwrap().push_back(json!({"success":true,"result":result}));
        let reply=driver.native_action(&ctx,&key,"thread/goal/dispatch",json!({"argument":argument})).await.unwrap();
        assert_eq!(reply["result"],result);
        assert_eq!(calls.lock().unwrap().pop().unwrap(),(method.to_owned(),params));
    }
    replies.lock().unwrap().extend([
        json!({"success":true,"result":{"cleared":true}}),
        json!({"success":true,"result":{"goal":null}}),
    ]);
    let reply=driver.native_action(&ctx,&key,"thread/goal/dispatch",json!({"argument":"clear"})).await.unwrap();
    assert_eq!(reply["result"],json!({"cleared":true,"goal":null}));
    assert_eq!(std::mem::take(&mut *calls.lock().unwrap()),vec![
        ("thread/goal/clear".into(),json!({"threadId":"real-thread","origin":"user"})),
        ("thread/goal/get".into(),json!({"threadId":"real-thread"})),
    ]);

    for response in [
        json!({"success":true,"result":{}}),
        json!({"success":true,"result":{"goal":null}}),
        json!({"success":true,"result":{"goal":{"threadId":"other-thread","objective":"Ship","status":"active","tokenBudget":null,"tokensUsed":0,"timeUsedSeconds":0}}}),
        json!({"success":false,"error":"native timeout","outcome":"unknown"}),
    ] {
        replies.lock().unwrap().push_back(response);
        let err=driver.native_action(&ctx,&key,"thread/goal/dispatch",json!({"argument":"pause"})).await.unwrap_err();
        assert_eq!(err.outcome,Some("unknown"));
        assert_eq!(std::mem::take(&mut *calls.lock().unwrap()).len(),1);
    }
    replies.lock().unwrap().extend([
        json!({"success":true,"result":{"cleared":false}}),
        json!({"success":false,"error":"native observation failed","outcome":"notDispatched"}),
    ]);
    let err=driver.native_action(&ctx,&key,"thread/goal/dispatch",json!({"argument":"clear"})).await.unwrap_err();
    assert_eq!(err.message,"native observation failed");
    assert_eq!(err.outcome,Some("unknown"));
    assert_eq!(std::mem::take(&mut *calls.lock().unwrap()).len(),2);
    assert!(replies.lock().unwrap().is_empty());
}

#[tokio::test]
async fn list_sessions_cleans_expansion_tags_from_preview() {
    let driver = CodexDriver::new(
        CodexSource::Mock(
            Arc::new(|method, _params| {
                assert_eq!(method, "thread/list");
                json!({
                    "success": true,
                    "result": {
                        "data": [
                            {
                                "id": "thr-clean-1",
                                "preview": "<antigem-expansion command=\"\">hidden context</antigem-expansion>\n\nFix session loss bug",
                                "updatedAt": 1700000000i64
                            },
                            {
                                "id": "thr-clean-2",
                                "preview": "<antigem-expansion command=\"\">only hidden context",
                                "updatedAt": 1700000001i64
                            }
                        ]
                    }
                })
            }),
            None,
        ),
        SessionStore::new(),
    );
    let ctx = DriverContext {
        profile: "default".into(),
        ..Default::default()
    };
    let rows = driver.list_sessions(&ctx).await.unwrap();
    assert_eq!(rows.len(), 2);
    assert_eq!(rows[0].title, "Fix session loss bug");
    assert_eq!(rows[1].title, "Codex");
    assert_eq!(rows[0].updated_at_ms, 1700000000000);
    assert_eq!(rows[1].updated_at_ms, 1700000001000);
}

#[tokio::test]
async fn list_sessions_follows_all_pages_and_deduplicates_native_ids() {
    let calls = Arc::new(Mutex::new(Vec::<Value>::new()));
    let trace = calls.clone();
    let driver = CodexDriver::new(CodexSource::Mock(Arc::new(move |method, params| {
        assert_eq!(method, "thread/list");
        trace.lock().unwrap().push(params.clone());
        match params["cursor"].as_str() {
            None => json!({"success":true,"result":{"data":[{"id":"a","createdAt":1700000000,"updatedAt":1700000001}],"nextCursor":"next"}}),
            Some("next") => json!({"success":true,"result":{"data":[{"id":"a","updatedAt":1700000001},{"id":"b","createdAt":1600000000}],"nextCursor":"last"}}),
            Some("last") => json!({"success":true,"result":{"data":[{"id":"c","updatedAt":1500000000}],"nextCursor":null}}),
            _ => panic!("unexpected native cursor"),
        }
    }), None), SessionStore::new());
    let ctx = DriverContext {profile:"default".into(), ..Default::default()};
    let rows = driver.list_sessions(&ctx).await.unwrap();
    assert_eq!(rows.iter().map(|row| row.key.conversation_id.as_str()).collect::<Vec<_>>(), vec!["a","b","c"]);
    assert_eq!(rows[0].native_ext["createdAtMs"], 1700000000000i64);
    assert_eq!(rows[1].updated_at_ms, 1600000000000);
    assert_eq!(*calls.lock().unwrap(), vec![json!({"modelProviders":[]}),json!({"modelProviders":[],"cursor":"next"}),json!({"modelProviders":[],"cursor":"last"})]);
}

#[tokio::test]
async fn list_sessions_late_failure_or_cycle_is_not_partial_success() {
    let ctx = DriverContext {profile:"default".into(), ..Default::default()};
    for repeated in [false,true] {
        let driver = CodexDriver::new(CodexSource::Mock(Arc::new(move |_, params| {
            if params["cursor"].is_null() || repeated {
                json!({"success":true,"result":{"data":[{"id":"a","updatedAt":1700000000}],"nextCursor":"next"}})
            } else {
                json!({"success":false,"error":"native page unavailable"})
            }
        }), None),SessionStore::new());
        assert!(driver.list_sessions(&ctx).await.is_err());
    }
}

#[tokio::test]
async fn resume_session_preserves_running_live_snapshot() {
    let store = SessionStore::new();
    let key = SessionKey::validated("default", ProviderId::Codex, "thr-running").unwrap();
    let mut live = SessionSnapshot::empty(key.clone());
    live.run_state.phase = RunPhase::Running;
    live.run_state.active_turn_id = Some("turn-1".into());
    store.replace_snapshot(live);

    let called = Arc::new(std::sync::atomic::AtomicBool::new(false));
    let flag = called.clone();
    let driver = CodexDriver::new(
        CodexSource::Mock(
            Arc::new(move |_method, _params| {
                flag.store(true, std::sync::atomic::Ordering::SeqCst);
                json!({"success": true, "result": {}})
            }),
            None,
        ),
        store,
    );
    let ctx = DriverContext {
        profile: "default".into(),
        ..Default::default()
    };
    let resumed = driver.resume_session(&ctx, &key, json!({})).await.unwrap();
    assert_eq!(resumed.run_state.phase, RunPhase::Running);
    assert_eq!(resumed.run_state.active_turn_id.as_deref(), Some("turn-1"));
    assert!(!called.load(std::sync::atomic::Ordering::SeqCst));
}

#[tokio::test]
async fn list_sessions_merges_active_store_snapshot_missing_from_thread_list() {
    let store = SessionStore::new();
    let live_key = SessionKey::validated("default", ProviderId::Codex, "thr-live-unindexed").unwrap();
    let mut live = SessionSnapshot::empty(live_key.clone());
    live.run_state.phase = RunPhase::Running;
    live.updated_at_ms = 1700000009000;
    live.messages.push(crate::session_runtime::types::SessionMessage {
        id: "u-1".into(),
        role: "user".into(),
        text: "<antigem-expansion command=\"\">hidden</antigem-expansion>\n\nLive background turn".into(),
        thought: None,
        tool_calls: Vec::new(),
        blocks: Vec::new(),
        content_rev: 1,
        turn_id: Some("turn-live-1".into()),
        streaming: false,
        meta: json!({}),
        updated_at_ms: 1700000009000,
    });
    store.replace_snapshot(live);

    let indexed_key = SessionKey::validated("default", ProviderId::Codex, "thr-indexed").unwrap();
    let mut indexed = SessionSnapshot::empty(indexed_key);
    indexed.run_state.phase = RunPhase::Running;
    indexed.updated_at_ms = 1700000005000;
    store.replace_snapshot(indexed);

    let driver = CodexDriver::new(
        CodexSource::Mock(
            Arc::new(|method, _params| {
                assert_eq!(method, "thread/list");
                json!({
                    "success": true,
                    "result": {
                        "data": [
                            {
                                "id": "thr-indexed",
                                "preview": "Already indexed thread",
                                "updatedAt": 1700000005i64
                            }
                        ]
                    }
                })
            }),
            None,
        ),
        store,
    );
    let ctx = DriverContext {
        profile: "default".into(),
        ..Default::default()
    };
    let rows = driver.list_sessions(&ctx).await.unwrap();
    assert_eq!(rows.len(), 2);
    assert_eq!(rows[0].key.conversation_id, "thr-live-unindexed");
    assert_eq!(rows[0].title, "Live background turn");
    assert_eq!(rows[0].phase, RunPhase::Running);
    assert_eq!(rows[1].key.conversation_id, "thr-indexed");
    assert_eq!(rows[1].phase, RunPhase::Running);
}

#[tokio::test]
async fn codex_cold_history_reuses_native_paging_without_loading_threads() {
    let store = SessionStore::new();
    let parent = SessionKey::validated("profile-a", ProviderId::Codex, "parent").unwrap();
    let calls = Arc::new(Mutex::new(Vec::<String>::new()));
    let trace = calls.clone();
    let driver = CodexDriver::new(CodexSource::Mock(Arc::new(move |method, params| {
        trace.lock().unwrap().push(method.to_owned());
        match method {
            "thread/read" => {
                assert_eq!(params["threadId"], "child");
                json!({"success":true,"result":{"thread":{"id":"child","source":{"subAgent":{"thread_spawn":{"parent_thread_id":"parent"}}},"status":{"type":"idle"}}}})
            }
            "thread/turns/list" if params["threadId"] == "parent" => {
                assert_eq!(params["limit"], 50);
                json!({"success":true,"result":{"data":[]}})
            }
            "thread/turns/list" => {
                assert_eq!(params["threadId"], "child");
                assert_eq!(params["limit"], 30);
                assert_eq!(params["itemsView"], "full");
                if params["cursor"].is_null() {
                    json!({"success":true,"result":{"data":[{"id":"new","status":"completed","items":[{"id":"a","type":"agentMessage","text":"answer"}]}],"nextCursor":"old-page"}})
                } else {
                    assert_eq!(params["cursor"], "old-page");
                    json!({"success":true,"result":{"data":[{"id":"old","items":[{"id":"q","type":"userMessage","content":[{"text":"question"}]}]}],"nextCursor":null}})
                }
            }
            _ => panic!("Unexpected native history operation: {method}")
        }
    }), None), store.clone());
    let ctx = DriverContext { profile:parent.profile.clone(), ..Default::default() };
    let empty = driver.native_action(&ctx, &parent, history::READ_ACTION, json!({})).await.unwrap();
    assert_eq!(empty["messages"], json!([]));
    assert_eq!(empty["truncated"], false);
    let child = driver.native_action(&ctx, &parent, history::READ_ACTION, json!({"childId":"child"})).await.unwrap();
    assert_eq!(child["threadId"], "child");
    assert_eq!(child["messages"], json!([
        {"id":"q","sequence":0,"text":"question","role":"user"},
        {"id":"a","sequence":1,"text":"answer","role":"assistant"},
    ]));
    assert_eq!(child["turnCount"], 2);
    assert_eq!(child["latestTurn"]["status"], "completed");
    assert_eq!(*calls.lock().unwrap(), ["thread/turns/list","thread/read","thread/turns/list","thread/turns/list"]);
    assert!(store.snapshot(&parent).is_none());
}

#[tokio::test]
async fn codex_cold_history_rejects_wrong_child_and_repeated_cursor() {
    let parent = SessionKey::validated("profile-a", ProviderId::Codex, "parent").unwrap();
    let driver = CodexDriver::new(CodexSource::Mock(Arc::new(|method, params| {
        match method {
            "thread/read" => json!({"success":true,"result":{"thread":{"id":params["threadId"], "parentThreadId":if params["threadId"] == "other-child" {"other-parent"} else {"parent"}}}}),
            "thread/turns/list" => {
                assert_eq!(params["threadId"], "child");
                json!({"success":true,"result":{"data":[],"nextCursor":"repeated"}})
            }
            _ => panic!("Unexpected native operation: {method}"),
        }
    }), None), SessionStore::new());
    let ctx = DriverContext { profile:parent.profile.clone(), ..Default::default() };
    assert!(driver.native_action(&ctx, &parent, history::READ_ACTION, json!({"childId":"other-child"})).await.is_err());
    assert!(driver.native_action(&ctx, &parent, history::READ_ACTION, json!({"childId":"child"})).await.is_err());
}

#[tokio::test]
async fn native_children_and_terminal_inventory_use_original_parent_and_reviewed_process() {
    let calls = Arc::new(Mutex::new(Vec::<String>::new()));
    let trace = calls.clone();
    let driver = CodexDriver::new(CodexSource::Mock(Arc::new(move |method, params| {
        trace.lock().unwrap().push(method.to_owned());
        match method {
            "thread/list" if params["parentThreadId"] == "parent" =>
                json!({"success":false,"code":-32602}),
            "thread/list" if params["archived"] == true => json!({"success":true,"result":{"data":[]}}),
            "thread/list" => json!({"success":true,"result":{"data":[
                {"id":"child","source":{"subAgent":{"thread_spawn":{"parent_thread_id":"parent"}}}},
                {"id":"unrelated","parentThreadId":"another"}
            ]}}),
            "thread/backgroundTerminals/list" => json!({"success":true,"result":{"data":[
                {"processId":"process","itemId":"item","command":"ls"}]}}),
            "thread/backgroundTerminals/terminate" => {
                assert_eq!(params,json!({"threadId":"parent","processId":"process"}));
                json!({"success":true,"result":{"terminated":true}})
            }
            _ => panic!("Unexpected native operation: {method}"),
        }
    }),None), SessionStore::new());
    let key = SessionKey::validated("default",ProviderId::Codex,"parent").unwrap();
    let ctx = DriverContext{profile:"default".into(),..Default::default()};
    let children = driver.native_action(&ctx,&key,inventory::CHILDREN,json!({})).await.unwrap();
    assert_eq!(children["children"].as_array().unwrap().len(),1);
    assert_eq!(children["children"][0]["id"],"child");
    assert!(driver.native_action(&ctx,&key,inventory::TERMINATE,
        json!({"processId":"process","itemId":"other","command":"ls"})).await.is_err());
    assert_eq!(driver.native_action(&ctx,&key,inventory::TERMINATE,
        json!({"processId":"process","itemId":"item","command":"ls"})).await.unwrap()["terminated"],true);
    assert_eq!(calls.lock().unwrap().iter().filter(|m|*m=="thread/backgroundTerminals/terminate").count(),1);
}

#[tokio::test]
async fn empty_settings_ack_never_overwrites_native_observed_effort() {
    let store = SessionStore::new();
    let key = SessionKey::validated("default", ProviderId::Codex, "settings-ack").unwrap();
    let ctx = DriverContext {profile: key.profile.clone(), ..Default::default()};
    let driver = CodexDriver::new(CodexSource::Mock(Arc::new(|method, params| {
        assert_eq!(method, "thread/settings/update");
        assert_eq!(params["effort"], "high");
        json!({"success":true,"result":{}})
    }), None), store.clone());
    merge_config_options(&store, &key, extract_config_options(&json!({"effort":"medium"})));
    driver.set_config(&ctx, &key, json!({"effort":"high"})).await.unwrap();
    assert_eq!(store.snapshot(&key).unwrap().config_options.iter().find(|o|o.id=="effort").unwrap().value, "medium");
}

#[test]
fn codex_model_wire_slug_is_not_preset_identity() {
    assert_eq!(codex_model_slug(&json!({"id":"preset","model":"wire-slug"})), Some("wire-slug"));
    assert_eq!(codex_model_slug(&json!({"id":"legacy-slug"})), Some("legacy-slug"));
}

#[tokio::test]
async fn native_codex_media_inputs_preserve_uploaded_audio_and_inline_bytes() {
    // The common attachment picker supplies reference-only paths for physical
    // uploads. Raw audio is a native UserInput, not a text file descriptor.
    let attachments = vec![
        SessionAttachment { name:"voice.mp3".into(), path:"/runtime/uploads/voice.mp3".into(),
            mime_type:Some("audio/mpeg".into()), reference:true, ..Default::default() },
        SessionAttachment { mime_type:Some("audio/wav".into()),
            url:Some("data:audio/wav;base64,AA==".into()), ..Default::default() },
        SessionAttachment { mime_type:Some("audio/wav".into()),
            base64:Some("AQ==".into()), ..Default::default() },
        SessionAttachment { mime_type:Some("image/png".into()),
            base64:Some("Ag==".into()), reference:true, ..Default::default() },
        SessionAttachment { path:"/runtime/uploads/clip.mp4".into(),
            mime_type:Some("video/mp4".into()), is_audio:true, reference:true, ..Default::default() },
    ];
    let result = build_codex_turn_inputs(&json!("Inspect media"), &attachments, &json!({}), None).await.unwrap();
    assert_eq!(result, vec![
        json!({"type":"text","text":"Inspect media"}),
        json!({"type":"localAudio","path":"/runtime/uploads/voice.mp3"}),
        json!({"type":"audio","url":"data:audio/wav;base64,AA=="}),
        json!({"type":"audio","url":"data:audio/wav;base64,AQ=="}),
        json!({"type":"image","url":"data:image/png;base64,Ag=="}),
    ]);
}
#[tokio::test]
async fn shared_audio_path_takes_precedence_over_optional_inline_copy() {
    let input = build_codex_turn_inputs(&json!("Listen"), &[SessionAttachment {
        path:"/runtime/uploads/song.mp3".into(), mime_type:Some("audio/mpeg".into()),
        reference:true, base64:Some("AA==".into()), ..Default::default()
    }], &json!({}), None).await.unwrap();
    assert_eq!(input[1], json!({"type":"localAudio","path":"/runtime/uploads/song.mp3"}));
}


#[tokio::test]
async fn generic_revert_calls_only_the_native_boundary_method() {
    let calls: Arc<Mutex<Vec<(String, Value)>>> = Arc::new(Mutex::new(Vec::new()));
    let rec = calls.clone();
    let handler: MockRpcFn = Arc::new(move |method, params| {
        rec.lock().unwrap().push((method.to_owned(), params));
        match method {
            "thread/turns/list" => json!({"success":true,"result":{"data":[
                {"id":"latest","status":"completed"},{"id":"earlier","status":"completed"}
            ],"nextCursor":null}}),
            "thread/revert" => json!({"success":false,"error":"Codex RPC response timed out","outcome":"unknown"}),
            _ => panic!("unexpected RPC {method}"),
        }
    });
    let driver = CodexDriver::new(CodexSource::Mock(handler, None), SessionStore::new());
    let ctx = DriverContext {profile:"default".to_owned(),..Default::default()};
    let key = SessionKey::validated("default", ProviderId::Codex, "thread").unwrap();
    assert!(driver.revert_session(&ctx, &key, json!({"beforeTurnId":"exact"})).await.is_err());
    assert!(driver.revert_session(&ctx, &key, json!({"numTurns":2})).await.is_err());
    let rows = calls.lock().unwrap();
    assert_eq!(rows.len(), 3);
    assert_eq!(rows[0], ("thread/revert".to_owned(),json!({"threadId":"thread","beforeTurnId":"exact"})));
    assert_eq!(rows[1].0, "thread/turns/list");
    assert_eq!(rows[2], ("thread/revert".to_owned(),json!({"threadId":"thread","beforeTurnId":"earlier"})));
}

#[path = "codex_supplement_tests.rs"]
mod supplement;

#[tokio::test]
async fn codex_resume_cannot_erase_cached_transcript_or_overwrite_a_new_native_delta() {
    let ctx=DriverContext{profile:"default".into(),..Default::default()};
    let key=SessionKey::validated("default",ProviderId::Codex,"history").unwrap();
    let store=SessionStore::new();
    let cached=build_codex_snapshot_with_store(None,&key,&json!({"thread":{"turns":[{"id":"t","status":"completed","items":[{"type":"userMessage","id":"cached","content":[{"type":"text","text":"keep"}]}]}]}}));
    store.replace_snapshot(cached);
    let invalid=CodexDriver::new(CodexSource::Mock(Arc::new(|_,_|json!({"success":true,"result":{"thread":{"id":"history"}}})),None),store.clone());
    assert!(invalid.resume_session(&ctx,&key,json!({})).await.is_err());
    assert_eq!(store.snapshot(&key).unwrap().messages[0].text,"keep");
    let concurrent=store.clone();let target=key.clone();
    let driver=CodexDriver::new(CodexSource::Mock(Arc::new(move |method,_|{
        match method {
            "thread/resume" => json!({"success":true,"result":{"thread":{"id":"history","turns":[]}}}),
            "thread/turns/list" => {
                // A live event during the paged history read must still win.
                concurrent.apply_delta(&target,SessionDelta::MessageAppend{message_id:"live".into(),role:"assistant".into(),turn_id:Some("new".into()),delta:"fresh".into()});
                json!({"success":true,"result":{"data":[],"nextCursor":null}})
            }
            _ => panic!("Unexpected native RPC: {method}"),
        }
    }),None),store.clone());
    let read=driver.resume_session(&ctx,&key,json!({})).await.unwrap();
    assert!(read.messages.iter().any(|m|m.id=="live"&&m.text=="fresh"));
}


#[tokio::test]
async fn resume_hydrates_thin_native_history_in_order_before_publication() {
    let key = SessionKey::validated("default", ProviderId::Codex, "thin").unwrap();
    let store = SessionStore::new();
    let mut cached=SessionSnapshot::empty(key.clone());
    cached.messages=serde_json::from_value(json!([{"id":"old","role":"assistant","text":"cached", "updatedAtMs":1700000000500i64}])).unwrap();
    store.replace_snapshot(cached);
    let records = Arc::new(Mutex::new(Vec::<String>::new()));
    let captured = records.clone();
    let driver = CodexDriver::new(CodexSource::Mock(Arc::new(move |method, params| {
        captured.lock().unwrap().push(method.to_owned());
        match method {
            "thread/resume" => {
                assert_eq!(params["excludeTurns"], true);
                json!({"success":true,"result":{"thread":{"id":"thin","turns":[],"cwd":"/fixture","createdAt":1700000000,"updatedAt":1700000002},
                    "turnsBackwardsCursor":"resume-inclusive"}})
            }
            "thread/turns/list" => {
                assert_eq!(params["sortDirection"], "desc");
                assert_eq!(params["itemsView"], "full");
                let (id, text, next) = match params["cursor"].as_str() {
                    Some("resume-inclusive") => ("new", "latest", json!("old-page")),
                    Some("old-page") => ("old", "earlier", Value::Null),
                    _ => panic!("Unexpected native cursor"),
                };
                json!({"success":true,"result":{"data":[{"id":id,"status":"completed","itemsView":"full","startedAt":1700000000,"completedAt":1700000002,
                    "items":[{"id":id,"type":"agentMessage","text":text}]}],"nextCursor":next}})
            }
            _ => panic!("Unexpected native RPC: {method}"),
        }
    }), None), store.clone());
    let ctx = DriverContext { profile: key.profile.clone(), ..Default::default() };
    let snapshot = driver.resume_session(&ctx, &key, json!({})).await.unwrap();
    assert_eq!(snapshot.messages.iter().map(|m| m.text.as_str()).collect::<Vec<_>>(),
        ["earlier", "latest"]);
    assert_eq!(snapshot.messages[0].updated_at_ms,1700000000500i64);
    assert_eq!(snapshot.native_ext["thread"]["cwd"],"/fixture");
    assert!(snapshot.native_ext["thread"].get("turns").is_none());
    assert_eq!(*records.lock().unwrap(), ["thread/resume", "thread/turns/list", "thread/turns/list"]);
}

#[tokio::test]
async fn resume_keeps_cached_history_on_late_failure_or_cursor_cycle() {
    for cycle in [false, true] {
        let key = SessionKey::validated("default", ProviderId::Codex, "thin").unwrap();
        let store = SessionStore::new();
        let mut cached = SessionSnapshot::empty(key.clone());
        cached.messages = serde_json::from_value(json!([{"id":"cached","role":"assistant","text":"keep"}])).unwrap();
        let saved = store.replace_snapshot(cached);
        let driver = CodexDriver::new(CodexSource::Mock(Arc::new(move |method, params| {
            match method {
                "thread/resume" => json!({"success":true,"result":{"thread":{"id":"thin","turns":[]}}}),
                "thread/turns/list" if params["cursor"].is_null() =>
                    json!({"success":true,"result":{"data":[{"id":"new","items":[],"status":"completed"}],"nextCursor":"next"}}),
                "thread/turns/list" if cycle =>
                    json!({"success":true,"result":{"data":[{"id":"old","items":[],"status":"completed"}],"nextCursor":"next"}}),
                "thread/turns/list" => json!({"success":false,"error":"native page read failed"}),
                _ => panic!("Unexpected native RPC: {method}"),
            }
        }), None), store.clone());
        let ctx = DriverContext { profile:key.profile.clone(), ..Default::default() };
        assert!(driver.resume_session(&ctx, &key, json!({})).await.is_err());
        let after = store.snapshot(&key).unwrap();
        assert_eq!(after.revision, saved.revision);
        assert_eq!(after.messages[0].text, "keep");
    }
}

#[tokio::test]
async fn resume_retries_only_explicit_native_thin_parameter_rejection() {
    for explicit in [true, false] {
        let key = SessionKey::validated("default", ProviderId::Codex, "thin").unwrap();
        let store = SessionStore::new();
        let calls = Arc::new(Mutex::new(0));
        let capture = calls.clone();
        let driver = CodexDriver::new(CodexSource::Mock(Arc::new(move |method, params| {
            assert_eq!(method, "thread/resume");
            *capture.lock().unwrap() += 1;
            if params["excludeTurns"] == true {
                if explicit {
                    json!({"success":false,"code":-32602,"outcome":"notDispatched","error":"unknown field `excludeTurns`"})
                } else {
                    json!({"success":false,"code":-32603,"error":"unknown field `excludeTurns`"})
                }
            } else {
                json!({"success":true,"result":{"thread":{"id":"thin","turns":[]}}})
            }
        }), None), store);
        let ctx = DriverContext { profile:key.profile.clone(), ..Default::default() };
        assert_eq!(driver.resume_session(&ctx, &key, json!({})).await.is_ok(), explicit);
        assert_eq!(*calls.lock().unwrap(), if explicit { 2 } else { 1 });
    }
}

#[tokio::test]
async fn resume_legacy_history_uses_only_confirmed_native_full_receipts() {
    for ignored in [true, false] {
        let key = SessionKey::validated("default", ProviderId::Codex, "thin").unwrap();
        let store = SessionStore::new();
        let calls = Arc::new(Mutex::new(Vec::<String>::new()));
        let capture = calls.clone();
        let turn = json!({"id":"t","status":"completed","items":[{"id":"m","type":"agentMessage","text":"legacy"}]});
        let driver = CodexDriver::new(CodexSource::Mock(Arc::new(move |method, params| {
            capture.lock().unwrap().push(method.to_owned());
            match method {
                "thread/resume" => json!({"success":true,"result":{"thread":{"id":"thin",
                    "turns":if ignored {json!([turn])} else {json!([])}}}}),
                "thread/turns/list" if !ignored => json!({"success":false,"code":-32601,"outcome":"notSupported","error":"method not found"}),
                "thread/read" if !ignored => {
                    assert_eq!(params["includeTurns"], true);
                    json!({"success":true,"result":{"thread":{"id":"thin","turns":[turn]}}})
                }
                _ => panic!("Unexpected native RPC: {method}"),
            }
        }), None), store);
        let ctx = DriverContext { profile:key.profile.clone(), ..Default::default() };
        let read = driver.resume_session(&ctx, &key, json!({})).await.unwrap();
        assert_eq!(read.messages[0].text, "legacy");
        if ignored {
            assert_eq!(*calls.lock().unwrap(), ["thread/resume"]);
        } else {
            assert_eq!(*calls.lock().unwrap(), ["thread/resume", "thread/turns/list", "thread/read"]);
        }
    }
}

#[tokio::test]
async fn resume_discards_a_late_page_from_another_native_account_epoch() {
    let key = SessionKey::validated("default", ProviderId::Codex, "thin").unwrap();
    let store = SessionStore::new();
    let mut cached = SessionSnapshot::empty(key.clone());
    cached.messages = serde_json::from_value(json!([{"id":"cached","role":"assistant","text":"keep"}])).unwrap();
    let saved = store.replace_snapshot(cached);
    let driver = CodexDriver::new(CodexSource::Mock(Arc::new(move |method, params| match method {
        "thread/resume" => json!({"success":true,"account_epoch":7,"result":{"thread":{"id":"thin","turns":[]}}}),
        "thread/turns/list" if params["cursor"].is_null() =>
            json!({"success":true,"account_epoch":7,"result":{"data":[{"id":"new","items":[],"status":"completed"}],"nextCursor":"old"}}),
        "thread/turns/list" =>
            json!({"success":true,"account_epoch":8,"result":{"data":[{"id":"old","items":[],"status":"completed"}],"nextCursor":null}}),
        _ => panic!("Unexpected native RPC: {method}"),
    }), None), store.clone());
    let ctx = DriverContext { profile:key.profile.clone(), ..Default::default() };
    assert!(driver.resume_session(&ctx, &key, json!({})).await.is_err());
    let after = store.snapshot(&key).unwrap();
    assert_eq!(after.revision, saved.revision);
    assert_eq!(after.messages[0].text, "keep");
}
