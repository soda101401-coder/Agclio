//! Supervise the official DeepSeek Harness (`dsh web`) foreground daemon in its selected environment.
use crate::{
    runtime_stdio::{fresh_execution_record, launch_runtime, seal_failed_unstarted, terminate},
    wait_for_shutdown,
};
use axum::{extract::State, http::StatusCode, response::IntoResponse, routing::post, Json, Router};
use serde::Deserialize;
use serde_json::{json, Value};
use std::{
    collections::{BTreeMap, VecDeque},
    fs::{self, OpenOptions},
    io,
    os::unix::fs::OpenOptionsExt,
    path::PathBuf,
    sync::{Arc, Mutex},
    time::Duration,
};
use tokio::{
    io::{AsyncRead, AsyncReadExt, AsyncWriteExt},
    sync::{oneshot, watch, Mutex as AsyncMutex},
};

type Slot = Arc<AsyncMutex<Option<Daemon>>>;

const STARTUP_TIMEOUT: Duration = Duration::from_secs(45);
const LOG_MAX_BYTES: usize = 2 * 1024 * 1024;
const MAX_TAIL_LINES: usize = 20;
const MAX_LINE_BUFFER_BYTES: usize = 16 * 1024;

#[derive(Clone)]
pub(crate) struct Host {
    core: PathBuf,
    shutdown: watch::Receiver<bool>,
    daemons: Arc<Mutex<BTreeMap<String, Slot>>>,
}

struct Daemon {
    execution_id: String,
    generation: String,
    port: u16,
    base_url: String,
    launch_url: String,
    stop: watch::Sender<bool>,
    exit: watch::Receiver<Option<bool>>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
struct LaunchEndpoint {
    port: u16,
    base_url: String,
    launch_url: String,
}

impl Daemon {
    fn live(&self) -> bool {
        self.exit.borrow().is_none() && self.exit.has_changed().is_ok() && !*self.stop.borrow()
    }

    fn bind_response(&self, runtime_id: &str) -> Value {
        json!({
            "ok": true,
            "runtime_id": runtime_id,
            "execution_id": self.execution_id,
            "generation": self.generation,
            "port": self.port,
            "base_url": self.base_url,
            "launch_url": self.launch_url,
        })
    }

    fn status_response(&self, runtime_id: &str) -> Value {
        json!({
            "ok": true,
            "running": true,
            "runtime_id": runtime_id,
            "execution_id": self.execution_id,
            "generation": self.generation,
            "port": self.port,
            "base_url": self.base_url,
            "launch_url": self.launch_url,
        })
    }

    async fn stop(&mut self) -> io::Result<()> {
        self.stop.send_replace(true);
        match *self.exit.wait_for(Option::is_some).await.map_err(io::Error::other)? {
            Some(true) => Ok(()),
            _ => Err(io::Error::other("DSH process cleanup not confirmed")),
        }
    }
}

#[derive(Deserialize)]
struct BindRequest {
    runtime_id: String,
    execution_id: String,
    argv: Vec<String>,
    cwd: PathBuf,
    env: BTreeMap<String, String>,
    log: PathBuf,
    #[serde(default)]
    port: u16,
}

#[derive(Deserialize)]
struct StatusRequest {
    runtime_id: String,
}

#[derive(Deserialize)]
struct StopRequest {
    runtime_id: String,
    #[serde(default)]
    execution_id: Option<String>,
}

impl Host {
    pub(crate) fn new(core: PathBuf, shutdown: watch::Receiver<bool>) -> Self {
        Self { core, shutdown, daemons: Arc::default() }
    }

    pub(crate) fn routes<S: Clone + Send + Sync + 'static>(self) -> Router<S> {
        Router::new()
            .route("/api/local/dsh/bind", post(bind))
            .route("/api/local/dsh/status", post(status))
            .route("/api/local/dsh/stop", post(stop))
            .layer(axum::extract::DefaultBodyLimit::max(256 * 1024))
            .with_state(self)
    }

    fn slot(&self, runtime_id: &str) -> Option<Slot> {
        self.daemons.lock().unwrap().get(runtime_id).cloned()
    }

