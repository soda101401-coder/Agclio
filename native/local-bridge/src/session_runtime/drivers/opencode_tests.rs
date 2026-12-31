use super::*;
use axum::{
    extract::Request,
    routing::any,
    Json, Router,
};
use tokio::net::TcpListener;

async fn spawn_mock_opencode() -> (OpenCodeDriver, Arc<Mutex<Vec<(String, String, Value)>>>) {
    spawn_mock_opencode_with_activity(true).await
}

async fn spawn_mock_opencode_with_activity(active_available: bool) -> (OpenCodeDriver, Arc<Mutex<Vec<(String, String, Value)>>>) {
    let recorded: Arc<Mutex<Vec<(String, String, Value)>>> = Arc::new(Mutex::new(Vec::new()));
    let rec = recorded.clone();
    let app = Router::new().fallback(any(move |req: Request| {
        let rec = rec.clone();
        async move {
            let method = req.method().as_str().to_owned();
            let path = req
                .uri()
                .path_and_query()
                .map(|p| p.as_str().to_owned())
                .unwrap_or_default();
            let bytes = axum::body::to_bytes(req.into_body(), 1024 * 1024)
                .await
                .unwrap_or_default();
            let body: Value = serde_json::from_slice(&bytes).unwrap_or(Value::Null);
            rec.lock().unwrap().push((method.clone(), path.clone(), body.clone()));
            if method == "GET" && path.starts_with("/api/session/paged/message?") {
                let second = path.contains("cursor=second");
                let id = if second { "m2" } else { "m1" };
                let next = if second { Value::Null } else { json!("second") };
                return (StatusCode::OK, Json(json!({
                    "data": [{"info": {"id": id, "role": "user"}, "parts": []}],
                    "cursor": {"next": next}
                })));
            }
            if method == "GET" {
                if path == "/api/session/active" && !active_available {
                    return (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"error":"native activity unavailable"})));
                }
                let pending = match path.as_str() {
                    "/api/session/active" => Some(json!({"data": {"reconnect": {}, "running": {}}})),
                    _ if path.starts_with("/api/session/running/message?") => Some(json!({"data": []})),
                    "/api/session/reconnect" => Some(json!({"data":{"id":"reconnect","location":{"directory":"/work/demo"}}})),
                    "/api/session/reconnect/permission" => Some(json!({"data": [
                        {"sessionID": "reconnect", "id": "p-live", "action": "edit"},
                    ]})),
                    "/api/session/reconnect/form" => Some(json!({"data": [
                        {"form": {"sessionID": "reconnect", "id": "f-live", "title": "Confirm", "fields": []}},
                    ]})),
                    "/api/question?directory=%2Fwork%2Fdemo" => Some(json!([
                        {"sessionID":"reconnect","id":"q-live","questions":[{"question":"Continue?","header":"Continue","options":[{"label":"Yes","description":"Continue"}]}]},
                        {"sessionID":"other","id":"q-foreign","questions":[{"question":"Different session","header":"Different","options":[{"label":"Yes","description":"Continue"}]}]},
                    ])),
                    _ if path.starts_with("/api/session/reconnect/message?") => Some(json!({"data": []})),
                    _ => None,
                };
                if let Some(pending) = pending {
                    return (StatusCode::OK, Json(pending));
                }
            }
            if method == "POST" && path.ends_with("/interrupt") {
                let result = match path.as_str() {
                    "/api/session/idle/interrupt" => json!({"interrupted":false}),
                    "/api/session/malformed/interrupt" => json!({"ok":true}),
                    _ => json!({"interrupted":true}),
                };
                return (StatusCode::OK, Json(result));
            }
            if method == "GET" && path == "/api/command" {
                return (StatusCode::OK, Json(json!({"data":[{"name":"test"}]})));
            }
            if method == "GET" && path == "/api/skill" {
                return (StatusCode::OK, Json(json!({"data":[{"id":"test-skill"}]})));
            }
            if method == "POST" && path == "/api/session/ses-1/command" {
                return (StatusCode::NO_CONTENT, Json(Value::Null));
            }
            if method == "POST" && path == "/api/session/ses-1/prompt" {
                return (StatusCode::OK, Json(json!({ "data": {
                    "id": "msg-native", "sessionID": "ses-1",
                    "type": "user", "delivery": "steer", "payload": {"text":"Check image"}
                } })));
            }
            if method == "GET" && path == "/api/session/ses-1/context" {
                return (StatusCode::OK, Json(json!({"data": [{"type":"message","text":"context excerpt"}]})));
            }
            if method == "GET" && path == "/api/session/ses-1/inbox" {
                return (StatusCode::OK, Json(json!({"data": []})));
            }
            if method == "POST" && path == "/api/session/ses-1/compact" {
                if body["id"] == "msg_missing" {
                    return (StatusCode::NOT_FOUND, Json(json!({})));
                }
                let echoed = if body["id"] == "msg_wrong" { json!("another-id") } else { body["id"].clone() };
                return (StatusCode::OK, Json(json!({"data":{"id":echoed,"type":"compaction"}})));
            }
            if path.ends_with("/event") {
                return (StatusCode::OK, Json(json!({})));
            }
            if path.ends_with("/revert/stage") {
                return (StatusCode::OK, Json(json!({ "data": { "messageID": "m1" } })));
            }
            if method == "GET" && path == "/api/session/ses-1" {
                let calls = rec.lock().unwrap();
                let staged = calls.iter().any(|(_, path, _)| path.ends_with("/revert/stage"));
                let revert = if staged { json!({ "messageID": "m1" }) } else { Value::Null };
                return (StatusCode::OK, Json(json!({ "data": { "id": "ses-1", "revert": revert } })));
            }
            if path.ends_with("/fork") {
                return (StatusCode::OK, Json(json!({ "data": { "id": "ses-forked" } })));
            }
            (StatusCode::OK, Json(json!({ "data": { "ok": true } })))
        }
    }));
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let port = listener.local_addr().unwrap().port();
    tokio::spawn(async move {
        let _ = axum::serve(listener, app).await;
    });
    let proxy = OpenCodeProxy::managed().unwrap();
    proxy.publish_for_runtime("linux-runtime-a", port, "secret", "gen-1").unwrap();
    let driver = OpenCodeDriver::new(proxy, SessionStore::new());
    (driver, recorded)
}

