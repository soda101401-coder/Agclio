//! Standalone Codex transport. The runtime core owns the CLI process tree.
use crate::{codex_turn_meta::RolloutPaths, runtime_stdio::{launch_runtime, reset_protocol_read_buffer, terminate},
    session_runtime::native_projection::{NativeProjectionEvent,NativeProjectionQueue}};
use axum::{
    body::Bytes,
    extract::{
        ws::{Message, Utf8Bytes, WebSocketUpgrade},
        DefaultBodyLimit, Path, Query,
    },
    http::StatusCode,
    routing::{get, post},
    Extension, Json, Router,
};
use serde::Deserialize;
use serde_json::{json, Value};
use std::{
    collections::{BTreeMap, BTreeSet, VecDeque},
    io,
    sync::{Arc, atomic::{AtomicBool, AtomicU64, Ordering}},
    time::{Duration, SystemTime, UNIX_EPOCH},
};
use tokio::{
    io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt},
    process::ChildStdin,
    sync::{broadcast, mpsc, oneshot, watch, Mutex},
    time::{timeout, timeout_at, Instant},
};

const MAX_LINE: usize = 64 * 1024 * 1024;
const ANDROID_MAX_LINE: usize = 16 * 1024 * 1024;
const EVENT_BYTES: usize = 16 * 1024 * 1024;
const ANDROID_EVENT_BYTES: usize = 4 * 1024 * 1024;
const MAX_EVENTS: usize = 512;
const ANDROID_MAX_EVENTS: usize = 128;
const EVENT_BROADCAST_CAPACITY: usize = 512;
const ANDROID_EVENT_BROADCAST_CAPACITY: usize = 128;

#[inline]
fn max_line() -> usize {
    if crate::bootstrap::android().is_some() { ANDROID_MAX_LINE } else { MAX_LINE }
}

#[inline]
fn event_bytes() -> usize {
    if crate::bootstrap::android().is_some() { ANDROID_EVENT_BYTES } else { EVENT_BYTES }
}

#[inline]
fn max_events() -> usize {
    if crate::bootstrap::android().is_some() { ANDROID_MAX_EVENTS } else { MAX_EVENTS }
}

#[inline]
fn event_broadcast_capacity() -> usize {
    if crate::bootstrap::android().is_some() { ANDROID_EVENT_BROADCAST_CAPACITY } else { EVENT_BROADCAST_CAPACITY }
}
const EVENT_SEND_TIMEOUT: Duration = Duration::from_secs(30);
const STDIN_WRITE_TIMEOUT: Duration = Duration::from_secs(30);
#[cfg(target_os = "android")]
const WS_PING_INTERVAL: Duration = Duration::from_secs(90);
#[cfg(not(target_os = "android"))]
const WS_PING_INTERVAL: Duration = Duration::from_secs(25);
const WS_MAX_MESSAGE: usize = 16 * 1024 * 1024;
const STOP_REAP_TIMEOUT: Duration = Duration::from_secs(15);
const STDERR_TAIL_MAX: usize = 8192;
static NEXT_GENERATION: AtomicU64 = AtomicU64::new(1);

fn next_generation() -> u64 {
    // Keep the sequence distinct after a host restart as well as a CLI rebind.
    let clock = SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or_default().as_micros()
        .min((i64::MAX - 1) as u128) as u64;
    let previous = NEXT_GENERATION.try_update(Ordering::Relaxed, Ordering::Relaxed,
        |previous| Some(clock.max(previous.saturating_add(1)))).expect("generation update");
    clock.max(previous.saturating_add(1))
}

#[derive(Clone)]
pub(crate) struct Codex {
    inner: Arc<Mutex<Session>>,
    running: Arc<AtomicBool>,
    writer: Arc<Mutex<Option<ChildStdin>>>,
    events: broadcast::Sender<Utf8Bytes>,
    // The authoritative in-process projection has one lossless, bounded
    // consumer. Socket/inspection subscribers retain the existing replay ring.
    projector: NativeProjectionQueue<Arc<Value>>,
    binding: Arc<Binding>,
    model_instructions_gate: Arc<Mutex<()>>,
    generation: u64,
    subscription_gates: Arc<std::sync::Mutex<BTreeMap<String, Arc<Mutex<()>>>>>,
    stop_requested: watch::Sender<bool>,
    reaped: watch::Receiver<bool>,
    pub(crate) video: Option<VideoMcp>,
    phone: Arc<std::sync::OnceLock<phone::PhoneHost>>,
    last_activity: Arc<std::sync::Mutex<std::time::Instant>>,
}

// Only bounded, structured OS status; never attach raw stderr/user paths to UI errors.
fn exit_diagnostic(reason: &str, status: Option<std::process::ExitStatus>) -> String {
    use std::os::unix::process::ExitStatusExt;
    status.and_then(|status| {
        status.code().map(|code| format!("{reason} (runtime exit code {code})"))
            .or_else(|| status.signal().map(|signal| format!("{reason} (runtime signal {signal})")))
    }).unwrap_or_else(|| reason.to_owned())
}

