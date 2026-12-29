//! Reusable foreground daemon supervisor built on top of `runtime_stdio`.
//!
//! Centralizes instance ownership (`runtime_id` slots, `execution_id`, monotonic
//! generation tracking), bounded log capture with ANSI stripping, startup timeout
//! & failure cleanup, port/environment helpers, and output-based readiness.
use crate::{
    runtime_stdio::{
        fresh_execution_record, launch_runtime, launch_runtime_admitted, seal_failed_unstarted,
        terminate,
    },
    wait_for_shutdown,
};
use futures_util::future::BoxFuture;
use serde_json::{Value, json};
use std::{
    collections::{BTreeMap, VecDeque},
    fs::{self, OpenOptions},
    io,
    net::{Ipv4Addr, TcpListener},
    os::unix::fs::OpenOptionsExt,
    path::PathBuf,
    sync::{
        Arc, Mutex,
        atomic::{AtomicU64, Ordering},
    },
    time::Duration,
};
use tokio::{
    io::{AsyncRead, AsyncReadExt, AsyncWriteExt},
    sync::{Mutex as AsyncMutex, oneshot, watch},
};

pub(crate) const DEFAULT_STARTUP_TIMEOUT: Duration = Duration::from_secs(45);
pub(crate) const DEFAULT_LOG_MAX_BYTES: usize = 2 * 1024 * 1024;
pub(crate) const DEFAULT_MAX_TAIL_LINES: usize = 20;
const MAX_LINE_BUFFER_BYTES: usize = 16 * 1024;

/// Controls how [`DaemonHost::bind`] handles an already-live daemon for the same `runtime_id`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum ReusePolicy {
    /// Reuse any live daemon for the same `runtime_id`, sealing the new `execution_id` if different.
    ReuseLive,
    /// Only replay the same live ticket; a fresh ticket cannot adopt a live daemon.
    ReplayExact,
}

/// Metadata produced by a [`ReadinessProbe`] and attached to a live daemon entry.
pub(crate) trait DaemonMetadata: Clone + Send + Sync + 'static {
    /// Port discovered by the probe (if any) for inventory reporting and ownership checks.
    fn port(&self) -> Option<u16> {
        None
    }
    fn profile(&self) -> Option<&str> { None }
}

impl DaemonMetadata for () {}

/// Readiness detection for a foreground daemon using its output.
pub(crate) trait ReadinessProbe: Send + Sync {
    type Output: DaemonMetadata;

    /// File-backed readiness keeps process output in its private startup log.
    const READINESS_FROM_OUTPUT: bool = true;

    /// Prepare provider-specific paths only after this runtime slot admits a launch.
    fn prepare_launch(&mut self) -> io::Result<()> {
        Ok(())
    }

    /// Invoked for every ANSI-stripped, non-empty line emitted on stdout or stderr.
    fn on_output_line(&self, line: &str);

    /// Invoked when both stdout and stderr close before readiness completes.
    fn on_output_closed(&self);

    /// Resolves with adapter metadata once the daemon is ready to accept traffic.
    fn wait_ready(&self, supervisor_pid: Option<u32>) -> BoxFuture<'_, io::Result<Self::Output>>;
}

/// Readiness probe that parses stdout/stderr lines using a caller-supplied extractor.
pub(crate) struct OutputLineProbe<T, F> {
    parser: F,
    closed_message: &'static str,
    tx: Mutex<Option<oneshot::Sender<io::Result<T>>>>,
    rx: Mutex<Option<oneshot::Receiver<io::Result<T>>>>,
}

impl<T, F> OutputLineProbe<T, F>
where
    T: DaemonMetadata,
    F: Fn(&str) -> Option<T> + Send + Sync,
{
    pub(crate) fn new(closed_message: &'static str, parser: F) -> Self {
        let (tx, rx) = oneshot::channel();
        Self {
            parser,
            closed_message,
            tx: Mutex::new(Some(tx)),
            rx: Mutex::new(Some(rx)),
        }
    }
}

impl<T, F> ReadinessProbe for OutputLineProbe<T, F>
where
    T: DaemonMetadata,
    F: Fn(&str) -> Option<T> + Send + Sync,
{
    type Output = T;

    fn on_output_line(&self, line: &str) {
        let mut guard = self.tx.lock().unwrap();
        if guard.is_some() {
            if let Some(parsed) = (self.parser)(line) {
                if let Some(tx) = guard.take() {
                    let _ = tx.send(Ok(parsed));
                }
            }
        }
    }

    fn on_output_closed(&self) {
        if let Some(tx) = self.tx.lock().unwrap().take() {
            let _ = tx.send(Err(io::Error::other(self.closed_message)));
        }
    }

    fn wait_ready(&self, _supervisor_pid: Option<u32>) -> BoxFuture<'_, io::Result<Self::Output>> {
        let rx = self.rx.lock().unwrap().take();
        let closed_message = self.closed_message;
        Box::pin(async move {
            let rx = rx.ok_or_else(|| io::Error::other("Readiness probe already consumed"))?;
            match rx.await {
                Ok(result) => result,
                Err(_) => Err(io::Error::other(closed_message)),
            }
        })
    }
}