#[tokio::test]
async fn uses_fixed_opencode_paths_attachments_lifecycle_and_native_actions() {
    let (driver, recorded) = spawn_mock_opencode().await;
    let ctx = DriverContext {
        profile: "default".to_owned(),
        opencode_generation: Some("gen-1".to_owned()),
        ..Default::default()
    };
    let key = SessionKey::validated("default", ProviderId::Opencode, "ses-1").unwrap();

    driver
        .set_config(&ctx, &key, json!({ "model": "openai/gpt-5", "variant": "high", "agent": "code" }))
        .await
        .unwrap();
    driver
        .send_turn(
            &ctx,
            &key,
            json!("Check image"),
            vec![SessionAttachment {
                name: "shot.png".to_owned(),
                mime_type: Some("image/png".to_owned()),
                base64: Some("AAAA".to_owned()),
                is_image: true,
                ..Default::default()
            }],
            json!({}),
            None,
        )
        .await
        .unwrap();
    driver.cancel_turn(&ctx, &key).await.unwrap();
    assert!(driver.respond_approval(&ctx,&key,"not-observed",Some(json!({"decision":"once"})),None).await.is_err());
    project_opencode_sse_event(&driver.store,"default",&json!({"type":"permission.asked","data":{"sessionID":"ses-1","id":"perm-1","action":"shell"}}));
    driver
        .respond_approval(&ctx, &key, "perm-1", Some(json!({ "decision": "once" })), None)
        .await
        .unwrap();
    driver.rename_session(&ctx, &key, "Renamed".to_owned()).await.unwrap();
    driver.archive_session(&ctx, &key, true).await.unwrap();
    let forked = driver.fork_session(&ctx, &key, json!({})).await.unwrap();
    assert_eq!(forked.key.conversation_id, "ses-forked");
    driver.compact_session(&ctx, &key, json!({})).await.unwrap();
    driver.revert_session(&ctx, &key, json!({ "messageID": "m1", "files": true })).await.unwrap();
    assert!(driver.revert_session(&ctx, &key, json!({ "unrevert": true, "expectedRevert": { "messageID": "changed" } })).await.is_err());
    driver.revert_session(&ctx, &key, json!({ "unrevert": true, "expectedRevert": { "messageID": "m1" } })).await.unwrap();
    driver.native_action(&ctx, &key, "form_reply", json!({ "formId": "f1", "answer": { "ok": true } })).await.unwrap();
    driver.native_action(&ctx, &key, "question_reply", json!({ "questionId": "q1", "answers": [["yes"]] })).await.unwrap();
    driver.native_action(&ctx, &key, "inbox_steer", json!({ "itemId": "inb-1" })).await.unwrap();
    driver.native_action(&ctx, &key, "move_session", json!({ "directory": "/tmp/work" })).await.unwrap();
    driver.native_action(&ctx, &key, "agents", json!({})).await.unwrap();
    driver.native_action(&ctx, &key, "commands", json!({})).await.unwrap();
    driver.native_action(&ctx, &key, "skills", json!({})).await.unwrap();
    driver.native_action(&ctx, &key, "mcp_resources", json!({})).await.unwrap();
    driver.native_action(&ctx, &key, "permission_saved_list", json!({})).await.unwrap();
    driver.native_action(&ctx, &key, "share", json!({})).await.unwrap();
    driver.native_action(&ctx, &key, "unshare", json!({})).await.unwrap();
    driver.delete_session(&ctx, &key).await.unwrap();

    let calls = recorded.lock().unwrap().clone();
    let routes: Vec<(String, String)> = calls.iter().map(|(m, p, _)| (m.clone(), p.clone())).collect();
    assert!(routes.contains(&("POST".into(), "/api/session/ses-1/prompt".into())));
    assert!(!routes.iter().any(|(_, p)| p.contains("prompt_async")));
    assert!(routes.contains(&("POST".into(), "/api/session/ses-1/interrupt".into())));
    assert!(!routes.iter().any(|(_, p)| p.contains("/abort")));
    assert!(routes.contains(&("POST".into(), "/api/session/ses-1/permission/perm-1/reply".into())));
    assert!(routes.contains(&("PATCH".into(), "/api/session/ses-1".into())));
    assert!(routes.contains(&("POST".into(), "/api/session/ses-1/fork".into())));
    assert!(routes.contains(&("POST".into(), "/api/session/ses-1/compact".into())));
    assert!(routes.contains(&("POST".into(), "/api/session/ses-1/revert/stage".into())));
    assert!(routes.contains(&("POST".into(), "/api/session/ses-1/revert/commit".into())));
    assert!(routes.contains(&("DELETE".into(), "/api/session/ses-1/revert".into())));
    assert!(routes.contains(&("POST".into(), "/api/session/ses-1/form/f1/reply".into())));
    assert!(routes.contains(&("POST".into(), "/api/question/q1/reply".into())));
    assert!(routes.contains(&("PATCH".into(), "/api/session/ses-1/inbox/inb-1".into())));
    assert!(routes.contains(&("POST".into(), "/api/session/ses-1/move".into())));
    assert!(routes.contains(&("GET".into(), "/api/agent".into())));
    assert!(routes.contains(&("GET".into(), "/api/command".into())));
    assert!(routes.contains(&("GET".into(), "/api/skill".into())));
    assert!(routes.contains(&("GET".into(), "/api/mcp/resource".into())));
    assert!(routes.contains(&("GET".into(), "/api/permission/saved".into())));
    assert!(routes.contains(&("POST".into(), "/api/session/ses-1/share".into())));
    assert!(routes.contains(&("DELETE".into(), "/api/session/ses-1/share".into())));
    assert!(routes.contains(&("DELETE".into(), "/api/session/ses-1".into())));

    let prompt_call = calls.iter().find(|(_, p, _)| p == "/api/session/ses-1/prompt").unwrap();
    assert_eq!(prompt_call.2["text"], "Check image");
    assert_eq!(prompt_call.2["files"][0]["uri"], "data:image/png;base64,AAAA");
    assert_eq!(prompt_call.2["model"]["providerID"], "openai");
    assert_eq!(prompt_call.2["model"]["id"], "gpt-5");
    assert_eq!(prompt_call.2["model"]["variant"], "high");
    assert_eq!(prompt_call.2["agent"], "code");
}

