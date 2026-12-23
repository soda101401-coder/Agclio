use super::*;
use axum::body::to_bytes;
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt},
    net::{TcpListener, TcpStream},
};

async fn response_json(resp: Response) -> (StatusCode, Value) {
    let status = resp.status();
    let bytes = to_bytes(resp.into_body(), 1024 * 1024).await.unwrap();
    let value = if bytes.is_empty() {
        Value::Null
    } else {
        serde_json::from_slice(&bytes).unwrap()
    };
    (status, value)
}

fn auth_headers(session_id: &str, token: &str) -> HeaderMap {
    let mut headers = HeaderMap::new();
    headers.insert(TEAM_SESSION_HEADER, session_id.parse().unwrap());
    headers.insert(TEAM_TOKEN_HEADER, token.parse().unwrap());
    headers
}

async fn register_session(
    state: &TeamMcpState,
    session_id: &str,
    token: &str,
    depth: u32,
    allow_spawn: bool,
) {
    let resp = manage_tokens(
        State(state.clone()),
        Json(TokenRequest {
            action: "register".to_owned(),
            session_id: session_id.to_owned(),
            token: Some(token.to_owned()),
            depth,
            allow_spawn,
        }),
    )
    .await;
    let (status, body) = response_json(resp).await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(body["ok"], true);
    assert_eq!(body["success"], true);
    assert_eq!(body["session_id"], session_id);
}

async fn read_ws_text_frame(stream: &mut TcpStream) -> String {
    let mut head = [0u8; 2];
    stream.read_exact(&mut head).await.unwrap();
    let len_code = head[1] & 0x7f;
    let payload_len = match len_code {
        0..=125 => len_code as usize,
        126 => {
            let mut ext = [0u8; 2];
            stream.read_exact(&mut ext).await.unwrap();
            u16::from_be_bytes(ext) as usize
        }
        _ => {
            let mut ext = [0u8; 8];
            stream.read_exact(&mut ext).await.unwrap();
            u64::from_be_bytes(ext) as usize
        }
    };
    let mut payload = vec![0u8; payload_len];
    stream.read_exact(&mut payload).await.unwrap();
    String::from_utf8(payload).unwrap()
}

