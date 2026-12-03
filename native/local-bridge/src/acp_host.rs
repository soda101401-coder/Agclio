//! Android ACP connections use Runtime Core's owned stdio supervisor.
use crate::{
    runtime_stdio::{confirm_failed_start_cleanup, fresh_execution_record, launch_runtime, seal_failed_unstarted, terminate},
    wait_for_shutdown,
};
use axum::{
    Router,
    extract::{
        State,
        ws::{CloseFrame, Message, WebSocket, WebSocketUpgrade, close_code},
    },
    http::StatusCode,
    response::{IntoResponse, Response},
    routing::get,
};
use futures_util::{SinkExt, StreamExt};
use serde::Deserialize;
use serde_json::{Value, json};
use std::{collections::BTreeMap, io, path::PathBuf, sync::Arc, time::Duration};
use tokio::{
    io::{AsyncBufReadExt, AsyncWriteExt, BufReader},
    sync::{Notify, RwLock, mpsc, watch},
    time::timeout,
};

const LAUNCH_LIMIT: usize = 256 * 1024;
const MESSAGE_LIMIT: usize = 32 * 1024 * 1024;
const ACP_VERSION: u64 = 1;
const SETUP_PREFIX: &str = "AGCLIO_ACP_SETUP ";
const READY_ACK: &str = "AGCLIO_ACP_READY";

#[derive(Clone)]
pub(crate) struct Host {
    core: PathBuf,
    shutdown: watch::Receiver<bool>,
    active: Arc<RwLock<()>>,
    connections: Arc<std::sync::Mutex<BTreeMap<String, Connection>>>,
    released: Arc<Notify>,
}

struct Connection {
    runtime_id: Option<String>,
    phase: &'static str,
    modifies_account: bool,
    shared_workspace: Option<PathBuf>,
}

#[derive(Deserialize)]
struct Launch {
    argv: Vec<String>,
    cwd: PathBuf,
    env: BTreeMap<String, String>,
    execution_id: String,
    runtime_id: Option<String>,
    #[serde(default)]
    account_action: Option<AccountAction>,
    shared_workspace: Option<PathBuf>,
    #[serde(default)]
    ready_ack: bool,
}

impl Launch {
    fn normalize_shared_workspace(&mut self) -> io::Result<()> {
        let Some(workspace) = self.shared_workspace.as_mut() else { return Ok(()); };
        if self.account_action.is_some() || self.runtime_id.as_deref().is_none_or(str::is_empty) {
            return Err(io::Error::other("ACP shared connection requires a runtime scope"));
        }
        if !workspace.as_os_str().is_empty() {
            if !workspace.is_absolute() {
                return Err(io::Error::other("ACP shared workspace must be absolute"));
            }
            *workspace = workspace.canonicalize()?;
            if !workspace.is_dir() {
                return Err(io::Error::other("ACP shared workspace is unavailable"));
            }
        }
        Ok(())
    }
}

#[derive(Clone, Copy, Deserialize)]
#[serde(rename_all = "snake_case")]
enum AccountAction {
    Probe,
    Status,
    Login,
    Logout,
}

impl Host {
    pub(crate) fn new(core: PathBuf, shutdown: watch::Receiver<bool>) -> Self {
        Self { core, shutdown, active: Arc::default(), connections: Arc::default(), released: Arc::default() }
    }

