use crate::{
    dsh_host::ws_client::{self, WsMessage, WsReader, WsWriter},
    paseo_host::{DaemonEndpoint, PaseoAuth},
    protocols::paseo::{self, PaseoRequestSpec},
    session_runtime::{
        driver::DriverError,
        store::SessionStore,
        types::{SessionAttachment, SessionKey},
    },
};
use base64::{Engine as _, engine::general_purpose::STANDARD};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use serde_json::{Value, json};
use std::{
    collections::{HashMap, HashSet},
    sync::{
        Arc, Mutex,
        atomic::{AtomicU64, Ordering},
    },
    time::Duration,
};
use tokio::sync::{Mutex as AsyncMutex, oneshot};

static NEXT_REQUEST: AtomicU64 = AtomicU64::new(1);
const HANDSHAKE_TIMEOUT: Duration = Duration::from_secs(12);
pub(crate) const REQUEST_TIMEOUT: Duration = Duration::from_secs(30);
const MAX_PENDING_REQUESTS: usize = 200;

type PendingRequests = Arc<Mutex<HashMap<String, PendingRequest>>>;

struct PendingRequest {
    expected: String,
    reply: Option<oneshot::Sender<Result<Value, DriverError>>>,
    // A live permission event wins over a timeline snapshot already in flight.
    touched_approvals: Option<HashSet<String>>,
}

impl PendingRequest {
    fn new(expected: String, reply: oneshot::Sender<Result<Value, DriverError>>) -> Self {
        Self {
            touched_approvals: (expected == "fetch_agent_timeline_response").then(HashSet::new),
            expected,
            reply: Some(reply),
        }
    }
}

#[derive(Debug, Clone, Default, Serialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct PaseoServerInfo {
    pub server_id: Option<String>,
    pub version: Option<String>,
    pub protocol_version: Option<u64>,
    pub features: Vec<String>,
    pub capabilities: Value,
    pub binary_chunking_v1: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct PaseoOwner {
    pub(super) runtime_id: String,
    server_id: Option<String>,
    execution_id: String,
    endpoint_hash: String,
    bridge_epoch: u64,
}

impl PaseoOwner {
    pub(super) fn same_origin(&self, other: &Self) -> bool {
        self.runtime_id == other.runtime_id && match (&self.server_id, &other.server_id) {
            (Some(a), Some(b)) => a == b,
            _ => self.execution_id == other.execution_id && self.endpoint_hash == other.endpoint_hash && self.bridge_epoch == other.bridge_epoch,
        }
    }
}

pub(crate) struct Connection {
    pub(super) owner: PaseoOwner,
    writer: Arc<AsyncMutex<WsWriter>>,
    pub(super) timeline: Arc<super::timeline::TimelineSync>,
    pub(super) queue_id: Option<String>,
    pub(super) queue_wakeup:Arc<tokio::sync::Notify>,
    pending: PendingRequests,
    reader_task: tokio::task::JoinHandle<()>,
    pub(super) execution_id: String,
    pub(super) binary_upload: bool,
    pub(crate) server_info: PaseoServerInfo,
}

fn operation_id() -> String {
    format!(
        "agclio-{}-{}-{}",
        std::process::id(),
        crate::session_runtime::types::now_ms(),
        NEXT_REQUEST.fetch_add(1, Ordering::Relaxed)
    )
}

fn unknown() -> DriverError {
    DriverError {
        outcome: Some("unknown"),
        ..DriverError::unavailable(
            "Paseo disconnected or timed out before acknowledging the request",
        )
    }
}

async fn read_json(
    reader: &mut WsReader,
    writer: &AsyncMutex<WsWriter>,
) -> std::io::Result<Option<Value>> {
    loop {
        match reader.next_message().await? {
            Some(WsMessage::Text(text)) => {
                if let Ok(msg) = serde_json::from_str(&text) {
                    return Ok(Some(msg));
                }
            }
            Some(WsMessage::Ping(bytes)) => writer.lock().await.send_pong(&bytes).await?,
            Some(WsMessage::Binary(_)) => (),
            None => return Ok(None),
        }
    }
}

