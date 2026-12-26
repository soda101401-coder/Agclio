//! Supervise the official Paseo foreground daemon in its selected environment.
use crate::{
    agy_hub_owner::Identity,
    daemon_host::{DaemonHost, DaemonMetadata, LaunchSpec, ReadinessProbe, ReusePolicy, DEFAULT_LOG_MAX_BYTES},
    services::paseo_config,
};
use futures_util::future::BoxFuture;
use axum::{extract::State, http::StatusCode, response::IntoResponse, routing::post, Json, Router};
use serde::Deserialize;
use serde_json::{json, Value};
use std::{
    collections::BTreeMap,
    fs::{self, OpenOptions},
    io::{self, Read},
    os::unix::fs::{MetadataExt, OpenOptionsExt},
    path::{Path, PathBuf},
    time::Duration,
};
use tokio::sync::watch;

#[derive(Clone)]
pub(crate) struct Host {
    inner: DaemonHost<PaseoOwner>,
}

#[derive(Clone)]
struct PaseoOwner {
    home: PathBuf,
    identity: Identity,
}

impl DaemonMetadata for PaseoOwner {}

struct PaseoReadiness {
    home: PathBuf,
    default_port: u16,
}

impl ReadinessProbe for PaseoReadiness {
    type Output = PaseoOwner;
    const READINESS_FROM_OUTPUT: bool = false;

    fn prepare_launch(&mut self) -> io::Result<()> {
        paseo_config::prepare_app(&self.home, self.default_port)?;
        self.home = self.home.canonicalize()?;
        Ok(())
    }

    fn on_output_line(&self, _: &str) {}
    fn on_output_closed(&self) {}