    async fn retire(current: &mut Option<Daemon>, execution_id: Option<&str>) -> io::Result<bool> {
        if let Some(daemon) = current.as_mut().filter(|daemon| execution_id.is_none_or(|id| daemon.execution_id == id)) {
            let was_live = daemon.live();
            daemon.stop().await?;
            *current = None;
            return Ok(was_live);
        }
        Ok(false)
    }

    async fn bind(&self, mut launch: BindRequest) -> io::Result<Value> {
        let slot = self.daemons.lock().unwrap().entry(launch.runtime_id.clone()).or_default().clone();
        let mut current = slot.lock().await;
        if *self.shutdown.borrow() {
            return Err(io::Error::other("Bridge is stopping"));
        }
        if let Some(daemon) = current.as_ref() {
            if daemon.live() {
                if daemon.execution_id != launch.execution_id {
                    seal_failed_unstarted(&self.core, &launch.execution_id).await;
                }
                return Ok(daemon.bind_response(&launch.runtime_id));
            }
        }
        Self::retire(&mut current, None).await?;
        let record = fresh_execution_record(&launch.execution_id)?;
        let generation = format_generation(&launch.execution_id);
        sanitize_env(&mut launch.env);
        if let Some(parent) = launch.log.parent().filter(|parent| !parent.as_os_str().is_empty()) {
            fs::create_dir_all(parent)?;
        }
        match fs::remove_file(&launch.log) {
            Err(error) if error.kind() != io::ErrorKind::NotFound => return Err(error),
            _ => (),
        }
        let log = OpenOptions::new().write(true).create_new(true).mode(0o600).open(&launch.log)?;
        let frame = serde_json::to_vec(&json!({"argv": launch.argv, "env": launch.env, "owned_tree": true}))?;
        let (mut child, input, stdout, stderr) = launch_runtime(&self.core, &launch.cwd, &frame, Some(&record)).await?;
        let (launch_tx, launch_rx) = oneshot::channel::<LaunchEndpoint>();
        let tail: Arc<Mutex<Option<VecDeque<String>>>> = Arc::new(Mutex::new(Some(VecDeque::new())));
        let mut log_task = tokio::spawn(capture_output(log, stdout, stderr, launch_tx, tail.clone()));
        let ready = tokio::select! {
            result = child.wait() => match result {
                Ok(status) => Err(io::Error::other(format!("DSH exited during startup: {status}"))),
                Err(error) => Err(error),
            },
            _ = wait_for_shutdown(self.shutdown.clone()) => Err(io::Error::other("Bridge is stopping")),
            result = tokio::time::timeout(STARTUP_TIMEOUT, launch_rx) => match result {
                Ok(Ok(endpoint)) => Ok(endpoint),
                Ok(Err(_)) => Err(io::Error::other("DSH output stream closed before printing launch URL")),
                Err(_) => Err(io::Error::other("Timed out waiting for DSH launch URL (45s)")),
            },
        };
        let mut endpoint = match ready {
            Ok(endpoint) => endpoint,
            Err(error) => {
                drop(input);
                let status = terminate(&mut child).await;
                if tokio::time::timeout(Duration::from_millis(200), &mut log_task).await.is_err() {
                    log_task.abort();
                }
                let recent = tail.lock().unwrap().take().unwrap_or_default();
                let error = with_tail_lines(error, &recent);
                if !status.is_ok_and(cleanup_confirmed) {
                    let (stop, _) = watch::channel(true);
                    let (_, exit) = watch::channel(Some(false));
                    *current = Some(Daemon {
                        execution_id: launch.execution_id,
                        generation,
                        port: launch.port,
                        base_url: String::new(),
                        launch_url: String::new(),
                        stop,
                        exit,
                    });
                    return Err(io::Error::other(format!("{error}; DSH process cleanup not confirmed")));
                }
                return Err(error);
            }
        };
        if endpoint.port == 0 && launch.port != 0 {
            endpoint.port = launch.port;
            endpoint.base_url = format!("http://127.0.0.1:{}", launch.port);
        }
        let _ = tail.lock().unwrap().take();
        let (stop, stopping) = watch::channel(false);
        let (exited, exit) = watch::channel(None);
        let shutdown = self.shutdown.clone();
        tokio::spawn(async move {
            let status = tokio::select! {
                status = child.wait() => status,
                _ = wait_for_shutdown(stopping) => terminate(&mut child).await,
                _ = wait_for_shutdown(shutdown) => terminate(&mut child).await,
            };
            drop(input);
            log_task.abort();
            exited.send_replace(Some(status.is_ok_and(cleanup_confirmed)));
        });
        let daemon = Daemon {
            execution_id: launch.execution_id,
            generation,
            port: endpoint.port,
            base_url: endpoint.base_url,
            launch_url: endpoint.launch_url,
            stop,
            exit,
        };
        let result = daemon.bind_response(&launch.runtime_id);
        *current = Some(daemon);
        Ok(result)
    }