impl Connection {
    pub(crate) async fn open(
        endpoint: DaemonEndpoint,
        store: Option<SessionStore>,
        key: Option<SessionKey>,
    ) -> Result<Self, DriverError> {
        tokio::time::timeout(HANDSHAKE_TIMEOUT, async move {
            let (writer, mut reader) = ws_client::connect(&endpoint.url, &[]).await
                .map_err(|err| DriverError::unavailable(format!("Could not connect to Paseo daemon: {err}")))?;
            let writer = Arc::new(AsyncMutex::new(writer));
            let mut hello = json!({
                "type": "hello", "clientId": operation_id(), "clientType": "mobile", "protocolVersion": 1,
                "capabilities": {"hello_rejection": true, "explicit_event_subscriptions": true, "selective_agent_timeline": true, "timeline_rewind_operations": true, "all_providers": true},
            });
            if let Some(obj) = hello.as_object_mut() {
                match endpoint.auth {
                    PaseoAuth::LocalCredential(token) => {
                        obj.insert("auth".into(), json!({"kind": "localCredential", "token": token}));
                    }
                    PaseoAuth::Password(password) => {
                        obj.insert("auth".into(), json!({"kind": "password", "password": password}));
                    }
                    PaseoAuth::None => {}
                }
            }
            writer.lock().await.send_text(&hello.to_string()).await
                .map_err(|_| DriverError::unavailable("Paseo handshake could not be sent"))?;
            let server_info = loop {
                let packet = read_json(&mut reader, &writer).await.ok().flatten()
                    .ok_or_else(|| DriverError::unavailable("Paseo closed before completing the handshake"))?;
                if packet["type"] == "hello.rejected" {
                    let reason = packet["reason"]
                        .as_str()
                        .or_else(|| packet["message"].as_str())
                        .unwrap_or("Paseo rejected the handshake");
                    let lower = reason.to_ascii_lowercase();
                    let is_auth_rejection = ["unauthorized", "revoked", "invalid_token", "invalid_credential", "forbidden", "auth"]
                        .iter()
                        .any(|needle| lower.contains(needle));
                    return Err(if is_auth_rejection {
                        DriverError {
                            outcome: Some("rejected"),
                            ..DriverError::conflict(reason.to_owned())
                        }
                    } else {
                        DriverError::unavailable(reason.to_owned())
                    });
                }
                let msg = &packet["message"];
                if packet["type"] == "session" && msg["type"] == "status" && msg["payload"]["status"] == "server_info" {
                    let payload = &msg["payload"];
                    let features = payload["features"]
                        .as_object()
                        .map(|map| {
                            map.iter()
                                .filter_map(|(k, v)| v.as_bool().filter(|enabled| *enabled).map(|_| k.clone()))
                                .collect::<Vec<_>>()
                        })
                        .unwrap_or_default();
                    let binary_chunking_v1 = payload["features"]["binaryChunkingV1"] == true;
                    break PaseoServerInfo {
                        server_id: payload["serverId"].as_str().map(str::to_owned),
                        version: payload["version"].as_str().map(str::to_owned),
                        protocol_version: payload["protocolVersion"].as_u64(),
                        features,
                        capabilities: payload["capabilities"].clone(),
                        binary_chunking_v1,
                    };
                }
            };
            let owner = PaseoOwner {
                runtime_id: endpoint.runtime_id.clone(), server_id: server_info.server_id.clone(),
                execution_id: endpoint.execution_id.clone(), endpoint_hash: hex::encode(Sha256::digest(endpoint.url.as_bytes())),
                bridge_epoch: store.as_ref().map_or(0, SessionStore::bridge_epoch),
            };
            if let (Some(store), Some(key)) = (&store, &key) {
                let expected = super::saved_owner(store, key).ok_or_else(|| DriverError::unavailable("Refresh the Paseo agent directory before opening this session"))?;
                if !expected.same_origin(&owner) { return Err(DriverError::conflict("Paseo session belongs to another daemon")); }
            }
            let binary_upload = server_info.binary_chunking_v1;
            let pending: PendingRequests = Arc::default();
            let reader_pending = pending.clone();
            let reader_writer = writer.clone();
            let timeline = Arc::new(super::timeline::TimelineSync::default());
            let reader_timeline = timeline.clone();
            let queue_id=if key.is_some()&&server_info.features.iter().any(|f|f=="agentMessageQueue"){Some(operation_id())}else{None};
            let reader_queue_id=queue_id.clone();let queue_wakeup=Arc::new(tokio::sync::Notify::new());let reader_queue_wakeup=queue_wakeup.clone();
            let reader_task = tokio::spawn(async move {
                while let Ok(Some(packet)) = read_json(&mut reader, &reader_writer).await {
                    if packet["type"] != "session" { continue; }
                    let msg = &packet["message"];
                    if let (Some(store), Some(key)) = (&store, &key) {
                        if let Some(id)=reader_queue_id.as_deref(){if super::queue::observe(store,key,id,msg){reader_queue_wakeup.notify_one();}}
                        if !reader_timeline.observe(store, key, msg) { super::project_daemon_message(store, key, msg); }
                    }
                    complete_request(&reader_pending, msg, store.as_ref().zip(key.as_ref()));
                }
                reader_pending.lock().unwrap().clear();
                reader_timeline.close();
                if let (Some(store),Some(key),Some(id))=(&store,&key,reader_queue_id.as_deref()){super::queue::invalidate(store,key,id);reader_queue_wakeup.notify_one();}
                if let (Some(store), Some(key)) = (&store, &key) {
                    use crate::session_runtime::types::{RunPhase, RunState, SessionDelta};
                    if let Some((approval_ids, non_terminal)) = store.inspect_snapshot(key, |snap| {
                        let ids = snap.pending_approvals.iter().map(|a| a.request_id.clone()).collect::<Vec<_>>();
                        let active = matches!(
                            snap.run_state.phase,
                            RunPhase::Starting
                                | RunPhase::Running
                                | RunPhase::WaitingApproval
                                | RunPhase::Cancelling
                        );
                        (ids, active)
                    }) {
                        for request_id in approval_ids {
                            store.apply_delta(key, SessionDelta::ApprovalResolved { request_id });
                        }
                        if non_terminal {
                            store.apply_delta(
                                key,
                                SessionDelta::RunStateChanged {
                                    run_state: RunState {
                                        phase: RunPhase::Error,
                                        active_turn_id: None,
                                        status_text: None,
                                        error: Some("Paseo daemon connection closed".to_owned()),
                                    },
                                },
                            );
                        }
                    }
                }
            });
            Ok(Self { writer, pending, reader_task, timeline, queue_id, queue_wakeup, execution_id: endpoint.execution_id, binary_upload, server_info, owner })
        }).await.unwrap_or_else(|_| Err(DriverError::unavailable("Paseo handshake timed out")))
    }