    pub(crate) fn routes<S: Clone + Send + Sync + 'static>(&self) -> Router<S> {
        Router::new().route("/api/local/acp/socket", get(upgrade)).with_state(self.clone())
    }

    pub(crate) fn snapshot(&self) -> Value {
        let connections = self.connections.lock().unwrap();
        let instances: Vec<_> = connections.iter().map(|(id, connection)| json!({
            "executionId": id, "runtimeId": connection.runtime_id,
            "phase": connection.phase
        })).collect();
        json!({"success": true, "instances": instances})
    }

    fn admit(&self, plan: &Launch) -> io::Result<()> {
        let mut connections = self.connections.lock().unwrap();
        if connections.contains_key(&plan.execution_id) {
            return Err(io::Error::new(io::ErrorKind::AlreadyExists, "ACP execution already admitted"));
        }
        if plan.shared_workspace.is_some() {
            if let Some(owner) = connections.values().find(|connection|
                connection.runtime_id == plan.runtime_id && connection.shared_workspace == plan.shared_workspace)
            {
                return Err(if owner.phase == "failed" {
                    io::Error::other("Previous shared ACP connection cleanup is unconfirmed")
                } else {
                    io::Error::new(io::ErrorKind::WouldBlock, "Shared ACP connection already active")
                });
            }
        }
        let modifies_account = matches!(plan.account_action, Some(AccountAction::Login | AccountAction::Logout));
        if modifies_account && connections.values().any(|connection|
            connection.modifies_account && connection.runtime_id == plan.runtime_id
        ) {
            return Err(io::Error::other("ACP account operation already active in this runtime"));
        }
        connections.insert(plan.execution_id.clone(), Connection {
            runtime_id: plan.runtime_id.clone(),
            phase: "starting",
            modifies_account,
            shared_workspace: plan.shared_workspace.clone(),
        });
        Ok(())
    }

    async fn wait_for_admission(&self, plan: &Launch) -> io::Result<()> {
        let pending = async {
            loop {
                let released = self.released.notified();
                tokio::pin!(released);
                // Subscribe before admission to avoid missing a concurrent release.
                released.as_mut().enable();
                match self.admit(plan) {
                    Err(error) if error.kind() == io::ErrorKind::WouldBlock => released.await,
                    result => return result,
                }
            }
        };
        timeout(Duration::from_secs(4), pending).await
            .map_err(|_| io::Error::other("Previous shared ACP connection is still active"))?
    }

    fn remove(&self, id: &str) {
        let removed = self.connections.lock().unwrap().remove(id);
        if removed.is_some() { self.released.notify_waiters(); }
    }

    fn set_phase(&self, id: &str, phase: &'static str) {
        if let Some(connection) = self.connections.lock().unwrap().get_mut(id) {
            connection.phase = phase;
        }
    }

    fn finish(&self, id: &str, exit: Option<&std::process::ExitStatus>) -> bool {
        let confirmed = exit.and_then(|status| status.code()).is_some_and(|code| code != 125);
        if confirmed {
            self.remove(id);
        } else {
            self.set_phase(id, "failed");
            self.released.notify_waiters();
        }
        confirmed
    }

    pub(crate) async fn wait_idle(&self) -> io::Result<()> {
        let _idle = self.active.write().await;
        if !self.connections.lock().unwrap().is_empty() {
            return Err(io::Error::other("ACP process cleanup not confirmed"));
        }
        Ok(())
    }
}

async fn upgrade(State(host): State<Host>, ws: WebSocketUpgrade) -> Response {
    let Ok(guard) = host.active.clone().try_read_owned() else {
        return StatusCode::SERVICE_UNAVAILABLE.into_response();
    };
    if *host.shutdown.borrow() { return StatusCode::SERVICE_UNAVAILABLE.into_response(); }
    ws.max_message_size(MESSAGE_LIMIT).max_frame_size(MESSAGE_LIMIT).on_upgrade(move |socket| async move {
        let _guard = guard;
        serve(host, socket).await;
    })
}

