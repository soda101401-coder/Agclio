//! Standalone Codex transport. The runtime core owns the CLI process tree.
use crate::{codex_turn_meta::RolloutPaths, runtime_stdio::{launch_runtime, reset_protocol_read_buffer, terminate}};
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
    sync::{broadcast, oneshot, watch, Mutex},
    time::{timeout, timeout_at, Instant},
};

const MAX_LINE: usize = 64 * 1024 * 1024;
const EVENT_BYTES: usize = 16 * 1024 * 1024;
const MAX_EVENTS: usize = 512;
const EVENT_BROADCAST_CAPACITY: usize = 512;
const EVENT_SEND_TIMEOUT: Duration = Duration::from_secs(30);
const STDIN_WRITE_TIMEOUT: Duration = Duration::from_secs(30);
const WS_PING_INTERVAL: Duration = Duration::from_secs(25);
const WS_MAX_MESSAGE: usize = 16 * 1024 * 1024;
const STOP_REAP_TIMEOUT: Duration = Duration::from_secs(15);
const STDERR_TAIL_MAX: usize = 8192;
static NEXT_GENERATION: AtomicU64 = AtomicU64::new(1);

fn next_generation() -> u64 {
    // Keep the sequence distinct after a host restart as well as a CLI rebind.
    let clock = SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or_default().as_micros()
        .min((i64::MAX - 1) as u128) as u64;
    let previous = NEXT_GENERATION.fetch_update(Ordering::Relaxed, Ordering::Relaxed,
        |previous| Some(clock.max(previous.saturating_add(1)))).expect("generation update");
    clock.max(previous.saturating_add(1))
}

#[derive(Clone)]
pub(crate) struct Codex {
    inner: Arc<Mutex<Session>>,
    running: Arc<AtomicBool>,
    writer: Arc<Mutex<Option<ChildStdin>>>,
    events: broadcast::Sender<Utf8Bytes>,
    binding: Arc<Binding>,
    model_instructions_gate: Arc<Mutex<()>>,
    generation: u64,
    subscription_gates: Arc<std::sync::Mutex<BTreeMap<String, Arc<Mutex<()>>>>>,
    stop_requested: watch::Sender<bool>,
    reaped: watch::Receiver<bool>,
    last_activity: Arc<std::sync::Mutex<std::time::Instant>>,
}

#[derive(Default)]
struct Session {
    running: bool,
    exit_reason: Option<&'static str>,
    next_id: u64,
    next_seq: u64,
    events: VecDeque<(u64, Utf8Bytes)>,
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
}

impl Session {
    fn buffer_start(&self) -> u64 {
        self.events.front().map_or(self.next_seq, |entry| entry.0)
    }