#[tokio::test]
async fn native_questions_and_forms_resolve_only_through_their_own_routes() {
    let (driver, calls) = spawn_mock_opencode().await;
    let ctx = DriverContext {
        profile: "default".to_owned(),
        opencode_generation: Some("gen-1".to_owned()),
        ..Default::default()
    };
    let key = SessionKey::validated("default", ProviderId::Opencode, "ses-1").unwrap();
    for id in ["form-1","form-2"] {
        project_opencode_sse_event(&driver.store,"default",&json!({"type":"form.created","data":{"sessionID":"ses-1","id":id,"title":"Confirm","fields":[{"key":"passes","type":"boolean","title":"Passes"}]}}));
    }
    project_opencode_sse_event(&driver.store,"default",&json!({"type":"question.asked","data":{"sessionID":"ses-1","id":"q-native","questions":[{"question":"Continue?","header":"Continue","options":[{"label":"Yes","description":"Continue"}]},{"question":"Any notes?","header":"Notes","options":[]}]}}));
    assert!(driver.respond_approval(&ctx, &key, "q-native", Some(json!({"answers":[42]})), None).await.is_err());
    assert_eq!(driver.store.snapshot(&key).unwrap().pending_approvals.len(), 3);
    driver.respond_approval(&ctx, &key, "q-native", Some(json!({"answers":{"q_2":[],"q_1":["Yes"]}})), None).await.unwrap();
    assert!(driver.respond_approval(&ctx,&key,"form-1",Some(json!({"action":"accept","content":{"unknown":true}})),None).await.is_err());
    driver.respond_approval(&ctx, &key, "form-1", Some(json!({"action":"accept","content":{"passes":true}})), None).await.unwrap();
    driver.respond_approval(&ctx, &key, "form-2", None, Some(json!({"cancelled":true}))).await.unwrap();
    assert!(driver.store.snapshot(&key).unwrap().pending_approvals.is_empty());
    let rows = calls.lock().unwrap();
    assert!(rows.iter().any(|(method, path, body)| method == "POST" && path == "/api/question/q-native/reply"
        && body == &json!({"answers":[["Yes"],[]]})));
    assert!(rows.iter().any(|(method, path, body)| method == "POST" && path == "/api/session/ses-1/form/form-1/reply"
        && body == &json!({"answer":{"passes":true}})));
    assert!(rows.iter().any(|(method, path, _)| method == "DELETE" && path == "/api/session/ses-1/form/form-2"));
    assert!(!rows.iter().any(|(_, path, _)| path.contains("/permission/")));
}

#[tokio::test]
async fn binds_opencode_owner_by_profile_session_and_runtime_not_default_slot() {
    let (driver, _) = spawn_mock_opencode().await;
    let initial = DriverContext {
        profile: "default".to_owned(), opencode_generation: Some("gen-1".to_owned()),
        instance_id: Some("linux-runtime-a".to_owned()), ..Default::default()
    };
    let key = SessionKey::validated("default", ProviderId::Opencode, "ses-1").unwrap();
    let other = SessionKey::validated("other", ProviderId::Opencode, "ses-1").unwrap();
    assert!(driver.upstream(&DriverContext::default(), Some(&key)).is_err());
    assert!(driver.claim_owner(&initial, &key));
    assert!(driver.upstream(&DriverContext::default(), Some(&key)).is_ok());
    assert!(driver.upstream(&DriverContext::default(), Some(&other)).is_err());

    let same_generation_wrong_runtime = DriverContext {
        instance_id: Some("runtime-b".to_owned()), ..initial.clone()
    };
    assert!(driver.upstream(&same_generation_wrong_runtime, Some(&key)).is_err());
    let port = driver.proxy.resolve_upstream(Some("gen-1")).unwrap().0;
    driver.proxy.unpublish("gen-1");
    driver.proxy.publish_for_runtime("linux-runtime-a", port, "secret", "gen-2").unwrap();
    let restart = DriverContext { opencode_generation: Some("gen-2".to_owned()), ..initial };
    assert!(driver.upstream(&restart, Some(&key)).is_ok());
    assert!(driver.claim_owner(&restart, &key));
    assert_eq!(driver.owners.lock().unwrap().get(&key).unwrap().generation, "gen-2");
}