// Only recognize documented RT stderr lines, and emit freshly formatted labels.
// A CLI may itself print these strings, so this is reported (not authenticated)
// diagnostics rather than proof of the failing syscall. Never echo raw bytes.
fn reported_rt_failure(tail: &[u8]) -> Option<String> {
    tail.split_inclusive(|b| *b == b'\n').rev().find_map(|raw| {
        let line = std::str::from_utf8(raw.strip_suffix(b"\n")?).ok()?;
        match line {
            "agclio-rt: invalid --guest-env entries or missing command" =>
                Some("RT reported invalid guest environment".to_owned()),
            "agclio-rt: fatal panic" => Some("RT reported fatal panic".to_owned()),
            "agclio-rt: missing -r <rootfs>" => Some("RT reported missing rootfs".to_owned()),
            _ => [("agclio-rt: seccomp setup failed: err:", "seccomp setup"),
                  ("agclio-rt: ul_exec failed: err:", "guest ELF load")].iter().find_map(|(prefix, category)| {
                let errno = line.strip_prefix(prefix)?;
                if errno.is_empty() || errno.len() > 4 || !errno.bytes().all(|b| b.is_ascii_digit()) {
                    return None;
                }
                let errno = errno.parse::<u16>().ok().filter(|n| (1..=4095).contains(n))?;
                Some(format!("RT reported {category} failure (errno {errno})"))
            }),
        }
    })
}

#[cfg(test)]
#[test]
fn rt_failure_reports_only_fixed_labels_and_numeric_errno() {
    assert_eq!(reported_rt_failure(b"private /data/user/0/token\nagclio-rt: ul_exec failed: err:8\n").as_deref(),
        Some("RT reported guest ELF load failure (errno 8)"));
    assert_eq!(reported_rt_failure(b"agclio-rt: seccomp setup failed: err:13 TOKEN=secret\n"), None);
    assert_eq!(reported_rt_failure(b"agclio-rt: invalid --guest-env entries or missing command\n").as_deref(),
        Some("RT reported invalid guest environment"));
    assert_eq!(reported_rt_failure(b"agclio-rt: ul_exec failed: err:8"), None);
}

#[cfg(test)]
#[test]
fn exit_diagnostic_preserves_only_observed_status() {
    use std::os::unix::process::ExitStatusExt;
    let reason = "Codex CLI closed its protocol output";
    assert_eq!(exit_diagnostic(reason, Some(std::process::ExitStatus::from_raw(139 << 8))),
        format!("{reason} (runtime exit code 139)"));
    assert_eq!(exit_diagnostic(reason, Some(std::process::ExitStatus::from_raw(11))),
        format!("{reason} (runtime signal 11)"));
    assert_eq!(exit_diagnostic(reason, None), reason);
}

#[derive(Clone)]
enum ReplayFrame {
    Wire(Utf8Bytes),
    Json(usize, Arc<Value>),
}

impl ReplayFrame {
    fn approx_len(&self) -> usize {
        match self {
            Self::Wire(bytes) => bytes.len(),
            Self::Json(bytes, _) => *bytes,
        }
    }

    fn to_utf8(&self) -> Utf8Bytes {
        match self {
            Self::Wire(bytes) => bytes.clone(),
            Self::Json(_, value) => value.to_string().into(),
        }
    }
}

#[derive(Default)]
struct Session {
    running: bool,
    exit_reason: Option<String>,
    next_id: u64,
    next_seq: u64,
    events: VecDeque<(u64, ReplayFrame)>,
    event_bytes: usize,
    calls: BTreeMap<u64, (String, Option<String>, oneshot::Sender<Value>)>,
    pending: BTreeMap<String, requests::NativeRequest>,
    reply_writes: usize,
    turns: idle::TurnGate,
    subscribed: BTreeSet<String>,
    team_roots: BTreeMap<String, crate::services::mcp_team::NativeTeamRootLease>,
    // Keep the native completion across UI reconnects and normal event-buffer eviction.
    login_start: Option<Value>,
    login_completion: Option<Value>,
    account_epoch: u64,
}

impl Session {
    fn buffer_start(&self) -> u64 {
        self.events.front().map_or(self.next_seq, |entry| entry.0)
    }

    fn can_replay(&self, since: u64) -> bool {
        (self.buffer_start()..=self.next_seq).contains(&since)
    }


}

pub(crate) fn terminal_turn_status(status: &str) -> bool {
    matches!(status, "completed" | "failed" | "interrupted" | "cancelled")
}

fn thread_id(value: &Value) -> Option<&str> {
    value["threadId"].as_str().or_else(|| value["thread"]["id"].as_str()).filter(|id| !id.is_empty())
}

