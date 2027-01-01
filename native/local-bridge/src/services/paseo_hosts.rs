//! Control plane for Paseo desktop hosts (`/api/v2/paseo/hosts` and child routes).
//!
//! Persists paired desktop hosts under `{home_dir}/paseo-hosts.json` (owner-only),
//! manages persistent WebSocket sessions to Paseo daemons, and exposes workspace
//! queries for connected hosts.

use axum::{
    extract::{Path as AxumPath, State},
    http::StatusCode,
    response::IntoResponse,
    routing::{delete, get, post},
    Json, Router,
};
use futures_util::{SinkExt, StreamExt};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::{
    collections::HashMap,
    fs::{self, OpenOptions},
    io::Write,
    path::{Path, PathBuf},
    sync::{
        atomic::{AtomicU64, Ordering},
        Arc, Mutex,
    },
    time::{Duration, SystemTime, UNIX_EPOCH},
};
use tokio::{
    net::TcpStream,
    sync::{oneshot, Mutex as AsyncMutex, RwLock},
};
use tokio_tungstenite::{
    client_async,
    tungstenite::{client::IntoClientRequest, Message as WsMessage},
};
use url::Url;

const HOSTS_FILENAME: &str = "paseo-hosts.json";
const DEFAULT_PASEO_PORT: u16 = 6767;
const HANDSHAKE_TIMEOUT: Duration = Duration::from_secs(12);
const REQUEST_TIMEOUT: Duration = Duration::from_secs(20);

