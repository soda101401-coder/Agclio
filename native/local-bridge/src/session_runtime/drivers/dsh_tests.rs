use super::*;
use axum::{Json, Router, extract::ws::{Message, WebSocketUpgrade}, routing::{get, post}};
use futures_util::StreamExt;
use tokio::net::TcpListener;

#[tokio::test]
async fn dsh_driver_real_mux_ws_and_rpc_roundtrip() {
    roundtrip_dsh_mux_and_rpc(false).await;
}

#[tokio::test]
async fn managed_bridge_uses_rust_native_remote_owner_without_switching_local() {
    roundtrip_dsh_mux_and_rpc(true).await;
}

async fn roundtrip_dsh_mux_and_rpc(with_host: bool) {
    let seen_rpcs: Arc<Mutex<Vec<(String, Value)>>> = Arc::new(Mutex::new(Vec::new()));
    let seen_clone = seen_rpcs.clone();
    let app = Router::new()
        .route("/api/remote.mux", get(move |headers: axum::http::HeaderMap, ws: WebSocketUpgrade| async move {
            if with_host {
                assert_eq!(headers["host"], "dsh.fixture");
                assert_eq!(headers["cookie"], format!("{}=fixture-bound", expected_cookie_name("dsh.fixture")));
                assert!(!headers.contains_key("origin"));
            }
            ws.on_upgrade(|mut socket| async move {
                let mut control_stream_id = None;
                while let Some(Ok(Message::Text(raw))) = socket.next().await {
                    let req: Value = serde_json::from_str(&raw).unwrap();
                    let sid = req["streamId"].as_str().unwrap().to_owned();
                    match req["endpoint"].as_str() {
                        Some("$events") => {
                            let ready = json!({ "type": "item", "streamId": sid, "value": { "type": "ready", "clientId": "cli-42", "host": { "home": "/home/dsh" } } });
                            let _ = socket.send(Message::Text(ready.to_string().into())).await;
                            let wf = json!({ "type": "item", "streamId": sid, "value": { "type": "waterfall", "eventId": "ev-9", "event": "approval/request", "agentId": "sess-1", "request": { "toolName": "bash", "reason": "Run tests" } } });
                            let _ = socket.send(Message::Text(wf.to_string().into())).await;
                        }
                        Some("session/control") => {
                            control_stream_id = Some(sid);
                        }
                        Some("session/observeState") => {
                            let state = json!({"type":"item","streamId":sid,"value":{"cursor":14,"active":true,"running":true,
                                "queue":[{"id":"q-1","placement":"queued","content":[{"type":"text","text":"Queued"},{"type":"image","data":"non-persisted"}]}],
                                "pendingInput":[]}});
                            let _ = socket.send(Message::Text(state.to_string().into())).await;
                        }
                        Some("session/follow") => {
                            let snap = json!({ "type": "item", "streamId": sid, "value": { "type": "snapshot",
                                "projections": { "asOfSeq": 12, "values": { "title": "Mux Chat", "planMode": "active",
                                    "modelSelection": { "lastUsed": {"provider":"native","model":"used"}, "next": {"provider":"native","model":"opening","reasoningEffort":"high"} },
                                    "permissions":{"currentValue":"read"},
                                    "userQuestions":{"active":[{"state":"continued","callId":"call-1","questions":[{"id":"question","question":"Pick options","multiSelect":true,"options":[{"label":"first"},{"label":"second"}]}]}]} } }, "records": [] } });
                            let _ = socket.send(Message::Text(snap.to_string().into())).await;
                            // The native producer emits injected context as a model user-role event,
                            // and its process-local assistant chunks have a nested envelope.
                            for value in [
                                json!({"type":"event","event":{"seq":13,"type":"user/message","data":{"source":{"kind":"runtime-context"},"content":[{"type":"text","text":"<system-reminder>runtime context"}]}}}),
                                json!({"type":"assistant-stream","frame":{"type":"start","attemptId":"m1","revision":1,"turn":1,"step":1,"startedAfterSeq":13}}),
                                json!({"type":"assistant-stream","frame":{"type":"chunk","attemptId":"m1","revision":2,"index":0,"chunk":{"type":"text-delta","delta":"Hello Mux"}}}),
                                json!({"type":"event","event":{"seq":14,"type":"assistant/message","data":{"turn":1,"step":1,"message":{"content":[{"type":"text","text":"Hello Mux"}]}}}}),
                            ] {
                                let frame=json!({"type":"item","streamId":sid,"value":value});
                                let _=socket.send(Message::Text(frame.to_string().into())).await;
                            }
                            if let Some(control) = &control_stream_id {
                                for (seq, model) in [(14, "live"), (13, "late")] {
                                    let changed = json!({ "type": "item", "streamId": control, "value": {
                                        "type":"projection","sessionId":"sess-1","seq":seq,"changes":[
                                            {"key":"modelSelection","val":{"lastUsed":{"provider":"native","model":"used"},
                                                "next":{"provider":"native","model":model}}}
                                        ] } });
                                    let _ = socket.send(Message::Text(changed.to_string().into())).await;
                                }
                            }
                        }
                        _ => {}
                    }
                }
            })
        }))
        .route("/api/{*endpoint}", post(move |axum::extract::Path(ep): axum::extract::Path<String>, headers: axum::http::HeaderMap, Json(body): Json<Value>| {
            let seen = seen_clone.clone();
            async move {
                if with_host {
                    assert_eq!(headers["host"], "dsh.fixture");
                    assert_eq!(headers["cookie"], format!("{}=fixture-bound", expected_cookie_name("dsh.fixture")));
                    assert!(!headers.contains_key("origin"));
                }
                seen.lock().unwrap().push((ep.clone(), body["payload"]["args"].clone()));
                let args = &body["payload"]["args"];
                if (ep == "llm/discoverModels" && args["settingsNs"] == "rejected")
                    || (ep == "credentials/set" && args["ref"] == "REJECTED") {
                    return Json(json!({ "type": "server-response", "result": { "ok": false,
                        "error": {"code":"fixture/rejected","message":"fixture-secret must not be reflected" } } }));
                }
                let val = match ep.as_str() {
                    "llm/listProviders" => json!([{"id":"fixture"}]),
                    "llm/listConfigurableProviders" => json!([{"provider":"custom","settingsNs":"models"}]),
                    "llm/discoverModels" => json!([{"id":"fixture-model"}]),
                    "credentials/describe" => json!({"MODEL_KEY":{"configured":true,"masked":"••••"}}),
                    "credentials/set" => json!({"value":"fixture-secret"}),
                    "settings/mutate" if args["ns"] == "confirmed" =>
                        json!({"ns":"confirmed","revision":3,"value":{"models":["native"]}}),
                    "settings/describe" => json!({"writable":false,"namespaces":[
                        {"ns":"readback","revision":5,"value":{"models":["readback"]}}
                    ]}),
                    "session/list" => json!({ "items": [{ "sessionId": "sess-1", "title": "Mux Chat", "running": false }] }),
                    "goals/get" => json!({"goal":{"id":"goal-1","revision":4,"objective":"native goal","phase":"active"}}),
                    "goals/edit" => json!({"ok":true}),
                    "agentTeams/setEnabled" => json!({"ok":true}),
                    "session/projections" => json!({"kind":"sequenced","values":{"agentTeam":{"enabled":true,"tasks":[]}}}),
                    "sessionReferenceResolver/candidates" => json!([{"sessionId":"other","mention":"@session:other"}]),
                    "sessionStatus/mark" => json!({"ok":true}),
                    "session/create" => json!({ "sessionId": "sess-1", "agentPreset": "standard" }),
                    "session/fork" => {
                        let at = body["payload"]["args"]["request"]["atSeq"].as_i64().unwrap();
                        json!({ "sessionId": format!("branch-{at}") })
                    },
                    "session/prompt" => json!({ "accepted": true }),
                    "session/cancel" => json!({ "accepted": true }),
                    "schedule/deleteInactive" => json!({"deleted": 2}),
                    "schedule/run" => if body["payload"]["args"]["request"]["id"] == "missing" {
                        json!({"id":"missing","code":"schedule/not-found"})
                    } else { json!({"id":"existing","status":"queued"}) },
                    "session/selectModel" => json!({ "selected": {"provider":"other","model":"tag:child","reasoningEffort":"max"} }),
                    "permissionPresets/set" => json!({"currentValue":"read","sandboxMode":"workspace","approvalPolicy":"ask"}),
                    "commands/execute" => json!({"result":{"kind":"success","text":"Queued by native host"}}),
                    "userQuestions/answer" => Value::Bool(false),
                    "$events/result" => json!({ "ok": true }),
                    "account/getBalance" => json!({ "status": "ready", "value": [{ "currency": "CNY", "balance": "12.50" }], "bonusWallets": [{ "currency": "CNY", "balance": "1.25" }] }),
                    _ => json!({ "ok": true }),
                };
                Json(json!({ "type": "server-response", "result": { "ok": true, "value": val } }))
            }
        }));

    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    let server = tokio::spawn(async move { let _ = axum::serve(listener, app).await; });

    let home = tempfile::tempdir().unwrap();
    let store = if with_host { SessionStore::with_home_dir(home.path().to_owned()) } else { SessionStore::new() };
    let (_shutdown, receiver) = watch::channel(false);
    let driver = if with_host { DshDriver::with_host(dsh_host::Host::new("runtime-core".into(), receiver), store.clone()) }
        else { DshDriver::new(store.clone()) };
    let mut ctx = DriverContext { profile: "work".into(), ..Default::default() };
    let base = format!("http://{addr}");
    let mut creation = json!({ "dshBaseUrl": base, "cwd": "/repo" });
    if with_host {
        let settings = SessionKey::validated("work", ProviderId::Dsh, "settings").unwrap();
        assert!(driver.native_action(&ctx, &settings, "connect_remote",
            json!({"dshBaseUrl":base,"hostHeader":"dsh.fixture","cookie":"dsh-auth-wrong=private"})).await.is_err());
        let peer = driver.native_action(&ctx, &settings, "connect_remote", json!({
            "dshBaseUrl":base,"hostHeader":"dsh.fixture",
            "cookie":format!("{}=fixture-bound", expected_cookie_name("dsh.fixture")),
        })).await.unwrap();
        assert_eq!(peer["authority"], "dsh.fixture");
        assert!(peer.get("cookie").is_none());
        ctx.instance_id = Some(peer["instanceId"].as_str().unwrap().to_owned());
        assert_eq!(driver.list_sessions(&ctx).await.unwrap()[0].key.conversation_id, "sess-1");
        let foreign = DriverContext { profile: "other".into(), ..ctx.clone() };
        assert!(driver.list_sessions(&foreign).await.is_err());
        assert!(driver.list_sessions(&DriverContext { instance_id: None, ..ctx.clone() }).await.is_err());
        creation = json!({ "cwd": "/repo" });
    }
    let created = driver.create_session(&ctx, creation).await.unwrap();
    assert_eq!(created.key.conversation_id, "sess-1");
    // An unconfigured draft starts on the daemon default without a model mutation.
    assert!(seen_rpcs.lock().unwrap().iter().all(|(ep, _)| ep != "session/selectModel"));

    // Wait briefly for mux snapshot + delta + waterfall approval
    for _ in 0..40 {
        if store.snapshot(&created.key).is_some_and(|s| s.messages.first().is_some_and(|m| m.text == "Hello Mux" && !m.streaming)
            && !s.pending_approvals.is_empty() && s.native_ext["dshControlSeq"] == 14 && s.native_ext["dshQueue"].is_array()) {
            break;
        }
        tokio::time::sleep(Duration::from_millis(25)).await;
    }
    let snap = store.snapshot(&created.key).unwrap();
    assert_eq!(snap.messages[0].text, "Hello Mux");
    assert_eq!(snap.messages.len(),1);
    assert!(!snap.messages[0].streaming);
    assert_eq!(snap.native_ext["planMode"], "active");
    assert_eq!(snap.native_ext["modelSelection"]["next"]["model"], "live");
    assert_eq!(snap.native_ext["modelSelection"]["lastUsed"]["model"], "used");
    assert!(snap.native_ext["modelSelection"]["next"].get("reasoningEffort").is_none());
    assert_eq!(snap.native_ext["permissions"]["currentValue"], "read");
    let goal=driver.native_action(&ctx,&created.key,"goal_get",json!({})).await.unwrap();
    assert_eq!(goal["id"],"goal-1");
    assert_eq!(store.snapshot(&created.key).unwrap().native_ext["goal"]["revision"],4);
    let edited=driver.native_action(&ctx,&created.key,"goal_edit",json!({"id":"goal-1","revision":4,"objective":"native goal"})).await.unwrap();
    assert_eq!(edited["id"],"goal-1");
    assert_eq!(driver.native_action(&ctx,&created.key,"agent_team_set_enabled",json!({"enabled":true})).await.unwrap()["enabled"],true);
    assert_eq!(store.snapshot(&created.key).unwrap().native_ext["agentTeam"]["enabled"],true);
    assert_eq!(driver.native_action(&ctx,&created.key,"session_ref_candidates",json!({"query":"other"})).await.unwrap()[0]["sessionId"],"other");
    driver.native_action(&ctx,&created.key,"session_mark_unread",json!({})).await.unwrap();
    let foreign_row=SessionKey::validated("work",ProviderId::Dsh,"not-in-catalog").unwrap();
    assert!(driver.native_action(&ctx,&foreign_row,"session_mark_unread",json!({})).await.is_err());
    let wire=seen_rpcs.lock().unwrap();
    assert!(wire.iter().any(|(ep,args)|ep=="goals/edit"&&args==&json!({"agentId":"sess-1","ref":{"id":"goal-1","revision":4},"request":{"objective":"native goal"}})));
    assert!(wire.iter().any(|(ep,args)|ep=="agentTeams/setEnabled"&&args==&json!({"sessionId":"sess-1","enabled":true})));
    assert!(wire.iter().any(|(ep,args)|ep=="sessionReferenceResolver/candidates"&&args==&json!({"sessionId":"sess-1","query":"other"})));
    assert_eq!(wire.iter().filter(|(ep,_)|ep=="sessionStatus/mark").count(),1);
    drop(wire);

    assert_eq!(snap.native_ext["dshQueue"][0], json!({
        "id":"q-1","placement":"queued","text":"Queued","attachmentCount":1
    }));
    let request_id = snap.pending_approvals[0].request_id.clone();
    assert_eq!(snap.pending_approvals[0].payload["nativeEventId"], "ev-9");
    assert_eq!(request_id, commands::native_waterfall_key("cli-42", "ev-9"));
    let other = SessionKey::validated("work", ProviderId::Dsh, "someone-else").unwrap();
    assert!(driver.respond_approval(&ctx, &other, &request_id, Some(json!({"decision":"allowed-once"})), None).await.is_err());
    assert!(driver.respond_approval(&ctx, &created.key, &request_id, None, None).await.is_err());
    assert!(driver.respond_approval(&ctx, &created.key, &request_id, Some(json!({"decision":"not-a-cli-decision"})), None).await.is_err());
    assert!(seen_rpcs.lock().unwrap().iter().all(|(ep, _)| ep != "$events/result"));
    driver.respond_approval(&ctx, &created.key, &request_id, Some(json!({ "decision": "allowed-once" })), None).await.unwrap();
    assert!(driver.respond_approval(&ctx, &created.key, &request_id, Some(json!({"decision":"allowed-once"})), None).await.is_err());
    assert_eq!(snap.native_ext["interactionRequests"][0]["requestId"], "call-1");
    assert_eq!(snap.native_ext["interactionRequests"][0]["payload"]["presentation"]["isBlocking"], false);
    assert!(driver.respond_approval(&ctx, &created.key, "not-observed", Some(json!({
        "continued":true,"callId":"not-observed","answers":[{"id":"question","selected":["first"]}]
    })), None).await.is_err());
    assert!(seen_rpcs.lock().unwrap().iter().all(|(ep,_)|ep!="userQuestions/answer"));
    assert!(driver.respond_approval(&ctx, &created.key, "call-1", Some(json!({
        "answers":{"question":["first","second"]}, "responses":[{"questionId":"question","selectedOptionIds":["first","second"]}]
    })), None).await.is_err());
    let selected = driver.set_config(&ctx, &created.key, json!({"model":"other:tag:child","reasoningEffort":"max"})).await.unwrap();
    assert_eq!(selected["selectedModel"]["selected"]["model"], "tag:child");
    let permission = driver.set_config(&ctx, &created.key, json!({"permissionPreset":"read"})).await.unwrap();
    assert_eq!(permission["permissionPreset"]["currentValue"], "read");
    assert!(driver.set_config(&ctx, &created.key, json!({"planMode":"unrecognized"})).await.is_err());
    assert!(driver.set_config(&ctx, &created.key, json!({"expectedModel":"native:stale","reasoningEffort":"low"})).await.is_err());
    assert!(driver.set_config(&ctx, &created.key, json!({"planMode":true})).await.is_ok());
    assert!(driver.set_config(&ctx, &created.key, json!({"planMode":"off"})).await.is_ok());
    assert_eq!(store.snapshot(&created.key).unwrap().native_ext["modelSelection"]["next"]["model"], "live");
    assert!(driver.capabilities().supports_steer);
    driver.send_turn(&ctx, &created.key, json!("ping"), vec![], json!({}), None).await.unwrap();
    let before_steer = store.snapshot(&created.key).unwrap().run_state;
    let receipt = driver.send_turn(&ctx, &created.key, json!("change direction"), vec![],
        json!({"deliveryMode":"steer", "clientTxnId":"composer-steer"}), None).await.unwrap();
    assert_eq!(receipt["requestId"], "composer-steer");
    assert_eq!(store.snapshot(&created.key).unwrap().run_state.phase, before_steer.phase);
    driver.cancel_turn(&ctx, &created.key).await.unwrap();
    assert_eq!(store.snapshot(&created.key).unwrap().run_state.phase, RunPhase::Running);
    let bal = driver.native_action(&ctx, &created.key, "account_balance", json!({})).await.unwrap();
    assert_eq!(bal, json!({"recharge":[{"currency":"CNY","balance":"12.50"}],"bonus":[{"currency":"CNY","balance":"1.25"}]}));
    let settings = SessionKey::validated("work", ProviderId::Dsh, "schedules").unwrap();
    assert_eq!(driver.native_action(&ctx, &settings, "schedules_delete_inactive", json!({})).await.unwrap()["deleted"], 2);
    driver.native_action(&ctx, &settings, "schedule_set_active", json!({"id":"existing", "active":false})).await.unwrap();
    driver.native_action(&ctx, &settings, "schedule_delete", json!({"id":"ended", "expectedUpdatedAt":null})).await.unwrap();
    assert!(driver.native_action(&ctx, &settings, "schedule_run", json!({"id":"missing"})).await.is_err());
    assert!(driver.native_action(&ctx, &settings, "schedule_run", json!({"id":"existing"})).await.is_ok());
    let models = SessionKey::validated("work", ProviderId::Dsh, "model-settings").unwrap();
    assert_eq!(driver.native_action(&ctx, &models, "list_providers", json!({})).await.unwrap()[0]["id"], "fixture");
    assert_eq!(driver.native_action(&ctx, &models, "list_configurable_providers", json!({})).await.unwrap()[0]["provider"], "custom");
    let discovery = json!({"settingsNs":"models","request":{"baseURL":"http://models.fixture","api":"openai","apiKey":"fixture-secret"}});
    assert_eq!(driver.native_action(&ctx, &models, "discover_provider_models", discovery.clone()).await.unwrap()[0]["id"], "fixture-model");
    assert_eq!(driver.native_action(&ctx, &models, "describe_credentials", json!({"refs":["MODEL_KEY"]})).await.unwrap()["MODEL_KEY"]["masked"], "••••");
    let set = driver.native_action(&ctx, &models, "set_api_key", json!({"ref":"MODEL_KEY","apiKey":" fixture-secret "})).await.unwrap();
    assert!(set.is_null());
    let rejected = driver.native_action(&ctx, &models, "set_api_key", json!({"ref":"REJECTED","apiKey":"fixture-secret"})).await.unwrap_err();
    assert_eq!(rejected.message, "DSH could not save the credential");
    let rejected = driver.native_action(&ctx, &models, "discover_provider_models", json!({"settingsNs":"rejected","request":{"apiKey":"fixture-secret"}})).await.unwrap_err();
    assert_eq!(rejected.message, "DSH could not discover models with the supplied credential");
    assert!(driver.native_action(&ctx, &models, "clear_api_key", json!({"ref":"MODEL_KEY"})).await.unwrap().is_null());
    let ops = json!([{"op":"set","path":["models"],"value":["native"]}]);
    assert_eq!(driver.native_action(&ctx, &models, "settings_mutate", json!({"ns":"confirmed","ops":ops,"expectedRevision":2})).await.unwrap()["revision"], 3);
    let readback = driver.native_action(&ctx, &models, "settings_mutate", json!({"ns":"readback","ops":ops})).await.unwrap();
    assert_eq!(readback["revision"], 5);
    assert_eq!(readback["writable"], false);
    assert!(driver.native_action(&ctx, &models, "settings_mutate", json!({"ns":"unknown","ops":ops})).await.is_err());
    if with_host {
        let foreign = SessionKey::validated("other", ProviderId::Dsh, "model-settings").unwrap();
        let other = DriverContext { profile: "other".into(), ..ctx.clone() };
        assert!(driver.native_action(&other, &foreign, "set_api_key", json!({"ref":"FOREIGN","apiKey":"fixture-secret"})).await.is_err());
    }
    let wire = seen_rpcs.lock().unwrap().clone();
    assert_eq!(wire.iter().filter(|(ep, _)| ep == "settings/mutate").count(), 3);
    assert_eq!(wire.iter().filter(|(ep, _)| ep == "settings/describe").count(), 2);
    assert!(wire.iter().any(|(ep, args)| ep == "settings/mutate" && args["expectedRevision"] == 2 && args["ops"] == ops));
    assert!(wire.iter().any(|(ep, args)| ep == "settings/mutate" && args["ns"] == "readback" && args.get("expectedRevision").is_none()));
    assert!(wire.iter().any(|(ep, args)| ep == "llm/discoverModels" && *args == discovery));
    assert_eq!(wire.iter().filter(|(ep, _)| ep == "credentials/set").count(), 2);
    assert!(wire.iter().any(|(ep, args)| ep == "credentials/set" && *args == json!({"ref":"MODEL_KEY","value":"fixture-secret"})));
    let pricing = driver.native_action(&ctx, &created.key, "estimate_token_pricing", json!({
        "modelId": "deepseek-account:deepseek-flash", "promptTokens": 1_000_000, "outputTokens": 1_000_000,
        "currency": "CNY", "timestampMs": 1_787_190_000_000_i64
    })).await.unwrap();
    assert_eq!(pricing["modelCanonicalId"], "deepseek-flash");
    assert!(pricing["cost"].as_f64().unwrap() > 0.0);

    let rpcs = seen_rpcs.lock().unwrap().clone();
    assert_eq!(rpcs.iter().filter(|(ep, _)| ep == "$events/result").count(), 1);
    assert!(rpcs.iter().any(|(ep, a)| ep == "$events/result" && a["clientId"] == "cli-42" && a["eventId"] == "ev-9"));
    assert!(rpcs.iter().any(|(ep, a)| ep == "session/selectModel" && a["request"]["provider"] == "other"
        && a["request"]["model"] == "tag:child" && a["request"]["reasoningEffort"] == "max"));
    assert!(rpcs.iter().any(|(ep, a)| ep == "userQuestions/answer"
        && a["answer"]["answers"][0]["selected"] == json!(["first", "second"])));
    assert_eq!(rpcs.iter().filter(|(ep, _)| ep == "permissionPresets/set").count(), 1);
    let plan_lines: Vec<&str> = rpcs.iter().filter(|(ep, _)| ep == "commands/execute")
        .filter_map(|(_, args)| args["line"].as_str()).collect();
    assert_eq!(plan_lines, ["/plan", "/plan off"]);
    let prompts = rpcs.iter().filter(|(ep, _)| ep == "session/prompt").map(|(_, args)| &args["request"]).collect::<Vec<_>>();
    assert_eq!(prompts.len(), 2);
    assert_eq!(prompts[0]["mode"], "queue");
    assert_eq!(prompts[1]["mode"], "steer");
    assert_eq!(prompts[1]["requestId"], "composer-steer");
    assert!(rpcs.iter().any(|(ep, _)| ep == "session/cancel"));
    let edits: Vec<_> = rpcs.iter().filter(|(ep, _)| ep == "schedule/edit").map(|(_, args)| &args["request"]).collect();
    assert_eq!(edits, [
        &json!({"id":"existing","action":"update","patch":{"active":false}}),
        &json!({"id":"ended","action":"delete","expectedUpdatedAt":null}),
    ]);
    assert_eq!(rpcs.iter().filter(|(ep, _)| ep == "schedule/deleteInactive").count(), 1);
    if with_host {
        let (_restart, receiver) = watch::channel(false);
        let restarted = DshDriver::with_host(dsh_host::Host::new("runtime-core".into(), receiver),
            SessionStore::with_home_dir(home.path().to_owned()));
        let settings = SessionKey::validated("work", ProviderId::Dsh, "settings").unwrap();
        let peer = restarted.native_action(&ctx, &settings, "connect_remote",
            json!({"dshBaseUrl":base,"hostHeader":"dsh.fixture"})).await.unwrap();
        assert!(peer.get("cookie").is_none());
        assert_ne!(peer["instanceId"].as_str(), ctx.instance_id.as_deref());
        let resumed = DriverContext { instance_id: peer["instanceId"].as_str().map(str::to_owned), ..ctx.clone() };
        assert_eq!(restarted.list_sessions(&resumed).await.unwrap()[0].key.conversation_id, "sess-1");
        let event_owner = session_owner(&store, &created.key).expect("created session has native owner");
        project_dsh_durable_event(&store, &created.key, &json!({"seq":46,"type":"message/user","data":{"text":"original edit"}}), &event_owner);
        project_dsh_durable_event(&store, &created.key, &json!({"seq":50,"type":"message/user","data":{"text":"original retry"}}), &event_owner);
        project_dsh_durable_event(&store, &created.key, &json!({"seq":51,"type":"message/assistant","data":{"text":"finished"}}), &event_owner);
        assert!(driver.native_action(&ctx, &created.key, "fork_edit_message", json!({"messageId":"seq-51"})).await.is_err());
        let edit = driver.native_action(&ctx, &created.key, "fork_edit_message", json!({"messageId":"seq-46"})).await.unwrap();
        assert_eq!(edit, json!({"conversationId":"branch-45","text":"original edit"}));
        let retry = driver.native_action(&ctx, &created.key, "regenerate_message", json!({"messageId":"seq-51"})).await.unwrap();
        assert_eq!(retry, json!({"conversationId":"branch-49"}));
        let calls = seen_rpcs.lock().unwrap().clone();
        let relevant: Vec<_> = calls.iter().filter(|(method, args)| method == "session/fork" ||
            (method == "session/prompt" && args["request"]["sessionId"].as_str().is_some_and(|id| id.starts_with("branch-"))))
            .collect();
        assert_eq!(relevant.len(), 3);
        assert_eq!(relevant[0].1["request"]["atSeq"], 45);
        assert_eq!(relevant[1].1["request"]["atSeq"], 49);
        assert_eq!(relevant[2].1["request"]["sessionId"], "branch-49");
        assert_eq!(relevant[2].1["request"]["content"][0]["text"], "original retry");
        let before = seen_rpcs.lock().unwrap().len();
        assert_eq!(driver.native_action(&ctx, &settings, "disconnect_remote", json!({})).await.unwrap()["disconnected"], true);
        assert!(driver.list_sessions(&ctx).await.is_err());
        assert_eq!(seen_rpcs.lock().unwrap().len(), before);
        assert!(restarted.list_sessions(&resumed).await.is_ok());
    }
    server.abort();
}