// Same contract as the old Go manager: reading stored history is not a subscription.
fn needs_subscription(method: &str) -> bool {
    matches!(method, "turn/start" | "thread/queue/add" | "thread/queue/start" |
        "thread/compact/start" | "thread/shellCommand" | "review/start" | "thread/settings/update")
}

// Local Android's outer app boundary replaces the CLI's default nested sandbox.
// Explicit native profiles (including read-only) and approval policies remain
// authoritative. The remote bridge must never inherit Android's default.
fn local_permission_default(method: &str, params: &mut Value, android_local: bool) {
    if !android_local || method != "thread/start" {
        return;
    }
    let Some(obj) = params.as_object_mut() else { return; };
    if ["permissions", "sandbox", "sandboxPolicy"].iter().any(|key|
        obj.get(*key).is_some_and(|value| !value.is_null())) {
        return;
    }
    // Use the official legacy wire fields, also understood by older App Servers.
    // Do not send a named profile AND a legacy policy in the same request.
    obj.remove("permissions");
    // A resumed/forked thread or later turn inherits its native execution scope.
    // Only a new thread without an explicit policy receives the launch default.
    obj.remove("sandboxPolicy");
    obj.insert("sandbox".into(), json!("danger-full-access"));
}

fn changes_subscription(method: &str) -> bool {
    matches!(method, "thread/start" | "thread/resume" | "thread/fork" |
        "thread/unsubscribe" | "thread/archive" | "thread/delete" | "thread/revert")
}

fn track_subscription(session: &mut Session, method: &str, params: &Value, result: &Value) {
    match method {
        "thread/start" | "thread/resume" | "thread/fork" => {
            if let Some(id) = thread_id(result) {
                session.subscribed.insert(id.to_owned());
            }
        }
        "thread/unsubscribe" | "thread/archive" | "thread/delete" | "thread/revert" => {
            if let Some(id) = thread_id(params) {
                session.subscribed.remove(id);
                session.turns.revoke_phone_thread(id);
            }
        }
        _ => {}
    }
}

// Keep only the information required to address a running CLI.
struct Binding {
    profile: String,
    label: String,
    shared_server_url: Option<String>,
    component_version: Option<String>,
    rollout: Option<RolloutPaths>,
    execution_id: Option<String>, local_sandbox_enabled: bool,
    cloud_launch: Option<crate::session_runtime::drivers::codex_cloud::CodexCloudLaunch>,
}

#[derive(Deserialize)]
pub(crate) struct LaunchPlan {
    profile: Option<String>,
    argv: Vec<String>,
    cwd: String,
    env: BTreeMap<String, String>,
    label: String,
    shared_server_url: Option<String>,
    component_version: Option<String>,
    rollout: Option<RolloutPaths>,
    execution_id: Option<String>,
}

const SHARED_SOCKET_ID: &str = "__AGC_SOCKET_ID_";

impl LaunchPlan {
    pub(crate) fn execution_id(&self) -> Option<&str> { self.execution_id.as_deref() }
    pub(crate) fn profile(&self) -> &str { self.profile.as_deref().unwrap_or("default") }

    fn shared_server_url(&self) -> Option<String> {
        self.shared_server_url.as_ref().map(|url| {
            match self.execution_id.as_deref().and_then(|id| id.get(..16)) {
                Some(id) => url.replace(SHARED_SOCKET_ID, id),
                None => url.clone(),
            }
        })
    }

    fn launch_argv(&self) -> Vec<String> {
        let Some(template) = self.shared_server_url.as_deref().and_then(|url| url.strip_prefix("unix://")) else {
            return self.argv.clone();
        };
        let Some(url) = self.shared_server_url() else { return self.argv.clone(); };
        let socket = url.strip_prefix("unix://").unwrap_or(template);
        self.argv.iter().map(|arg| arg.replace(template, socket)).collect()
    }

    fn execution_record(&self) -> io::Result<Option<std::path::PathBuf>> {
        self.execution_id.as_deref().map(crate::runtime_stdio::fresh_execution_record).transpose()
    }

    pub(crate) fn direct(binary: &str) -> io::Result<Self> {
        Ok(Self {
            profile: None,
            argv: vec![binary.into(), "app-server".into()],
            cwd: std::env::current_dir()?.to_string_lossy().into_owned(),
            env: std::env::vars_os()
                .filter_map(|(key, value)| {
                    Some((key.into_string().ok()?, value.into_string().ok()?))
                })
                .collect(),
            label: binary.into(),
            shared_server_url: None,
            component_version: None,
            execution_id: None,
            rollout: std::env::var_os("CODEX_HOME")
                .filter(|home| !home.is_empty())
                .map(std::path::PathBuf::from)
                .or_else(|| {
                    std::env::var_os("HOME")
                        .map(|home| std::path::PathBuf::from(home).join(".codex"))
                })
                .filter(|home| home.is_absolute())
                .map(|home| RolloutPaths {
                    guest: home.clone(),
                    host: home,
                }),
        })
    }