async fn serve(host: Host, mut socket: WebSocket) {
    let initial = tokio::select! {
        received = timeout(Duration::from_secs(10), socket.recv()) => received.ok().flatten(),
        _ = wait_for_shutdown(host.shutdown.clone()) => None,
    };
    let Some(Ok(Message::Text(plan))) = initial else { return };
    let launched = async {
        if plan.len() > LAUNCH_LIMIT {
            return Err(io::Error::other("ACP launch plan too large"));
        }
        let mut plan: Launch = serde_json::from_str(plan.as_str()).map_err(io::Error::other)?;
        let admission = async {
            plan.normalize_shared_workspace()?;
            if !plan.ready_ack || plan.shared_workspace.is_none() {
                return host.admit(&plan);
            }
            tokio::select! {
                biased;
                _ = wait_for_shutdown(host.shutdown.clone()) => Err(io::Error::other("Bridge stopping")),
                _ = async {
                    while matches!(socket.recv().await, Some(Ok(Message::Ping(_) | Message::Pong(_)))) {}
                } => Err(io::Error::other("ACP connection closed before admission")),
                result = host.wait_for_admission(&plan) => result,
            }
        }.await;
        if let Err(error) = admission {
            if error.kind() != io::ErrorKind::AlreadyExists {
                seal_failed_unstarted(&host.core, &plan.execution_id).await;
            }
            return Err(error);
        }
        let mut started_supervisor = false;
        let result = async {
            let record = fresh_execution_record(&plan.execution_id)?;
            let frame = serde_json::to_vec(&json!({"argv": plan.argv, "env": plan.env, "owned_tree": true}))
                .map_err(io::Error::other)?;
            if frame.len() > LAUNCH_LIMIT || *host.shutdown.borrow() {
                return Err(io::Error::other("ACP launch plan unavailable"));
            }
            started_supervisor = true;
            let child = launch_runtime(&host.core, &plan.cwd, &frame, Some(&record)).await?;
            host.set_phase(&plan.execution_id, "live");
            Ok::<_, io::Error>((child, plan.account_action, plan.execution_id.clone(), plan.ready_ack))
        }.await;
        if result.is_err() {
            if !started_supervisor {
                seal_failed_unstarted(&host.core, &plan.execution_id).await;
                host.remove(&plan.execution_id);
            } else if confirm_failed_start_cleanup(&host.core, &plan.execution_id).await {
                host.remove(&plan.execution_id);
            } else {
                host.finish(&plan.execution_id, None);
            }
        }
        result
    }.await;
    let ((mut child, mut stdin, stdout, stderr), account_action, execution_id, ready_ack) = match launched {
        Ok(child) => child,
        Err(error) => {
            let _ = timeout(Duration::from_secs(1), socket.send(Message::Close(Some(CloseFrame {
                code: close_code::ERROR,
                reason: close_reason(&format!("ACP launch failed: {error}")).into(),
            })))).await;
            return;
        }
    };

    if ready_ack && !matches!(
        timeout(Duration::from_secs(2), socket.send(Message::Text(READY_ACK.into()))).await, Ok(Ok(()))
    ) {
        host.set_phase(&execution_id, "stopping");
        drop(stdin);
        let exit = terminate(&mut child).await.ok();
        host.finish(&execution_id, exit.as_ref());
        return;
    }

    if let Some(action) = account_action {
        let (mut sender, mut receiver) = socket.split();
        let mut stderr = BufReader::new(stderr).split(b'\n');
        let mut diagnostics_open = true;
        let result = {
            let account = native_account(action, &mut stdin, stdout);
            tokio::pin!(account);
            loop {
                tokio::select! {
                    result = &mut account => break Some(result),
                    line = stderr.next_segment(), if diagnostics_open => {
                        match line {
                            Ok(Some(line)) => {
                                if !matches!(timeout(Duration::from_secs(2),
                                    sender.send(Message::Binary(line.into()))).await, Ok(Ok(()))) {
                                    break None;
                                }
                            }
                            _ => diagnostics_open = false,
                        }
                    }
                    message = receiver.next() => {
                        if !matches!(message, Some(Ok(Message::Ping(_) | Message::Pong(_)))) { break None; }
                    }
                    _ = wait_for_shutdown(host.shutdown.clone()) => break None,
                }
            }
        };
        if let Some(result) = result {
            let value = match result {
                Ok(value) => value,
                Err(error) => json!({"error": error.to_string()}),
            };
            let _ = timeout(Duration::from_secs(1), sender.send(Message::Text(value.to_string().into()))).await;
        }
        host.set_phase(&execution_id, "stopping");
        drop(stdin);
        let exit = terminate(&mut child).await.ok();
        let confirmed = host.finish(&execution_id, exit.as_ref());
        let close = if confirmed { None } else { Some(CloseFrame {
            code: close_code::ERROR, reason: "ACP process cleanup not confirmed".into(),
        }) };
        let _ = timeout(Duration::from_secs(1), sender.send(Message::Close(close))).await;
        return;
    }

    let (mut sender, mut receiver) = socket.split();
    let setup = std::sync::Mutex::new(NativeSetup::default());
    let (setup_errors, mut setup_replies) = mpsc::channel(8);
    let exit = {
        let write = async {
            while let Some(Ok(message)) = receiver.next().await {
                match message {
                    Message::Text(line) => {
                        let prepared = if let Some(payload) = line.strip_prefix(SETUP_PREFIX) {
                            let request: Value = serde_json::from_str(payload).map_err(io::Error::other)?;
                            let id = request["id"].as_u64().ok_or_else(|| io::Error::other("Missing ACP setup request ID"))?;
                            let operation = setup.lock().unwrap().prepare(id, request);
                            match operation {
                                Ok(prepared) => Some(prepared),
                                Err(error) => {
                                    let reply = json!({"jsonrpc":"2.0","id":id,
                                        "error":{"code":-32603,"message":error.to_string()}});
                                    setup_errors.send(reply.to_string()).await.map_err(io::Error::other)?;
                                    continue;
                                }
                            }
                        } else { None };
                        let bytes = prepared.as_deref().unwrap_or(line.as_bytes());
                        timeout(Duration::from_secs(30), async {
                            stdin.write_all(bytes).await?;
                            stdin.write_all(b"\n").await
                        }).await??;
                    }
                    Message::Close(_) => break,
                    _ => {}
                }
            }
            Ok::<(), io::Error>(())
        };
        let relay = async {
            let mut stdout = stdout.lines();
            let mut stderr = BufReader::new(stderr).split(b'\n');
            let mut diagnostics_open = true;
            loop {
                let message = tokio::select! {
                    Some(reply) = setup_replies.recv() => Message::Text(reply.into()),
                    line = stdout.next_line() => match line? {
                        Some(line) => {
                            setup.lock().unwrap().observe(&line);
                            Message::Text(line.into())
                        }
                        None => break,
                    },
                    line = stderr.next_segment(), if diagnostics_open => match line? {
                        Some(line) => Message::Binary(line.into()),
                        None => { diagnostics_open = false; continue; },
                    },
                };
                sender.send(message).await.map_err(io::Error::other)?;
            }
            Ok::<(), io::Error>(())
        };
        tokio::pin!(relay);
        tokio::select! {
            status = child.wait() => {
                // A descendant can keep the pipes open after exit. Drain final
                // messages briefly without letting it retain the connection.
                let _ = timeout(Duration::from_secs(2), &mut relay).await;
                status.ok()
            },
            result = &mut relay => {
                if result.is_ok() {
                    timeout(Duration::from_millis(750), child.wait()).await.ok().and_then(Result::ok)
                } else {
                    None
                }
            },
            _ = write => None,
            _ = wait_for_shutdown(host.shutdown.clone()) => None,
        }
    };
    host.set_phase(&execution_id, "stopping");
    drop(stdin);
    let exit = match exit {
        Some(exit) => Some(exit),
        None => terminate(&mut child).await.ok(),
    };
    let confirmed = host.finish(&execution_id, exit.as_ref());
    let reason = if confirmed {
        format!("ACP CLI exited (code {})", exit.and_then(|exit| exit.code()).unwrap_or_default())
    } else {
        "ACP process cleanup not confirmed".into()
    };
    let _ = timeout(Duration::from_secs(1), sender.send(Message::Close(Some(CloseFrame {
        code: if confirmed { close_code::NORMAL } else { close_code::ERROR },
        reason: reason.into(),
    })))).await;
}