/// Launch parameters for starting a foreground daemon via [`DaemonHost::bind`].
pub(crate) struct LaunchSpec {
    pub(crate) runtime_id: String,
    pub(crate) execution_id: String,
    pub(crate) argv: Vec<String>,
    pub(crate) cwd: PathBuf,
    pub(crate) env: BTreeMap<String, String>,
    pub(crate) log: PathBuf,
    pub(crate) port: u16,
    pub(crate) startup_timeout: Duration,
    pub(crate) log_max_bytes: usize,
    pub(crate) unset_env: Vec<String>,
    pub(crate) reuse_policy: ReusePolicy,
    pub(crate) service_label: &'static str,
    pub(crate) port_reservation: Option<TcpListener>,
    // Optional strictly private child stdin startup data, never encoded into launch argv/env/log.
    pub(crate) private_startup_frame:Option<Vec<u8>>,
}

/// Snapshot of a live bound daemon returned to adapter callers.
#[derive(Debug, Clone)]
pub(crate) struct BoundDaemon<M> {
    pub(crate) runtime_id: String,
    pub(crate) execution_id: String,
    pub(crate) generation: String,
    #[allow(dead_code)]
    pub(crate) generation_seq: u64,
    pub(crate) port: u16,
    pub(crate) metadata: M,
}

type Slot<M> = Arc<AsyncMutex<Option<DaemonEntry<M>>>>;

struct DaemonEntry<M> {
    execution_id: String,
    generation: String,
    generation_seq: u64,
    port: u16,
    metadata: Option<M>,
    service_label: &'static str,
    stop: watch::Sender<bool>,
    exit: watch::Receiver<Option<bool>>,
    last_activity: Arc<Mutex<std::time::Instant>>,
}

impl<M: DaemonMetadata> DaemonEntry<M> {
    fn live(&self) -> bool {
        self.metadata.is_some()
            && self.exit.borrow().is_none()
            && self.exit.has_changed().is_ok()
            && !*self.stop.borrow()
    }

    fn touch(&self) {
        *self.last_activity.lock().unwrap_or_else(|e| e.into_inner()) = std::time::Instant::now();
    }

    fn idle_for(&self, idle_after: Duration) -> bool {
        self.last_activity
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .elapsed()
            >= idle_after
    }

    fn bound(&self, runtime_id: &str) -> Option<BoundDaemon<M>> {
        self.metadata.clone().map(|metadata| BoundDaemon {
            runtime_id: runtime_id.to_owned(),
            execution_id: self.execution_id.clone(),
            generation: self.generation.clone(),
            generation_seq: self.generation_seq,
            port: self.port,
            metadata,
        })
    }

    async fn stop(&mut self) -> io::Result<()> {
        self.stop.send_replace(true);
        match *self.exit.wait_for(Option::is_some).await.map_err(io::Error::other)? {
            Some(true) => Ok(()),
            _ => Err(io::Error::other(format!("{} process cleanup not confirmed", self.service_label))),
        }
    }
}

/// Generic foreground daemon host managing one owned runtime slot per `runtime_id`.
pub(crate) struct DaemonHost<M: DaemonMetadata> {
    core: PathBuf,
    shutdown: watch::Receiver<bool>,
    daemons: Arc<Mutex<BTreeMap<String, Slot<M>>>>,
    next_generation: Arc<AtomicU64>,
}

impl<M: DaemonMetadata> Clone for DaemonHost<M> {
    fn clone(&self) -> Self {
        Self {
            core: self.core.clone(),
            shutdown: self.shutdown.clone(),
            daemons: self.daemons.clone(),
            next_generation: self.next_generation.clone(),
        }
    }
}

impl<M: DaemonMetadata> DaemonHost<M> {
    pub(crate) fn new(core: PathBuf, shutdown: watch::Receiver<bool>) -> Self {
        Self {
            core,
            shutdown,
            daemons: Arc::default(),
            next_generation: Arc::new(AtomicU64::new(1)),
        }
    }

    fn slot(&self, runtime_id: &str) -> Option<Slot<M>> {
        self.daemons.lock().unwrap().get(runtime_id).cloned()
    }

    async fn retire(current: &mut Option<DaemonEntry<M>>, execution_id: Option<&str>) -> io::Result<bool> {
        if let Some(daemon) =
            current.as_mut().filter(|daemon| execution_id.is_none_or(|id| daemon.execution_id == id))
        {
            let was_live = daemon.live();
            daemon.stop().await?;
            *current = None;
            return Ok(was_live);
        }
        Ok(false)
    }

    /// Binds (or reuses according to `spec.reuse_policy`) a supervised daemon for `spec.runtime_id`.
    ///
    /// Any failure before runtime registration seals the unused execution ticket via `runtime_stdio`.
    pub(crate) async fn bind<P>(&self, spec: LaunchSpec, probe: P) -> io::Result<BoundDaemon<M>>
    where
        P: ReadinessProbe<Output = M> + 'static,
    {
        let execution_id = spec.execution_id.clone();
        let result = self.bind_inner(spec, probe).await;
        if result.is_err() {
            seal_failed_unstarted(&self.core, &execution_id).await;
        }
        result
    }

