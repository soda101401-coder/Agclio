#[tokio::test]
async fn mcp_grant_routes_only_live_native_owner_and_revokes() {
    use super::*;
    use axum::Router;
    use futures_util::{SinkExt, StreamExt};
    use serde_json::json;
    use std::{
        sync::{
            Arc,
            atomic::{AtomicBool, Ordering},
        },
        time::Duration,
    };
    use tokio::net::{TcpListener, TcpStream};
    use tokio_tungstenite::{
        client_async,
        tungstenite::{Message, client::IntoClientRequest},
    };
    let secret = "a".repeat(64);
    let host = HostRequests::new_android(secret.clone(), "owner".into()).unwrap();
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    let app: Router = phone_socket::routes().with_state(host.clone());
    let app = app.merge(host.phone_model_routes(addr));
    let server = tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
    let http = reqwest::Client::builder()
        .no_proxy()
        .timeout(Duration::from_secs(5))
        .build()
        .unwrap();
    let token: http_test::Ticket = http
        .post(format!("http://{addr}/api/local/phone/ticket"))
        .header("x-agclio-host-control", &secret)
        .json(&json!({"profile":"default"}))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    let mut req = format!("ws://{addr}/api/local/phone/ws")
        .into_client_request()
        .unwrap();
    req.headers_mut()
        .insert("x-agclio-phone-ticket", token.ticket.parse().unwrap());
    let (mut ws, _) = client_async(req, TcpStream::connect(addr).await.unwrap())
        .await
        .unwrap();
    ws.send(Message::Text(
        r#"[{"name":"android_screenshot","inputSchema":{"type":"object"}}]"#.into(),
    ))
    .await
    .unwrap();
    tokio::time::timeout(Duration::from_secs(2), host.phone_catalog("default"))
        .await
        .unwrap()
        .unwrap();
    let alive = Arc::new(AtomicBool::new(true));
    let key = SessionKey::validated("default", ProviderId::Acp, "s").unwrap();
    let k = key.clone();
    let live = alive.clone();
    let grant = host
        .phone_grant(
            "default",
            ProviderId::Acp,
            "runtime",
            "generation",
            Arc::new(move |owner| owner == &k && live.load(Ordering::SeqCst)),
        )
        .unwrap();
    let rpc = |method: &str, params: Value, token: &str| {
        http.post(grant.url())
            .header("x-agclio-phone-scope", token)
            .json(&json!({"jsonrpc":"2.0","id":1,"method":method,"params":params}))
    };
    assert_eq!(
        rpc("tools/list", json!({}), "bad")
            .send()
            .await
            .unwrap()
            .status()
            .as_u16(),
        403
    );
    let result = rpc("tools/list", json!({}), grant.token())
        .send()
        .await
        .unwrap()
        .json::<Value>()
        .await
        .unwrap();
    assert_eq!(result["result"]["tools"][0]["name"], "android_screenshot");
    let call = || {
        rpc(
            "tools/call",
            json!({"name":"android_screenshot","arguments":{}}),
            grant.token(),
        )
    };
    assert_eq!(
        call().send().await.unwrap().json::<Value>().await.unwrap()["result"]["isError"],
        true
    );
    assert!(!grant.bind(&SessionKey::validated("other", ProviderId::Acp, "s").unwrap()));
    assert!(grant.bind(&key));
    assert_eq!(
        call().send().await.unwrap().json::<Value>().await.unwrap()["result"]["isError"],
        true
    );
    let turn = grant.begin_turn("turn").unwrap();
    let respond = async {
        let msg = ws.next().await.unwrap().unwrap();
        let request: Value = serde_json::from_str(msg.to_text().unwrap()).unwrap();
        assert_eq!(request["request"]["provider"], "acp");
        assert_eq!(request["request"]["conversationId"], "s");
        assert_eq!(request["request"]["intent"]["generation"], "generation");
        assert_eq!(request["request"]["intent"]["turnId"], "turn");
        let header = br#"{"id":1,"content":[{"type":"text","text":"ok"}]}"#;
        let mut bytes = (header.len() as u32).to_be_bytes().to_vec();
        bytes.extend_from_slice(header);
        bytes.push(0);
        ws.send(Message::Binary(bytes.into())).await.unwrap();
    };
    let (response, ()) = tokio::join!(call().send(), respond);
    let body = response.unwrap().json::<Value>().await.unwrap();
    assert_eq!(body["result"]["content"][0]["type"], "image");
    assert_eq!(body["result"]["content"][0]["data"], "AA==");
    assert_eq!(
        call().send().await.unwrap().json::<Value>().await.unwrap()["result"]["isError"],
        true
    );
    drop(turn);
    assert_eq!(
        call().send().await.unwrap().json::<Value>().await.unwrap()["result"]["isError"],
        true
    );
    // The existing direct native Codex request uses the same socket and preserves its numeric generation.
    let native=host.phone_call(HostRequest{provider:ProviderId::Codex,profile:"default".into(),runtime_id:Some("runtime".into()),conversation_id:Some("codex-thread".into()),kind:"androidPhone".into(),intent:json!({"generation":42,"turnId":"codex-turn","tool":"android_screenshot","args":{}})});
    let native_receipt = async {
        let msg = ws.next().await.unwrap().unwrap();
        let request: Value = serde_json::from_str(msg.to_text().unwrap()).unwrap();
        assert_eq!(request["request"]["provider"], "codex");
        assert_eq!(request["request"]["intent"]["generation"], 42);
        ws.send(Message::Text(
            json!({"id":request["id"],"content":[{"type":"text","text":"native"}]})
                .to_string()
                .into(),
        ))
        .await
        .unwrap();
    };
    let (native_result, ()) = tokio::join!(native, native_receipt);
    assert_eq!(native_result.unwrap()["content"][0]["text"], "native");
    let _turn = grant.begin_turn("next").unwrap();
    let cancel = async {
        let msg = ws.next().await.unwrap().unwrap();
        let request: Value = serde_json::from_str(msg.to_text().unwrap()).unwrap();
        assert_eq!(request["request"]["intent"]["turnId"], "next");
        grant.revoke_turn();
        loop {
            match ws.next().await {
                None | Some(Err(_)) | Some(Ok(Message::Close(_))) => break,
                _ => continue,
            }
        }
    };
    let (response, ()) = tokio::join!(call().send(), cancel);
    assert_eq!(
        response.unwrap().json::<Value>().await.unwrap()["result"]["isError"],
        true
    );
    grant.revoke();
    assert_eq!(
        rpc("tools/list", json!({}), grant.token())
            .send()
            .await
            .unwrap()
            .status()
            .as_u16(),
        403
    );
    let extra = host
        .phone_grant(
            "default",
            ProviderId::Acp,
            "runtime",
            "generation",
            Arc::new(|_| true),
        )
        .unwrap();
    assert!(extra.bind(&key));
    let stale_url = extra.url().to_owned();
    let stale_token = extra.token().to_owned();
    let stale_lease = extra.begin_turn("stale").unwrap();
    drop(extra); // retaining an old native turn lease must not retain the grant authority
    assert_eq!(
        http.post(stale_url)
            .header("x-agclio-phone-scope", stale_token)
            .json(&json!({"jsonrpc":"2.0","id":3,"method":"tools/list"}))
            .send()
            .await
            .unwrap()
            .status()
            .as_u16(),
        403
    );
    drop(stale_lease);
    server.abort();
}
mod http_test {
    #[derive(serde::Deserialize)]
    pub struct Ticket {
        pub ticket: String,
    }
}