#[tokio::test]
async fn slash_compact_uses_the_native_compaction_route_without_catalog_lookup() {
    let (driver, recorded) = spawn_mock_opencode().await;
    let ctx = DriverContext {
        profile: "default".to_owned(), opencode_generation: Some("gen-1".to_owned()),
        ..Default::default()
    };
    let key = SessionKey::validated("default", ProviderId::Opencode, "ses-1").unwrap();
    driver.send_turn(&ctx, &key, json!("/compact"), Vec::new(), json!({}), None)
        .await.unwrap();
    let calls = recorded.lock().unwrap();
    assert!(calls.iter().any(|(method, path, body)| method == "POST"
        && path == "/api/session/ses-1/compact" && body["delivery"] == "steer"));
    assert!(!calls.iter().any(|(_, path, _)| path == "/api/command"
        || path == "/api/skill" || path.ends_with("/prompt")));
}

#[tokio::test]
async fn recovery_follows_native_message_cursors_before_replacing_history() {
    let (driver, recorded) = spawn_mock_opencode().await;
    let ctx = DriverContext {
        profile: "default".to_owned(),
        opencode_generation: Some("gen-1".to_owned()),
        ..Default::default()
    };
    let key = SessionKey::validated("default", ProviderId::Opencode, "paged").unwrap();
    let snapshot = driver.resume_session(&ctx, &key, Value::Null).await.unwrap();
    let ids: Vec<_> = snapshot.messages.iter().map(|message| message.id.as_str()).collect();

    assert_eq!(ids, ["m1", "m2"]);
    assert!(recorded.lock().unwrap().iter().any(|(_, path, _)| {
        path == "/api/session/paged/message?cursor=second&limit=200"
    }));
}

#[tokio::test]
async fn initial_resume_reads_native_activity_and_approvals_without_reconnect() {
    let (driver, recorded) = spawn_mock_opencode().await;
    let ctx = DriverContext {
        profile: "default".into(),
        opencode_generation: Some("gen-1".into()),
        ..Default::default()
    };
    let key = SessionKey::validated("default", ProviderId::Opencode, "reconnect").unwrap();
    // The directory is unknown until native session info is read.
    let snapshot = driver.resume_session(&ctx, &key, Value::Null).await.unwrap();
    assert_eq!(snapshot.native_ext["directory"], "/work/demo");
    let mut ids: Vec<_> = snapshot.pending_approvals.iter().map(|item| item.request_id.as_str()).collect();
    ids.sort_unstable();
    assert_eq!(ids, ["f-live", "p-live", "q-live"]);
    assert_eq!(snapshot.run_state.phase, RunPhase::WaitingApproval);

    let running = SessionKey::validated("default", ProviderId::Opencode, "running").unwrap();
    let snapshot = driver.resume_session(&ctx, &running, Value::Null).await.unwrap();
    assert_eq!(snapshot.run_state.phase, RunPhase::Running);
    let calls = recorded.lock().unwrap();
    assert!(calls.iter().any(|(_, path, _)| path == "/api/session/active"));
    assert!(calls.iter().any(|(_, path, _)| path == "/api/question?directory=%2Fwork%2Fdemo"));
    assert!(!calls.iter().any(|(method, _, _)| method == "POST"));
}

#[tokio::test]
async fn initial_resume_unknown_activity_does_not_invent_idle() {
    let (driver, _) = spawn_mock_opencode_with_activity(false).await;
    let ctx = DriverContext {profile:"default".into(), opencode_generation:Some("gen-1".into()), ..Default::default()};
    let key = SessionKey::validated("default", ProviderId::Opencode, "running").unwrap();
    let mut cached = SessionSnapshot::empty(key.clone());
    cached.run_state.phase = RunPhase::Running;
    cached.run_state.active_turn_id = Some("live".into());
    driver.store.replace_snapshot(cached);
    let resume = driver.resume_session(&ctx, &key, Value::Null).await.unwrap();
    assert_eq!(resume.run_state.phase, RunPhase::Running);
    assert_eq!(resume.run_state.active_turn_id.as_deref(), Some("live"));
}

#[tokio::test]
async fn recovery_restores_pending_requests_only_for_their_own_session() {
    let (driver, recorded) = spawn_mock_opencode().await;
    let profile = "default";
    let generation = Some("gen-1".to_owned());
    let ctx = DriverContext { profile: profile.to_owned(), opencode_generation: generation.clone(), ..Default::default() };
    let key = SessionKey::validated(profile, ProviderId::Opencode, "reconnect").unwrap();
    let cached = SessionKey::validated(profile, ProviderId::Opencode, "cached-idle").unwrap();
    assert!(driver.claim_owner(&ctx, &key));
    assert!(driver.claim_owner(&ctx, &cached));
    let mut snapshot = SessionSnapshot::empty(key.clone());
    snapshot.native_ext = json!({"location": {"directory": "/work/demo"}});
    driver.store.replace_snapshot(snapshot);
    driver.store.replace_snapshot(SessionSnapshot::empty(cached));
    project_opencode_sse_event(&driver.store, profile, &json!({
        "type": "permission.updated", "properties": {"sessionID": "reconnect", "id": "p-stale"}
    }));
    let (port, username, password, client) = driver.proxy.resolve_upstream_auth(generation.as_deref()).unwrap();
    recovery::reconcile(
        &driver.store, &driver.proxy, &driver.owners, &(port, profile.to_owned(), generation),
        &client, &OpenCodeAuth { username, password },
    ).await;

    let after = driver.store.snapshot(&key).unwrap();
    let mut ids: Vec<_> = after.pending_approvals.iter().map(|item| item.request_id.as_str()).collect();
    ids.sort_unstable();
    assert_eq!(ids, ["f-live", "p-live", "q-live"]);
    assert_eq!(after.run_state.phase, RunPhase::WaitingApproval);
    driver.respond_approval(&ctx, &key, "q-live", Some(json!({"answers": [["Yes"]]})), None).await.unwrap();
    let rows = recorded.lock().unwrap();
    assert!(rows.iter().any(|(method, path, _)| method == "POST" && path == "/api/question/q-live/reply?directory=%2Fwork%2Fdemo"));
    assert!(rows.iter().all(|(_, path, _)| !path.contains("cached-idle")));
}