    async fn status(&self, runtime_id: &str) -> Value {
        if let Some(slot) = self.slot(runtime_id) {
            let current = slot.lock().await;
            if let Some(daemon) = current.as_ref().filter(|daemon| daemon.live()) {
                return daemon.status_response(runtime_id);
            }
        }
        json!({
            "ok": true,
            "running": false,
            "runtime_id": runtime_id,
            "execution_id": Value::Null,
            "generation": Value::Null,
            "port": Value::Null,
            "base_url": Value::Null,
            "launch_url": Value::Null,
        })
    }

    pub(crate) async fn snapshot(&self) -> Value {
        let slots: Vec<_> = self.daemons.lock().unwrap().iter()
            .map(|(runtime_id, slot)| (runtime_id.clone(), slot.clone())).collect();
        let instances = slots.into_iter().filter_map(|(runtime_id, slot)| {
            let Ok(current) = slot.try_lock() else {
                return Some(json!({"runtimeId": runtime_id, "running": false, "reaped": false}));
            };
            current.as_ref().map(|daemon| {
                let exit = *daemon.exit.borrow();
                let phase = match exit {
                    Some(true) => "reaped",
                    Some(false) => "failed",
                    None if daemon.exit.has_changed().is_err() => "failed",
                    None if *daemon.stop.borrow() => "stopping",
                    None => "live",
                };
                json!({
                    "runtimeId": runtime_id,
                    "executionId": daemon.execution_id,
                    "generation": daemon.generation,
                    "port": daemon.port,
                    "running": daemon.live(),
                    "reaped": exit == Some(true),
                    "phase": phase,
                })
            })
        }).collect::<Vec<_>>();
        json!({"success": true, "instances": instances})
    }

    pub(crate) async fn stop_all(&self) -> io::Result<()> {
        let slots: Vec<_> = self.daemons.lock().unwrap().values().cloned().collect();
        futures_util::future::join_all(slots.into_iter().map(|slot| async move {
            Self::retire(&mut *slot.lock().await, None).await
        })).await.into_iter().collect::<io::Result<Vec<_>>>().map(|_| ())
    }
}

fn cleanup_confirmed(status: std::process::ExitStatus) -> bool {
    status.code().is_some_and(|code| code != 125)
}

fn format_generation(execution_id: &str) -> String {
    if execution_id.len() == 32 && execution_id.is_ascii() {
        format!(
            "{}-{}-{}-{}-{}",
            &execution_id[..8],
            &execution_id[8..12],
            &execution_id[12..16],
            &execution_id[16..20],
            &execution_id[20..],
        )
    } else {
        execution_id.to_owned()
    }
}

fn sanitize_env(env: &mut BTreeMap<String, String>) {
    env.remove("DEEPSEEK_API_KEY");
}

