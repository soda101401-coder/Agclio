//! Own the Android OpenCode serve process through Runtime Core.
use crate::{
    opencode_config::ConfigState,
    opencode_proxy::OpenCodeProxy,
    runtime_stdio::{fresh_execution_record, launch_runtime_admitted, seal_failed_unstarted, seal_unused_execution, terminate},
    wait_for_shutdown,
};
use axum::{extract::State, http::StatusCode, response::IntoResponse, routing::{get, post}, Json, Router};
use serde::Deserialize;
use serde_json::{json, Value};
use std::{collections::BTreeMap, io::{self, Read}, net::{Ipv4Addr, TcpListener}, path::PathBuf, sync::{Arc, Mutex}, time::Duration};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::sync::{Mutex as AsyncMutex, watch};

type Slot = Arc<AsyncMutex<Option<Running>>>;
const STARTUP_LOG_LIMIT: usize = 4096;

fn append_startup_tail(tail: &mut Vec<u8>, chunk: &[u8]) {
    tail.extend_from_slice(chunk);
    let excess = tail.len().saturating_sub(STARTUP_LOG_LIMIT);
    if excess > 0 { drop(tail.drain(..excess)); }
}

fn startup_error(error: io::Error, tail: &[u8], password: &str) -> io::Error {
    let raw = String::from_utf8_lossy(tail);
    let diagnostic = raw.lines()
        .map(|line| {
            let clean = line.chars().filter(|ch| !ch.is_control()).collect::<String>();
            let masked = if password.is_empty() { clean } else { clean.replace(password, "[redacted]") };
            crate::daemon_host::redact_secrets(&masked)
        })
        .collect::<Vec<_>>()
        .join("\n");
    if diagnostic.trim().is_empty() { error } else {
        io::Error::new(error.kind(), format!("{error}; CLI stderr:\n{}", diagnostic.trim()))
    }
}

#[derive(Clone)]
pub(crate) struct Host {
    core: PathBuf,
    config: ConfigState,
    proxy: OpenCodeProxy,
    shutdown: watch::Receiver<bool>,
    instances: Arc<Mutex<BTreeMap<String, Slot>>>,
    team:Arc<Mutex<Option<(crate::services::mcp_team::TeamMcpState,std::net::SocketAddr)>>>,
    phone:Arc<Mutex<Option<crate::services::mcp_team::OpenCodePhoneHost>>>,
}

struct Running {
    generation: String,
    profile: Option<String>,
    execution_id: String,
    executable: String,
    port: u16,
    password: String,
    version: String,
    stop: watch::Sender<bool>,
    done: watch::Receiver<Option<Result<(), String>>>,
}

impl Running {
    fn live(&self) -> bool {
        !*self.stop.borrow() && self.done.borrow().is_none() && self.done.has_changed().is_ok()
    }

    fn binding(&self) -> Value {
        json!({"success": true, "bound": true, "generation": self.generation,
            "execution_id": self.execution_id, "profile": self.profile, "executable": self.executable,
            "port": self.port, "password": self.password, "version": self.version})
    }

    async fn stop(&mut self) -> io::Result<()> {
        self.stop.send_replace(true);
        let outcome = self.done.wait_for(Option::is_some).await
            .map_err(|_| io::Error::other("OpenCode cleanup task ended"))?;
        outcome.as_ref().expect("completed OpenCode cleanup").clone().map_err(io::Error::other)
    }
}

// Startup failure and normal exit use the same process-reaping result.
fn finish_process(status: io::Result<std::process::ExitStatus>) -> io::Result<()> {
    if status?.code().is_none_or(|code| code == 125) {
        return Err(io::Error::other("OpenCode process cleanup not confirmed"));
    }
    Ok(())
}

#[derive(Deserialize)]
struct Bind {
    runtime_id: String,
    execution_id: String,
    executable: String,
    #[serde(default)]
    restart: bool,
    argv: Vec<String>,
    cwd: PathBuf,
    env: BTreeMap<String, String>,
    config_directory: PathBuf,
}

const PORT_ARGUMENT: &str = "__AGCLIO_OPENCODE_PORT__";
const PASSWORD_ARGUMENT: &str = "__AGCLIO_OPENCODE_PASSWORD__";