#[tokio::test]
async fn dsh_driver_rejects_dispatch_without_bound_daemon() {
    let store = SessionStore::new();
    let driver = DshDriver::new(store);
    let ctx = DriverContext { profile: "default".into(), ..Default::default() };
    let key = SessionKey::validated("default", ProviderId::Dsh, "s1").unwrap();
    assert!(driver.send_turn(&ctx, &key, json!("hi"), vec![], json!({}), None).await.is_err());
}

#[tokio::test]
async fn dsh_native_session_owner_does_not_follow_foreground_runtime() {
    async fn mock_daemon(label: &'static str) -> (u16, Arc<Mutex<Vec<String>>>, tokio::task::JoinHandle<()>) {
        let requests = Arc::new(Mutex::new(Vec::new()));
        let seen = requests.clone();
        let app = Router::new()
            .route("/api/remote.mux", get(move |ws: WebSocketUpgrade| async move {
                ws.on_upgrade(move |mut socket| async move {
                    while let Some(Ok(Message::Text(raw))) = socket.next().await {
                        let wire: Value = serde_json::from_str(&raw).unwrap();
                        let sid = wire["streamId"].as_str().unwrap();
                        let frame = match wire["endpoint"].as_str() {
                            Some("$events") => json!({"type":"ready","clientId":label}),
                            Some("session/follow") => json!({
                                "type":"snapshot", "projections":{"asOfSeq":1,"values":{"title":label}},
                                "records":[]
                            }),
                            _ => continue,
                        };
                        socket.send(Message::Text(json!({"type":"item","streamId":sid,"value":frame}).to_string().into())).await.unwrap();
                        if wire["endpoint"] == "session/follow" {
                            let event = json!({"type":"item","streamId":sid,"value":{"type":"event","event":{"type":"noop"}}});
                            let _ = socket.send(Message::Text(event.to_string().into())).await;
                        }
                    }
                })
            }))
            .route("/api/{*endpoint}", post(move |axum::extract::Path(ep): axum::extract::Path<String>, Json(body): Json<Value>| {
                let seen = seen.clone();
                async move {
                    seen.lock().unwrap().push(ep.clone());
                    let value = match ep.as_str() {
                        "session/create" => json!({"sessionId":"same-id"}),
                        "session/projections" if body["payload"]["args"]["request"]["sessionId"] == "same-id" =>
                            json!({"kind":"sequenced","asOfSeq":1,"values":{}}),
                        "session/projections" => Value::Null,
                        "session/prompt" => json!({"accepted":true}),
                        "session/selectModel" => json!({"selected":{"provider":"native","model":"chosen"}}),
                        "$events/result" => json!({"ok":true}),
                        _ => json!({}),
                    };
                    Json(json!({"type":"server-response","result":{"ok":true,"value":value}}))
                }
            }));
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        (port, requests, tokio::spawn(async move { let _ = axum::serve(listener, app).await; }))
    }

    let (port_a, calls_a, server_a) = mock_daemon("native-A1").await;
    let (port_b, calls_b, server_b) = mock_daemon("native-B").await;
    let (port_next, calls_next, server_next) = mock_daemon("native-A2").await;
    let (_stop, shutdown) = watch::channel(false);
    let host = dsh_host::Host::new(std::path::PathBuf::from("runtime-core"), shutdown);
    let (_stopped_a, done_a) = host.insert_for_test("work", "runtime-a", "generation-a1", port_a);
    let (_stopped_b, _done_b) = host.insert_for_test("work", "runtime-b", "generation-b", port_b);
    let store = SessionStore::new();
    let driver = DshDriver::with_host(host.clone(), store.clone());
    let ctx = DriverContext { profile:"work".into(), ..Default::default() };
    assert!(driver.list_sessions(&ctx).await.is_err());
    assert!(driver.create_session(&ctx, json!({"runtimeId":"missing"})).await.is_err());
    let snap = driver.create_session(&ctx, json!({"runtimeId":"runtime-a"})).await.unwrap();
    assert_eq!(snap.native_ext["dshOwner"]["runtimeId"], "runtime-a");
    assert_eq!(snap.native_ext["title"], "native-A1");

    let foreground_b = DriverContext { instance_id:Some("runtime-b".into()), ..ctx.clone() };
    driver.send_turn(&foreground_b, &snap.key, json!("send A, not B"), vec![], json!({}), None).await.unwrap();
    driver.set_config(&foreground_b, &snap.key, json!({"model":"native:chosen"})).await.unwrap();
    assert!(driver.set_config(&ctx, &snap.key, json!({"runtimeId":"runtime-b","model":"native:chosen"})).await.is_err());
    assert!(driver.resume_session(&ctx, &snap.key, json!({"runtimeId":"runtime-b"})).await.is_err());
    let foreign = DriverContext { profile:"personal".into(), instance_id:Some("runtime-a".into()), ..Default::default() };
    assert!(driver.list_sessions(&foreign).await.is_err());
    assert!(driver.send_turn(&foreign, &snap.key, json!("wrong profile"), vec![], json!({}), None).await.is_err());
    let missing = SessionKey::validated("work", ProviderId::Dsh, "missing").unwrap();
    assert!(driver.resume_session(&ctx, &missing, json!({"runtimeId":"runtime-a"})).await.is_err());
    assert!(store.snapshot(&missing).is_none());
    assert!(calls_b.lock().unwrap().is_empty());

    let old_req = commands::native_waterfall_key("native-A1", "zero");
    store.apply_delta(&snap.key, SessionDelta::ApprovalAdded { approval: ApprovalItem {
        request_id: old_req.clone(), kind:"dsh_permission".into(), title:"Approve".into(),
        preview: None,
        options: Vec::new(),
        payload:json!({"ownerClientId":"native-A1","nativeEventId":"zero"}),
    } });
    done_a.send_replace(Some(true));
    assert!(driver.send_turn(&foreground_b, &snap.key, json!("must not hop"), vec![], json!({}), None).await.is_err());
    let (_stopped_next, _done_next) = host.insert_for_test("work", "runtime-a", "generation-a2", port_next);
    assert!(driver.set_config(&foreground_b, &snap.key, json!({"model":"native:chosen"})).await.is_err());
    assert!(driver.respond_approval(&ctx, &snap.key, &old_req, Some(json!({"decision":"allowed-once"})), None).await.is_err());
    let reopened = driver.resume_session(&foreground_b, &snap.key, json!({})).await.unwrap();
    assert_eq!(reopened.native_ext["dshOwner"]["generation"], "generation-a2");
    assert_eq!(reopened.native_ext["title"], "native-A2");
    assert!(reopened.pending_approvals.is_empty());
    assert!(driver.respond_approval(&ctx, &snap.key, &old_req, Some(json!({"decision":"allowed-once"})), None).await.is_err());
    driver.send_turn(&ctx, &snap.key, json!("resumed A"), vec![], json!({}), None).await.unwrap();
    let calls_a = calls_a.lock().unwrap();
    assert_eq!(calls_a.iter().filter(|rpc| *rpc == "session/prompt").count(), 1);
    assert_eq!(calls_a.iter().filter(|rpc| *rpc == "session/selectModel").count(), 1);
    assert_eq!(*calls_next.lock().unwrap(), ["session/projections", "session/prompt"]);
    assert!(calls_b.lock().unwrap().is_empty());
    for server in [server_a, server_b, server_next] { server.abort(); }
}

