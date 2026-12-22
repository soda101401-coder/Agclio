use super::*;
use axum::{Json, Router, extract::ws::{Message, WebSocketUpgrade}, routing::{get, post}};
use futures_util::{SinkExt, StreamExt};
use tokio::net::TcpListener;

#[tokio::test]
async fn dsh_driver_real_mux_ws_and_rpc_roundtrip() {
    let seen_rpcs: Arc<Mutex<Vec<(String, Value)>>> = Arc::new(Mutex::new(Vec::new()));
    let seen_clone = seen_rpcs.clone();
    let app = Router::new()
        .route("/api/remote.mux", get(|ws: WebSocketUpgrade| async move {
            ws.on_upgrade(|mut socket| async move {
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
                        Some("session/follow") => {
                            let snap = json!({ "type": "item", "streamId": sid, "value": { "type": "snapshot", "projections": { "values": { "title": "Mux Chat", "planMode": "active" } }, "records": [] } });
                            let delta = json!({ "type": "item", "streamId": sid, "value": { "type": "assistant-stream", "attemptId": "m1", "kind": "text", "delta": "Hello Mux" } });
                            let _ = socket.send(Message::Text(snap.to_string().into())).await;
                            let _ = socket.send(Message::Text(delta.to_string().into())).await;
                        }
                        _ => {}
                    }
                }
            })
        }))
        .route("/api/{*endpoint}", post(move |axum::extract::Path(ep): axum::extract::Path<String>, Json(body): Json<Value>| {
            let seen = seen_clone.clone();
            async move {
                seen.lock().unwrap().push((ep.clone(), body["payload"]["args"].clone()));
                let val = match ep.as_str() {
                    "session/list" => json!({ "items": [{ "sessionId": "sess-1", "title": "Mux Chat", "running": false }] }),
                    "session/create" => json!({ "sessionId": "sess-1", "agentPreset": "standard" }),
                    "session/prompt" => json!({ "accepted": true }),
                    "session/cancel" => json!({ "cancelled": true }),
                    "$events/result" => json!({ "ok": true }),
                    "account/getBalance" => json!({ "status": "ready", "value": [{ "currency": "CNY", "balance": "12.50" }] }),
                    _ => json!({ "ok": true }),
                };
                Json(json!({ "type": "server-response", "result": { "ok": true, "value": val } }))
            }
        }));

    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    let server = tokio::spawn(async move { let _ = axum::serve(listener, app).await; });

    let store = SessionStore::new();
    let driver = DshDriver::new(store.clone());
    let ctx = DriverContext { profile: "work".into(), ..Default::default() };
    let base = format!("http://{addr}");

    let created = driver.create_session(&ctx, json!({ "dshBaseUrl": base, "cwd": "/repo" })).await.unwrap();
    assert_eq!(created.key.conversation_id, "sess-1");

    // Wait briefly for mux snapshot + delta + waterfall approval
    for _ in 0..40 {
        if store.snapshot(&created.key).is_some_and(|s| s.messages.first().is_some_and(|m| m.text == "Hello Mux") && !s.pending_approvals.is_empty()) {
            break;
        }
        tokio::time::sleep(Duration::from_millis(25)).await;
    }
    let snap = store.snapshot(&created.key).unwrap();
    assert_eq!(snap.messages[0].text, "Hello Mux");
    assert_eq!(snap.native_ext["planMode"], "active");
    assert_eq!(snap.pending_approvals[0].request_id, "ev-9");

    driver.respond_approval(&ctx, &created.key, "ev-9", Some(json!({ "decision": "allowed-once" })), None).await.unwrap();
    driver.send_turn(&ctx, &created.key, json!("ping"), vec![], json!({}), None).await.unwrap();
    driver.cancel_turn(&ctx, &created.key).await.unwrap();
    let bal = driver.native_action(&ctx, &created.key, "account_balance", json!({})).await.unwrap();
    assert_eq!(bal["value"][0]["balance"], "12.50");
    let pricing = driver.native_action(&ctx, &created.key, "estimate_token_pricing", json!({
        "modelId": "deepseek-account:deepseek-flash", "promptTokens": 1_000_000, "outputTokens": 1_000_000,
        "currency": "CNY", "timestampMs": 1_787_190_000_000_i64
    })).await.unwrap();
    assert_eq!(pricing["modelCanonicalId"], "deepseek-flash");
    assert!(pricing["cost"].as_f64().unwrap() > 0.0);

    let rpcs = seen_rpcs.lock().unwrap().clone();
    assert!(rpcs.iter().any(|(ep, a)| ep == "$events/result" && a["clientId"] == "cli-42" && a["eventId"] == "ev-9"));
    assert!(rpcs.iter().any(|(ep, _)| ep == "session/prompt"));
    assert!(rpcs.iter().any(|(ep, _)| ep == "session/cancel"));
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
