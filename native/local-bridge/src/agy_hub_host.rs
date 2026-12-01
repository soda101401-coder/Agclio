//! Local AGY Hub routes on the authenticated Android Rust host.
//! Android-only launch plans remain isolated; fixed Linux deployments use separate routes.
use crate::agy_hub::{HubLaunchPlan, HubManager, HubPhase, HubStatus};
use crate::agy_hub_accounts::{self, AccountScope};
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
use std::{io, path::PathBuf, sync::Arc, time::Instant};
use tokio::sync::{watch, Mutex};

#[derive(Clone)]
struct Host {
    manager: Arc<HubManager>,
    directory: Arc<PathBuf>,
    operations: Arc<Mutex<()>>,
    account_scope: Arc<Mutex<Option<(u64, AccountScope)>>>,
    store_reservation: Arc<Mutex<Option<(u64, HubLease)>>>,
    shutdown: watch::Receiver<bool>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Bind {
    plan: HubLaunchPlan,
    source_sha256: String,
    framed_token: String,
    #[serde(default)]
    image_arg_index: usize,
    #[serde(default)]
    guest: Option<GuestBinding>,
    #[serde(default)]
    execution_id: Option<String>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct GuestBinding {
    distro: String,
    source: PathBuf,
    execution_id: String,
}

const GUEST_IMAGE: &str = "/root/.antigem/agy-hub-preview/agy-hub";

fn private_record(path: &std::path::Path, environment: &str) -> io::Result<()> {
    use std::os::unix::fs::MetadataExt;
    let meta = std::fs::symlink_metadata(path)?;
    if !meta.is_dir() || path.canonicalize()? != path || meta.mode() & 0o077 != 0 ||
        meta.uid() != unsafe { libc::geteuid() } {
        return Err(io::Error::other("Invalid Hub runtime record"));
    }
    let marker = path.join("environment-use");
    if !std::fs::symlink_metadata(&marker)?.is_file() ||
        std::fs::read_dir(path)?.any(|entry| entry.map_or(true, |e| e.file_name() != "environment-use")) {
        return Err(io::Error::other("Hub execution record is not fresh and scoped"));
    }
    let lock = PathBuf::from(std::fs::read_to_string(marker)?);
    let leases = std::env::var_os("AGCLIO_PERSISTENCE_LEASE_ROOT").map(PathBuf::from)
        .ok_or_else(|| io::Error::other("Missing environment lease root"))?;
    if lock != leases.join(environment).join("use.lock") || lock.canonicalize()? != lock || !lock.is_file() {
        return Err(io::Error::other("Invalid Hub environment lease"));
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
        private_record(&record, &self.distro)?;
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

fn snapshot_with_prepare(status: HubStatus, image_prepare_ms: Option<u64>) -> Value {
    let (phase, exit_code) = match status.phase {
        HubPhase::Starting => ("starting", None),
        HubPhase::Stopped => ("stopped", None),
        HubPhase::Exited(code) => ("exited", Some(code)),
        HubPhase::Failed => ("failed", None),
    };
    let mut value = json!({
        "success": true, "bound": true, "generation": status.generation,
        "port": status.port, "phase": phase, "exitCode": exit_code,
        "ownerPid": status.owner_pid,
        "coreHandshakeMs": status.core_handshake_ms,
        "imageCacheHit": status.image_cache_hit,
        "rpcReady": false
    });
    if let Some(ms) = image_prepare_ms {
        value["imagePrepareMs"] = json!(ms);
    }
    value
}

fn snapshot(status: HubStatus) -> Value {
    snapshot_with_prepare(status, None)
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
    async fn bind(&self, request: Bind) -> io::Result<(HubStatus, u64, String)> {
        let _operation = self.operations.lock().await;
        if *self.shutdown.borrow() {
            return Err(io::Error::other("Bridge is stopping"));
        }
        if self.store_reservation.lock().await.is_some() {
            return Err(io::Error::other("Native conversation store is reserved"));
        }
        // If a previous Hub entered Failed, verify real supervisor process exit
        // and port availability and release its retained HubLease before rebinding.
        self.manager.recover_failed().await?;
        if self.manager.status().await.is_some_and(|s|
            matches!(s.phase, HubPhase::Starting | HubPhase::Failed)) {
            return Err(io::Error::other("Previous Hub must stop and be reaped"));
        }
        let mut plan = request.plan;
        let guest_paths = request.guest.as_ref().map(|guest| guest.paths(&self.directory)).transpose()?;
        let base = self.directory.parent().ok_or_else(|| io::Error::other("Missing app directory"))?;
        let native_record = request.execution_id.as_deref().map(|id| {
            if guest_paths.is_some() || id.len() != 32 ||
                !id.bytes().all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b)) {
                return Err(io::Error::other("Invalid native Hub execution identity"));
            }
            let record = base.join("runtime-stdio").join(id);
            private_record(&record, "termux")?;
            Ok(record)
        }).transpose()?;
        let image_arg_index = request.image_arg_index;
        // The existing Android launch adapter validates the loader ELF and
        // shim. Check the local-only prefix contract again before replacing
        // the image argument. Do not allow an arbitrary shell/loader prefix.
        if image_arg_index != 0 {
            if guest_paths.is_some() || image_arg_index != 3 || plan.argv.len() < 5 ||
                plan.argv[1] != "--library-path" || plan.env.contains_key("LD_PRELOAD") {
                return Err(io::Error::other("Invalid Termux Hub loader plan"));
            }
            let library = base.join("usr/glibc/lib").canonicalize()?;
            let loader = PathBuf::from(&plan.argv[0]);
            if !matches!(loader.file_name().and_then(|v| v.to_str()),
                Some("ld-linux-aarch64.so.1" | "ld-linux-x86-64.so.2")) ||
                PathBuf::from(&plan.argv[2]).canonicalize()? != library ||
                loader.canonicalize()?.parent() != Some(library.as_path()) ||
                !loader.is_file() {
                return Err(io::Error::other("Unexpected Termux Hub loader"));
            }
        }
        let direct = plan.argv.get(image_arg_index).map(PathBuf::from)
            .ok_or_else(|| io::Error::other("Missing Hub executable"))?;
        let account_home = match &request.guest {
            Some(guest) => base.join("linux-runtimes").join(&guest.distro).join("rootfs/root"),
            None => base.join("home"),
        };
        // Scope derived from the same validated binding, never from the
        // account API request. A different HOME cannot be selected here.
        if request.guest.is_none() && (plan.cwd != account_home ||
            plan.env.get("HOME").map(String::as_str) != account_home.to_str()) {
            return Err(io::Error::other("Unexpected native Hub HOME"));
        }
        let account_scope = AccountScope::new(account_home.clone())?;
        if guest_paths.is_some() && plan.argv.iter().filter(|arg| arg.as_str() == GUEST_IMAGE).count() != 1 {
            return Err(io::Error::other("Missing prepared guest image in runtime plan"));
        }
        if plan.argv.iter().filter(|arg| arg.as_str() == "--hub").count() != 1
            || plan.argv.iter().filter(|arg| arg.starts_with("--hub-port=")).count() != 1
            || !plan.argv.contains(&format!("--hub-port={}", plan.port)) {
            return Err(io::Error::other("Invalid native Hub arguments"));
        }
        let directory = self.directory.clone();
        let prepare_start = Instant::now();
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
        let image_prepare_ms = prepare_start.elapsed().as_millis() as u64;
        let source_sha256 = image.source_sha256().to_owned();
        if *self.shutdown.borrow() {
            return Err(io::Error::other("Bridge is stopping"));
        }
        let status = if let Some(record) = record.as_deref() {
            self.manager.start(plan, lease, image, Some((GUEST_IMAGE, record)), None, account_home).await?
        } else {
            plan.argv[image_arg_index] = image.path().to_str()
                .ok_or_else(|| io::Error::other("Invalid Hub executable path"))?.to_owned();
            self.manager.start(plan, lease, image, None, native_record.as_deref(), account_home).await?
        };
        *self.account_scope.lock().await = Some((status.generation, account_scope));
        Ok((status, image_prepare_ms, source_sha256))
    }
}

async fn bind(State(host): State<Host>, Json(request): Json<Bind>) -> Response {
    // Client disconnect must not interrupt a partially launched process.
    match tokio::spawn(async move { host.bind(request).await }).await {
        Ok(Ok((value, prepare_ms, source_sha256))) => {
            let mut snapshot = snapshot_with_prepare(value, Some(prepare_ms));
            snapshot["sourceSha256"] = json!(source_sha256);
            reply(StatusCode::OK, snapshot)
        },
        Ok(Err(error)) => failure(StatusCode::CONFLICT, &format!("Hub binding failed: {error}")),
        Err(_) => failure(StatusCode::INTERNAL_SERVER_ERROR, "Hub binding task aborted"),
    }
}

async fn stop(State(host): State<Host>, Json(request): Json<Generation>) -> Response {
    match tokio::spawn(async move {
        let _operation = host.operations.lock().await;
        host.manager.stop(request.generation).await
    }).await {
        Ok(Ok(value)) => reply(StatusCode::OK, snapshot(value)),
        Ok(Err(error)) => failure(StatusCode::CONFLICT, &format!("Hub stop failed: {error}")),
        Err(_) => failure(StatusCode::INTERNAL_SERVER_ERROR, "Hub stop task aborted"),
    }
}

async fn probe(State(host): State<Host>, Json(request): Json<Generation>) -> Response {
    match host.manager.probe(request.generation).await {
        Ok(candidate) => {
            let (token, version) = candidate.map(|(token, version)| (Some(token), version))
                .unwrap_or((None, None));
            let current = host.manager.status().await.filter(|s| s.generation == request.generation);
            let phase = current.as_ref().map(|s| match s.phase {
                HubPhase::Starting => "starting",
                HubPhase::Stopped => "stopped",
                HubPhase::Exited(_) => "exited",
                HubPhase::Failed => "failed",
            }).unwrap_or("stopped");
            reply(StatusCode::OK, json!({
                "success": true, "generation": request.generation,
                "port": current.as_ref().map(|s| s.port),
                "phase": phase,
                "csrfCandidate": token, "lsVersion": version, "rpcReady": false
            }))
        },
        Err(_) => {
            // Distinguish an expired generation from a transient readiness
            // failure. Clients must discard the former and refresh binding.
            if !host.manager.status().await.is_some_and(|status| status.generation == request.generation) {
                failure(StatusCode::CONFLICT, "Hub generation changed")
            } else {
                failure(StatusCode::SERVICE_UNAVAILABLE, "Hub listener ownership or CSRF is unconfirmed")
            }
        },
    }
}

async fn accounts(State(host): State<Host>, Json(request): Json<agy_hub_accounts::Request>) -> Response {
    let generation = request.generation;
    let result = tokio::spawn(async move {
        let _operation = host.operations.lock().await;
        if *host.shutdown.borrow() { return Err(io::Error::other("Bridge stopping")); }
        let status = host.manager.status().await.filter(|s| s.generation == generation)
            .ok_or_else(|| io::Error::other("Hub generation changed"))?;
        let scope = host.account_scope.lock().await.as_ref()
            .filter(|(id, _)| *id == generation).map(|(_, scope)| scope.clone())
            .ok_or_else(|| io::Error::other("Missing account scope"))?;
        let replace = request.replaces_live() && !request.prepare_only;
        if replace {
            if !matches!(status.phase, HubPhase::Stopped | HubPhase::Exited(_)) {
                return Err(io::Error::other("Stop Hub before replacing its login"));
            }
        } else if status.phase != HubPhase::Starting {
            return Err(io::Error::other("Hub is not running"));
        }
        let directory = host.directory.clone();
        tokio::task::spawn_blocking(move || {
            let _lease = if replace {
                let lease = HubLease::acquire(&directory)?;
                if PrivateHubImage::has_active_marker(&directory)? {
                    return Err(io::Error::other("Hub cleanup unconfirmed"));
                }
                Some(lease)
            } else { None };
            agy_hub_accounts::execute(&scope, &request)
        }).await.map_err(|_| io::Error::other("Account operation interrupted"))?
    }).await;
    match result {
        Ok(Ok(value)) => reply(StatusCode::OK, json!({"success":true,"generation":generation,"result":value})),
        _ => failure(StatusCode::CONFLICT, "Hub account operation not confirmed"),
    }
}

// Keep the same kernel flock used by the Hub supervisor across the
// Android SQLite/ZIP operation. The Android caller never obtains the path
// or lock handle from HTTP, and the reservation cannot cross generations.
async fn reserve_store(State(host): State<Host>, Json(request): Json<Generation>) -> Response {
    let generation = request.generation;
    let result = tokio::spawn(async move {
        let _operation = host.operations.lock().await;
        if *host.shutdown.borrow() { return Err(io::Error::other("Bridge stopping")); }
        let status = host.manager.status().await.filter(|s| s.generation == generation)
            .ok_or_else(|| io::Error::other("Hub generation changed"))?;
        if !matches!(status.phase, HubPhase::Stopped | HubPhase::Exited(_)) {
            return Err(io::Error::other("Stop Hub before reserving its store"));
        }
        let mut reservation = host.store_reservation.lock().await;
        if let Some((owner, _)) = reservation.as_ref() {
            return if *owner == generation { Ok(()) }
                else { Err(io::Error::other("Store is already reserved")) };
        }
        let lease = HubLease::acquire(&host.directory)?;
        if PrivateHubImage::has_active_marker(&host.directory)? {
            return Err(io::Error::other("Hub cleanup unconfirmed"));
        }
        *reservation = Some((generation, lease));
        Ok(())
    }).await;
    match result {
        Ok(Ok(())) => reply(StatusCode::OK, json!({"success":true,"generation":generation})),
        _ => failure(StatusCode::CONFLICT, "Native conversation store reservation failed"),
    }
}

async fn release_store(State(host): State<Host>, Json(request): Json<Generation>) -> Response {
    let generation = request.generation;
    let _operation = host.operations.lock().await;
    if !host.manager.status().await.is_some_and(|s| s.generation == generation) {
        return failure(StatusCode::CONFLICT, "Hub generation changed");
    }
    let mut reservation = host.store_reservation.lock().await;
    if reservation.as_ref().is_some_and(|(owner, _)| *owner != generation) {
        return failure(StatusCode::CONFLICT, "Store reservation changed");
    }
    reservation.take();
    reply(StatusCode::OK, json!({"success":true,"generation":generation}))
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

/// Fixed Linux launch identity is retained across account replacement.
/// HTTP callers cannot supply executable paths, environment, or launch arguments.
struct RemoteDeployment {
    source: PathBuf,
    digest: String,
    token: String,
    directory: PathBuf,
    plan: HubLaunchPlan,
    scope: AccountScope,
}
impl RemoteDeployment {
    async fn prepare(&self) -> io::Result<(HubLease,PrivateHubImage)> {
        let (source,digest,token,dir)=(self.source.clone(),self.digest.clone(),self.token.clone(),self.directory.clone());
        tokio::task::spawn_blocking(move || {
            let lease=HubLease::acquire(&dir)?;
            let image=PrivateHubImage::prepare(&source,&digest,&dir,&token,&lease)?;
            Ok((lease,image))
        }).await.map_err(|_|io::Error::other("Hub image preparation interrupted"))?
    }
    async fn start(&self,host:&Host,lease:HubLease,image:PrivateHubImage)->io::Result<HubStatus> {
        let status=host.manager.start(self.plan.clone(),lease,image,None,None,self.plan.cwd.clone()).await?;
        *host.account_scope.lock().await=Some((status.generation,self.scope.clone()));
        Ok(status)
    }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct RemoteAccountRequest {
    csrf: String,
    request: agy_hub_accounts::Request,
}

async fn remote_accounts(State(host):State<Host>,axum::Extension(deployment):axum::Extension<Arc<RemoteDeployment>>,
    Json(input):Json<RemoteAccountRequest>)->Response {
    let outcome=tokio::spawn(async move {
        let _operation=host.operations.lock().await;
        if *host.shutdown.borrow(){return Err(io::Error::other("Bridge stopping"));}
        let request=input.request;
        let generation=request.generation;
        if request.prepare_only || !matches!(request.action.as_str(),"state"|"save"|"delete"|"switch"|"clear"){
            return Err(io::Error::other("Invalid remote account operation"));
        }
        let candidate=host.manager.probe(generation).await?.ok_or_else(||io::Error::other("Hub not ready"))?;
        if candidate.0!=input.csrf{return Err(io::Error::other("Hub credential changed"));}
        let scope=deployment.scope.clone();
        let mut preflight=request.clone();
        preflight.prepare_only=request.replaces_live();
        let value=tokio::task::spawn_blocking(move ||agy_hub_accounts::execute(&scope,&preflight))
            .await.map_err(|_|io::Error::other("Account preflight interrupted"))??;
        if !request.replaces_live() || value["success"]!=true{
            return Ok(json!({"success":true,"generation":generation,"result":value}));
        }
        let current=&value["current"];
        if (request.action=="clear" && current["signedIn"]==false) ||
            (request.action=="switch" && value["accounts"].as_array().is_some_and(|accounts|
                accounts.iter().any(|account|account["active"]==true &&
                    account["email"].as_str().is_some_and(|email|email.eq_ignore_ascii_case(request.target_email()))))) {
            return Ok(json!({"success":true,"generation":generation,"result":value}));
        }
        // No mutation until native cleanup is confirmed. Keep the fixed
        // deployment lease across the subsequent credential write and launch.
        host.manager.stop(generation).await?;
        if *host.shutdown.borrow(){return Err(io::Error::other("Bridge stopping"));}
        let (lease,image)=deployment.prepare().await?;
        let scope=deployment.scope.clone();
        let changed=tokio::task::spawn_blocking(move ||agy_hub_accounts::execute(&scope,&request)).await;
        // Resume exactly once even if the write failed or its outcome is unknown.
        let resumed=deployment.start(&host,lease,image).await?;
        let result=changed.map_err(|_|io::Error::other("Account write outcome unconfirmed"))??;
        Ok::<_,io::Error>(json!({"success":true,"generation":resumed.generation,"result":result}))
    }).await;
    match outcome{
        Ok(Ok(value))=>reply(StatusCode::OK,value),
        _=>failure(StatusCode::CONFLICT,"Remote Hub account operation or recovery not confirmed; refresh status before retrying"),
    }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct RemoteArchiveExport { generation:u64, csrf:String, id:String }

async fn remote_export(State(host):State<Host>,axum::Extension(deployment):axum::Extension<Arc<RemoteDeployment>>,
    Json(input):Json<RemoteArchiveExport>)->Response {
    let result=tokio::spawn(async move {
        let _operation=host.operations.lock().await;
        if *host.shutdown.borrow(){return Err(io::Error::other("Bridge stopping"));}
        if input.id.is_empty() || input.id.len()>128 || !input.id.as_bytes()[0].is_ascii_alphanumeric() ||
            !input.id.bytes().all(|b|b.is_ascii_alphanumeric()||b==b'_'||b==b'-'){
            return Err(io::Error::other("Invalid conversation id"));
        }
        let candidate=host.manager.probe(input.generation).await?.ok_or_else(||io::Error::other("Hub not ready"))?;
        if candidate.0!=input.csrf{return Err(io::Error::other("Hub credential changed"));}
        host.manager.stop(input.generation).await?;
        if *host.shutdown.borrow(){return Err(io::Error::other("Bridge stopping"));}
        let (lease,image)=deployment.prepare().await?;
        let home=deployment.plan.cwd.clone();
        let id=input.id;
        let archived=tokio::task::spawn_blocking(move||
            crate::services::fs_archive::export_agy_chat(&home,&id)).await;
        // Keep the owner lease until the archive is finished, even if the
        // HTTP caller disconnects. Resume the same deployment exactly once.
        deployment.start(&host,lease,image).await?;
        archived.map_err(|_|io::Error::other("Archive worker interrupted"))?
    }).await;
    match result {
        Ok(Ok(bytes))=>([(header::CONTENT_TYPE,"application/octet-stream")],bytes).into_response(),
        _=>failure(StatusCode::CONFLICT,"Remote Hub archive or recovery not confirmed; refresh status before retrying"),
    }
}

pub(crate) async fn remote_routes<S: Clone + Send + Sync + 'static>(
    core: PathBuf, source: PathBuf, home: PathBuf, projects: PathBuf,
    port: u16, token: String, shutdown: watch::Receiver<bool>,
) -> io::Result<(Router<S>, tokio::task::JoinHandle<io::Result<()>>)> {
    use std::{collections::BTreeMap, fs, os::unix::fs::DirBuilderExt};
    use sha2::{Digest, Sha256};
    if port == 0 || !home.is_absolute() || home.canonicalize()? != home ||
        !source.is_absolute() || !source.is_file() {
        return Err(io::Error::other("Invalid fixed Hub deployment"));
    }
    let source = source.canonicalize()?;
    let directory = home.join(".antigem").join("rust-hub");
    for dir in [home.join(".antigem"), directory.clone()] {
        match fs::DirBuilder::new().mode(0o700).create(&dir) {
            Ok(()) => {},
            Err(e) if e.kind() == io::ErrorKind::AlreadyExists => {},
            Err(e) => return Err(e),
        }
        if !dir.is_dir() || dir.canonicalize()? != dir {
            return Err(io::Error::other("Invalid Hub owner directory"));
        }
    }
    let digest_source=source.clone();
    let digest=tokio::task::spawn_blocking(move || {
        use std::io::Read;
        let mut input=fs::File::open(digest_source)?;
        let mut digest=Sha256::new();
        let mut buf=[0u8;65536];
        let mut size=0u64;
        loop {
            let count=input.read(&mut buf)?;
            if count==0 {break;}
            size+=count as u64;
            if size>512*1024*1024 {return Err(io::Error::other("Hub executable too large"));}
            digest.update(&buf[..count]);
        }
        Ok::<_,io::Error>(hex::encode(digest.finalize()))
    }).await.map_err(|_|io::Error::other("Hub fingerprint interrupted"))??;
    let mut env:BTreeMap<String,String>=std::env::vars_os()
        .filter_map(|(k,v)|Some((k.into_string().ok()?,v.into_string().ok()?))).collect();
    let home_text=home.to_str().ok_or_else(||io::Error::other("Invalid Hub HOME"))?;
    for (k,v) in [("HOME",home_text),("USERPROFILE",home_text),("AGY_ENABLE_HUB","1"),
        ("ANTIGRAVITY_VSCODE_HOST","1"),("ANTIGRAVITY_AUTH_SUCCESS_APP","vscode"),("CI","1"),
        ("AGY_NO_UPDATE_PROMPT","1"),("AGY_CLI_DISABLE_AUTO_UPDATE","true"),("DEBIAN_FRONTEND","noninteractive")] {
        env.insert(k.into(),v.into());
    }
    let mut argv=vec![directory.join("agy-hub").to_str().ok_or_else(||io::Error::other("Invalid Hub image"))?.to_owned(),
        "--hub".into(),format!("--hub-port={port}"),"--app_data_dir=antigravity-cli".into()];
    for dir in [projects,home.join(".antigem/uploads"),home.join(".antigem/memory")] {
        if !dir.is_absolute(){return Err(io::Error::other("Invalid Hub shared directory"));}
        fs::create_dir_all(&dir)?;
        let dir=dir.canonicalize()?;
        argv.push(format!("--add-dir={}",dir.to_str().ok_or_else(||io::Error::other("Invalid Hub shared directory"))?));
    }
    let scope=AccountScope::new(home.clone())?;
    let deployment=Arc::new(RemoteDeployment{source,digest,token,directory:directory.clone(),
        plan:HubLaunchPlan{argv,cwd:home,env,port},scope});
    let host=Host{manager:Arc::new(HubManager::new(core)?),directory:Arc::new(directory),
        operations:Arc::new(Mutex::new(())),account_scope:Arc::new(Mutex::new(None)),
        store_reservation:Arc::new(Mutex::new(None)),shutdown};
    let (lease,image)=deployment.prepare().await?;
    if *host.shutdown.borrow(){return Err(io::Error::other("Bridge stopping"));}
    deployment.start(&host,lease,image).await?;
    let stopping=host.clone();
    let cleanup=tokio::spawn(async move {
        crate::wait_for_shutdown(stopping.shutdown.clone()).await;
        let _operation=stopping.operations.lock().await;
        stopping.manager.shutdown().await
    });
    Ok((Router::new()
        .route("/api/agy/hub/status",get(status))
        .route("/api/agy/hub/probe",post(probe))
        .route("/api/agy/hub/diagnostics",post(diagnostics))
        .route("/api/agy/hub/begin-login",post(begin_login))
        .route("/api/agy/hub/login-url",post(login_url))
        .route("/api/agy/hub/accounts",post(remote_accounts))
        .route("/api/agy/hub/archive/export",post(remote_export))
        .layer(axum::Extension(deployment))
        .layer(DefaultBodyLimit::max(256*1024)).with_state(host),cleanup))
}

pub(crate) fn routes<S: Clone + Send + Sync + 'static>(
    core: PathBuf, directory: PathBuf, shutdown: watch::Receiver<bool>,
) -> io::Result<(Router<S>, tokio::task::JoinHandle<io::Result<()>>)> {
    let host = Host {
        manager: Arc::new(HubManager::new(core)?),
        directory: Arc::new(directory), operations: Arc::new(Mutex::new(())),
        account_scope: Arc::new(Mutex::new(None)),
        store_reservation: Arc::new(Mutex::new(None)),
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
        .route("/api/local/agy/hub/accounts", post(accounts))
        .route("/api/local/agy/hub/reserve-store", post(reserve_store))
        .route("/api/local/agy/hub/release-store", post(release_store))
        .route("/api/local/agy/hub/begin-login", post(begin_login))
        .route("/api/local/agy/hub/login-url", post(login_url))
        .layer(DefaultBodyLimit::max(256 * 1024))
        .with_state(host), cleanup))
}
