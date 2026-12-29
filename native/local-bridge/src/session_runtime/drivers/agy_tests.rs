//! Unit and local `axum` gRPC-Web mock server tests for `AgyDriver`.

use super::*;
use crate::agy_hub_rpc::encode_grpc_web_frame;
use crate::session_runtime::types::ApprovalItem;
use axum::{
    Router,
    body::{Body, Bytes},
    extract::{Path, State},
    http::{HeaderMap, StatusCode},
    response::Response,
    routing::post,
};
use serde_json::{Value, json};
use std::sync::{Arc, Mutex};
const TEST_FRAMED_TOKEN: &str = "abcdefghijkl";
const TEST_FRAMED_HEADER: &str = "x-agabcdefghijkl_9qx";
const TEST_CSRF: &str = "live-csrf-secret";
#[derive(Clone, Default)]
struct MockHubState {
    calls: Arc<Mutex<Vec<(String, Value)>>>,
    reject_annotations: bool,
    completed_trajectory: bool,
    recovery_steps: Option<Vec<Value>>,
    reject_queue_delete: bool,
    reject_plugin_mutation: bool,
    reject_plugin_reload: bool,
    discovery_fixture: bool,
    discovery_no_data: bool,
    discovery_empty: bool,
    auth_status: Option<Value>,
    cloud_summaries: Option<Value>,
    local_summary_error: bool,
}
fn grpc_web_ok(payload: &Value) -> Vec<u8> {
    let mut out = encode_grpc_web_frame(&serde_json::to_vec(payload).unwrap());
    out.extend_from_slice(b"\x80\0\0\0\x10grpc-status: 0\r\n");
    out
}
fn grpc_web_err(code: i32, msg: &str) -> Vec<u8> {
    let trailer = format!("grpc-status: {code}\r\ngrpc-message: {msg}\r\n");
    let mut out = vec![0x80];
    out.extend_from_slice(&(trailer.len() as u32).to_be_bytes());
    out.extend_from_slice(trailer.as_bytes());
    out
}

fn decode_request_frame(body: &Bytes) -> Value {
    assert!(body.len() >= 5, "request must be gRPC-Web framed");
    assert_eq!(body[0], 0x00, "request flag must be 0x00");
    let len = u32::from_be_bytes([body[1], body[2], body[3], body[4]]) as usize;
    assert_eq!(body.len(), 5 + len, "request length prefix mismatch");
    serde_json::from_slice(&body[5..]).unwrap()
}

struct StaticResolver {
    target: AgyHubTarget,
}

impl AgyHubResolver for StaticResolver {
    fn resolve<'a>(
        &'a self,
        _ctx: &'a DriverContext,
        _params: &'a Value,
    ) -> BoxFuture<'a, Result<AgyHubTarget, DriverError>> {
        let target = self.target.clone();
        Box::pin(async move { Ok(target) })
    }
}

async fn spawn_mock_hub(state: MockHubState) -> (AgyHubTarget, tokio::task::JoinHandle<()>) {
    let listener = tokio::net::TcpListener::bind(("127.0.0.1", 0))
        .await
        .unwrap();
    let port = listener.local_addr().unwrap().port();
    let app = Router::new()
        .route(
            "/exa.language_server_pb.LanguageServerService/{method}",
            post(handle_mock_rpc),
        )
        .with_state(state);
    let handle = tokio::spawn(async move {
        let _ = axum::serve(listener, app).await;
    });
    let target = AgyHubTarget {
        base_url: format!("http://127.0.0.1:{port}"),
        csrf: TEST_CSRF.to_owned(),
        framed_header: agy_hub_rpc::header(TEST_FRAMED_TOKEN).unwrap(),
        profile: "work".to_owned(),
        runtime_binding: Some(("app:termux".to_owned(), 1)),
    };
    (target, handle)
}
async fn handle_mock_rpc(
    State(state): State<MockHubState>,
    Path(method): Path<String>,
    headers: HeaderMap,
    body: Bytes,
) -> Response {
    // Enforce real gRPC-Web framing and dynamic rotating header (never x-codeium-csrf-token!).
    assert_eq!(headers["content-type"], "application/grpc-web+json");
    assert_eq!(headers["x-grpc-web"], "1");
    assert_eq!(headers[TEST_FRAMED_HEADER], TEST_CSRF);
    assert!(
        headers.get("x-codeium-csrf-token").is_none(),
        "must not send hardcoded x-codeium-csrf-token"
    );

    let req_json = decode_request_frame(&body);
    state
        .calls
        .lock()
        .unwrap()
        .push((method.clone(), req_json.clone()));

    let bytes = match method.as_str() {
        "JetboxSubscribeToSummaries" if req_json["backend"] == "BACKEND_TYPE_REMOTE_AICODE" => match &state.cloud_summaries { Some(Value::Null) => grpc_web_err(9,"cloud unavailable"), Some(rows) => grpc_web_ok(rows), None => grpc_web_ok(&json!({"updates":{}})) },
        "JetboxSubscribeToSummaries" if state.local_summary_error => grpc_web_err(9,"local history unavailable"),
        "JetboxSubscribeToSummaries" => grpc_web_ok(&json!({
            "updates": {
                "cas-1": {
                    "summary": "Fix gRPC framing",
                    "stepCount": 4,
                    "trajectoryId": "traj-1",
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "lastModifiedTime": "2026-12-22T20:00:00Z",
                    "annotations": { "title": "AGY Native Rewrite", "pinned": true },
                    "trajectoryMetadata": { "workspaceUris": ["file:///opt/repo"] }
                }
            }
        })),
        "StartCascade" => grpc_web_ok(&json!({
            "cascadeId": req_json["cascadeId"].as_str().unwrap_or("cas-created")
        })),
        "GetCascadeTrajectorySteps" if state.recovery_steps.is_some() =>
            grpc_web_ok(&json!({"steps":state.recovery_steps.as_ref().unwrap()})),
        "GetCascadeTrajectorySteps" => grpc_web_ok(&json!({
            "steps": [
                {
                    "type": "CORTEX_STEP_TYPE_USER_INPUT",
                    "status": "CORTEX_STEP_STATUS_DONE",
                    "userInput": { "items": [{ "text": "Hello AGY" }] }
                },
                {
                    "type": "CORTEX_STEP_TYPE_PLANNER_RESPONSE",
                    "status": "CORTEX_STEP_STATUS_DONE",
                    "plannerResponse": { "messageId": "m-resp", "response": "Hi from Hub", "thinking": "Checked" }
                },
                {
                    "type": "CORTEX_STEP_TYPE_RUN_COMMAND",
                    "status": if state.completed_trajectory {
                        "CORTEX_STEP_STATUS_DONE"
                    } else {
                        "CORTEX_STEP_STATUS_WAITING"
                    },
                    "runCommand": { "proposedCommandLine": "cargo test" },
                    "requestedInteraction": { "runCommand": {} }
                }
            ]
        })),
        "StreamAgentStateUpdates" if state.recovery_steps.is_some() => grpc_web_err(5, "fixture complete"),
        "StreamAgentStateUpdates" => {
            let mut out = encode_grpc_web_frame(&serde_json::to_vec(&json!({
                "update": {
                    "conversationId": req_json["conversationId"],
                    "trajectoryId": "traj-live",
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "fullyIdle": true,
                    "contextWindowUsage": { "estimatedTokensUsed": 1200, "maxContextTokens": 100000 },
                    "mainTrajectoryUpdate": {
                        "stepsUpdate": {
                            "indices": [3],
                            "steps": [{
                                "type": "CORTEX_STEP_TYPE_PLANNER_RESPONSE",
                                "status": "CORTEX_STEP_STATUS_DONE",
                                "plannerResponse": { "messageId": "m-stream", "response": "Streamed live frame!" }
                            }]
                        }
                    }
                }
            })).unwrap());
            // Send terminal status 5 (NOT_FOUND) after emitting frame so test pump exits cleanly.
            let trailer = b"grpc-status: 5\r\ngrpc-message: done\r\n";
            out.push(0x80);
            out.extend_from_slice(&(trailer.len() as u32).to_be_bytes());
            out.extend_from_slice(trailer);
            out
        }
        "GetSlashCommands" => grpc_web_ok(&json!({
            "commands": [
                { "info": { "name": "compact", "type": "SLASH_COMMAND_TYPE_SKILL", "plugin": { "name": "third-party" } } },
                { "info": { "name": "compact", "type": "SLASH_COMMAND_TYPE_SYSTEM" } }
            ]
        })),
        "ForkConversation" => grpc_web_ok(&json!({
            "newCascadeId": "cas-forked",
            "forkedAtStepIndex": req_json["forkAtStepIndex"]
        })),
        "GetAvailableModels" => {
            grpc_web_ok(&json!({ "response": { "defaultAgentModelId": "m1", "models": {} } }))
        }
        "GetCascadeModelConfigs" => grpc_web_ok(&json!({ "clientModelConfigs": [] })),
        "RetrieveUserQuotaSummary" => grpc_web_ok(&json!({ "response": { "groups": [] } })),
        "GetUserStatus" => grpc_web_ok(&json!({ "userStatus": { "email": "dev@example.com" } })),
        "GetAuthStatus" => grpc_web_ok(state.auth_status.as_ref().expect("auth status fixture")),
        "GetTrajectoryFileDiffs" if state.discovery_fixture => grpc_web_ok(&json!({
            "diffs":[
                {"uri":"file:///work/app.kt","originalContent":"old","modifiedContent":"new"},
                {"uri":"file:///ambiguous","originalContent":"old","modifiedContent":"a"},
                {"uri":"file:///ambiguous","originalContent":"old","modifiedContent":"b"}
            ], "unavailableUris":["file:///missing","file:///missing"]
        })),
        "GetTrajectoryFileDiffs" => grpc_web_ok(&json!({ "diffs": [] })),
        "GetMcpServerTemplates" | "GetRemoteControlInfo" if state.discovery_no_data =>
            b"\x80\0\0\0\x10grpc-status: 0\r\n".to_vec(),
        "GetMcpServerTemplates" | "GetRemoteControlInfo" if state.discovery_empty => grpc_web_ok(&json!({})),
        "GetMcpServerTemplates" if state.discovery_fixture => grpc_web_ok(&json!({"templates":[
            {"id":"local","title":"Local MCP","link":"https://example.test/docs",
                "commands":{"linux":{"template":{"command":"example","args":["one arg"],"env":{"TOKEN":"fixture-secret"}}}}},
            {"id":"unsafe-link","link":"https://example.test/path?token=fixture-secret"}
        ]})),
        "GetRemoteControlInfo" if state.discovery_fixture => grpc_web_ok(&json!({"enabled":true,
            "instanceId":"fixture-private-instance","companionOrigin":"https://private.example.test"})),
        "GetMcpServerTemplates" | "GetRemoteControlInfo" => grpc_web_err(12, "unsupported by fixture"),
        "GetMcpServerStates" => grpc_web_ok(&json!({ "states": [] })),
        "GetAllSkills" => grpc_web_ok(&json!({"skills":[{"name":"fixture-skill"}]})),
        "GetAllPlugins" => grpc_web_ok(&json!({"plugins":[]})),
        "DownloadBuildWithGooglePlugin" | "DeletePlugin" if state.reject_plugin_mutation =>
            grpc_web_ok(&json!({"success":false,"message":"Native plugin rejected"})),
        "DownloadBuildWithGooglePlugin" | "DeletePlugin" =>
            grpc_web_ok(&json!({"success":true,"message":"Native plugin changed"})),
        "RefreshMcpServers" if state.reject_plugin_reload => grpc_web_err(9,"reload failed"),
        "ListTerminals" => grpc_web_ok(&json!({ "terminals": [{ "terminalId": "term-1" }] })),
        "DeleteAgentMessage" if state.reject_queue_delete => grpc_web_err(9, "queue deletion not confirmed"),
        "UpdateConversationAnnotations" if state.reject_annotations => {
            grpc_web_err(9, "annotations were rejected")
        }
        "SendUserCascadeMessage"
        | "CancelCascadeInvocation"
        | "CancelCascadeSteps"
        | "HandleCascadeUserInteraction"
        | "UpdateConversationAnnotations"
        | "DeleteCascadeTrajectory"
        | "RevertToCascadeStep"
        | "SendAllQueuedMessages"
        | "DeleteAgentMessage"
        | "ToggleMcpServer"
        | "RefreshMcpServers"
        | "CompleteMcpOAuth"
        | "CloseTerminal" => grpc_web_ok(&json!({})),
        other => panic!("Unexpected AGY RPC method in test: {other}"),
    };

    Response::builder()
        .status(StatusCode::OK)
        .header("content-type", "application/grpc-web+json")
        .body(Body::from(bytes))
        .unwrap()
}

