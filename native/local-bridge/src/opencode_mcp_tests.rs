use super::*;

async fn inventory_reply(response: Response) -> Value {
    serde_json::from_slice(&axum::body::to_bytes(response.into_body(), LIMIT as usize).await.unwrap()).unwrap()
}

#[tokio::test]
async fn mcp_inventory_pins_live_owner_and_projects_saved_and_native_rows() {
    use std::sync::atomic::{AtomicUsize, Ordering};
    let tmp = tempfile::tempdir().unwrap();
    let dir = tmp.path().join("agent-data/profiles/personal/xdg/config/opencode-agclio");
    let state = ConfigState::local(tmp.path().to_owned());
    state.prepare(dir.clone()).unwrap();
    write_json(&dir.join(CONFIG), &json!({"mcp": {"servers": {
        "saved-only": {"type":"local","command":["cli"]},
        "shared": {"type":"remote","headers":{"token":"private"}}
    }}})).unwrap();
    let calls = Arc::new(AtomicUsize::new(0));
    let observed = calls.clone();
    let native = Router::new().route("/api/mcp", axum::routing::get(
        move |axum::extract::Query(query): axum::extract::Query<std::collections::BTreeMap<String, String>>| {
            let observed = observed.clone();
            async move {
                assert_eq!(query["location[directory]"], "/work/with space");
                observed.fetch_add(1, Ordering::SeqCst);
                Json(json!({"data":[
                    {"name":"shared","status":{"status":"connected","config":"private"},"integrationID":"native","title":"A MCP"},
                    {"name":"live-only","status":{"status":"failed","error":"native failure"}}
                ]}))
            }
        }
    ));
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let port = listener.local_addr().unwrap().port();
    let server = tokio::spawn(async move { axum::serve(listener, native).await.unwrap(); });
    let proxy = OpenCodeProxy::managed().unwrap();
    proxy.publish_for_runtime_scoped("runtime-1", port, "password", "fixture-gen", Some("personal")).unwrap();
    let call = |scope: PathBuf, runtime: &str, generation: Option<&str>| {
        let mut headers = HeaderMap::new();
        if let Some(generation) = generation {
            headers.insert("x-agclio-opencode-generation", generation.parse().unwrap());
        }
        let body = serde_json::from_value(json!({"action":"mcp.inventory","directory":scope,
            "value":{"runtimeId":runtime,"directory":"/work/with space"}})).unwrap();
        command(State(state.clone()), Some(Extension(proxy.clone())), headers, Json(body))
    };
    let sleeping = call(dir.clone(), "runtime-1", None).await;
    assert_eq!(sleeping.status(), StatusCode::OK);
    let rows = inventory_reply(sleeping).await;
    assert_eq!(rows["inventory"].as_array().unwrap().len(), 2);
    assert!(rows["inventory"][0]["status"].is_null());
    assert_eq!(calls.load(Ordering::SeqCst), 0);

    let live = call(dir.clone(), "runtime-1", Some("fixture-gen")).await;
    assert_eq!(live.status(), StatusCode::OK);
    let rows = inventory_reply(live).await["inventory"].as_array().unwrap().clone();
    assert_eq!(rows.iter().map(|row| row["name"].as_str().unwrap()).collect::<Vec<_>>(),
        ["live-only", "saved-only", "shared"]);
    assert_eq!(rows[0]["saved"], false);
    assert_eq!(rows[0]["error"], "native failure");
    assert!(rows[0]["config"].is_null());
    assert_eq!(rows[2]["saved"], true);
    assert_eq!(rows[2]["status"], "connected");
    assert_eq!(rows[2]["integrationId"], "native");
    assert_eq!(rows[2]["title"], "A MCP");
    assert_eq!(rows[2]["config"]["headers"]["token"], REDACTED_SECRET);

    let wrong = tmp.path().join("agent-data/profiles/work/xdg/config/opencode-agclio");
    for (path, runtime, generation) in [
        (wrong.clone(), "runtime-1", "fixture-gen"),
        (dir.clone(), "other-runtime", "fixture-gen"),
        (dir.clone(), "runtime-1", "older-gen"),
    ] {
        assert_eq!(call(path, runtime, Some(generation)).await.status(), StatusCode::CONFLICT);
    }
    assert_eq!(calls.load(Ordering::SeqCst), 1);
    assert!(!wrong.exists());
    server.abort();
}

#[tokio::test]
async fn mcp_inventory_remote_owner_reload_only_for_opted_in_client() {
    use std::sync::atomic::{AtomicUsize, Ordering};
    let tmp = tempfile::tempdir().unwrap();
    let remote = RemoteConfig::prepare(tmp.path()).unwrap();
    let password_file = tmp.path().join("password");
    fs::write(&password_file, "password").unwrap();
    fs::set_permissions(&password_file, fs::Permissions::from_mode(0o600)).unwrap();
    let calls = Arc::new(AtomicUsize::new(0));
    let observed = calls.clone();
    let native = Router::new().route("/api/location/reload", axum::routing::post(move || {
        let observed = observed.clone();
        async move {
            if observed.fetch_add(1, Ordering::SeqCst) == 1 {
                StatusCode::SERVICE_UNAVAILABLE
            } else {
                StatusCode::OK
            }
        }
    })).route("/api/mcp", axum::routing::get(|| async {
        Json(json!({"data":[{"name":"remote","status":{"status":"connected"}}]}))
    }));
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let proxy = OpenCodeProxy::new(listener.local_addr().unwrap().port(), &password_file).unwrap();
    let server = tokio::spawn(async move { axum::serve(listener, native).await.unwrap(); });
    let call = |action: &str, id: &str, opt_in: bool, value: Value| {
        let mut headers = HeaderMap::new();
        if opt_in { headers.insert("x-agclio-opencode-config-reload", "1".parse().unwrap()); }
        let body = serde_json::from_value(json!({"action":action,"id":id,"value":value})).unwrap();
        command(State(remote.0.clone()), Some(Extension(proxy.clone())), headers, Json(body))
    };
    let spec = json!({"type":"local","command":["fixture"]});
    assert_eq!(call("mcp.put", "legacy", false, spec.clone()).await.status(), StatusCode::OK);
    assert_eq!(calls.load(Ordering::SeqCst), 0);
    assert_eq!(call("mcp.put", "remote", true, spec.clone()).await.status(), StatusCode::OK);
    assert_eq!(calls.load(Ordering::SeqCst), 1);
    let inventory = call("mcp.inventory", "", false, json!({})).await;
    assert_eq!(inventory.status(), StatusCode::OK);
    assert_eq!(inventory_reply(inventory).await["inventory"][1]["status"], "connected");
    assert_eq!(call("mcp.put", "saved-no-reload", true, spec).await.status(), StatusCode::SERVICE_UNAVAILABLE);
    let saved = inventory_reply(call("mcp.list", "", false, Value::Null).await).await;
    assert_eq!(saved["servers"]["saved-no-reload"]["command"], json!(["fixture"]));
    assert_eq!(calls.load(Ordering::SeqCst), 2);
    server.abort();
}