#[tokio::test]
async fn token_auth_enforces_constant_time_and_revocation() {
    assert!(constant_time_eq(b"secret-token", b"secret-token"));
    assert!(!constant_time_eq(b"secret-token", b"secret-tokeN"));
    assert!(!constant_time_eq(b"secret", b"secret-token"));

    let state = TeamMcpState::new(ws_hub::WsHub::new());
    register_session(&state, "sess-1", "tok-abc-123", 0, true).await;

    // Missing headers -> HTTP 401 + -32001
    let (status, body) = response_json(
        team_mcp(
            State(state.clone()),
            HeaderMap::new(),
            Json(json!({ "jsonrpc": "2.0", "id": 1, "method": "ping" })),
        )
        .await,
    )
    .await;
    assert_eq!(status, StatusCode::UNAUTHORIZED);
    assert_eq!(body["error"]["code"], -32001);

    // Browser Origin header -> HTTP 403 + -32001
    let mut origin_headers = auth_headers("sess-1", "tok-abc-123");
    origin_headers.insert(axum::http::header::ORIGIN, "https://evil.example".parse().unwrap());
    let (origin_status, origin_body) = response_json(
        team_mcp(
            State(state.clone()),
            origin_headers,
            Json(json!({ "jsonrpc": "2.0", "id": 99, "method": "ping" })),
        )
        .await,
    )
    .await;
    assert_eq!(origin_status, StatusCode::FORBIDDEN);
    assert_eq!(origin_body["error"]["code"], -32001);

    // DNS-rebinding non-loopback Host header -> HTTP 403 + -32001
    let mut bad_host_headers = auth_headers("sess-1", "tok-abc-123");
    bad_host_headers.insert(axum::http::header::HOST, "evil.example:8080".parse().unwrap());
    let (host_status, host_body) = response_json(
        team_mcp(
            State(state.clone()),
            bad_host_headers,
            Json(json!({ "jsonrpc": "2.0", "id": 100, "method": "ping" })),
        )
        .await,
    )
    .await;
    assert_eq!(host_status, StatusCode::FORBIDDEN);
    assert_eq!(host_body["error"]["code"], -32001);

    // Wrong token -> -32001
    let (_, body) = response_json(
        team_mcp(
            State(state.clone()),
            auth_headers("sess-1", "tok-wrong"),
            Json(json!({ "jsonrpc": "2.0", "id": 2, "method": "ping" })),
        )
        .await,
    )
    .await;
    assert_eq!(body["error"]["code"], -32001);

    // Valid token -> OK
    let (_, body) = response_json(
        team_mcp(
            State(state.clone()),
            auth_headers("sess-1", "tok-abc-123"),
            Json(json!({ "jsonrpc": "2.0", "id": 3, "method": "ping" })),
        )
        .await,
    )
    .await;
    assert_eq!(body["result"], json!({ "resultType": "complete" }));

    // Revoke token -> subsequent call rejected with -32001
    let (revoke_status, revoke_body) = response_json(
        manage_tokens(
            State(state.clone()),
            Json(TokenRequest {
                action: "revoke".to_owned(),
                session_id: "sess-1".to_owned(),
                token: None,
                depth: 0,
                allow_spawn: true,
            }),
        )
        .await,
    )
    .await;
    assert_eq!(revoke_status, StatusCode::OK);
    assert_eq!(revoke_body["ok"], true);

    let (_, body) = response_json(
        team_mcp(
            State(state.clone()),
            auth_headers("sess-1", "tok-abc-123"),
            Json(json!({ "jsonrpc": "2.0", "id": 4, "method": "ping" })),
        )
        .await,
    )
    .await;
    assert_eq!(body["error"]["code"], -32001);

    // Invalid token management request -> 400
    let (bad_status, bad_body) = response_json(
        manage_tokens(
            State(state.clone()),
            Json(TokenRequest {
                action: "register".to_owned(),
                session_id: "sess-2".to_owned(),
                token: None,
                depth: 0,
                allow_spawn: true,
            }),
        )
        .await,
    )
    .await;
    assert_eq!(bad_status, StatusCode::BAD_REQUEST);
    assert_eq!(bad_body["ok"], false);
}

#[tokio::test]
async fn allow_spawn_false_hides_and_blocks_create_child_agent() {
    let state = TeamMcpState::new(ws_hub::WsHub::new());
    register_session(&state, "child-1", "tok-child", 1, false).await;
    let headers = auth_headers("child-1", "tok-child");

    let (_, init_body) = response_json(
        team_mcp(
            State(state.clone()),
            headers.clone(),
            Json(json!({ "jsonrpc": "2.0", "id": 1, "method": "initialize" })),
        )
        .await,
    )
    .await;
    assert_eq!(init_body["result"]["protocolVersion"], "2025-03-26");
    assert_eq!(init_body["result"]["serverInfo"]["name"], "agclio-team");
    assert!(init_body["result"]["instructions"]
        .as_str()
        .unwrap()
        .contains("disabled"));

    let (_, init_2026) = response_json(
        team_mcp(
            State(state.clone()),
            headers.clone(),
            Json(json!({
                "jsonrpc": "2.0",
                "id": 11,
                "method": "initialize",
                "params": { "protocolVersion": "2026-07-28" }
            })),
        )
        .await,
    )
    .await;
    assert_eq!(init_2026["result"]["protocolVersion"], "2025-11-25");

    let (_, discover_2026) = response_json(
        team_mcp(
            State(state.clone()),
            headers.clone(),
            Json(json!({
                "jsonrpc": "2.0",
                "id": 12,
                "method": "server/discover",
                "params": { "_meta": { "io.modelcontextprotocol/protocolVersion": "2026-07-28" } }
            })),
        )
        .await,
    )
    .await;
    assert_eq!(discover_2026["result"]["protocolVersion"], "2026-07-28");
    assert_eq!(discover_2026["result"]["cacheScope"], "private");

    let (_, bad_ver) = response_json(
        team_mcp(
            State(state.clone()),
            headers.clone(),
            Json(json!({
                "jsonrpc": "2.0",
                "id": 13,
                "method": "server/discover",
                "params": { "_meta": { "io.modelcontextprotocol/protocolVersion": "2099-01-01" } }
            })),
        )
        .await,
    )
    .await;
    assert_eq!(bad_ver["error"]["code"], -32022);

    let (_, list_body) = response_json(
        team_mcp(
            State(state.clone()),
            headers.clone(),
            Json(json!({ "jsonrpc": "2.0", "id": 2, "method": "tools/list" })),
        )
        .await,
    )
    .await;
    let names: Vec<&str> = list_body["result"]["tools"]
        .as_array()
        .unwrap()
        .iter()
        .filter_map(|t| t["name"].as_str())
        .collect();
    assert_eq!(
        names,
        vec!["list_profiles", "send_to_agent", "get_agent_status", "cancel_agent"]
    );

    let (_, call_body) = response_json(
        team_mcp(
            State(state.clone()),
            headers,
            Json(json!({
                "jsonrpc": "2.0",
                "id": 3,
                "method": "tools/call",
                "params": {
                    "name": "create_child_agent",
                    "arguments": { "profile_id": "coder", "task": "hello" }
                }
            })),
        )
        .await,
    )
    .await;
    assert_eq!(call_body["result"]["isError"], true);
}

