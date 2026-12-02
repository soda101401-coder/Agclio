//! Native AGY Hub supervisor, exposed only through the staged host adapter.
//! Runtime Core owns the entire child tree; no Go process or second executor
//! is involved. A launch frame is not proof of AGY readiness or identity.
use crate::agy_hub_image::{HubLease, PrivateHubImage};
use crate::agy_hub_feedback::{self, Diagnostic, Feedback};
use crate::agy_hub_owner::{Discovery, Identity, owned_listeners, private_discovery};
use serde::Deserialize;
use serde_json::json;
use std::{
    collections::BTreeMap,
    io,
    net::{Ipv4Addr, TcpListener},
    path::{Path, PathBuf},
    process::Stdio,
    sync::{Arc, atomic::{AtomicU64, Ordering}},
    time::{Duration, Instant, SystemTime},
};
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt},
    process::{Child, Command},
    sync::{watch, Mutex},
    time::timeout,
};

const MAX_FRAME: usize = 256 * 1024;
const MAX_CSRF_BODY: usize = 128 * 1024;
const START_TIMEOUT: Duration = Duration::from_secs(10);
const STOP_TIMEOUT: Duration = Duration::from_secs(5);

/// A future Android binding supplies the existing RuntimeEnvironment's
/// complete launch prefix and environment, not a host PATH lookup.
#[derive(Clone, Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct HubLaunchPlan {
    pub argv: Vec<String>,
    pub cwd: PathBuf,
    pub env: BTreeMap<String, String>,
    pub port: u16,
}

