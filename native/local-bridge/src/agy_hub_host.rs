//! Local AGY Hub routes on the authenticated Android Rust host.
//! Android-only launch plans remain isolated; fixed Linux deployments use separate routes.
use crate::agy_hub::{HubLaunchPlan, HubManager, HubPhase, HubStatus};
use crate::agy_hub_accounts::{self, AccountScope};
use crate::agy_hub_image::{HubLease, PrivateHubImage};
use crate::agy_hub_rpc;
use axum::{
    extract::{
        DefaultBodyLimit, Query, State,
        ws::{Message, WebSocket, WebSocketUpgrade},
    },
    http::{header, HeaderName, StatusCode},
    response::{IntoResponse, Response},
    routing::{get, post},
    Json, Router,
};
use futures_util::{SinkExt, StreamExt};
use serde::Deserialize;
use serde_json::{json, Value};
use std::{io, path::PathBuf, sync::Arc, time::{Duration, Instant}};
use tokio::sync::{watch, Mutex, Notify};

#[derive(Clone, Debug)]
pub(crate) struct LiveHubEndpoint {
    pub(crate) base_url: String,
    pub(crate) csrf: String,
    pub(crate) framed_header: HeaderName,
    pub(crate) generation: u64,
    pub(crate) runtime_id: String,
    pub(crate) profile: String,
}

#[path = "agy_hub_cloud_owner.rs"]
mod cloud_owner;
pub(crate) use cloud_owner::CloudHubOwner;

static ACTIVE_HOSTS: std::sync::OnceLock<std::sync::RwLock<Vec<Host>>> = std::sync::OnceLock::new();

fn register_active_hosts(hosts: Vec<Host>) {
    let slot = ACTIVE_HOSTS.get_or_init(|| std::sync::RwLock::new(Vec::new()));
    if let Ok(mut guard) = slot.write() {
        *guard = hosts;
    }
}

/// Queries any live Hub host managed by this process (local inventory or remote deployment)
/// for its active loopback endpoint, verified CSRF token, and rotating framed header.
pub(crate) async fn live_endpoint(
    runtime_id: Option<&str>,
    generation: Option<u64>,
    profile: Option<&str>,
) -> Option<LiveHubEndpoint> {
    let hosts = ACTIVE_HOSTS
        .get()
        .and_then(|slot| slot.read().ok().map(|g| g.clone()))
        .unwrap_or_default();
    resolve_live_from_hosts(&hosts, runtime_id, generation, profile).await
}

async fn resolve_live_from_hosts(
    hosts: &[Host],
    runtime_id: Option<&str>,
    generation: Option<u64>,
    profile: Option<&str>,
) -> Option<LiveHubEndpoint> {
    let mut endpoint = None;
    for host in hosts {
        let host_runtime_id = host
            .guest_scope
            .as_ref()
            .map(|id| format!("app:linux:{id}"))
            .unwrap_or_else(|| "app:termux".to_owned());
        if let Some(wanted) = runtime_id.filter(|s| !s.is_empty()) {
            if host_runtime_id != wanted {
                continue;
            }
        }
        if let Some(candidate) = host.live_endpoint(generation, profile).await {
            if endpoint.is_some() {
                return None;
            }
            endpoint = Some(candidate);
        }
    }
    endpoint
}

pub(crate) fn notify_auth_changed(runtime_id: Option<&str>) {
    let hosts = ACTIVE_HOSTS
        .get()
        .and_then(|slot| slot.read().ok().map(|g| g.clone()))
        .unwrap_or_default();
    for host in hosts {
        if let Some(wanted) = runtime_id.filter(|s| !s.is_empty()) {
            if host.runtime_id() != wanted {
                continue;
            }
        }
        host.auth_notify.notify_one();
    }
}