#[tokio::test]
async fn standard_mcp_methods_notifications_and_errors() {
    let state = TeamMcpState::new(ws_hub::WsHub::new());
    register_session(&state, "root-1", "tok-root", 0, true).await;
    let headers = auth_headers("root-1", "tok-root");

    // Notification -> 202 Accepted
    let resp = team_mcp(
        State(state.clone()),
        HeaderMap::new(),
        Json(json!({ "jsonrpc": "2.0", "method": "notifications/initialized" })),
    )
    .await;
    assert_eq!(resp.status(), StatusCode::ACCEPTED);

    // Missing id -> 202 Accepted
    let resp = team_mcp(
        State(state.clone()),
        headers.clone(),
        Json(json!({ "jsonrpc": "2.0", "method": "ping" })),
    )
    .await;
    assert_eq!(resp.status(), StatusCode::ACCEPTED);

    // initialize
    let (_, init_body) = response_json(
        team_mcp(
            State(state.clone()),
            headers.clone(),
            Json(json!({ "jsonrpc": "2.0", "id": "init-1", "method": "initialize" })),
        )
        .await,
    )
    .await;
    assert_eq!(init_body["id"], "init-1");
    assert_eq!(init_body["result"]["protocolVersion"], "2025-03-26");
    assert_eq!(init_body["result"]["capabilities"], json!({ "tools": {} }));
    assert_eq!(
        init_body["result"]["serverInfo"],
        json!({ "name": "agclio-team", "version": "1.0.0" })
    );
    assert!(init_body["result"]["instructions"]
        .as_str()
        .unwrap()
        .contains("create_child_agent"));

    // tools/list with allow_spawn == true
    let (_, list_body) = response_json(
        team_mcp(
            State(state.clone()),
            headers.clone(),
            Json(json!({ "jsonrpc": "2.0", "id": 2, "method": "tools/list" })),
        )
        .await,
    )
    .await;
    let names: Vec<&str> = list_body["result"]["tools"]
        .as_array()
        .unwrap()
        .iter()
        .filter_map(|t| t["name"].as_str())
        .collect();
    assert_eq!(
        names,
        vec![
            "list_profiles",
            "create_child_agent",
            "send_to_agent",
            "get_agent_status",
            "cancel_agent"
        ]
    );
    let tools = list_body["result"]["tools"].as_array().unwrap();
    let ann = |name: &str| {
        tools
            .iter()
            .find(|t| t["name"] == name)
            .and_then(|t| t.get("annotations"))
            .unwrap()
    };
    assert_eq!(ann("list_profiles")["readOnlyHint"], true);
    assert_eq!(ann("list_profiles")["destructiveHint"], false);
    assert_eq!(ann("list_profiles")["idempotentHint"], true);
    assert_eq!(ann("list_profiles")["openWorldHint"], false);
    assert_eq!(ann("get_agent_status")["readOnlyHint"], true);
    assert_eq!(ann("get_agent_status")["destructiveHint"], false);
    assert_eq!(ann("create_child_agent")["readOnlyHint"], false);
    assert_eq!(ann("create_child_agent")["destructiveHint"], true);
    assert_eq!(ann("send_to_agent")["readOnlyHint"], false);
    assert_eq!(ann("send_to_agent")["destructiveHint"], true);
    assert_eq!(ann("cancel_agent")["readOnlyHint"], false);
    assert_eq!(ann("cancel_agent")["destructiveHint"], true);
    assert_eq!(ann("cancel_agent")["idempotentHint"], true);

    // Unknown tool -> JSON-RPC -32602 (MCP 2026-07-28)
    let (_, unknown_tool) = response_json(
        team_mcp(
            State(state.clone()),
            headers.clone(),
            Json(json!({
                "jsonrpc": "2.0",
                "id": 3,
                "method": "tools/call",
                "params": { "name": "nonexistent_tool", "arguments": {} }
            })),
        )
        .await,
    )
    .await;
    assert_eq!(unknown_tool["error"]["code"], -32602);

    // Unknown method -> HTTP 404 + JSON-RPC -32601 (MCP 2026-07-28)
    let (unknown_status, unknown_method) = response_json(
        team_mcp(
            State(state.clone()),
            headers,
            Json(json!({ "jsonrpc": "2.0", "id": 4, "method": "resources/list" })),
        )
        .await,
    )
    .await;
    assert_eq!(unknown_status, StatusCode::NOT_FOUND);
    assert_eq!(unknown_method["error"]["code"], -32601);
    assert_eq!(unknown_method["error"]["message"], "Method not found");
}