fn strip_ansi(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    let mut chars = input.chars().peekable();
    while let Some(ch) = chars.next() {
        if ch == '\x1b' {
            match chars.peek().copied() {
                Some('[') => {
                    chars.next();
                    while let Some(c) = chars.next() {
                        if ('@'..='~').contains(&c) {
                            break;
                        }
                    }
                }
                Some(']') => {
                    chars.next();
                    while let Some(c) = chars.next() {
                        if c == '\x07' {
                            break;
                        }
                        if c == '\x1b' && chars.peek() == Some(&'\\') {
                            chars.next();
                            break;
                        }
                    }
                }
                Some(_) => {
                    chars.next();
                }
                None => {}
            }
        } else {
            out.push(ch);
        }
    }
    out
}

fn extract_launch_endpoint(line: &str) -> Option<LaunchEndpoint> {
    let cleaned = strip_ansi(line);
    let mut rest = cleaned.as_str();
    while let Some(idx) = rest.find("http://") {
        let candidate = &rest[idx..];
        let end = candidate
            .find(|c: char| c.is_whitespace() || matches!(c, '"' | '\'' | '<' | '>' | '`' | ')' | ']' | '}'))
            .unwrap_or(candidate.len());
        let raw = candidate[..end].trim_end_matches(|c: char| matches!(c, '.' | ',' | ';'));
        if let Ok(parsed) = url::Url::parse(raw) {
            let is_loopback = matches!(parsed.host_str(), Some("127.0.0.1" | "localhost"));
            let has_token = parsed.query_pairs().any(|(key, value)| key == "token" && !value.is_empty());
            if parsed.scheme() == "http" && is_loopback && has_token {
                if let Some(port) = parsed.port_or_known_default() {
                    return Some(LaunchEndpoint {
                        port,
                        base_url: format!("http://127.0.0.1:{port}"),
                        launch_url: raw.to_owned(),
                    });
                }
            }
        }
        rest = &candidate["http://".len()..];
    }
    None
}

fn with_tail_lines(error: io::Error, tail: &VecDeque<String>) -> io::Error {
    if tail.is_empty() {
        return error;
    }
    let summary = tail.iter().cloned().collect::<Vec<_>>().join("\n");
    io::Error::new(error.kind(), format!("{error}; recent output:\n{summary}"))
}

fn process_line(
    raw_line: &str,
    launch_tx: &mut Option<oneshot::Sender<LaunchEndpoint>>,
    tail: &Arc<Mutex<Option<VecDeque<String>>>>,
) {
    let cleaned = strip_ansi(raw_line);
    let trimmed = cleaned.trim();
    if trimmed.is_empty() {
        return;
    }
    if let Some(lines) = tail.lock().unwrap().as_mut() {
        if lines.len() >= MAX_TAIL_LINES {
            lines.pop_front();
        }
        lines.push_back(trimmed.to_owned());
    }
    if launch_tx.is_some() {
        if let Some(endpoint) = extract_launch_endpoint(trimmed) {
            if let Some(tx) = launch_tx.take() {
                let _ = tx.send(endpoint);
            }
        }
    }
}

fn push_stream_bytes(
    line_buf: &mut Vec<u8>,
    chunk: &[u8],
    launch_tx: &mut Option<oneshot::Sender<LaunchEndpoint>>,
    tail: &Arc<Mutex<Option<VecDeque<String>>>>,
) {
    for &byte in chunk {
        if byte == b'\n' || byte == b'\r' {
            if !line_buf.is_empty() {
                let line = String::from_utf8_lossy(line_buf);
                process_line(&line, launch_tx, tail);
                line_buf.clear();
            }
        } else if line_buf.len() < MAX_LINE_BUFFER_BYTES {
            line_buf.push(byte);
        }
    }
}

fn flush_stream_bytes(
    line_buf: &mut Vec<u8>,
    launch_tx: &mut Option<oneshot::Sender<LaunchEndpoint>>,
    tail: &Arc<Mutex<Option<VecDeque<String>>>>,
) {
    if !line_buf.is_empty() {
        let line = String::from_utf8_lossy(line_buf);
        process_line(&line, launch_tx, tail);
        line_buf.clear();
    }
}