static NEXT_REQ_ID: AtomicU64 = AtomicU64::new(1);

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum PaseoHostPhase {
    Disconnected,
    Connecting,
    Connected,
    Error,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum PaseoSecurityMode {
    Protected,
    Direct,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PaseoHostSummary {
    pub id: String,
    pub label: String,
    pub endpoint: String,
    pub security_mode: PaseoSecurityMode,
    pub phase: PaseoHostPhase,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub hostname: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub daemon_version: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub server_id: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub last_error: Option<String>,
    pub added_at_ms: u64,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub last_connected_at_ms: Option<u64>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct StoredPaseoHost {
    id: String,
    label: String,
    endpoint: String,
    ws_url: String,
    security_mode: PaseoSecurityMode,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    password: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    hostname: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    daemon_version: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    server_id: Option<String>,
    added_at_ms: u64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    last_connected_at_ms: Option<u64>,
}

#[derive(Debug, Clone)]
struct RuntimeHostState {
    phase: PaseoHostPhase,
    last_error: Option<String>,
}

impl Default for RuntimeHostState {
    fn default() -> Self {
        Self {
            phase: PaseoHostPhase::Disconnected,
            last_error: None,
        }
    }
}

type PendingMap = Arc<Mutex<HashMap<String, (String, oneshot::Sender<Result<Value, String>>)>>>;
type WsSink = futures_util::stream::SplitSink<
    tokio_tungstenite::WebSocketStream<TcpStream>,
    WsMessage,
>;

struct ActiveSession {
    writer: Arc<AsyncMutex<WsSink>>,
    pending: PendingMap,
    reader_task: tokio::task::JoinHandle<()>,
}

impl ActiveSession {
    async fn send_rpc(
        &self,
        request_type: &str,
        expected_response_type: &str,
        mut fields: serde_json::Map<String, Value>,
    ) -> Result<Value, String> {
        let req_id = next_id("req");
        fields.insert("type".into(), Value::String(request_type.to_owned()));
        fields.insert("requestId".into(), Value::String(req_id.clone()));
        let envelope = json!({
            "type": "session",
            "message": Value::Object(fields),
        });
        let (tx, rx) = oneshot::channel();
        {
            let mut pending = self.pending.lock().unwrap_or_else(|e| e.into_inner());
            pending.insert(req_id.clone(), (expected_response_type.to_owned(), tx));
        }
        let send_res = self
            .writer
            .lock()
            .await
            .send(WsMessage::Text(envelope.to_string().into()))
            .await;
        if let Err(err) = send_res {
            self.pending
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .remove(&req_id);
            return Err(format!("Failed to send Paseo request: {err}"));
        }
        match tokio::time::timeout(REQUEST_TIMEOUT, rx).await {
            Ok(Ok(result)) => result,
            Ok(Err(_)) => Err("Paseo host disconnected before responding".to_owned()),
            Err(_) => {
                self.pending
                    .lock()
                    .unwrap_or_else(|e| e.into_inner())
                    .remove(&req_id);
                Err("Timed out waiting for Paseo host response".to_owned())
            }
        }
    }

    async fn close(self) {
        self.reader_task.abort();
        let _ = self.writer.lock().await.close().await;
        self.pending
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .clear();
    }
}

#[derive(Clone)]
pub struct PaseoHostsState {
    store_path: PathBuf,
    stored: Arc<RwLock<Vec<StoredPaseoHost>>>,
    runtime: Arc<RwLock<HashMap<String, RuntimeHostState>>>,
    sessions: Arc<AsyncMutex<HashMap<String, ActiveSession>>>,
}

impl PaseoHostsState {
    pub fn new(home_dir: PathBuf) -> Self {
        let store_path = home_dir.join(HOSTS_FILENAME);
        let initial = load_stored_hosts(&store_path);
        Self {
            store_path,
            stored: Arc::new(RwLock::new(initial)),
            runtime: Arc::new(RwLock::new(HashMap::new())),
            sessions: Arc::new(AsyncMutex::new(HashMap::new())),
        }
    }

    async fn summarize(&self, host: &StoredPaseoHost) -> PaseoHostSummary {
        let rt = self
            .runtime
            .read()
            .await
            .get(&host.id)
            .cloned()
            .unwrap_or_default();
        PaseoHostSummary {
            id: host.id.clone(),
            label: host.label.clone(),
            endpoint: host.endpoint.clone(),
            security_mode: host.security_mode,
            phase: rt.phase,
            hostname: host.hostname.clone(),
            daemon_version: host.daemon_version.clone(),
            server_id: host.server_id.clone(),
            last_error: rt.last_error,
            added_at_ms: host.added_at_ms,
            last_connected_at_ms: host.last_connected_at_ms,
        }
    }

    async fn list_summaries(&self) -> Vec<PaseoHostSummary> {
        let hosts = self.stored.read().await.clone();
        let rt_map = self.runtime.read().await.clone();
        hosts
            .into_iter()
            .map(|h| {
                let rt = rt_map.get(&h.id).cloned().unwrap_or_default();
                PaseoHostSummary {
                    id: h.id,
                    label: h.label,
                    endpoint: h.endpoint,
                    security_mode: h.security_mode,
                    phase: rt.phase,
                    hostname: h.hostname,
                    daemon_version: h.daemon_version,
                    server_id: h.server_id,
                    last_error: rt.last_error,
                    added_at_ms: h.added_at_ms,
                    last_connected_at_ms: h.last_connected_at_ms,
                }
            })
            .collect()
    }

    async fn set_runtime(&self, host_id: &str, phase: PaseoHostPhase, last_error: Option<String>) {
        self.runtime.write().await.insert(
            host_id.to_owned(),
            RuntimeHostState { phase, last_error },
        );
    }

    async fn persist_locked(&self, hosts: &[StoredPaseoHost]) -> Result<(), String> {
        save_stored_hosts(&self.store_path, hosts)
    }

    async fn connect_host_inner(&self, host_id: &str) -> Result<PaseoHostSummary, (StatusCode, String)> {
        let host = {
            let guard = self.stored.read().await;
            guard
                .iter()
                .find(|h| h.id == host_id)
                .cloned()
                .ok_or_else(|| (StatusCode::NOT_FOUND, "Paseo host not found".to_owned()))?
        };

        if let Some(prev) = self.sessions.lock().await.remove(host_id) {
            prev.close().await;
        }

        if host.security_mode == PaseoSecurityMode::Protected {
            let msg = "Noise_NK / relay pairing transport is not yet available in this local-bridge build; use a direct ws:// or host:6767 Paseo daemon address".to_owned();
            self.set_runtime(host_id, PaseoHostPhase::Error, Some(msg.clone()))
                .await;
            return Err((StatusCode::NOT_IMPLEMENTED, msg));
        }

        self.set_runtime(host_id, PaseoHostPhase::Connecting, None)
            .await;

        let connect_res = open_direct_ws_session(
            &host.ws_url,
            host.password.as_deref(),
            host.id.clone(),
            self.runtime.clone(),
        )
        .await;

        match connect_res {
            Ok((session, info)) => {
                self.sessions
                    .lock()
                    .await
                    .insert(host.id.clone(), session);
                let connected_at = now_ms();
                let updated = {
                    let mut guard = self.stored.write().await;
                    let target = guard
                        .iter_mut()
                        .find(|h| h.id == host_id)
                        .ok_or_else(|| (StatusCode::NOT_FOUND, "Paseo host removed during connect".to_owned()))?;
                    if info.hostname.is_some() {
                        target.hostname = info.hostname;
                    }
                    if info.daemon_version.is_some() {
                        target.daemon_version = info.daemon_version;
                    }
                    if info.server_id.is_some() {
                        target.server_id = info.server_id;
                    }
                    target.last_connected_at_ms = Some(connected_at);
                    let cloned = target.clone();
                    let _ = self.persist_locked(&guard).await;
                    cloned
                };
                self.set_runtime(host_id, PaseoHostPhase::Connected, None)
                    .await;
                Ok(self.summarize(&updated).await)
            }
            Err(err) => {
                self.set_runtime(host_id, PaseoHostPhase::Error, Some(err.clone()))
                    .await;
                Err((StatusCode::BAD_GATEWAY, err))
            }
        }
    }
}

struct ParsedPaseoInput {
    display_endpoint: String,
    ws_url: String,
    security_mode: PaseoSecurityMode,
    default_label: String,
}

fn parse_paseo_input(raw: &str) -> Result<ParsedPaseoInput, String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Err("Paseo host address or pairing link is required".to_owned());
    }

    if trimmed.starts_with("relay://")
        || trimmed.contains("#offer=")
        || trimmed.contains("#connect=")
    {
        let default_label = Url::parse(trimmed)
            .ok()
            .and_then(|u| u.host_str().map(str::to_owned))
            .unwrap_or_else(|| "Paseo Host".to_owned());
        return Ok(ParsedPaseoInput {
            display_endpoint: trimmed.to_owned(),
            ws_url: trimmed.to_owned(),
            security_mode: PaseoSecurityMode::Protected,
            default_label,
        });
    }

    let normalized = if trimmed.starts_with("ws://")
        || trimmed.starts_with("wss://")
        || trimmed.starts_with("http://")
        || trimmed.starts_with("https://")
    {
        trimmed.to_owned()
    } else if trimmed.contains(':') {
        format!("ws://{trimmed}")
    } else {
        format!("ws://{trimmed}:{DEFAULT_PASEO_PORT}")
    };

    let mut url = Url::parse(&normalized)
        .map_err(|_| "Invalid Paseo host address or URL".to_owned())?;
    let ws_scheme = match url.scheme() {
        "ws" | "http" => "ws",
        "wss" | "https" => "wss",
        other => return Err(format!("Unsupported Paseo scheme: {other}")),
    };
    let host = url
        .host_str()
        .map(str::to_owned)
        .ok_or_else(|| "Paseo host address is missing a hostname".to_owned())?;
    let port = url.port().unwrap_or(if ws_scheme == "wss" { 443 } else { DEFAULT_PASEO_PORT });
    let _ = url.set_scheme(ws_scheme);
    if url.port().is_none() && ws_scheme == "ws" {
        let _ = url.set_port(Some(DEFAULT_PASEO_PORT));
    }
    if url.path().is_empty() || url.path() == "/" {
        url.set_path("/ws");
    }

    Ok(ParsedPaseoInput {
        display_endpoint: format!("{host}:{port}"),
        ws_url: url.to_string(),
        security_mode: PaseoSecurityMode::Direct,
        default_label: host,
    })
}

struct HandshakeServerInfo {
    hostname: Option<String>,
    daemon_version: Option<String>,
    server_id: Option<String>,
}

async fn open_direct_ws_session(
    ws_url: &str,
    password: Option<&str>,
    host_id: String,
    runtime_states: Arc<RwLock<HashMap<String, RuntimeHostState>>>,
) -> Result<(ActiveSession, HandshakeServerInfo), String> {
    let url = Url::parse(ws_url).map_err(|e| format!("Invalid Paseo WS URL: {e}"))?;
    if url.scheme() != "ws" {
        return Err("Direct TLS (wss://) Paseo transport requires a ws:// endpoint on local-bridge".to_owned());
    }
    let host = url
        .host_str()
        .ok_or_else(|| "Paseo WS URL is missing host".to_owned())?;
    let port = url.port().unwrap_or(DEFAULT_PASEO_PORT);
    let addr = format!("{host}:{port}");

    let stream = tokio::time::timeout(HANDSHAKE_TIMEOUT, TcpStream::connect(&addr))
        .await
        .map_err(|_| format!("Timed out connecting to Paseo daemon at {addr}"))?
        .map_err(|e| format!("Could not connect to Paseo daemon at {addr}: {e}"))?;

    let req = ws_url
        .into_client_request()
        .map_err(|e| format!("Invalid Paseo WebSocket request: {e}"))?;
    let (ws_stream, _) = tokio::time::timeout(HANDSHAKE_TIMEOUT, client_async(req, stream))
        .await
        .map_err(|_| "Timed out during Paseo WebSocket upgrade".to_owned())?
        .map_err(|e| format!("Paseo WebSocket upgrade failed: {e}"))?;

    let (sink, mut stream_rx) = ws_stream.split();
    let writer = Arc::new(AsyncMutex::new(sink));

    let mut hello = json!({
        "type": "hello",
        "clientId": next_id("agclio"),
        "clientType": "mobile",
        "protocolVersion": 1,
        "capabilities": {
            "hello_rejection": true,
            "explicit_event_subscriptions": true,
            "all_providers": true
        }
    });
    if let (Some(pwd), Some(obj)) = (password.filter(|p| !p.is_empty()), hello.as_object_mut()) {
        obj.insert(
            "auth".into(),
            json!({ "kind": "password", "password": pwd }),
        );
    }

    writer
        .lock()
        .await
        .send(WsMessage::Text(hello.to_string().into()))
        .await
        .map_err(|e| format!("Failed to send Paseo hello handshake: {e}"))?;

    let info = tokio::time::timeout(HANDSHAKE_TIMEOUT, async {
        while let Some(frame) = stream_rx.next().await {
            match frame {
                Ok(WsMessage::Text(text)) => {
                    let Ok(packet) = serde_json::from_str::<Value>(&text) else {
                        continue;
                    };
                    if packet["type"] == "hello.rejected" {
                        let reason = packet["reason"]
                            .as_str()
                            .or_else(|| packet["message"].as_str())
                            .unwrap_or("Paseo rejected the handshake");
                        return Err(reason.to_owned());
                    }
                    let msg = &packet["message"];
                    if packet["type"] == "session"
                        && msg["type"] == "status"
                        && msg["payload"]["status"] == "server_info"
                    {
                        let payload = &msg["payload"];
                        return Ok(HandshakeServerInfo {
                            hostname: payload["hostname"].as_str().map(str::to_owned),
                            daemon_version: payload["version"].as_str().map(str::to_owned),
                            server_id: payload["serverId"].as_str().map(str::to_owned),
                        });
                    }
                }
                Ok(WsMessage::Ping(bytes)) => {
                    let _ = writer.lock().await.send(WsMessage::Pong(bytes)).await;
                }
                Ok(WsMessage::Close(_)) => {
                    return Err("Paseo closed before completing the handshake".to_owned());
                }
                Ok(_) => {}
                Err(err) => {
                    return Err(format!("Paseo handshake read error: {err}"));
                }
            }
        }
        Err("Paseo disconnected before completing the handshake".to_owned())
    })
    .await
    .map_err(|_| "Timed out waiting for Paseo server_info".to_owned())??;

    let pending: PendingMap = Arc::default();
    let reader_pending = pending.clone();
    let reader_writer = writer.clone();
    let reader_task = tokio::spawn(async move {
        while let Some(frame) = stream_rx.next().await {
            match frame {
                Ok(WsMessage::Text(text)) => {
                    let Ok(packet) = serde_json::from_str::<Value>(&text) else {
                        continue;
                    };
                    if packet["type"] != "session" {
                        continue;
                    }
                    let msg = &packet["message"];
                    let msg_type = msg["type"].as_str().unwrap_or_default();
                    let req_id = msg["requestId"]
                        .as_str()
                        .or_else(|| msg["payload"]["requestId"].as_str());
                    if let Some(id) = req_id {
                        let waiter = {
                            let mut map = reader_pending.lock().unwrap_or_else(|e| e.into_inner());
                            let matches = map
                                .get(id)
                                .is_some_and(|(expected, _)| expected == msg_type || msg_type == "error");
                            if matches {
                                map.remove(id)
                            } else {
                                None
                            }
                        };
                        if let Some((_, tx)) = waiter {
                            if msg_type == "error" {
                                let err_text = msg["error"]
                                    .as_str()
                                    .or_else(|| msg["message"].as_str())
                                    .unwrap_or("Paseo request failed")
                                    .to_owned();
                                let _ = tx.send(Err(err_text));
                            } else {
                                let payload = msg.get("payload").cloned().unwrap_or_else(|| msg.clone());
                                let _ = tx.send(Ok(payload));
                            }
                        }
                    }
                }
                Ok(WsMessage::Ping(bytes)) => {
                    let _ = reader_writer.lock().await.send(WsMessage::Pong(bytes)).await;
                }
                Ok(WsMessage::Close(_)) | Err(_) => break,
                Ok(_) => {}
            }
        }
        reader_pending
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .clear();
        let mut states = runtime_states.write().await;
        if let Some(entry) = states.get_mut(&host_id) {
            if entry.phase == PaseoHostPhase::Connected {
                entry.phase = PaseoHostPhase::Disconnected;
            }
        }
    });

    Ok((
        ActiveSession {
            writer,
            pending,
            reader_task,
        },
        info,
    ))
}

fn next_id(prefix: &str) -> String {
    format!(
        "{prefix}-{}-{}-{}",
        std::process::id(),
        now_ms(),
        NEXT_REQ_ID.fetch_add(1, Ordering::Relaxed)
    )
}

fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis() as u64
}