    pub(crate) fn read(path: &str) -> io::Result<Self> {
        use std::io::Read;
        let mut bytes = Vec::new();
        std::fs::File::open(path)?
            .take(256 * 1024 + 1)
            .read_to_end(&mut bytes)?;
        if bytes.len() > 256 * 1024 {
            return Err(io::Error::other("Codex launch plan is too large"));
        }
        Ok(serde_json::from_slice(&bytes)?)
    }
}

#[derive(Deserialize)]
struct Rpc {
    method: String,
    #[serde(default)]
    params: Value,
    timeout_ms: Option<u64>,
}

fn failed(message: &str) -> Value {
    json!({"success": false, "error": message, "codex_unavailable": true, "outcome": "notDispatched"})
}

// These standard JSON-RPC rejections have not applied the requested operation.
// Application/internal errors may follow partial work; do not classify them blindly.
fn native_rpc_error(error: &Value) -> Value {
    let mut reply = json!({"success": false, "error": error["message"], "code": error["code"],
        "data": error["data"]});
    match error["code"].as_i64() {
        Some(-32601) => reply["outcome"] = json!("notSupported"),
        Some(-32602) => reply["outcome"] = json!("notDispatched"),
        _ => {}
    }
    reply
}

fn not_dispatched(message: &str) -> Value {
    json!({"success": false, "error": message, "outcome": "notDispatched"})
}

fn unknown_outcome(message: &str) -> Value {
    json!({"success": false, "error": message, "outcome": "unknown"})
}

#[path = "codex_stdio/text_batch.rs"]
mod text_batch;
#[path = "codex_stdio/team.rs"]
mod team;
#[path = "codex_stdio/account_observation.rs"]
mod account_observation;

impl Codex {
    pub(crate) fn generation(&self) -> u64 { self.generation }
    pub(crate) fn profile(&self) -> &str { &self.binding.profile }
    pub(crate) fn execution_id(&self) -> Option<&str> { self.binding.execution_id.as_deref() }
    pub(crate) fn rollout_paths(&self) -> Option<RolloutPaths> { self.binding.rollout.clone() }
    pub(crate) fn cloud_launch(&self) -> Option<crate::session_runtime::drivers::codex_cloud::CodexCloudLaunch> { self.binding.cloud_launch.clone() }
    pub(crate) fn binding(&self) -> Value {
        json!({"success": true, "bound": true, "generation": self.generation(),
            "execution_id": self.execution_id(), "executable": self.binding.label,
            "profile": self.profile(),
            "shared_server_url": self.binding.shared_server_url,
            "component_version": self.binding.component_version})
    }
    pub(crate) async fn running(&self) -> bool {
        self.inner.lock().await.running && !*self.stop_requested.borrow()
    }
    pub(crate) fn is_running_fast(&self) -> bool {
        self.running.load(Ordering::Acquire) && !*self.stop_requested.borrow()
    }

