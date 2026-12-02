//! Android ACP connections use Runtime Core's owned stdio supervisor.
use crate::{
    runtime_stdio::{fresh_execution_record, launch_runtime, seal_failed_unstarted, terminate},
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
use serde_json::json;
use std::{collections::BTreeMap, io, path::PathBuf, sync::Arc, time::Duration};
use tokio::{
    io::{AsyncBufReadExt, AsyncWriteExt, BufReader},
    sync::{RwLock, watch},
    time::timeout,
};

const LAUNCH_LIMIT: usize = 256 * 1024;
const MESSAGE_LIMIT: usize = 32 * 1024 * 1024;

#[derive(Clone)]
pub(crate) struct Host {
    core: PathBuf,
    shutdown: watch::Receiver<bool>,
    active: Arc<RwLock<()>>,
}

#[derive(Deserialize)]
struct Launch {
    argv: Vec<String>,
    cwd: PathBuf,
    env: BTreeMap<String, String>,
    execution_id: String,
}

impl Host {
    pub(crate) fn new(core: PathBuf, shutdown: watch::Receiver<bool>) -> Self {
        Self { core, shutdown, active: Arc::default() }
    }

    pub(crate) fn routes<S: Clone + Send + Sync + 'static>(&self) -> Router<S> {
        Router::new().route("/api/local/acp/socket", get(upgrade)).with_state(self.clone())
    }

    pub(crate) async fn wait_idle(&self) {
        drop(self.active.write().await);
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
        let plan: Launch = serde_json::from_str(plan.as_str()).map_err(io::Error::other)?;
        let result = async {
            let record = fresh_execution_record(&plan.execution_id)?;
            let frame = serde_json::to_vec(&json!({"argv": plan.argv, "env": plan.env, "owned_tree": true}))
                .map_err(io::Error::other)?;
            if frame.len() > LAUNCH_LIMIT || *host.shutdown.borrow() {
                return Err(io::Error::other("ACP launch plan unavailable"));
            }
            launch_runtime(&host.core, &plan.cwd, &frame, Some(&record)).await
        }.await;
        if result.is_err() {
            seal_failed_unstarted(&host.core, &plan.execution_id).await;
        }
        result
    }.await;
    let (mut child, mut stdin, stdout, stderr) = match launched {
        Ok(child) => child,
        Err(_) => {
            let _ = timeout(Duration::from_secs(1), socket.send(Message::Close(Some(CloseFrame {
                code: close_code::ERROR,
                reason: "启动 ACP CLI 失败，请检查当前环境及 CLI 安装。".into(),
            })))).await;
            return;
        }
    };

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
            loop {
                let message = tokio::select! {
                    line = stdout.next_line() => match line? {
                        Some(line) => Message::Text(line.into()),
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
    drop(stdin);
    let exit = match exit {
        Some(exit) => Some(exit),
        None => terminate(&mut child).await.ok(),
    };
    let reason = exit.and_then(|exit| exit.code())
        .map(|code| format!("ACP CLI exited (code {code})"))
        .unwrap_or_else(|| "ACP CLI closed its protocol output".into());
    let _ = timeout(Duration::from_secs(1), sender.send(Message::Close(Some(CloseFrame {
        code: close_code::NORMAL,
        reason: reason.into(),
    })))).await;
}