#[tokio::test]
async fn native_admission_failure_does_not_resend_the_same_bridge_transaction() {
    use crate::session_runtime::SessionRuntime;
    use axum::{body::Bytes, response::IntoResponse, routing::{get, post}};
    use std::sync::atomic::{AtomicUsize, Ordering};

    let sent = Arc::new(AtomicUsize::new(0));
    let injected = sent.clone();
    let native = Router::new()
        .route("/api/event", get(|| async { Json(json!({})) }))
        .route("/api/command", get(|| async {
            Json(json!({"location":{"directory":"/work/demo"},"data":[{"name":"test"}]}))
        }))
        .route("/api/skill", get(|| async {
            Json(json!({"location":{"directory":"/work/demo"},"data":[
                {"id":"skill-test","name":"skill-test","path":"/work/demo/SKILL.md","content":"Fixture"}
            ]}))
        }))
        .route("/api/session/ses-1/command", post(|| async { StatusCode::NO_CONTENT }))
        .route("/api/session/ses-1/prompt", post(move |bytes: Bytes| {
            let sent = injected.clone();
            async move {
                let input: Value = serde_json::from_slice(&bytes).unwrap();
                sent.fetch_add(1, Ordering::SeqCst);
                match input["text"].as_str().unwrap() {
                    "/skill-test" => {
                        assert_eq!(input["skills"], json!([{"id":"skill-test"}]));
                        Json(json!({"data":{"id":"msg-skill","sessionID":"ses-1"}})).into_response()
                    }
                    // Every byte was consumed and native recorded the input. Drop the
                    // HTTP connection before writing response headers, not before input.
                    "lost after admission" => panic!("injected native response disconnect"),
                    "empty reply" => StatusCode::OK.into_response(),
                    "foreign receipt" => Json(json!({"data":{"id":"msg-other","sessionID":"other"}})).into_response(),
                    _ => Json(json!({"data":{"id":"msg-accepted","sessionID":"ses-1","admittedSeq":1}})).into_response(),
                }
            }
        }));
    let native_listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let port = native_listener.local_addr().unwrap().port();
    let native_server = tokio::spawn(async move { axum::serve(native_listener, native).await.unwrap(); });
    let home = tempfile::tempdir().unwrap();
    let builder = SessionRuntime::builder_with_home(home.path().to_path_buf());
    let proxy = OpenCodeProxy::managed().unwrap();
    proxy.publish_for_runtime("linux-runtime-a", port, "secret", "gen-1").unwrap();
    let driver = Arc::new(OpenCodeDriver::new(proxy, builder.store()));
    let runtime = builder.register_driver(driver).build();
    let bridge: Router = runtime.routes();
    let bridge_listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let url = format!("http://{}/api/v2/sessions/command?profile=default", bridge_listener.local_addr().unwrap());
    let bridge_server = tokio::spawn(async move { axum::serve(bridge_listener, bridge).await.unwrap(); });
    let http = Client::builder().no_proxy().timeout(Duration::from_secs(5)).build().unwrap();
    let send = |id: &'static str, input: &'static str| {
        let request = http.post(&url).header("x-agclio-opencode-generation", "gen-1")
            .json(&json!({"command":"send","provider":"opencode","conversationId":"ses-1",
                          "input":input,"clientTxnId":id}));
        async move {
            let reply = request.send().await.unwrap();
            let status = reply.status();
            (status, reply.json::<Value>().await.unwrap())
        }
    };

    for (id, input, count) in [
        ("lost-txn", "lost after admission", 1),
        ("empty-txn", "empty reply", 2),
        ("foreign-txn", "foreign receipt", 3),
    ] {
        let (failed, error) = send(id, input).await;
        assert!(failed.is_server_error(), "{failed}: {error}");
        assert!(error.get("outcome").is_none(), "{error}");
        let (duplicate, retry) = send(id, input).await;
        assert_eq!(duplicate, StatusCode::CONFLICT, "{retry}");
        assert_eq!(sent.load(Ordering::SeqCst), count);
    }
    let (status, ordinary) = send("ok", "valid native reply").await;
    assert_eq!(status, StatusCode::OK, "{ordinary}");
    assert_eq!(ordinary["result"]["data"]["id"], "msg-accepted");
    let (status, command) = send("cmd", "/test").await;
    assert_eq!(status, StatusCode::OK, "{command}");
    assert_eq!(command["result"]["accepted"], true);
    assert_eq!(sent.load(Ordering::SeqCst), 4);
    let (status, skill) = send("skill", "/skill-test").await;
    assert_eq!(status, StatusCode::OK, "{skill}");
    assert_eq!(skill["result"]["data"]["id"], "msg-skill");
    assert_eq!(sent.load(Ordering::SeqCst), 5);
    bridge_server.abort();
    native_server.abort();
}

#[test]
fn native_slash_catalog_lists_use_typed_data_arrays_and_reject_invalid_shapes() {
    for (kind, entry) in [
        ("command", json!({"name":"review"})),
        ("skill", json!({"id":"review","name":"review","path":"/work/demo/SKILL.md","content":"Review workspace"})),
    ] {
        let v2 = json!({"location":{"directory":"/work/demo"},"data":[entry.clone()]});
        assert_eq!(native_catalog_entries(&v2, kind).unwrap(), std::slice::from_ref(&entry));
        assert_eq!(native_catalog_entries(&json!([entry.clone()]), kind).unwrap(), std::slice::from_ref(&entry));
        assert!(native_catalog_entries(&json!({"location":{"directory":"/work/demo"},"data":[]}), kind).unwrap().is_empty());
        for bad in [
            json!({"location":{"directory":"/work/demo"}}),
            json!({"data":{"name":"not-array"}}),
            json!({"data":"not-array"}),
            json!({"data":null}),
            json!(true),
        ] {
            assert!(native_catalog_entries(&bad, kind).is_err(), "{kind}: {bad}");
        }
    }
}