    pub(crate) async fn start(
        core: &str,
        plan: LaunchPlan,
        shutdown: watch::Sender<bool>,
    ) -> io::Result<Self> {
        if !std::path::Path::new(core).is_absolute()
            || !plan
                .argv
                .first()
                .is_some_and(|exe| std::path::Path::new(exe).is_absolute())
            || !std::path::Path::new(&plan.cwd).is_absolute()
        {
            return Err(io::Error::other(
                "runtime core and Codex paths must be absolute",
            ));
        }
        if !crate::services::storage::shared_profile(plan.profile()) {
            return Err(io::Error::new(io::ErrorKind::InvalidInput, "Invalid Codex storage profile"));
        }
        let profile = plan.profile().to_owned();
        let record = plan.execution_record()?;
        if plan.shared_server_url.as_deref().is_some_and(|url| url.contains(SHARED_SOCKET_ID)) && record.is_none() {
            return Err(io::Error::other("Shared Codex socket requires an execution record"));
        }
        let launch = serde_json::to_vec(&json!({
            "argv": plan.launch_argv(), "env": plan.env, "owned_tree": true,
        }))?;
        if launch.len() > 256 * 1024 {
            return Err(io::Error::other("Codex launch request is too large"));
        }
        let (mut child, writer, mut reader, mut errors) = launch_runtime(
            std::path::Path::new(core), std::path::Path::new(&plan.cwd), &launch, record.as_deref()
        ).await?;
        let rt_launch = std::path::Path::new(&plan.argv[0]).file_name().and_then(|name| name.to_str()) == Some("libagclio_rt.so");
        let stderr_tail: Arc<Mutex<Vec<u8>>> = Arc::new(Mutex::new(Vec::new()));
        let tail_sink = stderr_tail.clone();
        let mut drain = tokio::spawn(async move {
            let mut buf = [0u8; 4096];
            while let Ok(n) = errors.read(&mut buf).await {
                if n == 0 {
                    break;
                }
                let mut tail = tail_sink.lock().await;
                tail.extend_from_slice(&buf[..n]);
                if tail.len() > STDERR_TAIL_MAX {
                    let excess = tail.len() - STDERR_TAIL_MAX;
                    tail.drain(..excess);
                }
            }
        });

        let (events, _) = broadcast::channel(event_broadcast_capacity());
        let (reaped_tx, reaped) = watch::channel(false);
        let server = Self {
            inner: Arc::new(Mutex::new(Session {
                running: true,
                ..Session::default()
            })),
            running: Arc::new(AtomicBool::new(true)),
            writer: Arc::new(Mutex::new(Some(writer))),
            events,
            projector: NativeProjectionQueue::default(),
            binding: Arc::new(Binding {
                profile, shared_server_url: plan.shared_server_url(), label: plan.label,
                component_version: plan.component_version, rollout: plan.rollout, execution_id: plan.execution_id,
                local_sandbox_enabled: plan.env.get("AGCLIO_LOCAL_CLI_SANDBOX").is_some_and(|v| v == "1"),
                cloud_launch: plan.argv.first().map(|bin| crate::session_runtime::drivers::codex_cloud::CodexCloudLaunch {
                    core: core.to_owned(), binary: bin.clone(), cwd: plan.cwd.clone(), env: plan.env.clone(),
                }),
            }),
            model_instructions_gate: Arc::new(Mutex::new(())),
            generation: next_generation(),
            subscription_gates: Arc::new(std::sync::Mutex::new(BTreeMap::new())),
            stop_requested: shutdown.clone(),
            reaped,
            phone: Arc::default(),
            video: None,
            last_activity: Arc::new(std::sync::Mutex::new(std::time::Instant::now())),
        };
        let receiver = server.clone();
        let stopping = shutdown.subscribe();
        tokio::spawn(async move {
            let mut line = Vec::new();
            let reason = loop {
                reset_protocol_read_buffer(&mut line);
                let limit = max_line();
                let mut bounded = (&mut reader).take(limit as u64 + 1);
                let read = tokio::select! {
                    _ = crate::wait_for_shutdown(stopping.clone()) => break None,
                    result = bounded.read_until(b'\n', &mut line) => result,
                };
                match read {
                    Ok(n) if n > 0 && n <= limit && line.iter().all(u8::is_ascii_whitespace) => continue,
                    Ok(n) if n > 0 && n <= limit => {
                        match serde_json::from_slice::<Value>(&line) {
                            Ok(value) if value.is_object() => receiver.receive_read_line(value, n, &mut reader, limit, &stopping).await,
                            // Do not silently skip a corrupted protocol frame,
                            // which could have carried a completion or approval.
                            _ => break Some("Invalid Codex JSON-RPC frame"),
                        }
                    }
                    Ok(0) => break Some("Codex CLI closed its protocol output"),
                    Ok(_) => break Some("Codex JSON-RPC frame exceeded limit"),
                    Err(_) => break Some("Codex protocol stream read failed"),
                }
            };
            // EOF can precede the natural supervisor exit by a few milliseconds.
            // Observe status before sending any cleanup signal; never report a
            // status induced by our own termination as the original failure.
            let natural_status = if reason == Some("Codex CLI closed its protocol output") && !*receiver.stop_requested.borrow() {
                tokio::time::timeout(Duration::from_millis(150), child.wait()).await.ok().and_then(Result::ok)
            } else { None };
            let mut detail = reason.map(|reason| exit_diagnostic(reason, natural_status));
            if rt_launch && reason.is_some() && !*receiver.stop_requested.borrow() {
                // After a real exit, allow the bounded stderr drain to finish.
                if natural_status.is_some() {
                    let _ = tokio::time::timeout(Duration::from_millis(25), &mut drain).await;
                }
                if let Some(reported) = reported_rt_failure(&stderr_tail.lock().await) {
                    if let Some(detail) = detail.as_mut() {
                        detail.push_str("; ");
                        detail.push_str(&reported);
                    }
                }
            }
            {
                let mut session = receiver.inner.lock().await;
                session.running = false;
                receiver.running.store(false, Ordering::Release);
                session.exit_reason = detail.clone();
                session.calls.clear();
                session.pending.clear();
                session.turns.clear_on_exit();
                session.subscribed.clear();
                session.team_roots.clear();
                session.login_start = None;
                let frame = receiver.state_frame(&session, "exited", detail.as_deref());
                let _ = receiver.events.send(frame.clone());
            };
            // Take the single sender, then finish it after all previously
            // admitted frames, without making OS process reaping wait on UI/storage.
            receiver.finish_projector(detail.clone().unwrap_or_else(|| "Codex app-server stopped before a native terminal receipt".to_owned()));
            drop((reader, line));
            // The Android owner can now detect that this sidecar generation is gone.
            shutdown.send_replace(true);
            let term_result = terminate(&mut child).await;
            drain.abort();
            if let Some(exit_reason) = reason {
                let raw_tail = stderr_tail.lock().await;
                if !raw_tail.is_empty() {
                    let redacted = crate::daemon_host::redact_secrets(&String::from_utf8_lossy(&raw_tail));
                    let snippet = redacted.trim();
                    if !snippet.is_empty() {
                        eprintln!("[codex_stdio] exited ({exit_reason}); stderr tail:\n{snippet}");
                    }
                }
            }
            if term_result.is_ok_and(|status| status.code().is_some_and(|code| code != 125)) {
                reaped_tx.send_replace(true);
            }
        });
        let init = server.call("initialize", json!({
            "clientInfo": {"name": "agclio", "title": "Agclio", "version": crate::version()},
            "capabilities": {"experimentalApi": true, "requestAttestation": false,
                "optOutNotificationMethods": ["turn/moderationMetadata", "rawResponseItem/completed", "rawResponse/completed"]}
        }), Duration::from_secs(45)).await;
        if init["success"] != true {
            let cleanup = server.stop().await;
            let reason = server.inner.lock().await.exit_reason.clone();
            let message = match reason.as_deref() {
                Some("Codex CLI closed its protocol output") =>
                    "Codex app-server process exited before protocol initialization".to_owned(),
                Some(reason) => format!("Codex app-server protocol initialization failed: {reason}"),
                None => "Codex app-server protocol initialization failed".to_owned(),
            };
            return Err(io::Error::other(match cleanup {
                Ok(()) => message,
                Err(error) => format!("{message}; cleanup: {error}"),
            }));
        }
        if let Err(error) = server.write(&json!({"method": "initialized"})).await {
            return Err(match server.stop().await {
                Ok(()) => error,
                Err(cleanup) => io::Error::other(format!("{error}; cleanup: {cleanup}")),
            });
        }
        Ok(server)
    }

