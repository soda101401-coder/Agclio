//! Rust-owned ACP v1 connections for the unified session runtime.
use super::{
    AcpInboundFrame, AsyncBufReadExt, Host, Launch, LiveChannel, StatusCode,
    decode_line, encode_response_err, io, json, mpsc, oneshot, seal_failed_unstarted, terminate, timeout, valid_profile,
    wait_for_shutdown, watch,
};
use axum::{Json, extract::State};
use serde::Deserialize;
use serde_json::Value;
use std::{
    sync::{
        Arc,
        atomic::{AtomicBool, AtomicU8, AtomicU64, Ordering},
    },
    time::Duration,
};
use tokio::{
    io::{AsyncReadExt, BufReader},
    process::{Child, ChildStderr, ChildStdin, ChildStdout},
};

pub(super) type Pipes = (Child, ChildStdin, BufReader<ChildStdout>, ChildStderr);

pub(super) struct Owner {
    runtime_id: String,
    provider_id: String,
    cwd: String,
    ready: AtomicBool,
    steering_supported: AtomicBool,
    prompt_steering_supported: AtomicBool,
    negotiated_capabilities: std::sync::Mutex<Option<crate::session_runtime::types::ProviderCapabilities>>,
    mcp_transports:AtomicU8,
    restore_modes: AtomicU8,
    auth_negotiation: std::sync::Mutex<NativeAuthNegotiation>,
    auth_status_generation: AtomicU64,
    stop: watch::Sender<bool>,
}

#[derive(Clone, Default)]
pub(crate) struct NativeAuthNegotiation {
    pub(crate) methods: Vec<Value>,
    pub(crate) terminal_methods: Vec<Value>,
    pub(crate) supports_status: bool,
    pub(crate) supports_logout: bool,
}

impl NativeAuthNegotiation {
    fn from_initialize(result: &Value, caps: &crate::protocols::acp::AcpCapabilities) -> Self {
        let mut methods = Vec::new();
        let mut terminal_methods = Vec::new();
        let mut seen_agent = std::collections::HashSet::new();
        let mut seen_terminal = std::collections::HashSet::new();
        for method in result["authMethods"].as_array().into_iter().flatten().take(64) {
            if !method.is_object() { continue; }
            let kind = match method.get("type") {
                None => "agent",
                Some(v) => match v.as_str() {
                    Some(k @ ("agent" | "terminal")) => k,
                    _ => continue,
                },
            };
            let Some(id) = method["id"].as_str().filter(|s| !s.is_empty() && s.len() <= 128 && !s.chars().any(char::is_control)) else { continue; };
            let name = method["name"].as_str().filter(|s| !s.trim().is_empty()).unwrap_or(id);
            let desc = method["description"].as_str().map(|s| s.chars().take(400).collect::<String>());
            if kind == "agent" {
                if !seen_agent.insert(id) { continue; }
                methods.push(json!({"id":id,"name":name.chars().take(100).collect::<String>(),"description":desc}));
            } else {
                if !seen_terminal.insert(id) { continue; }
                let args: Vec<String> = method["args"]
                    .as_array()
                    .into_iter()
                    .flatten()
                    .take(32)
                    .filter_map(|v| v.as_str())
                    .filter(|s| !s.is_empty() && s.len() <= 256 && !s.chars().any(char::is_control))
                    .map(str::to_owned)
                    .collect();
                terminal_methods.push(json!({
                    "id": id,
                    "name": name.chars().take(100).collect::<String>(),
                    "description": desc,
                    "args": args,
                }));
            }
        }
        Self { methods, terminal_methods, supports_status: caps.can_auth_status(), supports_logout: caps.can_logout() }
    }
}

impl Owner {
    pub(super) fn request_stop(&self) {
        self.stop.send_replace(true);
    }
    pub(super) fn provider_id(&self) -> &str {
        &self.provider_id
    }
    pub(super) fn phone_capable(&self, runtime: &str) -> bool {
        self.runtime_id == runtime && self.ready.load(Ordering::Acquire) &&
            !*self.stop.borrow() && self.mcp_transports.load(Ordering::Relaxed) & 2 != 0
    }
    pub(super) fn runtime_id(&self) -> &str {
        &self.runtime_id
    }
    pub(super) fn cwd(&self) -> &str {
        &self.cwd
    }
    pub(super) fn auth_generation(&self) -> u64 {
        self.auth_status_generation.load(Ordering::Acquire)
    }
    pub(super) fn bump_auth_generation(&self) -> u64 {
        self.auth_status_generation.fetch_add(1, Ordering::AcqRel) + 1
    }
}