#[derive(Clone, Copy)]
enum SetupRequest {
    Initialize,
    Session,
}

#[derive(Default)]
struct NativeSetup {
    pending: Option<(u64, SetupRequest)>,
    ready: bool,
    restore_method: Option<&'static str>,
}

fn initialization_params(capabilities: Value) -> Value {
    json!({"protocolVersion": ACP_VERSION, "clientCapabilities": capabilities})
}

impl NativeSetup {
    fn prepare(&mut self, id: u64, mut request: Value) -> io::Result<Vec<u8>> {
        if self.pending.is_some() {
            return Err(io::Error::other("ACP connection setup already active"));
        }
        let operation = match request["method"].as_str() {
            Some("initialize") if !self.ready => {
                let capabilities = request["params"]["clientCapabilities"].take();
                request["params"] = initialization_params(capabilities);
                SetupRequest::Initialize
            }
            Some("session/new") if self.ready => SetupRequest::Session,
            Some("session/restore") if self.ready => {
                let method = self.restore_method.ok_or_else(|| io::Error::other("ACP agent cannot restore sessions"))?;
                request["method"] = json!(method);
                SetupRequest::Session
            }
            _ => return Err(io::Error::other("Invalid ACP setup operation for this connection")),
        };
        let frame = serde_json::to_vec(&request).map_err(io::Error::other)?;
        self.pending = Some((id, operation));
        Ok(frame)
    }

    // Update the connection at the native response boundary, without
    // consuming or reordering any reply, notification or provider request.
    fn observe(&mut self, line: &str) {
        let Some((id, operation)) = self.pending else { return; };
        let Ok(message) = serde_json::from_str::<Value>(line) else { return; };
        if message["id"].as_u64() != Some(id) || message.get("method").is_some() {
            return;
        }
        self.pending = None;
        if matches!(operation, SetupRequest::Initialize) &&
            message.get("error").is_none() && message["result"]["protocolVersion"].as_u64() == Some(ACP_VERSION)
        {
            self.ready = true;
            let capabilities = &message["result"]["agentCapabilities"];
            self.restore_method = if capabilities["loadSession"] == true {
                Some("session/load")
            } else if capabilities["sessionCapabilities"]["resume"].is_object() {
                Some("session/resume")
            } else { None };
        }
    }
}