    pub(crate) async fn stop(&self) -> io::Result<()> {
        self.stop_requested.send_replace(true);
        self.wait_for_reap().await
    }

    async fn wait_for_reap(&self) -> io::Result<()> {
        let mut reaped = self.reaped.clone();
        timeout(STOP_REAP_TIMEOUT, reaped.wait_for(|done| *done))
            .await.map_err(|_| io::Error::other("Codex process did not exit"))?
            .map_err(|_| io::Error::other("Codex process supervisor lost"))?;
        Ok(())
    }

    async fn write(&self, value: &Value) -> io::Result<()> {
        self.write_until(value, Instant::now() + STDIN_WRITE_TIMEOUT)
            .await
            .map_err(|(_, msg)| io::Error::other(msg))
    }

    /// Returns `Err((true, msg))` when zero bytes were written (safe to roll back TurnGate
    /// and report `notDispatched`), or `Err((false, msg))` when a partial write may have occurred.
    fn touch_activity(&self) {
        *self.last_activity.lock().unwrap_or_else(|e| e.into_inner()) = std::time::Instant::now();
    }

    async fn write_until(&self, value: &Value, deadline: Instant) -> Result<(), (bool, String)> {
        self.touch_activity();
        let mut bytes = serde_json::to_vec(value).map_err(|e| (true, e.to_string()))?;
        bytes.push(b'\n');
        let mut writer = timeout_at(deadline, self.writer.lock()).await
            .map_err(|_| (true, "Codex writer admission timed out".to_owned()))?;
        if *self.stop_requested.borrow() || Instant::now() >= deadline {
            return Err((true, "Codex input is stopping or deadline expired".to_owned()));
        }
        let Some(pipe) = writer.as_mut() else {
            return Err((true, "Codex input is closed".to_owned()));
        };
        match timeout_at(deadline, pipe.write_all(&bytes)).await {
            Ok(Ok(())) => Ok(()),
            _ => {
                // A partially written line cannot share the pipe with a later RPC.
                writer.take();
                self.stop_requested.send_replace(true);
                Err((false, "Codex input failed or timed out".to_owned()))
            }
        }
    }