    pub(crate) fn live(&self) -> bool {
        !self.reader_task.is_finished()
    }

    pub(crate) async fn call(
        &self,
        spec: PaseoRequestSpec,
        timeout: Duration,
    ) -> Result<Value, DriverError> {
        self.exchange(spec, operation_id(), None, timeout).await
    }

    pub(super) async fn permission(
        &self,
        agent: &str,
        request_id: &str,
        response: Value,
    ) -> Result<Value, DriverError> {
        self.exchange(
            PaseoRequestSpec::new(
                "agent_permission_response",
                "permission_resolved",
                json!({"agentId":agent,"response": response})
                    .as_object()
                    .unwrap()
                    .clone(),
            ),
            request_id.to_owned(),
            None,
            REQUEST_TIMEOUT,
        )
        .await
    }

    pub(super) async fn upload(
        &self,
        attachment: &SessionAttachment,
    ) -> Result<Value, DriverError> {
        if !self.binary_upload {
            return Err(DriverError::not_implemented(
                "Paseo daemon does not support binary file uploads",
            ));
        }
        let data = STANDARD
            .decode(attachment.base64.as_deref().ok_or_else(|| {
                DriverError::bad_request("Paseo upload requires attachment content")
            })?)
            .map_err(|_| DriverError::bad_request("Invalid Paseo attachment content"))?;
        if data.len() > 50 * 1024 * 1024 {
            return Err(DriverError::bad_request("Paseo attachment exceeds 50 MiB"));
        }
        let id = operation_id();
        let mime = attachment
            .mime_type
            .as_deref()
            .unwrap_or("application/octet-stream");
        let modified = chrono::Utc::now().to_rfc3339();
        let header = json!({"fileName": attachment.name, "mime": mime, "size": data.len(), "modifiedAt": modified, "encoding": "binary"});
        let spec = PaseoRequestSpec::new("file.upload.request", "file.upload.response",
            json!({"fileName": attachment.name, "mimeType": mime, "size": data.len(), "modifiedAt": modified}).as_object().unwrap().clone());
        let reply = self
            .exchange(spec, id, Some((header, data)), Duration::from_secs(120))
            .await?;
        let file = &reply["file"];
        if file["type"] != "uploaded_file"
            || !file["path"].as_str().is_some_and(|path| !path.is_empty())
        {
            return Err(DriverError::internal(
                "Paseo returned an invalid upload reference",
            ));
        }
        Ok(file.clone())
    }