#[derive(Deserialize)]
pub(super) struct Bind {
    #[serde(flatten)]
    launch: Launch,
    provider_id: String,
    agent_cwd: String,
}

#[derive(Deserialize)]
pub(super) struct Release {
    execution_id: String,
    profile: String,
}

type Reply = (StatusCode, Json<Value>);

pub(super) async fn bind(State(host): State<Host>, Json(req): Json<Bind>) -> Reply {
    match bind_child(host, req).await {
        Ok(receipt) => (
            StatusCode::OK,
            Json(json!({
                "success": true,
                "executionId": receipt.execution_id,
                "supportsHttpMcp": receipt.supports_http_mcp,
                "supportsSteering": receipt.supports_steering,
            })),
        ),
        Err(error) => (
            if error.kind() == io::ErrorKind::InvalidInput {
                StatusCode::BAD_REQUEST
            } else {
                StatusCode::SERVICE_UNAVAILABLE
            },
            Json(json!({"success":false,"error":error.to_string()})),
        ),
    }
}

struct StopOnDrop(Option<watch::Sender<bool>>);
impl Drop for StopOnDrop {
    fn drop(&mut self) {
        if let Some(stop) = self.0.take() {
            stop.send_replace(true);
        }
    }
}

struct BindReceipt {
    execution_id: String,
    supports_http_mcp: bool,
    supports_steering: bool,
}