#[tokio::test]
async fn compact_requires_native_admission_and_does_not_try_another_write_on_404() {
    let (driver, recorded) = spawn_mock_opencode().await;
    let ctx = DriverContext {
        profile: "default".into(), opencode_generation: Some("gen-1".into()), ..Default::default()
    };
    let key = SessionKey::validated("default", ProviderId::Opencode, "ses-1").unwrap();
    let good = driver.compact_session(&ctx, &key, json!({"id":"msg_confirmed","requireIdle":true})).await.unwrap();
    assert_eq!(good["data"]["id"], "msg_confirmed");
    assert!(driver.compact_session(&ctx, &key, json!({"id":"msg_wrong"})).await.is_err());
    assert!(driver.compact_session(&ctx, &key, json!({"id":"msg_missing"})).await.is_err());
    let calls = recorded.lock().unwrap();
    assert!(calls.iter().any(|(m,p,_)| m == "GET" && p == "/api/session/ses-1/inbox"));
    assert!(!calls.iter().any(|(_,p,_)| p.ends_with("/summarize")));
}

#[tokio::test]
async fn context_and_revert_inspection_share_native_owner_and_keep_review_blocks() {
    let (driver, calls) = spawn_mock_opencode().await;
    let ctx = DriverContext {
        profile: "default".into(), opencode_generation: Some("gen-1".into()), ..Default::default()
    };
    let key = SessionKey::validated("default", ProviderId::Opencode, "ses-1").unwrap();
    let context = driver.native_action(&ctx, &key, "context", json!({})).await.unwrap();
    assert_eq!(context["data"][0]["type"], "message");
    let before = driver.native_action(&ctx, &key, "revert_status", json!({})).await.unwrap();
    assert_eq!(before, json!({"id":"ses-1","revert":null}));
    driver.revert_session(&ctx, &key, json!({"action":"stage","messageID":"m1"})).await.unwrap();
    let reviewed = driver.native_action(&ctx, &key, "revert_status", json!({})).await.unwrap();
    assert_eq!(reviewed["revert"]["messageID"], "m1");
    assert_eq!(driver.compact_session(&ctx, &key, json!({"id":"msg_blocked","requireIdle":true}))
        .await.unwrap_err().status, StatusCode::CONFLICT);
    let stale = DriverContext {opencode_generation:Some("gen-previous".into()),..ctx};
    assert!(driver.native_action(&stale, &key, "revert_status", json!({})).await.is_err());
    assert!(!calls.lock().unwrap().iter().any(|(m,p,_)| m == "POST" && p.ends_with("/compact")));
}


#[tokio::test]
async fn deferred_runtime_config_replays_the_same_native_writes_and_reload() {
    let (driver, recorded) = spawn_mock_opencode().await;
    let ctx = DriverContext { profile:"default".into(), runtime_id:Some("linux-runtime-a".into()), ..Default::default() };
    let key = SessionKey::validated("default", ProviderId::Opencode, "ses-1").unwrap();
    let patch = json!({"runtimeConfig":{"theme":"dark"},"reload":true});
    driver.set_config(&ctx, &key, patch.clone()).await.unwrap();
    let config_writes = |calls: &[(String,String,Value)]| calls.iter().filter(|(_,path,_)| {
        path == "/api/config" || path == "/api/location/reload"
    }).cloned().collect::<Vec<_>>();
    let expected = config_writes(&recorded.lock().unwrap());
    assert_eq!(expected.iter().map(|(m,p,_)|(m.as_str(),p.as_str())).collect::<Vec<_>>(),
        vec![("PATCH","/api/config"),("POST","/api/location/reload")]);
    let (port,_,_,_) = driver.proxy.resolve_upstream_auth(Some("gen-1")).unwrap();
    driver.proxy.unpublish("gen-1");
    let deferred = driver.set_config(&ctx, &key, patch).await.unwrap();
    assert_eq!(deferred["deferred"], true);
    assert_eq!(deferred["pendingConfig"]["reload"], true);
    recorded.lock().unwrap().clear();
    driver.proxy.publish_for_runtime("linux-runtime-a", port, "secret", "gen-2").unwrap();
    driver.send_turn(&ctx,&key,json!("Check image"),vec![],json!({}),None).await.unwrap();
    assert_eq!(config_writes(&recorded.lock().unwrap()),expected);
}

#[tokio::test]
async fn sleeping_variant_reset_is_durable_not_a_false_native_selection() {
    let (driver,_) = spawn_mock_opencode().await;
    let key=SessionKey::validated("default",ProviderId::Opencode,"ses-1").unwrap();
    let ctx=DriverContext{profile:"default".into(),runtime_id:Some("linux-runtime-a".into()),..Default::default()};
    driver.store.apply_delta(&key,SessionDelta::ConfigUpdated{config_options:OpenCodeDriver::config_options(
        &OpenCodeSessionConfig{model:Some("native/model".into()),variant:Some("high".into()),..Default::default()})});
    driver.proxy.unpublish("gen-1");
    let reply=driver.set_config(&ctx,&key,json!({"configId":"variant","value":null})).await.unwrap();
    assert_eq!(reply["deferred"],true);
    let saved=driver.store.snapshot(&key).unwrap();
    assert_eq!(saved.native_ext["pendingConfig"]["variant"],"");
    assert_eq!(saved.config_options.iter().find(|o|o.id=="variant").unwrap().value,"high");
}