    async fn exchange(
        &self,
        spec: PaseoRequestSpec,
        id: String,
        binary: Option<(Value, Vec<u8>)>,
        timeout: Duration,
    ) -> Result<Value, DriverError> {
        let pending = &self.pending;
        let mut fields = spec.fields;
        fields.insert("type".into(), json!(spec.request_type));
        fields.insert("requestId".into(), json!(id));
        let (reply, response) = oneshot::channel();
        {
            let mut pending = pending.lock().unwrap();
            if pending.contains_key(&id) {
                return Err(DriverError::conflict("Paseo request is already pending"));
            }
            if pending.len() >= MAX_PENDING_REQUESTS {
                return Err(DriverError::unavailable("Paseo pending request limit reached"));
            }
            pending.insert(id.clone(), PendingRequest::new(spec.expected_response_type, reply));
        }
        let _guard = PendingGuard(pending, &id);
        tokio::time::timeout(timeout, async {
            let mut writer = self.writer.lock().await;
            if !self.live() {
                return Err(DriverError::unavailable("Paseo connection is closed"));
            }
            writer
                .send_text(&json!({"type":"session","message":fields}).to_string())
                .await
                .map_err(|_| unknown())?;
            if let Some((header, data)) = binary {
                let frame = |opcode, bytes: &[u8]| protocol_frame(opcode, &id, bytes);
                writer
                    .send_binary(&frame(0x10, header.to_string().as_bytes())?)
                    .await
                    .map_err(|_| unknown())?;
                for chunk in data.chunks(128 * 1024) {
                    writer
                        .send_binary(&frame(0x11, chunk)?)
                        .await
                        .map_err(|_| unknown())?;
                }
                writer
                    .send_binary(&frame(0x12, &[])?)
                    .await
                    .map_err(|_| unknown())?;
            }
            drop(writer);
            response.await.map_err(|_| unknown())?
        })
        .await
        .unwrap_or_else(|_| Err(unknown()))
    }
}

impl Drop for Connection {
    fn drop(&mut self) {
        self.reader_task.abort();
        self.timeline.close();
    }
}

struct PendingGuard<'a>(&'a PendingRequests, &'a str);

impl Drop for PendingGuard<'_> {
    fn drop(&mut self) {
        self.0.lock().unwrap().remove(self.1);
    }
}

fn protocol_frame(opcode: u8, id: &str, bytes: &[u8]) -> Result<Vec<u8>, DriverError> {
    paseo::encode_file_frame(opcode, id, bytes)
        .map_err(|error| DriverError::bad_request(error.to_string()))
}