async fn bind_child(host: Host, req: Bind) -> io::Result<BindReceipt> {
    let Bind {
        launch,
        provider_id,
        agent_cwd,
    } = req;
    let profile = launch
        .profile
        .as_deref()
        .filter(|p| valid_profile(p))
        .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidInput, "ACP profile is required"))?
        .to_owned();
    let runtime_id = launch
        .runtime_id
        .as_deref()
        .filter(|id| !id.is_empty())
        .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidInput, "ACP runtime is required"))?
        .to_owned();
    if provider_id.trim().is_empty()
        || !agent_cwd.starts_with('/')
        || launch.account_mutation
        || launch.shared_workspace.is_some()
    {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "Invalid ACP hosted session launch",
        ));
    }
    let execution_id = launch.execution_id.clone();
    let (stop_tx, stop_rx) = watch::channel(false);
    let (ready_tx, ready_rx) = oneshot::channel();
    let mut cleanup = StopOnDrop(Some(stop_tx.clone()));
    let background = host.clone();
    let task_id = execution_id.clone();
    let task_profile = profile.clone();
    tokio::spawn(async move {
        let admission = background
            .active
            .clone()
            .try_read_owned()
            .map_err(io::Error::other)
            .and_then(|active| {
                if *background.shutdown.borrow() {
                    return Err(io::Error::other("Bridge is stopping"));
                }
                background.admit(&launch)?;
                Ok(active)
            });
        let _active = match admission {
            Ok(active) => active,
            Err(error) => {
                if error.kind() != io::ErrorKind::AlreadyExists {
                    seal_failed_unstarted(&background.core, &task_id).await;
                }
                let _ = ready_tx.send(Err(error));
                return;
            }
        };
        let (pipes, _, _) = match background.launch_admitted(launch).await {
            Ok(pipes) => pipes,
            Err(error) => {
                let _ = ready_tx.send(Err(error));
                return;
            }
        };
        let (stdin_tx, stdin_rx) = mpsc::channel(super::STDIN_CHANNEL_CAPACITY);
        let mut channel = LiveChannel::new(task_id.clone(), task_profile.clone(), stdin_tx);
        channel.native = Some(Owner {
            runtime_id,
            provider_id,
            cwd: agent_cwd,
            ready: AtomicBool::new(false),
            steering_supported: AtomicBool::new(false), prompt_steering_supported: AtomicBool::new(false),
            negotiated_capabilities: std::sync::Mutex::new(None), mcp_transports:AtomicU8::new(0), restore_modes:AtomicU8::new(0), auth_negotiation: Default::default(), auth_status_generation: AtomicU64::new(0),
            stop: stop_tx,
        });
        let channel = Arc::new(channel);
        background
            .channels
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .insert(task_id.clone(), channel.clone());
        let _ = ready_tx.send(Ok(channel));
        serve_native(background, task_id, task_profile, pipes, stdin_rx, stop_rx).await;
    });
    let channel = ready_rx.await.map_err(io::Error::other)??;
    let initialized = initialize_v1(&host, &profile, &execution_id).await?;
    let caps = crate::protocols::acp::AcpCapabilities {
        initialization: initialized.as_object().cloned().unwrap_or_default(),
    };
    let owner = channel.native.as_ref().expect("native channel");
    let prompt_steering = supports_agy_prompt_steering(&owner.provider_id, &initialized);
    let supports_steering = caps.supports_steering_extension() || prompt_steering;
    owner.steering_supported.store(supports_steering, Ordering::Relaxed);
    owner.prompt_steering_supported.store(prompt_steering, Ordering::Relaxed);
    let mut capabilities = caps.to_provider_capabilities();
    capabilities.supports_steer = supports_steering;
    *owner.negotiated_capabilities.lock().unwrap_or_else(|e| e.into_inner()) = Some(capabilities);
    owner.mcp_transports.store((caps.supports_stdio_mcp() as u8)|((caps.supports_http_mcp() as u8)<<1)|((caps.supports_sse_mcp() as u8)<<2)|((caps.supports_acp_mcp() as u8)<<3),Ordering::Relaxed);
    *owner.auth_negotiation.lock().unwrap_or_else(|e| e.into_inner()) =
        NativeAuthNegotiation::from_initialize(&initialized, &caps);
    owner.restore_modes.store((caps.can_load_session() as u8) | ((caps.can_resume_session() as u8) << 1), Ordering::Relaxed);
    owner.ready.store(true, Ordering::Release);
    let auth_methods = initialized.get("authMethods").filter(|v| v.is_array());
    if caps.can_auth_status() {
        let auth_gen = host.acp_auth_generation(&profile, &execution_id);
        let status = host.rpc_request(&profile, None, Some(&execution_id), "auth/status", json!({}), Duration::from_secs(5))
            .await.ok().map(|(_, status)| status).unwrap_or(Value::Null);
        host.record_acp_auth_status_if_generation(&profile, &execution_id, auth_gen, &status, auth_methods);
    } else {
        host.record_acp_auth_status(&profile, &execution_id, &Value::Null, auth_methods);
    }
    if caps.can_quota_status() {
        if let Ok((auth_execution, quota)) = host
            .rpc_request(&profile, None, Some(&execution_id), "quota/status", json!({}), Duration::from_secs(5))
            .await
        {
            host.record_acp_quota_status(&profile, &auth_execution, &quota);
        }
    }
    cleanup.0 = None;
    Ok(BindReceipt {
        execution_id,
        supports_http_mcp: caps.supports_http_mcp(),
        supports_steering,
    })
}

// Official AGY ACP >=1.5.0 steers an active turn by sending another
// ordinary session/prompt. This is not ACP's optional _session/steering extension.
// https://github.com/google-antigravity/antigravity-cli/blob/main/CHANGELOG.md#150
fn supports_agy_prompt_steering(provider: &str, result: &Value) -> bool {
    provider == "agy" && result["protocolVersion"] == 1 &&
        result["agentInfo"]["name"] == "Antigravity ACP Server"
}

async fn initialize_v1(host: &Host, profile: &str, execution_id: &str) -> io::Result<Value> {
    let (_, initialized) = host.rpc_request(
        profile, None, Some(execution_id), "initialize",
        json!({
            "protocolVersion": 1,
            "clientCapabilities": {
                "plan": {},
                "session": { "configOptions": { "boolean": {} }, "tokenUsage": {}, "compaction": {}, "notices": {} }
            },
            "clientInfo": {"name":"agclio","title":"Agclio","version":env!("CARGO_PKG_VERSION")}
        }),
        Duration::from_secs(20),
    ).await?;
    // This transport implements ACP v1 session frames; v2 metadata can be read separately.
    if initialized["protocolVersion"].as_u64() != Some(1) {
        return Err(io::Error::other("ACP agent did not negotiate protocol version 1"));
    }
    Ok(initialized)
}

