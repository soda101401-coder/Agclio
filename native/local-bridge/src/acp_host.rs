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
    sync::{Notify, RwLock, watch},
    time::timeout,
};

const LAUNCH_LIMIT: usize = 256 * 1024;
const MESSAGE_LIMIT: usize = 64 * 1024 * 1024;
const WS_SEND_TIMEOUT: Duration = Duration::from_secs(30);
const WS_PING_INTERVAL: Duration = Duration::from_secs(25);
const READY_ACK: &str = "AGCLIO_ACP_READY";

#[derive(Clone)]
pub(crate) struct Host {
    core: PathBuf,
    shutdown: watch::Receiver<bool>,
    active: Arc<RwLock<()>>,
    connections: Arc<std::sync::Mutex<BTreeMap<String, Connection>>>,
    released: Arc<Notify>,
    session_store: Arc<std::sync::RwLock<Option<crate::session_runtime::store::SessionStore>>>,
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
    account_mutation: bool,
    shared_workspace: Option<PathBuf>,
}

impl Launch {
    fn normalize_shared_workspace(&mut self) -> io::Result<()> {
        let Some(workspace) = self.shared_workspace.as_mut() else { return Ok(()); };
        if self.account_mutation || self.runtime_id.as_deref().is_none_or(str::is_empty) {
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

impl Host {
    pub(crate) fn new(core: PathBuf, shutdown: watch::Receiver<bool>) -> Self {
        Self {
            core,
            shutdown,
            active: Arc::default(),
            connections: Arc::default(),
            released: Arc::default(),
            session_store: Arc::new(std::sync::RwLock::new(None)),
        }
    }

    pub(crate) fn attach_session_store(&self, store: crate::session_runtime::store::SessionStore) {
        *self.session_store.write().unwrap_or_else(|e| e.into_inner()) = Some(store);
    }

    fn project_acp_stdout(&self, line: &str) {
        let Some(store) = self.session_store.read().unwrap_or_else(|e| e.into_inner()).clone() else {
            return;
        };
        let Ok(frame) = serde_json::from_str::<Value>(line) else {
            return;
        };
        if frame["method"].as_str() != Some("session/update") {
            return;
        }
        let params = &frame["params"];
        let Some(session_id) = params["sessionId"].as_str().filter(|s| !s.is_empty()) else {
            return;
        };
        let update = &params["update"];
        if let Ok(key) = crate::session_runtime::types::SessionKey::validated(
            "default",
            crate::session_runtime::types::ProviderId::Acp,
            session_id,
        ) {
            crate::session_runtime::drivers::acp::project_acp_update(&store, &key, update);
        }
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
        let modifies_account = plan.account_mutation;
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
            if plan.shared_workspace.is_none() {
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
            Ok::<_, io::Error>((child, plan.execution_id.clone()))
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
    let ((mut child, mut stdin, stdout, stderr), execution_id) = match launched {
        Ok(child) => child,
        Err(error) => {
            let _ = timeout(Duration::from_secs(1), socket.send(Message::Close(Some(CloseFrame {
                code: close_code::ERROR,
                reason: close_reason(&format!("ACP launch failed: {error}")).into(),
            })))).await;
            return;
        }
    };

    if !matches!(
        timeout(WS_SEND_TIMEOUT, socket.send(Message::Text(READY_ACK.into()))).await, Ok(Ok(()))
    ) {
        host.set_phase(&execution_id, "stopping");
        drop(stdin);
        let exit = terminate(&mut child).await.ok();
        host.finish(&execution_id, exit.as_ref());
        return;
    }

    let (mut sender, mut receiver) = socket.split();
    let exit = {
        let write = async {
            while let Some(Ok(message)) = receiver.next().await {
                match message {
                    Message::Text(line) => {
                        timeout(Duration::from_secs(30), async {
                            stdin.write_all(line.as_bytes()).await?;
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
            let mut ping = tokio::time::interval(WS_PING_INTERVAL);
            ping.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
            ping.tick().await;
            loop {
                let message = tokio::select! {
                    line = stdout.next_line() => match line? {
                        Some(line) => {
                            host.project_acp_stdout(&line);
                            Message::Text(line.into())
                        }
                        None => break,
                    },
                    line = stderr.next_segment(), if diagnostics_open => match line? {
                        Some(line) => Message::Binary(line.into()),
                        None => { diagnostics_open = false; continue; },
                    },
                    _ = ping.tick() => Message::Ping(axum::body::Bytes::new()),
                };
                timeout(WS_SEND_TIMEOUT, sender.send(message))
                    .await
                    .map_err(|_| io::Error::other("ACP WebSocket send timed out"))?
                    .map_err(io::Error::other)?;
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


// WebSocket close frames allow 123 UTF-8 bytes for the reason.
fn close_reason(reason: &str) -> String {
    let mut end = reason.len().min(123);
    while !reason.is_char_boundary(end) { end -= 1; }
    reason[..end].to_owned()
}

#[cfg(test)]
mod tests {
    use super::*;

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
        let plan = |id: &str, runtime: &str| Launch {
            argv: vec!["agy".into(), "acp".into()],
            cwd: PathBuf::from("/"),
            env: BTreeMap::new(),
            execution_id: id.into(),
            runtime_id: Some(runtime.into()),
            account_mutation: true, shared_workspace: None,
        };
        let login = plan("first", "app:termux");
        let logout = plan("second", "app:termux");
        host.admit(&login).unwrap();
        assert_eq!(host.snapshot()["instances"][0]["phase"], "starting");
        assert_eq!(host.admit(&login).unwrap_err().kind(), io::ErrorKind::AlreadyExists);
        assert!(host.admit(&logout).is_err());
        host.admit(&plan("third", "app:linux:ubuntu")).unwrap();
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
                execution_id: id.into(), runtime_id: Some(runtime.into()), account_mutation: false,
                shared_workspace: Some(workspace),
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
}
