//! Own the Android OpenCode serve process through Runtime Core.
use crate::{
    opencode_config::ConfigState,
    opencode_proxy::OpenCodeProxy,
    runtime_stdio::{fresh_execution_record, launch_runtime_admitted, seal_failed_unstarted, terminate},
    wait_for_shutdown,
};
use axum::{extract::State, http::StatusCode, response::IntoResponse, routing::{get, post}, Json, Router};
use serde::Deserialize;
use serde_json::{json, Value};
use std::{collections::BTreeMap, io::{self, Read}, net::{Ipv4Addr, TcpListener}, path::PathBuf, sync::{Arc, Mutex}, time::Duration};
use tokio::sync::{Mutex as AsyncMutex, watch};

type Slot = Arc<AsyncMutex<Option<Running>>>;

#[derive(Clone)]
pub(crate) struct Host {
    core: PathBuf,
    config: ConfigState,
    proxy: OpenCodeProxy,
    shutdown: watch::Receiver<bool>,
    instances: Arc<Mutex<BTreeMap<String, Slot>>>,
}

struct Running {
    generation: String,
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
            "execution_id": self.execution_id, "executable": self.executable,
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
fn finish_process(status: io::Result<std::process::ExitStatus>,
    release: impl FnOnce() -> io::Result<()>) -> io::Result<()> {
    if status?.code().is_none_or(|code| code == 125) {
        return Err(io::Error::other("OpenCode process cleanup not confirmed"));
    }
    release()
}

#[derive(Deserialize)]
struct Bind {
    runtime_id: String,
    #[serde(default)]
    generation: String,
    execution_id: String,
    executable: String,
    #[serde(default)]
    restart: bool,
    argv: Vec<String>,
    cwd: PathBuf,
    env: BTreeMap<String, String>,
    #[serde(default)]
    port: u16,
    #[serde(default)]
    password: String,
    termux_home_identity: Option<String>,
}

const PORT_ARGUMENT: &str = "__AGCLIO_OPENCODE_PORT__";
const PASSWORD_ARGUMENT: &str = "__AGCLIO_OPENCODE_PASSWORD__";

impl Bind {
    /// Materialize the endpoint only after the owner has decided to start a
    /// new process. The Android executor plan may contain guest env arguments.
    fn prepare_endpoint(&mut self) -> io::Result<Option<TcpListener>> {
        if self.port != 0 { return Ok(None); }
        let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0))?;
        self.port = listener.local_addr()?.port();
        let mut secret = [0u8; 32];
        std::fs::File::open("/dev/urandom")?.read_exact(&mut secret)?;
        self.password = hex::encode(secret);
        let port = self.port.to_string();
        for value in self.argv.iter_mut().chain(self.env.values_mut()) {
            if value.contains(PORT_ARGUMENT) || value.contains(PASSWORD_ARGUMENT) {
                *value = value.replace(PORT_ARGUMENT, &port)
                    .replace(PASSWORD_ARGUMENT, &self.password);
            }
        }
        Ok(Some(listener))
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

impl Host {
    pub(crate) fn new(core: PathBuf, config: ConfigState, proxy: OpenCodeProxy,
        shutdown: watch::Receiver<bool>) -> Self {
        Self { core, config, proxy, shutdown, instances: Arc::default() }
    }