impl Bind {
    /// Materialize the endpoint only after the owner has decided to start a
    /// new process. The Android executor plan may contain guest env arguments.
    fn prepare_endpoint(&mut self) -> io::Result<(TcpListener, u16, String)> {
        let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0))?;
        let port = listener.local_addr()?.port();
        let mut secret = [0u8; 32];
        std::fs::File::open("/dev/urandom")?.read_exact(&mut secret)?;
        let password = hex::encode(secret);
        let port_argument = port.to_string();
        for value in self.argv.iter_mut().chain(self.env.values_mut()) {
            if value.contains(PORT_ARGUMENT) || value.contains(PASSWORD_ARGUMENT) {
                *value = value.replace(PORT_ARGUMENT, &port_argument)
                    .replace(PASSWORD_ARGUMENT, &password);
            }
        }
        Ok((listener, port, password))
    }
}

#[derive(Deserialize)]
struct BindingRequest {
    runtime_id: String,
}

#[derive(Deserialize)]
struct Stop {
    runtime_id: String,
    generation: Option<String>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct ExactBinding {
    runtime_id: String,
    generation: String,
}

impl Host {
    pub(crate) fn new(core: PathBuf, config: ConfigState, proxy: OpenCodeProxy,
        shutdown: watch::Receiver<bool>) -> Self {
        Self { core, config, proxy, shutdown, instances: Arc::default(), team:Arc::default(), phone:Arc::default() }
    }