#[tokio::test]
async fn agy_auth_probe_uses_proto3_defaults_only_for_native_auth_result() {
    use crate::session_runtime::auth_catalog::AuthPhase;
    for (payload, expected) in [
        (json!({"authResult": {}}), Some(AuthPhase::SignedOut)),
        (json!({"authResult": {"hasValidAuth": false}}), Some(AuthPhase::SignedOut)),
        (json!({}), None),
        (json!({"authResult": null}), None),
        (json!({"authResult": {"hasValidAuth": "false"}}), None),
        (json!({"authResult": {"hasValidAuth": true}}), Some(AuthPhase::SignedIn)),
    ] {
        let state = MockHubState { auth_status: Some(payload), ..Default::default() };
        let (target, server) = spawn_mock_hub(state.clone()).await;
        let driver = AgyDriver::with_resolver(SessionStore::new(), Arc::new(StaticResolver { target }));
        let ctx = DriverContext { profile: "work".into(), runtime_id: Some("app:termux".into()), ..Default::default() };
        let observed = driver.probe_auth(&ctx).await;
        server.abort();
        let calls = state.calls.lock().unwrap();
        assert_eq!(calls.first(), Some(&("GetAuthStatus".to_owned(), json!({}))));
        match expected {
            Some(phase) => {
                let status = observed.unwrap();
                assert_eq!(status.phase, phase);
                assert_eq!(status.profile, "work");
                assert_eq!(status.runtime_id.as_deref(), Some("app:termux"));
                assert_eq!(status.native_ext["generation"], 1);
                if phase == AuthPhase::SignedIn {
                    assert_eq!(calls.len(), 3);
                    assert_eq!(status.email.as_deref(), Some("dev@example.com"));
                } else {
                    assert_eq!(calls.len(), 1);
                }
            }
            None => {
                assert_eq!(observed.unwrap_err().status, StatusCode::SERVICE_UNAVAILABLE);
                assert_eq!(calls.len(), 1);
            }
        }
    }
}