#[tokio::test]
async fn end_to_end_tool_call_broadcasts_and_resolves_concurrently() {
    let ws_hub = ws_hub::WsHub::new();
    let state = TeamMcpState::with_timeout(ws_hub.clone(), Duration::from_secs(5));
    register_session(&state, "root-session", "tok-e2e", 0, true).await;

    // Spin up /ws on an ephemeral loopback port to verify real WsHub broadcast delivery.
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    let ws_app = Router::new()
        .route("/ws", get(ws_hub::serve_ws))
        .with_state(ws_hub.clone());
    let server_task = tokio::spawn(async move {
        let _ = axum::serve(listener, ws_app).await;
    });

    let mut ws_stream = TcpStream::connect(addr).await.unwrap();
    let upgrade_req = format!(
        "GET /ws HTTP/1.1\r\nHost: {addr}\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n"
    );
    ws_stream.write_all(upgrade_req.as_bytes()).await.unwrap();

    let mut head_buf = Vec::new();
    let mut byte = [0u8; 1];
    while !head_buf.ends_with(b"\r\n\r\n") {
        ws_stream.read_exact(&mut byte).await.unwrap();
        head_buf.push(byte[0]);
    }
    assert!(String::from_utf8(head_buf).unwrap().starts_with("HTTP/1.1 101"));

    // Consume initial "connected" frame so subscriber is active before tools/call broadcasts.
    let hello: Value = serde_json::from_str(
        &tokio::time::timeout(Duration::from_secs(3), read_ws_text_frame(&mut ws_stream))
            .await
            .unwrap(),
    )
    .unwrap();
    assert_eq!(hello["type"], "connected");

    // Spawn concurrent tools/call
    let call_state = state.clone();
    let call_task = tokio::spawn(async move {
        team_mcp(
            State(call_state),
            auth_headers("root-session", "tok-e2e"),
            Json(json!({
                "jsonrpc": "2.0",
                "id": 42,
                "method": "tools/call",
                "params": {
                    "name": "send_to_agent",
                    "arguments": { "agent_id": "worker-7", "message": "run tests" }
                }
            })),
        )
        .await
    });

    // Verify WsHub broadcast event
    let broadcast_msg: Value = serde_json::from_str(
        &tokio::time::timeout(Duration::from_secs(3), read_ws_text_frame(&mut ws_stream))
            .await
            .unwrap(),
    )
    .unwrap();
    assert_eq!(broadcast_msg["type"], "team_mcp_request");
    assert_eq!(broadcast_msg["caller_session_id"], "root-session");
    assert_eq!(broadcast_msg["tool"], "send_to_agent");
    assert_eq!(broadcast_msg["arguments"]["agent_id"], "worker-7");
    let request_id = broadcast_msg["request_id"].as_str().unwrap().to_owned();
    assert!(request_id.starts_with("teamreq-"));

    // Verify GET /api/local/team/pending lists the in-flight request
    let (pending_status, pending_body) =
        response_json(list_pending(State(state.clone())).await).await;
    assert_eq!(pending_status, StatusCode::OK);
    assert_eq!(pending_body["ok"], true);
    let pending_list = pending_body["requests"].as_array().unwrap();
    assert_eq!(pending_list.len(), 1);
    assert_eq!(pending_list[0]["request_id"], request_id);
    assert_eq!(pending_list[0]["caller_session_id"], "root-session");
    assert_eq!(pending_list[0]["tool"], "send_to_agent");
    assert!(pending_list[0]["created_at_ms"].as_u64().unwrap() > 0);

    // Resolve via POST /api/local/team/respond
    let (resp_status, resp_body) = response_json(
        respond_pending(
            State(state.clone()),
            Json(RespondRequest {
                request_id: request_id.clone(),
                ok: true,
                text: "Delivered to worker-7".to_owned(),
                structured: Some(json!({ "delivered": true, "agent_id": "worker-7" })),
            }),
        )
        .await,
    )
    .await;
    assert_eq!(resp_status, StatusCode::OK);
    assert_eq!(resp_body["ok"], true);
    assert_eq!(resp_body["success"], true);

    // Duplicate respond returns 404
    let (dup_status, dup_body) = response_json(
        respond_pending(
            State(state.clone()),
            Json(RespondRequest {
                request_id,
                ok: true,
                text: "duplicate".to_owned(),
                structured: None,
            }),
        )
        .await,
    )
    .await;
    assert_eq!(dup_status, StatusCode::NOT_FOUND);
    assert_eq!(dup_body["ok"], false);

    // Verify MCP CallToolResult returned to caller
    let call_resp = call_task.await.unwrap();
    let (call_status, call_body) = response_json(call_resp).await;
    assert_eq!(call_status, StatusCode::OK);
    assert_eq!(call_body["id"], 42);
    assert_eq!(call_body["result"]["isError"], false);
    assert_eq!(
        call_body["result"]["content"][0]["text"],
        "Delivered to worker-7"
    );
    assert_eq!(
        call_body["result"]["structuredContent"],
        json!({ "delivered": true, "agent_id": "worker-7" })
    );

    // Pending map should now be empty
    let (_, after_pending) = response_json(list_pending(State(state)).await).await;
    assert_eq!(after_pending["requests"].as_array().unwrap().len(), 0);

    server_task.abort();
}