fn host_id_for_endpoint(canonical: &str) -> String {
    let digest = hex::encode(Sha256::digest(canonical.as_bytes()));
    format!("paseo-{}", &digest[..16])
}

fn load_stored_hosts(path: &Path) -> Vec<StoredPaseoHost> {
    let Ok(bytes) = fs::read(path) else {
        return Vec::new();
    };
    serde_json::from_slice(&bytes).unwrap_or_default()
}

fn save_stored_hosts(path: &Path, hosts: &[StoredPaseoHost]) -> Result<(), String> {
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent).map_err(|e| format!("Could not create Paseo hosts dir: {e}"))?;
    }
    let payload = serde_json::to_vec_pretty(hosts)
        .map_err(|e| format!("Could not serialize Paseo hosts: {e}"))?;
    let tmp = path.with_extension("json.tmp");
    let mut opts = OpenOptions::new();
    opts.create(true).write(true).truncate(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        opts.mode(0o600);
    }
    let mut file = opts
        .open(&tmp)
        .map_err(|e| format!("Could not write Paseo hosts temp file: {e}"))?;
    file.write_all(&payload)
        .and_then(|_| file.sync_all())
        .map_err(|e| format!("Could not flush Paseo hosts file: {e}"))?;
    fs::rename(&tmp, path).map_err(|e| format!("Could not commit Paseo hosts file: {e}"))?;
    Ok(())
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct PairRequest {
    input: String,
    #[serde(default)]
    label: Option<String>,
    #[serde(default)]
    password: Option<String>,
    #[serde(default = "default_true")]
    connect: bool,
}