#[derive(Clone)]
struct Host {
    manager: Arc<HubManager>,
    directory: Arc<PathBuf>,
    guest_scope: Option<String>,
    operations: Arc<Mutex<()>>,
    account_scope: Arc<Mutex<Option<(u64, AccountScope, HeaderName)>>>,
    store_reservation: Arc<Mutex<Option<(u64, HubLease)>>>,
    observation: Arc<Mutex<Option<HubObservation>>>,
    auth_operation: Arc<Mutex<()>>,
    auth_notify: Arc<Notify>,
    shutdown: watch::Receiver<bool>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Bind {
    plan: HubLaunchPlan,
    source_sha256: String,
    framed_token: String,
    account_home: PathBuf,
    #[serde(default)]
    restart: bool,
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
    destination: PathBuf,
    execution_id: String,
}

const GUEST_IMAGE: &str = "/root/.agclio/agy-hub-preview/agy-hub";
const WS_SEND_TIMEOUT: Duration = Duration::from_secs(30);
#[cfg(target_os = "android")]
const WS_PING_INTERVAL: Duration = Duration::from_secs(90);
#[cfg(not(target_os = "android"))]
const WS_PING_INTERVAL: Duration = Duration::from_secs(25);
const WS_MAX_MESSAGE: usize = 16 * 1024 * 1024;

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Generation {
    generation: u64,
    #[serde(default)]
    include_account_identity: Option<bool>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct LoginAttempt {
    generation: u64,
    attempt: u64,
    #[serde(default)]
    wait: bool,
}

fn reply(status: StatusCode, body: Value) -> Response {
    (status, [(header::CACHE_CONTROL, "no-store")], Json(body)).into_response()
}

#[path = "agy_hub_codes.rs"] mod codes;
fn failure(status: StatusCode, message: &str) -> Response { reply(status, json!({"success": false, "errorCode": codes::infer_hub_error_code(status, message), "error": message})) }

fn snapshot_with_prepare(status: HubStatus, image_prepare_ms: Option<u64>) -> Value {
    let (phase, status_code, exit_code) = match status.phase {
        HubPhase::Starting => ("starting", "AGY_HUB_STARTING", None),
        HubPhase::Stopped => ("stopped", "AGY_HUB_STOPPED", None),
        HubPhase::Exited(code) => ("exited", "AGY_HUB_EXITED", Some(code)),
        HubPhase::Failed => ("failed", "AGY_HUB_FAILED", None),
    };
    let mut value = json!({
        "success": true, "bound": true, "generation": status.generation,
        "port": status.port, "phase": phase, "statusCode": status_code, "exitCode": exit_code,
        "ownerPid": status.owner_pid,
        "coreHandshakeMs": status.core_handshake_ms,
        "startedAtMs": status.started_at_ms, "exitedAtMs": status.exited_at_ms,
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
    let current = host.manager.status().await;
    let active_generation = current.as_ref().map(|s| s.generation);
    let mut body = current.map(snapshot)
        .unwrap_or_else(|| json!({"success": true, "bound": false, "phase": "stopped", "rpcReady": false}));
    if let Some(generation) = active_generation {
        if let Some(digest) = host.manager.active_source_sha256(generation).await {
            body["sourceSha256"] = json!(digest);
        }
        if let Some(profile) = host.account_scope.lock().await.as_ref()
            .filter(|(id, _, _)| *id == generation)
            .map(|(_, scope, _)| scope.profile().to_owned()) {
            body["profile"] = json!(profile);
        }
    }
    body["watchSupported"] = json!(true);
    body["authRpcSupported"] = json!(true);
    reply(StatusCode::OK, body)
}

fn managed_account_profile(directory: &std::path::Path, home: &std::path::Path, guest: bool) -> io::Result<String> {
    use crate::services::storage::shared_profile;
    let base = directory.parent().ok_or_else(|| io::Error::other("Missing app directory"))?;
    if !guest && home == base.join("home") {
        return Ok("default".to_owned());
    }
    if guest && home.file_name().is_some_and(|name| name == "agy-home") {
        if let Some(profile_dir) = home.parent() {
            if profile_dir.parent().is_some_and(|parent| parent == base.join("agent-data/profiles")) {
                if let Some(profile) = profile_dir.file_name().and_then(|name| name.to_str()).filter(|name| shared_profile(name)) {
                    return Ok(profile.to_owned());
                }
            }
        }
    }
    Err(io::Error::new(io::ErrorKind::InvalidInput, "Invalid AGY account home for managed runtime"))
}

impl Host {
    async fn live_endpoint(&self, expected_generation: Option<u64>, profile: Option<&str>) -> Option<LiveHubEndpoint> {
        let status = self.manager.status().await?;
        if status.phase != HubPhase::Starting {
            return None;
        }
        if let Some(wanted) = expected_generation {
            if status.generation != wanted {
                return None;
            }
        }
        let (profile, framed_header) = self
            .account_scope
            .lock()
            .await
            .as_ref()
            .filter(|(id, scope, _)| *id == status.generation && profile.is_none_or(|wanted| wanted == scope.profile()))
            .map(|(_, scope, framed)| (scope.profile().to_owned(), framed.clone()))?;
        let (csrf, _) = self.manager.probe(status.generation).await.ok().flatten()?;
        let runtime_id = self
            .guest_scope
            .as_ref()
            .map(|id| format!("app:linux:{id}"))
            .unwrap_or_else(|| "app:termux".to_owned());
        Some(LiveHubEndpoint {
            base_url: format!("http://127.0.0.1:{}", status.port),
            csrf,
            framed_header,
            generation: status.generation,
            runtime_id,
            profile,
        })
    }

    async fn bind(&self, request: Bind) -> io::Result<(HubStatus, u64, String)> {
        let _operation = self.operations.lock().await;
        if *self.shutdown.borrow() {
            return Err(io::Error::other("Bridge is stopping"));
        }
        if self.store_reservation.lock().await.is_some() {
            return Err(io::Error::other("Native conversation store is reserved"));
        }
        // Use the HOME from the actual launch. Do not let a foreign replay or
        // restart retire another profile's active native owner.
        let profile = managed_account_profile(&self.directory, &request.account_home, self.guest_scope.is_some())?;
        if let Some(current) = self.manager.status().await.filter(|status| status.phase == HubPhase::Starting) {
            let scope = self.account_scope.lock().await;
            if scope.as_ref().is_some_and(|(generation, owner, _)| *generation == current.generation && owner.profile() != profile) {
                return Err(io::Error::new(io::ErrorKind::PermissionDenied, "AGY Hub is owned by another active profile"));
            }
        }
        if let Some(id) = request.guest.as_ref().map(|guest| guest.execution_id.as_str())
            .or(request.execution_id.as_deref()) {
            if let Some((status, digest)) = self.manager.replay_bind(id).await {
                if status.phase == HubPhase::Starting {
                    return Ok((status, 0, digest));
                }
                return Err(io::Error::other("Original Hub execution is no longer active"));
            }
        }
        if request.guest.as_ref().map(|guest| guest.distro.as_str()) != self.guest_scope.as_deref() {
            return Err(io::Error::other("Hub request targets another environment"));
        }
        let mut plan = request.plan;
        let guest_paths = request.guest.as_ref().map(|guest| {
            let record = crate::runtime_stdio::fresh_execution_record(&guest.execution_id)?;
            Ok::<_, io::Error>((guest.source.clone(), guest.destination.clone(), record))
        }).transpose()?;
        let native_record = request.execution_id.as_deref()
            .map(crate::runtime_stdio::fresh_execution_record).transpose()?;
        let image_arg_index = request.image_arg_index;
        let direct = plan.argv.get(image_arg_index).map(PathBuf::from)
            .ok_or_else(|| io::Error::other("Missing Hub executable"))?;
        // Android resolves both the guest execution plan and its host-visible HOME.
        let account_home = request.account_home;
        let account_scope = AccountScope::for_profile(account_home.clone(), profile)?;
        let framed = agy_hub_rpc::header(&request.framed_token)?;
        crate::agy_hub_args::validate_hub_argv(&plan.argv, plan.port)?;
        // Only the native owner decides whether to retire a previous process.
        // Replays have already returned above; ordinary admission never replaces
        // a live Hub. Do this before taking the image lease for the new execution.
        if let Some(previous) = self.manager.status().await {
            match previous.phase {
                HubPhase::Starting if request.restart => {
                    self.manager.stop(previous.generation).await?;
                }
                HubPhase::Starting => {
                    // Same profile & security token (e.g. UI process attaching to a Hub
                    // already started by the :runtime service): idempotently return the
                    // live Hub instead of rejecting with AlreadyExists.
                    let same_owner = self.account_scope.lock().await.as_ref().is_some_and(|(owner_gen, scope, existing_framed)| {
                        *owner_gen == previous.generation && scope.profile() == account_scope.profile() && existing_framed == &framed
                    });
                    if same_owner {
                        let digest = self.manager.active_source_sha256(previous.generation).await.unwrap_or_default();
                        return Ok((previous, 0, digest));
                    }
                    return Err(io::Error::new(io::ErrorKind::AlreadyExists, "Hub already running"));
                }
                HubPhase::Failed => self.manager.recover_failed().await?,
                _ => {}
            }
        }
        let directory = self.directory.clone();
        let prepare_start = Instant::now();
        let (lease, image, record) = tokio::task::spawn_blocking(move || {
            use std::os::unix::fs::DirBuilderExt;
            match std::fs::DirBuilder::new().mode(0o700).create(directory.as_path()) {
                Ok(()) => {},
                Err(e) if e.kind() == io::ErrorKind::AlreadyExists => {},
                Err(e) => return Err(e),
            }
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
        *self.account_scope.lock().await = Some((status.generation, account_scope, framed));
        // The native process is admitted. Start the existing shared observation
        // now, overlapping the bind response and Android's receipt bookkeeping.
        // A bounded initial receiver keeps it alive until the first real result
        // even if the WebSocket has not subscribed yet.
        if let Some(snapshots) = self.observe(status.generation).await {
            tokio::spawn(retain_startup_observation(snapshots));
        }
        Ok((status, image_prepare_ms, source_sha256))
    }
}

async fn bind(State(host): State<Host>, Json(request): Json<Bind>) -> Response {
    // Client disconnect must not interrupt a partially launched process.
    match tokio::spawn(async move {
        let execution_id = request.guest.as_ref().map(|guest| guest.execution_id.clone())
            .or_else(|| request.execution_id.clone());
        let outcome = host.bind(request).await;
        if outcome.is_err() {
            if let Some(id) = execution_id {
                host.manager.seal_failed_unstarted(&id).await;
            }
        }
        outcome
    }).await {
        Ok(Ok((value, prepare_ms, source_sha256))) => {
            let mut snapshot = snapshot_with_prepare(value, Some(prepare_ms));
            snapshot["sourceSha256"] = json!(source_sha256);
            reply(StatusCode::OK, snapshot)
        },
        Ok(Err(error)) => failure(StatusCode::CONFLICT, &format!("Hub binding failed: {error}")),
        Err(_) => failure(StatusCode::INTERNAL_SERVER_ERROR, "Hub binding task aborted"),
    }
}

#[derive(Deserialize)]
struct BindingRequest {
    execution_id: String,
}

async fn binding(State(host): State<Host>, Json(request): Json<BindingRequest>) -> Response {
    let _operation = host.operations.lock().await;
    let body = match host.manager.replay_bind(&request.execution_id).await {
        Some((status, digest)) if status.phase == HubPhase::Starting => {
            let mut body = snapshot(status);
            body["sourceSha256"] = json!(digest);
            body
        }
        _ => {
            let mut body = host.manager.status().await.map(snapshot)
                .unwrap_or_else(|| json!({"success": true, "phase": "stopped"}));
            // Not bound to this execution; retain the current owner's phase
            // and generation so recovery does not need another HTTP query.
            body["bound"] = json!(false);
            body
        },
    };
    reply(StatusCode::OK, body)
}

#[derive(Deserialize)]
struct StopRequest {
    generation: Option<u64>,
}

async fn stop(State(host): State<Host>, Json(request): Json<StopRequest>) -> Response {
    match tokio::spawn(async move {
        let _operation = host.operations.lock().await;
        let generation = match request.generation {
            Some(generation) => generation,
            None => match host.manager.status().await {
                Some(status) => status.generation,
                None => return Ok(json!({"success": true, "bound": false, "phase": "stopped"})),
            },
        };
        host.manager.stop(generation).await.map(snapshot)
    }).await {
        Ok(Ok(value)) => reply(StatusCode::OK, value),
        Ok(Err(error)) => failure(StatusCode::CONFLICT, &format!("Hub stop failed: {error}")),
        Err(_) => failure(StatusCode::INTERNAL_SERVER_ERROR, "Hub stop task aborted"),
    }
}

impl Host {
    async fn probe_once(&self, generation: u64, include_account_identity: bool,
        early: Option<&watch::Sender<Option<Value>>>,
        cached_auth: Option<&ConfirmedAuth>) -> Result<Value, ()> {
        let (candidate, probe_error) = match self.manager.probe(generation).await {
            Ok(found) => (found, None),
            Err(err) => (None, Some(err.to_string())),
        };
        let Some(mut current) = self.manager.status().await.filter(|s| s.generation == generation) else {
            return Err(());
        };
        let (token, version) = candidate.map(|(token, version)| (Some(token), version))
            .unwrap_or((None, None));
        let framed = self.account_scope.lock().await.as_ref()
            .filter(|(id, _, _)| *id == generation)
            .map(|(_, _, framed)| framed.clone());
        let mut local_ready = false;
        let mut reused_auth: Option<&ConfirmedAuth> = None;
        let auth = match (framed, token.as_deref()) {
            (Some(framed), Some(csrf)) => {
                let port = current.port;
                let matching_cached = cached_auth.filter(|cached| cached.csrf == csrf);
                let auth = if let Some(cached) = matching_cached {
                    local_ready = agy_hub_rpc::local_ready(port, framed, csrf).await;
                    if local_ready {
                        reused_auth = Some(cached);
                    }
                    None
                } else if let Some(publisher) = early {
                    let auth = agy_hub_rpc::auth(port, framed.clone(), csrf, include_account_identity);
                    let local = agy_hub_rpc::local_ready(port, framed, csrf);
                    tokio::pin!(auth, local);
                    tokio::select! {
                        verified = &mut local => {
                            local_ready = verified;
                            if verified {
                                if let Some(status) = self.manager.status().await.filter(|s|
                                    s.generation == generation && matches!(s.phase, HubPhase::Starting)) {
                                    let mut ready = snapshot(status);
                                    ready["csrfCandidate"] = json!(token);
                                    ready["lsVersion"] = json!(version);
                                    ready["rpcReady"] = json!(true);
                                    ready["healthPhase"] = json!("ready");
                                    publisher.send_replace(Some(ready));
                                }
                            }
                            auth.await.ok()
                        }
                        result = &mut auth => {
                            if result.is_err() { local_ready = local.await; }
                            result.ok()
                        }
                    }
                } else {
                    let result = agy_hub_rpc::auth(port, framed.clone(), csrf, include_account_identity).await;
                    // Account lookup failure is not necessarily a transport failure.
                    if result.is_err() {
                        local_ready = agy_hub_rpc::local_ready(port, framed, csrf).await;
                    }
                    result.ok()
                };
                let Some(observed) = self.manager.status().await.filter(|s| s.generation == generation) else {
                    return Err(());
                };
                current = observed;
                auth.filter(|_| matches!(current.phase, HubPhase::Starting))
            }
            _ => None,
        };
        let terminal = !matches!(current.phase, HubPhase::Starting);
        let mut value = snapshot(current);
        if terminal {
            if let Ok((diagnostic, lines, oversized, recent)) = self.manager.diagnostics(generation).await {
                value["diagnostic"] = json!(diagnostic.map(|v| format!("{v:?}")));
                value["outputLines"] = json!(lines);
                value["oversizedLines"] = json!(oversized);
                value["recentDiagnostics"] = json!(recent.iter().map(|v| format!("{v:?}")).collect::<Vec<_>>());
            }
        }
        value["csrfCandidate"] = json!(token);
        value["lsVersion"] = json!(version);
        value["rpcReady"] = json!(!terminal && (local_ready || auth.is_some()));
        if let Some((logged_in, identity, scopes)) = auth {
            value["loggedIn"] = json!(logged_in);
            value["accountIdentity"] = json!(identity);
            value["grantedScopes"] = json!(scopes);
        } else if !terminal && local_ready {
            if let Some(cached) = reused_auth {
                value["loggedIn"] = json!(cached.logged_in);
                value["accountIdentity"] = cached.identity.clone();
                value["grantedScopes"] = cached.scopes.clone();
            }
        }
        if let Some(err) = probe_error {
            value["probeError"] = json!(err);
        }
        Ok(value)
    }
}

async fn probe(State(host): State<Host>, Json(request): Json<Generation>) -> Response {
    // A pending discovery record is normal during CLI startup. Return the
    // actual process state in the same response rather than requiring a
    // second status request or treating not-yet-ready as a transport error.
    match host.probe_once(request.generation, request.include_account_identity.unwrap_or(true), None, None).await {
        Ok(value) => reply(StatusCode::OK, value),
        Err(()) => failure(StatusCode::CONFLICT, "Hub generation changed"),
    }
}

#[derive(Deserialize)]
struct WatchQuery {
    generation: u64,
}

async fn watch_hub(State(host): State<Host>, Query(query): Query<WatchQuery>, ws: WebSocketUpgrade) -> Response {
    if *host.shutdown.borrow() {
        return StatusCode::SERVICE_UNAVAILABLE.into_response();
    }
    ws.max_message_size(WS_MAX_MESSAGE).max_frame_size(WS_MAX_MESSAGE).on_upgrade(move |socket| serve_watch(host, query.generation, socket))
}

#[derive(Clone)]
struct ConfirmedAuth {
    csrf: String,
    logged_in: bool,
    identity: Value,
    scopes: Value,
}

struct HubObservation {
    generation: u64,
    snapshots: watch::Receiver<Option<Value>>,
}

impl Host {
    async fn observe(&self, generation: u64) -> Option<watch::Receiver<Option<Value>>> {
        let mut observation = self.observation.lock().await;
        if let Some(current) = observation.as_ref().filter(|item| item.generation == generation) {
            if current.snapshots.has_changed().is_ok() {
                return Some(current.snapshots.clone());
            }
        }
        // An obsolete subscription must never replace the current observation.
        let completion = self.manager.completion(generation).await?;
        let (publisher, snapshots) = watch::channel(None);
        *observation = Some(HubObservation { generation, snapshots: snapshots.clone() });
        tokio::spawn(observe_hub(self.clone(), generation, completion, publisher));
        Some(snapshots)
    }
}

async fn retain_startup_observation(mut snapshots: watch::Receiver<Option<Value>>) {
    let _ = tokio::time::timeout(Duration::from_secs(45), snapshots.wait_for(|snapshot| {
        snapshot.as_ref().is_some_and(|value| {
            (value["rpcReady"].as_bool() == Some(true) && value["loggedIn"].is_boolean())
                || matches!(value["phase"].as_str(), Some("stopped" | "exited" | "failed"))
        })
    })).await;
}

async fn serve_watch(host: Host, generation: u64, socket: WebSocket) {
    let (mut sender, mut receiver) = socket.split();
    if let Some(mut snapshots) = host.observe(generation).await {
        let latest = snapshots.borrow_and_update().clone();
        if let Some(message) = latest {
            if !matches!(tokio::time::timeout(WS_SEND_TIMEOUT, sender.send(Message::Text(message.to_string().into()))).await, Ok(Ok(()))) { return; }
        }
        let mut ping = tokio::time::interval(WS_PING_INTERVAL);
        ping.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
        ping.tick().await;
        loop {
            tokio::select! {
                result = snapshots.changed() => {
                    if result.is_err() { break; }
                    let latest = snapshots.borrow_and_update().clone();
                    if let Some(message) = latest {
                        if !matches!(tokio::time::timeout(WS_SEND_TIMEOUT, sender.send(Message::Text(message.to_string().into()))).await, Ok(Ok(()))) { return; }
                    }
                }
                _ = ping.tick() => {
                    if !matches!(tokio::time::timeout(WS_SEND_TIMEOUT, sender.send(Message::Ping(axum::body::Bytes::new()))).await, Ok(Ok(()))) { return; }
                }
                message = receiver.next() => {
                    if matches!(message, None | Some(Ok(Message::Close(_))) | Some(Err(_))) { return; }
                }
            }
        }
    }
    let _ = tokio::time::timeout(Duration::from_secs(5), sender.send(Message::Close(None))).await;
}

// The shared native observation owns startup and loss-of-readiness decisions.
// A transient failure never invents a successful RPC or account result.
fn observation_health_phase(value: &Value, last_ready_csrf: &mut Option<String>,
    failures: &mut u8, startup_expired: bool) -> &'static str {
    let csrf = value["csrfCandidate"].as_str();
    if value["rpcReady"].as_bool() == Some(true) {
        *last_ready_csrf = csrf.map(str::to_owned);
        *failures = 0;
        "ready"
    } else if let Some(last) = last_ready_csrf.as_deref() {
        *failures = failures.saturating_add(1);
        if csrf == Some(last) && *failures < 3 { "recovering" } else { "unreachable" }
    } else if startup_expired {
        "unreachable"
    } else {
        "starting"
    }
}

async fn observe_hub(
    host: Host,
    generation: u64,
    mut completion: watch::Receiver<Option<HubPhase>>,
    publisher: watch::Sender<Option<Value>>,
) {
    let scope = host.account_scope.lock().await.as_ref()
        .filter(|(id, _, _)| *id == generation)
        .map(|(_, scope, _)| scope.clone());
    let mut last_stamp = scope.as_ref().and_then(AccountScope::live_token_stamp);
    let mut last_ready_csrf = None;
    let mut last_confirmed_auth: Option<ConfirmedAuth> = None;
    let mut failed_probes = 0;
    let mut csrf_missing_probes: u32 = 0;
    let mut rpc_unready_probes: u32 = 0;
    let mut auth_unknown_probes: u32 = 0;
    loop {
        if *host.shutdown.borrow() { break; }
        if !keep_observing(&host, generation, &publisher).await { break; }
        let was_ready = last_ready_csrf.is_some();
        if !was_ready {
            last_stamp = scope.as_ref().and_then(AccountScope::live_token_stamp);
            last_confirmed_auth = None;
        }
        let Ok(mut value) = host.probe_once(generation, was_ready, (!was_ready).then_some(&publisher),
            last_confirmed_auth.as_ref()).await else { break; };
        let phase = value["phase"].as_str().unwrap_or("");
        let terminal = matches!(phase, "stopped" | "exited" | "failed");
        let rpc_ready = value["rpcReady"].as_bool().unwrap_or(false);
        let was_logged_in = last_confirmed_auth.as_ref().is_some_and(|a| a.logged_in);
        if !terminal && rpc_ready {
            match (value["csrfCandidate"].as_str(), value["loggedIn"].as_bool()) {
                (Some(csrf), Some(true)) => {
                    last_confirmed_auth = Some(ConfirmedAuth {
                        csrf: csrf.to_owned(),
                        logged_in: true,
                        identity: value["accountIdentity"].clone(),
                        scopes: value["grantedScopes"].clone(),
                    });
                }
                (_, Some(false)) => {
                    last_confirmed_auth = None;
                }
                _ => {}
            }
        }
        let auth_known = value["loggedIn"].is_boolean();
        let refresh_identity = (!was_ready || !was_logged_in) && rpc_ready
            && value["loggedIn"].as_bool() == Some(true)
            && value["accountIdentity"].is_null();
        if !terminal {
            let now_ms = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH)
                .unwrap_or_default().as_millis() as u64;
            let startup_expired = now_ms.saturating_sub(value["startedAtMs"].as_u64().unwrap_or(now_ms)) >= 45_000;
            value["healthPhase"] = json!(observation_health_phase(&value, &mut last_ready_csrf,
                &mut failed_probes, startup_expired));
        }
        // Publish the first real RPC/auth result immediately. Fetch only the
        // missing account identity, not another discovery and GetAuthStatus.
        let identity_target = if refresh_identity {
            value["port"].as_u64().and_then(|port| u16::try_from(port).ok())
                .zip(value["csrfCandidate"].as_str().map(str::to_owned))
        } else { None };
        publisher.send_replace(Some(value));
        if terminal { break; }
        if let Some((port, csrf)) = identity_target {
            let framed = host.account_scope.lock().await.as_ref()
                .filter(|(id, _, _)| *id == generation)
                .map(|(_, _, framed)| framed.clone());
            if let Some(framed) = framed {
                let identity = agy_hub_rpc::account_identity(port, framed, &csrf).await;
                if completion.borrow().is_some() || *host.shutdown.borrow() { continue; }
                if !keep_observing(&host, generation, &publisher).await { break; }
                let stamp = scope.as_ref().and_then(AccountScope::live_token_stamp);
                if stamp != last_stamp {
                    last_stamp = stamp;
                    last_confirmed_auth = None;
                    continue;
                }
                if let Some(identity) = identity {
                    if let Some(ref mut cached) = last_confirmed_auth {
                        cached.identity = json!(identity);
                    }
                    publisher.send_modify(|snapshot| {
                        if let Some(snapshot) = snapshot {
                            snapshot["accountIdentity"] = json!(identity);
                        }
                    });
                }
            }
        }
        if last_ready_csrf.is_some() {
            csrf_missing_probes = 0;
        } else {
            csrf_missing_probes = csrf_missing_probes.saturating_add(1);
        }
        if rpc_ready {
            rpc_unready_probes = 0;
        } else if last_ready_csrf.is_some() {
            rpc_unready_probes = rpc_unready_probes.saturating_add(1);
        }
        if auth_known {
            auth_unknown_probes = 0;
        } else if rpc_ready {
            auth_unknown_probes = auth_unknown_probes.saturating_add(1);
        }
        let interval = if last_ready_csrf.is_none() {
            match csrf_missing_probes {
                1..=25 => Duration::from_millis(80),
                26..=50 => Duration::from_millis(250),
                51..=80 => Duration::from_secs(1),
                _ => Duration::from_secs(5),
            }
        } else if !rpc_ready {
            match rpc_unready_probes {
                1..=10 => Duration::from_millis(300),
                11..=20 => Duration::from_secs(1),
                _ => Duration::from_secs(5),
            }
        } else if !auth_known {
            match auth_unknown_probes {
                1..=6 => Duration::from_millis(200),
                7..=10 => Duration::from_millis(400),
                11..=14 => Duration::from_millis(800),
                _ => Duration::from_secs(3),
            }
        } else {
            Duration::from_secs(30)
        };
        let step_cap = if interval >= Duration::from_secs(5) {
            Duration::from_secs(5)
        } else {
            interval
        };
        let deadline = tokio::time::Instant::now() + interval;
        loop {
            let now = tokio::time::Instant::now();
            if now >= deadline { break; }
            let step = (deadline - now).min(step_cap);
            tokio::select! {
                _ = async { let _ = completion.wait_for(Option::is_some).await; } => break,
                _ = host.auth_notify.notified() => {
                    last_confirmed_auth = None;
                    last_stamp = scope.as_ref().and_then(AccountScope::live_token_stamp);
                    break;
                }
                _ = tokio::time::sleep(step) => {
                    if !keep_observing(&host, generation, &publisher).await { return; }
                    if last_ready_csrf.is_some() {
                        if let Some(ref scope) = scope {
                            let current_stamp = scope.live_token_stamp();
                            if current_stamp != last_stamp {
                                last_stamp = current_stamp;
                                last_confirmed_auth = None;
                                break;
                            }
                        }
                    }
                }
                _ = crate::wait_for_shutdown(host.shutdown.clone()) => return,
            }
        }
    }
}

async fn keep_observing(host: &Host, generation: u64, publisher: &watch::Sender<Option<Value>>) -> bool {
    let mut observation = host.observation.lock().await;
    if !observation.as_ref().is_some_and(|current| current.generation == generation) {
        return false;
    }
    if publisher.receiver_count() == 1 {
        // Only the receiver cached in Host remains. Serialize with new subscriptions.
        *observation = None;
        return false;
    }
    true
}

async fn accounts(State(host): State<Host>, Json(request): Json<agy_hub_accounts::Request>) -> Response {
    let generation = request.generation;
    let reading = request.action == "state";
    let result = tokio::spawn(async move {
        let _operation = host.operations.lock().await;
        let _auth = request.replaces_live().then(|| host.auth_operation.try_lock()).transpose()
            .map_err(|_| "agy_saved_accounts_hub_unavailable")?;
        if *host.shutdown.borrow() { return Err("agy_saved_accounts_hub_unavailable"); }
        let status = host.manager.status().await.filter(|s| s.generation == generation)
            .ok_or_else(|| "agy_saved_accounts_hub_unavailable")?;
        let scope = host.account_scope.lock().await.as_ref()
            .filter(|(id, _, _)| *id == generation).map(|(_, scope, _)| scope.clone())
            .ok_or_else(|| "agy_saved_accounts_hub_unavailable")?;
        let replace = request.replaces_live() && !request.prepare_only;
        if replace {
            if !matches!(status.phase, HubPhase::Stopped | HubPhase::Exited(_)) {
                return Err("agy_saved_accounts_hub_unavailable");
            }
        } else if status.phase != HubPhase::Starting {
            return Err("agy_saved_accounts_hub_unavailable");
        }
        let directory = host.directory.clone();
        tokio::task::spawn_blocking(move || {
            let _lease = if replace {
                let lease = HubLease::acquire(&directory).map_err(|_| "agy_saved_accounts_interrupted")?;
                if PrivateHubImage::has_active_marker(&directory).map_err(|_| "agy_saved_accounts_interrupted")? {
                    return Err("agy_saved_accounts_interrupted");
                }
                Some(lease)
            } else { None };
            agy_hub_accounts::execute(&scope, &request)
                .map_err(|error| agy_hub_accounts::state_storage_error(error.kind()))
        }).await.map_err(|_| "agy_saved_accounts_interrupted")?
    }).await;
    match result {
        Ok(Ok(value)) => reply(StatusCode::OK, json!({"success":true,"generation":generation,"result":value})),
        Ok(Err(code)) if reading => failure(StatusCode::CONFLICT, code),
        Err(_) if reading => failure(StatusCode::CONFLICT, "agy_saved_accounts_interrupted"),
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
        Ok((diagnostic, lines, oversized, recent)) => reply(StatusCode::OK, json!({
            "success": true, "generation": request.generation,
            "diagnostic": diagnostic.map(|v| format!("{v:?}")),
            "outputLines": lines, "oversizedLines": oversized,
            "recentDiagnostics": recent.iter().map(|v| format!("{v:?}")).collect::<Vec<_>>()
        })),
        Err(_) => failure(StatusCode::CONFLICT, "Hub generation changed"),
    }
}

async fn begin_login(State(host): State<Host>, Json(request): Json<Generation>) -> Response {
    let Ok(_admission) = host.auth_operation.try_lock() else {
        return failure(StatusCode::CONFLICT, "Hub authentication operation already active");
    };
    match host.manager.begin_login(request.generation).await {
        Ok(attempt) => reply(StatusCode::OK, json!({
            "success": true, "generation": request.generation, "attempt": attempt
        })),
        Err(_) => failure(StatusCode::CONFLICT, "Hub login binding changed"),
    }
}

async fn login_url(State(host): State<Host>, Json(request): Json<LoginAttempt>) -> Response {
    match host.manager.take_login_url(request.generation, request.attempt, request.wait.then_some(Duration::from_secs(8))).await {
        Ok(url) => reply(StatusCode::OK, json!({
            "success": true, "generation": request.generation, "attempt": request.attempt, "url": url
        })),
        Err(_) => failure(StatusCode::CONFLICT, "Hub generation changed"),
    }
}

#[derive(Clone, Copy, Deserialize)]
#[serde(rename_all = "snake_case")]
enum AuthAction {
    Login,
    Logout,
}

#[derive(Clone, Copy, Deserialize)]
struct AuthQuery {
    generation: u64,
    action: AuthAction,
}

// Only native authentication observations can confirm a pending Login.
// An initially unknown identity must not be mistaken for an account change.
async fn manage_auth(State(host): State<Host>, Query(query): Query<AuthQuery>, ws: WebSocketUpgrade) -> Response {
    upgrade_auth(host,query,ws)
}

pub(crate) async fn session_auth_stream(profile:&str,runtime_id:Option<&str>,action:&str,expected_generation:Option<u64>,ws:WebSocketUpgrade)->Response{
    let action=match action{"login"=>AuthAction::Login,"logout"=>AuthAction::Logout,_=>return failure(StatusCode::BAD_REQUEST,"Invalid AGY authentication operation")};
    let hosts=ACTIVE_HOSTS.get().and_then(|slot|slot.read().ok().map(|g|g.clone())).unwrap_or_default();
    let mut selected=None;
    for host in hosts{
        if let Some(endpoint)=host.live_endpoint(None,Some(profile)).await{
            if runtime_id.is_some_and(|wanted|wanted!=endpoint.runtime_id){continue;}
            if selected.is_some(){return failure(StatusCode::CONFLICT,"AGY authentication runtime is ambiguous");}
            selected=Some((host,endpoint.generation));
        }
    }
    let Some((host,generation))=selected else{return failure(StatusCode::SERVICE_UNAVAILABLE,"AGY authentication runtime unavailable")};
    if expected_generation.is_some_and(|expected|expected!=generation){return failure(StatusCode::CONFLICT,"AGY authentication generation changed")};
    upgrade_auth(host,AuthQuery{generation,action},ws)
}

fn upgrade_auth(host:Host,query:AuthQuery,ws:WebSocketUpgrade)->Response{
    if *host.shutdown.borrow() { return StatusCode::SERVICE_UNAVAILABLE.into_response(); }
    ws.max_message_size(WS_MAX_MESSAGE).max_frame_size(WS_MAX_MESSAGE).on_upgrade(move |mut socket| async move {
        let result = host.run_auth(query, &mut socket).await;
        let body = match result {
            Ok(value) => json!({"type":"result","success":true,"generation":query.generation,"response":value}),
            Err(error) => json!({"type":"result","success":false,"generation":query.generation,"error":error}),
        };
        let _ = tokio::time::timeout(WS_SEND_TIMEOUT, async {
            socket.send(Message::Text(body.to_string().into())).await?;
            socket.send(Message::Close(None)).await
        }).await;
    })
}

impl Host {
    async fn run_auth(&self, query: AuthQuery, socket: &mut WebSocket) -> Result<Value, &'static str> {
        let _admission = self.auth_operation.try_lock().map_err(|_| "Hub authentication operation already active")?;
        let generation = query.generation;
        let mut completion = self.manager.completion(generation).await.ok_or("Hub generation changed")?;
        let mut stop = self.manager.stop_signal(generation).await.ok_or("Hub generation changed")?;
        let status = self.manager.status().await.filter(|status| status.generation == generation)
            .ok_or("Hub generation changed")?;
        let framed = self.account_scope.lock().await.as_ref()
            .filter(|(id, _, _)| *id == generation)
            .map(|(_, _, framed)| framed.clone()).ok_or("Hub authentication scope missing")?;
        let (csrf, _) = self.manager.probe(generation).await.map_err(|_| "Hub generation changed")?
            .ok_or("Hub RPC is not ready")?;

        if *self.shutdown.borrow() { return Err("Bridge stopping"); }
        if *stop.borrow() || completion.borrow().is_some() { return Err("Hub stopped during authentication"); }
        let login = matches!(query.action, AuthAction::Login);
        let attempt = if login {
            Some(self.manager.begin_login(generation).await.map_err(|_| "Hub login binding changed")?)
        } else { None };
        let rpc = async {
            if login {
                agy_hub_rpc::login(status.port, framed.clone(), &csrf).await
            } else {
                agy_hub_rpc::logout(status.port, framed.clone(), &csrf).await
            }
        };
        tokio::pin!(rpc);
        let url = async {
            match attempt {
                Some(attempt) => self.manager.take_login_url(generation, attempt, Some(Duration::from_secs(120))).await,
                None => std::future::pending().await,
            }
        };
        tokio::pin!(url);
        let mut url_sent = false;
        let mut ping = tokio::time::interval(WS_PING_INTERVAL);
        ping.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
        ping.tick().await;
        loop {
            tokio::select! {
                result = &mut rpc => {
                    let result = result.map_err(|_| "Hub native authentication RPC did not complete");
                    if *stop.borrow() || completion.borrow().is_some() { return Err("Hub stopped during authentication"); }
                    self.auth_notify.notify_one();
                    return result;
                }
                message = &mut url, if !url_sent => {
                    url_sent = true;
                    if let Ok(Some(url)) = message {
                        let body = json!({"type":"url","generation":generation,"url":url});
                        if !matches!(tokio::time::timeout(WS_SEND_TIMEOUT,
                            socket.send(Message::Text(body.to_string().into()))).await, Ok(Ok(()))) { break; }
                    }
                }
                _ = ping.tick() => {
                    if !matches!(tokio::time::timeout(WS_SEND_TIMEOUT,
                        socket.send(Message::Ping(axum::body::Bytes::new()))).await, Ok(Ok(()))) { break; }
                }
                _ = async { let _ = completion.wait_for(Option::is_some).await; } => return Err("Hub stopped during authentication"),
                _ = async { let _ = stop.wait_for(|stopping| *stopping).await; } => return Err("Hub stopped during authentication"),
                _ = crate::wait_for_shutdown(self.shutdown.clone()) => return Err("Bridge stopping"),
                incoming = socket.recv() => {
                    if matches!(incoming, None | Some(Ok(Message::Close(_))) | Some(Err(_))) { break; }
                }
            }
        }
        let running = !*stop.borrow() && completion.borrow().is_none();
        if login && running {
            tokio::select! {
                _ = agy_hub_rpc::cancel_login(status.port, framed.clone(), &csrf) => {},
                _ = async { let _ = stop.wait_for(|stopping| *stopping).await; } => {},
                _ = async { let _ = completion.wait_for(Option::is_some).await; } => {},
            }
            self.auth_notify.notify_one();
        }
        Err("Hub authentication connection closed")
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
        let framed = agy_hub_rpc::header(&self.token)?;
        let status=host.manager.start(self.plan.clone(),lease,image,None,None,self.plan.cwd.clone()).await?;
        *host.account_scope.lock().await=Some((status.generation,self.scope.clone(),framed));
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
        let _auth = request.replaces_live().then(|| host.auth_operation.try_lock()).transpose()
            .map_err(|_| io::Error::other("Hub authentication operation already active"))?;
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
        if !request.replaces_live() || value["success"]!=true || value["requiresRestart"]==false {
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
    let host=Host{manager:Arc::new(HubManager::new(core)?),directory:Arc::new(directory),guest_scope:None,
        operations:Arc::new(Mutex::new(())),account_scope:Arc::new(Mutex::new(None)),
        store_reservation:Arc::new(Mutex::new(None)),
        observation:Arc::new(Mutex::new(None)),auth_operation:Arc::new(Mutex::new(())),auth_notify:Arc::new(Notify::new()),shutdown};
    let (lease,image)=deployment.prepare().await?;
    if *host.shutdown.borrow(){return Err(io::Error::other("Bridge stopping"));}
    deployment.start(&host,lease,image).await?;
    register_active_hosts(vec![host.clone()]);
    let stopping=host.clone();
    let cleanup=tokio::spawn(async move {
        crate::wait_for_shutdown(stopping.shutdown.clone()).await;
        let _operation=stopping.operations.lock().await;
        stopping.manager.shutdown().await
    });
    Ok((Router::new()
        .route("/api/agy/hub/status",get(status))
        .route("/api/agy/hub/probe",post(probe))
        .route("/api/agy/hub/watch",get(watch_hub))
        .route("/api/agy/hub/auth",get(manage_auth))
        .route("/api/agy/hub/begin-login",post(begin_login))
        .route("/api/agy/hub/login-url",post(login_url))
        .route("/api/agy/hub/accounts",post(remote_accounts))
        .route("/api/agy/hub/archive/export",post(remote_export))
        .layer(axum::Extension(deployment))
        .layer(DefaultBodyLimit::max(256*1024)).with_state(host),cleanup))
}

fn local_routes<S: Clone + Send + Sync + 'static>(host: Host, prefix: &str) -> Router<S> {
    Router::new()
        .route(&format!("{prefix}/bind"), post(bind))
        .route(&format!("{prefix}/binding"), post(binding))
        .route(&format!("{prefix}/stop"), post(stop))
        .route(&format!("{prefix}/status"), get(status))
        .route(&format!("{prefix}/probe"), post(probe))
        .route(&format!("{prefix}/watch"), get(watch_hub))
        .route(&format!("{prefix}/auth"), get(manage_auth))
        .route(&format!("{prefix}/begin-login"), post(begin_login))
        .route(&format!("{prefix}/login-url"), post(login_url))
        .route(&format!("{prefix}/diagnostics"), post(diagnostics))
        .route(&format!("{prefix}/accounts"), post(accounts))
        .route(&format!("{prefix}/reserve-store"), post(reserve_store))
        .route(&format!("{prefix}/release-store"), post(release_store))
        .layer(DefaultBodyLimit::max(256 * 1024))
        .with_state(host)
}

#[derive(Clone)]
pub(crate) struct LocalInventory {
    hosts: Vec<Host>,
}

impl Host {
    fn runtime_id(&self) -> String {
        self.guest_scope
            .as_ref()
            .map(|id| format!("app:linux:{id}"))
            .unwrap_or_else(|| "app:termux".to_owned())
    }

    fn residency_key(&self) -> Option<crate::session_runtime::residency::Key> {
        let _op = self.operations.try_lock().ok()?;
        let _auth = self.auth_operation.try_lock().ok()?;
        let reservation = self.store_reservation.try_lock().ok()?;
        if reservation.is_some() {
            return None;
        }
        let _scope = self.account_scope.try_lock().ok()?;
        let status = self.manager.try_status()?;
        if status.phase != HubPhase::Starting {
            return None;
        }
        Some(crate::session_runtime::residency::Key {
            provider: crate::session_runtime::types::ProviderId::Agy,
            runtime: self.runtime_id(),
            generation: status.generation.to_string(),
        })
    }

    async fn reap_if_idle(
        &self,
        expected_generation: Option<&str>,
        expected_profile: Option<&str>,
        idle_after: Duration,
        store: Option<&crate::session_runtime::store::SessionStore>,
    ) -> bool {
        let Ok(_op) = self.operations.try_lock() else {
            return false;
        };
        let Ok(_auth) = self.auth_operation.try_lock() else {
            return false;
        };
        let Ok(reservation) = self.store_reservation.try_lock() else {
            return false;
        };
        if reservation.is_some() {
            return false;
        }
        let Ok(_scope) = self.account_scope.try_lock() else {
            return false;
        };
        let runtime_id = self.runtime_id();
        if store.is_some_and(|s| s.runtime_has_active_work(crate::session_runtime::types::ProviderId::Agy, &runtime_id)) {
            return false;
        }
        let Some(status) = self.manager.try_status_if_idle(idle_after) else {
            return false;
        };
        if status.phase != HubPhase::Starting {
            return false;
        }
        if let Some(expected) = expected_generation {
            if status.generation.to_string() != expected {
                return false;
            }
        }
        if expected_profile.is_some_and(|profile| !_scope.as_ref().is_some_and(|(generation, scope, _)| *generation == status.generation && scope.profile() == profile)) {
            return false;
        }
        drop(_scope);
        drop(reservation);
        self.manager.stop(status.generation).await.is_ok()
    }
}

impl LocalInventory {
    pub(crate) fn has_live(&self) -> bool {
        self.hosts.iter().any(|host| {
            host.operations.try_lock().is_err()
                || host.auth_operation.try_lock().is_err()
                || host.manager.try_status().is_some_and(|s| s.phase == HubPhase::Starting)
        })
    }

    pub(crate) fn residency_keys(&self) -> Vec<crate::session_runtime::residency::Key> {
        self.hosts.iter().filter_map(Host::residency_key).collect()
    }

    pub(crate) async fn reap_resident(
        &self,
        runtime: &str,
        generation: &str,
        profile: Option<&str>,
        idle_after: Duration,
        store: Option<&crate::session_runtime::store::SessionStore>,
    ) -> bool {
        for host in &self.hosts {
            if host.runtime_id() == runtime {
                return host.reap_if_idle(Some(generation), profile, idle_after, store).await;
            }
        }
        false
    }

    pub(crate) async fn reap_idle(
        &self,
        idle_after: Duration,
        store: Option<&crate::session_runtime::store::SessionStore>,
    ) -> usize {
        let mut stopped = 0usize;
        for host in &self.hosts {
            if host.reap_if_idle(None, None, idle_after, store).await {
                stopped += 1;
            }
        }
        stopped
    }

    async fn stop_all(&self) -> io::Result<()> {
        futures_util::future::join_all(self.hosts.iter().map(|host| async move {
            let _operation = host.operations.lock().await;
            host.manager.shutdown().await
        })).await.into_iter().collect::<io::Result<Vec<_>>>().map(|_| ())
    }

    pub(crate) async fn snapshot(&self) -> Value {
        let rows = futures_util::future::join_all(self.hosts.iter().cloned().map(|host| async move {
            let runtime_id = host.guest_scope.as_ref().map(|id| format!("app:linux:{id}"))
                .unwrap_or_else(|| "app:termux".to_owned());
            let mut body = match host.operations.try_lock() {
                Ok(_operation) => host.manager.status().await.map(snapshot)
                    .unwrap_or_else(|| json!({"success": true, "bound": false, "phase": "stopped", "rpcReady": false})),
                Err(_) => json!({"success": true, "bound": true, "phase": "starting", "rpcReady": false}),
            };
            body["runtimeId"] = json!(runtime_id);
            if let Some(profile) = body["generation"].as_u64().and_then(|generation| {
                host.account_scope.try_lock().ok()?.as_ref().filter(|(owner, _, _)| *owner == generation).map(|(_, scope, _)| scope.profile().to_owned())
            }) { body["profile"] = json!(profile); }
            body
        })).await;
        let active: Vec<Value> = rows.into_iter().filter(|row| {
            row["bound"] == true || row["runtimeId"] == "app:termux"
        }).collect();
        json!(active)
    }
}

async fn stop_all(State(inventory): State<LocalInventory>) -> Response {
    match tokio::spawn(async move { inventory.stop_all().await }).await {
        Ok(Ok(())) => reply(StatusCode::OK, json!({"success": true})),
        Ok(Err(error)) => failure(StatusCode::CONFLICT, &format!("Hub stop failed: {error}")),
        Err(_) => failure(StatusCode::INTERNAL_SERVER_ERROR, "Hub stop task aborted"),
    }
}

pub(crate) fn routes<S: Clone + Send + Sync + 'static>(
    core: PathBuf, directory: PathBuf, shutdown: watch::Receiver<bool>,
) -> io::Result<(Router<S>, LocalInventory, tokio::task::JoinHandle<io::Result<()>>)> {
    // Each guest has its own supervisor, account scope, image and store lock.
    // Preserve the Termux directory and route for the existing installation.
    let base = directory.parent().ok_or_else(|| io::Error::other("Missing app directory"))?;
    let mut hosts = Vec::new();
    let mut router = Router::new();
    for scope in [None, Some("agclio-ubuntu-26-04"), Some("agclio-debian-13"),
        Some("agclio-fedora-44"), Some("agclio-rocky-10")] {
        let owner = scope.map(|id| base.join(format!("agy-hub-preview-{id}"))).unwrap_or_else(|| directory.clone());
        let host = Host {
            manager: Arc::new(HubManager::new(core.clone())?),
            directory: Arc::new(owner), guest_scope: scope.map(str::to_owned),
            operations: Arc::new(Mutex::new(())), account_scope: Arc::new(Mutex::new(None)),
            store_reservation: Arc::new(Mutex::new(None)),
            observation: Arc::new(Mutex::new(None)), auth_operation: Arc::new(Mutex::new(())), auth_notify: Arc::new(Notify::new()), shutdown: shutdown.clone(),
        };
        let prefix = scope.map(|id| format!("/api/local/agy/hub/{id}"))
            .unwrap_or_else(|| "/api/local/agy/hub".to_owned());
        router = router.merge(local_routes(host.clone(), &prefix));
        hosts.push(host);
    }
    let inventory = LocalInventory { hosts };
    register_active_hosts(inventory.hosts.clone());
    router = router.merge(Router::new()
        .route("/api/local/agy/hub/stop-all", post(stop_all))
        .with_state(inventory.clone()));
    let owner = inventory.clone();
    let cleanup = tokio::spawn(async move {
        crate::wait_for_shutdown(shutdown).await;
        owner.stop_all().await
    });
    Ok((router, inventory, cleanup))
}

#[cfg(test)]
mod observation_tests {
    use super::*;

    #[test]
    fn derives_profile_from_real_native_home() {
        use std::path::Path;
        let host = Path::new("/data/user/0/agclio/files/agy-hub-preview");
        let home = |path: &str| Path::new("/data/user/0/agclio/files").join(path);
        assert_eq!(managed_account_profile(host, &home("agent-data/profiles/work/agy-home"), true).unwrap(), "work");
        assert_eq!(managed_account_profile(host, &home("home"), false).unwrap(), "default");
        assert!(managed_account_profile(host, Path::new("/wrong/agent-data/profiles/work/agy-home"), true).is_err());
        assert!(managed_account_profile(host, &home("agent-data/profiles/Work/agy-home"), true).is_err());
        assert!(managed_account_profile(host, &home("home"), true).is_err());
        assert!(managed_account_profile(host, &home("agent-data/profiles/work/agy-home"), false).is_err());
    }

    #[test]
    fn native_health_preserves_transient_binding_without_inventing_rpc_success() {
        let mut last = None;
        let mut failures = 0;
        let pending = json!({"rpcReady": false});
        assert_eq!(observation_health_phase(&pending, &mut last, &mut failures, false), "starting");
        assert_eq!(observation_health_phase(&pending, &mut last, &mut failures, true), "unreachable");
        let ready = json!({"rpcReady": true, "csrfCandidate": "one"});
        assert_eq!(observation_health_phase(&ready, &mut last, &mut failures, true), "ready");
        let lost = json!({"rpcReady": false, "csrfCandidate": "one"});
        assert_eq!(observation_health_phase(&lost, &mut last, &mut failures, true), "recovering");
        assert_eq!(observation_health_phase(&lost, &mut last, &mut failures, true), "recovering");
        assert_eq!(observation_health_phase(&lost, &mut last, &mut failures, true), "unreachable");
        assert_eq!(observation_health_phase(&ready, &mut last, &mut failures, true), "ready");
        let changed = json!({"rpcReady": false, "csrfCandidate": "two"});
        assert_eq!(observation_health_phase(&changed, &mut last, &mut failures, true), "unreachable");
    }

    #[tokio::test]
    async fn startup_observation_is_retained_until_a_native_result() {
        let (publisher, snapshots) = watch::channel(None);
        let startup = tokio::spawn(retain_startup_observation(snapshots));
        publisher.send_replace(Some(json!({"phase":"starting","rpcReady":false})));
        tokio::task::yield_now().await;
        assert!(!startup.is_finished());
        assert_eq!(publisher.receiver_count(), 1);
        publisher.send_replace(Some(json!({"phase":"starting","rpcReady":true})));
        tokio::task::yield_now().await;
        assert!(!startup.is_finished());
        publisher.send_replace(Some(json!({"phase":"starting","rpcReady":true,"loggedIn":true})));
        tokio::time::timeout(Duration::from_secs(1), startup).await.unwrap().unwrap();
        assert_eq!(publisher.receiver_count(), 0);
    }

    #[tokio::test]
    async fn hub_subscribers_share_the_same_observation_and_release_it_when_idle() {
        let directory = tempfile::tempdir().unwrap();
        let (_shutdown, shutdown) = watch::channel(false);
        let (publisher, snapshots) = watch::channel(None);
        let host = Host {
            manager: Arc::new(HubManager::new(std::env::current_exe().unwrap()).unwrap()),
            directory: Arc::new(directory.path().to_path_buf()),
            guest_scope: None,
            operations: Arc::new(Mutex::new(())),
            account_scope: Arc::new(Mutex::new(None)),
            store_reservation: Arc::new(Mutex::new(None)),
            observation: Arc::new(Mutex::new(Some(HubObservation { generation: 7, snapshots }))),
            auth_operation: Arc::new(Mutex::new(())),
            auth_notify: Arc::new(Notify::new()),
            shutdown,
        };

        let mut first = host.observe(7).await.unwrap();
        assert!(host.observe(6).await.is_none());
        let native = json!({"loggedIn":true,"accountIdentity":"one"});
        publisher.send_replace(Some(native.clone()));
        let second = host.observe(7).await.unwrap();
        assert!(first.has_changed().unwrap());
        assert_eq!(first.borrow_and_update().as_ref(), Some(&native));
        assert_eq!(second.borrow().as_ref(), Some(&native));

        drop(first);
        assert!(keep_observing(&host, 7, &publisher).await);
        drop(second);
        assert!(!keep_observing(&host, 7, &publisher).await);
        assert!(host.observation.lock().await.is_none());
    }
}

#[cfg(test)]
mod reaper_guard_tests {
    use super::*;

    #[tokio::test]
    async fn busy_locks_prevent_residency_key_and_reap() {
        let directory = tempfile::tempdir().unwrap();
        let (_shutdown, shutdown) = watch::channel(false);
        let host = Host {
            manager: Arc::new(HubManager::new(std::env::current_exe().unwrap()).unwrap()),
            directory: Arc::new(directory.path().to_path_buf()),
            guest_scope: Some("debian".into()),
            operations: Arc::new(Mutex::new(())),
            account_scope: Arc::new(Mutex::new(None)),
            store_reservation: Arc::new(Mutex::new(None)),
            observation: Arc::new(Mutex::new(None)),
            auth_operation: Arc::new(Mutex::new(())),
            auth_notify: Arc::new(Notify::new()),
            shutdown,
        };
        assert_eq!(host.runtime_id(), "app:linux:debian");
        let _auth_guard = host.auth_operation.lock().await;
        assert!(host.residency_key().is_none());
        assert!(!host.reap_if_idle(None, None, Duration::ZERO, None).await);
    }
}