#[tokio::test]
async fn reviewed_history_move_accepts_once_and_export_uses_native_archive() {
    use axum::response::IntoResponse;
    let calls=Arc::new(Mutex::new(Vec::<String>::new()));
    let capture=calls.clone();
    let app=Router::new().fallback(any(move |request:Request| {
        let capture=capture.clone();
        async move {
            let url=request.uri().path_and_query().unwrap().to_string();
            let method=request.method().to_string();
            capture.lock().unwrap().push(format!("{method} {url}"));
            match (method.as_str(),url.as_str()) {
                ("GET","/api/session/active")=>Json(json!({"data":{}})).into_response(),
                ("GET","/api/session/move-root/inbox")=>Json(json!({"data":[]})).into_response(),
                ("GET","/api/session/move-root")=>Json(json!({"data":{"id":"move-root","location":{"directory":"/source"}}})).into_response(),
                ("POST","/api/session/move-root/move")=>StatusCode::NO_CONTENT.into_response(),
                ("GET","/api/experimental/session/move-root/export?sanitize=true")=>Json(json!({"data":{"info":{"id":"move-root"},"messages":[]}})).into_response(),
                _=>StatusCode::NOT_FOUND.into_response(),
            }
        }
    }));
    let listener=TcpListener::bind("127.0.0.1:0").await.unwrap();
    let port=listener.local_addr().unwrap().port();
    tokio::spawn(async move {axum::serve(listener,app).await.unwrap()});
    let proxy=OpenCodeProxy::managed().unwrap();
    proxy.publish_for_runtime("linux-runtime-a",port,"secret","gen-1").unwrap();
    let driver=OpenCodeDriver::new(proxy,SessionStore::new());
    let ctx=DriverContext{profile:"default".into(),opencode_generation:Some("gen-1".into()),..Default::default()};
    let key=SessionKey::validated("default",ProviderId::Opencode,"move-root").unwrap();
    let review=driver.native_action(&ctx,&key,"move_review",json!({"directory":"/dest"})).await.unwrap();
    assert_eq!(review["source"],"/source");
    assert!(driver.native_action(&ctx,&key,"move_session",json!({"directory":"/dest","expectedSource":"/wrong"})).await.is_err());
    let result=driver.native_action(&ctx,&key,"move_session",json!({"directory":"/dest","expectedSource":"/source"})).await.unwrap();
    assert_eq!(result["accepted"],true);
    assert_eq!(result["observed"],false);
    let export=driver.native_action(&ctx,&key,"export",json!({"sanitize":true})).await.unwrap();
    assert_eq!(export["data"]["info"]["id"],"move-root");
    assert_eq!(calls.lock().unwrap().iter().filter(|s|s.starts_with("POST")).count(),1);
}

#[tokio::test]
async fn sse_readiness_reuses_live_stream_but_not_disconnected_feed() {
    use axum::{body::{Body, Bytes}, response::Response};
    use std::sync::atomic::{AtomicUsize, Ordering};
    use tokio::sync::Notify;
    let requests = Arc::new(AtomicUsize::new(0));
    let disconnect = Arc::new(Notify::new());
    let app = Router::new().route("/api/event", axum::routing::get({
        let requests = requests.clone();
        let disconnect = disconnect.clone();
        move || {
            let index = requests.fetch_add(1, Ordering::SeqCst);
            let disconnect = disconnect.clone();
            async move {
                let stream = futures_util::stream::unfold(0, move |step| {
                    let disconnect = disconnect.clone();
                    async move {
                        match step {
                            0 => Some((Ok::<_, std::convert::Infallible>(Bytes::from_static(
                                b"data: {\"type\":\"server.connected\"}\n\n")), 1)),
                            _ if index == 0 => { disconnect.notified().await; None }
                            _ => { std::future::pending::<()>().await; None }
                        }
                    }
                });
                Response::builder().header("content-type", "text/event-stream")
                    .body(Body::from_stream(stream)).unwrap()
            }
        }
    }));
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let port = listener.local_addr().unwrap().port();
    tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
    let proxy = OpenCodeProxy::managed().unwrap();
    proxy.publish_for_runtime("linux-runtime-a", port, "secret", "gen-1").unwrap();
    let driver = OpenCodeDriver::new(proxy, SessionStore::new());
    let ctx = DriverContext { profile:"default".into(), opencode_generation:Some("gen-1".into()), ..Default::default() };
    let key = SessionKey::validated("default", ProviderId::Opencode, "sse-owner").unwrap();
    driver.require_owner_claim(&ctx, &key).unwrap();
    let (_, _, _, mut ready) = driver.upstream_with_sse(&ctx, Some(&key)).unwrap();
    tokio::time::timeout(Duration::from_secs(2), ready.wait_for(|v| *v)).await.unwrap().unwrap();
    // No new subscription or 1.5-second delay while the same native feed is live.
    tokio::time::timeout(Duration::from_millis(300), driver.upstream_ready(&ctx, Some(&key))).await.unwrap().unwrap();
    assert_eq!(requests.load(Ordering::SeqCst), 1);
    disconnect.notify_one();
    tokio::time::timeout(Duration::from_secs(2), ready.wait_for(|v| !*v)).await.unwrap().unwrap();
    // During the existing 1-second reconnect backoff, a stale readiness flag must not release a prompt.
    assert!(tokio::time::timeout(Duration::from_millis(100), driver.upstream_ready(&ctx, Some(&key))).await.is_err());
    tokio::time::timeout(Duration::from_secs(3), ready.wait_for(|v| *v)).await.unwrap().unwrap();
    assert_eq!(requests.load(Ordering::SeqCst), 2);
}