    pub(crate) fn attach_team_state(&self,state:crate::services::mcp_team::TeamMcpState,addr:std::net::SocketAddr){*self.team.lock().unwrap()=Some((state,addr));}
    pub(crate) fn attach_phone_host(&self, broker:crate::session_runtime::host_requests::HostRequests, owners:crate::session_runtime::store::SessionStore){*self.phone.lock().unwrap()=Some(crate::services::mcp_team::OpenCodePhoneHost::new(broker,owners));}
    async fn bind(&self, mut plan: Bind) -> io::Result<Value> {
        let slot = self.instances.lock().unwrap().entry(plan.runtime_id.clone()).or_default().clone();
        let mut current = slot.lock().await;
        if *self.shutdown.borrow() {
            return Err(io::Error::other("Bridge is stopping"));
        }
        if let Some(running) = current.as_ref().filter(|running| running.live()) {
            if running.execution_id == plan.execution_id {
                return Ok(running.binding());
            }
            if !plan.restart {
                seal_unused_execution(&self.core, &plan.execution_id).await?;
                if running.live() {
                    return Ok(running.binding());
                }
                return Err(io::Error::other("OpenCode exited during binding"));
            }
        }
        Self::retire(&mut current, None).await?;
        let record = fresh_execution_record(&plan.execution_id)?;
        let id = &plan.execution_id;
        let generation = format!("{}-{}-{}-{}-{}", &id[..8], &id[8..12],
            &id[12..16], &id[16..20], &id[20..]);
        let (reservation, port, password) = plan.prepare_endpoint()?;
        self.config.prepare(plan.config_directory.clone())?;
        if let Some(video) = self.proxy.local_video() {
            if self.config.prepare_video(&plan.config_directory, video).is_err() {
                eprintln!("[opencode] Video MCP configuration not confirmed");
            }
        }
        let wants_team=plan.env.get("AGCLIO_OC_TEAM_STDIN").is_some_and(|v|v=="1")||plan.argv.iter().any(|v|v=="AGCLIO_OC_TEAM_STDIN=1");
        let team=self.team.lock().unwrap().clone();
        let bound_profile=crate::opencode_config::profile_for_config_directory(&plan.config_directory);
        let usage_home=crate::bootstrap::android().and_then(|android|
            crate::opencode_proxy::UsageHome::from_launch(&android.files_dir,bound_profile.as_deref()?,
                &plan.runtime_id,&plan.config_directory,&plan.argv,&plan.env));
        let scope=if wants_team{match (team,bound_profile.clone()){
            (Some((state,addr)),Some(profile)) if addr.ip().is_loopback()=>{
                let proxy=self.proxy.clone();let runtime=plan.runtime_id.clone();let expected=generation.clone();
                let lease=state.register_provider_host(&profile,crate::session_runtime::types::ProviderId::Opencode,&plan.runtime_id,&generation,Arc::new(move||proxy.generation_for_runtime(&runtime).as_deref()==Some(expected.as_str())))?;
                if let Some(phone)=self.phone.lock().unwrap().clone(){lease.attach_phone_host(phone);}
                Some((lease,addr))
            }
            _=>None
        }}else{None};
        let frame = serde_json::to_vec(&json!({"argv": plan.argv, "env": plan.env, "owned_tree": true}))?;
        let (mut child, mut input, mut stdout, mut stderr) =
            launch_runtime_admitted(&self.core, &plan.cwd, &frame, Some(&record), || {
                // Release the port as the supervisor delivers the launch frame.
                drop(reservation);
                Ok(())
            }).await?;
        if let Some((lease,addr))=scope.as_ref(){
            let frame=format!("AGCLIO_OC_TEAM1 {} {}\n",lease.token(),addr);
            if !matches!(tokio::time::timeout(Duration::from_secs(5),input.write_all(frame.as_bytes())).await,Ok(Ok(()))){drop(input);let _=terminate(&mut child).await;return Err(io::Error::other("OpenCode private startup channel failed"))}
        }
        let stdout = tokio::spawn(async move { let _ = tokio::io::copy(&mut stdout, &mut tokio::io::sink()).await; });
        // Keep only a bounded startup diagnostic; continue draining after readiness.
        let startup_tail = Arc::new(Mutex::new(Some(Vec::new())));
        let diagnostic = startup_tail.clone();
        let mut stderr = tokio::spawn(async move {
            let mut buf = [0u8; 1024];
            while let Ok(n) = stderr.read(&mut buf).await {
                if n == 0 { break; }
                if let Some(tail) = diagnostic.lock().unwrap().as_mut() {
                    append_startup_tail(tail, &buf[..n]);
                }
            }
        });
        let ready = tokio::select! {
            status = child.wait() => status.and_then(|status|
                Err(io::Error::other(format!("OpenCode exited during startup: {status}")))),
            _ = wait_for_shutdown(self.shutdown.clone()) => Err(io::Error::other("Bridge is stopping")),
            result = tokio::time::timeout(Duration::from_secs(45), async {
                let mut delay_ms: u64 = 30;
                loop {
                    if let Some(version) = self.proxy.startup_version(port, &password).await {
                        return version;
                    }
                    tokio::time::sleep(Duration::from_millis(delay_ms)).await;
                    delay_ms = (delay_ms * 2).min(120);
                }
            }) => result.map_err(|_| io::Error::other("OpenCode native readiness timed out")),
        };
        let publication = ready.and_then(|version| self.proxy.publish_for_runtime_with_usage(&plan.runtime_id,port,&password,&generation,bound_profile.as_deref(),usage_home)
            .map(|()| version));
        let version = match publication {
            Ok(publication) => publication,
            Err(error) => {
                drop(input);
                let status = terminate(&mut child).await;
                stdout.abort();
                // Drain final stderr without indefinitely waiting for an inherited pipe.
                if tokio::time::timeout(Duration::from_millis(200), &mut stderr).await.is_err() {
                    stderr.abort();
                }
                let error = startup_error(error, &startup_tail.lock().unwrap().take().unwrap_or_default(), &password);
                if let Err(cleanup) = finish_process(status) {
                    // Preserve the same failed native instance state used when
                    // an already-ready process cannot be reaped.
                    let (stop, _) = watch::channel(true);
                    let (_, done) = watch::channel(Some(Err(cleanup.to_string())));
                    *current = Some(Running {
                        generation, profile: bound_profile.clone(), execution_id: plan.execution_id,
                        executable: plan.executable, port, password,
                        version: String::new(), stop, done,
                    });
                    return Err(io::Error::other(format!("{error}; cleanup: {cleanup}")));
                }
                return Err(error);
            }
        };
        if let Some((lease,_))=scope.as_ref(){lease.publish();}
        let (stop, stopping) = watch::channel(false);
        let (done, completion) = watch::channel(None);
        let _ = startup_tail.lock().unwrap().take();
        let proxy = self.proxy.clone();
        let owned_generation = generation.clone();
        let execution_id = plan.execution_id;
        let shutdown = self.shutdown.clone();
        tokio::spawn(async move {
            let status = tokio::select! {
                status = child.wait() => status,
                _ = wait_for_shutdown(stopping) => terminate(&mut child).await,
                _ = wait_for_shutdown(shutdown) => terminate(&mut child).await,
            };
            drop(input);
            proxy.unpublish(&owned_generation);
            drop(scope);
            stdout.abort();
            stderr.abort();
            let cleanup = finish_process(status);
            done.send_replace(Some(cleanup.map_err(|error| error.to_string())));
        });
        let running = Running { generation, profile: bound_profile, execution_id,
            executable: plan.executable, port, password,
            version, stop, done: completion };
        let result = running.binding();
        *current = Some(running);
        Ok(result)
    }

    async fn binding(&self, runtime_id: &str) -> Value {
        let slot = self.instances.lock().unwrap().get(runtime_id).cloned();
        if let Some(slot) = slot {
            let current = slot.lock().await;
            if let Some(running) = current.as_ref().filter(|running| running.live()) {
                return running.binding();
            }
        }
        json!({"success": true, "bound": false})
    }