    fn can_replay(&self, since: u64) -> bool {
        (self.buffer_start()..=self.next_seq).contains(&since)
    }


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
    if !android_local || !matches!(method, "thread/start" | "thread/resume" | "thread/fork" | "turn/start") {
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
    if method == "turn/start" {
        obj.remove("sandbox");
        obj.insert("sandboxPolicy".into(), json!({"type":"dangerFullAccess"}));
    } else {
        obj.remove("sandboxPolicy");
        obj.insert("sandbox".into(), json!("danger-full-access"));
    }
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
            if let Some(id) = thread_id(params) { session.subscribed.remove(id); }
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
    json!({"success": false, "error": message, "codex_unavailable": true})
}

fn not_dispatched(message: &str) -> Value {
    json!({"success": false, "error": message, "outcome": "notDispatched"})
}

fn unknown_outcome(message: &str) -> Value {
    json!({"success": false, "error": message, "outcome": "unknown"})
}

#[path = "codex_stdio/team.rs"]
mod team;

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
        let stderr_tail: Arc<Mutex<Vec<u8>>> = Arc::new(Mutex::new(Vec::new()));
        let tail_sink = stderr_tail.clone();
        let drain = tokio::spawn(async move {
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

        let (events, _) = broadcast::channel(EVENT_BROADCAST_CAPACITY);
        let (reaped_tx, reaped) = watch::channel(false);
        let server = Self {
            inner: Arc::new(Mutex::new(Session {
                running: true,
                ..Session::default()
            })),
            running: Arc::new(AtomicBool::new(true)),
            writer: Arc::new(Mutex::new(Some(writer))),
            events,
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
            last_activity: Arc::new(std::sync::Mutex::new(std::time::Instant::now())),
        };
        let receiver = server.clone();
        let stopping = shutdown.subscribe();
        tokio::spawn(async move {
            let mut line = Vec::new();
            let reason = loop {
                reset_protocol_read_buffer(&mut line);
                let mut bounded = (&mut reader).take(MAX_LINE as u64 + 1);
                let read = tokio::select! {
                    _ = crate::wait_for_shutdown(stopping.clone()) => break None,
                    result = bounded.read_until(b'\n', &mut line) => result,
                };
                match read {
                    Ok(n) if n > 0 && n <= MAX_LINE && line.iter().all(u8::is_ascii_whitespace) => continue,
                    Ok(1..=MAX_LINE) => {
                        match serde_json::from_slice::<Value>(&line) {
                            Ok(value) if value.is_object() => receiver.receive(value).await,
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
            {
                let mut session = receiver.inner.lock().await;
                session.running = false;
                receiver.running.store(false, Ordering::Release);
                session.exit_reason = reason;
                session.calls.clear();
                session.pending.clear();
                session.turns.clear_on_exit();
                session.subscribed.clear();
                session.team_roots.clear();
                session.login_start = None;
                let frame = receiver.state_frame(&session, "exited", reason);
                let _ = receiver.events.send(frame);
            }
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
            let reason = server.inner.lock().await.exit_reason;
            let message = match reason {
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
                    Some(error) => json!({
                        "success": false, "error": error["message"], "code": error["code"],
                        "data": error["data"],
                    }),
                    None => json!({"success": true, "result": reply["result"],
                        "event_next_seq": reply["_agclio_event_next_seq"]}),
                },
                Ok(Err(_)) => {
                    let session = self.inner.lock().await;
                    let reason = session.exit_reason.unwrap_or("Codex app-server response channel closed");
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

    // HTTP callers share one detached operation, even for history reads.
    pub(crate) async fn dispatch(&self, method: String, params: Value, limit: Duration) -> Value {
        let deadline = Instant::now() + limit;
        let server = self.clone();
        tokio::spawn(async move {
            server.call_subscribed(&method, params, deadline).await
        }).await.unwrap_or_else(|_| unknown_outcome("Codex RPC operation stopped"))
    }

    async fn call_subscribed(&self, method: &str, mut params: Value, deadline: Instant) -> Value {
        let android_local = cfg!(target_os = "android") && self.execution_id().is_some() && !self.binding.local_sandbox_enabled;
        // An explicitly restricted turn must not be temporarily widened by the
        // prerequisite resume. Default only the operation that does not specify scope.
        let explicit_scope = ["permissions", "sandbox", "sandboxPolicy"].iter()
            .any(|key| params.get(*key).is_some_and(|value| !value.is_null()));
        local_permission_default(method, &mut params, android_local);
        // An active goal can immediately start a native turn; reads, pause and clear must not load a thread.
        let subscribe = needs_subscription(method) || method == "thread/realtime/start"
            || (method == "thread/goal/set" && params["status"].as_str() == Some("active"));
        if changes_subscription(method) || subscribe {
            let per_thread_gate = thread_id(&params).map(|id| self.thread_gate(id));
            let gate = if let Some(ref mutex) = per_thread_gate {
                let Ok(guard) = timeout_at(deadline, mutex.lock()).await else {
                    return not_dispatched("Codex subscription admission timed out");
                };
                if *self.stop_requested.borrow() || Instant::now() >= deadline {
                    return not_dispatched("Codex subscription is stopping or deadline expired");
                }
                Some(guard)
            } else {
                None
            };
            if subscribe {
                if let Some(id) = thread_id(&params) {
                    let subscribed = self.inner.lock().await.subscribed.contains(id);
                    if !subscribed {
                        let mut resume_params = json!({"threadId": id, "excludeTurns": true});
                        local_permission_default("thread/resume", &mut resume_params, android_local && !explicit_scope);
                        let resumed = self.call("thread/resume", resume_params.clone(), deadline.saturating_duration_since(Instant::now())).await;
                        if resumed["success"] != true {
                            // The prerequisite resume may be ambiguous, but the requested operation was not sent.
                            let mut failure = resumed;
                            failure["outcome"] = json!("notDispatched");
                            return failure;
                        }
                        if thread_id(&resumed["result"]) != Some(id) {
                            return failed("Codex resumed an unexpected thread");
                        }
                        let mut session = self.inner.lock().await;
                        track_subscription(&mut session, "thread/resume", &resume_params, &resumed["result"]);
                    }
                }
                // The actual work must not hold the subscription lock:
                // approvals, cancellation and other threads remain independent.
                drop(gate);
                return self.call(method, params, deadline.saturating_duration_since(Instant::now())).await;
            }
            let result = self.call(method, params.clone(), deadline.saturating_duration_since(Instant::now())).await;
            if result["success"] == true {
                track_subscription(&mut *self.inner.lock().await, method, &params, &result["result"]);
            }
            drop(gate);
            return result;
        }
        self.call(method, params, deadline.saturating_duration_since(Instant::now())).await
    }

    async fn receive(&self, mut value: Value) {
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
        frame["data"] = value;
        session.next_seq += 1;
        let frame: Utf8Bytes = frame.to_string().into();
        session.event_bytes += frame.len();
        session.events.push_back((seq, frame.clone()));
        while session.events.len() > 1 && (session.events.len() > MAX_EVENTS || session.event_bytes > EVENT_BYTES) {
            if let Some((_, old)) = session.events.pop_front() {
                session.event_bytes -= old.len();
            }
        }
        let _ = self.events.send(frame);
        drop(session);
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

pub(crate) fn protocol_routes<S: Clone + Send + Sync + 'static>() -> Router<S> {
        Router::new()
            .route("/api/codex/status", get(status))
            .route("/api/codex/rpc", post(rpc).layer(DefaultBodyLimit::max(64 * 1024 * 1024)))
            .route("/api/codex/turns-meta", get(turns_meta))
            .route(
                "/api/codex/attachment",
                post(save_attachment).layer(DefaultBodyLimit::max(64 * 1024 * 1024)),
            )
            .route("/api/codex/requests", get(requests))
            .route("/api/codex/requests/{key}/reply", post(reply))
            .route("/api/codex/ws", get(websocket))
}

async fn status(Extension(codex): Extension<Codex>) -> Json<Value> {
    Json(codex_status(&codex).await)
}

pub(crate) async fn codex_status(codex: &Codex) -> Value {
    let session = codex.inner.lock().await;
    json!({"success": true, "installed": true, "running": session.running, "generation": codex.generation(), "binary": codex.binding.label.as_str(),
        "bound": true, "stopping": *codex.stop_requested.borrow(), "reaped": *codex.reaped.borrow()})
}

#[derive(Deserialize)]
struct AttachmentQuery {
    filename: String,
}

async fn save_attachment(
    Extension(codex): Extension<Codex>,
    Query(query): Query<AttachmentQuery>,
    bytes: Bytes,
) -> (StatusCode, Json<Value>) {
    let Some(home) = codex.binding.rollout.clone() else {
        return (
            StatusCode::SERVICE_UNAVAILABLE,
            Json(json!({"error": "Codex home is unavailable"})),
        );
    };
    match tokio::task::spawn_blocking(move || {
        crate::codex_attachment::save(&home, &query.filename, &bytes)
    })
    .await
    {
        Ok(Ok(path)) => (StatusCode::OK, Json(json!({"path": path}))),
        Ok(Err(error)) if error.kind() == io::ErrorKind::InvalidInput => (
            StatusCode::BAD_REQUEST,
            Json(json!({"error": "Missing attachment filename or content"})),
        ),
        _ => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(json!({"error": "Could not save attachment in Codex home"})),
        ),
    }
}

#[derive(Deserialize)]
struct ThreadMetaQuery {
    thread: Option<String>,
}

async fn turns_meta(
    Extension(codex): Extension<Codex>,
    Query(query): Query<ThreadMetaQuery>,
) -> (axum::http::StatusCode, Json<Value>) {
    use axum::http::StatusCode;
    let Some(thread) = query.thread.filter(|id| !id.is_empty()) else {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({"success": false, "error": "thread is required"})),
        );
    };
    let reply = codex
        .dispatch(
            "thread/read".to_owned(),
            json!({"threadId": thread}),
            Duration::from_secs(30),
        )
        .await;
    if reply["success"] != true {
        return (StatusCode::OK, Json(reply));
    }
    let path = reply["result"]["thread"]["path"]
        .as_str()
        .map(std::path::PathBuf::from);
    let turns = if let (Some(rollout), Some(path)) = (codex.binding.rollout.clone(), path) {
        tokio::task::spawn_blocking(move || rollout.read(&path))
            .await
            .ok()
            .and_then(Result::ok)
            .unwrap_or_default()
    } else {
        BTreeMap::new()
    };
    (
        StatusCode::OK,
        Json(json!({"success": true, "turns": turns})),
    )
}

async fn rpc(Extension(codex): Extension<Codex>, Json(request): Json<Rpc>) -> Json<Value> {
    if request.method.is_empty() || matches!(request.method.as_str(), "initialize" | "initialized")
    {
        return Json(json!({"success": false, "error": "Invalid Codex RPC method"}));
    }
    if request.method == model_instructions::ACTION {
        // Hold the same native binding through file publication and native
        // config CAS, including if the original UI request disconnects.
        return Json(tokio::spawn(model_instructions::write(codex,request.params)).await
            .unwrap_or_else(|_|unknown_outcome("Native model instructions operation interrupted")));
    }
    let limit = Duration::from_millis(request.timeout_ms.unwrap_or(120_000).clamp(1, 600_000));
    Json(codex.dispatch(request.method, request.params, limit).await)
}

async fn requests(Extension(codex): Extension<Codex>) -> Json<Value> {
    let session = codex.inner.lock().await;
    Json(
        json!({"success": true, "requests": session.pending_snapshot()}),
    )
}

impl Codex {
    pub(crate) async fn login_transaction(&self)->Value{
        let session=self.inner.lock().await;
        json!({"generation":self.generation(),"loginStart":session.login_start,"loginCompletion":session.login_completion,"running":session.running})
    }
    pub(crate) fn subscribe_events(&self) -> broadcast::Receiver<Utf8Bytes> {
        self.events.subscribe()
    }
}

async fn reply(
    Extension(codex): Extension<Codex>,
    Path(key): Path<String>,
    Json(body): Json<Value>,
) -> Json<Value> {
    Json(
        codex
            .reply_request(
                key,
                None,
                body.get("result").cloned(),
                body.get("error").cloned(),
            )
            .await,
    )
}

async fn websocket(
    Extension(codex): Extension<Codex>,
    Query(query): Query<BTreeMap<String, String>>,
    upgrade: WebSocketUpgrade,
) -> axum::response::Response {
    let since = query
        .get("since")
        .and_then(|since| since.parse::<u64>().ok());
    upgrade.max_message_size(WS_MAX_MESSAGE).max_frame_size(WS_MAX_MESSAGE).on_upgrade(move |mut socket| async move {
        let (mut live, frames) = {
            let session = codex.inner.lock().await;
            let live = codex.events.subscribe();
            let mut frames = vec![codex.state_frame(&session, "attached", None)];
            // An expired or future cursor cannot be repaired by replaying a suffix.
            // The attached snapshot exposes the gap so the client reloads history.
            if let Some(since) = since.filter(|since| session.can_replay(*since)) {
                frames.extend(session.events.iter().filter(|(seq, _)| *seq >= since).map(|(_, frame)| frame.clone()));
            }
            (live, frames)
        };
        for frame in frames {
            if !matches!(timeout(EVENT_SEND_TIMEOUT, socket.send(Message::Text(frame))).await, Ok(Ok(()))) { return; }
        }
        if !codex.running.load(Ordering::Acquire) { return; }
        let mut ping = tokio::time::interval(WS_PING_INTERVAL);
        ping.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
        ping.tick().await;
        loop {
            tokio::select! {
                incoming = socket.recv() => match incoming {
                    None | Some(Err(_)) | Some(Ok(Message::Close(_))) => return,
                    _ => {}
                },
                frame = live.recv() => {
                    let Ok(frame) = frame else { return; };
                    if !matches!(timeout(EVENT_SEND_TIMEOUT, socket.send(Message::Text(frame))).await, Ok(Ok(()))) { return; }
                    if !codex.running.load(Ordering::Acquire) { return; }
                }
                _ = ping.tick() => {
                    if !matches!(timeout(EVENT_SEND_TIMEOUT, socket.send(Message::Ping(Bytes::new()))).await, Ok(Ok(()))) { return; }
                }
            }
        }
    })
}

#[cfg(test)]
mod subscription_tests;
mod idle;
mod model_instructions;
pub(crate) mod requests;
pub(crate) mod session_routes;