    fn wait_ready(&self, supervisor_pid: Option<u32>) -> BoxFuture<'_, io::Result<PaseoOwner>> {
        Box::pin(async move {
            let identity = supervisor_pid.and_then(|pid| Identity::capture(pid).ok())
                .ok_or_else(|| io::Error::other("Paseo supervisor identity not confirmed"))?;
            let mut delay_ms: u64 = 30;
            loop {
                let home = self.home.clone();
                let ready = tokio::task::spawn_blocking(move || daemon_ready(identity, &home))
                    .await.unwrap_or(false);
                if ready {
                    return Ok(PaseoOwner { home: self.home.clone(), identity });
                }
                tokio::time::sleep(Duration::from_millis(delay_ms)).await;
                delay_ms = (delay_ms * 2).min(150);
            }
        })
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
        Self { inner: DaemonHost::new(core, shutdown) }
    }

    pub(crate) fn routes<S: Clone + Send + Sync + 'static>(self) -> Router<S> {
        Router::new()
            .route("/api/local/paseo/bind", post(bind))
            .route("/api/local/paseo/owns", post(owns))
            .route("/api/local/paseo/stop", post(stop))
            .layer(axum::extract::DefaultBodyLimit::max(256 * 1024))
            .with_state(self)
    }

    pub(crate) async fn endpoint(&self, runtime_id: Option<&str>) -> io::Result<DaemonEndpoint> {
        let runtime_id = match runtime_id {
            Some(id) => id.to_owned(),
            None => self.inner.unique_running_runtime_id()
                .map_err(|_| io::Error::other("Paseo runtime ID is required"))?
                .ok_or_else(|| io::Error::other("No owned Paseo daemon is active"))?,
        };
        let bound = self.inner.status(&runtime_id).await
            .ok_or_else(|| io::Error::other("No owned Paseo daemon is active"))?;
        let execution_id = bound.execution_id;
        let PaseoOwner { home, identity: owner } = bound.metadata;
        tokio::task::spawn_blocking(move || {
            let before = read_owned_lock(owner, &home)?;
            let listen = before.listen.as_deref().ok_or_else(|| io::Error::other("Paseo daemon is not ready"))?;
            let (host, port) = listen.rsplit_once(':').ok_or_else(|| io::Error::other("Invalid Paseo daemon listener"))?;
            if !matches!(host, "localhost" | "127.0.0.1") {
                return Err(io::Error::other("Paseo daemon listener must be local"));
            }
            let port = port.parse::<u16>().ok().filter(|port| *port != 0)
                .ok_or_else(|| io::Error::other("Invalid Paseo daemon port"))?;
            let auth = resolve_local_auth(&home)?;
            if before != read_owned_lock(owner, &home)? {
                return Err(io::Error::other("Paseo daemon changed during credential lookup"));
            }
            Ok(DaemonEndpoint { runtime_id, execution_id, url: format!("ws://127.0.0.1:{port}/ws"), auth })
        }).await.map_err(io::Error::other)?
    }

    async fn bind(&self, launch: Launch) -> io::Result<Value> {
        let probe = PaseoReadiness { home: launch.home, default_port: launch.default_port };
        let spec = LaunchSpec {
            runtime_id: launch.runtime_id,
            execution_id: launch.execution_id,
            argv: launch.argv,
            cwd: launch.cwd,
            env: launch.env,
            log: launch.log,
            port: launch.default_port,
            startup_timeout: Duration::from_secs(90),
            log_max_bytes: DEFAULT_LOG_MAX_BYTES,
            unset_env: Vec::new(),
            reuse_policy: ReusePolicy::ReplayExact,
            service_label: "Paseo",
            port_reservation: None,
            private_startup_frame:None,
        };
        self.inner.bind(spec, probe).await?;
        Ok(json!({"success": true}))
    }

    pub(crate) fn occupied_count(&self) -> usize { self.inner.occupied_count() }

    pub(crate) async fn snapshot(&self) -> Value {
        let mut snapshot = self.inner.snapshot().await;
        if let Some(instances) = snapshot["instances"].as_array_mut() {
            for row in instances.iter_mut().filter_map(Value::as_object_mut) {
                row.remove("generation");
                row.remove("port");
            }
        }
        snapshot
    }

    pub(crate) fn residency_keys(&self) -> Vec<crate::session_runtime::residency::Key> {
        self.inner
            .residency_keys()
            .into_iter()
            .map(|(runtime, generation)| crate::session_runtime::residency::Key {
                provider: crate::session_runtime::types::ProviderId::Paseo,
                runtime,
                generation,
            })
            .collect()
    }

    pub(crate) async fn reap_resident(
        &self,
        runtime: &str,
        generation: &str,
        idle_after: Duration,
        store: Option<&crate::session_runtime::store::SessionStore>,
    ) -> bool {
        if store.is_some_and(|s| s.runtime_has_active_work(crate::session_runtime::types::ProviderId::Paseo, runtime)) {
            return false;
        }
        self.inner.retire_resident(runtime, generation, idle_after, |_| true).await
    }

    pub(crate) async fn reap_idle(
        &self,
        idle_after: Duration,
        store: Option<&crate::session_runtime::store::SessionStore>,
    ) -> usize {
        self.inner
            .reap_idle_checked(idle_after, |runtime, _| {
                !store.is_some_and(|s| s.runtime_has_active_work(crate::session_runtime::types::ProviderId::Paseo, runtime))
            })
            .await
    }

    pub(crate) async fn stop_all(&self) -> io::Result<()> {
        self.inner.stop_all().await
    }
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

fn read_config_password(home: &Path) -> io::Result<Option<String>> {
    let file = match open_private(&home.join("config.json")) {
        Ok(file) => file,
        Err(err) if err.kind() == io::ErrorKind::NotFound => return Ok(None),
        Err(err) => return Err(err),
    };
    let mut raw = String::new();
    file.take(64 * 1024).read_to_string(&mut raw)?;
    let parsed: Value = serde_json::from_str(&raw).map_err(|_| io::Error::other("Invalid Paseo config.json"))?;
    Ok(parsed
        .pointer("/daemon/auth/password")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|pw| !pw.is_empty())
        .map(str::to_owned))
}