    async fn retire(current: &mut Option<Running>, generation: Option<&str>) -> io::Result<()> {
        if let Some(running) = current.as_mut().filter(|running| generation.is_none_or(|id| running.generation == id)) {
            running.stop().await?;
            *current = None;
        }
        Ok(())
    }

    async fn stop(&self, request: Stop) -> io::Result<Value> {
        let slot = self.instances.lock().unwrap().get(&request.runtime_id).cloned();
        if let Some(slot) = slot {
            Self::retire(&mut *slot.lock().await, request.generation.as_deref()).await?;
        }
        Ok(json!({"success": true}))
    }

    async fn pin(&self, request: ExactBinding) -> bool {
        let slot = self.instances.lock().unwrap().get(&request.runtime_id).cloned();
        let Some(slot) = slot else { return false; };
        let current = slot.lock().await;
        current.as_ref().is_some_and(|running| running.live() &&
            running.generation == request.generation &&
            self.proxy.pin_managed(&request.generation))
    }

    async fn policy_protected(&self, request: &ExactBinding) -> bool {
        let slot = self.instances.lock().unwrap().get(&request.runtime_id).cloned();
        let Some(slot) = slot else { return true; };
        let current = slot.lock().await;
        current.as_ref().is_none_or(|running| !running.live() ||
            running.generation != request.generation ||
            self.proxy.policy_protected(&request.generation))
    }

    async fn stop_idle(&self, request: ExactBinding) -> io::Result<Value> {
        let slot = self.instances.lock().unwrap().get(&request.runtime_id).cloned();
        if let Some(slot) = slot {
            let mut current = slot.lock().await;
            if current.as_ref().is_some_and(|running| running.live() &&
                running.generation == request.generation)
            {
                if self.proxy.close_unused_generation(&request.generation) {
                    Self::retire(&mut current, Some(&request.generation)).await?;
                    return Ok(json!({"success": true, "stopped": true}));
                }
                return Ok(json!({"success": true, "stopped": false,
                    "protected": self.proxy.policy_protected(&request.generation)}));
            }
        }
        Ok(json!({"success": true, "stopped": false, "protected": true}))
    }

    pub(crate) fn active_count(&self) -> usize {
        let slots: Vec<_> = self.instances.lock().unwrap_or_else(|e| e.into_inner()).values().cloned().collect();
        slots
            .into_iter()
            .filter(|slot| {
                slot.try_lock()
                    .ok()
                    .is_some_and(|current| current.as_ref().is_some_and(|running| running.live()))
            })
            .count()
    }

    pub(crate) fn residency_keys(&self)->Vec<crate::session_runtime::residency::Key>{
        let slots=self.instances.lock().unwrap().iter().map(|(id,slot)|(id.clone(),slot.clone())).collect::<Vec<_>>();
        slots.into_iter().filter_map(|(runtime,slot)|{let current=slot.try_lock().ok()?;let running=current.as_ref().filter(|r|r.live())?;if self.proxy.policy_protected(&running.generation){return None}Some(crate::session_runtime::residency::Key{provider:crate::session_runtime::types::ProviderId::Opencode,runtime,generation:running.generation.clone()})}).collect()
    }
    pub(crate) async fn reap_resident(
        &self,
        runtime: &str,
        generation: &str,
        profile: Option<&str>,
        store: Option<&crate::session_runtime::store::SessionStore>,
    ) -> bool {
        if store.is_some_and(|s| s.runtime_has_active_work(crate::session_runtime::types::ProviderId::Opencode, runtime)) {
            return false;
        }
        let Some(slot) = self.instances.lock().unwrap().get(runtime).cloned() else {
            return false;
        };
        let Ok(mut current) = slot.try_lock() else {
            return false;
        };
        let matches = current.as_ref().is_some_and(|running| running.live() && running.generation == generation && profile.is_none_or(|p| running.profile.as_deref()==Some(p)));
        if !matches {
            return false;
        }
        if !self.proxy.close_idle_generation(generation, Duration::ZERO) {
            return false;
        }
        Self::retire(&mut current, Some(generation)).await.is_ok()
    }

