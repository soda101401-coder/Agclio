//! Supervise the official Paseo foreground daemon in its selected environment.
use crate::{
    agy_hub_owner::Identity,
    runtime_stdio::{fresh_execution_record, launch_runtime, seal_failed_unstarted, terminate},
    services::paseo_config,
    wait_for_shutdown,
};
use axum::{extract::State, http::StatusCode, response::IntoResponse, routing::post, Json, Router};
use serde::Deserialize;
use serde_json::{json, Value};
use std::{
    collections::BTreeMap,
    fs::{self, OpenOptions},
    io::{self, Read},
    os::unix::fs::{MetadataExt, OpenOptionsExt},
    path::{Path, PathBuf},
    sync::{Arc, Mutex},
    time::Duration,
};
use tokio::{io::{AsyncRead, AsyncReadExt, AsyncWriteExt}, sync::{Mutex as AsyncMutex, watch}};

type Slot = Arc<AsyncMutex<Option<Daemon>>>;

#[derive(Clone)]
pub(crate) struct Host {
    core: PathBuf,
    shutdown: watch::Receiver<bool>,
    daemons: Arc<Mutex<BTreeMap<String, Slot>>>,
}

struct Daemon {
    execution_id: String,
    home: PathBuf,
    owner: Identity,
    stop: watch::Sender<bool>,
    exit: watch::Receiver<Option<bool>>,
}

impl Daemon {
    fn live(&self) -> bool {
        self.exit.borrow().is_none() && self.exit.has_changed().is_ok() && !*self.stop.borrow()
    }

    async fn stop(&mut self) -> io::Result<()> {
        self.stop.send_replace(true);
        match *self.exit.wait_for(Option::is_some).await.map_err(io::Error::other)? {
            Some(true) => Ok(()),
            _ => Err(io::Error::other("Paseo process cleanup not confirmed")),
        }
    }
}

#[derive(Deserialize)]
struct Launch {
    runtime_id: String,
    execution_id: String,
    argv: Vec<String>,
    cwd: PathBuf,
    env: BTreeMap<String, String>,
    home: PathBuf,
    log: PathBuf,
    default_port: u16,
}

#[derive(Deserialize)]
struct Ownership {
    runtime_id: String,
    home: PathBuf,
    pid: u32,
}

#[derive(Deserialize)]
struct Stop {
    runtime_id: String,
    execution_id: Option<String>,
}

impl Host {
    pub(crate) fn new(core: PathBuf, shutdown: watch::Receiver<bool>) -> Self {
        Self { core, shutdown, daemons: Arc::default() }
    }

