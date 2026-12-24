//! Native Paseo directory and host registry. The daemon owns all records and mutations.

use super::{Connection, PaseoConnectionManager, REQUEST_TIMEOUT, paseo_proto};
use axum::{
    Json,
    extract::{Query, State},
    http::StatusCode,
};
use serde::Deserialize;
use serde_json::{Map, Value, json};
use std::collections::HashSet;

type Reply = (StatusCode, Json<Value>);

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct DirectoryQuery {
    runtime_id: Option<String>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct ChangeHost {
    runtime_id: Option<String>,
    #[serde(flatten)]
    operation: HostOperation,
}

#[derive(Deserialize)]
#[serde(
    tag = "action",
    rename_all = "camelCase",
    rename_all_fields = "camelCase"
)]
enum HostOperation {
    Add {
        input: Map<String, Value>,
    },
    Update {
        registration_id: String,
        patch: Map<String, Value>,
    },
    Remove {
        registration_id: String,
    },
}

impl HostOperation {
    fn native_request(self) -> paseo_proto::PaseoRequestSpec {
        let (request, reply, fields) = match self {
            Self::Add { input } => (
                "hosts.add.request",
                "hosts.add.response",
                Map::from_iter([("input".into(), Value::Object(input))]),
            ),
            Self::Update {
                registration_id,
                patch,
            } => (
                "hosts.update.request",
                "hosts.update.response",
                Map::from_iter([
                    ("registrationId".into(), Value::String(registration_id)),
                    ("patch".into(), Value::Object(patch)),
                ]),
            ),
            Self::Remove { registration_id } => (
                "hosts.remove.request",
                "hosts.remove.response",
                Map::from_iter([("registrationId".into(), Value::String(registration_id))]),
            ),
        };
        paseo_proto::PaseoRequestSpec::new(request, reply, fields)
    }
}

pub(super) async fn get(
    State(mgr): State<PaseoConnectionManager>,
    Query(query): Query<DirectoryQuery>,
) -> Reply {
    let generation=mgr.operation_generation().await;
    let conn = match mgr
        .open_control_connection(query.runtime_id.as_deref())
        .await
    {
        Ok(conn) => conn,
        Err(error) => return fail(StatusCode::SERVICE_UNAVAILABLE, error),
    };
    match read_directory(&conn).await {
        Ok(directory) => { let Ok(_guard)=mgr.generation_guard(generation).await else{return super::stale_paseo_result()};(StatusCode::OK,Json(directory)) },
        Err(error) => fail(StatusCode::BAD_GATEWAY, error),
    }
}

async fn read_directory(conn: &Connection) -> Result<Value, String> {
    let (mut hosts, workspaces, mut config) = tokio::try_join!(
        read(conn, paseo_proto::host_list(false)),
        read_workspaces(conn),
        read(conn, paseo_proto::get_daemon_config()),
    )?;
    let hosts = take_array(hosts.pointer_mut("/directory/hosts"), "directory.hosts")?;
    let config = config
        .pointer_mut("/config")
        .and_then(Value::as_object_mut)
        .ok_or("Paseo response is missing its daemon config")?;
    let profiles = match config.remove("agentProfiles") {
        Some(mut profiles) => take_array(Some(&mut profiles), "config.agentProfiles")?,
        None => Vec::new(),
    };
    Ok(json!({
        "success": true,
        "serverId": conn.server_info.server_id.as_deref(),
        "hosts": hosts,
        "workspaces": workspaces,
        "profiles": profiles,
    }))
}

async fn read(conn: &Connection, request: paseo_proto::PaseoRequestSpec) -> Result<Value, String> {
    conn.call(request, REQUEST_TIMEOUT)
        .await
        .map_err(|error| error.message)
}

async fn read_workspaces(conn: &Connection) -> Result<Vec<Value>, String> {
    let mut request = paseo_proto::workspace_list(false);
    let mut entries = Vec::new();
    let mut seen = HashSet::new();
    loop {
        let mut response = read(conn, request.clone()).await?;
        entries.extend(take_array(
            response.pointer_mut("/entries"),
            "workspaces.entries",
        )?);
        let page = &response["pageInfo"];
        if page["hasMore"] != true {
            return Ok(entries);
        }
        let cursor = page["nextCursor"]
            .as_str()
            .filter(|cursor| !cursor.is_empty())
            .ok_or("Paseo workspace response is missing its next cursor")?;
        if !seen.insert(cursor.to_owned()) {
            return Err("Paseo returned a repeated workspace cursor".into());
        }
        request
            .fields
            .insert("page".into(), json!({"limit": 200, "cursor": cursor}));
    }
}