    async fn call(&self, method: &str, params: Value, limit: Duration) -> Value {
        let deadline = Instant::now() + limit;
        let (id, rx) = {
            let mut session = self.inner.lock().await;
            if !session.running || *self.stop_requested.borrow() {
                return failed("Codex app-server is unavailable");
            }
            if Instant::now() >= deadline {
                return not_dispatched("Codex RPC deadline expired");
            }
            session.next_id += 1;
            let id = session.next_id;
            let (tx, rx) = oneshot::channel();
            let login_id = (method == "account/login/cancel")
                .then(|| params["loginId"].as_str().map(str::to_owned)).flatten();
            if method == "turn/start" {
                session.turns.admit(id, &params);
            } else if method == "turn/interrupt" {
                session.turns.interrupt_phone_turn(&params);
            }
            session.turns.admit_goal(id, method, &params);
            session.calls.insert(id, (method.to_owned(), login_id, tx));
            (id, rx)
        };
        // RPC admission owns this entire call, including the serialized stdio write.
        let request = if params.is_null() {
            json!({"id": id, "method": method})
        } else {
            json!({"id": id, "method": method, "params": params})
        };
        let write_deadline = deadline.min(Instant::now() + STDIN_WRITE_TIMEOUT);
        let result = match self.write_until(&request, write_deadline).await {
            Ok(()) => match timeout_at(deadline, rx).await {
                Ok(Ok(reply)) => match reply.get("error") {
                    Some(error) => native_rpc_error(error),
                    None => account_observation::rpc_receipt(&reply),
                },
                Ok(Err(_)) => {
                    let session = self.inner.lock().await;
                    let reason = session.exit_reason.as_deref().unwrap_or("Codex app-server response channel closed");
                    unknown_outcome(&format!("{}: {reason}", request["method"].as_str().unwrap_or("Codex RPC")))
                }
                Err(_) => unknown_outcome(&format!(
                    "{}: Codex RPC response timed out", request["method"].as_str().unwrap_or("Codex RPC")
                )),
            },
            Err((unwritten, error)) => {
                if unwritten {
                    let mut session = self.inner.lock().await;
                    session.calls.remove(&id);
                    session.turns.cancel_unwritten(id);
                    return not_dispatched(&format!(
                        "{}: {error}", request["method"].as_str().unwrap_or("Codex RPC")
                    ));
                }
                unknown_outcome(&format!(
                    "{}: {error}", request["method"].as_str().unwrap_or("Codex RPC")
                ))
            }
        };
        self.inner.lock().await.calls.remove(&id);
        result
    }

    // The first eligible visible frame always uses the ordinary receiver. Only
    // complete adjacent lines already held by BufReader may enter a second,
    // combined notification, before any native sequence or store revision exists.
    async fn receive_read_line<R: tokio::io::AsyncRead + Unpin>(
        &self, value: Value, n: usize, reader: &mut tokio::io::BufReader<R>,
        limit: usize, stopping: &watch::Receiver<bool>,
    ) {
        let owner = if !reader.buffer().is_empty() && self.events.receiver_count() == 0 {
            text_batch::TextOwner::after_visible_text(&value)
        } else { None };
        self.receive_with_len(value, n).await;
        // Keep active legacy raw observers on their ordinary frame path.
        if let Some(owner) = owner {
            if !*stopping.borrow() && self.events.receiver_count() == 0 {
                if let Some((value, consumed)) = text_batch::next_batch(&owner, reader.buffer(), limit) {
                    reader.consume(consumed);
                    self.receive_with_len(value, consumed).await;
                }
            }
        }
    }

    #[cfg(test)]
    async fn receive(&self, value: Value) {
        self.receive_with_len(value, 256).await;
    }