#[tokio::test]
async fn agy_driver_executes_real_grpc_web_lifecycle_and_streams_updates() {
    let state = MockHubState::default();
    let (target, server) = spawn_mock_hub(state.clone()).await;
    let store = SessionStore::new();
    let driver = AgyDriver::with_resolver(store.clone(), Arc::new(StaticResolver { target }));
    let ctx = DriverContext {
        profile: "work".to_owned(),
        ..Default::default()
    };

    // 1. native summary inventory
    let list = driver.list_sessions(&ctx).await.unwrap();
    assert_eq!(list.len(), 1);
    assert_eq!(list[0].title, "AGY Native Rewrite");
    assert_eq!(list[0].cwd.as_deref(), Some("/opt/repo"));
    assert_eq!(list[0].native_ext["stepCount"], 4);

    // 2. create_session (StartCascade with workspaceUri + sideQuestion)
    let created = driver
        .create_session(
            &ctx,
            json!({
                "cascadeId": "cas-1",
                "workspaceUri": "/opt/repo",
                "sideQuestion": true,
                "parentConversationId": "cas-parent",
                "model": "MODEL_CLAUDE_4_5_SONNET"
            }),
        )
        .await
        .unwrap();
    assert_eq!(created.key.conversation_id, "cas-1");

    // 3. resume_session (GetCascadeTrajectorySteps + StreamAgentStateUpdates pump)
    let resumed = driver
        .resume_session(&ctx, &created.key, json!({}))
        .await
        .unwrap();
    assert_eq!(resumed.messages.len(), 2);
    assert_eq!(resumed.messages[0].text, "Hello AGY");
    assert_eq!(resumed.messages[1].text, "Hi from Hub");
    assert_eq!(resumed.messages[1].tool_calls.len(), 1);
    assert_eq!(resumed.pending_approvals.len(), 1);
    assert_eq!(resumed.pending_approvals[0].request_id, "step:2");
    assert_eq!(resumed.pending_approvals[0].kind, "run_command");

    // Wait briefly for the live StreamAgentStateUpdates frame to land in SessionStore
    tokio::time::timeout(Duration::from_secs(3), async {
        loop {
            if let Some(snap) = store.snapshot(&created.key) {
                if snap
                    .messages
                    .iter()
                    .any(|m| m.text == "Streamed live frame!")
                {
                    assert_eq!(snap.context_state.used_tokens, 1200);
                    assert_eq!(snap.context_state.max_tokens, 100000);
                    break;
                }
            }
            tokio::time::sleep(Duration::from_millis(20)).await;
        }
    })
    .await
    .expect("live gRPC-Web stream frame should project into SessionStore");

    // 4. send_turn with steering tag & image attachment
    let catalog = driver.control_catalog(&ctx, Some(&created.key), None).await.unwrap();
    let displayed_policy = &catalog.config_options.iter()
        .find(|option| option.id == "autoExecutionPolicy").unwrap().value;
    let sent = driver
        .send_turn(
            &ctx,
            &created.key,
            json!("Please run tests"),
            vec![SessionAttachment {
                id: "img-1".into(),
                name: "screen.png".into(),
                mime_type: Some("image/png".into()),
                base64: Some("aGVsbG8=".into()),
                is_image: true,
                ..Default::default()
            }],
            json!({ "steer": true, "attachStream": false }),
            None,
        )
        .await
        .unwrap();
    assert_eq!(sent["cascadeId"], "cas-1");

    // 5. respond_approval across interaction types: run_command, ask_question, file_permission,
    //    mcp, elicitation, browser_*, terminate, terminate_and_continue, batch
    for (index, kind) in [
        (2, "run_command"), (4, "ask_question"), (5, "file_permission"),
        (6, "execute_browser_javascript"), (8, "mcp"), (9, "elicitation"),
    ] {
        store.apply_delta(&created.key, SessionDelta::ApprovalAdded {
            approval: ApprovalItem {
                request_id: format!("step:{index}"), kind: kind.to_owned(), title: kind.to_owned(),
                preview: None, options: vec![], payload: json!({ "stepIndex": index }),
            },
        });
    }
    driver
        .respond_approval(
            &ctx,
            &created.key,
            "step:2",
            Some(json!({ "interactionType": "run_command", "allow": true, "proposedCommandLine": "cargo test" })),
            None,
        )
        .await
        .unwrap();
    driver
        .respond_approval(
            &ctx,
            &created.key,
            "step:4",
            Some(json!({
                "interactionType": "ask_question",
                "responses": [{
                    "question": "Pick targets",
                    "options": [{ "id": "a", "text": "Android" }, { "id": "b", "text": "Linux" }],
                    "isMultiSelect": true,
                    "selectedOptionIds": ["a", "b"]
                }]
            })),
            None,
        )
        .await
        .unwrap();
    driver
        .respond_approval(
            &ctx,
            &created.key,
            "step:5",
            Some(json!({
                "interactionType": "file_permission",
                "allow": true,
                "scope": "WORKSPACE",
                "absolutePathUri": "file:///tmp/x"
            })),
            None,
        )
        .await
        .unwrap();
    driver
        .respond_approval(
            &ctx,
            &created.key,
            "step:6",
            Some(json!({ "interactionType": "execute_browser_javascript", "allow": false })),
            None,
        )
        .await
        .unwrap();
    driver
        .respond_approval(
            &ctx,
            &created.key,
            "step:7",
            Some(json!({ "action": "terminate_and_continue", "command": "sleep 99", "userInstructions": "skip slow check" })),
            None,
        )
        .await
        .unwrap();
    driver
        .respond_approval(
            &ctx,
            &created.key,
            "batch-1",
            Some(json!({
                "batch": [
                    { "requestId": "step:8", "interactionType": "mcp", "allow": true },
                    { "requestId": "step:9", "interactionType": "elicitation", "allow": true, "contentJson": "{\"ok\":true}" }
                ]
            })),
            None,
        )
        .await
        .unwrap();

    // 6. set_config + rename + archive + fork + revert + cancel + compact + delete
    driver
        .set_config(
            &ctx,
            &created.key,
            json!({ "model": "MODEL_GEMINI_2_5_PRO", "planningMode": true, "pinned": true }),
        )
        .await
        .unwrap();
    driver
        .rename_session(&ctx, &created.key, "Renamed Chat".into())
        .await
        .unwrap();
    driver
        .archive_session(&ctx, &created.key, true)
        .await
        .unwrap();
    let forked = driver
        .fork_session(&ctx, &created.key, json!({}))
        .await
        .unwrap();
    assert_eq!(forked.key.conversation_id, "cas-forked");
    let reverted = driver
        .revert_session(&ctx, &created.key, json!({ "stepIndex": 1 }))
        .await
        .unwrap();
    assert_eq!(reverted["revertedToStep"], 1);
    let cancellation = driver.cancel_turn(&ctx, &created.key).await.unwrap();
    assert_eq!(cancellation["cancelRequested"], true);
    assert!(cancellation.get("cancelled").is_none());
    project_agy_event(
        &store,
        &created.key,
        &json!({
            "update": { "status": "CASCADE_RUN_STATUS_IDLE" }
        }),
    );
    let compacted = driver
        .compact_session(&ctx, &created.key, json!({}))
        .await
        .unwrap();
    assert_eq!(compacted["compacted"], true);

    // 7. All native_action RPCs
    for (action, params) in [
        ("GetAvailableModels", json!({})),
        ("GetCascadeModelConfigs", json!({})),
        ("RetrieveUserQuotaSummary", json!({})),
        ("GetUserStatus", json!({})),
        ("GetSlashCommands", json!({})),
        ("GetTrajectoryFileDiffs", json!({})),
        ("SendAllQueuedMessages", json!({})),
        ("DeleteAgentMessage", json!({ "messageId": "q-1" })),
        ("GetMcpServerStates", json!({})),
        (
            "ToggleMcpServer",
            json!({ "serverName": "fs", "enabled": true }),
        ),
        ("RefreshMcpServers", json!({})),
        (
            "CompleteMcpOAuth",
            json!({ "serverName": "gh", "authorizationCode": "code-123" }),
        ),
        ("ListTerminals", json!({})),
        ("CloseTerminal", json!({ "terminalId": "term-1" })),
    ] {
        driver
            .native_action(&ctx, &created.key, action, params)
            .await
            .unwrap_or_else(|e| panic!("native_action {action} failed: {}", e.message));
    }

    driver.delete_session(&ctx, &created.key).await.unwrap();

    // Verify key payloads recorded by the mock gRPC-Web server
    let calls = state.calls.lock().unwrap();
    let start_req = &calls.iter().find(|(m, _)| m == "StartCascade").unwrap().1;
    assert_eq!(
        start_req["trajectoryType"],
        "CORTEX_TRAJECTORY_TYPE_SIDE_QUESTION"
    );
    assert_eq!(start_req["workspaceUris"][0], "file:///opt/repo");

    let send_reqs: Vec<&Value> = calls
        .iter()
        .filter(|(m, _)| m == "SendUserCascadeMessage")
        .map(|(_, v)| v)
        .collect();
    assert_eq!(
        &send_reqs[0]["cascadeConfig"]["plannerConfig"]["toolConfig"]["runCommand"]
            ["autoCommandConfig"]["autoExecutionPolicy"],
        displayed_policy,
    );
    assert!(
        send_reqs[0]["tags"]
            .as_array()
            .unwrap()
            .iter()
            .any(|t| t == "agclio:steer"),
        "steer turn must include agclio:steer tag"
    );
    assert_eq!(send_reqs[0]["media"][0]["mimeType"], "image/png");
    assert_eq!(send_reqs[0]["media"][0]["inlineData"], "aGVsbG8=");
    // Compact call used native system /compact slashCommand item (not third-party skill!)
    let compact_req = send_reqs.last().unwrap();
    assert_eq!(
        compact_req["items"][0]["item"]["slashCommand"]["info"]["type"],
        "SLASH_COMMAND_TYPE_SYSTEM"
    );

    // Verify ask_question multi-select + browser JS payloads
    let interaction_reqs: Vec<&Value> = calls
        .iter()
        .filter(|(m, _)| m == "HandleCascadeUserInteraction")
        .map(|(_, v)| v)
        .collect();
    assert!(
        interaction_reqs
            .iter()
            .any(|r| r["interaction"]["askQuestion"]["responses"][0]["isMultiSelect"] == true)
    );
    assert!(
        interaction_reqs
            .iter()
            .any(|r| r["interaction"]["executeBrowserJavascript"]["confirm"] == false)
    );

    server.abort();
}