    pub(crate) async fn reap_idle(
        &self,
        idle_after: Duration,
        store: Option<&crate::session_runtime::store::SessionStore>,
    ) -> usize {
        let slots: Vec<(String, _)> = self.instances.lock().unwrap().iter().map(|(id, slot)| (id.clone(), slot.clone())).collect();
        let mut stopped = 0usize;
        for (runtime_id, slot) in slots {
            if store.is_some_and(|s| s.runtime_has_active_work(crate::session_runtime::types::ProviderId::Opencode, &runtime_id)) {
                continue;
            }
            let Ok(mut current) = slot.try_lock() else {
                continue;
            };
            let generation = match current.as_ref() {
                Some(running) if running.live() => running.generation.clone(),
                _ => continue,
            };
            if self.proxy.close_idle_generation(&generation, idle_after) {
                if Self::retire(&mut current, Some(&generation)).await.is_ok() {
                    stopped += 1;
                }
            }
        }
        stopped
    }

    pub(crate) async fn stop_all(&self) -> io::Result<()> {
        let slots: Vec<_> = self.instances.lock().unwrap().values().cloned().collect();
        futures_util::future::join_all(slots.into_iter().map(|slot| async move {
            Self::retire(&mut *slot.lock().await, None).await
        })).await.into_iter().collect::<io::Result<Vec<_>>>().map(|_| ())
    }

    /// Inventory is the owner table, not a health probe of published endpoints.
    pub(crate) fn snapshot(&self) -> Value {
        let slots: Vec<_> = self.instances.lock().unwrap().iter()
            .map(|(id, slot)| (id.clone(), slot.clone())).collect();
        let instances: Vec<_> = slots.into_iter().filter_map(|(id, slot)| {
            let Ok(current) = slot.try_lock() else {
                return Some(json!({"runtimeId": id, "phase": "unknown", "running": false}));
            };
            current.as_ref().map(|running| {
                let phase = match running.done.borrow().as_ref() {
                    Some(Ok(())) => "reaped",
                    Some(Err(_)) => "failed",
                    None if running.done.has_changed().is_err() => "failed",
                    None if *running.stop.borrow() => "stopping",
                    None => "live",
                };
                json!({"runtimeId": id, "generation": running.generation,
                    "phase": phase, "running": phase == "live", "version": running.version, "profile": running.profile})
            })
        }).collect();
        json!({"success": true, "instances": instances})
    }

    pub(crate) fn routes<S: Clone + Send + Sync + 'static>(self) -> Router<S> {
        Router::new()
            .route("/api/local/opencode/bind", post(bind))
            .route("/api/local/opencode/binding", post(binding))
            .route("/api/local/opencode/inventory", get(inventory))
            .route("/api/local/opencode/stop", post(stop))
            .route("/api/local/opencode/pin", post(pin))
            .route("/api/local/opencode/policy-protection", post(policy_protection))
            .route("/api/local/opencode/stop-idle", post(stop_idle))
            .route("/api/local/opencode/stop-all", post(stop_all))
            .layer(axum::extract::DefaultBodyLimit::max(256 * 1024))
            .with_state(self)
    }
}

fn result(response: io::Result<Value>) -> impl IntoResponse {
    match response {
        Ok(value) => (StatusCode::OK, Json(value)),
        Err(error) => (StatusCode::SERVICE_UNAVAILABLE, Json(json!({"success": false, "error": error.to_string()}))),
    }
}

async fn bind(State(host): State<Host>, Json(plan): Json<Bind>) -> impl IntoResponse {
    result(tokio::spawn(async move {
        let id = plan.execution_id.clone();
        let outcome = host.bind(plan).await;
        if outcome.is_err() {
            seal_failed_unstarted(&host.core, &id).await;
        }
        outcome
    }).await.map_err(io::Error::other).and_then(|value| value))
}

// This owner-scoped response is not part of the public service inventory.
async fn inventory(State(host): State<Host>) -> Json<Value> {
    Json(host.snapshot())
}

async fn binding(State(host): State<Host>, Json(request): Json<BindingRequest>) -> Json<Value> {
    Json(host.binding(&request.runtime_id).await)
}

async fn pin(State(host): State<Host>, Json(request): Json<ExactBinding>) -> Json<Value> {
    Json(json!({"success": true, "pinned": host.pin(request).await}))
}

async fn policy_protection(State(host): State<Host>, Json(request): Json<ExactBinding>) -> Json<Value> {
    Json(json!({"success": true, "protected": host.policy_protected(&request).await}))
}

async fn stop_idle(State(host): State<Host>, Json(request): Json<ExactBinding>) -> impl IntoResponse {
    result(tokio::spawn(async move { host.stop_idle(request).await }).await.map_err(io::Error::other).and_then(|value| value))
}

async fn stop_all(State(host): State<Host>) -> impl IntoResponse {
    result(tokio::spawn(async move {
        host.stop_all().await?;
        Ok(json!({"success": true}))
    }).await.map_err(io::Error::other).and_then(|value| value))
}