    async fn bind_inner<P>(&self, mut spec: LaunchSpec, mut probe: P) -> io::Result<BoundDaemon<M>>
    where
        P: ReadinessProbe<Output = M> + 'static,
    {
        let slot = self.daemons.lock().unwrap().entry(spec.runtime_id.clone()).or_default().clone();
        let mut current = slot.lock().await;
        if *self.shutdown.borrow() {
            return Err(io::Error::other("Bridge is stopping"));
        }

        if let Some(daemon) = current.as_ref() {
            match spec.reuse_policy {
                ReusePolicy::ReuseLive => {
                    if daemon.live() {
                        daemon.touch();
                        if daemon.execution_id != spec.execution_id {
                            seal_failed_unstarted(&self.core, &spec.execution_id).await;
                        }
                        if let Some(bound) = daemon.bound(&spec.runtime_id) {
                            return Ok(bound);
                        }
                    }
                }
                ReusePolicy::ReplayExact => {
                    if daemon.execution_id == spec.execution_id {
                        return daemon.live().then(|| daemon.bound(&spec.runtime_id)).flatten()
                            .ok_or_else(|| io::Error::other(format!(
                                "Original {} execution is no longer active", spec.service_label
                            )));
                    }
                    if daemon.live() {
                        return Err(io::Error::other(format!(
                            "{} is already running in this environment", spec.service_label
                        )));
                    }
                }
            }
        }

        Self::retire(&mut current, None).await?;
        let record = fresh_execution_record(&spec.execution_id)?;
        probe.prepare_launch()?;
        let generation_seq = self.next_generation.fetch_add(1, Ordering::Relaxed);
        let generation = format_generation(&spec.execution_id, generation_seq);
        sanitize_env(&mut spec.env, &spec.unset_env);

        if let Some(parent) = spec.log.parent().filter(|parent| !parent.as_os_str().is_empty()) {
            fs::create_dir_all(parent)?;
        }
        match fs::remove_file(&spec.log) {
            Err(error) if error.kind() != io::ErrorKind::NotFound => return Err(error),
            _ => (),
        }
        let log = OpenOptions::new().write(true).create_new(true).mode(0o600).open(&spec.log)?;
        let frame = serde_json::to_vec(&json!({
            "argv": spec.argv,
            "env": spec.env,
            "owned_tree": true,
        }))?;

        let (mut child, mut input, stdout, stderr) = if let Some(reservation) = spec.port_reservation.take() {
            launch_runtime_admitted(&self.core, &spec.cwd, &frame, Some(&record), || {
                drop(reservation);
                Ok(())
            })
            .await?
        } else {
            launch_runtime(&self.core, &spec.cwd, &frame, Some(&record)).await?
        };

        if let Some(private)=spec.private_startup_frame.take(){
            let sent=tokio::time::timeout(Duration::from_secs(5),input.write_all(&private)).await;
            if !matches!(sent,Ok(Ok(()))){drop(input);let _=terminate(&mut child).await;return Err(io::Error::other("Private daemon startup channel failed"));}
        }
        let supervisor_pid = child.id();
        let probe = Arc::new(probe);
        let tail = Arc::new(Mutex::new(P::READINESS_FROM_OUTPUT.then(VecDeque::new)));
        let mut log_task = tokio::spawn(capture_output(
            log,
            spec.log.clone(),
            stdout,
            stderr,
            spec.log_max_bytes,
            probe.clone(),
            tail.clone(),
        ));

        let timeout_secs = spec.startup_timeout.as_secs();
        let ready = tokio::select! {
            result = child.wait() => match result {
                Ok(status) => Err(io::Error::other(format!(
                    "{} exited during startup: {status}",
                    spec.service_label
                ))),
                Err(error) => Err(error),
            },
            _ = wait_for_shutdown(self.shutdown.clone()) => Err(io::Error::other("Bridge is stopping")),
            result = tokio::time::timeout(spec.startup_timeout, probe.wait_ready(supervisor_pid)) => match result {
                Ok(Ok(metadata)) => Ok(metadata),
                Ok(Err(error)) => Err(error),
                Err(_) => Err(io::Error::other(format!(
                    "Timed out waiting for {} readiness ({timeout_secs}s)",
                    spec.service_label
                ))),
            },
        };

        let metadata = match ready {
            Ok(metadata) => metadata,
            Err(error) => {
                drop(input);
                let status = terminate(&mut child).await;
                let error = if P::READINESS_FROM_OUTPUT {
                    if tokio::time::timeout(Duration::from_millis(200), &mut log_task).await.is_err() {
                        log_task.abort();
                    }
                    let recent = tail.lock().unwrap().take().unwrap_or_default();
                    with_tail_lines(error, &recent)
                } else {
                    io::Error::new(error.kind(), format!("{error}. Startup log: {}", spec.log.display()))
                };
                if !status.is_ok_and(cleanup_confirmed) {
                    let (stop, _) = watch::channel(true);
                    let (_, exit) = watch::channel(Some(false));
                    *current = Some(DaemonEntry {
                        execution_id: spec.execution_id,
                        generation,
                        generation_seq,
                        port: spec.port,
                        metadata: None,
                        service_label: spec.service_label,
                        stop,
                        exit,
                        last_activity: Arc::new(Mutex::new(std::time::Instant::now())),
                    });
                    return Err(io::Error::other(format!(
                        "{error}; {} process cleanup not confirmed",
                        spec.service_label
                    )));
                }
                return Err(error);
            }
        };

        let resolved_port = metadata.port().filter(|&p| p != 0).unwrap_or(spec.port);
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
            if P::READINESS_FROM_OUTPUT {
                if tokio::time::timeout(Duration::from_millis(200), &mut log_task).await.is_err() {
                    log_task.abort();
                }
            }
            drop(log_task);
            exited.send_replace(Some(status.is_ok_and(cleanup_confirmed)));
        });

        let entry = DaemonEntry {
            execution_id: spec.execution_id,
            generation,
            generation_seq,
            port: resolved_port,
            metadata: Some(metadata),
            service_label: spec.service_label,
            stop,
            exit,
            last_activity: Arc::new(Mutex::new(std::time::Instant::now())),
        };
        let bound = entry.bound(&spec.runtime_id).expect("live daemon metadata present");
        *current = Some(entry);
        Ok(bound)
    }

    /// Returns the currently live daemon for `runtime_id`, if any.
    pub(crate) async fn status(&self, runtime_id: &str) -> Option<BoundDaemon<M>> {
        self.with_running(runtime_id, |bound| bound).await
    }

    /// Inspect the live owner without letting another ticket replace this slot during the check.
    pub(crate) async fn with_running<T>(
        &self,
        runtime_id: &str,
        inspect: impl FnOnce(BoundDaemon<M>) -> T,
    ) -> Option<T> {
        let slot = self.slot(runtime_id)?;
        let current = slot.lock().await;
        current
            .as_ref()
            .filter(|daemon| daemon.live())
            .and_then(|daemon| {
                daemon.touch();
                daemon.bound(runtime_id)
            })
            .map(inspect)
    }

    /// Nonblocking generation proof for an already-authorized native tool call.
    pub(crate) fn is_generation_live(&self,runtime_id:&str,generation:&str)->bool {
        self.slot(runtime_id).is_some_and(|slot|slot.try_lock().is_ok_and(|entry|entry.as_ref().is_some_and(|bound|bound.generation==generation&&bound.live())))
    }

    pub(crate) fn active_count(&self) -> usize {
        self.daemons
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .values()
            .filter(|slot| {
                slot.try_lock()
                    .is_ok_and(|entry| entry.as_ref().is_some_and(DaemonEntry::live))
            })
            .count()
    }

    /// A held slot may be launching or draining; reserve capacity for it.
    pub(crate) fn occupied_count(&self) -> usize {
        self.daemons.lock().unwrap_or_else(|e| e.into_inner()).values().filter(|slot| {
            match slot.try_lock() {
                Ok(entry) => entry.as_ref().is_some_and(|daemon| *daemon.exit.borrow() != Some(true)),
                Err(_) => true,
            }
        }).count()
    }

    pub(crate) fn resident_generation(
        &self,
        runtime_id: &str,
        matches: impl FnOnce(&M) -> bool,
    ) -> Option<String> {
        let slot = self.slot(runtime_id)?;
        let current = slot.try_lock().ok()?;
        let daemon = current.as_ref().filter(|daemon| daemon.live())?;
        matches(daemon.metadata.as_ref()?).then(|| daemon.generation.clone())
    }

    pub(crate) async fn retire_resident(
        &self, runtime_id: &str, generation: &str, idle_after: Duration,
        matches: impl FnOnce(&M) -> bool,
    ) -> bool {
        let Some(slot) = self.slot(runtime_id) else { return false; };
        let Ok(mut current) = slot.try_lock() else { return false; };
        let exact_idle = current.as_ref().is_some_and(|daemon| {
            daemon.generation == generation && daemon.live() && daemon.idle_for(idle_after)
                && daemon.metadata.as_ref().is_some_and(matches)
        });
        exact_idle && Self::retire(&mut current, None).await.unwrap_or(false)
    }

    pub(crate) fn residency_keys(&self) -> Vec<(String, String)> {
        let slots: Vec<(String, _)> = self
            .daemons
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .iter()
            .map(|(id, slot)| (id.clone(), slot.clone()))
            .collect();
        slots
            .into_iter()
            .filter_map(|(runtime_id, slot)| {
                let current = slot.try_lock().ok()?;
                let daemon = current.as_ref().filter(|d| d.live())?;
                Some((runtime_id, daemon.generation.clone()))
            })
            .collect()
    }

    pub(crate) fn touch_runtime(&self, runtime_id: &str) {
        if let Some(slot) = self.slot(runtime_id) {
            if let Ok(current) = slot.try_lock() {
                if let Some(daemon) = current.as_ref() {
                    daemon.touch();
                }
            }
        }
    }

    pub(crate) async fn reap_idle_checked(
        &self,
        idle_after: Duration,
        mut allow: impl FnMut(&str, &str) -> bool,
    ) -> usize {
        let slots: Vec<(String, _)> = self
            .daemons
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .iter()
            .map(|(id, slot)| (id.clone(), slot.clone()))
            .collect();
        let mut stopped = 0usize;
        for (runtime_id, slot) in slots {
            let Ok(mut current) = slot.try_lock() else {
                continue;
            };
            let should_reap = current.as_ref().is_some_and(|daemon| {
                daemon.live() && daemon.idle_for(idle_after) && allow(&runtime_id, &daemon.generation)
            });
            if should_reap && Self::retire(&mut current, None).await.unwrap_or(false) {
                stopped += 1;
            }
        }
        stopped
    }

    pub(crate) async fn reap_idle(&self, idle_after: Duration) -> usize {
        self.reap_idle_checked(idle_after, |_, _| true).await
    }

    /// Resolve an implicit runtime only when exactly one slot is observably live.
    pub(crate) fn unique_running_runtime_id(&self) -> io::Result<Option<String>> {
        let daemons = self.daemons.lock().unwrap();
        let mut live = daemons.iter().filter(|(_, slot)| {
            slot.try_lock().is_ok_and(|entry| entry.as_ref().is_some_and(DaemonEntry::live))
        });
        let first = live.next().map(|(id, _)| id.clone());
        if live.next().is_some() {
            return Err(io::Error::other("Runtime ID is required"));
        }
        Ok(first)
    }

    /// Stops a single daemon matching `runtime_id` (and optional `execution_id` guard).
    /// Returns `true` if a live daemon was retired.
    pub(crate) async fn stop(&self, runtime_id: &str, execution_id: Option<&str>) -> io::Result<bool> {
        self.stop_exact(runtime_id, execution_id.map(str::trim).filter(|id| !id.is_empty())).await
    }

    pub(crate) async fn stop_exact(&self, runtime_id: &str, execution_id: Option<&str>) -> io::Result<bool> {
        let stopped = if let Some(slot) = self.slot(runtime_id) {
            Self::retire(&mut *slot.lock().await, execution_id).await?
        } else {
            false
        };
        if let Some(id) = execution_id {
            seal_failed_unstarted(&self.core, id).await;
        }
        Ok(stopped)
    }

    /// Concurrently stops every registered daemon across all `runtime_id` slots.
    pub(crate) async fn stop_all(&self) -> io::Result<()> {
        let slots: Vec<_> = self.daemons.lock().unwrap().values().cloned().collect();
        futures_util::future::join_all(
            slots.into_iter().map(|slot| async move { Self::retire(&mut *slot.lock().await, None).await }),
        )
        .await
        .into_iter()
        .collect::<io::Result<Vec<_>>>()
        .map(|_| ())
    }

    /// Non-blocking inventory snapshot compatible with `/api/local/services/inventory`.
    pub(crate) async fn snapshot(&self) -> Value {
        let slots: Vec<_> = self
            .daemons
            .lock()
            .unwrap()
            .iter()
            .map(|(runtime_id, slot)| (runtime_id.clone(), slot.clone()))
            .collect();
        let instances = slots
            .into_iter()
            .filter_map(|(runtime_id, slot)| {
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
                        "profile": daemon.metadata.as_ref().and_then(|metadata| metadata.profile()),
                        "port": daemon.port,
                        "running": daemon.live(),
                        "reaped": exit == Some(true),
                        "phase": phase,
                    })
                })
            })
            .collect::<Vec<_>>();
        json!({"success": true, "instances": instances})
    }

    /// Checks whether a live daemon under another `runtime_id` already owns `port`.
    #[allow(dead_code)]
    pub(crate) fn is_port_bound_by_other(&self, runtime_id: &str, port: u16) -> bool {
        if port == 0 {
            return false;
        }
        let slots: Vec<_> = self
            .daemons
            .lock()
            .unwrap()
            .iter()
            .filter(|(id, _)| id.as_str() != runtime_id)
            .map(|(_, slot)| slot.clone())
            .collect();
        slots.into_iter().any(|slot| {
            slot.try_lock()
                .ok()
                .and_then(|guard| guard.as_ref().map(|entry| entry.live() && entry.port == port))
                .unwrap_or(false)
        })
    }

    #[cfg(test)]
    pub(crate) fn insert_for_test(
        &self,
        runtime_id: &str,
        execution_id: &str,
        generation: &str,
        port: u16,
        metadata: M,
        service_label: &'static str,
    ) -> (watch::Receiver<bool>, watch::Sender<Option<bool>>) {
        let (stop, stopped) = watch::channel(false);
        let (done, exit) = watch::channel(None);
        let generation_seq = self.next_generation.fetch_add(1, Ordering::Relaxed);
        self.daemons.lock().unwrap().insert(
            runtime_id.to_owned(),
            Arc::new(AsyncMutex::new(Some(DaemonEntry {
                execution_id: execution_id.to_owned(),
                generation: generation.to_owned(),
                generation_seq,
                port,
                metadata: Some(metadata),
                service_label,
                stop,
                exit,
                last_activity: Arc::new(Mutex::new(std::time::Instant::now())),
            }))),
        );
        (stopped, done)
    }
}