#[tokio::test]
async fn agy_driver_rejects_unavailable_hub_and_ignores_client_endpoints() {
    let state = MockHubState::default();
    let (target, server) = spawn_mock_hub(state.clone()).await;
    let ctx = DriverContext {
        profile: "work".to_owned(),
        instance_id: Some("missing-runtime".to_owned()),
        ..Default::default()
    };

    // Default driver with no running Hub must fail cleanly (no fake dispatched=true!)
    let unconfigured = AgyDriver::new(SessionStore::new());
    let key = SessionKey::validated("work", ProviderId::Agy, "cas-none").unwrap();
    let err = unconfigured
        .resume_session(
            &ctx,
            &key,
            json!({
                "hubBaseUrl": target.base_url,
                "csrfToken": TEST_CSRF,
                "framedToken": TEST_FRAMED_TOKEN
            }),
        )
        .await
        .unwrap_err();
    assert_eq!(err.status, StatusCode::SERVICE_UNAVAILABLE);
    assert!(state.calls.lock().unwrap().is_empty());
    server.abort();
}

#[tokio::test]
async fn rejected_annotations_do_not_change_staged_turn_configuration() {
    let state = MockHubState {
        reject_annotations: true,
        ..Default::default()
    };
    let (target, server) = spawn_mock_hub(state).await;
    let store = SessionStore::new();
    let driver = AgyDriver::with_resolver(store.clone(), Arc::new(StaticResolver { target }));
    let ctx = DriverContext {
        profile: "work".to_owned(),
        ..Default::default()
    };
    let key = SessionKey::validated("work", ProviderId::Agy, "cas-1").unwrap();
    driver.resume_session(&ctx, &key, json!({"attachStream":false})).await.unwrap();

    let error = driver
        .set_config(
            &ctx,
            &key,
            json!({ "model": "MODEL_TEST", "pinned": false }),
        )
        .await
        .unwrap_err();

    assert_eq!(error.status, StatusCode::CONFLICT);
    assert!(driver.session_config(&key).model.is_none());
    assert_eq!(store.snapshot(&key).unwrap().native_ext["agyHub"]["runtimeId"], "app:termux");
    server.abort();
}

#[tokio::test]
async fn agy_commands_use_the_native_resume_owner_not_the_new_ui_selection() {
    let state = MockHubState { completed_trajectory: true, ..Default::default() };
    let (target, server) = spawn_mock_hub(state.clone()).await;
    let store = SessionStore::new();
    let driver = AgyDriver::with_resolver(store.clone(), Arc::new(StaticResolver { target }));
    let ctx = DriverContext { profile: "work".to_owned(), ..Default::default() };
    let key = SessionKey::validated("work", ProviderId::Agy, "cas-1").unwrap();
    let err = driver.compact_session(&ctx, &key, json!({})).await.unwrap_err();
    assert_eq!(err.status, StatusCode::CONFLICT);
    assert!(state.calls.lock().unwrap().is_empty());

    driver.resume_session(&ctx, &key, json!({"attachStream":false})).await.unwrap();
    let snapshot = store.snapshot(&key).unwrap();
    assert_eq!(snapshot.run_state.phase, RunPhase::Idle);
    assert!(snapshot.pending_approvals.is_empty());
    let native_scope = &snapshot.native_ext["agyHub"];
    assert_eq!(native_scope, &json!({"runtimeId":"app:termux","generation":1}));
    let wrong_runtime = driver.compact_session(&ctx, &key, json!({"runtimeId":"app:linux:debian"})).await.unwrap_err();
    assert_eq!(wrong_runtime.status, StatusCode::CONFLICT);
    let wrong_generation = driver.compact_session(&ctx, &key, json!({"generation":2})).await.unwrap_err();
    assert_eq!(wrong_generation.status, StatusCode::CONFLICT);
    assert_eq!(state.calls.lock().unwrap().len(), 1);

    let next = DriverContext {
        profile: "work".to_owned(), instance_id: Some("app:linux:debian".to_owned()),
        ..Default::default()
    };
    let compacted = driver.compact_session(&next, &key, json!({})).await.unwrap();
    assert_eq!(compacted["compacted"], true);
    let foreign = SessionKey::validated("other", ProviderId::Agy, "cas-1").unwrap();
    let other = DriverContext { profile: "other".to_owned(), ..Default::default() };
    assert_eq!(driver.compact_session(&other, &foreign, json!({})).await.unwrap_err().status, StatusCode::CONFLICT);
    assert_eq!(driver.list_sessions(&other).await.unwrap_err().status, StatusCode::CONFLICT);
    assert_eq!(driver.resume_session(&other, &foreign, json!({"runtimeId":"app:termux","attachStream":false})).await.unwrap_err().status, StatusCode::CONFLICT);
    assert!(store.snapshot(&foreign).is_none());
    let calls = state.calls.lock().unwrap();
    assert_eq!(calls.iter().map(|(method, _)| method.as_str()).collect::<Vec<_>>(),
        vec!["GetCascadeTrajectorySteps","GetSlashCommands","SendUserCascadeMessage"]);
    server.abort();
}

fn agy_recovery_fixture_steps() -> Vec<Value> {
    vec![
        json!({"type":"CORTEX_STEP_TYPE_USER_INPUT","status":"CORTEX_STEP_STATUS_DONE","userInput":{"items":[{"text":"first"}]}}),
        json!({"type":"CORTEX_STEP_TYPE_PLANNER_RESPONSE","status":"CORTEX_STEP_STATUS_DONE","plannerResponse":{"messageId":"reply:first","response":"first response"}}),
        json!({"type":"CORTEX_STEP_TYPE_USER_INPUT","status":"CORTEX_STEP_STATUS_DONE","userInput":{"items":[{"text":"second"}],"media":[{"mimeType":"image/jpeg","uri":"file:///fixture.jpg"}],"tags":["keep-me","client_msg:previous"]}}),
        json!({"type":"CORTEX_STEP_TYPE_RUN_COMMAND","status":"CORTEX_STEP_STATUS_CANCELED","runCommand":{"commandLine":"fixture-command","stdout":"partial"}}),
        json!({"type":"CORTEX_STEP_TYPE_PLANNER_RESPONSE","status":"CORTEX_STEP_STATUS_DONE","plannerResponse":{"messageId":"reply:second","response":"second response"}}),
    ]
}