fn resolve_local_auth(home: &Path) -> io::Result<PaseoAuth> {
    match open_private(&home.join("local-credential")) {
        Ok(file) => {
            let mut credential = String::new();
            file.take(256).read_to_string(&mut credential)?;
            let credential = credential.trim();
            if credential.len() != 43 || !credential.bytes().all(|byte| byte.is_ascii_alphanumeric() || matches!(byte, b'-' | b'_')) {
                return Err(io::Error::other("Invalid Paseo local credential"));
            }
            Ok(PaseoAuth::LocalCredential(credential.to_owned()))
        }
        Err(err) if err.kind() == io::ErrorKind::NotFound => {
            // Paseo v0.22.0+ replaced local-credential with daemon.auth.password in private config.json.
            match read_config_password(home)? {
                Some(password) => Ok(PaseoAuth::Password(password)),
                None => Err(io::Error::other("Missing Paseo local credential or daemon password")),
            }
        }
        Err(err) => Err(err),
    }
}

fn daemon_ready(owner: Identity, home: &Path) -> bool {
    read_owned_lock(owner, home).is_ok_and(|lock| lock.listen.is_some_and(|listen| !listen.is_empty()))
        && resolve_local_auth(home).is_ok()
}

fn response(result: io::Result<Value>) -> impl IntoResponse {
    match result {
        Ok(value) => (StatusCode::OK, Json(value)),
        Err(error) => (StatusCode::SERVICE_UNAVAILABLE, Json(json!({"success":false,"error":error.to_string()}))),
    }
}

async fn bind(State(host): State<Host>, Json(launch): Json<Launch>) -> impl IntoResponse {
    response(tokio::spawn(async move { host.bind(launch).await })
        .await.map_err(io::Error::other).and_then(|result| result))
}

async fn owns(State(host): State<Host>, Json(request): Json<Ownership>) -> impl IntoResponse {
    let found = host.inner.with_running(&request.runtime_id, |bound| {
        request.home.canonicalize().is_ok_and(|home| home == bound.metadata.home)
            && bound.metadata.identity.owns(request.pid).unwrap_or(false)
    }).await.unwrap_or(false);
    Json(json!({"success": true, "owned": found}))
}