fn take_array(field: Option<&mut Value>, name: &str) -> Result<Vec<Value>, String> {
    field
        .and_then(Value::as_array_mut)
        .map(std::mem::take)
        .ok_or_else(|| format!("Paseo response is missing its {name} array"))
}

pub(super) async fn change_host(
    State(mgr): State<PaseoConnectionManager>,
    Json(change): Json<ChangeHost>,
) -> Reply {
    let generation=mgr.operation_generation().await;
    let conn = match mgr
        .open_control_connection(change.runtime_id.as_deref())
        .await
    {
        Ok(conn) => conn,
        Err(error) => return fail(StatusCode::SERVICE_UNAVAILABLE, error),
    };
    let request = change.operation.native_request();
    let returns_host = request.request_type != "hosts.remove.request";
    let result=conn.call(request,REQUEST_TIMEOUT).await;
    let Ok(_guard)=mgr.generation_guard(generation).await else{return super::stale_paseo_result()};
    match result {
        Ok(mut response) if returns_host => {
            let host = response
                .pointer_mut("/host")
                .map(std::mem::take)
                .unwrap_or(Value::Null);
            if !host.is_object() {
                return fail(
                    StatusCode::BAD_GATEWAY,
                    "Paseo did not return the changed host",
                );
            }
            (StatusCode::OK, Json(json!({"success": true, "host": host})))
        }
        Ok(_) => (StatusCode::OK, Json(json!({"success": true}))),
        Err(error) => (
            StatusCode::BAD_GATEWAY,
            Json(json!({"success": false, "error": error.message, "outcome": error.outcome})),
        ),
    }
}

fn fail(status: StatusCode, error: impl Into<String>) -> Reply {
    (
        status,
        Json(json!({"success": false, "error": error.into()})),
    )
}

#[cfg(test)]
mod tests {
    use super::*;
    use axum::{
        Router,
        extract::ws::{Message, WebSocket, WebSocketUpgrade},
        routing::get,
    };
    use tokio::{net::TcpListener, task::JoinHandle};

    async fn mock_daemon(ws: WebSocketUpgrade) -> axum::response::Response {
        ws.on_upgrade(serve_native)
    }

    async fn serve_native(mut socket: WebSocket) {
        let Some(Ok(Message::Text(hello))) = socket.recv().await else {
            return;
        };
        assert_eq!(
            serde_json::from_str::<Value>(&hello).unwrap()["type"],
            "hello"
        );
        send(
            &mut socket,
            "status",
            json!({
                "status": "server_info",
                "serverId": "native-fixture",
                "features": {"providersSnapshot":true},
            }),
        )
        .await;
        while let Some(Ok(Message::Text(packet))) = socket.recv().await {
            let packet = serde_json::from_str::<Value>(&packet).unwrap();
            let message = &packet["message"];
            let id = &message["requestId"];
            let (kind, payload) = match message["type"].as_str().unwrap() {
                "hosts.list.request" => {
                    assert_eq!(message["observe"], false);
                    (
                        "hosts.list.response",
                        json!({
                            "requestId": id, "directory": {"hosts":[{"registrationId":"host-1"}]},
                        }),
                    )
                }
                "fetch_workspaces_request" => {
                    assert_eq!(message["includeBackground"], false);
                    let first = message["page"].is_null();
                    if !first {
                        assert_eq!(message["page"], json!({"limit":200,"cursor":"next"}));
                    }
                    (
                        "fetch_workspaces_response",
                        json!({
                            "requestId": id,
                            "entries":[{"id": if first {"workspace-1"} else {"workspace-2"}}],
                            "pageInfo":{"hasMore": first, "nextCursor": if first {Some("next")} else {None}},
                        }),
                    )
                }
                "get_daemon_config_request" => (
                    "get_daemon_config_response",
                    json!({
                        "requestId": id,
                        "config": {"agentProfiles":[{"id":"profile-1"}], "mcp":{"injectIntoAgents":true}},
                    }),
                ),
                "get_providers_snapshot_request" => (
                    "get_providers_snapshot_response",
                    json!({"requestId":id,"entries":[{"id":"codex","available":true,"models":[{"id":"fixture-model"}]}]}),
                ),
                "hosts.add.request" => {
                    assert_eq!(
                        message["input"],
                        json!({"connection":"ws://native","metadata":{"name":"value"}})
                    );
                    (
                        "hosts.add.response",
                        json!({"requestId":id,"host":{"registrationId":"host-2"}}),
                    )
                }
                "hosts.update.request" => {
                    assert_eq!(message["registrationId"], "host-2");
                    assert_eq!(
                        message["patch"],
                        json!({"label":null,"replaceIdentity":true})
                    );
                    (
                        "hosts.update.response",
                        json!({"requestId":id,"host":{"registrationId":"host-2","label":null}}),
                    )
                }
                "hosts.remove.request" if message["registrationId"] == "host-2" => {
                    ("hosts.remove.response", json!({"requestId":id}))
                }
                "hosts.remove.request" => (
                    "rpc_error",
                    json!({"requestId":id,"error":"registration unknown"}),
                ),
                kind => panic!("unexpected native request {kind}"),
            };
            send(&mut socket, kind, payload).await;
        }
    }