async fn capture_output(
    log: fs::File,
    mut stdout: impl AsyncRead + Unpin,
    mut stderr: impl AsyncRead + Unpin,
    launch_tx: oneshot::Sender<LaunchEndpoint>,
    tail: Arc<Mutex<Option<VecDeque<String>>>>,
) {
    let mut log = tokio::fs::File::from_std(log);
    let mut out = [0u8; 4096];
    let mut err = [0u8; 4096];
    let mut out_line = Vec::new();
    let mut err_line = Vec::new();
    let (mut output, mut errors) = (true, true);
    let mut remaining = LOG_MAX_BYTES;
    let mut launch_tx = Some(launch_tx);

    while output || errors {
        let (is_stdout, count) = tokio::select! {
            res = stdout.read(&mut out), if output => match res {
                Ok(n) if n > 0 => (true, n),
                _ => {
                    output = false;
                    flush_stream_bytes(&mut out_line, &mut launch_tx, &tail);
                    continue;
                }
            },
            res = stderr.read(&mut err), if errors => match res {
                Ok(n) if n > 0 => (false, n),
                _ => {
                    errors = false;
                    flush_stream_bytes(&mut err_line, &mut launch_tx, &tail);
                    continue;
                }
            },
        };
        let data = if is_stdout {
            push_stream_bytes(&mut out_line, &out[..count], &mut launch_tx, &tail);
            &out[..count]
        } else {
            push_stream_bytes(&mut err_line, &err[..count], &mut launch_tx, &tail);
            &err[..count]
        };
        if remaining > 0 {
            let retained = remaining.min(data.len());
            remaining -= retained;
            if log.write_all(&data[..retained]).await.is_err() {
                remaining = 0;
            }
            if remaining == 0 && retained < data.len() {
                let _ = log.write_all(b"\n[Agclio: startup output truncated at 2 MiB]\n").await;
            }
        }
    }
    let _ = log.flush().await;
}

fn response(result: io::Result<Value>) -> impl IntoResponse {
    match result {
        Ok(value) => (StatusCode::OK, Json(value)),
        Err(error) => (StatusCode::SERVICE_UNAVAILABLE, Json(json!({"ok": false, "error": error.to_string()}))),
    }
}

async fn bind(State(host): State<Host>, Json(launch): Json<BindRequest>) -> impl IntoResponse {
    response(tokio::spawn(async move {
        let id = launch.execution_id.clone();
        let result = host.bind(launch).await;
        if result.is_err() {
            seal_failed_unstarted(&host.core, &id).await;
        }
        result
    }).await.map_err(io::Error::other).and_then(|result| result))
}

async fn status(State(host): State<Host>, Json(request): Json<StatusRequest>) -> Json<Value> {
    Json(host.status(&request.runtime_id).await)
}