#[tokio::test]
async fn tool_call_timeout_cleans_up_pending_entry() {
    let state = TeamMcpState::with_timeout(ws_hub::WsHub::new(), Duration::from_millis(40));
    register_session(&state, "timeout-sess", "tok-timeout", 0, true).await;

    let (status, body) = response_json(
        team_mcp(
            State(state.clone()),
            auth_headers("timeout-sess", "tok-timeout"),
            Json(json!({
                "jsonrpc": "2.0",
                "id": 99,
                "method": "tools/call",
                "params": {
                    "name": "list_profiles",
                    "arguments": {}
                }
            })),
        )
        .await,
    )
    .await;

    assert_eq!(status, StatusCode::OK);
    assert_eq!(body["id"], 99);
    assert_eq!(body["result"]["isError"], true);
    assert!(body["result"]["content"][0]["text"]
        .as_str()
        .unwrap()
        .contains("timed out"));

    // Ensure timed-out entry was removed from pending map
    let (_, pending_body) = response_json(list_pending(State(state)).await).await;
    assert_eq!(pending_body["requests"].as_array().unwrap().len(), 0);
}

#[tokio::test]
async fn native_team_root_admission_requires_exact_owner_and_revokes_on_lease_end() {
    use crate::session_runtime::types::{ProviderId, SessionKey};
    use std::sync::atomic::{AtomicBool, Ordering as AtomicOrdering};

    let current = Arc::new(AtomicBool::new(true));
    let writable = Arc::new(AtomicBool::new(true));
    let state = TeamMcpState::with_timeout(ws_hub::WsHub::new(), Duration::from_millis(50));
    register_session(&state, "native-actor", "fixture-native-credential", 0, true).await;
    let lease = state.claim_native_root("native-actor", "profile-blue", ProviderId::Codex, 42, {
        let current = current.clone();
        let writable = writable.clone();
        Arc::new(move |_, write| {
            current.load(AtomicOrdering::Acquire) &&
                (!write || writable.load(AtomicOrdering::Acquire))
        })
    }).unwrap();
    let root = SessionKey::validated("profile-blue", ProviderId::Codex, "thread-a").unwrap();
    let foreign = SessionKey::validated("profile-red", ProviderId::Codex, "thread-a").unwrap();
    let tool = json!({"jsonrpc":"2.0","id":1,"method":"tools/call","params":{
        "name":"create_child_agent","arguments":{}}});
    let (_, pending) = response_json(team_mcp(State(state.clone()), auth_headers(lease.actor(), lease.token()), Json(tool.clone())).await).await;
    assert_eq!(pending["result"]["isError"], true);
    assert!(state.pending.lock().unwrap().is_empty());
    assert!(!lease.bind(&foreign, 42));
    assert!(!lease.bind(&root, 41));
    assert!(lease.bind(&root, 42));
    assert!(lease.bind(&root, 42));
    let replacement = SessionKey::validated("profile-blue", ProviderId::Codex, "thread-b").unwrap();
    assert!(!lease.bind(&replacement, 42));

    writable.store(false, AtomicOrdering::Release);
    let (_, refused) = response_json(team_mcp(State(state.clone()), auth_headers(lease.actor(), lease.token()), Json(tool)).await).await;
    assert_eq!(refused["result"]["isError"], true);
    assert!(state.pending.lock().unwrap().is_empty());
    current.store(false, AtomicOrdering::Release);
    let headers = auth_headers(lease.actor(), lease.token());
    let (_, stale) = response_json(team_mcp(State(state.clone()), headers.clone(), Json(json!({"jsonrpc":"2.0","id":3,"method":"ping"}))).await).await;
    assert_eq!(stale["error"]["code"], -32001);
    drop(lease);
    assert!(authenticate(&state, &headers).is_none());
}