#[tokio::test]
async fn native_acp_discovery_entries_request_eager_loading_before_hosts_connect() {
    use super::*;
    use axum::Router;
    use serde_json::json;
    use std::{sync::Arc, time::Duration};
    use tokio::net::TcpListener;

    let host = HostRequests::new_android("a".repeat(64), "owner".into()).unwrap();
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let app: Router = host.phone_model_routes(listener.local_addr().unwrap());
    let server = tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
    let http = reqwest::Client::builder().no_proxy().timeout(Duration::from_secs(5)).build().unwrap();
    // ACP may list tools during session/new, before the native session and
    // Android host links have been bound. Its cached catalog must retain the
    // small discovery schema, not promise that either OS capability is ready.
    let grant = host.device_grant("default", ProviderId::Acp, "runtime", "execution",
        Arc::new(|_| true)).unwrap();
    let rpc = |method, params: Value, id| http.post(grant.url())
        .header("x-agclio-phone-scope", grant.token())
        .json(&json!({"jsonrpc":"2.0","id":id,"method":method,"params":params}));
    let cold: Value = rpc("tools/list", json!({}), 1).send().await.unwrap().json().await.unwrap();
    assert_eq!(cold["result"]["tools"].as_array().unwrap().len(), 2);
    for (index, name) in ["agclio_phone", "agclio_browser_discover"].into_iter().enumerate() {
        assert_eq!(cold["result"]["tools"][index]["name"], name);
        assert_eq!(cold["result"]["tools"][index]["_meta"]["antigravity/alwaysLoad"], true);
    }
    let call = json!({"name":"agclio_phone","arguments":{"action":"discover"}});
    // A metadata hint must not grant authority or manufacture a live tool.
    let before: Value = rpc("tools/call", call.clone(), 2).send().await.unwrap().json().await.unwrap();
    assert_eq!(before["result"]["isError"], true);
    let key = SessionKey::validated("default", ProviderId::Acp, "session").unwrap();
    assert!(grant.bind(&key));
    let _turn = grant.begin_turn("turn").unwrap();
    let after: Value = rpc("tools/call", call, 3).send().await.unwrap().json().await.unwrap();
    assert_eq!(after["result"]["isError"], true);
    assert!(after["result"]["content"][0]["text"].as_str().unwrap().contains("not ready"));
    server.abort();
}