#[test]
fn dsh_child_timing_before_catalog_and_late_frames_preserve_parent_scope() {
    let store = SessionStore::new();
    let keys = ["parent", "other"].map(|id| SessionKey::validated("work", ProviderId::Dsh, id).unwrap());
    for key in &keys { store.replace_snapshot(SessionSnapshot::empty(key.clone())); }
    let mut children = subagents::Children::default();
    let timing = |seq: u64, val: Value| json!({
        "type":"projection","sessionId":"child","seq":seq,
        "changes":[{"key":"subagentTiming","val":val}]
    });
    let start = timing(1, json!({"active":{"since":100}}));
    children.control(&store, &keys, &start);
    children.catalog(&store, &keys[0], 7, &json!([{"id":"child","name":"worker","label":"check"}]));
    let rows = || store.snapshot(&keys[0]).unwrap().subagents;
    assert_eq!(rows()[0].status, "running");
    children.control(&store, &keys, &timing(3, json!({"lastTurnCompleted":true,"lastTurnEndedAt":200})));
    children.control(&store, &keys, &start);
    assert_eq!(rows().len(), 1);
    assert_eq!(rows()[0].status, "completed");
    assert!(store.snapshot(&keys[1]).unwrap().subagents.is_empty());
    children.control(&store, &keys, &timing(4, json!({"active":{"since":300}})));
    assert_eq!(rows()[0].status, "running");
    children.control(&store, &keys, &timing(5, json!({"lastTurnCompleted":false,"lastTurnEndedAt":400})));
    assert!(rows().is_empty());
}

