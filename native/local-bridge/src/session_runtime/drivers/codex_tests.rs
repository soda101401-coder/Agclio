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
            "thread/fork" => json!({ "success": true, "result": { "thread": { "id": "thr-forked" } } }),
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

    let snap_cfg = store.snapshot(&key);
    assert!(snap_cfg.is_none(), "delete_session must remove session from store");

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
        "thread/rollback",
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
