//! Standalone Codex transport. The runtime core owns the CLI process tree.
use crate::{codex_turn_meta::RolloutPaths, runtime_stdio::{launch_runtime_inherited_stderr, terminate}};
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
    generation: u64,
    subscription_gates: Arc<std::sync::Mutex<BTreeMap<String, Arc<Mutex<()>>>>>,
    stop_requested: watch::Sender<bool>,
    reaped: watch::Receiver<bool>,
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
    pending: BTreeMap<String, (Value, Value)>,
    // Keep correlation for replies admitted to the writer, without presenting
    // them as pending or permitting a second answer.
    answered: VecDeque<(Value, String)>,
    subscribed: BTreeSet<String>,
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

    fn pending_snapshot(&self) -> Vec<&Value> {
        let mut pending: Vec<&Value> = self.pending.values().map(|(_, value)| value).collect();
        pending.sort_by_key(|value| value["seq"].as_u64().unwrap_or(0));
        pending
    }

    fn take_reply(&mut self, key: &str) -> Option<Value> {
        let (id, _) = self.pending.remove(key)?;
        self.answered.push_back((id.clone(), key.to_owned()));
        // Bounded correlation history; no user data or reply payload is retained.
        while self.answered.len() > 128 {
            self.answered.pop_front();
        }
        Some(id)
    }

    fn resolve_request(&mut self, id: &Value) -> Option<String> {
        if let Some(key) = self.pending.iter()
            .find(|(_, (pending_id, _))| pending_id == id)
            .map(|(key, _)| key.clone()) {
            self.pending.remove(&key);
            return Some(key);
        }
        let position = self.answered.iter().position(|(answered_id, _)| answered_id == id)?;
        self.answered.remove(position).map(|(_, key)| key)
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
    label: String,
    shared_server_url: Option<String>,
    component_version: Option<String>,
    rollout: Option<RolloutPaths>,
    execution_id: Option<String>,
    local_sandbox_enabled: bool,
}