    async fn send(socket: &mut WebSocket, kind: &str, payload: Value) {
        socket
            .send(Message::Text(
                json!({
                    "type": "session", "message": {"type":kind,"payload":payload}
                })
                .to_string()
                .into(),
            ))
            .await
            .unwrap();
    }

    async fn listen(app: Router) -> (String, JoinHandle<()>) {
        let socket = TcpListener::bind(("127.0.0.1", 0)).await.unwrap();
        let addr = socket.local_addr().unwrap().to_string();
        (
            addr,
            tokio::spawn(async move { axum::serve(socket, app).await.unwrap() }),
        )
    }

    #[tokio::test]
    async fn native_directory_and_host_changes_use_the_existing_control_connection() {
        use super::super::{PaseoAuthMode, PaseoConnectionConfig, PaseoConnectionMode};
        let (native, daemon) = listen(Router::new().route("/ws", get(mock_daemon))).await;
        let home = tempfile::tempdir().unwrap();
        let cfg = PaseoConnectionConfig {
            mode: PaseoConnectionMode::Manual,
            auth_mode: PaseoAuthMode::None,
            endpoint: format!("ws://{native}/ws"),
            ..Default::default()
        };
        super::super::save_config(&home.path().join(super::super::CONFIG_FILENAME), &cfg).unwrap();
        let mgr = PaseoConnectionManager::new(home.path().to_path_buf(), None);
        let (bridge, server) = listen(mgr.routes()).await;
        let client = reqwest::Client::new();
        let base = format!("http://{bridge}/api/v2/paseo");
        let dir = client
            .get(format!("{base}/directory?runtimeId=test"))
            .send()
            .await
            .unwrap();
        assert_eq!(dir.status(), StatusCode::OK);
        let dir = dir.json::<Value>().await.unwrap();
        assert_eq!(
            dir,
            json!({
                "success":true, "serverId":"native-fixture",
                "hosts":[{"registrationId":"host-1"}],
                "workspaces":[{"id":"workspace-1"},{"id":"workspace-2"}],
                "profiles":[{"id":"profile-1"}],
            })
        );
        let provider = client
            .post(format!("{base}/prepare-team"))
            .json(&json!({"providerId":"codex"}))
            .send()
            .await
            .unwrap();
        assert_eq!(provider.status(), StatusCode::OK);
        let provider = provider.json::<Value>().await.unwrap();
        assert_eq!(provider["models"][0]["id"], "fixture-model");
        assert_eq!(provider["toolsInjected"], true);
        assert_eq!(provider["ready"], true);

        for (request, status, expected) in [
            (
                json!({"action":"add","runtimeId":"test","input":{"connection":"ws://native","metadata":{"name":"value"}}}),
                StatusCode::OK,
                json!({"success":true,"host":{"registrationId":"host-2"}}),
            ),
            (
                json!({"action":"update","registrationId":"host-2","patch":{"label":null,"replaceIdentity":true}}),
                StatusCode::OK,
                json!({"success":true,"host":{"registrationId":"host-2","label":null}}),
            ),
            (
                json!({"action":"remove","registrationId":"host-2"}),
                StatusCode::OK,
                json!({"success":true}),
            ),
            (
                json!({"action":"remove","registrationId":"not-registered"}),
                StatusCode::BAD_GATEWAY,
                json!({"success":false,"error":"registration unknown","outcome":"rejected"}),
            ),
        ] {
            let response = client
                .post(format!("{base}/hosts"))
                .json(&request)
                .send()
                .await
                .unwrap();
            assert_eq!(response.status(), status);
            assert_eq!(response.json::<Value>().await.unwrap(), expected);
        }
        daemon.abort();
        server.abort();
    }

    #[test]
    fn missing_and_malformed_list_payloads_are_not_reported_as_empty() {
        assert!(take_array(None, "hosts").is_err());
        assert!(take_array(Some(&mut json!({"id":"x"})), "hosts").is_err());
        assert!(
            take_array(Some(&mut json!([])), "hosts")
                .unwrap()
                .is_empty()
        );
    }
}