    pub(crate) fn routes<S: Clone + Send + Sync + 'static>(self) -> Router<S> {
        Router::new()
            .route("/api/local/paseo/bind", post(bind))
            .route("/api/local/paseo/owns", post(owns))
            .route("/api/local/paseo/stop", post(stop))
            .layer(axum::extract::DefaultBodyLimit::max(256 * 1024))
            .with_state(self)
    }

    fn slot(&self, runtime_id: &str) -> Option<Slot> {
        self.daemons.lock().unwrap().get(runtime_id).cloned()
    }

    pub(crate) async fn endpoint(&self, runtime_id: Option<&str>) -> io::Result<DaemonEndpoint> {
        let (runtime_id, slot) = if let Some(id) = runtime_id {
            self.slot(id).map(|slot| (id.to_owned(), slot))
        } else {
            let daemons = self.daemons.lock().unwrap();
            let mut live = daemons.iter().filter(|(_, slot)| {
                slot.try_lock().is_ok_and(|slot| slot.as_ref().is_some_and(Daemon::live))
            });
            let slot = live.next().map(|(id, slot)| (id.clone(), slot.clone()));
            if live.next().is_some() {
                return Err(io::Error::other("Paseo runtime ID is required"));
            }
            slot
        }.ok_or_else(|| io::Error::other("No owned Paseo daemon is active"))?;
        let (owner, home, execution_id) = {
            let slot = slot.lock().await;
            let daemon = slot.as_ref().filter(|daemon| daemon.live())
                .ok_or_else(|| io::Error::other("Owned Paseo daemon has stopped"))?;
            (daemon.owner, daemon.home.clone(), daemon.execution_id.clone())
        };
        tokio::task::spawn_blocking(move || {
            let before = read_owned_lock(owner, &home)?;
            let listen = before.listen.as_deref().ok_or_else(|| io::Error::other("Paseo daemon is not ready"))?;
            let (host, port) = listen.rsplit_once(':').ok_or_else(|| io::Error::other("Invalid Paseo daemon listener"))?;
            if !matches!(host, "localhost" | "127.0.0.1") {
                return Err(io::Error::other("Paseo daemon listener must be local"));
            }
            let port = port.parse::<u16>().ok().filter(|port| *port != 0)
                .ok_or_else(|| io::Error::other("Invalid Paseo daemon port"))?;
            let mut credential = String::new();
            open_private(&home.join("local-credential"))?.take(256).read_to_string(&mut credential)?;
            let credential = credential.trim();
            if credential.len() != 43 || !credential.bytes().all(|byte| byte.is_ascii_alphanumeric() || matches!(byte, b'-' | b'_')) {
                return Err(io::Error::other("Invalid Paseo local credential"));
            }
            if before != read_owned_lock(owner, &home)? {
                return Err(io::Error::other("Paseo daemon changed during credential lookup"));
            }
            Ok(DaemonEndpoint { runtime_id, execution_id, url: format!("ws://127.0.0.1:{port}/ws"), auth: PaseoAuth::LocalCredential(credential.to_owned()) })
        }).await.map_err(io::Error::other)?
    }

    async fn retire(current: &mut Option<Daemon>, execution_id: Option<&str>) -> io::Result<()> {
        if let Some(daemon) = current.as_mut().filter(|daemon| execution_id.is_none_or(|id| daemon.execution_id == id)) {
            daemon.stop().await?;
            *current = None;
        }
        Ok(())
    }

    async fn bind(&self, launch: Launch) -> io::Result<Value> {
        let slot = self.daemons.lock().unwrap().entry(launch.runtime_id.clone()).or_default().clone();
        let mut current = slot.lock().await;
        if *self.shutdown.borrow() {
            return Err(io::Error::other("Bridge is stopping"));
        }
        if let Some(daemon) = current.as_ref() {
            if daemon.execution_id == launch.execution_id {
                if daemon.live() {
                    return Ok(json!({"success": true}));
                }
                return Err(io::Error::other("Original Paseo execution is no longer active"));
            }
            if daemon.live() {
                return Err(io::Error::other("Paseo is already running in this environment"));
            }
        }
        Self::retire(&mut current, None).await?;
        let record = fresh_execution_record(&launch.execution_id)?;
        paseo_config::prepare_app(&launch.home, launch.default_port)?;
        let home = launch.home.canonicalize()?;
        match fs::remove_file(&launch.log) {
            Err(error) if error.kind() != io::ErrorKind::NotFound => return Err(error),
            _ => (),
        }
        let log = OpenOptions::new().write(true).create_new(true).mode(0o600).open(&launch.log)?;
        let frame = serde_json::to_vec(&json!({"argv": launch.argv, "env": launch.env, "owned_tree": true}))?;
        let (mut child, input, stdout, stderr) = launch_runtime(&self.core, &launch.cwd, &frame, Some(&record)).await?;
        let owner = match child.id().map(Identity::capture).transpose() {
            Ok(Some(owner)) => owner,
            _ => {
                terminate(&mut child).await?;
                return Err(io::Error::other("Paseo supervisor identity not confirmed"));
            }
        };
        let log_task = tokio::spawn(capture_output(log, stdout, stderr));
        let ready = tokio::select! {
            result = child.wait() => result.and_then(|status|
                Err(io::Error::other(format!("Paseo exited during startup: {status}")))),
            _ = wait_for_shutdown(self.shutdown.clone()) => Err(io::Error::other("Bridge is stopping")),
            result = tokio::time::timeout(Duration::from_secs(90), async {
                let mut delay_ms: u64 = 30;
                loop {
                    let check_home = home.clone();
                    let ready = tokio::task::spawn_blocking(move || daemon_ready(owner, &check_home))
                        .await
                        .unwrap_or(false);
                    if ready { break; }
                    tokio::time::sleep(Duration::from_millis(delay_ms)).await;
                    delay_ms = (delay_ms * 2).min(150);
                }
            }) => result.map_err(|_| io::Error::other("Paseo did not publish a matching native daemon lock and local credential")),
        };
        if let Err(error) = ready {
            drop(input);
            let status = terminate(&mut child).await;
            drop(log_task);
            if !status.is_ok_and(cleanup_confirmed) {
                // Keep an unconfirmed native owner visible and prevent another
                // launch from replacing it as if cleanup had succeeded.
                let (stop, _) = watch::channel(true);
                let (_, exit) = watch::channel(Some(false));
                *current = Some(Daemon { execution_id: launch.execution_id, home, owner, stop, exit });
                return Err(io::Error::other(format!("{error}; Paseo process cleanup not confirmed")));
            }
            return Err(io::Error::other(format!("{error}. Startup log: {}", launch.log.display())));
        }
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
            drop(log_task);
            exited.send_replace(Some(status.is_ok_and(cleanup_confirmed)));
        });
        *current = Some(Daemon { execution_id: launch.execution_id, home, owner, stop, exit });
        Ok(json!({"success": true}))
    }

    pub(crate) async fn snapshot(&self) -> Value {
        let slots: Vec<_> = self.daemons.lock().unwrap().iter()
            .map(|(runtime_id, slot)| (runtime_id.clone(), slot.clone())).collect();
        let instances = slots.into_iter().filter_map(|(runtime_id, slot)| {
            // Inventory must not wait for a daemon's startup or retirement.
            // An in-flight operation is not evidence of either readiness or exit.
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

#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) enum PaseoAuth {
    LocalCredential(String),
    Password(String),
    None,
}

pub(crate) struct DaemonEndpoint {
    pub runtime_id: String,
    pub execution_id: String,
    pub url: String,
    pub auth: PaseoAuth,
}

#[derive(Deserialize, PartialEq)]
struct DaemonLock {
    pid: u32,
    listen: Option<String>,
}

pub(crate) fn open_private(path: &Path) -> io::Result<fs::File> {
    let file = OpenOptions::new().read(true).custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK).open(path)?;
    let stat = file.metadata()?;
    if !stat.is_file() || stat.uid() != unsafe { libc::geteuid() } || stat.mode() & 0o077 != 0 {
        return Err(io::Error::other("Paseo credential or lock file is not private"));
    }
    Ok(file)
}

fn read_owned_lock(owner: Identity, home: &Path) -> io::Result<DaemonLock> {
    let lock: DaemonLock = serde_json::from_reader(open_private(&home.join("paseo.pid"))?.take(4096))?;
    if !owner.owns(lock.pid)? {
        return Err(io::Error::other("Paseo daemon ownership changed"));
    }
    Ok(lock)
}

fn daemon_ready(owner: Identity, home: &Path) -> bool {
    read_owned_lock(owner, home).is_ok_and(|lock| lock.listen.is_some_and(|listen| !listen.is_empty()))
        && open_private(&home.join("local-credential")).is_ok()
}

async fn capture_output(log: fs::File, mut stdout: impl AsyncRead + Unpin, mut stderr: impl AsyncRead + Unpin) {
    let mut log = tokio::fs::File::from_std(log);
    let mut out = [0; 4096];
    let mut err = [0; 4096];
    let (mut output, mut errors) = (true, true);
    let mut remaining = 2 * 1024 * 1024;
    while output || errors {
        let data = tokio::select! {
            count = stdout.read(&mut out), if output => match count {
                Ok(count) if count > 0 => &out[..count],
                _ => { output = false; continue; }
            },
            count = stderr.read(&mut err), if errors => match count {
                Ok(count) if count > 0 => &err[..count],
                _ => { errors = false; continue; }
            },
        };
        if remaining > 0 {
            let retained = remaining.min(data.len());
            remaining -= retained;
            if log.write_all(&data[..retained]).await.is_err() { remaining = 0; }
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
        Err(error) => (StatusCode::SERVICE_UNAVAILABLE, Json(json!({"success":false,"error":error.to_string()}))),
    }
}

async fn bind(State(host): State<Host>, Json(launch): Json<Launch>) -> impl IntoResponse {
    response(tokio::spawn(async move {
        let id = launch.execution_id.clone();
        let result = host.bind(launch).await;
        if result.is_err() {
            seal_failed_unstarted(&host.core, &id).await;
        }
        result
    }).await.map_err(io::Error::other).and_then(|result| result))
}

async fn owns(State(host): State<Host>, Json(request): Json<Ownership>) -> impl IntoResponse {
    let mut found = false;
    if let Some(slot) = host.slot(&request.runtime_id) {
        let current = slot.lock().await;
        if let Some(daemon) = current.as_ref() {
            found = daemon.live()
                && request.home.canonicalize().is_ok_and(|home| home == daemon.home)
                && daemon.owner.owns(request.pid).unwrap_or(false);
        }
    }
    Json(json!({"success": true, "owned": found}))
}

async fn stop(State(host): State<Host>, Json(request): Json<Stop>) -> impl IntoResponse {
    response(tokio::spawn(async move {
        if let Some(slot) = host.slot(&request.runtime_id) {
            Host::retire(&mut *slot.lock().await, request.execution_id.as_deref()).await?;
        }
        if let Some(id) = request.execution_id {
            seal_failed_unstarted(&host.core, &id).await;
        }
        Ok(json!({"success": true}))
    }).await.map_err(io::Error::other).and_then(|result| result))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn same_execution_replays_without_restarting_the_native_daemon() {
        let (_shutdown, receiver) = watch::channel(false);
        let host = Host::new(PathBuf::from("runtime-core"), receiver);
        let (stop, stopped) = watch::channel(false);
        let (done, exit) = watch::channel(None);
        let owner = Identity::capture(std::process::id()).unwrap();
        host.daemons.lock().unwrap().insert("app:termux".into(), Arc::new(AsyncMutex::new(Some(Daemon {
            execution_id: "original".into(), home: "/tmp".into(), owner, stop, exit,
        }))));
        let request = |id: &str| Launch {
            runtime_id: "app:termux".into(), execution_id: id.into(), argv: Vec::new(),
            cwd: "/tmp".into(), env: BTreeMap::new(), home: "/tmp".into(),
            log: "/tmp/paseo.log".into(), default_port: 6799,
        };
        assert_eq!(host.bind(request("original")).await.unwrap()["success"], true);
        assert!(host.bind(request("different")).await.is_err());
        assert!(!*stopped.borrow());
        done.send_replace(Some(false));
        assert!(host.bind(request("original")).await.is_err());
        assert_eq!(host.snapshot().await["instances"][0]["phase"], "failed");
        assert!(host.stop_all().await.is_err());
    }

    #[tokio::test]
    async fn inventory_does_not_wait_for_an_in_flight_daemon_operation() {
        let (_shutdown_tx, shutdown) = watch::channel(false);
        let host = Host::new(PathBuf::from("runtime-core"), shutdown);
        let slot: Slot = Arc::default();
        host.daemons.lock().unwrap().insert("app:termux".into(), slot.clone());
        let operation = slot.lock().await;
        let inventory = tokio::time::timeout(Duration::from_secs(1), host.snapshot())
            .await.expect("inventory blocked by daemon operation");
        let rows = inventory["instances"].as_array().unwrap();
        assert_eq!(rows.len(), 1);
        assert_eq!(rows[0]["runtimeId"], "app:termux");
        assert_eq!(rows[0]["running"], false);
        assert_eq!(rows[0]["reaped"], false);
        drop(operation);
        assert!(host.snapshot().await["instances"].as_array().unwrap().is_empty());
    }
}