async fn stop(State(host): State<Host>, Json(request): Json<Stop>) -> impl IntoResponse {
    result(tokio::spawn(async move { host.stop(request).await }).await.map_err(io::Error::other).and_then(|value| value))
}

#[cfg(test)]
#[test]
fn startup_diagnostics_keep_bounded_safe_tail() {
    let mut tail = Vec::new();
    append_startup_tail(&mut tail, &vec![b'x'; STARTUP_LOG_LIMIT + 8]);
    assert_eq!(tail.len(), STARTUP_LOG_LIMIT);
    let output = b"missing shared library\nAuthorization: test-token\npassword=private\n";
    let error = startup_error(io::Error::other("startup failed"), output, "private").to_string();
    assert!(error.contains("missing shared library"));
    assert!(!error.contains("test-token"));
    assert!(!error.contains("private"));
}

#[cfg(test)]
mod lifecycle_tests {
    use super::*;

    fn test_host(root: &std::path::Path) -> Host {
        let (_, shutdown) = watch::channel(false);
        Host::new(root.join("runtime-core"), ConfigState::local(root.to_owned()),
            OpenCodeProxy::managed().unwrap(), shutdown)
    }

    fn insert_running(host: &Host, runtime: &str, generation: &str)
        -> (watch::Receiver<bool>, watch::Sender<Option<Result<(), String>>>) {
        let (stop, stopping) = watch::channel(false);
        let (done, completion) = watch::channel(None);
        let running = Running { generation: generation.into(), profile: Some("work".into()), execution_id: "original-record".into(),
            executable: "/bin/opencode".into(), port: 12345, password: "test".into(),
            version: "test".into(), stop, done: completion };
        host.instances.lock().unwrap().insert(runtime.into(), Arc::new(AsyncMutex::new(Some(running))));
        (stopping, done)
    }

    #[tokio::test]
    async fn existing_binding_reports_its_actual_profile() {
        let temp = tempfile::tempdir().unwrap();
        let host = test_host(temp.path());
        let (_stop, _done) = insert_running(&host, "app:linux:ubuntu", "account-owner");
        let binding = host.binding("app:linux:ubuntu").await;
        assert_eq!(binding["profile"], "work");
        assert_eq!(binding["generation"], "account-owner");
    }

    #[tokio::test]
    async fn idle_stop_only_retires_an_unused_exact_generation() {
        let temp = tempfile::tempdir().unwrap();
        let host = test_host(temp.path());
        let (mut idle_stop, idle_done) = insert_running(&host, "app:termux", "idle");
        let (used_stop, _used_done) = insert_running(&host, "app:linux:ubuntu", "used");
        host.proxy.publish(12345, "test", "idle").unwrap();
        host.proxy.publish(12346, "test", "used").unwrap();
        let choose = |runtime: &str, generation: &str| ExactBinding {
            runtime_id: runtime.to_owned(), generation: generation.to_owned(),
        };
        assert_eq!(host.stop_idle(choose("app:termux", "old")).await.unwrap()["stopped"], false);
        assert!(host.pin(choose("app:linux:ubuntu", "used")).await);
        assert_eq!(host.stop_idle(choose("app:linux:ubuntu", "used")).await.unwrap()["stopped"], false);
        assert!(!*used_stop.borrow());
        let owner = host.clone();
        let task = tokio::spawn(async move { owner.stop_idle(choose("app:termux", "idle")).await });
        tokio::time::timeout(Duration::from_secs(5), idle_stop.wait_for(|stopping| *stopping))
            .await.unwrap().unwrap();
        assert!(!host.proxy.pin_managed("idle"));
        idle_done.send_replace(Some(Ok(())));
        assert_eq!(task.await.unwrap().unwrap()["stopped"], true);
        assert!(!*used_stop.borrow());
    }

    #[tokio::test]
    async fn ordinary_bind_does_not_retire_a_live_instance() {
        let temp = tempfile::tempdir().unwrap();
        let host = test_host(temp.path());
        let current = "00000000-0000-0000-0000-000000000001";
        let replacement = "00000000-0000-0000-0000-000000000002";
        let (stop, _done) = insert_running(&host, "app:termux", current);
        let request = |generation: &str| Bind {
            runtime_id: "app:termux".into(),
            execution_id: if generation == current { "original-record" } else { "unused" }.into(),
            executable: "/bin/opencode".into(), restart: false, argv: Vec::new(),
            cwd: temp.path().to_owned(), env: BTreeMap::new(),
            config_directory: PathBuf::from("/tmp/opencode"),
        };
        assert_eq!(host.bind(request(current)).await.unwrap()["version"], "test");
        // The replacement has no valid admission record. Reuse must fail
        // without stopping the live process when that record cannot be sealed.
        assert!(host.bind(request(replacement)).await.is_err());
        assert!(!*stop.borrow());
        let slot = host.instances.lock().unwrap()["app:termux"].clone();
        assert_eq!(slot.lock().await.as_ref().unwrap().generation, current);
    }