    async fn bind(&self, mut plan: Bind) -> io::Result<Value> {
        if !plan.generation.is_empty() && (plan.generation.len() != 36
            || !plan.generation.bytes().all(|b| b.is_ascii_hexdigit() || b == b'-')) {
            return Err(io::Error::other("Invalid OpenCode binding"));
        }
        let slot = self.instances.lock().unwrap().entry(plan.runtime_id.clone()).or_default().clone();
        let mut current = slot.lock().await;
        if *self.shutdown.borrow() {
            return Err(io::Error::other("Bridge is stopping"));
        }
        if let Some(running) = current.as_mut() {
            if running.live() {
                if running.execution_id == plan.execution_id {
                    return Ok(running.binding());
                }
                if !plan.restart {
                    return Err(io::Error::new(io::ErrorKind::AlreadyExists,
                        "OpenCode instance already exists; reconnect or explicitly restart"));
                }
            }
            running.stop().await?;
            *current = None;
        }
        let record = fresh_execution_record(&plan.execution_id)?;
        if plan.generation.is_empty() {
            let id = &plan.execution_id;
            plan.generation = format!("{}-{}-{}-{}-{}", &id[..8], &id[8..12],
                &id[12..16], &id[16..20], &id[20..]);
        }
        let mut endpoint_reservation = plan.prepare_endpoint()?;
        self.config.prepare(&plan.runtime_id, plan.termux_home_identity.as_deref())?;
        let frame = serde_json::to_vec(&json!({"argv": plan.argv, "env": plan.env, "owned_tree": true}))?;
        let configure = |acquire| match &plan.termux_home_identity {
            Some(identity) => self.config.termux_owner(identity, &plan.execution_id, acquire),
            None => Ok(()),
        };
        let launched = launch_runtime_admitted(&self.core, &plan.cwd, &frame, Some(&record), || {
            configure(true)?;
            // Release the selected port only when Runtime Core is about to
            // deliver the native launch frame.
            drop(endpoint_reservation.take());
            Ok(())
        }).await;
        let (mut child, input, mut stdout, mut stderr) = match launched {
            Ok(launched) => launched,
            Err(error) => {
                let _ = configure(false);
                return Err(error);
            }
        };
        let stdout = tokio::spawn(async move { let _ = tokio::io::copy(&mut stdout, &mut tokio::io::sink()).await; });
        let stderr = tokio::spawn(async move { let _ = tokio::io::copy(&mut stderr, &mut tokio::io::sink()).await; });
        let ready = tokio::select! {
            status = child.wait() => status.and_then(|status|
                Err(io::Error::other(format!("OpenCode exited during startup: {status}")))),
            _ = wait_for_shutdown(self.shutdown.clone()) => Err(io::Error::other("Bridge is stopping")),
            result = tokio::time::timeout(Duration::from_secs(45), async {
                loop {
                    if let Some(version) = self.proxy.startup_version(plan.port, &plan.password).await {
                        return version;
                    }
                    tokio::time::sleep(Duration::from_millis(300)).await;
                }
            }) => result.map_err(|_| io::Error::other("OpenCode native readiness timed out")),
        };
        let publication = ready.and_then(|version| self.proxy.publish(plan.port, &plan.password, &plan.generation, &version)
            .map(|path| (version, path)));
        let (version, endpoint) = match publication {
            Ok(publication) => publication,
            Err(error) => {
                drop(input);
                let status = terminate(&mut child).await;
                stdout.abort();
                stderr.abort();
                if let Err(cleanup) = finish_process(status, || configure(false)) {
                    // Preserve the same failed native instance state used when
                    // an already-ready process cannot be reaped.
                    let (stop, _) = watch::channel(true);
                    let (_, done) = watch::channel(Some(Err(cleanup.to_string())));
                    *current = Some(Running {
                        generation: plan.generation, execution_id: plan.execution_id,
                        executable: plan.executable, port: plan.port, password: plan.password,
                        version: String::new(), stop, done,
                    });
                    return Err(io::Error::other(format!("{error}; cleanup: {cleanup}")));
                }
                return Err(error);
            }
        };
        let (stop, stopping) = watch::channel(false);
        let (done, completion) = watch::channel(None);
        let config = self.config.clone();
        let proxy = self.proxy.clone();
        let generation = plan.generation.clone();
        let execution_id = plan.execution_id.clone();
        let shutdown = self.shutdown.clone();
        tokio::spawn(async move {
            let status = tokio::select! {
                status = child.wait() => status,
                _ = wait_for_shutdown(stopping) => terminate(&mut child).await,
                _ = wait_for_shutdown(shutdown) => terminate(&mut child).await,
            };
            drop(input);
            proxy.unpublish(&generation, &endpoint);
            stdout.abort();
            stderr.abort();
            let cleanup = finish_process(status, || {
                if let Some(identity) = plan.termux_home_identity {
                    config.termux_owner(&identity, &plan.execution_id, false)?;
                }
                Ok(())
            });
            done.send_replace(Some(cleanup.map_err(|error| error.to_string())));
        });
        let running = Running { generation: plan.generation, execution_id,
            executable: plan.executable, port: plan.port, password: plan.password,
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

    async fn stop(&self, request: Stop) -> io::Result<Value> {
        let slot = self.instances.lock().unwrap().get(&request.runtime_id).cloned();
        if let Some(slot) = slot {
            let mut current = slot.lock().await;
            if let Some(running) = current.as_mut().filter(|running| request.generation.as_ref().is_none_or(|generation| &running.generation == generation)) {
                running.stop().await?;
                *current = None;
            }
        }
        Ok(json!({"success": true}))
    }

    pub(crate) async fn stop_all(&self) -> io::Result<()> {
        let slots: Vec<_> = self.instances.lock().unwrap().values().cloned().collect();
        futures_util::future::join_all(slots.into_iter().map(|slot| async move {
            let mut current = slot.lock().await;
            if let Some(running) = current.as_mut() {
                running.stop().await?;
                *current = None;
            }
            Ok(())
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
                    "phase": phase, "running": phase == "live", "version": running.version})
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
            .route("/api/local/opencode/stop-all", post(stop_all))
            .layer(axum::extract::DefaultBodyLimit::max(256 * 1024))
            .with_state(self)
    }
}

fn result(response: io::Result<Value>) -> impl IntoResponse {
    match response {
        Ok(value) => (StatusCode::OK, Json(value)),
        Err(error) if error.kind() == io::ErrorKind::AlreadyExists =>
            (StatusCode::CONFLICT, Json(json!({"success": false, "error": error.to_string()}))),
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
mod lifecycle_tests {
    use super::*;

    fn test_host(root: &std::path::Path) -> Host {
        let (_, shutdown) = watch::channel(false);
        Host::new(root.join("runtime-core"), ConfigState::local(root.to_owned()),
            OpenCodeProxy::published(root.join("endpoint.json")).unwrap(), shutdown)
    }

    fn insert_running(host: &Host, runtime: &str, generation: &str)
        -> (watch::Receiver<bool>, watch::Sender<Option<Result<(), String>>>) {
        let (stop, stopping) = watch::channel(false);
        let (done, completion) = watch::channel(None);
        let running = Running { generation: generation.into(), execution_id: "original-record".into(),
            executable: "/bin/opencode".into(), port: 12345, password: "test".into(),
            version: "test".into(), stop, done: completion };
        host.instances.lock().unwrap().insert(runtime.into(), Arc::new(AsyncMutex::new(Some(running))));
        (stopping, done)
    }

    #[tokio::test]
    async fn ordinary_bind_does_not_retire_a_live_instance() {
        let temp = tempfile::tempdir().unwrap();
        let host = test_host(temp.path());
        let current = "00000000-0000-0000-0000-000000000001";
        let replacement = "00000000-0000-0000-0000-000000000002";
        let (stop, _done) = insert_running(&host, "app:termux", current);
        let request = |generation: &str| Bind {
            runtime_id: "app:termux".into(), generation: generation.into(),
            execution_id: if generation == current { "original-record" } else { "unused" }.into(),
            executable: "/bin/opencode".into(), restart: false, argv: Vec::new(),
            cwd: temp.path().to_owned(), env: BTreeMap::new(),
            port: 12345, password: "test".into(), termux_home_identity: None,
        };
        assert_eq!(host.bind(request(current)).await.unwrap()["version"], "test");
        assert_eq!(host.bind(request(replacement)).await.unwrap_err().kind(), io::ErrorKind::AlreadyExists);
        assert!(!*stop.borrow());
        let slot = host.instances.lock().unwrap()["app:termux"].clone();
        assert_eq!(slot.lock().await.as_ref().unwrap().generation, current);
    }

    #[test]
    fn materializes_native_endpoint_for_termux_and_guest_arguments() {
        let mut plan = Bind {
            runtime_id: "app:termux".into(), generation: String::new(), execution_id: String::new(),
            executable: "/bin/opencode".into(), restart: false,
            argv: vec!["--port".into(), PORT_ARGUMENT.into(), format!("OPENCODE_PASSWORD={PASSWORD_ARGUMENT}")],
            cwd: PathBuf::from("/"), env: BTreeMap::from([("OPENCODE_SERVER_PASSWORD".into(), PASSWORD_ARGUMENT.into())]),
            port: 0, password: String::new(), termux_home_identity: None,
        };
        let reservation = plan.prepare_endpoint().unwrap().unwrap();
        assert_eq!(reservation.local_addr().unwrap().port(), plan.port);
        assert_eq!(plan.password.len(), 64);
        assert_eq!(plan.argv[1], plan.port.to_string());
        assert_eq!(plan.argv[2], format!("OPENCODE_PASSWORD={}", plan.password));
        assert_eq!(plan.env["OPENCODE_SERVER_PASSWORD"], plan.password);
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
    fn failed_startup_does_not_release_an_unconfirmed_owner() {
        use std::os::unix::process::ExitStatusExt;
        let mut released = false;
        let error = finish_process(Ok(std::process::ExitStatus::from_raw(125 << 8)), || {
            released = true;
            Ok(())
        }).unwrap_err();
        assert_eq!(error.to_string(), "OpenCode process cleanup not confirmed");
        assert!(!released);
        finish_process(Ok(std::process::ExitStatus::from_raw(127 << 8)), || {
            released = true;
            Ok(())
        }).unwrap();
        assert!(released);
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