impl HubLaunchPlan {
    fn reserve_local_port(&mut self) -> io::Result<TcpListener> {
        let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, self.port))
            .or_else(|_| TcpListener::bind((Ipv4Addr::LOCALHOST, 0)))?;
        let requested = format!("--hub-port={}", self.port);
        self.port = listener.local_addr()?.port();
        for arg in &mut self.argv {
            if *arg == requested { *arg = format!("--hub-port={}", self.port); }
        }
        Ok(listener)
    }

    fn frame(&self) -> io::Result<Vec<u8>> {
        if self.port == 0
            || !self.cwd.is_absolute()
            || !self.argv.first().is_some_and(|s| Path::new(s).is_absolute())
            || self.argv.iter().any(|v| v.contains('\0'))
            || self.env.iter().any(|(k, v)| {
                k.is_empty() || k.contains('=') || k.contains('\0') || v.contains('\0')
            })
        {
            return Err(io::Error::other("Invalid AGY Hub runtime plan"));
        }
        let bytes = serde_json::to_vec(&json!({
            "argv": self.argv, "env": self.env, "owned_tree": true
        }))?;
        if bytes.len() > MAX_FRAME {
            return Err(io::Error::other("AGY Hub launch frame exceeds limit"));
        }
        Ok(bytes)
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub(crate) enum HubPhase {
    Starting,
    Stopped,
    Exited(i32),
    Failed,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub(crate) struct HubStatus {
    pub generation: u64,
    pub port: u16,
    pub phase: HubPhase,
    pub owner_pid: u32,
    pub core_handshake_ms: u64,
    pub image_cache_hit: bool,
    pub started_at_ms: u64,
    pub exited_at_ms: Option<u64>,
}

fn epoch_ms(time: SystemTime) -> u64 {
    time.duration_since(SystemTime::UNIX_EPOCH).unwrap_or_default().as_millis() as u64
}

struct Instance {
    generation: u64,
    execution_id: Option<String>,
    source_sha256: String,
    port: u16,
    owner: Identity,
    home: PathBuf,
    launched: SystemTime,
    exited_at_ms: Arc<AtomicU64>,
    core_handshake_ms: u64,
    image_cache_hit: bool,
    verified_discovery: Arc<Mutex<Option<Discovery>>>,
    feedback: Arc<Mutex<Feedback>>,
    stop: watch::Sender<bool>,
    done: watch::Receiver<Option<HubPhase>>,
    _failed_owner: Arc<Mutex<Option<HubLease>>>,
}

impl Instance {
    fn status(&self) -> HubStatus {
        let phase = self.done.borrow().clone().unwrap_or_else(|| {
            if self.done.has_changed().is_err() {
                HubPhase::Failed
            } else {
                HubPhase::Starting
            }
        });
        HubStatus {
            generation: self.generation,
            port: self.port,
            phase,
            owner_pid: self.owner.pid,
            core_handshake_ms: self.core_handshake_ms,
            image_cache_hit: self.image_cache_hit,
            started_at_ms: epoch_ms(self.launched),
            exited_at_ms: match self.exited_at_ms.load(Ordering::Acquire) { 0 => None, value => Some(value) },
        }
    }
}

pub(crate) struct HubManager {
    core: PathBuf,
    active: Mutex<Option<Instance>>,
    next: AtomicU64,
}

impl HubManager {
    pub(crate) fn new(core: PathBuf) -> io::Result<Self> {
        if !core.is_absolute() || !core.is_file() {
            return Err(io::Error::other("Invalid runtime core path"));
        }
        // Do not reuse generation 1 after a service restart: remote clients
        // retain stream and account bindings across bridge reconnects.
        let seed=SystemTime::now().duration_since(SystemTime::UNIX_EPOCH)
            .map_err(io::Error::other)?.as_micros();
        let seed=u64::try_from(seed).map_err(io::Error::other)?;
        Ok(Self { core, active: Mutex::new(None), next: AtomicU64::new(seed.max(1)) })
    }

    pub(crate) async fn shutdown(&self) -> io::Result<()> {
        if let Some(status) = self.status().await {
            match status.phase {
                HubPhase::Starting => { self.stop(status.generation).await?; }
                HubPhase::Failed => return Err(io::Error::other("AGY Hub cleanup unconfirmed")),
                _ => {}
            }
        }
        Ok(())
    }

    pub(crate) async fn status(&self) -> Option<HubStatus> {
        self.active.lock().await.as_ref().map(Instance::status)
    }

    pub(crate) async fn seal_failed_unstarted(&self, execution_id: &str) {
        crate::runtime_stdio::seal_failed_unstarted(&self.core, execution_id).await;
    }

    /// Recover the result of the same admitted execution, not a new launch.
    pub(crate) async fn replay_bind(&self, execution_id: &str) -> Option<(HubStatus, String)> {
        self.active.lock().await.as_ref()
            .filter(|instance| instance.execution_id.as_deref() == Some(execution_id))
            .map(|instance| (instance.status(), instance.source_sha256.clone()))
    }

    pub(crate) async fn completion(&self, generation: u64) -> Option<watch::Receiver<Option<HubPhase>>> {
        self.active.lock().await.as_ref()
            .filter(|instance| instance.generation == generation)
            .map(|instance| instance.done.clone())
    }

    /// Staged internal entry point. The eventual caller must first complete
    /// security-header preparation and acquire the exclusive Hub owner lease.
    /// Never adopt or kill an already listening external process.
    /// Verify real process exit and port availability before clearing a Failed
    /// instance and releasing its exclusive HubLease. Never clears an active
    /// process or occupied port.
    pub(crate) async fn recover_failed(&self) -> io::Result<()> {
        let mut active = self.active.lock().await;
        let Some(previous) = active.as_ref() else { return Ok(()) };
        if *previous.done.borrow() != Some(HubPhase::Failed) {
            return Ok(());
        }
        let owner = previous.owner;
        let port = previous.port;
        let still_alive = tokio::task::spawn_blocking(move || {
            Identity::capture(owner.pid).is_ok_and(|current| current == owner)
        })
        .await
        .map_err(|_| io::Error::other("Hub process verification aborted"))?;
        if still_alive {
            return Err(io::Error::other("Previous AGY Hub supervisor process is still alive"));
        }
        TcpListener::bind((Ipv4Addr::LOCALHOST, port))
            .map_err(|_| io::Error::other(format!("Previous AGY Hub port {port} is still occupied")))?;
        // Real supervisor process is dead and Hub port is free: release the
        // retained HubLease and clear the failed slot so rebinding can proceed.
        *previous._failed_owner.lock().await = None;
        *active = None;
        Ok(())
    }

    pub(crate) async fn start(&self, mut plan: HubLaunchPlan, lease: HubLease, mut image: PrivateHubImage, guest: Option<(&str, &Path)>, native_record: Option<&Path>, home: PathBuf) -> io::Result<HubStatus> {
        self.recover_failed().await?;
        let mut active = self.active.lock().await;
        if let Some(previous) = active.as_ref() {
            if !matches!(*previous.done.borrow(), Some(HubPhase::Stopped | HubPhase::Exited(_))) {
                return Err(io::Error::other("Previous AGY Hub has not been reaped"));
            }
        }
        let record = if let Some((guest_path, record)) = guest {
            if plan.argv.iter().filter(|arg| arg.as_str() == guest_path).count() != 1 {
                return Err(io::Error::other("Hub guest launch does not use the prepared image"));
            }
            Some(record.to_owned())
        } else {
            if plan.argv.iter().filter(|arg| Path::new(arg.as_str()) == image.path()).count() != 1 ||
                (plan.argv.first().map(|arg| Path::new(arg)) != Some(image.path()) &&
                 !(plan.argv.get(1).is_some_and(|arg| arg == "--library-path") &&
                   plan.argv.get(3).map(|arg| Path::new(arg)) == Some(image.path()))) {
                return Err(io::Error::other("Hub launch does not use the prepared image"));
            }
            native_record.map(Path::to_owned)
        };
        // A local Android execution requests a preferred port. The remote
        // deployment retains its configured fixed endpoint.
        let mut reservation = if record.is_some() { Some(plan.reserve_local_port()?) } else { None };
        let frame = plan.frame()?;
        let execution_id = record.as_ref().and_then(|path| path.file_name())
            .and_then(|id| id.to_str()).map(str::to_owned);
        let source_sha256 = image.source_sha256().to_owned();
        let generation = self.next.fetch_add(1, Ordering::Relaxed);
        let parent = std::process::id();
        let nonce = format!("{parent:032x}");
        let mut command = Command::new(&self.core);
        command.args(["stdio-v1", &nonce, &parent.to_string()]);
        if let Some(directory) = &record { command.arg(directory); }
        let image_cache_hit = image.cache_hit();
        let handshake_start = Instant::now();
        let launched = SystemTime::now();
        let mut child = command
            .current_dir(&plan.cwd)
            .env_clear()
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped())
            .kill_on_drop(true)
            .spawn()?;
        let owner = match child.id().ok_or_else(|| io::Error::other("Hub supervisor missing"))
            .and_then(Identity::capture) {
            Ok(owner) => owner,
            Err(error) => {
                terminate(&mut child);
                let _ = child.wait().await;
                // A record may be armed already, and cleanup is not attested.
                if record.is_some() { image.preserve_on_failure(); }
                return Err(error);
            }
        };
        let mut input = child.stdin.take().expect("piped runtime input");
        let mut output = child.stdout.take().expect("piped runtime output");
        let errors = child.stderr.take().expect("piped runtime errors");
        let startup = timeout(START_TIMEOUT, async {
            let expected = format!("AGCLIO/1 {nonce} {parent}\n");
            let mut received = vec![0; expected.len()];
            output.read_exact(&mut received).await?;
            if received != expected.as_bytes() {
                return Err(io::Error::other("Invalid AGY Hub runtime handshake"));
            }
            drop(reservation.take());
            input.write_all(&(frame.len() as u32).to_be_bytes()).await?;
            input.write_all(&frame).await?;
            Ok(())
        }).await;
        if !matches!(startup, Ok(Ok(()))) {
            drop(input);
            terminate(&mut child);
            let _ = child.wait().await;
            if record.is_some() { image.preserve_on_failure(); }
            return Err(io::Error::other("AGY Hub runtime startup failed"));
        }
        let core_handshake_ms = handshake_start.elapsed().as_millis() as u64;
        // Drain both native output streams without exposing raw credentials.
        drop(input);
        let feedback = Arc::new(Mutex::new(Feedback::default()));
        let mut out_task = tokio::spawn(agy_hub_feedback::drain(output, feedback.clone()));
        let mut err_task = tokio::spawn(agy_hub_feedback::drain(errors, feedback.clone()));
        let final_feedback = feedback.clone();
        let (stop, stop_rx) = watch::channel(false);
        let (done_tx, done) = watch::channel(None);
        let failed_owner = Arc::new(Mutex::new(None));
        let failure_guard = failed_owner.clone();
        let core = self.core.clone();
        let exited_at_ms = Arc::new(AtomicU64::new(0));
        let exit_clock = exited_at_ms.clone();
        tokio::spawn(async move {
            // Hold the cross-host lease until the shared supervisor is reaped.
            let _lease = lease;
            let mut image = image;
            let mut phase = tokio::select! {
                result = child.wait() => match result {
                    Ok(status) if status.code() == Some(125) || status.code().is_none() => HubPhase::Failed,
                    Ok(status) => HubPhase::Exited(status.code().unwrap_or(-1)),
                    Err(_) => HubPhase::Failed,
                },
                _ = crate::wait_for_shutdown(stop_rx) => {
                    terminate(&mut child);
                    match child.wait().await {
                        Ok(status) if status.code() == Some(143) => HubPhase::Stopped,
                        Ok(status) if status.code() == Some(125) || status.code().is_none() => HubPhase::Failed,
                        Ok(status) => HubPhase::Exited(status.code().unwrap_or(-1)),
                        Err(_) => HubPhase::Failed,
                    }
                }
            };
            // Linux environment tickets rely on the same native durable
            // stdio cleanup record as other guest executions.
            if let Some(directory) = &record {
                let code = match phase {
                    HubPhase::Stopped => Some(143),
                    HubPhase::Exited(code) => Some(code),
                    _ => None,
                };
                if !record_cleanup_confirmed(&core, directory, code).await {
                    phase = HubPhase::Failed;
                }
            }
            // Preserve the last native error line on exit; never wait indefinitely
            // for a descendant that retained an output pipe.
            if timeout(std::time::Duration::from_millis(100), async {
                let _ = tokio::join!(&mut out_task, &mut err_task);
            }).await.is_err() {
                out_task.abort();
                err_task.abort();
            }
            final_feedback.lock().await.clear_login();
            // Release the private image and lease before publishing a terminal state.
            if phase == HubPhase::Failed {
                image.preserve_on_failure();
                *failure_guard.lock().await = Some(_lease);
            } else {
                drop(image);
                drop(_lease);
            }
            exit_clock.store(epoch_ms(SystemTime::now()), Ordering::Release);
            done_tx.send_replace(Some(phase));
        });
        let instance = Instance {
            generation,
            execution_id,
            source_sha256,
            port: plan.port,
            owner,
            home,
            launched,
            exited_at_ms,
            core_handshake_ms,
            image_cache_hit,
            verified_discovery: Arc::new(Mutex::new(None)),
            feedback,
            stop,
            done,
            _failed_owner: failed_owner,
        };
        let status = instance.status();
        *active = Some(instance);
        Ok(status)
    }

    /// Consume native login URL only while the requested instance is live.
    /// The Android adapter still must associate it with an explicit login
    /// request; never navigate automatically from unrelated output.
    pub(crate) async fn begin_login(&self, generation: u64) -> io::Result<u64> {
        let active = self.active.lock().await;
        let instance = active.as_ref().filter(|v| v.generation == generation)
            .ok_or_else(|| io::Error::other("AGY Hub generation changed"))?;
        if instance.done.borrow().is_some() || *instance.stop.borrow() {
            return Err(io::Error::other("AGY Hub is not running"));
        }
        let attempt = instance.feedback.lock().await.begin_login();
        Ok(attempt)
    }

    pub(crate) async fn take_login_url(&self, generation: u64, attempt: u64, wait: bool) -> io::Result<Option<String>> {
        let (feedback, mut done, mut stop) = {
            let active = self.active.lock().await;
            let instance = active.as_ref().filter(|v| v.generation == generation)
                .ok_or_else(|| io::Error::other("AGY Hub generation changed"))?;
            (instance.feedback.clone(), instance.done.clone(), instance.stop.subscribe())
        };
        let deadline = tokio::time::Instant::now() + Duration::from_secs(8);
        loop {
            if done.borrow().is_some() || *stop.borrow() { return Ok(None); }
            let event = {
                let state = feedback.lock().await;
                let url = state.login_url(attempt);
                if url.is_some() || !wait { return Ok(url); }
                state.login_event.clone()
            };
            tokio::select! {
                _ = event.notified() => {},
                _ = done.changed() => return Ok(None),
                _ = stop.changed() => return Ok(None),
                _ = tokio::time::sleep_until(deadline) => return Ok(None),
            }
        }
    }

    pub(crate) async fn diagnostics(&self, generation: u64) -> io::Result<(Option<Diagnostic>, u64, u64, Vec<Diagnostic>)> {
        let active = self.active.lock().await;
        let instance = active.as_ref().filter(|v| v.generation == generation)
            .ok_or_else(|| io::Error::other("AGY Hub generation changed"))?;
        let feedback = instance.feedback.lock().await;
        Ok((feedback.diagnostic, feedback.output_lines, feedback.oversized_lines,
            feedback.recent_diagnostics.iter().copied().collect()))
    }

    /// A fresh credential candidate for this exact generation only. A TCP
    /// port alone is never accepted. Reuses verified native discovery records
    /// and O(depth) parent-PID ownership checks without repeated full `/proc`
    /// table scans.
    pub(crate) async fn probe(&self, generation: u64) -> io::Result<Option<(String, Option<String>)>> {
        let (owner, port, home, launched, done, stop, cached_slot) = {
            let active = self.active.lock().await;
            let instance = active.as_ref().filter(|v| v.generation == generation)
                .ok_or_else(|| io::Error::other("AGY Hub generation changed"))?;
            if instance.done.borrow().is_some() || *instance.stop.borrow() {
                return Ok(None);
            }
            (instance.owner, instance.port, instance.home.clone(), instance.launched,
                instance.done.clone(), instance.stop.clone(), instance.verified_discovery.clone())
        };
        // Fast path: reuse an already-verified native discovery record if both
        // supervisor and child identities and the discovery file metadata match.
        let cached = cached_slot.lock().await.clone();
        if let Some(record) = cached {
            let valid = tokio::task::spawn_blocking(move || record.is_still_valid(owner))
                .await.map_err(|_| io::Error::other("Hub discovery check stopped"))?;
            if valid {
                if done.borrow().is_some() || *stop.borrow() {
                    return Ok(None);
                }
                let active = self.active.lock().await;
                if !active.as_ref().is_some_and(|instance| instance.generation == generation) {
                    return Err(io::Error::other("AGY Hub generation changed"));
                }
                let record = cached_slot.lock().await.clone();
                if let Some(r) = record {
                    return Ok(Some((r.token, Some(r.version))));
                }
            } else {
                *cached_slot.lock().await = None;
            }
        }

        // Primary path: native private discovery (works on both Android and
        // Linux with O(depth) parent-PID verification, zero full `/proc` scan).
        let home_for_discovery = home.clone();
        let discovery = tokio::task::spawn_blocking(move || {
            private_discovery(owner, &home_for_discovery, port, launched)
        }).await.map_err(|_| io::Error::other("Hub discovery check stopped"))?;

        let candidate = match discovery {
            Ok(record) => {
                let result = Some((record.token.clone(), Some(record.version.clone())));
                *cached_slot.lock().await = Some(record);
                result
            }
            Err(discovery_err) => {
                if cfg!(target_os = "android") {
                    return Err(discovery_err);
                }
                // Fallback for desktop Linux setups where discovery file is not
                // yet written or unavailable: check `/proc/<pid>/net/tcp*` first
                // (immediately returns PermissionDenied on Android without scan).
                let network = tokio::task::spawn_blocking(move || owned_listeners(owner, port))
                    .await.map_err(|_| io::Error::other("Hub ownership check stopped"))?;
                match network {
                    Ok(before) => {
                        let candidate = fetch_csrf_candidate(port).await?;
                        let after = tokio::task::spawn_blocking(move || owned_listeners(owner, port))
                            .await.map_err(|_| io::Error::other("Hub ownership check stopped"))??;
                        if before != after { return Ok(None); }
                        if let Some(token) = candidate {
                            let observed = tokio::task::spawn_blocking(move || private_discovery(owner, &home, port, launched))
                                .await.ok().and_then(Result::ok);
                            let version = observed.as_ref().filter(|record| record.token == token).map(|record| record.version.clone());
                            if let Some(rec) = observed.filter(|record| record.token == token) {
                                *cached_slot.lock().await = Some(rec);
                            }
                            Some((token, version))
                        } else { None }
                    }
                    Err(error) if error.kind() == io::ErrorKind::PermissionDenied => {
                        return Err(discovery_err);
                    }
                    Err(error) => return Err(error),
                }
            }
        };
        if done.borrow().is_some() || *stop.borrow() {
            return Ok(None);
        }
        let active = self.active.lock().await;
        if !active.as_ref().is_some_and(|instance| instance.generation == generation) {
            return Err(io::Error::other("AGY Hub generation changed"));
        }
        Ok(candidate)
    }

    /// Wait for the shared supervisor to exit. If it entered Failed, verify
    /// real supervisor process exit and port release before releasing ownership.
    pub(crate) async fn stop(&self, generation: u64) -> io::Result<HubStatus> {
        let (done, port, owner_pid, core_handshake_ms, image_cache_hit) = {
            let active = self.active.lock().await;
            let instance = active.as_ref().filter(|v| v.generation == generation)
                .ok_or_else(|| io::Error::other("AGY Hub generation changed"))?;
            instance.stop.send_replace(true);
            (instance.done.clone(), instance.port, instance.owner.pid,
                instance.core_handshake_ms, instance.image_cache_hit)
        };
        let mut done = done;
        timeout(STOP_TIMEOUT, done.wait_for(|value| value.is_some())).await
            .map_err(|_| io::Error::other("AGY Hub stop timed out"))?
            .map_err(|_| io::Error::other("AGY Hub supervisor lost"))?;
        let status = {
            let active = self.active.lock().await;
            active.as_ref().filter(|v| v.generation == generation)
                .map(Instance::status)
                .ok_or_else(|| io::Error::other("AGY Hub generation changed"))?
        };
        if status.phase == HubPhase::Failed {
            self.recover_failed().await?;
            return Ok(HubStatus {
                generation,
                port,
                phase: HubPhase::Stopped,
                owner_pid,
                core_handshake_ms,
                image_cache_hit,
                started_at_ms: status.started_at_ms,
                exited_at_ms: status.exited_at_ms,
            });
        }
        Ok(status)
    }
}

async fn record_cleanup_confirmed(core: &Path, directory: &Path, code: Option<i32>) -> bool {
    let Some(code) = code.filter(|v| *v != 125) else { return false };
    let mut command = Command::new(core);
    command.arg("session-status-v1").arg(directory).env_clear().kill_on_drop(true);
    let Ok(Ok(result)) = timeout(Duration::from_secs(2), command.output()).await else { return false };
    if !result.status.success() || result.stdout.len() > 4096 { return false; }
    let Ok(status) = serde_json::from_slice::<serde_json::Value>(&result.stdout) else { return false; };
    status["id"].as_str() == directory.file_name().and_then(|v| v.to_str())
        && status["transport"] == "stdio-v1"
        && status["revision"].as_u64().is_some_and(|v| v >= 3)
        && status["exit_code"].as_i64() == Some(i64::from(code))
        && ((status["phase"] == "cancelled" && code == 143)
            || (status["phase"] == "exited" && (0..=255).contains(&code) && code != 125))
        && status["cleanup_confirmed"] == true && status["lease_inactive"] == true
}

fn terminate(child: &mut Child) {
    if let Some(pid) = child.id() {
        // Signal the owned Runtime Core supervisor, not a guessed Hub PID.
        // It reaps its own process tree and descendants.
        unsafe { libc::kill(pid as libc::pid_t, libc::SIGTERM); }
    }
}

const DEFAULT_CSRF_HEADER: &[u8; 20] = b"x-codeium-csrf-token";

pub(crate) fn framed_header(token: &str) -> io::Result<[u8; 20]> {
    if token.len() != 12 || !token.bytes().all(|b| b.is_ascii_digit() || b.is_ascii_lowercase()) {
        return Err(io::Error::other("Invalid Hub framed-header token"));
    }
    let mut header = *b"x-ag000000000000_9qx";
    header[4..16].copy_from_slice(token.as_bytes());
    Ok(header)
}

fn is_framed_header(value: &[u8]) -> bool {
    value.len() == 20 && value.starts_with(b"x-ag") && value.ends_with(b"_9qx")
        && value[4..16].iter().all(|b| b.is_ascii_digit() || b.is_ascii_lowercase())
}

/// Go-compatible transformation of a caller-owned binary buffer. No file
/// mutation occurs here; the integration must exclusively own the executable,
/// confirm its version and preserve executable permissions before publishing it.
/// Refuse mixed anchors instead of choosing an arbitrary previous header.
/// Performs a single pass over the buffer to collect and patch anchor offsets.
pub(crate) fn prepare_framed_header(image: &mut [u8], token: &str) -> io::Result<usize> {
    let desired = framed_header(token)?;
    let mut old: Option<[u8; 20]> = None;
    let mut offsets: Vec<usize> = Vec::new();
    for offset in memchr::memmem::find_iter(image, b"x-") {
        let Some(candidate) = image.get(offset..offset + 20) else { continue; };
        if candidate == DEFAULT_CSRF_HEADER || is_framed_header(candidate) {
            let current: [u8; 20] = candidate.try_into().expect("fixed-size header");
            match old {
                Some(previous) if previous != current => {
                    return Err(io::Error::other("Ambiguous Hub CSRF header anchors"));
                }
                None => old = Some(current),
                _ => {}
            }
            if offsets.last().is_none_or(|&prev| offset >= prev + 20) {
                offsets.push(offset);
            }
        }
    }
    let old = old.ok_or_else(|| io::Error::other("Hub CSRF header anchor not found"))?;
    if old == desired {
        return Ok(0);
    }
    for &start in &offsets {
        image[start..start + 20].copy_from_slice(&desired);
    }
    Ok(offsets.len())
}

/// Match the existing Go discovery formats without trusting arbitrary
/// redirects, unbounded bodies, or unrelated listener identities.
fn csrf_from_body(body: &[u8]) -> Option<String> {
    if body.len() > MAX_CSRF_BODY { return None; }
    let text = std::str::from_utf8(body).ok()?;
    let json = regex::Regex::new(r#""csrfToken":\s*"([^"]+)""#).ok()?;
    let html = regex::Regex::new(r#"(?i)(?:csrf[_-]?token|csrfToken)["']?\s*[:=]\s*["']([^"']+)["']"#).ok()?;
    for pattern in [json, html] {
        if let Some(token) = pattern.captures(text).and_then(|c| c.get(1))
            .and_then(|m| valid_csrf(m.as_str())) {
            return Some(token);
        }
    }
    None
}

fn valid_csrf(value: &str) -> Option<String> {
    let token = value.trim();
    (!token.is_empty() && token.len() <= 4096 && !token.chars().any(char::is_control))
        .then(|| token.to_owned())
}

/// Candidate only. Before any publication to Kotlin, the future host route
/// must verify the listener's generation/ownership and framed-header contract.
pub(crate) async fn fetch_csrf_candidate(port: u16) -> io::Result<Option<String>> {
    if port == 0 { return Err(io::Error::other("Invalid Hub port")); }
    let client = reqwest::Client::builder().no_proxy()
        .redirect(reqwest::redirect::Policy::none())
        .timeout(Duration::from_secs(1)).build()
        .map_err(|_| io::Error::other("Hub CSRF client initialization failed"))?;
    let mut response = client.get(format!("http://127.0.0.1:{port}/"))
        .header("User-Agent", "antiGem-Go-Supervisor").send().await
        .map_err(|_| io::Error::other("Hub CSRF discovery failed"))?;
    if !response.status().is_success() { return Ok(None); }
    if let Some(token) = response.headers().get("x-codeium-csrf-token")
        .and_then(|v| v.to_str().ok()).and_then(valid_csrf) {
        return Ok(Some(token));
    }
    let mut body = Vec::new();
    while let Some(chunk) = response.chunk().await
        .map_err(|_| io::Error::other("Hub CSRF response failed"))? {
        if body.len() + chunk.len() > MAX_CSRF_BODY { return Ok(None); }
        body.extend_from_slice(&chunk);
    }
    Ok(csrf_from_body(&body))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rotates_legacy_header_without_changing_binary_length() {
        let mut image = b"prefix x-codeium-csrf-token mid x-codeium-csrf-token suffix".to_vec();
        let size = image.len();
        assert_eq!(prepare_framed_header(&mut image, "abcdefghijkl").unwrap(), 2);
        assert_eq!(image.len(), size);
        assert_eq!(prepare_framed_header(&mut image, "abcdefghijkl").unwrap(), 0);
        assert_eq!(prepare_framed_header(&mut image, "123456789abc").unwrap(), 2);
        assert!(image.windows(20).any(|value| value == b"x-ag123456789abc_9qx"));
    }

    #[test]
    fn refuses_missing_or_ambiguous_headers_before_modification() {
        let mut image = b"x-codeium-csrf-token x-agabcdefghijkl_9qx".to_vec();
        let original = image.clone();
        assert!(prepare_framed_header(&mut image, "123456789abc").is_err());
        assert_eq!(image, original);
        assert!(prepare_framed_header(&mut image, "invalid").is_err());
        assert!(prepare_framed_header(&mut b"missing".to_vec(), "abcdefghijkl").is_err());
    }

    #[test]
    fn parses_legacy_discovery_formats() {
        assert_eq!(csrf_from_body(br#"{"csrfToken": "sample"}"#).as_deref(), Some("sample"));
        assert_eq!(csrf_from_body(b"csrf_token = 'sample'").as_deref(), Some("sample"));
        assert!(csrf_from_body(br#"{"csrfToken": ""}"#).is_none());
        assert!(csrf_from_body(&vec![b'x'; MAX_CSRF_BODY + 1]).is_none());
        assert!(valid_csrf("bad\nvalue").is_none());
    }

    #[test]
    fn native_port_reservation_excludes_other_local_instances() {
        let occupied = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).unwrap();
        let preferred = occupied.local_addr().unwrap().port();
        let mut first = HubLaunchPlan { argv: vec!["/tmp/agy".into(), format!("--hub-port={preferred}")],
            cwd: "/tmp".into(), env: BTreeMap::new(), port: preferred };
        let mut second = first.clone();
        let first_listener = first.reserve_local_port().unwrap();
        let second_listener = second.reserve_local_port().unwrap();
        assert_ne!(first.port, preferred);
        assert_ne!(first.port, second.port);
        assert_eq!(first.argv[1], format!("--hub-port={}", first.port));
        assert_eq!(second.argv[1], format!("--hub-port={}", second.port));
        assert_eq!(first_listener.local_addr().unwrap().port(), first.port);
        assert_eq!(second_listener.local_addr().unwrap().port(), second.port);
    }

    #[test]
    fn rejects_invalid_launch_before_spawn() {
        let mut plan = HubLaunchPlan { argv: vec!["agy".into()], cwd: "/tmp".into(),
            env: BTreeMap::new(), port: 1235 };
        assert!(plan.frame().is_err());
        plan.argv = vec!["/tmp/agy".into(), "--hub".into()];
        assert!(plan.frame().is_ok());
        plan.port = 0;
        assert!(plan.frame().is_err());
    }

    #[tokio::test]
    async fn recover_failed_releases_lease_only_when_process_dead_and_port_free() {
        use std::os::unix::fs::PermissionsExt;
        let dir = tempfile::tempdir().unwrap();
        std::fs::set_permissions(dir.path(), std::fs::Permissions::from_mode(0o700)).unwrap();
        let lease = HubLease::acquire(dir.path()).unwrap();
        // Hold a real loopback port to verify occupied port blocks recovery.
        let occupied = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).unwrap();
        let port = occupied.local_addr().unwrap().port();
        // Spawn and immediately reap a short-lived child to obtain a dead Identity.
        let mut short = std::process::Command::new("/system/bin/sh")
            .args(["-c", "exit 0"])
            .spawn()
            .or_else(|_| std::process::Command::new("/bin/sh").args(["-c", "exit 0"]).spawn())
            .unwrap();
        let dead_owner = Identity::capture(short.id()).unwrap();
        let _ = short.wait();

        let manager = HubManager::new(std::env::current_exe().unwrap()).unwrap();
        let (stop, _) = watch::channel(false);
        let (_, done) = watch::channel(Some(HubPhase::Failed));
        *manager.active.lock().await = Some(Instance {
            generation: 1,
            execution_id: None,
            source_sha256: String::new(),
            port,
            owner: dead_owner,
            home: dir.path().to_path_buf(),
            launched: SystemTime::now(),
            exited_at_ms: Arc::new(AtomicU64::new(0)),
            core_handshake_ms: 0,
            image_cache_hit: false,
            verified_discovery: Arc::new(Mutex::new(None)),
            feedback: Arc::new(Mutex::new(Feedback::default())),
            stop,
            done,
            _failed_owner: Arc::new(Mutex::new(Some(lease))),
        });

        // Port still occupied: must refuse recovery and keep HubLease held.
        assert!(manager.recover_failed().await.is_err());
        assert!(HubLease::acquire(dir.path()).is_err());

        // Free port: dead supervisor + free port -> recovery succeeds and releases HubLease.
        drop(occupied);
        manager.recover_failed().await.unwrap();
        assert!(manager.status().await.is_none());
        let reacquired = HubLease::acquire(dir.path()).unwrap();
        drop(reacquired);
    }

    #[tokio::test]
    async fn old_generation_cannot_stop_current_hub_and_exit_remains_observable() {
        let dir = tempfile::tempdir().unwrap();
        let manager = Arc::new(HubManager::new(std::env::current_exe().unwrap()).unwrap());
        let (stop, mut stopping) = watch::channel(false);
        let (done, completion) = watch::channel(None);
        let exit_clock = Arc::new(AtomicU64::new(0));
        *manager.active.lock().await = Some(Instance {
            generation: 2,
            execution_id: Some("original-record".into()),
            source_sha256: "original-digest".into(),
            port: 1235,
            owner: Identity::capture(std::process::id()).unwrap(),
            home: dir.path().to_path_buf(),
            launched: SystemTime::now(),
            exited_at_ms: exit_clock.clone(),
            core_handshake_ms: 0,
            image_cache_hit: false,
            verified_discovery: Arc::new(Mutex::new(None)),
            feedback: Arc::new(Mutex::new(Feedback::default())),
            stop,
            done: completion,
            _failed_owner: Arc::new(Mutex::new(None)),
        });

        assert!(manager.stop(1).await.is_err());
        assert!(manager.probe(1).await.is_err());
        assert!(manager.completion(1).await.is_none());
        assert!(manager.replay_bind("different-record").await.is_none());
        let (original, digest) = manager.replay_bind("original-record").await.unwrap();
        assert_eq!(original.generation, 2);
        assert_eq!(original.port, 1235);
        assert_eq!(digest, "original-digest");
        let mut observer = manager.completion(2).await.unwrap();
        assert!(observer.borrow().is_none());
        assert!(!*stopping.borrow());
        assert_eq!(manager.status().await.unwrap().phase, HubPhase::Starting);

        let owner = manager.clone();
        let stop_task = tokio::spawn(async move { owner.stop(2).await });
        timeout(Duration::from_secs(5), stopping.wait_for(|value| *value))
            .await.unwrap().unwrap();
        assert!(!stop_task.is_finished());
        exit_clock.store(123, Ordering::Release);
        done.send_replace(Some(HubPhase::Exited(7)));
        let observed = timeout(Duration::from_secs(1), observer.wait_for(Option::is_some))
            .await.unwrap().unwrap().clone();
        assert_eq!(observed, Some(HubPhase::Exited(7)));
        let terminal = timeout(Duration::from_secs(5), stop_task)
            .await.unwrap().unwrap().unwrap();
        assert_eq!(terminal.phase, HubPhase::Exited(7));
        assert_eq!(terminal.exited_at_ms, Some(123));

        // Independent state readers, including a reconnecting observer, must
        // receive the terminal result without restarting or probing the CLI.
        assert_eq!(manager.status().await, Some(terminal.clone()));
        assert_eq!(manager.probe(2).await.unwrap(), None);
        assert!(manager.begin_login(2).await.is_err());
        assert_eq!(manager.status().await, Some(terminal));
    }
}