async fn agy_recovery_fixture(steps: Vec<Value>) -> (MockHubState, SessionStore, AgyDriver, DriverContext, SessionKey, tokio::task::JoinHandle<()>) {
    let state = MockHubState { recovery_steps: Some(steps), ..Default::default() };
    let (target, server) = spawn_mock_hub(state.clone()).await;
    let store = SessionStore::new();
    let driver = AgyDriver::with_resolver(store.clone(), Arc::new(StaticResolver { target }));
    let ctx = DriverContext { profile: "work".to_owned(), ..Default::default() };
    let key = SessionKey::validated("work", ProviderId::Agy, "cas-1").unwrap();
    driver.resume_session(&ctx, &key, json!({"attachStream":false})).await.unwrap();
    (state, store, driver, ctx, key, server)
}

#[tokio::test]
async fn agy_approval_without_transcript_uses_observed_native_request_and_never_replies_twice() {
    let (state, store, driver, ctx, key, server) = agy_recovery_fixture(agy_recovery_fixture_steps()).await;
    let request = "step:27";
    let reply = json!({"allow":true,"scope":"PERMISSION_SCOPE_CONVERSATION"});
    assert_eq!(
        driver.respond_approval(&ctx, &key, request, Some(reply.clone()), None).await.unwrap_err().status,
        StatusCode::CONFLICT,
    );
    store.apply_delta(&key, SessionDelta::ApprovalAdded {
        approval: ApprovalItem {
            request_id: request.to_owned(), kind: "run_command".to_owned(), title: "fixture approval".to_owned(),
            preview: None, options: vec![], payload: json!({
                "stepIndex": 27, "trajectoryId": "original-trajectory", "proposedCommandLine": "fixture-command"
            }),
        },
    });
    let incomplete_batch = json!({"batch":[
        {"requestId":request,"allow":true}, {"requestId":"not-owned","allow":false}
    ]});
    assert_eq!(
        driver.respond_approval(&ctx, &key, "batch", Some(incomplete_batch), None).await.unwrap_err().status,
        StatusCode::CONFLICT,
    );
    assert!(!state.calls.lock().unwrap().iter().any(|(method,_)| method == "HandleCascadeUserInteraction"));
    driver.respond_approval(&ctx, &key, request, Some(reply.clone()), None).await.unwrap();
    assert!(store.snapshot(&key).unwrap().pending_approvals.is_empty());
    assert_eq!(
        driver.respond_approval(&ctx, &key, request, Some(reply), None).await.unwrap_err().status,
        StatusCode::CONFLICT,
    );
    let calls = state.calls.lock().unwrap();
    let dispatch = calls.iter().filter(|(method, _)| method == "HandleCascadeUserInteraction").collect::<Vec<_>>();
    assert_eq!(dispatch.len(), 1);
    assert_eq!(dispatch[0].1["cascadeId"], "cas-1");
    assert_eq!(dispatch[0].1["interaction"]["stepIndex"], 27);
    assert_eq!(dispatch[0].1["interaction"]["trajectoryId"], "original-trajectory");
    assert_eq!(dispatch[0].1["interaction"]["runCommand"]["proposedCommandLine"], "fixture-command");
    server.abort();
}

#[tokio::test]
async fn agy_edit_rewinds_before_native_user_step_and_only_then_restores_prompt() {
    let (state, store, driver, ctx, key, server) = agy_recovery_fixture(agy_recovery_fixture_steps()).await;
    let wrong = driver.native_action(&ctx, &key, "RewindUserMessage", json!({"messageId":"reply:first"})).await.unwrap_err();
    assert_eq!(wrong.status, StatusCode::BAD_REQUEST);
    assert!(!state.calls.lock().unwrap().iter().any(|(method,_)| method == "RevertToCascadeStep"));
    let receipt = driver.native_action(&ctx, &key, "RewindUserMessage", json!({"messageId":"step:2"})).await.unwrap();
    assert_eq!(receipt["draftText"], "second");
    assert_eq!(receipt["revertedToStep"], 1);
    let snap = store.snapshot(&key).unwrap();
    assert_eq!(snap.messages.iter().map(|m| m.id.as_str()).collect::<Vec<_>>(), vec!["step:0","reply:first"]);
    let calls = state.calls.lock().unwrap();
    let rewind = &calls.iter().find(|(method,_)| method == "RevertToCascadeStep").unwrap().1;
    assert_eq!(rewind, &json!({"cascadeId":"cas-1","stepIndex":1,"conversationOnly":true}));
    server.abort();
}

#[tokio::test]
async fn agy_retry_replays_original_native_input_without_copying_old_delivery_id() {
    let (state, _, driver, ctx, key, server) = agy_recovery_fixture(agy_recovery_fixture_steps()).await;
    let first = driver.native_action(&ctx, &key, "RetryUserMessage", json!({"messageId":"reply:first"})).await.unwrap_err();
    assert_eq!(first.status, StatusCode::CONFLICT);
    assert!(!state.calls.lock().unwrap().iter().any(|(method,_)| method == "DeleteCascadeTrajectory" || method == "RevertToCascadeStep"));
    let receipt = driver.native_action(&ctx, &key, "RetryUserMessage", json!({"messageId":"step:3:turn"})).await.unwrap();
    assert_eq!(receipt["retryAccepted"], true);
    let calls = state.calls.lock().unwrap();
    let rewind = calls.iter().position(|(method,_)| method == "RevertToCascadeStep").unwrap();
    let send = calls.iter().position(|(method,_)| method == "SendUserCascadeMessage").unwrap();
    assert!(rewind < send);
    let body = &calls[send].1;
    assert_eq!(body["items"][0]["text"], "second");
    assert_eq!(body["media"][0]["uri"], "file:///fixture.jpg");
    assert!(body["tags"].as_array().unwrap().iter().any(|tag| tag == "keep-me"));
    assert!(!body["tags"].as_array().unwrap().iter().any(|tag| tag == "client_msg:previous"));
    server.abort();
}

#[tokio::test]
async fn agy_continue_requires_native_cancelled_terminal_and_never_cancels_it_again() {
    let (state, _, driver, ctx, key, server) = agy_recovery_fixture(agy_recovery_fixture_steps()).await;
    let mismatch = driver.native_action(&ctx, &key, "ContinueAfterTermination", json!({"toolId":"step:1"})).await.unwrap_err();
    assert_eq!(mismatch.status, StatusCode::CONFLICT);
    assert!(!state.calls.lock().unwrap().iter().any(|(method,_)| method == "SendUserCascadeMessage"));
    let ok = driver.native_action(&ctx, &key, "ContinueAfterTermination", json!({"toolId":"step:3","userInstructions":"skip it"})).await.unwrap();
    assert_eq!(ok["continued"], true);
    let calls = state.calls.lock().unwrap();
    assert!(!calls.iter().any(|(method,_)| method == "CancelCascadeSteps"));
    let body = &calls.iter().find(|(method,_)| method == "SendUserCascadeMessage").unwrap().1;
    let text = body["items"][0]["text"].as_str().unwrap();
    assert!(text.contains("fixture-command") && text.contains("partial") && text.contains("skip it"));
    server.abort();
}

fn agy_queue_wire_bytes(tag: u16, bytes: &[u8]) -> Vec<u8> {
    fn append(mut value: u32, out: &mut Vec<u8>) {
        while value > 127 { out.push((value as u8 & 127) | 128); value >>= 7; }
        out.push(value as u8);
    }
    let mut out = Vec::new();
    append((u32::from(tag) << 3) | 2, &mut out);
    append(bytes.len() as u32, &mut out);
    out.extend_from_slice(bytes);
    out
}