#[test]
fn dsh_subagent_tool_keeps_original_record() {
    let store = SessionStore::new();
    let key = SessionKey::validated("work", ProviderId::Dsh, "parent").unwrap();
    project_dsh_event(&store, &key, &json!({
        "type":"tool_call","toolId":"tool-1","kind":"subagent","status":"running",
        "meta":{"childSessionId":"child","prompt":"review"}
    }));
    let snapshot = store.snapshot(&key).unwrap();
    assert_eq!(snapshot.subagents[0].child_session_id.as_deref(), Some("child"));
    assert_eq!(snapshot.messages[0].tool_calls[0].id, "tool-1");
}


#[tokio::test]
async fn attachment_upload_shares_owned_bytes_and_preserves_native_fallback() {
    use axum::{body::Bytes, extract::Query, http::{HeaderMap, StatusCode}};
    let data = (0..=255).collect::<Vec<u8>>();
    let raw = data.clone();
    let original = raw.as_ptr();
    let bytes = Bytes::from(raw);
    assert_eq!(bytes.as_ptr(), original);
    let body = reqwest::Body::from(bytes.clone());
    assert_eq!(body.as_bytes().unwrap().as_ptr(), original);

    for (status, binary_receipt, legacy_receipt, data) in [
        (StatusCode::OK, "binary", "unused", data.clone()),
        (StatusCode::OK, "binary", "unused", vec![]),
        (StatusCode::NOT_FOUND, "", "legacy", data.clone()),
        (StatusCode::OK, "", "legacy", data.clone()),
        (StatusCode::NOT_FOUND, "", "", vec![]),
        (StatusCode::FORBIDDEN, "", "unused", data.clone()),
    ] {
        let expected = data.clone();
        let legacy_expected = data.clone();
        let calls = Arc::new(Mutex::new(Vec::new()));
        let binary_calls = calls.clone();
        let legacy_calls = calls.clone();
        let authority = "dsh.fixture";
        let cookie = format!("{}=fixture", expected_cookie_name(authority));
        let expected_cookie = cookie.clone();
        let legacy_cookie = cookie.clone();
        let app = Router::new()
            .route("/api/session/uploadFileBinary", post(move |headers: HeaderMap, Query(query): Query<HashMap<String, String>>, bytes: Bytes| {
                let expected = expected.clone();
                let calls = binary_calls.clone();
                let cookie = expected_cookie.clone();
                async move {
                    assert_eq!(headers["host"], authority);
                    assert_eq!(headers["cookie"], cookie);
                    assert_eq!(headers["content-type"], "application/octet-stream");
                    assert_eq!(headers["accept"], "application/json");
                    assert_eq!(query["sessionId"], "session +&");
                    assert_eq!(query["name"], "附件 +&.bin");
                    assert_eq!(bytes.as_ref(), expected.as_slice());
                    calls.lock().unwrap().push("binary");
                    (status, Json(json!({"ok":true,"value":{"receiptId":binary_receipt}})))
                }
            }))
            .route("/api/fileUploads/upload", post(move |headers: HeaderMap, Json(body): Json<Value>| {
                let expected = legacy_expected.clone();
                let calls = legacy_calls.clone();
                let cookie = legacy_cookie.clone();
                async move {
                    assert_eq!(headers["host"], authority);
                    assert_eq!(headers["cookie"], cookie);
                    let args = &body["payload"]["args"];
                    assert_eq!(args["agentId"], "session +&");
                    assert_eq!(args["request"]["name"], "附件 +&.bin");
                    assert_eq!(BASE64.decode(args["request"]["data"].as_str().unwrap()).unwrap(), expected);
                    calls.lock().unwrap().push("legacy");
                    Json(json!({"type":"server-response","result":{"ok":true,"value":{"receiptId":legacy_receipt}}}))
                }
            }));
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let base_url = format!("http://{}", listener.local_addr().unwrap());
        let server = tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
        let driver = DshDriver::new(SessionStore::new());
        let ep = DshEndpoint {
            base_url: base_url.clone(), authority: authority.into(), launch_token: None,
            owner: EndpointOwner::Direct { base_url, authority: authority.into(), generation: "fixture".into() },
            profile: "fixture".into(),
        };
        driver.direct_endpoints.lock().unwrap().insert(ep.transport_key(), ep.clone());
        driver.cookies.lock().unwrap().insert(ep.transport_key(), cookie);
        let mut stale = ep.clone();
        stale.profile = "other-profile".into();
        assert!(driver.upload_file(&stale, "session +&", data.clone().into(), Some("附件 +&.bin")).await.is_err());
        assert!(calls.lock().unwrap().is_empty());
        let result = driver.upload_file(&ep, "session +&", data.into(), Some("附件 +&.bin")).await;
        if status == StatusCode::FORBIDDEN {
            assert!(result.unwrap_err().message.contains("403"));
            assert_eq!(*calls.lock().unwrap(), ["binary"]);
        } else if !binary_receipt.is_empty() {
            assert_eq!(result.unwrap(), binary_receipt);
            assert_eq!(*calls.lock().unwrap(), ["binary"]);
        } else {
            if legacy_receipt.is_empty() {
                assert!(result.unwrap_err().message.contains("no receiptId"));
            } else {
                assert_eq!(result.unwrap(), legacy_receipt);
            }
            assert_eq!(*calls.lock().unwrap(), ["binary", "legacy"]);
        }
        server.abort();
    }
}