pub(crate) fn cleanup_confirmed(status: std::process::ExitStatus) -> bool {
    status.code().is_some_and(|code| code != 125)
}

/// Formats a 32-hex `execution_id` into a canonical UUID generation string, falling back
/// to the raw ID or monotonic sequence number when non-standard.
pub(crate) fn format_generation(execution_id: &str, seq: u64) -> String {
    if execution_id.len() == 32 && execution_id.is_ascii() {
        format!(
            "{}-{}-{}-{}-{}",
            &execution_id[..8],
            &execution_id[8..12],
            &execution_id[12..16],
            &execution_id[16..20],
            &execution_id[20..],
        )
    } else if !execution_id.is_empty() {
        execution_id.to_owned()
    } else {
        seq.to_string()
    }
}

/// Strips sensitive or disallowed keys from an environment map prior to process launch.
pub(crate) fn sanitize_env<S: AsRef<str>>(env: &mut BTreeMap<String, String>, unset_env: &[S]) {
    for key in unset_env {
        env.remove(key.as_ref());
    }
}

/// Binds a loopback TCP listener on `preferred_port` (or an ephemeral port if 0) to
/// reserve the port until Runtime Core admission.
#[allow(dead_code)]
pub(crate) fn reserve_loopback_port(preferred_port: u16) -> io::Result<(TcpListener, u16)> {
    let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, preferred_port))?;
    let port = listener.local_addr()?.port();
    Ok((listener, port))
}