fn default_true() -> bool {
    true
}

async fn list_hosts(State(state): State<PaseoHostsState>) -> impl IntoResponse {
    let hosts = state.list_summaries().await;
    Json(json!({ "hosts": hosts }))
}

async fn pair_host(
    State(state): State<PaseoHostsState>,
    Json(req): Json<PairRequest>,
) -> impl IntoResponse {
    let parsed = match parse_paseo_input(&req.input) {
        Ok(parsed) => parsed,
        Err(err) => {
            return (
                StatusCode::BAD_REQUEST,
                Json(json!({ "ok": false, "error": err })),
            );
        }
    };

    let id = host_id_for_endpoint(&parsed.ws_url);
    let label = req
        .label
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_owned)
        .unwrap_or(parsed.default_label);
    let password = req.password.filter(|p| !p.is_empty());

    let stored_entry = {
        let mut guard = state.stored.write().await;
        if let Some(existing) = guard.iter_mut().find(|h| h.id == id) {
            existing.label = label;
            existing.endpoint = parsed.display_endpoint;
            existing.ws_url = parsed.ws_url;
            existing.security_mode = parsed.security_mode;
            if password.is_some() {
                existing.password = password;
            }
            let cloned = existing.clone();
            if let Err(err) = state.persist_locked(&guard).await {
                return (
                    StatusCode::INTERNAL_SERVER_ERROR,
                    Json(json!({ "ok": false, "error": err })),
                );
            }
            cloned
        } else {
            let entry = StoredPaseoHost {
                id: id.clone(),
                label,
                endpoint: parsed.display_endpoint,
                ws_url: parsed.ws_url,
                security_mode: parsed.security_mode,
                password,
                hostname: None,
                daemon_version: None,
                server_id: None,
                added_at_ms: now_ms(),
                last_connected_at_ms: None,
            };
            guard.push(entry.clone());
            if let Err(err) = state.persist_locked(&guard).await {
                return (
                    StatusCode::INTERNAL_SERVER_ERROR,
                    Json(json!({ "ok": false, "error": err })),
                );
            }
            entry
        }
    };

    if req.connect {
        match state.connect_host_inner(&stored_entry.id).await {
            Ok(summary) => (
                StatusCode::OK,
                Json(json!({ "ok": true, "host": summary })),
            ),
            Err((status, err)) => {
                let summary = state.summarize(&stored_entry).await;
                (
                    status,
                    Json(json!({ "ok": false, "host": summary, "error": err })),
                )
            }
        }
    } else {
        let summary = state.summarize(&stored_entry).await;
        (
            StatusCode::OK,
            Json(json!({ "ok": true, "host": summary })),
        )
    }
}