async fn stop(State(host): State<Host>, Json(request): Json<StopRequest>) -> impl IntoResponse {
    response(tokio::spawn(async move {
        let filter = request.execution_id.as_deref().map(str::trim).filter(|id| !id.is_empty());
        let stopped = if let Some(slot) = host.slot(&request.runtime_id) {
            Host::retire(&mut *slot.lock().await, filter).await?
        } else {
            false
        };
        if let Some(id) = filter {
            seal_failed_unstarted(&host.core, id).await;
        }
        Ok(json!({"ok": true, "stopped": stopped}))
    }).await.map_err(io::Error::other).and_then(|result| result))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn strips_ansi_escape_sequences() {
        let raw = "\x1b[1;32mReady:\x1b[0m \x1b[4;36mhttp://127.0.0.1:41234/?token=abc123\x1b[0m";
        assert_eq!(strip_ansi(raw), "Ready: http://127.0.0.1:41234/?token=abc123");

        let osc = "\x1b]8;;http://localhost:8080/?token=xyz\x07Open Link\x1b]8;;\x07";
        assert_eq!(strip_ansi(osc), "Open Link");
    }

    #[test]
    fn extracts_launch_url_base_url_and_port() {
        let loopback = extract_launch_endpoint("  Local: \x1b[36mhttp://127.0.0.1:43210/?token=tok_123-abc\x1b[0m  ").unwrap();
        assert_eq!(loopback.port, 43210);
        assert_eq!(loopback.base_url, "http://127.0.0.1:43210");
        assert_eq!(loopback.launch_url, "http://127.0.0.1:43210/?token=tok_123-abc");

        let localhost = extract_launch_endpoint("Open (http://localhost:8765/?token=one-time).").unwrap();
        assert_eq!(localhost.port, 8765);
        assert_eq!(localhost.base_url, "http://127.0.0.1:8765");
        assert_eq!(localhost.launch_url, "http://localhost:8765/?token=one-time");

        assert!(extract_launch_endpoint("http://127.0.0.1:8765/").is_none());
        assert!(extract_launch_endpoint("http://127.0.0.1:8765/?token=").is_none());
        assert!(extract_launch_endpoint("http://example.com:8765/?token=secret").is_none());
    }

    #[test]
    fn removes_deepseek_api_key_from_env() {
        let mut env = BTreeMap::from([
            ("DEEPSEEK_API_KEY".to_owned(), "sk-secret".to_owned()),
            ("HOME".to_owned(), "/data/local/home".to_owned()),
            ("PATH".to_owned(), "/usr/bin".to_owned()),
        ]);
        sanitize_env(&mut env);
        assert!(!env.contains_key("DEEPSEEK_API_KEY"));
        assert_eq!(env.get("HOME").map(String::as_str), Some("/data/local/home"));
        assert_eq!(env.get("PATH").map(String::as_str), Some("/usr/bin"));
    }

    #[tokio::test]
    async fn live_daemon_is_reused_and_status_and_stop_respect_state() {
        let (_shutdown, receiver) = watch::channel(false);
        let host = Host::new(PathBuf::from("runtime-core"), receiver);
        let (stop, mut stopped) = watch::channel(false);
        let (done, exit) = watch::channel(None);
        host.daemons.lock().unwrap().insert(
            "app:termux".into(),
            Arc::new(AsyncMutex::new(Some(Daemon {
                execution_id: "0123456789abcdef0123456789abcdef".into(),
                generation: "01234567-89ab-cdef-0123-456789abcdef".into(),
                port: 41234,
                base_url: "http://127.0.0.1:41234".into(),
                launch_url: "http://127.0.0.1:41234/?token=live-token".into(),
                stop,
                exit,
            }))),
        );

        let bound = host.bind(BindRequest {
            runtime_id: "app:termux".into(),
            execution_id: "0123456789abcdef0123456789abcdef".into(),
            argv: Vec::new(),
            cwd: PathBuf::from("/tmp"),
            env: BTreeMap::new(),
            log: PathBuf::from("/tmp/dsh.log"),
            port: 41234,
        }).await.unwrap();
        assert_eq!(bound["ok"], true);
        assert_eq!(bound["port"], 41234);
        assert_eq!(bound["base_url"], "http://127.0.0.1:41234");
        assert_eq!(bound["launch_url"], "http://127.0.0.1:41234/?token=live-token");

        let running_status = host.status("app:termux").await;
        assert_eq!(running_status["ok"], true);
        assert_eq!(running_status["running"], true);
        assert_eq!(running_status["port"], 41234);

        let missing_status = host.status("app:missing").await;
        assert_eq!(missing_status["ok"], true);
        assert_eq!(missing_status["running"], false);
        assert!(missing_status["execution_id"].is_null());
        assert!(missing_status["port"].is_null());
        assert!(missing_status["base_url"].is_null());
        assert!(missing_status["launch_url"].is_null());

        let slot = host.slot("app:termux").unwrap();
        assert!(!Host::retire(&mut *slot.lock().await, Some("other-exec")).await.unwrap());
        assert!(!*stopped.borrow());

        let retire_slot = slot.clone();
        let retire_task = tokio::spawn(async move {
            Host::retire(&mut *retire_slot.lock().await, None).await
        });
        tokio::time::timeout(Duration::from_secs(5), stopped.wait_for(|v| *v)).await.unwrap().unwrap();
        done.send_replace(Some(true));
        assert!(retire_task.await.unwrap().unwrap());
        assert_eq!(host.status("app:termux").await["running"], false);
    }
}