pub(super) async fn release(State(host): State<Host>, Json(req): Json<Release>) -> Reply {
    let result = host.resolve_channel(&req.profile, None, Some(&req.execution_id));
    let requested = result
        .ok()
        .and_then(|channel| {
            channel
                .native
                .as_ref()
                .map(|owner| owner.stop.send_replace(true))
        })
        .is_some();
    (
        StatusCode::OK,
        Json(json!({"success":true,"stopRequested":requested})),
    )
}

impl Host {
    pub(crate) fn native_steering(&self, profile: &str, execution_id: &str) -> Option<bool> {
        let channel = self.resolve_channel(profile, None, Some(execution_id)).ok()?;
        let owner = channel.native.as_ref()?;
        (owner.ready.load(Ordering::Acquire) && !*owner.stop.borrow())
            .then(|| owner.steering_supported.load(Ordering::Relaxed))
    }

    pub(crate) fn native_prompt_steering(&self, profile: &str, session_id: &str, execution_id: Option<&str>) -> bool {
        self.resolve_channel(profile, Some(session_id), execution_id).ok()
            .and_then(|channel| channel.native.as_ref().map(|owner|
                owner.ready.load(Ordering::Acquire) && !*owner.stop.borrow() &&
                owner.prompt_steering_supported.load(Ordering::Relaxed))).unwrap_or(false)
    }

    #[cfg(test)]
    pub(crate) fn enable_prompt_steering_for_test(&self, profile: &str, execution_id: &str) {
        let channel = self.resolve_channel(profile, None, Some(execution_id)).unwrap();
        let owner = channel.native.as_ref().unwrap();
        owner.prompt_steering_supported.store(true, Ordering::Relaxed);
        owner.steering_supported.store(true, Ordering::Relaxed);
    }

    pub(crate) fn channel_mcp_transports(&self,profile:&str,session:Option<&str>,execution:Option<&str>)->Option<u8>{let channel=self.resolve_channel(profile,session,execution).ok()?;let owner=channel.native.as_ref()?;if !owner.ready.load(Ordering::Acquire)||*owner.stop.borrow(){return None}Some(owner.mcp_transports.load(Ordering::Relaxed))}

    pub(crate) fn channel_restore_modes(&self, profile: &str, session: Option<&str>, execution: Option<&str>) -> (bool, bool) {
        let Some(channel) = self.resolve_channel(profile, session, execution).ok() else { return (false, false) };
        let Some(owner) = channel.native.as_ref().filter(|owner| owner.ready.load(Ordering::Acquire) && !*owner.stop.borrow()) else { return (false, false) };
        let modes = owner.restore_modes.load(Ordering::Relaxed);
        (modes & 1 != 0, modes & 2 != 0)
    }

    pub(crate) fn channel_capabilities(
        &self,
        profile: &str,
        session_id: Option<&str>,
        execution_id: Option<&str>,
    ) -> Option<crate::session_runtime::types::ProviderCapabilities> {
        let channel = self.resolve_channel(profile, session_id, execution_id).ok()?;
        let owner = channel.native.as_ref()?;
        if !owner.ready.load(Ordering::Acquire) || *owner.stop.borrow() {
            return None;
        }
        owner.negotiated_capabilities.lock().unwrap_or_else(|e| e.into_inner()).clone()
    }

    pub(crate) fn session_capabilities(
        &self,
        profile: &str,
        session_id: &str,
    ) -> Option<crate::session_runtime::types::ProviderCapabilities> {
        self.channel_capabilities(profile, Some(session_id), None)
    }