#[tokio::test]
async fn native_device_grant_routes_browser_without_phone_and_keeps_scopes_separate() {
    use super::*;
    use axum::Router;
    use futures_util::{SinkExt, StreamExt};
    use serde_json::json;
    use std::{sync::Arc, time::Duration};
    use tokio::net::{TcpListener, TcpStream};
    use tokio_tungstenite::{client_async, tungstenite::{Message, client::IntoClientRequest}};

    let secret = "b".repeat(64);
    let host = HostRequests::new_android(secret.clone(), "owner".into()).unwrap();
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    let app: Router = phone_socket::routes().with_state(host.clone());
    let app = app.merge(host.phone_model_routes(addr));
    let server = tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
    let http = reqwest::Client::builder().no_proxy().timeout(Duration::from_secs(5)).build().unwrap();
    // A native session may cache this list before either Android host connects.
    // Both discover entries, but no invented live tool schema, must be available.
    let cold_key = SessionKey::validated("default", ProviderId::Dsh, "cold").unwrap();
    let cold = host.device_grant("default", ProviderId::Dsh, "runtime", "generation",
        Arc::new(|_| true)).unwrap();
    assert!(cold.bind(&cold_key));
    let _turn = cold.begin_turn("cold-turn").unwrap();
    let cold_rpc = |method, params: Value, id| http.post(cold.url()).header("x-agclio-phone-scope", cold.token())
        .json(&json!({"jsonrpc":"2.0","id":id,"method":method,"params":params}));
    let cold_list:Value = cold_rpc("tools/list", json!({}), 1).send().await.unwrap().json().await.unwrap();
    let cold_names:Vec<_> = cold_list["result"]["tools"].as_array().unwrap().iter()
        .map(|v|v["name"].as_str().unwrap()).collect();
    assert_eq!(cold_names, vec!["agclio_phone", "agclio_browser_discover"]);
    let cold_initial:Value = cold_rpc("initialize",json!({}),2).send().await.unwrap().json().await.unwrap();
    let cold_instructions = cold_initial["result"]["instructions"].as_str().unwrap();
    assert!(cold_instructions.contains("agclio_phone"));
    assert!(cold_instructions.contains("agclio_browser_discover"));
    let before:Value = cold_rpc("tools/call",json!({"name":"agclio_browser_discover","arguments":{"action":"discover"}}),3)
        .send().await.unwrap().json().await.unwrap();
    assert_eq!(before["result"]["isError"],true);
    assert!(before["result"]["content"][0]["text"].as_str().unwrap().contains("browser connection is not ready"));
    let token: http_test::Ticket = http.post(format!("http://{addr}/api/local/browser/ticket"))
        .header("x-agclio-host-control", &secret).json(&json!({"profile":"default"}))
        .send().await.unwrap().json().await.unwrap();
    let mut req = format!("ws://{addr}/api/local/browser/ws").into_client_request().unwrap();
    req.headers_mut().insert("x-agclio-browser-ticket", token.ticket.parse().unwrap());
    req.headers_mut().insert("x-agclio-browser-cancel-receipt", "1".parse().unwrap());
    let (mut ws, _) = client_async(req, TcpStream::connect(addr).await.unwrap()).await.unwrap();
    ws.send(Message::Text(r#"[{"name":"web_preview_status","inputSchema":{"type":"object"}},{"name":"shared_collision","inputSchema":{"type":"object"}}]"#.into())).await.unwrap();
    tokio::time::timeout(Duration::from_secs(2), async {
        while host.device_catalog_now(DeviceCapability::Browser, "default").is_none() {
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
    }).await.unwrap();
    assert!(host.phone_catalog_now("default").is_none());
    let after:Value = cold_rpc("tools/call",json!({"name":"agclio_browser_discover","arguments":{"action":"discover","tool":"web_preview_status"}}),4)
        .send().await.unwrap().json().await.unwrap();
    assert_eq!(after["result"]["isError"],false);
    let details:Value = serde_json::from_str(after["result"]["content"][0]["text"].as_str().unwrap()).unwrap();
    assert_eq!(details["tools"][0]["name"],"web_preview_status");


    // Cover both native adapters with the same authenticated owner-bound grant, not the phone gate.
    for (provider, provider_name) in [(ProviderId::Acp, "acp"), (ProviderId::Dsh, "dsh")] {
        let key = SessionKey::validated("default", provider, "browser-session").unwrap();
        let owner = key.clone();
        let grant = host.device_grant("default", provider, "runtime", "generation",
            Arc::new(move |candidate| candidate == &owner)).unwrap();
        let rpc = |name: &str, params: Value, id: u64| {
            http.post(grant.url()).header("x-agclio-phone-scope", grant.token())
                .json(&json!({"jsonrpc":"2.0","id":id,"method":name,"params":params}))
        };
        let tools = rpc("tools/list", json!({}), 1).send().await.unwrap().json::<Value>().await.unwrap();
        assert_eq!(tools["result"]["tools"][0]["name"], "agclio_phone");
        assert_eq!(tools["result"]["tools"][1]["name"], "web_preview_status");
        let initial = rpc("initialize", json!({}), 2).send().await.unwrap().json::<Value>().await.unwrap();
        let instructions = initial["result"]["instructions"].as_str().unwrap();
        assert!(instructions.contains("Browser"));
        assert!(!instructions.contains("android_get_ui_tree"));
        let call = |id| rpc("tools/call", json!({"name":"web_preview_status","arguments":{}}), id);
        assert_eq!(call(3).send().await.unwrap().json::<Value>().await.unwrap()["result"]["isError"], true);
        assert!(!grant.bind(&SessionKey::validated("other", provider, "browser-session").unwrap()));
        assert!(grant.bind(&key));
        assert_eq!(call(4).send().await.unwrap().json::<Value>().await.unwrap()["result"]["isError"], true);
        let lease = grant.begin_turn("browser-turn").unwrap();
        let respond = async {
            let msg = ws.next().await.unwrap().unwrap();
            let request: Value = serde_json::from_str(msg.to_text().unwrap()).unwrap();
            assert_eq!(request["request"]["kind"], "androidBrowser");
            assert_eq!(request["request"]["provider"], provider_name);
            assert_eq!(request["request"]["runtimeId"], "runtime");
            assert_eq!(request["request"]["profile"], "default");
            assert_eq!(request["request"]["conversationId"], "browser-session");
            assert_eq!(request["request"]["intent"]["generation"], "generation");
            assert_eq!(request["request"]["intent"]["turnId"], "browser-turn");
            ws.send(Message::Text(json!({"id":request["id"],"content":[{"type":"text","text":"browser receipt"}]}).to_string().into())).await.unwrap();
        };
        let discovery_call = rpc("tools/call", json!({"name":"agclio_browser_discover","arguments":{"action":"call","tool":"web_preview_status","args":{}}}), 5);
        let (response, ()) = tokio::join!(discovery_call.send(), respond);
        assert_eq!(response.unwrap().json::<Value>().await.unwrap()["result"]["content"][0]["text"], "browser receipt");
        assert_eq!(call(5).send().await.unwrap().json::<Value>().await.unwrap()["result"]["isError"], true);
        let phone = rpc("tools/call", json!({"name":"android_screenshot","arguments":{}}), 6)
            .send().await.unwrap().json::<Value>().await.unwrap();
        assert_eq!(phone["result"]["isError"], true);
        let cancel = async {
            let msg = ws.next().await.unwrap().unwrap();
            let request: Value = serde_json::from_str(msg.to_text().unwrap()).unwrap();
            grant.revoke_turn();
            let frame = ws.next().await.unwrap().unwrap();
            let frame: Value = serde_json::from_str(frame.to_text().unwrap()).unwrap();
            assert_eq!(frame["cancel"], request["id"]);
            ws.send(Message::Text(json!({"id":request["id"],"isError":true,"content":[{"type":"text","text":"cancelled"}]}).to_string().into())).await.unwrap();
        };
        let (response, ()) = tokio::join!(call(9).send(), cancel);
        assert_eq!(response.unwrap().json::<Value>().await.unwrap()["result"]["isError"], true);
        drop(lease);
        assert_eq!(call(7).send().await.unwrap().json::<Value>().await.unwrap()["result"]["isError"], true);
        grant.revoke();
        assert_eq!(rpc("tools/list", json!({}), 8).send().await.unwrap().status().as_u16(), 403);
    }

    let key = SessionKey::validated("default", ProviderId::Acp, "phone-only").unwrap();
    let phone = host.phone_grant("default", ProviderId::Acp, "runtime", "generation", Arc::new(|_| true)).unwrap();
    assert!(phone.bind(&key));
    let _turn = phone.begin_turn("turn").unwrap();
    let list: Value = http.post(phone.url()).header("x-agclio-phone-scope", phone.token())
        .json(&json!({"jsonrpc":"2.0","id":1,"method":"tools/list"})).send().await.unwrap().json().await.unwrap();
    assert_eq!(list["result"]["tools"][0]["name"], "agclio_phone");
    assert_eq!(list["result"]["tools"].as_array().unwrap().len(), 1);
    let before: Value = http.post(phone.url()).header("x-agclio-phone-scope", phone.token())
        .json(&json!({"jsonrpc":"2.0","id":10,"method":"tools/call","params":{"name":"agclio_phone","arguments":{"action":"discover"}}}))
        .send().await.unwrap().json().await.unwrap();
    assert_eq!(before["result"]["isError"], true);
    let call: Value = http.post(phone.url()).header("x-agclio-phone-scope", phone.token())
        .json(&json!({"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"web_preview_status","arguments":{}}}))
        .send().await.unwrap().json().await.unwrap();
    assert_eq!(call["result"]["isError"], true);

    // With both links ready, the same scoped native mount keeps the previously working phone
    // operations; a cross-catalog name collision is not silently routed to either host.
    let token: http_test::Ticket = http.post(format!("http://{addr}/api/local/phone/ticket"))
        .header("x-agclio-host-control", &secret).json(&json!({"profile":"default"}))
        .send().await.unwrap().json().await.unwrap();
    let mut req = format!("ws://{addr}/api/local/phone/ws").into_client_request().unwrap();
    req.headers_mut().insert("x-agclio-phone-ticket", token.ticket.parse().unwrap());
    let (mut phone_ws, _) = client_async(req, TcpStream::connect(addr).await.unwrap()).await.unwrap();
    phone_ws.send(Message::Text(r#"[{"name":"android_screenshot","inputSchema":{"type":"object"}},{"name":"android_drag","inputSchema":{"type":"object","properties":{"phase":{"enum":["down","move","up","cancel"]}}}},{"name":"shared_collision","inputSchema":{"type":"object"}}]"#.into())).await.unwrap();
    tokio::time::timeout(Duration::from_secs(2), host.phone_catalog("default")).await.unwrap().unwrap();
    let late: Value = http.post(phone.url()).header("x-agclio-phone-scope", phone.token())
        .json(&json!({"jsonrpc":"2.0","id":11,"method":"tools/call","params":{"name":"agclio_phone","arguments":{"action":"discover","tool":"android_screenshot"}}}))
        .send().await.unwrap().json().await.unwrap();
    assert_eq!(late["result"]["isError"], false);
    assert!(late["result"]["content"][0]["text"].as_str().unwrap().contains("android_screenshot"));
    let key = SessionKey::validated("default", ProviderId::Dsh, "mixed").unwrap();
    let mixed = host.device_grant("default", ProviderId::Dsh, "runtime", "generation", Arc::new(|_| true)).unwrap();
    assert!(mixed.bind(&key));
    let _lease = mixed.begin_turn("mixed-turn").unwrap();
    let rpc = |method, params: Value, id| http.post(mixed.url()).header("x-agclio-phone-scope", mixed.token())
        .json(&json!({"jsonrpc":"2.0","id":id,"method":method,"params":params}));
    let list: Value = rpc("tools/list", json!({}), 1).send().await.unwrap().json().await.unwrap();
    let names: Vec<_> = list["result"]["tools"].as_array().unwrap().iter().map(|v|v["name"].as_str().unwrap()).collect();
    assert_eq!(names, vec!["android_screenshot", "android_drag", "agclio_phone", "web_preview_status", "agclio_browser_discover"]);
    for tool in list["result"]["tools"].as_array().unwrap() {
        let discovery = matches!(tool["name"].as_str(), Some("agclio_phone" | "agclio_browser_discover"));
        assert_eq!(tool["_meta"]["antigravity/alwaysLoad"].as_bool(), discovery.then_some(true),
            "only the small app-owned discovery entries should request eager loading");
    }
    let ambiguous: Value = rpc("tools/call", json!({"name":"shared_collision","arguments":{}}), 2)
        .send().await.unwrap().json().await.unwrap();
    assert_eq!(ambiguous["result"]["isError"], true);
    let respond = async {
        let request: Value = serde_json::from_str(phone_ws.next().await.unwrap().unwrap().to_text().unwrap()).unwrap();
        assert_eq!(request["request"]["kind"], "androidPhone");
        assert_eq!(request["request"]["intent"]["turnId"], "mixed-turn");
        phone_ws.send(Message::Text(json!({"id":request["id"],"content":[{"type":"text","text":"phone receipt"}]}).to_string().into())).await.unwrap();
    };
    let (phone_receipt, ()) = tokio::join!(rpc("tools/call", json!({"name":"agclio_phone","arguments":{"action":"call","tool":"android_screenshot","args":{}}}), 3).send(), respond);
    assert_eq!(phone_receipt.unwrap().json::<Value>().await.unwrap()["result"]["content"][0]["text"], "phone receipt");

    let discover: Value = rpc("tools/call", json!({"name":"agclio_phone","arguments":{"action":"discover","tool":"android_drag"}}), 4)
        .send().await.unwrap().json().await.unwrap();
    let description: Value = serde_json::from_str(discover["result"]["content"][0]["text"].as_str().unwrap()).unwrap();
    assert_eq!(description["tools"][0]["inputSchema"]["properties"]["phase"]["enum"], json!(["down","move","up","cancel"]));
    for (index, phase) in ["down", "move", "up", "cancel"].into_iter().enumerate() {
        let args = if phase == "down" { json!({"phase":phase,"x":40,"y":80,"frame_id":"f1","image_coordinates":true}) }
            else if phase == "cancel" { json!({"phase":phase,"gesture_id":7}) }
            else { json!({"phase":phase,"gesture_id":7,"x":60,"y":90}) };
        let respond = async {
            let request: Value = serde_json::from_str(phone_ws.next().await.unwrap().unwrap().to_text().unwrap()).unwrap();
            assert_eq!(request["request"]["conversationId"], "mixed");
            assert_eq!(request["request"]["intent"]["turnId"], "mixed-turn");
            assert_eq!(request["request"]["intent"]["tool"], "android_drag");
            assert_eq!(request["request"]["intent"]["args"], args);
            phone_ws.send(Message::Text(json!({"id":request["id"],"content":[{"type":"text","text":"drag receipt"}]}).to_string().into())).await.unwrap();
        };
        let scoped = rpc("tools/call", json!({"name":"agclio_phone","arguments":{"action":"call","tool":"android_drag","args":args}}), 5 + index);
        let (receipt, ()) = tokio::join!(scoped.send(), respond);
        assert_eq!(receipt.unwrap().json::<Value>().await.unwrap()["result"]["content"][0]["text"], "drag receipt");
    }
    server.abort();
}

#[tokio::test]
async fn browser_work_lease_tracks_actual_terminal_or_disconnect() {
    use super::*;
    use axum::Router;
    use futures_util::{SinkExt, StreamExt};
    use serde_json::json;
    use std::time::Duration;
    use tokio::net::{TcpListener, TcpStream};
    use tokio_tungstenite::{client_async, tungstenite::{Message, client::IntoClientRequest}};

    for receipts in [true, false] {
        let secret = "c".repeat(64);
        let host = HostRequests::new_android(secret.clone(), "owner".into()).unwrap();
        let ledger = host.work_admission();
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let app: Router = phone_socket::routes().with_state(host.clone());
        let server = tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
        let token: Value = reqwest::Client::builder().no_proxy().build().unwrap()
            .post(format!("http://{addr}/api/local/browser/ticket"))
            .header("x-agclio-host-control", &secret).json(&json!({"profile":"default"}))
            .send().await.unwrap().json().await.unwrap();
        let mut req = format!("ws://{addr}/api/local/browser/ws").into_client_request().unwrap();
        req.headers_mut().insert("x-agclio-browser-ticket", token["ticket"].as_str().unwrap().parse().unwrap());
        if receipts { req.headers_mut().insert("x-agclio-browser-cancel-receipt", "1".parse().unwrap()); }
        let (mut ws, _) = client_async(req, TcpStream::connect(addr).await.unwrap()).await.unwrap();
        ws.send(Message::Text(r#"[{"name":"browser_click","inputSchema":{"type":"object"}}]"#.into())).await.unwrap();
        tokio::time::timeout(Duration::from_secs(2), async {
            while host.device_catalog_now(DeviceCapability::Browser, "default").is_none() {
                tokio::task::yield_now().await;
            }
        }).await.unwrap();
        assert_eq!(ledger.active_count(), 0);

        let call = |room: &'static str| {
            let host = host.clone();
            tokio::spawn(async move { host.device_call(DeviceCapability::Browser, HostRequest {
                provider: ProviderId::Codex, profile:"default".into(), runtime_id:Some("rt".into()),
                conversation_id:Some(room.into()), kind:"androidBrowser".into(),
                intent:json!({"generation":"1","turnId":"turn","tool":"browser_click","args":{}}),
            }).await })
        };
        let a = call("room-a");
        let read = |msg: Message| serde_json::from_str::<Value>(msg.to_text().unwrap()).unwrap();
        let first = read(ws.next().await.unwrap().unwrap());
        let b = call("room-b");
        let second = read(ws.next().await.unwrap().unwrap());
        assert_eq!(ledger.active_count(), 2);
        a.abort();
        let _ = a.await;
        assert_eq!(read(ws.next().await.unwrap().unwrap())["cancel"], first["id"]);
        assert_eq!(ledger.active_count(), 2, "cancel is not actual terminal receipt");
        assert!(!ledger.close_if_idle(||true));
        ws.send(Message::Text(json!({"id":second["id"],"content":[{"type":"text","text":"other owner"}]}).to_string().into())).await.unwrap();
        assert_eq!(b.await.unwrap().unwrap()["content"][0]["text"], "other owner");
        if receipts {
            assert_eq!(ledger.active_count(), 1);
            ws.send(Message::Text(json!({"id":first["id"],"isError":true,"content":[{"type":"text","text":"cancel complete"}]}).to_string().into())).await.unwrap();
            tokio::time::timeout(Duration::from_secs(2), async { while ledger.is_active(){ tokio::task::yield_now().await; } }).await.unwrap();
            assert!(host.device_catalog_now(DeviceCapability::Browser,"default").is_some());
            let c = call("room-c");
            let _ = ws.next().await.unwrap().unwrap();
            assert_eq!(ledger.active_count(),1);
            ws.close(None).await.unwrap();
            assert!(c.await.unwrap().is_none());
        } else {
            // Legacy Android sends no terminal receipt. This link is retired only
            // after the last unrelated issued command returns.
            let _ = tokio::time::timeout(Duration::from_secs(2), ws.next()).await.unwrap();
        }
        tokio::time::timeout(Duration::from_secs(2), async { while ledger.is_active(){ tokio::task::yield_now().await; } }).await.unwrap();
        assert!(ledger.close_if_idle(||true));
        server.abort();
    }
}