    #[test]
    fn materializes_native_endpoint_for_termux_and_guest_arguments() {
        let mut plan = Bind {
            runtime_id: "app:termux".into(), execution_id: String::new(),
            executable: "/bin/opencode".into(), restart: false,
            argv: vec!["--port".into(), PORT_ARGUMENT.into(), format!("OPENCODE_PASSWORD={PASSWORD_ARGUMENT}")],
            cwd: PathBuf::from("/"), env: BTreeMap::from([("OPENCODE_SERVER_PASSWORD".into(), PASSWORD_ARGUMENT.into())]),
            config_directory: PathBuf::from("/tmp/opencode"),
        };
        let (reservation, port, password) = plan.prepare_endpoint().unwrap();
        assert_eq!(reservation.local_addr().unwrap().port(), port);
        assert_eq!(password.len(), 64);
        assert_eq!(plan.argv[1], port.to_string());
        assert_eq!(plan.argv[2], format!("OPENCODE_PASSWORD={}", password));
        assert_eq!(plan.env["OPENCODE_SERVER_PASSWORD"], password);
    }

    #[tokio::test]
    async fn inventory_reads_owner_state_without_probing_or_waiting_for_operations() {
        let temp = tempfile::tempdir().unwrap();
        let host = test_host(temp.path());
        let (_stop, done) = insert_running(&host, "app:termux", "original");
        let (other_stop, _other_done) = insert_running(&host, "app:linux:ubuntu", "other");
        let rows = host.snapshot()["instances"].as_array().unwrap().clone();
        assert!(rows.iter().all(|row| row["phase"] == "live" && row["running"] == true));
        done.send_replace(Some(Err("cleanup failed".into())));
        let slot = host.instances.lock().unwrap()["app:linux:ubuntu"].clone();
        let operation = slot.lock().await;
        let rows = host.snapshot()["instances"].as_array().unwrap().clone();
        assert!(rows.iter().any(|row| row["runtimeId"] == "app:termux" && row["phase"] == "failed"));
        assert!(rows.iter().any(|row| row["runtimeId"] == "app:linux:ubuntu" && row["phase"] == "unknown"));
        assert!(!*other_stop.borrow());
        assert!(rows.iter().all(|row| row.get("password").is_none()));
        drop(operation);
    }

    #[tokio::test]
    async fn read_binding_recovers_only_the_original_live_runtime() {
        let temp = tempfile::tempdir().unwrap();
        let host = test_host(temp.path());
        let (stop, done) = insert_running(&host, "app:termux", "original");
        let (_other_stop, _other_done) = insert_running(&host, "app:linux:ubuntu", "other");
        let recovered = host.binding("app:termux").await;
        assert_eq!(recovered["generation"], "original");
        assert_eq!(recovered["execution_id"], "original-record");
        assert_eq!(recovered["port"], 12345);
        assert_eq!(recovered["executable"], "/bin/opencode");
        assert_eq!(host.binding("app:linux:ubuntu").await["generation"], "other");
        assert_eq!(host.binding("missing").await["bound"], false);
        assert!(!*stop.borrow());
        done.send_replace(Some(Ok(())));
        assert_eq!(host.binding("app:termux").await["bound"], false);
    }

    #[tokio::test]
    async fn runtime_stop_without_projection_only_retires_the_requested_environment() {
        let temp = tempfile::tempdir().unwrap();
        let host = test_host(temp.path());
        let (mut stop, done) = insert_running(&host, "app:termux", "original");
        let (other_stop, _other_done) = insert_running(&host, "app:linux:ubuntu", "other");
        let owner = host.clone();
        let operation = tokio::spawn(async move {
            owner.stop(Stop { runtime_id: "app:termux".into(), generation: None }).await
        });
        tokio::time::timeout(Duration::from_secs(5), stop.wait_for(|stopping| *stopping))
            .await.unwrap().unwrap();
        assert!(!*other_stop.borrow());
        done.send_replace(Some(Ok(())));
        operation.await.unwrap().unwrap();
        assert_eq!(host.binding("app:termux").await["bound"], false);
        assert_eq!(host.binding("app:linux:ubuntu").await["generation"], "other");
    }