    #[cfg(test)]
    pub(crate) fn attach_test_native_channel(
        &self,
        execution_id: &str,
        profile: &str,
        session_id: Option<&str>,
        caps: crate::session_runtime::types::ProviderCapabilities,
    ) -> super::FixtureStdin {
        let (tx, rx) = mpsc::channel(super::STDIN_CHANNEL_CAPACITY);
        let (stop_tx, _stop_rx) = watch::channel(false);
        let mut channel = LiveChannel::new(execution_id.to_owned(), profile.to_owned(), tx);
        channel.native = Some(Owner {
            runtime_id: "test-runtime".to_owned(),
            provider_id: "test-acp".to_owned(),
            cwd: "/repo".to_owned(),
            ready: AtomicBool::new(true),
            steering_supported: AtomicBool::new(caps.supports_steer), prompt_steering_supported: AtomicBool::new(false),
            negotiated_capabilities: std::sync::Mutex::new(Some(caps)), mcp_transports:AtomicU8::new(0), restore_modes:AtomicU8::new(0), auth_negotiation: Default::default(), auth_status_generation: AtomicU64::new(0),
            stop: stop_tx,
        });
        self.channels
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .insert(execution_id.to_owned(), Arc::new(channel));
        if let Some(sid) = session_id {
            self.register_session_route(profile, sid, execution_id);
        }
        super::FixtureStdin(rx)
    }

    pub(crate) fn native_auth_execution(&self,profile:&str,runtime_id:Option<&str>,execution_id:Option<&str>)->io::Result<String>{let channels=self.channels.lock().unwrap_or_else(|e|e.into_inner());let mut matches=channels.values().filter(|ch|ch.profile==profile&&execution_id.is_none_or(|id|ch.execution_id==id)&&ch.native.as_ref().is_some_and(|owner|owner.ready.load(Ordering::Acquire)&&!*owner.stop.borrow()&&runtime_id.is_none_or(|id|owner.runtime_id==id)));let found=matches.next().ok_or_else(||io::Error::new(io::ErrorKind::NotConnected,"No matching ACP native engine"))?.execution_id.clone();if matches.next().is_some(){return Err(io::Error::new(io::ErrorKind::NotConnected,"Select an ACP execution for authentication"))}Ok(found)}
    pub(crate) fn native_ready_execution(&self, profile: &str, runtime_id: &str, provider_id: &str, cwd: &str) -> io::Result<String> {
        let channels = self.channels.lock().unwrap_or_else(|e| e.into_inner());
        let mut matching = channels.values().filter(|ch| ch.profile == profile && ch.native.as_ref().is_some_and(|owner| {
            owner.ready.load(Ordering::Acquire) && !*owner.stop.borrow() && owner.runtime_id == runtime_id && owner.provider_id == provider_id && owner.cwd == cwd
        }));
        let execution = matching.next().ok_or_else(|| io::Error::new(io::ErrorKind::NotConnected, "ACP provider has not been initialized"))?.execution_id.clone();
        if matching.next().is_some() { return Err(io::Error::new(io::ErrorKind::InvalidInput, "ACP native owner is ambiguous")); }
        Ok(execution)
    }

    /// Request stop for all active native executions owned by (profile, runtime_id, provider_id).
    /// Used after terminal login or credential updates so stale pre-login ACP processes are not reused.
    pub(crate) fn release_provider_executions(&self, profile: &str, runtime_id: &str, provider_id: &str) -> usize {
        let channels = self.channels.lock().unwrap_or_else(|e| e.into_inner());
        let mut count = 0usize;
        for ch in channels.values() {
            if ch.profile != profile {
                continue;
            }
            if let Some(owner) = ch.native.as_ref() {
                if owner.runtime_id == runtime_id && owner.provider_id == provider_id && !*owner.stop.borrow() {
                    owner.stop.send_replace(true);
                    count += 1;
                }
            }
        }
        count
    }

    pub(crate) fn native_auth_negotiation(
        &self, profile: &str, execution_id: &str,
    ) -> io::Result<NativeAuthNegotiation> {
        let channel = self.resolve_channel(profile, None, Some(execution_id))?;
        let owner = channel.native.as_ref().filter(|owner| owner.ready.load(Ordering::Acquire) && !*owner.stop.borrow())
            .ok_or_else(|| io::Error::new(io::ErrorKind::NotConnected, "ACP native authentication is not initialized"))?;
        let result = owner.auth_negotiation.lock().unwrap_or_else(|e| e.into_inner()).clone();
        Ok(result)
    }

    #[cfg(test)]
    pub(crate) fn seed_test_native_auth_negotiation(&self, profile: &str, execution: &str, result: Value) {
        let channel = self.resolve_channel(profile, None, Some(execution)).unwrap();
        let caps = crate::protocols::acp::AcpCapabilities { initialization: result.as_object().unwrap().clone() };
        *channel.native.as_ref().unwrap().auth_negotiation.lock().unwrap() = NativeAuthNegotiation::from_initialize(&result, &caps);
    }