    async fn receive_with_len(&self, mut value: Value, raw_line_len: usize) {
        self.touch_activity();
        let mut session = self.inner.lock().await;
        let Some(method) = value["method"].as_str() else {
            if let Some(id) = value["id"].as_u64() {
                session.turns.reply(id, &value);
            }
            if let Some((method, login_id, tx)) = value["id"]
                .as_u64()
                .and_then(|id| session.calls.remove(&id))
            {
                // Capture the notification boundary at the native stdio
                // reader, not later when the HTTP task resumes.
                value["_agclio_event_next_seq"] = json!(session.next_seq);
                session.observe_account_reply(&method, &mut value);
                if let Some(result) = value.get("result") {
                    match method.as_str() {
                        "account/login/start" => {
                            // A native completion can precede the start reply.
                            if result["loginId"].is_string() &&
                                session.login_completion.as_ref().and_then(|v| v.get("loginId")) != result.get("loginId") {
                                session.login_start = Some(result.clone());
                            }
                        }
                        "account/login/cancel" => {
                            if matches!(result["status"].as_str(), Some("canceled" | "notFound")) &&
                                login_id.as_deref().is_some_and(|id| session.login_start.as_ref()
                                    .and_then(|v| v["loginId"].as_str()) == Some(id)) {
                                session.login_start = None;
                            }
                        }
                        _ => {}
                    }
                }
                let _ = tx.send(value);
            }
            return;
        };
        if method == "item/tool/call" && value.get("id").is_some() {
            drop(session);
            let owner = self.clone();
            tokio::spawn(async move {
                if value["params"]["tool"]==extension::NAME && value["params"]["namespace"].is_null() {owner.handle_extension_call(value).await;}
                else{owner.handle_phone_call(value).await;}
            });
            return;
        }
        if value.get("id").is_none() {
            session.turns.event(method, &value["params"]);
        }
        let seq = session.next_seq;
        let mut frame = json!({"type": "bridge_line", "seq": seq});
        let mut recycle_after_relogin = false;
        if let Some(id) = value.get("id") {
            let supported = matches!(
                method,
                "item/commandExecution/requestApproval"
                    | "item/fileChange/requestApproval"
                    | "item/permissions/requestApproval"
                    | "item/tool/requestUserInput"
                    | "mcpServer/elicitation/request"
                    | "applyPatchApproval"
                    | "execCommandApproval"
            );
            if !supported {
                let reply_frame = json!({"id": id, "error": {
                    "code": -32601, "message": "Unsupported Codex request",
                }});
                drop(session);
                let sender = self.clone();
                tokio::spawn(async move {
                    let _ = sender.write(&reply_frame).await;
                });
                return;
            }
            frame["key"] = json!(session.record_request(self.generation, seq, id, &value));
        } else if method == "serverRequest/resolved" {
            if let Some(key) = session.resolve_request(&value["params"]) {
                frame["key"] = json!(key);
            }
        } else if method == "account/login/completed" {
            let completion = &value["params"];
            if session.login_start.as_ref().and_then(|v| v.get("loginId")) == completion.get("loginId") {
                session.login_start = None;
            }
            session.login_completion = Some(completion.clone());
            if completion["success"].as_bool() == Some(true) {
                recycle_after_relogin = true;
            }
        } else if method == "thread/started" {
            if let Some(id) = thread_id(&value["params"]) {
                session.subscribed.insert(id.to_owned());
            }
        } else if matches!(method, "thread/closed" | "thread/deleted" | "thread/archived") {
            if let Some(id) = thread_id(&value["params"]) {
                session.subscribed.remove(id);
                session.team_roots.remove(id);
            }
        }
        session.observe_account_event(method, &value["params"], &mut frame);
        frame["data"] = value;
        session.next_seq += 1;
        let frame = Arc::new(frame);
        let replay_entry = if self.events.receiver_count() > 0 {
            let wire: Utf8Bytes = frame.to_string().into();
            let _ = self.events.send(wire.clone());
            ReplayFrame::Wire(wire)
        } else {
            ReplayFrame::Json(raw_line_len.saturating_add(64), frame.clone())
        };
        session.event_bytes += replay_entry.approx_len();
        session.events.push_back((seq, replay_entry));
        let max_ev = max_events();
        let max_bytes = event_bytes();
        while session.events.len() > 1 && (session.events.len() > max_ev || session.event_bytes > max_bytes) {
            if let Some((_, old)) = session.events.pop_front() {
                session.event_bytes -= old.approx_len();
            }
        }
        drop(session);
        // Do not hold the native session mutex across bounded backpressure:
        // the projector may need to inspect its pending requests and account.
        self.publish_to_projector(frame).await;
        if recycle_after_relogin {
            let codex = self.clone();
            tokio::spawn(async move {
                // Give clients a brief window to receive `account/login/completed`, then
                // retire the old app-server process so subsequent requests wake a fresh
                // daemon with the new OAuth token (prevents codex #69820 401 token_revoked).
                tokio::time::sleep(Duration::from_millis(1500)).await;
                for _ in 0..10 {
                    if *codex.stop_requested.borrow() {
                        return;
                    }
                    if codex.stop_if_idle().await.unwrap_or(false) {
                        return;
                    }
                    tokio::time::sleep(Duration::from_secs(3)).await;
                }
            });
        }
    }

    /// Exactly one authoritative projector per native generation; observers
    /// must keep using the broadcast/replay contract.
    pub(crate) fn subscribe_projector(&self) -> Option<mpsc::Receiver<NativeProjectionEvent<Arc<Value>>>> {
        self.projector.subscribe(event_broadcast_capacity(),||self.is_running_fast())
    }

    async fn publish_to_projector(&self, frame: Arc<Value>) {
        NativeProjectionQueue::send(self.projector.sender(),frame).await;
    }

    fn finish_projector(&self, reason: String) {
        self.projector.finish(reason);
    }

    fn state_frame(&self, state: &Session, event: &str, error: Option<&str>) -> Utf8Bytes {
        json!({"type": "bridge_state", "event": event, "error": error, "state": {
            "running": state.running, "generation": self.generation, "next_seq": state.next_seq,
            "buffer_start": state.buffer_start(),
            "pending": state.pending_snapshot(),
            "login_start": state.login_start,
            "login_completion": state.login_completion,
        }})
        .to_string()
        .into()
    }

    fn thread_gate(&self, id: &str) -> Arc<Mutex<()>> {
        let mut gates = self.subscription_gates.lock().unwrap_or_else(|e| e.into_inner());
        if gates.len() > 256 {
            gates.retain(|_, gate| Arc::strong_count(gate) > 1);
        }
        gates.entry(id.to_owned()).or_insert_with(|| Arc::new(Mutex::new(()))).clone()
    }

    pub(crate) fn routes<S: Clone + Send + Sync + 'static>(self) -> Router<S> {
        protocol_routes().layer(Extension(self))
    }
}

mod http;
pub(crate) use self::http::{codex_status, protocol_routes};
mod phone;
mod subscription;
mod video;
pub(crate) use crate::services::video_transport::VideoMcp;
mod extension;

#[cfg(test)]
mod subscription_tests;
mod idle;
pub(crate) mod config_layer;
mod model_instructions;
pub(crate) mod requests;
pub(crate) mod session_routes;