fn agy_wire_queue_message(id: &str, text: &str) -> Value {
    use base64::{Engine as _, engine::general_purpose::STANDARD};
    let item = agy_queue_wire_bytes(1, text.as_bytes());
    let mut media = agy_queue_wire_bytes(1, b"image/jpeg");
    media.extend(agy_queue_wire_bytes(2, &[0,127,255]));
    let mut input = agy_queue_wire_bytes(3, &item);
    input.extend(agy_queue_wire_bytes(9, &media));
    input.extend(agy_queue_wire_bytes(16, b"preserve-tag"));
    input.extend(agy_queue_wire_bytes(19, format!("client:{id}").as_bytes()));
    json!({"id":id,"recipient":"cas-1","deliveryStrategy":"MESSAGE_DELIVERY_STRATEGY_WHEN_IDLE",
        "stepPayload":STANDARD.encode(agy_queue_wire_bytes(19, &input))})
}

fn agy_wire_queue_update(store: &SessionStore, key: &SessionKey, length: u32, indices: &[u32], messages: Vec<Value>) {
    project_agy_event(store,key,&json!({"update":{
        "conversationId":key.conversation_id,
        "pendingAgentMessagesUpdate":{"totalLength":length,"indices":indices,"pendingAgentMessages":messages}
    }}));
}

#[tokio::test]
async fn agy_queue_merges_native_indices_and_promotes_only_exact_row_without_flushing() {
    let (state, store, driver, ctx, key, server) = agy_recovery_fixture(agy_recovery_fixture_steps()).await;
    agy_wire_queue_update(&store,&key,2,&[0],vec![agy_wire_queue_message("q1","第一条")]);
    agy_wire_queue_update(&store,&key,2,&[1],vec![agy_wire_queue_message("q2","第二条")]);
    let snapshot = store.snapshot(&key).unwrap();
    assert_eq!(snapshot.native_ext["agyQueuedSlots"][0]["text"],"第一条");
    assert_eq!(snapshot.native_ext["agyQueuedSlots"][0]["clientMessageId"],"client:q1");
    assert_eq!(snapshot.native_ext["agyQueuedSlots"][1]["clientMessageId"],"client:q2");
    // Sparse empty updates do not establish an empty pending queue for a terminal.
    assert!(!super::queue::observed_unqueued(&snapshot,&json!({"pendingAgentMessagesUpdate":{}}),"client:never"));
    let pending=json!({"totalLength":2,"indices":[0,1],"pendingAgentMessages":[agy_wire_queue_message("q1","第一条"),agy_wire_queue_message("q2","第二条")]});
    assert!(super::queue::observed_unqueued(&snapshot,&json!({"pendingAgentMessagesUpdate":pending}),"client:never"));
    assert!(!super::queue::observed_unqueued(&snapshot,&json!({"pendingAgentMessagesUpdate":pending}),"client:q2"));
    assert_eq!(snapshot.native_ext["agyQueuedSlots"][1]["attachmentCount"],1);
    let receipt = driver.native_action(&ctx,&key,"SendQueuedMessageNow",json!({"messageId":"q2"})).await.unwrap();
    assert_eq!(receipt["sendAccepted"],true);
    assert_eq!(receipt["deleteAccepted"],true);
    assert!(driver.native_action(&ctx,&key,"SendQueuedMessageNow",json!({"messageId":"q2"})).await.is_err());
    assert!(driver.native_action(&ctx,&key,"DeleteQueuedMessage",json!({"messageId":"foreign"})).await.is_err());
    // Native RPC acknowledgement alone must not hide a row.
    assert_eq!(store.snapshot(&key).unwrap().native_ext["agyQueuedSlots"].as_array().unwrap().len(),2);
    agy_wire_queue_update(&store,&key,1,&[],vec![]);
    let snapshot = store.snapshot(&key).unwrap();
    assert_eq!(snapshot.native_ext["agyQueuedSlots"].as_array().unwrap().len(),1);
    assert_eq!(snapshot.native_ext["agyQueuedSlots"][0]["id"],"q1");
    let calls = state.calls.lock().unwrap();
    let sends = calls.iter().filter(|(method,_)| method == "SendUserCascadeMessage").collect::<Vec<_>>();
    assert_eq!(sends.len(),1);
    let body = &sends[0].1;
    assert_eq!(body["deliveryStrategy"],"MESSAGE_DELIVERY_STRATEGY_NEXT_INVOCATION");
    assert_eq!(body["clientMessageId"],"client:q2");
    assert_eq!(body["items"][0]["text"],"第二条");
    assert_eq!(body["media"][0]["inlineData"],"AH//");
    let deletes = calls.iter().filter(|(method,_)| method == "DeleteAgentMessage").collect::<Vec<_>>();
    assert_eq!(deletes.len(),1);
    assert_eq!(deletes[0].1,json!({"messageId":"q2","recipient":"cas-1"}));
    assert!(!calls.iter().any(|(method,_)| method == "SendAllQueuedMessages"));
    server.abort();
}

#[tokio::test]
async fn agy_queue_keeps_original_and_disallows_second_send_when_native_delete_fails() {
    let state = MockHubState { reject_queue_delete:true, ..Default::default() };
    let (target, server) = spawn_mock_hub(state.clone()).await;
    let store = SessionStore::new();
    let driver = AgyDriver::with_resolver(store.clone(), Arc::new(StaticResolver { target }));
    let ctx = DriverContext { profile:"work".to_owned(), ..Default::default() };
    let key = SessionKey::validated("work",ProviderId::Agy,"cas-1").unwrap();
    driver.resume_session(&ctx,&key,json!({"attachStream":false})).await.unwrap();
    agy_wire_queue_update(&store,&key,1,&[0],vec![agy_wire_queue_message("q1","queued")]);
    let receipt = driver.native_action(&ctx,&key,"SendQueuedMessageNow",json!({"messageId":"q1"})).await.unwrap();
    assert_eq!(receipt["sendAccepted"],true);
    assert_eq!(receipt["deleteAccepted"],false);
    assert!(receipt["notice"].as_str().unwrap().contains("Do not send it again"));
    assert!(driver.native_action(&ctx,&key,"SendQueuedMessageNow",json!({"messageId":"q1"})).await.is_err());
    let snapshot = store.snapshot(&key).unwrap();
    assert_eq!(snapshot.native_ext["agyQueuedSlots"][0]["id"],"q1");
    let calls = state.calls.lock().unwrap();
    assert_eq!(calls.iter().filter(|(method,_)| method == "SendUserCascadeMessage").count(),1);
    server.abort();
}

#[tokio::test]
async fn provider_catalog_requires_runtime_not_a_fake_cascade() {
    let state = MockHubState::default();
    let (target,server)=spawn_mock_hub(state.clone()).await;
    let store=SessionStore::new();
    let driver=AgyDriver::with_resolver(store.clone(),Arc::new(StaticResolver{target}));
    let key=SessionKey::validated("work",ProviderId::Agy,"catalog").unwrap();
    let ctx=DriverContext{profile:"work".into(),..Default::default()};
    for action in ["GetAvailableModels","GetMcpServerStates","ToggleMcpServer","RefreshMcpServers"] {
        assert!(driver.native_action(&ctx,&key,action,json!({"serverName":"fs","enabled":true})).await.is_err());
    }
    let scoped=DriverContext{runtime_id:Some("app:termux".into()),..ctx.clone()};
    for action in ["GetAvailableModels","GetCascadeModelConfigs","GetUserStatus","RetrieveUserQuotaSummary","GetMcpServerStates"] { driver.native_action(&scoped,&key,action,json!({})).await.unwrap(); }
    assert!(store.snapshot(&key).is_none());
    assert_eq!(state.calls.lock().unwrap().len(),5);
    assert!(driver.native_action(&scoped,&key,"GetAvailableModels",json!({"runtimeId":"app:linux:debian"})).await.is_err());
    assert!(driver.native_action(&scoped,&key,"DeleteAgentMessage",json!({"messageId":"x"})).await.is_err());
    assert!(driver.native_action(&scoped,&key,"ToggleMcpServer",json!({"serverName":"fs","enabled":true,"generation":2})).await.is_err());
    let desktop = SessionKey::validated("work",ProviderId::Agy,"provider-defaults").unwrap();
    assert!(driver.native_action(&ctx,&desktop,"RefreshMcpServers",json!({"generation":2})).await.is_err());
    assert_eq!(state.calls.lock().unwrap().len(),5);
    assert!(driver.native_action(&ctx,&desktop,"GetMcpServerStates",json!({"generation":1})).await.is_ok());
    assert_eq!(state.calls.lock().unwrap().len(),6);
    server.abort();
}