#[tokio::test]
async fn interruption_projects_only_confirmed_native_stop() {
    let (driver, recorded) = spawn_mock_opencode().await;
    let ctx = DriverContext {
        profile: "default".to_owned(),
        opencode_generation: Some("gen-1".to_owned()),
        ..Default::default()
    };
    for (id, interrupted) in [("ses-1", Some(true)), ("idle", Some(false)), ("malformed", None)] {
        let key = SessionKey::validated("default", ProviderId::Opencode, id).unwrap();
        assert!(driver.claim_owner(&ctx, &key));
        let mut snap = SessionSnapshot::empty(key.clone());
        snap.run_state.phase = RunPhase::Running;
        driver.store.replace_snapshot(snap);
        let result = driver.cancel_turn(&ctx, &key).await;
        if let Some(value) = interrupted {
            assert_eq!(result.unwrap()["interrupted"], value);
        } else {
            assert!(result.is_err());
        }
        let phase = driver.store.snapshot(&key).unwrap().run_state.phase;
        assert_eq!(phase, if interrupted == Some(true) { RunPhase::Cancelling } else { RunPhase::Running });
    }
    let calls = recorded.lock().unwrap();
    let paths = calls.iter().filter(|(method, _, _)| method == "POST").map(|(_, path, _)| path.as_str()).collect::<Vec<_>>();
    // A normal Stop must not restart pending work with ?resume=true.
    assert_eq!(paths, ["/api/session/ses-1/interrupt", "/api/session/idle/interrupt", "/api/session/malformed/interrupt"]);
}

#[tokio::test]
async fn followup_and_steer_reach_the_native_prompt_command_skill_and_compaction() {
    let (driver, recorded) = spawn_mock_opencode().await;
    assert!(driver.capabilities().supports_steer);
    assert!(driver.capabilities().supports_queue);
    let ctx = DriverContext {
        profile: "default".to_owned(),
        opencode_generation: Some("gen-1".to_owned()),
        ..Default::default()
    };
    let key = SessionKey::validated("default", ProviderId::Opencode, "ses-1").unwrap();
    for (text, path) in [
        ("Regular prompt", "/api/session/ses-1/prompt"),
        ("/test argument", "/api/session/ses-1/command"),
        ("/test-skill", "/api/session/ses-1/prompt"),
        ("/compact", "/api/session/ses-1/compact"),
    ] {
        for (mode, expected) in [("followUp", "queue"), ("steer", "steer")] {
            driver.send_turn(&ctx, &key, json!(text), Vec::new(), json!({"deliveryMode":mode}), None).await.unwrap();
            let calls = recorded.lock().unwrap();
            let (_, _, body) = calls.iter().rev().find(|(method, url, _)| method == "POST" && url == path).unwrap();
            assert_eq!(body["delivery"], expected, "{text}/{mode}: {body}");
            assert!(body.get("deliveryMode").is_none());
            if text == "/test-skill" {
                assert_eq!(body["skills"], json!([{"id":"test-skill"}]));
            }
        }
    }
}
#[test]
fn media_uses_native_file_url_or_exact_inline_mime() {
    let attachments = [
        SessionAttachment { path:"/uploads/song clip.mp3".into(), mime_type:Some("audio/mpeg".into()),
            reference:true, ..Default::default() },
        SessionAttachment { mime_type:Some("video/mp4".into()),base64:Some("YQ==".into()),..Default::default() },
    ];
    let body=build_opencode_prompt_body(&json!("Inspect"),&attachments,&json!({}),None).unwrap();
    assert_eq!(body["files"][0]["uri"],"file:///uploads/song%20clip.mp3");
    assert_eq!(body["files"][1]["uri"],"data:video/mp4;base64,YQ==");
}

#[tokio::test]
async fn settings_inventory_uses_native_event_feed_without_a_session() {
    use axum::{body::{Body,Bytes},response::Response};
    use tokio::sync::Notify;
    let emit=Arc::new(Notify::new());
    let app=Router::new().route("/api/event",axum::routing::get({
        let emit=emit.clone();
        move || {
            let emit=emit.clone();
            async move {
                let stream=futures_util::stream::unfold(0,move|step|{
                    let emit=emit.clone();
                    async move {
                        match step {
                            0=>{emit.notified().await;Some((Ok::<_,std::convert::Infallible>(Bytes::from_static(
                                b"data: {\"id\":\"native-skill\",\"type\":\"skill.updated\",\"location\":{\"directory\":\"/project\"}}\n\n")),1))},
                            _=>{std::future::pending::<()>().await;None}
                        }
                    }
                });
                Response::builder().header("content-type","text/event-stream").body(Body::from_stream(stream)).unwrap()
            }
        }
    }));
    let listener=TcpListener::bind("127.0.0.1:0").await.unwrap();
    let port=listener.local_addr().unwrap().port();
    let server=tokio::spawn(async move{axum::serve(listener,app).await.unwrap()});
    let proxy=OpenCodeProxy::managed().unwrap();
    proxy.publish_for_runtime_scoped("linux-runtime-a",port,"secret","gen-1",Some("default")).unwrap();
    let driver=OpenCodeDriver::new(proxy,SessionStore::new());
    let (_,username,password,client)=driver.proxy.resolve_upstream_auth(Some("gen-1")).unwrap();
    let _=driver.ensure_sse_bridge(port,&OpenCodeAuth{username,password},&client,"default",Some("gen-1"));
    let key=(port,"default".to_owned(),Some("gen-1".to_owned()));
    let mut events=driver.attached_sse.lock().unwrap().get(&key).unwrap().events.subscribe();
    emit.notify_one();
    let event=tokio::time::timeout(Duration::from_secs(3),events.recv()).await.unwrap().unwrap();
    assert_eq!(event["field"],"openCodeSlashChange");
    assert_eq!(event["generation"],"gen-1"); assert_eq!(event["runtimeId"],"linux-runtime-a");
    assert_eq!(event["directory"],"/project");
    assert!(driver.store.list_keys_for("default",Some(ProviderId::Opencode)).is_empty());
    server.abort();
}