async fn stop(State(host): State<Host>, Json(request): Json<Stop>) -> impl IntoResponse {
    response(tokio::spawn(async move {
        host.inner.stop_exact(&request.runtime_id, request.execution_id.as_deref()).await?;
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
        let metadata = PaseoOwner {
            home: "/tmp".into(),
            identity: Identity::capture(std::process::id()).unwrap(),
        };
        let (stopped, done) = host.inner.insert_for_test(
            "app:termux", "original", "paseo-gen", 6799, metadata, "Paseo"
        );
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
    async fn native_readiness_checks_the_owned_child_and_private_credential() {
        let home = std::env::temp_dir().join(format!(
            "agclio-paseo-readiness-{}-{}", std::process::id(),
            std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap().as_nanos()
        ));
        fs::create_dir(&home).unwrap();
        let credential = "A".repeat(43);
        let shell = r#"
            umask 077
            sleep 15 &
            kid=$!
            trap 'kill "$kid" 2>/dev/null; wait "$kid"; exit 0' TERM INT EXIT
            printf '{"pid":%s,"listen":"127.0.0.1:6799"}\n' "$kid" > "$1/paseo.pid"
            printf '%s\n' "$2" > "$1/local-credential"
            wait "$kid"
        "#;
        let mut supervisor = tokio::process::Command::new("/bin/sh");
        let mut child = supervisor
            .args(["-c", shell, "paseo-fixture"])
            .arg(&home).arg(&credential)
            .kill_on_drop(true).spawn().unwrap();
        let readiness = PaseoReadiness { home: home.clone(), default_port: 6799 };
        let ready = tokio::time::timeout(Duration::from_secs(3), readiness.wait_ready(child.id())).await;
        let native = ready.expect("native readiness timed out").expect("native readiness failed");
        assert!(daemon_ready(native.identity, &home));
        let (_shutdown, receiver) = watch::channel(false);
        let host = Host::new(PathBuf::from("runtime-core"), receiver);
        let (_stopping, _done) = host.inner.insert_for_test(
            "app:termux", "original", "generation", 6799, native.clone(), "Paseo"
        );
        let endpoint = host.endpoint(Some("app:termux")).await.unwrap();
        assert_eq!(endpoint.auth, PaseoAuth::LocalCredential(credential));
        assert_eq!(endpoint.url, "ws://127.0.0.1:6799/ws");
        fs::set_permissions(home.join("local-credential"), std::os::unix::fs::PermissionsExt::from_mode(0o644)).unwrap();
        assert!(!daemon_ready(native.identity, &home));
        assert!(host.endpoint(Some("app:termux")).await.is_err());
        fs::write(home.join("paseo.pid"), format!(
            "{{\"pid\":{},\"listen\":\"127.0.0.1:6799\"}}", std::process::id()
        )).unwrap();
        assert!(read_owned_lock(native.identity, &home).is_err());
        let _ = crate::runtime_stdio::terminate(&mut child).await;
        fs::remove_dir_all(&home).unwrap();
    }

    #[tokio::test]
    async fn implicit_endpoint_refuses_multiple_live_runtimes_and_stop_preserves_exact_ticket() {
        let (_shutdown_tx, shutdown) = watch::channel(false);
        let host = Host::new(PathBuf::from("runtime-core"), shutdown);
        let metadata = PaseoOwner {
            home: "/tmp".into(),
            identity: Identity::capture(std::process::id()).unwrap(),
        };
        let (stop_a, _done_a) = host.inner.insert_for_test(
            "app:termux", "original", "gen-a", 6799, metadata.clone(), "Paseo"
        );
        let (_stop_b, _done_b) = host.inner.insert_for_test(
            "app:other", "different", "gen-b", 6800, metadata, "Paseo"
        );
        assert!(matches!(host.endpoint(None).await, Err(error)
            if error.to_string() == "Paseo runtime ID is required"));
        for id in ["", " original ", "different"] {
            assert!(!host.inner.stop_exact("app:termux", Some(id)).await.unwrap());
        }
        assert!(!*stop_a.borrow());
        let inventory = host.snapshot().await;
        let rows = inventory["instances"].as_array().unwrap();
        assert_eq!(rows.len(), 2);
        assert!(rows.iter().all(|row| row["running"] == true
            && row.get("generation").is_none() && row.get("port").is_none()));
    }

    #[tokio::test]
    async fn daemon_ready_and_endpoint_support_v022_config_password_without_local_credential() {
        let home = std::env::temp_dir().join(format!("paseo-v022-test-{}", std::process::id()));
        let _ = fs::remove_dir_all(&home);
        fs::create_dir_all(&home).unwrap();
        let mut child = std::process::Command::new("sleep").arg("10").spawn().unwrap();
        let child_pid = child.id();
        let pid_path = home.join("paseo.pid");
        let cfg_path = home.join("config.json");
        fs::write(&pid_path, format!(r#"{{"pid":{child_pid},"listen":"127.0.0.1:6801"}}"#)).unwrap();
        fs::write(&cfg_path, r#"{"daemon":{"auth":{"password":"v022-secret-password"}}}"#).unwrap();
        fs::set_permissions(&pid_path, std::os::unix::fs::PermissionsExt::from_mode(0o600)).unwrap();
        fs::set_permissions(&cfg_path, std::os::unix::fs::PermissionsExt::from_mode(0o600)).unwrap();

        let identity = Identity::capture(std::process::id()).unwrap();
        assert!(daemon_ready(identity, &home));
        let (_shutdown, receiver) = watch::channel(false);
        let host = Host::new(PathBuf::from("runtime-core"), receiver);
        let (_stopping, _done) = host.inner.insert_for_test(
            "app:v022", "exec-v022", "gen-v022", 6801,
            PaseoOwner { home: home.clone(), identity }, "Paseo"
        );
        let endpoint = host.endpoint(Some("app:v022")).await.unwrap();
        assert_eq!(endpoint.auth, PaseoAuth::Password("v022-secret-password".to_owned()));
        assert_eq!(endpoint.url, "ws://127.0.0.1:6801/ws");
        let _ = child.kill();
        let _ = child.wait();
        fs::remove_dir_all(&home).unwrap();
    }
}