#[derive(Deserialize)]
pub(crate) struct LaunchPlan {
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

impl Codex {
    pub(crate) fn generation(&self) -> u64 { self.generation }
    pub(crate) fn execution_id(&self) -> Option<&str> { self.binding.execution_id.as_deref() }
    pub(crate) fn binding(&self) -> Value {
        json!({"success": true, "bound": true, "generation": self.generation(),
            "execution_id": self.execution_id(), "executable": self.binding.label,
            "shared_server_url": self.binding.shared_server_url,
            "component_version": self.binding.component_version})
    }
    pub(crate) async fn running(&self) -> bool {
        self.inner.lock().await.running && !*self.stop_requested.borrow()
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
        let (mut child, writer, mut reader) = launch_runtime_inherited_stderr(
            std::path::Path::new(core), std::path::Path::new(&plan.cwd), &launch, record.as_deref()
        ).await?;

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
                shared_server_url: plan.shared_server_url(),
                label: plan.label,
                component_version: plan.component_version,
                rollout: plan.rollout,
                execution_id: plan.execution_id,
                local_sandbox_enabled: plan.env.get("AGCLIO_LOCAL_CLI_SANDBOX").is_some_and(|v| v == "1"),
            }),
            generation: next_generation(),
            subscription_gates: Arc::new(std::sync::Mutex::new(BTreeMap::new())),
            stop_requested: shutdown.clone(),
            reaped,
        };
        let receiver = server.clone();
        let stopping = shutdown.subscribe();
        tokio::spawn(async move {
            let mut line = Vec::new();
            let reason = loop {
                line.clear();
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
                session.answered.clear();
                session.subscribed.clear();
                session.login_start = None;
                let frame = receiver.state_frame(&session, "exited", reason);
                let _ = receiver.events.send(frame);
            }
            drop(reader);
            // The Android owner can now detect that this sidecar generation is gone.
            shutdown.send_replace(true);
            if terminate(&mut child).await.is_ok_and(|status| status.code().is_some_and(|code| code != 125)) {
                reaped_tx.send_replace(true);
            }
        });
        let init = server.call("initialize", json!({
            "clientInfo": {"name": "antigem", "title": "Agclio", "version": crate::version()},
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
        let mut reaped = self.reaped.clone();
        timeout(STOP_REAP_TIMEOUT, reaped.wait_for(|done| *done))
            .await.map_err(|_| io::Error::other("Codex process did not exit"))?
            .map_err(|_| io::Error::other("Codex process supervisor lost"))?;
        Ok(())
    }

    async fn write(&self, value: &Value) -> io::Result<()> {
        self.write_until(value, Instant::now() + STDIN_WRITE_TIMEOUT).await
    }

    async fn write_until(&self, value: &Value, deadline: Instant) -> io::Result<()> {
        let mut bytes = serde_json::to_vec(value)?;
        bytes.push(b'\n');
        let mut writer = timeout_at(deadline, self.writer.lock()).await
            .map_err(|_| io::Error::other("Codex writer admission timed out"))?;
        if *self.stop_requested.borrow() || Instant::now() >= deadline {
            return Err(io::Error::other("Codex input is stopping or deadline expired"));
        }
        let Some(pipe) = writer.as_mut() else {
            return Err(io::Error::other("Codex input is closed"));
        };
        match timeout_at(deadline, pipe.write_all(&bytes)).await {
            Ok(Ok(())) => Ok(()),
            _ => {
                // A partially written line cannot share the pipe with a later RPC.
                writer.take();
                self.stop_requested.send_replace(true);
                Err(io::Error::other("Codex input failed or timed out"))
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
            Err(error) => unknown_outcome(&format!(
                "{}: {error}", request["method"].as_str().unwrap_or("Codex RPC")
            )),
        };
        self.inner.lock().await.calls.remove(&id);
        result
    }

    // HTTP callers share one detached operation, even for history reads.
    async fn dispatch(&self, method: String, params: Value, limit: Duration) -> Value {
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
        let subscribe = needs_subscription(method)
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
        let mut session = self.inner.lock().await;
        let Some(method) = value["method"].as_str() else {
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
        let seq = session.next_seq;
        let mut frame = json!({"type": "bridge_line", "seq": seq});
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
            let key = format!("r{}-{seq}", self.generation);
            frame["key"] = json!(key);
            let pending = json!({
                "key": key, "method": method, "params": value["params"], "seq": seq,
            });
            session.pending.insert(key, (id.clone(), pending));
        } else if method == "serverRequest/resolved" {
            let id = &value["params"]["requestId"];
            if let Some(key) = session.resolve_request(id) {
                frame["key"] = json!(key);
            }
        } else if method == "account/login/completed" {
            let completion = &value["params"];
            if session.login_start.as_ref().and_then(|v| v.get("loginId")) == completion.get("loginId") {
                session.login_start = None;
            }
            session.login_completion = Some(completion.clone());
        } else if method == "thread/started" {
            if let Some(id) = thread_id(&value["params"]) {
                session.subscribed.insert(id.to_owned());
            }
        } else if matches!(method, "thread/closed" | "thread/deleted") {
            if let Some(id) = thread_id(&value["params"]) { session.subscribed.remove(id); }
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
    let limit = Duration::from_millis(request.timeout_ms.unwrap_or(120_000).clamp(1, 600_000));
    Json(codex.dispatch(request.method, request.params, limit).await)
}

async fn requests(Extension(codex): Extension<Codex>) -> Json<Value> {
    let session = codex.inner.lock().await;
    Json(
        json!({"success": true, "requests": session.pending_snapshot()}),
    )
}

async fn reply(
    Extension(codex): Extension<Codex>,
    Path(key): Path<String>,
    Json(body): Json<Value>,
) -> Json<Value> {
    let (field, value) = match (body.get("result"), body.get("error")) {
        (Some(value), None) => ("result", value),
        (None, Some(value)) if value.is_object() => ("error", value),
        _ => return Json(json!({"success": false, "error": "Expected result or error"})),
    };
    let value = value.clone();
    // Admission and transport form one owned operation. Dropping the HTTP
    // connection cannot strand an approval between removal and write.
    let sent = tokio::spawn(async move {
        let Some(id) = codex.inner.lock().await.take_reply(&key) else {
            return failed("Unknown Codex request");
        };
        let mut frame = json!({"id": id});
        frame[field] = value;
        match codex.write(&frame).await {
            Ok(()) => json!({"success": true}),
            Err(_) => failed("Could not reply to Codex app-server"),
        }
    }).await;
    Json(sent.unwrap_or_else(|_| failed("Codex reply operation stopped")))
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
mod subscription_tests {
    use super::*;

    #[test]
    fn transport_failure_distinguishes_undispatched_from_unknown() {
        assert_eq!(not_dispatched("deadline")["outcome"], "notDispatched");
        assert_eq!(unknown_outcome("timeout")["outcome"], "unknown");
    }

    #[test]
    fn replay_requires_a_cursor_in_the_retained_sequence_range() {
        let mut state = Session::default();
        assert!(state.can_replay(0));
        state.next_seq = 5;
        assert!(!state.can_replay(4));
        assert!(state.can_replay(5));
        state.events.push_back((3, Utf8Bytes::from_static("three")));
        state.events.push_back((4, Utf8Bytes::from_static("four")));
        assert!(!state.can_replay(2));
        assert!(state.can_replay(3));
        assert!(state.can_replay(5));
        assert!(!state.can_replay(6));
    }

    #[test]
    fn pending_requests_follow_native_sequence_and_replies_remain_correlated() {
        let mut state = Session::default();
        state.pending.insert("r1-10".into(), (json!("id10"), json!({"seq": 10})));
        state.pending.insert("r1-2".into(), (json!(2), json!({"seq": 2})));
        let pending = state.pending_snapshot();
        assert_eq!(pending[0]["seq"], 2);
        assert_eq!(pending[1]["seq"], 10);
        assert_eq!(state.take_reply("r1-2"), Some(json!(2)));
        assert!(state.take_reply("r1-2").is_none());
        assert_eq!(state.pending_snapshot().len(), 1);
        assert_eq!(state.resolve_request(&json!(2)).as_deref(), Some("r1-2"));
        assert!(state.resolve_request(&json!(2)).is_none());
        assert_eq!(state.resolve_request(&json!("id10")).as_deref(), Some("r1-10"));
        assert!(state.pending_snapshot().is_empty());
    }

    #[test]
    fn historical_reads_do_not_subscribe_but_execution_requires_resume() {
        let mut state = Session::default();
        let params = json!({"threadId": "stored"});
        let result = json!({"thread": {"id": "stored"}});
        assert!(!needs_subscription("thread/read"));
        assert!(needs_subscription("turn/start"));
        assert!(needs_subscription("thread/shellCommand"));
        track_subscription(&mut state, "thread/read", &params, &result);
        assert!(!state.subscribed.contains("stored"));
        track_subscription(&mut state, "thread/resume", &params, &result);
        assert!(state.subscribed.contains("stored"));
        track_subscription(&mut state, "thread/revert", &params, &Value::Null);
        assert!(!state.subscribed.contains("stored"));
    }

    #[test]
    fn local_default_changes_only_inherited_execution_scope() {
        for method in ["thread/start", "thread/resume", "thread/fork", "turn/start"] {
            let mut params = json!({"threadId":"id","approvalPolicy":"on-request"});
            let original = params.clone();
            local_permission_default(method, &mut params, false);
            assert_eq!(params, original);
            local_permission_default(method, &mut params, true);
            assert_eq!(params["approvalPolicy"], "on-request");
            if method == "turn/start" {
                assert_eq!(params["sandboxPolicy"]["type"], "dangerFullAccess");
                assert!(params.get("sandbox").is_none());
            } else {
                assert_eq!(params["sandbox"], "danger-full-access");
                assert!(params.get("sandboxPolicy").is_none());
            }
            let mut explicit = json!({"permissions":":read-only","approvalPolicy":"on-request"});
            let original = explicit.clone();
            local_permission_default(method, &mut explicit, true);
            assert_eq!(explicit, original);
        }
        let mut read = json!({"threadId":"id"});
        local_permission_default("thread/read", &mut read, true);
        assert_eq!(read, json!({"threadId":"id"}));
    }

    fn test_codex() -> Codex {
        let (events, _) = broadcast::channel(128);
        let (stop_requested, _) = watch::channel(false);
        let (_, reaped) = watch::channel(false);
        Codex {
            inner: Arc::new(Mutex::new(Session { running: true, ..Session::default() })),
            running: Arc::new(AtomicBool::new(true)),
            writer: Arc::new(Mutex::new(None)),
            events,
            binding: Arc::new(Binding {
                label: "test-codex".into(), rollout: None, execution_id: None,
                shared_server_url: None, component_version: None,
                local_sandbox_enabled: false,
            }),
            generation: next_generation(),
            subscription_gates: Arc::new(std::sync::Mutex::new(BTreeMap::new())),
            stop_requested,
            reaped,
        }
    }

    #[test]
    fn shared_socket_is_materialized_from_the_admitted_execution() {
        let template = "/tmp/agc-__AGC_SOCKET_ID_/c.sock";
        let make_plan = |id: &str| LaunchPlan {
            argv: vec!["/bin/sh".into(), "codex".into(), template.into()],
            cwd: "/tmp".into(), env: BTreeMap::new(), label: "codex".into(),
            rollout: None, execution_id: Some(id.into()), component_version: None,
            shared_server_url: Some(format!("unix://{template}")),
        };
        let first = make_plan("0123456789abcdef0123456789abcdef");
        let second = make_plan("abcdef0123456789abcdef0123456789");
        assert_eq!(first.shared_server_url().as_deref(), Some("unix:///tmp/agc-0123456789abcdef/c.sock"));
        assert_eq!(first.launch_argv()[2], "/tmp/agc-0123456789abcdef/c.sock");
        assert_ne!(first.launch_argv(), second.launch_argv());
        assert_eq!(first.argv[2], template, "replay retains the original template");
    }

    #[tokio::test]
    async fn stop_requires_confirmed_native_cleanup() {
        let mut failed = test_codex();
        let (completion, reaped) = watch::channel(false);
        failed.reaped = reaped;
        drop(completion);
        assert!(failed.stop().await.is_err());

        let mut confirmed = test_codex();
        let (completion, reaped) = watch::channel(false);
        confirmed.reaped = reaped;
        completion.send_replace(true);
        drop(completion);
        assert!(confirmed.stop().await.is_ok());
    }

    #[tokio::test]
    async fn native_login_completion_survives_event_eviction_and_stays_in_its_generation() {
        let first = test_codex();
        let second = test_codex();
        assert_ne!(first.generation(), second.generation());

        let completion = json!({"loginId": "first-login", "success": true});
        first.receive(json!({
            "method": "account/login/completed", "params": completion.clone()
        })).await;
        for _ in 0..(MAX_EVENTS + 1) {
            first.receive(json!({"method": "account/updated", "params": {}})).await;
        }

        let first_state = first.inner.lock().await;
        assert!(!first_state.can_replay(0));
        let attached: Value = serde_json::from_str(
            first.state_frame(&first_state, "attached", None).as_str()
        ).unwrap();
        assert_eq!(attached["state"]["login_completion"], completion);
        assert_eq!(attached["state"]["generation"], first.generation());
        assert!(attached["state"]["running"].as_bool().unwrap());

        let second_state = second.inner.lock().await;
        let attached: Value = serde_json::from_str(
            second.state_frame(&second_state, "attached", None).as_str()
        ).unwrap();
        assert!(attached["state"]["login_completion"].is_null());
        assert_eq!(attached["state"]["next_seq"], 0);
    }

    #[tokio::test]
    async fn native_login_start_and_cancel_are_owned_by_the_instance() {
        let first = test_codex();
        let second = test_codex();
        let start = json!({"loginId": "first-login", "authUrl": "https://example.com"});
        let (tx, rx) = oneshot::channel();
        first.inner.lock().await.calls.insert(1, ("account/login/start".into(), None, tx));
        first.receive(json!({"id": 1, "result": start.clone()})).await;
        let _ = rx.await.unwrap();
        assert_eq!(first.inner.lock().await.login_start.as_ref(), Some(&start));
        assert!(second.inner.lock().await.login_start.is_none());
        // Another login command is left to Codex, not rejected or answered from a host cache.
        assert!(first.inner.lock().await.calls.is_empty());
        // A stale cancellation must not clear the current attempt.
        let (tx, rx) = oneshot::channel();
        first.inner.lock().await.calls.insert(2, ("account/login/cancel".into(), Some("old".into()), tx));
        first.receive(json!({"id": 2, "result": {"status": "notFound"}})).await;
        let _ = rx.await.unwrap();
        assert_eq!(first.inner.lock().await.login_start.as_ref(), Some(&start));
        let (tx, rx) = oneshot::channel();
        first.inner.lock().await.calls.insert(3, ("account/login/cancel".into(), Some("first-login".into()), tx));
        first.receive(json!({"id": 3, "result": {"status": "canceled"}})).await;
        let _ = rx.await.unwrap();
        assert!(first.inner.lock().await.login_start.is_none());
        // Completion arriving before the native start reply must not resurrect it.
        first.receive(json!({"method": "account/login/completed",
            "params": {"loginId": "second-login", "success": true}})).await;
        let (tx, rx) = oneshot::channel();
        first.inner.lock().await.calls.insert(4, ("account/login/start".into(), None, tx));
        first.receive(json!({"id": 4, "result": {"loginId": "second-login", "authUrl": "https://example.com"}})).await;
        let _ = rx.await.unwrap();
        assert!(first.inner.lock().await.login_start.is_none());
    }

    #[tokio::test]
    async fn account_results_are_relayed_without_a_host_snapshot() {
        let codex = test_codex();
        let (tx, rx) = oneshot::channel();
        let result = json!({"account":{"id":"native"}});
        codex.inner.lock().await.calls.insert(1, ("account/read".into(), None, tx));
        codex.receive(json!({"id":1,"result":result.clone()})).await;
        assert_eq!(rx.await.unwrap()["result"], result);
        let state = codex.inner.lock().await;
        let frame: Value = serde_json::from_str(codex.state_frame(&state, "attached", None).as_str()).unwrap();
        assert!(frame["state"].get("account").is_none());
        assert!(frame["state"].get("rate_limits").is_none());
    }
}