// WebSocket close frames allow 123 UTF-8 bytes for the reason.
fn close_reason(reason: &str) -> String {
    let mut end = reason.len().min(123);
    while !reason.is_char_boundary(end) { end -= 1; }
    reason[..end].to_owned()
}

// Account-only ACP calls use the same owned stdio connection. No chat session
// is created, and no account or token is read from application storage.
async fn account_rpc<W, R>(input: &mut W, output: &mut tokio::io::Lines<R>, id: u64,
    method: &str, params: Value) -> io::Result<Value>
where W: tokio::io::AsyncWrite + Unpin, R: tokio::io::AsyncBufRead + Unpin {
    let mut message = serde_json::to_vec(&json!({"jsonrpc": "2.0", "id": id, "method": method, "params": params}))
        .map_err(io::Error::other)?;
    message.push(b'\n');
    input.write_all(&message).await?;
    input.flush().await?;
    while let Some(line) = output.next_line().await? {
        let value: Value = serde_json::from_str(&line).map_err(io::Error::other)?;
        if value.get("method").is_some() {
            if let Some(request_id) = value.get("id") {
                let reply = if value["method"] == "session/request_permission" {
                    json!({"jsonrpc": "2.0", "id": request_id, "result": {"outcome": {"outcome": "cancelled"}}})
                } else {
                    json!({"jsonrpc": "2.0", "id": request_id,
                        "error": {"code": -32601, "message": "Unsupported account-only client request"}})
                };
                let mut response = serde_json::to_vec(&reply).map_err(io::Error::other)?;
                response.push(b'\n');
                input.write_all(&response).await?;
                input.flush().await?;
            }
            continue;
        }
        if value["id"] == id {
            if value.get("result").is_none() && value.get("error").is_none() {
                return Err(io::Error::other("ACP CLI did not return an RPC result"));
            }
            return Ok(value);
        }
    }
    Err(io::Error::other("ACP CLI closed before returning the account result"))
}

async fn native_account<W, R>(action: AccountAction, input: &mut W, output: R) -> io::Result<Value>
where W: tokio::io::AsyncWrite + Unpin, R: tokio::io::AsyncBufRead + Unpin {
    let mut output = output.lines();
    let init = timeout(Duration::from_secs(30), account_rpc(input, &mut output, 1,
        "initialize", initialization_params(json!({})))).await.map_err(io::Error::other)??;
    if let Some(error) = init.get("error") { return Ok(json!({"nativeError": error})); }
    let initialization = &init["result"];
    if initialization["protocolVersion"].as_u64() != Some(ACP_VERSION) {
        return Err(io::Error::other("Unsupported ACP version"));
    }
    let auth = &initialization["agentCapabilities"]["auth"];
    let mut status_id = 2;
    match action {
        AccountAction::Probe | AccountAction::Status => {}
        AccountAction::Login => {
            let offered = initialization["authMethods"].as_array().is_some_and(|methods|
                methods.iter().any(|method| method["id"] == "oauth-personal"
                    && (method.get("type").is_none() || method["type"] == "agent")));
            if !offered { return Err(io::Error::other("ACP agent does not advertise oauth-personal")); }
            let reply = account_rpc(input, &mut output, 2, "authenticate", json!({"methodId": "oauth-personal"})).await?;
            if let Some(error) = reply.get("error") { return Ok(json!({"nativeError": error})); }
            status_id = 3;
        }
        AccountAction::Logout => {
            if !auth["logout"].is_object() { return Err(io::Error::other("ACP agent does not advertise logout")); }
            let reply = timeout(Duration::from_secs(30), account_rpc(input, &mut output, 2, "logout", json!({}))).await.map_err(io::Error::other)??;
            if let Some(error) = reply.get("error") { return Ok(json!({"nativeError": error})); }
            status_id = 3;
        }
    }
    let status = if auth["status"].is_object() {
        match timeout(Duration::from_secs(5), account_rpc(input, &mut output, status_id, "auth/status", json!({}))).await {
            Ok(Ok(reply)) if reply.get("error").is_none() => {
                if matches!(action, AccountAction::Probe) && !reply["result"].is_object() {
                    return Err(io::Error::other("Expected a JSON object from auth/status"));
                }
                reply["result"].clone()
            }
            Ok(Ok(reply)) if matches!(action, AccountAction::Probe) || reply["error"]["code"] == -32601 => Value::Null,
            Ok(Ok(reply)) => return Ok(json!({"initialization": initialization, "statusError": reply["error"]})),
            Ok(Err(error)) if matches!(action, AccountAction::Probe) => return Err(error),
            Ok(Err(error)) => return Ok(json!({"initialization": initialization, "statusError": error.to_string()})),
            Err(error) if matches!(action, AccountAction::Probe) => return Err(io::Error::other(error)),
            Err(error) => return Ok(json!({"initialization": initialization, "statusError": error.to_string()})),
        }
    } else { Value::Null };
    Ok(json!({"initialization": initialization, "authentication": status}))
}