#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn dropping_native_team_root_during_authorization_does_not_add_a_late_request() {
    use crate::session_runtime::types::{ProviderId, SessionKey};
    use std::sync::Barrier;
    let entered = Arc::new(tokio::sync::Notify::new());
    let release = Arc::new(Barrier::new(2));
    let state = TeamMcpState::with_timeout(ws_hub::WsHub::new(), Duration::from_millis(50));
    register_session(&state, "native-actor", "fixture-native-credential", 0, true).await;
    let lease = state.claim_native_root("native-actor", "profile-blue", ProviderId::Codex, 42, {
        let entered = entered.clone();
        let release = release.clone();
        Arc::new(move |_, write| {
            if write {
                entered.notify_one();
                release.wait();
            }
            true
        })
    }).unwrap();
    let key = SessionKey::validated("profile-blue", ProviderId::Codex, "thread-a").unwrap();
    assert!(lease.bind(&key, 42));
    let headers = auth_headers(lease.actor(), lease.token());
    let req = json!({"jsonrpc":"2.0","id":1,"method":"tools/call","params":{
        "name":"create_child_agent","arguments":{}}});
    let result = tokio::spawn(team_mcp(State(state.clone()), headers, Json(req)));
    tokio::time::timeout(Duration::from_secs(2), entered.notified()).await.unwrap();
    drop(lease);
    release.wait();
    let (_, reply) = response_json(result.await.unwrap()).await;
    assert_eq!(reply["result"]["isError"], true);
    assert!(reply["result"]["content"][0]["text"].as_str().unwrap().contains("retired"));
    assert!(state.pending.lock().unwrap().is_empty());
}