    pub(crate) fn verify_native_owner(
        &self,
        profile: &str,
        runtime_id: &str,
        provider_id: &str,
        cwd: &str,
        execution_id: &str,
    ) -> io::Result<()> {
        let channel = self.resolve_channel(profile, None, Some(execution_id))?;
        match &channel.native {
            Some(owner)
                if owner.ready.load(Ordering::Acquire)
                    && !*owner.stop.borrow()
                    && owner.runtime_id == runtime_id
                    && owner.provider_id == provider_id
                    && owner.cwd == cwd =>
            {
                Ok(())
            }
            _ => Err(io::Error::new(
                io::ErrorKind::NotConnected,
                "ACP execution does not own the selected runtime, provider and workspace",
            )),
        }
    }
}

async fn serve_native(
    host: Host,
    id: String,
    profile: String,
    pipes: Pipes,
    mut incoming: mpsc::Receiver<super::StdinFrame>,
    stop: watch::Receiver<bool>,
) {
    let (mut child, mut stdin, mut stdout, stderr) = pipes;
    let mut stdout_buf = Vec::new();
    let read = async {
        loop {
            crate::runtime_stdio::reset_protocol_read_buffer(&mut stdout_buf);
            let mut bounded = (&mut stdout).take(super::MESSAGE_LIMIT as u64 + 1);
            let n = bounded.read_until(b'\n', &mut stdout_buf).await?;
            if n == 0 {
                break;
            }
            if n > super::MESSAGE_LIMIT {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidData,
                    "ACP stdout frame exceeded limit",
                ));
            }
            let raw = String::from_utf8_lossy(&stdout_buf);
            let line = raw.trim_end_matches(['\r', '\n']);
            if line.is_empty() {
                continue;
            }
            let claimed = host.project_acp_stdout(&id, &profile, line);
            if !claimed {
                if let Ok(AcpInboundFrame::Request {
                    id: rpc_id, method, ..
                }) = decode_line(line)
                {
                    if method != "session/request_permission" && !method.contains("elicitation") {
                        let channel = host.resolve_channel(&profile, None, Some(&id))?;
                        let error = encode_response_err(&rpc_id, -32601, "ACP client method not advertised");
                        channel.try_send_stdin(error.to_string())?;
                    }
                }
            }
        }
        Ok::<(), io::Error>(())
    };
    let write = async {
        while let Some(frame) = incoming.recv().await {
            frame.write(&mut stdin).await?;
        }
        Ok::<(), io::Error>(())
    };
    let diagnostics = async {
        const MAX_STDERR_LINE: usize = 8 * 1024;
        const MAX_LOG_CHARS: usize = 512;
        const WINDOW: Duration = Duration::from_secs(10);
        const MAX_LINES_PER_WINDOW: usize = 20;
        let mut reader = BufReader::new(stderr);
        let mut buf = Vec::new();
        let mut window_start = std::time::Instant::now();
        let mut emitted_in_window: usize = 0;
        let mut suppressed: usize = 0;
        loop {
            buf.clear();
            let mut bounded = (&mut reader).take(MAX_STDERR_LINE as u64 + 1);
            match bounded.read_until(b'\n', &mut buf).await {
                Ok(0) | Err(_) => break,
                Ok(_) => {
                    let raw = String::from_utf8_lossy(&buf);
                    let trimmed = raw.trim_end_matches(['\r', '\n']);
                    if trimmed.is_empty() {
                        continue;
                    }
                    if window_start.elapsed() >= WINDOW {
                        if suppressed > 0 {
                            eprintln!("[agclio:acp:{id}] stderr: suppressed {suppressed} line(s)");
                            suppressed = 0;
                        }
                        window_start = std::time::Instant::now();
                        emitted_in_window = 0;
                    }
                    if emitted_in_window < MAX_LINES_PER_WINDOW {
                        let redacted = crate::daemon_host::redact_secrets(trimmed);
                        let clipped: String = redacted.chars().take(MAX_LOG_CHARS).collect();
                        eprintln!("[agclio:acp:{id}] stderr: {clipped}");
                        emitted_in_window += 1;
                    } else {
                        suppressed += 1;
                    }
                }
            }
        }
        if suppressed > 0 {
            eprintln!("[agclio:acp:{id}] stderr: suppressed {suppressed} line(s)");
        }
        std::future::pending::<()>().await;
    };
    tokio::pin!(read);
    let exit = tokio::select! {
        status = child.wait() => {
            let _ = timeout(Duration::from_secs(2), &mut read).await;
            status.ok()
        }
        result = &mut read => {
            if result.is_ok() { timeout(Duration::from_millis(750), child.wait()).await.ok().and_then(Result::ok) }
            else { None }
        }
        _ = write => None,
        _ = diagnostics => None,
        _ = wait_for_shutdown(stop) => None,
        _ = wait_for_shutdown(host.shutdown.clone()) => None,
    };
    host.set_phase(&id, "stopping");
    drop(stdin);
    let exit = match exit {
        Some(exit) => Some(exit),
        None => terminate(&mut child).await.ok(),
    };
    host.finish(&id, exit.as_ref());
}