fn complete_request(
    pending: &PendingRequests,
    msg: &Value,
    session: Option<(&SessionStore, &SessionKey)>,
) {
    let envelope = msg.get("payload").unwrap_or(msg);
    let event = &envelope["event"];
    let owner_matches = session.is_some_and(|(_, key)| envelope["agentId"] == key.conversation_id);
    let wire_kind = msg["type"].as_str().unwrap_or("");
    let (kind, payload, touched_id) = match (wire_kind, event["type"].as_str()) {
        ("agent_stream", Some("permission_requested")) => {
            ("", event, event["request"]["id"].as_str())
        }
        ("agent_stream", Some("permission_resolved")) => {
            ("permission_resolved", event, event["requestId"].as_str())
        }
        ("agent_permission_resolved", _) => {
            ("permission_resolved", envelope, envelope["requestId"].as_str())
        }
        _ => (wire_kind, envelope, None),
    };
    if (touched_id.is_some() || kind == "fetch_agent_timeline_response") && !owner_matches {
        return;
    }
    let mut guard = pending.lock().unwrap();
    if let Some(touched_id) = touched_id {
        for entry in guard.values_mut().filter_map(|request| request.touched_approvals.as_mut()) {
            entry.insert(touched_id.to_owned());
        }
    }
    let Some(id) = payload["requestId"].as_str() else { return; };
    let Some(request) = guard.get_mut(id) else { return; };
    if kind != request.expected && kind != "rpc_error" { return; }
    let Some(sender) = request.reply.take() else { return; };
    let touched = request.touched_approvals.take();
    drop(guard);
    let result = if kind == "rpc_error"
        || !payload["error"].is_null()
        || payload["success"] == false
        || payload["ok"] == false
    {
        let server_msg = payload["error"]["message"]
            .as_str()
            .or_else(|| payload["error"].as_str())
            .or_else(|| payload["message"].as_str())
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(|s| s.chars().take(512).collect::<String>())
            .unwrap_or_else(|| "Paseo rejected the native request".to_owned());
        Err(DriverError {
            outcome: Some("rejected"),
            ..DriverError::conflict(server_msg)
        })
    } else {
        Ok(payload.clone())
    };
    if let (Ok(reply), Some(touched), Some((store, key))) = (&result, touched, session) {
        // Still on this socket's reader, so newer live permission events cannot
        // interleave with the recovered snapshot.
        if reply["direction"] != "before" {
            super::reconcile_paseo_approvals(store, key, &reply["agent"], &touched);
        }
    }
    let _ = sender.send(result);
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn paseo_permission_is_confirmed_by_the_native_resolution_event() {
        let pending: PendingRequests = Arc::default();
        let (reply, mut response) = oneshot::channel();
        let store = SessionStore::new();
        let key = SessionKey::validated("default", crate::session_runtime::types::ProviderId::Paseo, "agent").unwrap();
        let session = Some((&store, &key));
        pending.lock().unwrap().insert(
            "permission-1".into(),
            PendingRequest::new("permission_resolved".into(), reply),
        );
        complete_request(
            &pending,
            &json!({"type":"unknown", "payload":{"requestId":"permission-1"}}),
            session,
        );
        complete_request(
            &pending,
            &json!({"type":"agent_permission_resolved","payload":{"agentId":"other","requestId":"permission-1"}}),
            session,
        );
        assert!(matches!(
            response.try_recv(),
            Err(oneshot::error::TryRecvError::Empty)
        ));
        complete_request(
            &pending,
            &json!({"type":"agent_stream","payload":{"agentId":"agent","event":{"type":"permission_resolved","requestId":"permission-1"}}}),
            session,
        );
        assert_eq!(
            response.try_recv().unwrap().unwrap()["requestId"],
            "permission-1"
        );
    }

    #[test]
    fn paseo_reconnect_restores_pending_without_resurrecting_a_live_resolution() {
        use crate::session_runtime::types::ProviderId;
        let pending: PendingRequests = Arc::default();
        let store = SessionStore::new();
        let key = SessionKey::validated("default", ProviderId::Paseo, "agent").unwrap();
        let session = Some((&store, &key));
        let (reply, mut response) = oneshot::channel();
        pending.lock().unwrap().insert(
            "fetch".into(),
            PendingRequest::new("fetch_agent_timeline_response".into(), reply),
        );
        for id in ["stale", "racing"] {
            super::super::project_daemon_message(&store, &key, &json!({
                "type":"agent_stream","payload":{"agentId":"agent","event":{
                    "type":"permission_requested","request":{"id":id,"kind":"tool"}
                }}
            }));
        }
        let resolved = json!({
            "type":"agent_permission_resolved","payload":{"agentId":"agent","requestId":"racing"}
        });
        super::super::project_daemon_message(&store, &key, &resolved);
        complete_request(&pending, &resolved, session);
        complete_request(&pending, &json!({
            "type":"fetch_agent_timeline_response","payload":{"agentId":"agent","requestId":"fetch","agent":{
                "id":"agent","pendingPermissions":[{"id":"racing"},{"id":"fresh","kind":"question","input":{"x":1}}]
            }}
        }), session);
        assert!(response.try_recv().unwrap().is_ok());
        let snap = store.snapshot(&key).unwrap();
        assert_eq!(snap.pending_approvals.len(), 1);
        assert_eq!(snap.pending_approvals[0].request_id, "fresh");
        assert_eq!(snap.pending_approvals[0].payload["input"], json!({"x":1}));
    }

    #[test]
    fn paseo_remote_rejection_is_not_a_successful_dispatch() {
        let pending: PendingRequests = Arc::default();
        let (reply, mut response) = oneshot::channel();
        pending.lock().unwrap().insert(
            "send-1".into(),
            PendingRequest::new("send_agent_message_response".into(), reply),
        );
        complete_request(
            &pending,
            &json!({"type":"rpc_error","payload":{"requestId":"send-1","error":{"message":"denied"}}}),
            None,
        );
        let err = response.try_recv().unwrap().unwrap_err();
        assert_eq!(err.outcome, Some("rejected"));
        assert!(err.message.contains("denied"));
    }
}