async fn connect_host(
    State(state): State<PaseoHostsState>,
    AxumPath(host_id): AxumPath<String>,
) -> impl IntoResponse {
    match state.connect_host_inner(&host_id).await {
        Ok(summary) => (
            StatusCode::OK,
            Json(json!({ "ok": true, "host": summary })),
        ),
        Err((status, err)) => (
            status,
            Json(json!({ "ok": false, "error": err })),
        ),
    }
}

async fn disconnect_host(
    State(state): State<PaseoHostsState>,
    AxumPath(host_id): AxumPath<String>,
) -> impl IntoResponse {
    if let Some(session) = state.sessions.lock().await.remove(&host_id) {
        session.close().await;
    }
    state
        .set_runtime(&host_id, PaseoHostPhase::Disconnected, None)
        .await;
    let host = state
        .stored
        .read()
        .await
        .iter()
        .find(|h| h.id == host_id)
        .cloned();
    match host {
        Some(h) => {
            let summary = state.summarize(&h).await;
            (StatusCode::OK, Json(json!({ "ok": true, "host": summary })))
        }
        None => (
            StatusCode::NOT_FOUND,
            Json(json!({ "ok": false, "error": "Paseo host not found" })),
        ),
    }
}

async fn remove_host(
    State(state): State<PaseoHostsState>,
    AxumPath(host_id): AxumPath<String>,
) -> impl IntoResponse {
    if let Some(session) = state.sessions.lock().await.remove(&host_id) {
        session.close().await;
    }
    state.runtime.write().await.remove(&host_id);
    let removed = {
        let mut guard = state.stored.write().await;
        let before = guard.len();
        guard.retain(|h| h.id != host_id);
        let did_remove = guard.len() != before;
        if did_remove {
            if let Err(err) = state.persist_locked(&guard).await {
                return (
                    StatusCode::INTERNAL_SERVER_ERROR,
                    Json(json!({ "ok": false, "removed": false, "error": err })),
                );
            }
        }
        did_remove
    };
    (
        StatusCode::OK,
        Json(json!({ "ok": true, "removed": removed })),
    )
}