#[tokio::test]
async fn codex_thread_mcp_uses_transient_config_and_publishes_only_owner_identity() {
    use crate::session_runtime::types::{ProviderId, SessionKey};
    let state = TeamMcpState::with_timeout(ws_hub::WsHub::new(), Duration::from_secs(2));
    register_session(&state, "native-actor", "fixture-native-credential", 0, true).await;
    let lease = state.claim_native_root("native-actor", "profile-blue", ProviderId::Codex, 42, Arc::new(|_, _| true)).unwrap();
    let root = SessionKey::validated("profile-blue", ProviderId::Codex, "thread-a").unwrap();
    let listener = "127.0.0.1:9011".parse().unwrap();
    let uri = "http://127.0.0.1:9011/api/mcp/team";
    let source = json!({"cwd":"/project","config":{"model_context_window":64000}});
    assert!(!lease.received_native_handshake());
    let init = json!({"jsonrpc":"2.0","id":9,"method":"initialize","params":{"protocolVersion":"2025-03-26"}});
    let _ = team_mcp(State(state.clone()), auth_headers(lease.actor(), "wrong"), Json(init.clone())).await;
    assert!(!lease.received_native_handshake());
    let (_, confirmed) = response_json(team_mcp(State(state.clone()), auth_headers(lease.actor(), lease.token()), Json(init)).await).await;
    assert_eq!(confirmed["result"]["serverInfo"]["name"], "agclio-team");
    assert!(lease.received_native_handshake());
    let patched = lease.codex_thread_config(&source, listener).unwrap();
    assert_eq!(patched["config"]["model_context_window"], 64000);
    let team = &patched["config"]["mcp_servers.agclio_team"];
    assert_eq!(team["url"], uri);
    assert_eq!(team["http_headers"][TEAM_SESSION_HEADER], lease.actor());
    assert_eq!(team["http_headers"][TEAM_TOKEN_HEADER], lease.token());
    assert!(source["config"].get("mcp_servers.agclio_team").is_none());
    assert!(lease.codex_thread_config(&source, "0.0.0.0:9011".parse().unwrap()).is_none());
    assert!(lease.codex_thread_config(&source, "127.0.0.1:0".parse().unwrap()).is_none());
    assert!(lease.codex_thread_config(&json!({"config":{"mcp_servers.agclio_team":{}}}), listener).is_none());
    assert!(lease.codex_thread_config(&json!({"config":{"mcp_servers":{"agclio_team":{}}}}), listener).is_none());

    assert!(lease.bind(&root, 42));
    let args = json!({"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"list_profiles","arguments":{}}});
    let _dispatch = tokio::spawn(team_mcp(State(state.clone()), auth_headers(lease.actor(), lease.token()), Json(args)));
    let observed = tokio::time::timeout(Duration::from_secs(1), async {
        loop {
            let (_, body) = response_json(list_pending(State(state.clone())).await).await;
            if let Some(entry) = body["requests"].as_array().and_then(|items| items.first()) {
                break entry.clone();
            }
            tokio::task::yield_now().await;
        }
    }).await.unwrap();
    assert_eq!(observed["native_root"]["key"]["conversationId"], "thread-a");
    assert_eq!(observed["native_root"]["key"]["profile"], "profile-blue");
    assert_eq!(observed["native_root"]["generation"], 42);
    assert!(!observed.to_string().contains(lease.token()));
}

#[tokio::test]
async fn notifications_cancelled_unblocks_pending_tool_call() {
    let state = TeamMcpState::with_timeout(ws_hub::WsHub::new(), Duration::from_secs(10));
    register_session(&state, "sess-cancel", "tok-cancel", 0, true).await;

    let call_state = state.clone();
    let call_handle = tokio::spawn(async move {
        team_mcp(
            State(call_state),
            auth_headers("sess-cancel", "tok-cancel"),
            Json(json!({
                "jsonrpc": "2.0",
                "id": "call-cancel-1",
                "method": "tools/call",
                "params": { "name": "list_profiles", "arguments": {} }
            })),
        )
        .await
    });

    // Wait briefly until the pending call is registered
    for _ in 0..50 {
        if !state.pending.lock().unwrap().is_empty() {
            break;
        }
        tokio::time::sleep(Duration::from_millis(10)).await;
    }

    let cancel_resp = team_mcp(
        State(state.clone()),
        auth_headers("sess-cancel", "tok-cancel"),
        Json(json!({
            "jsonrpc": "2.0",
            "method": "notifications/cancelled",
            "params": { "requestId": "call-cancel-1", "reason": "client timeout" }
        })),
    )
    .await;
    assert_eq!(cancel_resp.status(), StatusCode::ACCEPTED);

    let (status, body) = response_json(call_handle.await.unwrap()).await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(body["result"]["isError"], true);
    assert_eq!(body["result"]["structuredContent"]["cancelled"], true);
}

#[tokio::test]
async fn sep_2243_header_mismatch_returns_400_and_minus_32020() {
    let state = TeamMcpState::new(ws_hub::WsHub::new());
    register_session(&state, "sess-hdr", "tok-hdr", 0, true).await;

    let mut bad_method = auth_headers("sess-hdr", "tok-hdr");
    bad_method.insert("mcp-method", "tools/call".parse().unwrap());
    let (status, body) = response_json(
        team_mcp(
            State(state.clone()),
            bad_method,
            Json(json!({ "jsonrpc": "2.0", "id": 7, "method": "tools/list" })),
        )
        .await,
    )
    .await;
    assert_eq!(status, StatusCode::BAD_REQUEST);
    assert_eq!(body["error"]["code"], -32020);

    let mut bad_name = auth_headers("sess-hdr", "tok-hdr");
    bad_name.insert("mcp-method", "tools/call".parse().unwrap());
    bad_name.insert("mcp-name", "send_to_agent".parse().unwrap());
    let (status, body) = response_json(
        team_mcp(
            State(state.clone()),
            bad_name,
            Json(json!({
                "jsonrpc": "2.0",
                "id": 8,
                "method": "tools/call",
                "params": { "name": "list_profiles", "arguments": {} }
            })),
        )
        .await,
    )
    .await;
    assert_eq!(status, StatusCode::BAD_REQUEST);
    assert_eq!(body["error"]["code"], -32020);

    // Base64-encoded Mcp-Method / Mcp-Name & MCP-Protocol-Version mismatch
    let mut b64_hdrs = auth_headers("sess-hdr", "tok-hdr");
    b64_hdrs.insert("mcp-method", "=?base64?dG9vbHMvbGlzdA==?=".parse().unwrap());
    let (ok_status, ok_body) = response_json(
        team_mcp(
            State(state.clone()),
            b64_hdrs,
            Json(json!({ "jsonrpc": "2.0", "id": 9, "method": "tools/list" })),
        )
        .await,
    )
    .await;
    assert_eq!(ok_status, StatusCode::OK);
    assert_eq!(ok_body["result"]["resultType"], "complete");

    let mut ver_mismatch = auth_headers("sess-hdr", "tok-hdr");
    ver_mismatch.insert("mcp-protocol-version", "2025-11-25".parse().unwrap());
    let (vm_status, vm_body) = response_json(
        team_mcp(
            State(state.clone()),
            ver_mismatch,
            Json(json!({
                "jsonrpc": "2.0",
                "id": 10,
                "method": "tools/list",
                "params": { "_meta": { "io.modelcontextprotocol/protocolVersion": "2026-07-28" } }
            })),
        )
        .await,
    )
    .await;
    assert_eq!(vm_status, StatusCode::BAD_REQUEST);
    assert_eq!(vm_body["error"]["code"], -32020);
}