/// Validates that an observed daemon port matches the expected port when both are specified.
#[allow(dead_code)]
pub(crate) fn verify_port_ownership(expected_port: u16, observed_port: u16) -> io::Result<u16> {
    match (expected_port, observed_port) {
        (0, 0) => Err(io::Error::other("Daemon did not report a bound port")),
        (0, observed) => Ok(observed),
        (expected, 0) => Ok(expected),
        (expected, observed) if expected == observed => Ok(observed),
        (expected, observed) => Err(io::Error::other(format!(
            "Daemon port ownership mismatch: expected {expected}, observed {observed}"
        ))),
    }
}

/// Strips ANSI CSI, OSC, and single-character ESC sequences from a terminal output string.
pub(crate) fn strip_ansi(input: &str) -> String {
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

fn is_secret_delim(b: u8) -> bool {
    b.is_ascii_whitespace()
        || matches!(b, b'&' | b'"' | b'\'' | b')' | b']' | b'}' | b',' | b';' | b'>' | b'#')
}

pub(crate) fn redact_secrets(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    for line in input.split_inclusive('\n') {
        let trimmed_start = line.trim_start();
        let lower_head = trimmed_start.to_ascii_lowercase();
        if ["authorization:", "cookie:", "set-cookie:", "x-api-key:"]
            .iter()
            .any(|prefix| lower_head.starts_with(prefix))
        {
            if let Some(colon) = line.find(':') {
                out.push_str(&line[..=colon]);
                out.push_str(" [REDACTED]");
                if line.ends_with("\r\n") {
                    out.push_str("\r\n");
                } else if line.ends_with('\n') {
                    out.push('\n');
                }
                continue;
            }
        }
        let bytes = line.as_bytes();
        let lower = line.to_ascii_lowercase();
        let lower_bytes = lower.as_bytes();
        let mut i = 0usize;
        while i < bytes.len() {
            if lower_bytes[i..].starts_with(b"bearer ") {
                let mut val_start = i + 7;
                while val_start < bytes.len() && bytes[val_start] == b' ' {
                    val_start += 1;
                }
                let mut val_end = val_start;
                while val_end < bytes.len() && !is_secret_delim(bytes[val_end]) {
                    val_end += 1;
                }
                if val_end > val_start {
                    out.push_str(&line[i..val_start]);
                    out.push_str("[REDACTED]");
                    i = val_end;
                    continue;
                }
            }
            if bytes[i..].starts_with(b"sk-")
                && (i == 0 || !bytes[i - 1].is_ascii_alphanumeric())
            {
                let mut end = i + 3;
                while end < bytes.len()
                    && (bytes[end].is_ascii_alphanumeric() || bytes[end] == b'-' || bytes[end] == b'_')
                {
                    end += 1;
                }
                if end - i >= 16 {
                    out.push_str("sk-[REDACTED]");
                    i = end;
                    continue;
                }
            }
            let mut matched_key = None;
            for key in [
                "access_token=",
                "refresh_token=",
                "api_key=",
                "apikey=",
                "token=",
                "secret=",
                "password=",
                "code=",
            ] {
                if lower_bytes[i..].starts_with(key.as_bytes())
                    && (i == 0
                        || matches!(
                            bytes[i - 1],
                            b'?' | b'&' | b';' | b' ' | b'\t' | b'"' | b'\'' | b'(' | b'[' | b','
                        ))
                {
                    matched_key = Some(key.len());
                    break;
                }
            }
            if let Some(klen) = matched_key {
                let val_start = i + klen;
                let mut val_end = val_start;
                while val_end < bytes.len() && !is_secret_delim(bytes[val_end]) {
                    val_end += 1;
                }
                if val_end > val_start {
                    out.push_str(&line[i..val_start]);
                    out.push_str("[REDACTED]");
                    i = val_end;
                    continue;
                }
            }
            let ch = line[i..].chars().next().unwrap();
            out.push(ch);
            i += ch.len_utf8();
        }
    }
    out
}

fn with_tail_lines(error: io::Error, tail: &VecDeque<String>) -> io::Error {
    if tail.is_empty() {
        return error;
    }
    let summary = tail
        .iter()
        .map(|line| redact_secrets(line))
        .collect::<Vec<_>>()
        .join("\n");
    io::Error::new(error.kind(), format!("{error}; recent output:\n{summary}"))
}

fn process_line<P: ReadinessProbe>(
    raw_line: &str,
    probe: &P,
    tail: &Arc<Mutex<Option<VecDeque<String>>>>,
) {
    let cleaned = raw_line.as_bytes().contains(&0x1b).then(|| strip_ansi(raw_line));
    let trimmed = cleaned.as_deref().unwrap_or(raw_line).trim();
    if trimmed.is_empty() {
        return;
    }
    if let Some(lines) = tail.lock().unwrap().as_mut() {
        if lines.len() >= DEFAULT_MAX_TAIL_LINES {
            lines.pop_front();
        }
        lines.push_back(trimmed.to_owned());
    }
    probe.on_output_line(trimmed);
}

fn push_stream_bytes<P: ReadinessProbe>(
    line_buf: &mut Vec<u8>,
    chunk: &[u8],
    probe: &P,
    tail: &Arc<Mutex<Option<VecDeque<String>>>>,
) {
    for &byte in chunk {
        if byte == b'\n' || byte == b'\r' {
            if !line_buf.is_empty() {
                let line = String::from_utf8_lossy(line_buf);
                process_line(&line, probe, tail);
                line_buf.clear();
            }
        } else if line_buf.len() < MAX_LINE_BUFFER_BYTES {
            line_buf.push(byte);
        }
    }
}

fn flush_stream_bytes<P: ReadinessProbe>(
    line_buf: &mut Vec<u8>,
    probe: &P,
    tail: &Arc<Mutex<Option<VecDeque<String>>>>,
) {
    if !line_buf.is_empty() {
        let line = String::from_utf8_lossy(line_buf);
        process_line(&line, probe, tail);
        line_buf.clear();
    }
}

#[path = "daemon_host_log.rs"]
mod log_rotation;
use log_rotation::{drain_redacted_chunk, flush_redacted_pending, write_rotating_log};

async fn capture_output<P: ReadinessProbe>(
    log: fs::File,
    log_path: PathBuf,
    mut stdout: impl AsyncRead + Unpin,
    mut stderr: impl AsyncRead + Unpin,
    log_max_bytes: usize,
    probe: Arc<P>,
    tail: Arc<Mutex<Option<VecDeque<String>>>>,
) {
    let mut log = Some(tokio::fs::File::from_std(log));
    let mut out = [0u8; 4096];
    let mut err = [0u8; 4096];
    let mut out_line = Vec::new();
    let mut err_line = Vec::new();
    let mut out_redact = Vec::new();
    let mut err_redact = Vec::new();
    let (mut output, mut errors) = (true, true);
    let max_segment_bytes = if log_max_bytes == 0 { 0 } else { (log_max_bytes / 2).max(1) };
    let mut written: usize = 0;

    while output || errors {
        let (is_stdout, count) = tokio::select! {
            res = stdout.read(&mut out), if output => match res {
                Ok(n) if n > 0 => (true, n),
                _ => {
                    output = false;
                    if P::READINESS_FROM_OUTPUT {
                        flush_stream_bytes(&mut out_line, probe.as_ref(), &tail);
                    }
                    let flushed = flush_redacted_pending(&mut out_redact);
                    write_rotating_log(&mut log, &log_path, &mut written, max_segment_bytes, &flushed).await;
                    continue;
                }
            },
            res = stderr.read(&mut err), if errors => match res {
                Ok(n) if n > 0 => (false, n),
                _ => {
                    errors = false;
                    if P::READINESS_FROM_OUTPUT {
                        flush_stream_bytes(&mut err_line, probe.as_ref(), &tail);
                    }
                    let flushed = flush_redacted_pending(&mut err_redact);
                    write_rotating_log(&mut log, &log_path, &mut written, max_segment_bytes, &flushed).await;
                    continue;
                }
            },
        };
        let redacted_bytes = if is_stdout {
            if P::READINESS_FROM_OUTPUT {
                push_stream_bytes(&mut out_line, &out[..count], probe.as_ref(), &tail);
            }
            drain_redacted_chunk(&mut out_redact, &out[..count])
        } else {
            if P::READINESS_FROM_OUTPUT {
                push_stream_bytes(&mut err_line, &err[..count], probe.as_ref(), &tail);
            }
            drain_redacted_chunk(&mut err_redact, &err[..count])
        };
        write_rotating_log(&mut log, &log_path, &mut written, max_segment_bytes, &redacted_bytes).await;
    }
    if P::READINESS_FROM_OUTPUT {
        probe.on_output_closed();
    }
    if let Some(active) = log.as_mut() {
        let _ = active.flush().await;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn strips_ansi_csi_and_osc_sequences() {
        let raw = "\x1b[1;32mReady:\x1b[0m \x1b[4;36mhttp://127.0.0.1:41234/?token=abc123\x1b[0m";
        assert_eq!(strip_ansi(raw), "Ready: http://127.0.0.1:41234/?token=abc123");

        let osc_bel = "\x1b]8;;http://localhost:8080/?token=xyz\x07Open Link\x1b]8;;\x07";
        assert_eq!(strip_ansi(osc_bel), "Open Link");

        let osc_st = "\x1b]0;Window Title\x1b\\Body";
        assert_eq!(strip_ansi(osc_st), "Body");
    }

    #[test]
    fn redacts_tokens_and_auth_headers_in_output() {
        assert_eq!(
            redact_secrets("Ready: http://127.0.0.1:41234/?token=abc123&mode=dev"),
            "Ready: http://127.0.0.1:41234/?token=[REDACTED]&mode=dev"
        );
        assert_eq!(
            redact_secrets("Authorization: Bearer eyJhbGciOiJIUzI1NiJ9\n"),
            "Authorization: [REDACTED]\n"
        );
        assert_eq!(
            redact_secrets("used Bearer secret-tok and sk-1234567890abcdef1234"),
            "used Bearer [REDACTED] and sk-[REDACTED]"
        );
    }

    #[test]
    fn sanitizes_unset_env_keys() {
        let mut env = BTreeMap::from([
            ("DEEPSEEK_API_KEY".to_owned(), "sk-secret".to_owned()),
            ("OPENAI_API_KEY".to_owned(), "sk-other".to_owned()),
            ("HOME".to_owned(), "/data/local/home".to_owned()),
        ]);
        sanitize_env(&mut env, &["DEEPSEEK_API_KEY", "OPENAI_API_KEY"]);
        assert!(!env.contains_key("DEEPSEEK_API_KEY"));
        assert!(!env.contains_key("OPENAI_API_KEY"));
        assert_eq!(env.get("HOME").map(String::as_str), Some("/data/local/home"));
    }

    #[test]
    fn formats_generation_and_verifies_port_ownership() {
        assert_eq!(
            format_generation("0123456789abcdef0123456789abcdef", 1),
            "01234567-89ab-cdef-0123-456789abcdef"
        );
        assert_eq!(format_generation("custom-id", 2), "custom-id");
        assert_eq!(format_generation("", 7), "7");

        let (listener, port) = reserve_loopback_port(0).unwrap();
        assert!(port > 0);
        assert_eq!(verify_port_ownership(port, port).unwrap(), port);
        assert_eq!(verify_port_ownership(0, port).unwrap(), port);
        assert_eq!(verify_port_ownership(port, 0).unwrap(), port);
        assert!(verify_port_ownership(port, port.wrapping_add(1).max(1)).is_err());
        assert!(verify_port_ownership(0, 0).is_err());
        drop(listener);
    }

    #[tokio::test]
    async fn output_line_probe_handles_split_output_and_early_close() {
        let probe = OutputLineProbe::new("closed early", |line: &str| {
            (line == "DSH ready").then_some(())
        });
        let tail = Arc::new(Mutex::new(Some(VecDeque::new())));
        let mut buf = Vec::new();
        push_stream_bytes(&mut buf, b"starting\r\n\x1b[32m  DSH re", &probe, &tail);
        assert!(probe.tx.lock().unwrap().is_some());
        push_stream_bytes(&mut buf, b"ady  \x1b[0m", &probe, &tail);
        flush_stream_bytes(&mut buf, &probe, &tail);
        probe.wait_ready(None).await.unwrap();
        probe.on_output_closed();
        assert_eq!(probe.wait_ready(None).await.unwrap_err().to_string(), "Readiness probe already consumed");

        let closed = OutputLineProbe::new("closed early", |_: &str| None::<()>);
        closed.on_output_closed();
        assert_eq!(closed.wait_ready(None).await.unwrap_err().to_string(), "closed early");
    }

    #[tokio::test]
    async fn host_snapshot_is_non_blocking_and_tracks_port_ownership() {
        let (_shutdown_tx, shutdown) = watch::channel(false);
        let host: DaemonHost<()> = DaemonHost::new(PathBuf::from("runtime-core"), shutdown);
        let (_stopped, _done) =
            host.insert_for_test("app:termux", "exec-1", "gen-1", 41234, (), "Test");
        assert!(host.is_port_bound_by_other("app:ubuntu", 41234));
        assert!(!host.is_port_bound_by_other("app:termux", 41234));

        let locked_slot: Slot<()> = Arc::default();
        host.daemons.lock().unwrap().insert("app:busy".into(), locked_slot.clone());
        let guard = locked_slot.lock().await;
        let snap = tokio::time::timeout(Duration::from_secs(1), host.snapshot())
            .await
            .expect("snapshot must not block on busy slot");
        let rows = snap["instances"].as_array().unwrap();
        assert_eq!(rows.len(), 2);
        assert!(rows.iter().any(|r| r["runtimeId"] == "app:termux" && r["phase"] == "live"));
        assert!(rows.iter().any(|r| r["runtimeId"] == "app:busy" && r["running"] == false));
        drop(guard);
    }
}