async fn list_workspaces(
    State(state): State<PaseoHostsState>,
    AxumPath(host_id): AxumPath<String>,
) -> impl IntoResponse {
    let result = {
        let guard = state.sessions.lock().await;
        let Some(session) = guard.get(&host_id) else {
            return (
                StatusCode::CONFLICT,
                Json(json!({ "ok": false, "error": "Paseo host is not connected" })),
            );
        };
        let mut fields = serde_json::Map::new();
        fields.insert("includeBackground".into(), Value::Bool(true));
        session
            .send_rpc(
                "fetch_workspaces_request",
                "fetch_workspaces_response",
                fields,
            )
            .await
    };
    match result {
        Ok(data) => (StatusCode::OK, Json(json!({ "ok": true, "data": data }))),
        Err(err) => (
            StatusCode::BAD_GATEWAY,
            Json(json!({ "ok": false, "error": err })),
        ),
    }
}

pub fn routes<S: Clone + Send + Sync + 'static>(home_dir: PathBuf) -> Router<S> {
    let state = PaseoHostsState::new(home_dir);
    Router::new()
        .route("/api/v2/paseo/hosts", get(list_hosts))
        .route("/api/v2/paseo/hosts/pair", post(pair_host))
        .route("/api/v2/paseo/hosts/{id}", delete(remove_host))
        .route("/api/v2/paseo/hosts/{id}/connect", post(connect_host))
        .route("/api/v2/paseo/hosts/{id}/disconnect", post(disconnect_host))
        .route("/api/v2/paseo/hosts/{id}/workspaces", get(list_workspaces))
        .with_state(state)
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio_tungstenite::accept_async;

    #[test]
    fn parse_input_supports_direct_host_and_protected_links() {
        let direct = parse_paseo_input("192.168.1.10:6767").unwrap();
        assert_eq!(direct.security_mode, PaseoSecurityMode::Direct);
        assert_eq!(direct.ws_url, "ws://192.168.1.10:6767/ws");
        assert_eq!(direct.display_endpoint, "192.168.1.10:6767");

        let bare = parse_paseo_input("macbook.local").unwrap();
        assert_eq!(bare.ws_url, "ws://macbook.local:6767/ws");
        assert_eq!(bare.display_endpoint, "macbook.local:6767");

        let offer = parse_paseo_input("https://paseo.app/#offer=abc123").unwrap();
        assert_eq!(offer.security_mode, PaseoSecurityMode::Protected);
    }

    #[tokio::test]
    async fn pair_connect_workspaces_disconnect_and_remove_against_mock_paseo_daemon() {
        let ws_listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let ws_addr = ws_listener.local_addr().unwrap();

        let daemon = tokio::spawn(async move {
            let (tcp, _) = ws_listener.accept().await.unwrap();
            let mut ws = accept_async(tcp).await.unwrap();
            let hello_frame = ws.next().await.unwrap().unwrap();
            let hello: Value = serde_json::from_str(hello_frame.to_text().unwrap()).unwrap();
            assert_eq!(hello["type"], "hello");
            assert_eq!(hello["auth"]["password"], "secret-pass");
            let server_info = json!({
                "type": "session",
                "message": {
                    "type": "status",
                    "payload": {
                        "status": "server_info",
                        "serverId": "srv-1",
                        "version": "0.9.4",
                        "hostname": "studio-mac"
                    }
                }
            });
            ws.send(WsMessage::Text(server_info.to_string().into()))
                .await
                .unwrap();

            if let Some(Ok(WsMessage::Text(req_text))) = ws.next().await {
                let req: Value = serde_json::from_str(&req_text).unwrap();
                let req_id = req["message"]["requestId"].as_str().unwrap().to_owned();
                let reply = json!({
                    "type": "session",
                    "message": {
                        "type": "fetch_workspaces_response",
                        "requestId": req_id,
                        "payload": {
                            "workspaces": [{ "id": "ws-1", "title": "Agclio" }]
                        }
                    }
                });
                ws.send(WsMessage::Text(reply.to_string().into()))
                    .await
                    .unwrap();
            }
            let _ = ws.next().await;
        });

        let temp = tempfile::tempdir().unwrap();
        let router = routes::<()>(temp.path().to_path_buf());
        let api_listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let api_addr = api_listener.local_addr().unwrap();
        let server = tokio::spawn(async move {
            axum::serve(api_listener, router).await.unwrap();
        });

        let client = reqwest::Client::builder().no_proxy().build().unwrap();
        let base = format!("http://{api_addr}");

        let pair_resp: Value = client
            .post(format!("{base}/api/v2/paseo/hosts/pair"))
            .json(&json!({
                "input": format!("127.0.0.1:{}", ws_addr.port()),
                "label": "Studio Mac",
                "password": "secret-pass",
                "connect": true
            }))
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        assert_eq!(pair_resp["ok"], true);
        assert_eq!(pair_resp["host"]["phase"], "connected");
        assert_eq!(pair_resp["host"]["hostname"], "studio-mac");
        assert_eq!(pair_resp["host"]["daemonVersion"], "0.9.4");
        let host_id = pair_resp["host"]["id"].as_str().unwrap().to_owned();

        let list_resp: Value = client
            .get(format!("{base}/api/v2/paseo/hosts"))
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        assert_eq!(list_resp["hosts"].as_array().unwrap().len(), 1);

        let ws_resp: Value = client
            .get(format!("{base}/api/v2/paseo/hosts/{host_id}/workspaces"))
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        assert_eq!(ws_resp["ok"], true);
        assert_eq!(ws_resp["data"]["workspaces"][0]["title"], "Agclio");

        let disc_resp: Value = client
            .post(format!("{base}/api/v2/paseo/hosts/{host_id}/disconnect"))
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        assert_eq!(disc_resp["ok"], true);
        assert_eq!(disc_resp["host"]["phase"], "disconnected");

        let rem_resp: Value = client
            .delete(format!("{base}/api/v2/paseo/hosts/{host_id}"))
            .send()
            .await
            .unwrap()
            .json()
            .await
            .unwrap();
        assert_eq!(rem_resp["ok"], true);
        assert_eq!(rem_resp["removed"], true);

        server.abort();
        daemon.abort();
    }
}