#[cfg(test)]
impl Host {
    pub(crate) fn seed_fixture_mcp_caps(&self, execution:&str, profile:&str, initialization:Value) {
        let channel=self.resolve_channel(profile,None,Some(execution)).unwrap();
        let caps=crate::protocols::acp::AcpCapabilities{initialization:initialization.as_object().unwrap().clone()};
        channel.native.as_ref().unwrap().mcp_transports.store((caps.supports_stdio_mcp() as u8)|((caps.supports_http_mcp() as u8)<<1)|((caps.supports_sse_mcp() as u8)<<2)|((caps.supports_acp_mcp() as u8)<<3),Ordering::Relaxed);
    }
    pub(crate) fn seed_fixture_restore_modes(&self, execution: &str, profile: &str, initialization: Value) {
        let channel = self.resolve_channel(profile, None, Some(execution)).unwrap();
        let caps = crate::protocols::acp::AcpCapabilities { initialization: initialization.as_object().unwrap().clone() };
        channel.native.as_ref().unwrap().restore_modes.store((caps.can_load_session() as u8) | ((caps.can_resume_session() as u8) << 1), Ordering::Relaxed);
    }

    pub(crate) fn attach_ready_native_fixture(
        &self, execution: &str, profile: &str, runtime_id: &str, provider_id: &str, cwd: &str,
    ) -> super::FixtureStdin {
        let (tx, rx) = mpsc::channel(super::STDIN_CHANNEL_CAPACITY);
        let (stop, _rx) = watch::channel(false);
        let mut channel = LiveChannel::new(execution.to_owned(), profile.to_owned(), tx);
        channel.native = Some(Owner {
            runtime_id: runtime_id.to_owned(), provider_id: provider_id.to_owned(),
            cwd: cwd.to_owned(), ready: AtomicBool::new(true), steering_supported: AtomicBool::new(false), prompt_steering_supported: AtomicBool::new(false),
            negotiated_capabilities: std::sync::Mutex::new(None), mcp_transports:AtomicU8::new(0), restore_modes:AtomicU8::new(0), auth_negotiation: Default::default(), auth_status_generation: AtomicU64::new(0), stop,
        });
        self.channels.lock().unwrap().insert(execution.to_owned(), Arc::new(channel));
        super::FixtureStdin(rx)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn initialize_v1_negotiates_plan_events_on_native_stdio() {
        let (_, shutdown) = watch::channel(false);
        let host = Host::new("/unused".into(), shutdown);
        let mut input = host.attach_test_channel("execution-1", "profile-a", None);
        let (result, ()) = tokio::join!(
            initialize_v1(&host, "profile-a", "execution-1"),
            async {
                let line = input.recv().await.unwrap();
                let frame: Value = serde_json::from_str(&line).unwrap();
                assert_eq!(frame["method"], "initialize");
                assert_eq!(frame["params"]["protocolVersion"], 1);
                assert_eq!(frame["params"]["clientCapabilities"]["plan"], json!({}));
                assert_eq!(frame["params"]["clientCapabilities"]["session"]["configOptions"]["boolean"], json!({}));
                assert_eq!(frame["params"]["clientCapabilities"]["session"]["compaction"], json!({}));
                assert_eq!(frame["params"]["clientCapabilities"]["session"]["notices"], json!({}));
                let reply = json!({"jsonrpc": "2.0", "id": frame["id"], "result": {"protocolVersion": 1}});
                assert!(host.inject_stdout_for_test("execution-1", "profile-a", &reply.to_string()));
            },
        );
        assert_eq!(result.unwrap()["protocolVersion"], 1);
    }

    #[test]
    fn official_agy_167_negotiates_standard_prompt_steering_not_optional_extension() {
        let response = json!({"protocolVersion":1,"agentInfo":{"name":"Antigravity ACP Server","version":"1.6.7"},
            "agentCapabilities":{"auth":{"logout":{}},"mcpCapabilities":{"http":true}}});
        assert!(supports_agy_prompt_steering("agy", &response));
        assert!(!supports_agy_prompt_steering("claude", &response));
        assert!(!supports_agy_prompt_steering("agy", &json!({"protocolVersion":1,"agentInfo":{"name":"unknown"}})));
    }

    #[test]
    fn cold_binding_disallows_other_profiles_runtimes_providers_and_workspaces() {
        let (_, shutdown) = watch::channel(false);
        let host = Host::new("/unused".into(), shutdown);
        let (input, _) = mpsc::channel(crate::acp_host::STDIN_CHANNEL_CAPACITY);
        let (stop, _) = watch::channel(false);
        let mut ch = LiveChannel::new("execution-1".into(), "profile-a".into(), input);
        ch.native = Some(Owner {
            runtime_id: "app:linux:debian".into(),
            provider_id: "provider-a".into(),
            cwd: "/project".into(),
            ready: AtomicBool::new(false),
            steering_supported: AtomicBool::new(false), prompt_steering_supported: AtomicBool::new(false),
            negotiated_capabilities: std::sync::Mutex::new(None), mcp_transports:AtomicU8::new(0), restore_modes:AtomicU8::new(0), auth_negotiation: Default::default(), auth_status_generation: AtomicU64::new(0),
            stop,
        });
        let ch = Arc::new(ch);
        host.channels.lock().unwrap().insert("execution-1".into(), ch.clone());
        let owns = |profile, runtime, provider, cwd, id| {
            host.verify_native_owner(profile, runtime, provider, cwd, id).is_ok()
        };
        assert!(!owns("profile-a", "app:linux:debian", "provider-a", "/project", "execution-1"));
        assert_eq!(host.native_steering("profile-a", "execution-1"), None);
        let native = ch.native.as_ref().unwrap();
        native.ready.store(true, Ordering::Release);
        assert_eq!(host.native_steering("profile-a", "execution-1"), Some(false));
        native.steering_supported.store(true, Ordering::Relaxed);
        assert_eq!(host.native_steering("profile-a", "execution-1"), Some(true));
        assert_eq!(host.native_steering("profile-b", "execution-1"), None);
        assert_eq!(host.native_steering("profile-a", "unknown-execution"), None);
        assert!(owns("profile-a", "app:linux:debian", "provider-a", "/project", "execution-1"));
        assert!(!owns("profile-b", "app:linux:debian", "provider-a", "/project", "execution-1"));
        assert!(!owns("profile-a", "app:linux:ubuntu", "provider-a", "/project", "execution-1"));
        assert!(!owns("profile-a", "app:linux:debian", "provider-b", "/project", "execution-1"));
        assert!(!owns("profile-a", "app:linux:debian", "provider-a", "/elsewhere", "execution-1"));
        assert!(!owns("profile-a", "app:linux:debian", "provider-a", "/project", "not-bound"));
        assert!(!host.has_live_channel("profile-b"));
        assert!(host.resolve_channel("profile-a", Some("another-session"), None).is_err());
        assert!(host.session_capabilities("profile-a", "thread-a").is_none());
        assert!(host.register_session_route("profile-a", "thread-a", "execution-1"));
        let mut descriptor = crate::session_runtime::provider_capabilities::acp();
        descriptor.supports_fork = false;
        *native.negotiated_capabilities.lock().unwrap() = Some(descriptor);
        assert!(!host.session_capabilities("profile-a", "thread-a").unwrap().supports_fork);
        assert!(host.session_capabilities("profile-b", "thread-a").is_none());
    }
}