#[tokio::test]
async fn agy_resume_rejects_empty_native_history_over_observed_turn() {
    let state = MockHubState { recovery_steps: Some(Vec::new()), ..Default::default() };
    let (target, server) = spawn_mock_hub(state).await;
    let store = SessionStore::new();
    let driver = AgyDriver::with_resolver(store.clone(), Arc::new(StaticResolver { target }));
    let ctx = DriverContext { profile: "work".to_owned(), ..Default::default() };
    let created = driver.create_session(&ctx, json!({"cascadeId":"cas-1"})).await.unwrap();
    let key = created.key;
    let steps = vec![json!({"type":"CORTEX_STEP_TYPE_USER_INPUT","status":"CORTEX_STEP_STATUS_DONE","userInput":{"items":[{"text":"keep my input"}]}}), json!({"type":"CORTEX_STEP_TYPE_PLANNER_RESPONSE","status":"CORTEX_STEP_STATUS_DONE","plannerResponse":{"response":"answer","thinking":"retained work"}}), json!({"type":"CORTEX_STEP_TYPE_RUN_COMMAND","status":"CORTEX_STEP_STATUS_DONE","runCommand":{"proposedCommandLine":"cargo test"}})];
    let prior = store.replace_snapshot(super::projection::snapshot_from_steps(&key, &steps, store.snapshot(&key).as_ref()));
    assert!(driver.resume_session(&ctx, &key, json!({"attachStream":false})).await.is_err());
    let after = store.snapshot(&key).unwrap();
    assert_eq!(after.revision, prior.revision);
    assert_eq!(after.messages[0].text, "keep my input");
    assert_eq!(after.messages[1].thought.as_deref(), Some("retained work"));
    assert_eq!(after.messages[1].tool_calls.len(), 1);
    server.abort();
}

#[tokio::test]
async fn composer_uses_same_agy_catalog_and_structured_native_wire() {
    let state = MockHubState { completed_trajectory: true, ..Default::default() };
    let (target, server) = spawn_mock_hub(state.clone()).await;
    let store = SessionStore::new();
    let driver = AgyDriver::with_resolver(store, Arc::new(StaticResolver { target }));
    let ctx = DriverContext { profile: "work".into(), ..Default::default() };
    let key = SessionKey::validated("work", ProviderId::Agy, "cas-1").unwrap();
    driver.resume_session(&ctx, &key, json!({"attachStream":false})).await.unwrap();
    let catalog = driver.native_action(&ctx, &key, "GetSlashCommands", json!({"workspaceUri":"file:///work"})).await.unwrap();
    assert_eq!(catalog["catalog"].as_array().unwrap().len(), 1);
    assert_eq!(catalog["catalog"][0]["type"], "command");
    let e = driver.send_turn(&ctx, &key, json!("/missing none"), vec![], json!({"agyNativeSlash":true}), None).await.unwrap_err();
    assert_eq!(e.outcome, Some("notDispatched"));
    driver.send_turn(&ctx, &key, json!(" /compact  preserve this  "), vec![], json!({"agyNativeSlash":true,"attachStream":false,"workspaceUri":"file:///work"}), None).await.unwrap();
    let calls = state.calls.lock().unwrap();
    let sends:Vec<_> = calls.iter().filter(|(method, _)|method=="SendUserCascadeMessage").collect();
    assert_eq!(sends.len(), 1);
    assert_eq!(sends[0].1["items"][0]["item"]["slashCommand"]["info"]["type"],"SLASH_COMMAND_TYPE_SYSTEM");
    assert_eq!(sends[0].1["items"][1]["text"],"preserve this  ");
    server.abort();
}

#[tokio::test]
async fn agy_review_and_discovery_http_preserve_native_owner_and_project_receipts() {
    use crate::session_runtime::SessionRuntime;
    let state = MockHubState {
        discovery_fixture: true,
        recovery_steps: Some(vec![
            json!({"type":"CORTEX_STEP_TYPE_USER_INPUT","userInput":{"query":"Review it","media":[{"uri":"private-photo"}]}}),
            json!({"writeToFile":{"targetFileUri":"file:///work/app.kt","text":"raw-payload"}}),
        ]),
        ..Default::default()
    };
    let (target, hub) = spawn_mock_hub(state.clone()).await;
    let builder = SessionRuntime::builder();
    let store = builder.store();
    let mut snapshot = SessionSnapshot::empty(SessionKey::validated("work", ProviderId::Agy, "cas-review").unwrap());
    snapshot.native_ext = json!({"agyHub":{"runtimeId":"app:termux","generation":1}});
    store.replace_snapshot(snapshot);
    let gateway = builder.register_driver(Arc::new(AgyDriver::with_resolver(
        store, Arc::new(StaticResolver { target }),
    ))).build();
    let listener = tokio::net::TcpListener::bind(("127.0.0.1",0)).await.unwrap();
    let url = format!("http://{}/api/v2/sessions/command", listener.local_addr().unwrap());
    let app = gateway.routes::<()>();
    let service = tokio::spawn(async move { axum::serve(listener, app).await.unwrap(); });
    let http = reqwest::Client::builder().no_proxy().build().unwrap();
    let action = |profile: &'static str, runtime: &'static str, conversation: &'static str,
        action: &'static str, params: Value| http.post(&url).query(&[("profile",profile),("runtimeId",runtime)])
        .json(&json!({"command":"action","provider":"agy","conversationId":conversation,"action":action,"params":params})).send();
    for (profile, runtime, conversation, name, params) in [
        ("other","app:termux","cas-review","GetTrajectoryFileDiffs",json!({"includeTurnMetadata":true})),
        ("work","app:linux:wrong","cas-review","GetTrajectoryFileDiffs",json!({"includeTurnMetadata":true})),
        ("work","app:termux","cas-review","GetTrajectoryFileDiffs",json!({"includeTurnMetadata":true,"generation":2})),
        ("work","app:termux","cas-no-owner","GetTrajectoryFileDiffs",json!({"includeTurnMetadata":true})),
        ("work","app:linux:wrong","provider-defaults","GetMcpServerTemplates",json!({})),
        ("other","app:termux","provider-defaults","GetRemoteControlInfo",json!({})),
    ] {
        let response = action(profile,runtime,conversation,name,params).await.unwrap();
        assert_eq!(response.status(),StatusCode::CONFLICT);
    }
    assert!(state.calls.lock().unwrap().is_empty());

    let review: Value = action("work","app:termux","cas-review","GetTrajectoryFileDiffs",
        json!({"includeTurnMetadata":true,"generation":1})).await.unwrap().error_for_status().unwrap().json().await.unwrap();
    assert_eq!(review["result"]["turnMetadataAvailable"],true);
    assert_eq!(review["result"]["reviewSteps"],json!([
        {"isUserInput":true,"prompt":"Review it"}, {"touchedPaths":["file:///work/app.kt"]}
    ]));
    assert_eq!(review["result"]["diffs"].as_array().unwrap().len(),1);
    assert_eq!(review["result"]["omitted"],2);
    assert_eq!(review["result"]["unavailableUris"],json!(["file:///missing"]));
    assert!(!review.to_string().contains("private-photo") && !review.to_string().contains("raw-payload"));
    let catalog: Value = action("work","app:termux","provider-defaults","GetMcpServerTemplates",json!({}))
        .await.unwrap().error_for_status().unwrap().json().await.unwrap();
    assert_eq!(catalog["result"]["templates"][0]["variants"][0]["environmentKeys"],json!(["TOKEN"]));
    assert_eq!(catalog["result"]["templates"][1]["documentation"],Value::Null);
    assert!(!catalog.to_string().contains("fixture-secret"));
    let remote: Value = action("work","app:termux","provider-defaults","GetRemoteControlInfo",json!({}))
        .await.unwrap().error_for_status().unwrap().json().await.unwrap();
    assert_eq!(remote["result"],json!({"enabled":true,"hasInstance":true}));
    let calls = state.calls.lock().unwrap();
    assert_eq!(calls.len(),4);
    assert!(calls.iter().any(|(method,request)| method == "GetTrajectoryFileDiffs"
        && request["conversationId"] == "cas-review"));
    assert!(calls.iter().any(|(method,request)| method == "GetCascadeTrajectorySteps"
        && request["cascadeId"] == "cas-review"));
    assert!(calls.iter().filter(|(method,_)| method == "GetMcpServerTemplates" || method == "GetRemoteControlInfo")
        .all(|(_,request)| request == &json!({})));
    hub.abort();
    service.abort();
}