    #[tokio::test]
    async fn stale_stop_does_not_stop_replacement_or_another_environment() {
        let temp = tempfile::tempdir().unwrap();
        let host = test_host(temp.path());
        let (mut current_stop, current_done) = insert_running(&host, "app:termux", "new");
        let (other_stop, _other_done) = insert_running(&host, "app:linux:ubuntu", "other");
        host.stop(Stop { runtime_id: "app:termux".into(), generation: Some("old".into()) }).await.unwrap();
        assert!(!*current_stop.borrow());
        assert!(!*other_stop.borrow());

        let stop_host = host.clone();
        let stop_task = tokio::spawn(async move {
            stop_host.stop(Stop { runtime_id: "app:termux".into(), generation: Some("new".into()) }).await
        });
        tokio::time::timeout(Duration::from_secs(5), current_stop.wait_for(|stopping| *stopping))
            .await.unwrap().unwrap();
        assert!(!stop_task.is_finished());
        assert!(!*other_stop.borrow());
        current_done.send_replace(Some(Ok(())));
        assert_eq!(tokio::time::timeout(Duration::from_secs(5), stop_task)
            .await.unwrap().unwrap().unwrap()["success"], true);

        let (current, other) = {
            let slots = host.instances.lock().unwrap();
            (slots["app:termux"].clone(), slots["app:linux:ubuntu"].clone())
        };
        assert!(current.lock().await.is_none());
        assert_eq!(other.lock().await.as_ref().unwrap().generation, "other");
    }

    #[tokio::test]
    async fn shutdown_waits_for_other_environment_after_cleanup_failure() {
        let temp = tempfile::tempdir().unwrap();
        let host = test_host(temp.path());
        let (mut failed_stop, failed_done) = insert_running(&host, "app:termux", "failed");
        let (mut other_stop, other_done) = insert_running(&host, "app:linux:ubuntu", "other");
        failed_done.send_replace(Some(Err("cleanup not confirmed".into())));

        let failed_slot = host.instances.lock().unwrap()["app:termux"].clone();
        let other_slot = host.instances.lock().unwrap()["app:linux:ubuntu"].clone();
        let shutdown = tokio::spawn(async move { host.stop_all().await });
        tokio::time::timeout(Duration::from_secs(5), async {
            failed_stop.wait_for(|stopping| *stopping).await.unwrap();
            other_stop.wait_for(|stopping| *stopping).await.unwrap();
        }).await.unwrap();
        assert!(!shutdown.is_finished(), "one failure must not skip another owner");
        other_done.send_replace(Some(Ok(())));
        let error = tokio::time::timeout(Duration::from_secs(5), shutdown)
            .await.unwrap().unwrap().unwrap_err();
        assert_eq!(error.to_string(), "cleanup not confirmed");
        assert!(failed_slot.lock().await.is_some());
        assert!(other_slot.lock().await.is_none());
    }

    #[test]
    fn supervisor_exit_is_the_cleanup_result() {
        use std::os::unix::process::ExitStatusExt;
        assert!(finish_process(Ok(std::process::ExitStatus::from_raw(125 << 8))).is_err());
        assert!(finish_process(Ok(std::process::ExitStatus::from_raw(127 << 8))).is_ok());
    }

    #[tokio::test]
    async fn failed_cleanup_is_not_reported_as_success_or_forgotten() {
        let temp = tempfile::tempdir().unwrap();
        let host = test_host(temp.path());
        let (_stop, done) = insert_running(&host, "app:termux", "current");
        done.send_replace(Some(Err("cleanup not confirmed".into())));
        let error = tokio::time::timeout(Duration::from_secs(5),
            host.stop(Stop { runtime_id: "app:termux".into(), generation: Some("current".into()) }))
            .await.unwrap().unwrap_err();
        assert_eq!(error.to_string(), "cleanup not confirmed");
        let slot = host.instances.lock().unwrap()["app:termux"].clone();
        assert_eq!(slot.lock().await.as_ref().unwrap().generation, "current");
    }

    #[tokio::test]
    async fn lost_cleanup_supervisor_is_not_reported_as_success() {
        let temp = tempfile::tempdir().unwrap();
        let host = test_host(temp.path());
        let (_stop, done) = insert_running(&host, "app:termux", "current");
        drop(done);
        let error = tokio::time::timeout(Duration::from_secs(5),
            host.stop(Stop { runtime_id: "app:termux".into(), generation: Some("current".into()) }))
            .await.unwrap().unwrap_err();
        assert_eq!(error.to_string(), "OpenCode cleanup task ended");
    }
}
