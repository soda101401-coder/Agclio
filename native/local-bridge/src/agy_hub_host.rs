//! Explicitly enabled preview routes on the authenticated Android Rust host.
//! Do not mount in the Go relay or switch the production Hub selection.
use crate::agy_hub::{HubLaunchPlan, HubManager, HubPhase, HubStatus};
use crate::agy_hub_image::{HubLease, PrivateHubImage};
use axum::{
    extract::{DefaultBodyLimit, State},
    http::{header, StatusCode},
    response::{IntoResponse, Response},
    routing::{get, post},
    Json, Router,
};
use serde::Deserialize;
use serde_json::{json, Value};
use std::{io, path::PathBuf, sync::Arc};
use tokio::sync::{watch, Mutex};

#[derive(Clone)]
struct Host {
    manager: Arc<HubManager>,
    directory: Arc<PathBuf>,
    operations: Arc<Mutex<()>>,
    shutdown: watch::Receiver<bool>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Bind {
    plan: HubLaunchPlan,
    source_sha256: String,
    framed_token: String,
    #[serde(default)]
    guest: Option<GuestBinding>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct GuestBinding {
    distro: String,
    source: PathBuf,
    execution_id: String,
}

const GUEST_IMAGE: &str = "/root/.antigem/agy-hub-preview/agy-hub";

fn private_record(path: &std::path::Path) -> io::Result<()> {
    use std::os::unix::fs::MetadataExt;
    let meta = std::fs::symlink_metadata(path)?;
    if !meta.is_dir() || path.canonicalize()? != path || meta.mode() & 0o077 != 0 ||
        meta.uid() != unsafe { libc::geteuid() } {
        return Err(io::Error::other("Invalid Hub runtime record"));
    }
    if std::fs::read_dir(path)?.next().is_some() {
        return Err(io::Error::other("Hub execution record already used"));
    }
    Ok(())
}

impl GuestBinding {
    fn paths(&self, owner: &std::path::Path) -> io::Result<(PathBuf, PathBuf, PathBuf)> {
        if !self.distro.starts_with("agclio-") || self.distro.len() > 80 ||
            !self.distro.bytes().all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'-') ||
            self.execution_id.len() != 32 || !self.execution_id.bytes().all(|b|
                b.is_ascii_digit() || (b'a'..=b'f').contains(&b)) {
            return Err(io::Error::other("Invalid Hub guest identity"));
        }
        let base = owner.parent().ok_or_else(|| io::Error::other("Missing app directory"))?;
        let root = base.join("linux-runtimes").join(&self.distro).join("rootfs");
        if root.canonicalize()? != root || !root.is_dir() ||
            !self.source.starts_with(&root) || self.source.canonicalize()? != self.source {
            return Err(io::Error::other("Invalid Hub guest source"));
        }
        let destination = root.join("root/.antigem/agy-hub-preview");
        if destination.canonicalize()? != destination || !destination.is_dir() ||
            self.source.starts_with(&destination) {
            return Err(io::Error::other("Invalid Hub guest staging path"));
        }
        let record = base.join("runtime-stdio").join(&self.execution_id);
        private_record(&record)?;
        Ok((self.source.clone(), destination, record))
    }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Generation {
    generation: u64,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct LoginAttempt {
    generation: u64,
    attempt: u64,
}

fn reply(status: StatusCode, body: Value) -> Response {
    (status, [(header::CACHE_CONTROL, "no-store")], Json(body)).into_response()
}

fn failure(status: StatusCode, message: &str) -> Response {
    reply(status, json!({"success": false, "error": message}))
}

fn snapshot(status: HubStatus) -> Value {
    let (phase, exit_code) = match status.phase {
        HubPhase::Starting => ("starting", None),
        HubPhase::Stopped => ("stopped", None),
        HubPhase::Exited(code) => ("exited", Some(code)),
        HubPhase::Failed => ("failed", None),
    };
    json!({"success": true, "bound": true, "generation": status.generation,
        "port": status.port, "phase": phase, "exitCode": exit_code,
        "rpcReady": false})
}

async fn status(State(host): State<Host>) -> Response {
    // Serialize status with a pending bind so a lost HTTP response cannot
    // be interpreted as an idle host while image preparation is in flight.
    let _operation = host.operations.lock().await;
    let body = host.manager.status().await.map(snapshot)
        .unwrap_or_else(|| json!({"success": true, "bound": false, "phase": "stopped", "rpcReady": false}));
    reply(StatusCode::OK, body)
}

impl Host {
    async fn bind(&self, request: Bind) -> io::Result<HubStatus> {
        let _operation = self.operations.lock().await;
        if *self.shutdown.borrow() {
            return Err(io::Error::other("Bridge is stopping"));
        }
        if self.manager.status().await.is_some_and(|s|
            matches!(s.phase, HubPhase::Starting | HubPhase::Failed)) {
            return Err(io::Error::other("Previous Hub must stop and be reaped"));
        }
        let mut plan = request.plan;
        let direct = plan.argv.first().map(PathBuf::from)
            .ok_or_else(|| io::Error::other("Missing Hub executable"))?;
        let guest_paths = request.guest.as_ref().map(|guest| guest.paths(&self.directory)).transpose()?;
        if guest_paths.is_some() && plan.argv.iter().filter(|arg| arg.as_str() == GUEST_IMAGE).count() != 1 {
            return Err(io::Error::other("Missing prepared guest image in runtime plan"));
        }
        if plan.argv.iter().filter(|arg| arg.as_str() == "--hub").count() != 1
            || plan.argv.iter().filter(|arg| arg.starts_with("--hub-port=")).count() != 1
            || !plan.argv.contains(&format!("--hub-port={}", plan.port)) {
            return Err(io::Error::other("Invalid native Hub arguments"));
        }
        let directory = self.directory.clone();
        let (lease, image, record) = tokio::task::spawn_blocking(move || {
            let lease = HubLease::acquire(&directory)?;
            let (image, record) = if let Some((source, destination, record)) = guest_paths {
                let id = record.file_name().and_then(|v| v.to_str())
                    .ok_or_else(|| io::Error::other("Invalid Hub record ID"))?;
                (PrivateHubImage::prepare_guest(&source, &request.source_sha256, &destination,
                    &directory, &request.framed_token, id, &lease)?, Some(record))
            } else {
                (PrivateHubImage::prepare(&direct, &request.source_sha256,
                    &directory, &request.framed_token, &lease)?, None)
            };
            Ok::<_, io::Error>((lease, image, record))
        }).await.map_err(|_| io::Error::other("Hub image preparation stopped"))??;
        if *self.shutdown.borrow() {
            return Err(io::Error::other("Bridge is stopping"));
        }
        if let Some(record) = record.as_deref() {
            self.manager.start(plan, lease, image, Some((GUEST_IMAGE, record))).await
        } else {
            plan.argv[0] = image.path().to_str()
                .ok_or_else(|| io::Error::other("Invalid Hub executable path"))?.to_owned();
            self.manager.start(plan, lease, image, None).await
        }
    }
}

async fn bind(State(host): State<Host>, Json(request): Json<Bind>) -> Response {
    // Client disconnect must not interrupt a partially launched process.
    match tokio::spawn(async move { host.bind(request).await }).await {
        Ok(Ok(value)) => reply(StatusCode::OK, snapshot(value)),
        _ => failure(StatusCode::CONFLICT, "Hub binding failed; check owner, image, port and runtime"),
    }
}

async fn stop(State(host): State<Host>, Json(request): Json<Generation>) -> Response {
    match tokio::spawn(async move {
        let _operation = host.operations.lock().await;
        host.manager.stop(request.generation).await
    }).await {
        Ok(Ok(value)) => reply(StatusCode::OK, snapshot(value)),
        _ => failure(StatusCode::CONFLICT, "Hub stop not confirmed"),
    }
}

async fn probe(State(host): State<Host>, Json(request): Json<Generation>) -> Response {
    match host.manager.probe(request.generation).await {
        Ok(candidate) => reply(StatusCode::OK, json!({
            "success": true, "generation": request.generation,
            "csrfCandidate": candidate, "rpcReady": false
        })),
        Err(_) => failure(StatusCode::SERVICE_UNAVAILABLE, "Hub listener ownership or CSRF is unconfirmed"),
    }
}

async fn diagnostics(State(host): State<Host>, Json(request): Json<Generation>) -> Response {
    match host.manager.diagnostics(request.generation).await {
        Ok((diagnostic, lines, oversized)) => reply(StatusCode::OK, json!({
            "success": true, "generation": request.generation,
            "diagnostic": diagnostic.map(|v| format!("{v:?}")),
            "outputLines": lines, "oversizedLines": oversized
        })),
        Err(_) => failure(StatusCode::CONFLICT, "Hub generation changed"),
    }
}

async fn begin_login(State(host): State<Host>, Json(request): Json<Generation>) -> Response {
    match host.manager.begin_login(request.generation).await {
        Ok(attempt) => reply(StatusCode::OK, json!({
            "success": true, "generation": request.generation, "attempt": attempt
        })),
        Err(_) => failure(StatusCode::CONFLICT, "Hub login binding changed"),
    }
}

async fn login_url(State(host): State<Host>, Json(request): Json<LoginAttempt>) -> Response {
    match host.manager.take_login_url(request.generation, request.attempt).await {
        Ok(url) => reply(StatusCode::OK, json!({
            "success": true, "generation": request.generation, "attempt": request.attempt, "url": url
        })),
        Err(_) => failure(StatusCode::CONFLICT, "Hub generation changed"),
    }
}

pub(crate) fn routes<S: Clone + Send + Sync + 'static>(
    core: PathBuf, directory: PathBuf, shutdown: watch::Receiver<bool>,
) -> io::Result<(Router<S>, tokio::task::JoinHandle<io::Result<()>>)> {
    let host = Host {
        manager: Arc::new(HubManager::new(core)?),
        directory: Arc::new(directory), operations: Arc::new(Mutex::new(())),
        shutdown,
    };
    let stopping = host.clone();
    let cleanup = tokio::spawn(async move {
        crate::wait_for_shutdown(stopping.shutdown.clone()).await;
        let _operation = stopping.operations.lock().await;
        stopping.manager.shutdown().await
    });
    Ok((Router::new()
        .route("/api/local/agy/hub/bind", post(bind))
        .route("/api/local/agy/hub/stop", post(stop))
        .route("/api/local/agy/hub/status", get(status))
        .route("/api/local/agy/hub/probe", post(probe))
        .route("/api/local/agy/hub/diagnostics", post(diagnostics))
        .route("/api/local/agy/hub/begin-login", post(begin_login))
        .route("/api/local/agy/hub/login-url", post(login_url))
        .layer(DefaultBodyLimit::max(256 * 1024))
        .with_state(host), cleanup))
}