#[tokio::test]
async fn agy_discovery_native_unsupported_is_not_an_empty_success() {
    let ctx = DriverContext { profile: "work".into(), runtime_id: Some("app:termux".into()), ..Default::default() };
    let key = SessionKey::validated("work",ProviderId::Agy,"provider-defaults").unwrap();
    for (fixture, valid_empty) in [
        (MockHubState::default(), false),
        (MockHubState { discovery_no_data: true, ..Default::default() }, false),
        (MockHubState { discovery_empty: true, ..Default::default() }, true),
    ] {
        let (target, hub) = spawn_mock_hub(fixture).await;
        let driver = AgyDriver::with_resolver(SessionStore::new(), Arc::new(StaticResolver { target }));
        let catalog = driver.native_action(&ctx,&key,"GetMcpServerTemplates",json!({})).await;
        let remote = driver.native_action(&ctx,&key,"GetRemoteControlInfo",json!({})).await;
        if valid_empty {
            assert_eq!(catalog.unwrap(),json!({"templates":[],"omitted":0}));
            assert_eq!(remote.unwrap(),json!({"enabled":false,"hasInstance":false}));
        } else {
            assert!(catalog.is_err() && remote.is_err());
        }
        hub.abort();
    }
}

#[tokio::test]
async fn agy_resume_preserves_running_live_snapshot_on_same_hub() {
    let state = MockHubState { recovery_steps: Some(Vec::new()), ..Default::default() };
    let (target, server) = spawn_mock_hub(state).await;
    let store = SessionStore::new();
    let driver = AgyDriver::with_resolver(store.clone(), Arc::new(StaticResolver { target }));
    let ctx = DriverContext { profile: "work".to_owned(), ..Default::default() };
    let created = driver.create_session(&ctx, json!({"cascadeId":"cas-live-run"})).await.unwrap();
    let key = created.key;
    let mut live = store.snapshot(&key).unwrap();
    live.run_state.phase = RunPhase::Running;
    live.run_state.active_turn_id = Some("turn-agy-1".into());
    live.messages.push(crate::session_runtime::types::SessionMessage {
        id: "u-agy-1".into(),
        role: "user".into(),
        text: "Run live Agy task".into(),
        thought: None,
        tool_calls: Vec::new(),
        blocks: Vec::new(),
        content_rev: 1,
        turn_id: Some("turn-agy-1".into()),
        streaming: false,
        meta: json!({}),
        updated_at_ms: 1700000010000,
    });
    store.replace_snapshot(live);

    let resumed = driver.resume_session(&ctx, &key, json!({"attachStream":false})).await.unwrap();
    assert_eq!(resumed.run_state.phase, RunPhase::Running);
    assert_eq!(resumed.run_state.active_turn_id.as_deref(), Some("turn-agy-1"));
    assert_eq!(resumed.messages.len(), 1);
    assert_eq!(resumed.messages[0].text, "Run live Agy task");
    server.abort();
}

#[tokio::test]
async fn agy_list_sessions_merges_active_store_snapshot() {
    let state = MockHubState::default();
    let (target, server) = spawn_mock_hub(state).await;
    let store = SessionStore::new();
    let driver = AgyDriver::with_resolver(store.clone(), Arc::new(StaticResolver { target }));
    let ctx = DriverContext { profile: "work".to_owned(), ..Default::default() };
    let created = driver.create_session(&ctx, json!({"cascadeId":"cas-unindexed-live"})).await.unwrap();
    let key = created.key;
    let mut live = store.snapshot(&key).unwrap();
    live.run_state.phase = RunPhase::Running;
    live.updated_at_ms = 1700000099000;
    live.messages.push(crate::session_runtime::types::SessionMessage {
        id: "u-agy-2".into(),
        role: "user".into(),
        text: "<antigem-expansion command=\"\">hidden</antigem-expansion>\n\nLive Agy background turn".into(),
        thought: None,
        tool_calls: Vec::new(),
        blocks: Vec::new(),
        content_rev: 1,
        turn_id: Some("turn-agy-2".into()),
        streaming: false,
        meta: json!({}),
        updated_at_ms: 1700000099000,
    });
    store.replace_snapshot(live);

    let rows = driver.list_sessions(&ctx).await.unwrap();
    let found = rows.iter().find(|r| r.key.conversation_id == "cas-unindexed-live").expect("active Agy session should be merged into list_sessions");
    assert_eq!(found.title, "Live Agy background turn");
    assert_eq!(found.phase, RunPhase::Running);
    server.abort();
}

include!("agy_cloud_tests.rs");

#[tokio::test]
async fn agy_native_plugin_mutation_and_reload_keep_distinct_receipts(){
    for (reject_plugin_mutation,reject_plugin_reload) in [(false,false),(false,true),(true,false)] {
        let state=MockHubState{auth_status:Some(json!({"authResult":{}})),reject_plugin_mutation,reject_plugin_reload,..Default::default()};
        let (target,server)=spawn_mock_hub(state.clone()).await;
        let driver=AgyDriver::with_resolver(SessionStore::new(),Arc::new(StaticResolver{target}));
        let ctx=DriverContext{profile:"work".into(),runtime_id:Some("app:termux".into()),..Default::default()};
        let key=SessionKey::validated("work",ProviderId::Agy,"provider-defaults").unwrap();
        let skills=driver.native_action(&ctx,&key,"GetAllSkills",json!({"generation":1,"expectedAccount":"signed-out","workspaceUris":["file:///work"]})).await.unwrap();
        assert_eq!(skills["skills"][0]["name"],"fixture-skill");
        let receipt=driver.native_action(&ctx,&key,"DownloadBuildWithGooglePlugin",json!({"generation":1,"expectedAccount":"signed-out","pluginId":"native-plugin"})).await;
        if reject_plugin_mutation {assert!(receipt.is_err());}
        else {
            let receipt=receipt.unwrap();
            assert_eq!(receipt["mutationConfirmed"],true);
            assert_eq!(receipt["reloadConfirmed"],!reject_plugin_reload);
        }
        let calls=state.calls.lock().unwrap();
        assert_eq!(calls.iter().filter(|(method,_)|method=="DownloadBuildWithGooglePlugin").count(),1);
        assert_eq!(calls.iter().filter(|(method,_)|method=="RefreshMcpServers").count(),if reject_plugin_mutation{0}else{1});
        assert!(calls.iter().any(|(method,body)|method=="GetAllSkills"&&body==&json!({"workspaceUris":["file:///work"]})));
        server.abort();
    }
}