#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn native_setup_negotiates_and_restores_without_replacing_session_parameters() {
        for (capabilities, method) in [
            (json!({"loadSession":true,"sessionCapabilities":{"resume":{}}}), Some("session/load")),
            (json!({"sessionCapabilities":{"resume":{}}}), Some("session/resume")),
            (json!({"sessionCapabilities":{"resume":true}}), None),
        ] {
            let mut state = NativeSetup::default();
            let init = state.prepare(1, json!({"id":1,"method":"initialize",
                "params":{"clientCapabilities":{"terminal":true,"elicitation":{"form":{}}}}})).unwrap();
            let init: Value = serde_json::from_slice(&init).unwrap();
            assert_eq!(init["params"]["protocolVersion"], 1);
            assert_eq!(init["params"]["clientCapabilities"]["elicitation"], json!({"form":{}}));

            let params = json!({"sessionId":"existing","cwd":"/root","mcpServers":[],"_meta":{"example":true}});
            let restore = json!({"id":2,"method":"session/restore","params":params});
            state.observe(r#"{"id":1,"method":"session/request_permission","params":{}}"#);
            assert!(state.prepare(2, restore.clone()).is_err());
            state.observe(&json!({"id":1,"result":{"protocolVersion":1,"agentCapabilities":capabilities}}).to_string());
            if let Some(method) = method {
                let reply = state.prepare(2, restore.clone()).unwrap();
                let reply: Value = serde_json::from_slice(&reply).unwrap();
                assert_eq!(reply["method"], method);
                assert_eq!(reply["params"], params);
                state.observe(r#"{"method":"session/update","params":{"sessionId":"existing"}}"#);
                assert!(state.prepare(3, json!({"id":3,"method":"session/new","params":{}})).is_err());
                state.observe(r#"{"id":2,"error":{"code":-32000,"message":"native session unavailable"}}"#);
            } else {
                assert!(state.prepare(2, restore).is_err());
            }
            assert!(state.prepare(3, json!({"id":3,"method":"session/new","params":{}})).is_ok());
        }
    }

    #[test]
    fn unsupported_native_version_does_not_admit_session_setup() {
        let mut state = NativeSetup::default();
        state.prepare(1, json!({"id":1,"method":"initialize","params":{"clientCapabilities":{}}})).unwrap();
        state.observe(r#"{"id":1,"result":{"protocolVersion":2,"agentCapabilities":{"loadSession":true}}}"#);
        assert!(state.prepare(2, json!({"id":2,"method":"session/new","params":{}})).is_err());
    }

    #[tokio::test]
    async fn native_owner_inventory_and_shutdown_preserve_unconfirmed_cleanup() {
        use std::os::unix::process::ExitStatusExt;
        let (_shutdown, receiver) = watch::channel(false);
        let host = Host::new(PathBuf::from("runtime-core"), receiver);
        for (id, runtime) in [("first", "app:termux"), ("second", "app:linux:ubuntu")] {
            host.connections.lock().unwrap().insert(id.into(), Connection {
                runtime_id: Some(runtime.into()), phase: "live", modifies_account: false, shared_workspace: None,
            });
        }
        assert_eq!(host.snapshot()["instances"].as_array().unwrap().len(), 2);
        host.set_phase("first", "stopping");
        assert_eq!(host.snapshot()["instances"][0]["phase"], "stopping");
        assert_eq!(host.snapshot()["instances"][1]["phase"], "live");
        assert!(host.finish("first", Some(&std::process::ExitStatus::from_raw(143 << 8))));
        assert!(!host.finish("second", Some(&std::process::ExitStatus::from_raw(125 << 8))));
        let inventory = host.snapshot();
        assert_eq!(inventory["instances"][0]["runtimeId"], "app:linux:ubuntu");
        assert_eq!(inventory["instances"][0]["phase"], "failed");
        assert!(host.wait_idle().await.is_err());
    }

    #[test]
    fn native_account_writes_hold_the_runtime_until_cleanup() {
        use std::os::unix::process::ExitStatusExt;
        let (_shutdown, receiver) = watch::channel(false);
        let host = Host::new(PathBuf::from("runtime-core"), receiver);
        let plan = |id: &str, runtime: &str, action| Launch {
            argv: vec!["agy".into(), "acp".into()],
            cwd: PathBuf::from("/"),
            env: BTreeMap::new(),
            execution_id: id.into(),
            runtime_id: Some(runtime.into()),
            account_action: Some(action), shared_workspace: None, ready_ack: false,
        };
        let login = plan("first", "app:termux", AccountAction::Login);
        let logout = plan("second", "app:termux", AccountAction::Logout);
        host.admit(&login).unwrap();
        assert_eq!(host.snapshot()["instances"][0]["phase"], "starting");
        assert_eq!(host.admit(&login).unwrap_err().kind(), io::ErrorKind::AlreadyExists);
        assert!(host.admit(&logout).is_err());
        host.admit(&plan("third", "app:linux:ubuntu", AccountAction::Login)).unwrap();
        host.set_phase("first", "stopping");
        assert!(host.admit(&logout).is_err());
        assert!(host.finish("first", Some(&std::process::ExitStatus::from_raw(143 << 8))));
        host.admit(&logout).unwrap();
    }

    #[tokio::test]
    async fn shared_workspace_owner_releases_only_after_confirmed_cleanup() {
        use std::os::unix::process::ExitStatusExt;
        let directory = tempfile::tempdir().unwrap();
        let project = directory.path().join("project");
        let alias = directory.path().join("alias");
        std::fs::create_dir(&project).unwrap();
        std::os::unix::fs::symlink(&project, &alias).unwrap();
        let (_shutdown, receiver) = watch::channel(false);
        let host = Host::new(PathBuf::from("runtime-core"), receiver);

        let plan = |id: &str, runtime: &str, workspace: PathBuf| {
            let mut plan = Launch {
                argv: vec!["agy".into(), "acp".into()], cwd: "/".into(), env: BTreeMap::new(),
                execution_id: id.into(), runtime_id: Some(runtime.into()), account_action: None,
                shared_workspace: Some(workspace), ready_ack: true,
            };
            plan.normalize_shared_workspace().unwrap();
            plan
        };
        let first = plan("first", "app:linux:ubuntu", project.clone());
        let next = plan("next", "app:linux:ubuntu", alias);
        host.admit(&first).unwrap();
        assert_eq!(host.admit(&next).unwrap_err().kind(), io::ErrorKind::WouldBlock);
        host.admit(&plan("other-runtime", "app:linux:debian", project)).unwrap();
        host.admit(&plan("default-workspace", "app:linux:ubuntu", PathBuf::new())).unwrap();

        host.set_phase("first", "stopping");
        let owner = host.clone();
        let replacement = tokio::spawn(async move { owner.wait_for_admission(&next).await });
        tokio::task::yield_now().await;
        assert!(!replacement.is_finished());
        assert!(host.finish("first", Some(&std::process::ExitStatus::from_raw(143 << 8))));
        timeout(Duration::from_secs(1), replacement).await.unwrap().unwrap().unwrap();

        assert!(!host.finish("next", None));
        assert!(host.wait_for_admission(&first).await.unwrap_err().to_string().contains("cleanup is unconfirmed"));
    }

    #[test]
    fn native_launch_error_fits_websocket_close_reason() {
        let reason = "运行环境不可用".repeat(30);
        let shortened = close_reason(&reason);
        assert!(shortened.len() <= 123);
        assert!(reason.starts_with(&shortened));
        assert_eq!(close_reason("CLI not found"), "CLI not found");
    }

    fn replies(values: &[Value]) -> Vec<u8> {
        values.iter().map(|v| format!("{v}\n")).collect::<String>().into_bytes()
    }

    #[tokio::test]
    async fn native_login_reads_account_without_creating_session() {
        let init = json!({"protocolVersion":1,"authMethods":[{"id":"oauth-personal"}],
            "agentCapabilities":{"auth":{"status":{},"logout":{}}}});
        let auth = json!({"state":"authenticated","accounts":[{"email":"native@example.com","active":true}]});
        let output = replies(&[json!({"id":1,"result":init}),json!({"method":"auth/progress","params":{}}),
            json!({"id":2,"result":{}}),json!({"id":3,"result":auth})]);
        let mut input = Vec::new();
        let result = native_account(AccountAction::Login, &mut input, BufReader::new(output.as_slice())).await.unwrap();
        assert_eq!(result["authentication"], auth);
        let methods: Vec<_> = String::from_utf8(input).unwrap().lines().map(|line| {
            serde_json::from_str::<Value>(line).unwrap()["method"].as_str().unwrap().to_owned()
        }).collect();
        assert_eq!(methods, ["initialize", "authenticate", "auth/status"]);
    }

    #[tokio::test]
    async fn native_logout_and_status_follow_advertised_capabilities() {
        let init = json!({"protocolVersion":1,"agentCapabilities":{"auth":{"status":{},"logout":{}}}});
        let auth = json!({"state":"unauthenticated"});
        let output = replies(&[json!({"id":1,"result":init}),json!({"id":2,"result":{}}),
            json!({"id":3,"result":auth})]);
        let mut input = Vec::new();
        let result = native_account(AccountAction::Logout, &mut input, BufReader::new(output.as_slice())).await.unwrap();
        assert_eq!(result["authentication"], auth);
        let methods: Vec<_> = String::from_utf8(input).unwrap().lines().map(|line| {
            serde_json::from_str::<Value>(line).unwrap()["method"].as_str().unwrap().to_owned()
        }).collect();
        assert_eq!(methods, ["initialize", "logout", "auth/status"]);

        let output = replies(&[json!({"id":1,"result":{"protocolVersion":1,"agentCapabilities":{}}})]);
        let mut input = Vec::new();
        let result = native_account(AccountAction::Status, &mut input, BufReader::new(output.as_slice())).await.unwrap();
        assert!(result["authentication"].is_null());
        assert_eq!(String::from_utf8(input).unwrap().lines().count(), 1);
        assert!(native_account(AccountAction::Logout, &mut Vec::new(), BufReader::new(output.as_slice())).await.is_err());
    }

    #[tokio::test]
    async fn native_login_success_does_not_invent_account_state_when_status_fails() {
        let output = replies(&[json!({"id":1,"result":{"protocolVersion":1,
            "authMethods":[{"id":"oauth-personal"}],"agentCapabilities":{"auth":{"status":{}}}}}),
            json!({"id":2,"result":{}}),json!({"id":3,"error":{"code":-32000,"message":"unavailable"}})]);
        let result = native_account(AccountAction::Login, &mut Vec::new(), BufReader::new(output.as_slice())).await.unwrap();
        assert!(result["authentication"].is_null());
        assert_eq!(result["statusError"]["message"], "unavailable");
        assert!(result["nativeError"].is_null());
    }

    #[tokio::test]
    async fn native_login_rejects_terminal_methods_and_preserves_authentication_errors() {
        let terminal = json!({"id":1,"result":{"protocolVersion":1,
            "authMethods":[{"id":"oauth-personal","type":"terminal"}]}});
        let output = replies(&[terminal]);
        let mut input = Vec::new();
        assert!(native_account(AccountAction::Login, &mut input,
            BufReader::new(output.as_slice())).await.is_err());
        assert_eq!(String::from_utf8(input).unwrap().lines().count(), 1);

        let error = json!({"code":-32000,"message":"Authentication required"});
        let output = replies(&[json!({"id":1,"result":{"protocolVersion":1,
            "authMethods":[{"id":"oauth-personal"}]}}), json!({"id":2,"error":error})]);
        let result = native_account(AccountAction::Login, &mut Vec::new(),
            BufReader::new(output.as_slice())).await.unwrap();
        assert_eq!(result["nativeError"], error);
    }

    #[tokio::test]
    async fn native_provider_probe_preserves_capabilities_when_account_status_is_rejected() {
        let init = json!({"protocolVersion":1,"agentInfo":{"version":"1.2.3"},
            "authMethods":[{"id":"terminal-login","type":"terminal"}],
            "agentCapabilities":{"auth":{"status":{}}}});
        let output = replies(&[json!({"id":1,"result":init}),
            json!({"id":2,"error":{"code":-32000,"message":"unavailable"}})]);
        let result = native_account(AccountAction::Probe, &mut Vec::new(),
            BufReader::new(output.as_slice())).await.unwrap();
        assert_eq!(result["initialization"], init);
        assert!(result["authentication"].is_null());
        assert!(result.get("statusError").is_none());

        let output = replies(&[json!({"id":1,"result":init})]);
        assert!(native_account(AccountAction::Probe, &mut Vec::new(),
            BufReader::new(output.as_slice())).await.is_err());
    }
}
