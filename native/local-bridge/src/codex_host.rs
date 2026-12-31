//! Codex children share the Android host and have independent instance lifecycles.
use crate::{codex_stdio::{self, Codex, LaunchPlan}, session_runtime::{host_requests::HostRequests, store::SessionStore}};
use axum::{
    extract::{Request, State},
    http::StatusCode,
    middleware::{self, Next},
    response::{IntoResponse, Response},
    routing::{get, post},
    Json, Router,
};
use serde::Deserialize;
use serde_json::{json, Value};
use std::{collections::BTreeMap, io, path::PathBuf, sync::{Arc, RwLock}};
use tokio::sync::{Mutex, OwnedMutexGuard, watch};

const LEGACY_INSTANCE: &str = "";

#[derive(Default)]
struct Instance {
    child: RwLock<Option<Codex>>,
    operation: Arc<Mutex<()>>,
}

impl Instance {
    fn current(&self) -> Option<Codex> {
        self.child.read().unwrap().clone()
    }

    async fn retire(&self, expected: Option<u64>) -> io::Result<()> {
        let current = self.current();
        if let Some(generation) = expected {
            if current.as_ref().map(Codex::generation) != Some(generation) {
                return Err(stale_binding());
            }
        }
        if let Some(child) = current {
            child.stop().await?;
            self.child.write().unwrap().take();
        }
        Ok(())
    }
}

fn stale_binding() -> io::Error {
    io::Error::new(io::ErrorKind::InvalidInput, "Codex binding changed; reconnect before retrying")
}

#[derive(Clone)]
pub(crate) struct Host {
    core: Arc<str>,
    video: Option<codex_stdio::VideoMcp>,
    instances: Arc<RwLock<BTreeMap<String, Arc<Instance>>>>,
    shutdown: watch::Receiver<bool>,
    host_requests: Arc<std::sync::OnceLock<(HostRequests, SessionStore)>>,
}

impl Host {
    pub(crate) fn attach_host_requests(&self, broker: HostRequests, owners: SessionStore) {
        let _ = self.host_requests.set((broker, owners));
    }

    fn instance(&self, id: &str) -> io::Result<Arc<Instance>> {
        let mut instances = self.instances.write().unwrap();
        if *self.shutdown.borrow() {
            return Err(io::Error::other("Bridge is stopping"));
        }
        instances.retain(|_, instance| Arc::strong_count(instance) > 1 ||
            instance.current().is_some() || Arc::strong_count(&instance.operation) > 1);
        if let Some(instance) = instances.get(id) {
            return Ok(instance.clone());
        }
        Ok(instances.entry(id.to_owned()).or_default().clone())
    }

    fn by_generation(&self, generation: u64) -> Option<(Arc<Instance>, Codex)> {
        self.instances.read().unwrap().values().find_map(|instance| {
            let child = instance.current().filter(|child| child.generation() == generation)?;
            Some((instance.clone(), child))
        })
    }

    /// Control reads and writes share the existing native instance lifecycle lock.
    /// Absence is dormant, not a new owner; a replacement generation or another
    /// profile is always a conflict. The caller must already have verified its
    /// saved session owner before treating dormancy as a deferred preference.
    pub(crate) async fn lock_controls(&self, runtime: &str, generation: u64, profile: &str)
        -> io::Result<(OwnedMutexGuard<()>, bool)>
    {
        let instance = self.instance(runtime)?;
        let guard = instance.operation.clone().lock_owned().await;
        if *self.shutdown.borrow() {
            return Err(io::Error::other("Bridge is stopping"));
        }
        if self.by_generation(generation).is_some_and(|(slot,_)|!Arc::ptr_eq(&slot,&instance)) {
            return Err(stale_binding());
        }
        let live = match instance.current() {
            None => false,
            Some(child) if child.generation() == generation && child.profile() == profile => child.is_running_fast(),
            Some(_) => return Err(stale_binding()),
        };
        Ok((guard, live))
    }

    async fn bind(&self, id: &str, plan: LaunchPlan, restart: bool) -> io::Result<Value> {
        let instance = self.instance(id)?;
        let _operation = instance.operation.lock().await;
        if *self.shutdown.borrow() {
            return Err(io::Error::other("Bridge is stopping"));
        }
        if let Some(current) = instance.current() {
            let same_execution = plan.execution_id().is_some()
                && plan.execution_id() == current.execution_id();
            if current.profile() != plan.profile() && (same_execution || current.running().await) {
                return Err(io::Error::new(io::ErrorKind::AlreadyExists,
                    "Codex runtime is already bound to a different storage profile"));
            }
            if same_execution || (!restart && current.running().await) {
                if let Some(id) = plan.execution_id().filter(|id| Some(*id) != current.execution_id()) {
                    crate::runtime_stdio::seal_unused_execution(std::path::Path::new(self.core.as_ref()), id).await?;
                }
                if current.running().await {
                    return Ok(current.binding());
                }
                return Err(io::Error::new(io::ErrorKind::AlreadyExists,
                    "Codex instance already exists; reconnect or explicitly restart"));
            }
        }
        instance.retire(None).await?;
        let (stop, _) = watch::channel(false);
        let mut codex = Codex::start(&self.core, plan, stop).await?;
        codex.video = self.video.clone();
        if *self.shutdown.borrow() {
            codex.stop().await?;
            return Err(io::Error::other("Bridge is stopping"));
        }
        if let Some((broker, owners)) = self.host_requests.get() {
            codex.attach_phone_host(id, broker, owners);
        }
        let result = codex.binding();
        *instance.child.write().unwrap() = Some(codex);
        Ok(result)
    }

    async fn binding(&self, id: &str) -> Value {
        let instance = self.instances.read().unwrap().get(id).cloned();
        if let Some(instance) = instance {
            let _operation = instance.operation.lock().await;
            if let Some(child) = instance.current() {
                if child.running().await { return child.binding(); }
            }
        }
        json!({"success": true, "bound": false})
    }

    async fn stop(&self, generation: u64) -> io::Result<()> {
        let (instance, _) = self.by_generation(generation).ok_or_else(stale_binding)?;
        let _operation = instance.operation.lock().await;
        instance.retire(Some(generation)).await
    }

    async fn stop_idle(&self, generation: u64) -> io::Result<bool> {
        let (instance, _) = self.by_generation(generation).ok_or_else(stale_binding)?;
        let _operation = instance.operation.lock().await;
        let child = instance.current().filter(|it| it.generation() == generation)
            .ok_or_else(stale_binding)?;
        if !child.stop_if_idle().await? {
            return Ok(false);
        }
        instance.child.write().unwrap().take();
        Ok(true)
    }

    async fn stop_runtime(&self, id: &str) -> io::Result<()> {
        let instance = self.instances.read().unwrap().get(id).cloned();
        if let Some(instance) = instance {
            let _operation = instance.operation.lock().await;
            instance.retire(None).await?;
        }
        Ok(())
    }

    pub(crate) fn active_count(&self) -> usize {
        self.instances
            .read()
            .unwrap_or_else(|e| e.into_inner())
            .values()
            .filter(|inst| inst.current().is_some_and(|c| c.is_running_fast()))
            .count()
    }

    pub(crate) fn residency_keys(&self,profile:&str)->Vec<crate::session_runtime::residency::Key>{
        self.instances.read().unwrap().iter().filter_map(|(id,slot)|{let child=slot.current()?;if !child.is_running_fast()||child.profile()!=profile{return None}Some(crate::session_runtime::residency::Key{provider:crate::session_runtime::types::ProviderId::Codex,runtime:id.clone(),generation:child.generation().to_string()})}).collect()
    }
    pub(crate) async fn reap_resident(&self,runtime:&str,generation:&str,profile:Option<&str>)->bool{let Ok(g)=generation.parse::<u64>() else{return false};if self.runtime_for_generation(g).as_deref()!=Some(runtime)||profile.is_some_and(|p| !self.by_generation(g).is_some_and(|(_, child)| child.profile()==p)){return false}self.stop_idle(g).await.unwrap_or(false)}
    pub(crate) async fn reap_idle(&self, idle_after: std::time::Duration) -> usize {
        let instances: Vec<_> = self.instances.read().unwrap().values().cloned().collect();
        let mut stopped = 0usize;
        for instance in instances {
            let Ok(_operation) = instance.operation.try_lock() else {
                continue;
            };
            let Some(child) = instance.current() else {
                continue;
            };
            if child.stop_if_idle_for(idle_after).await.unwrap_or(false) {
                instance.child.write().unwrap().take();
                stopped += 1;
            }
        }
        stopped
    }

    pub(crate) async fn stop_all(&self) -> io::Result<()> {
        let instances: Vec<_> = self.instances.read().unwrap().values().cloned().collect();
        futures_util::future::join_all(instances.into_iter().map(|instance| async move {
            let _operation = instance.operation.lock().await;
            instance.retire(None).await
        })).await.into_iter().collect::<io::Result<Vec<_>>>().map(|_| ())
    }
}

fn outcome(result: io::Result<()>) -> (StatusCode, Json<Value>) {
    match result {
        Ok(()) => (StatusCode::OK, Json(json!({"success": true}))),
        Err(error) => (StatusCode::SERVICE_UNAVAILABLE,
            Json(json!({"success": false, "error": error.to_string()}))),
    }
}

#[derive(Deserialize)]
struct BindRequest {
    instance_id: Option<String>,
    #[serde(default)]
    restart: bool,
    #[serde(flatten)]
    plan: LaunchPlan,
}

async fn bind(State(host): State<Host>, Json(request): Json<BindRequest>) -> (StatusCode, Json<Value>) {
    if request.instance_id.as_deref().is_some_and(|id| id.is_empty() || id.len() > 96
        || !id.bytes().all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b':'))) {
        return (StatusCode::BAD_REQUEST, Json(json!({"success": false, "error": "Invalid Codex instance ID"})));
    }
    if !crate::services::storage::shared_profile(request.plan.profile()) {
        return (StatusCode::BAD_REQUEST, Json(json!({"success": false, "error": "Invalid Codex storage profile"})));
    }
    // A disconnected Android request must not cancel a partially started process.
    match tokio::spawn(async move {
        let execution_id = request.plan.execution_id().map(str::to_owned);
        let outcome = host.bind(request.instance_id.as_deref().unwrap_or(LEGACY_INSTANCE),
            request.plan, request.restart).await;
        if outcome.is_err() {
            if let Some(id) = execution_id {
                crate::runtime_stdio::seal_failed_unstarted(std::path::Path::new(host.core.as_ref()), &id).await;
            }
        }
        outcome
    }).await
        .unwrap_or_else(|_| Err(io::Error::other("Codex binding task stopped"))) {
        Ok(result) => (StatusCode::OK, Json(result)),
        Err(error) if error.kind() == io::ErrorKind::AlreadyExists =>
            (StatusCode::CONFLICT, Json(json!({"success": false, "error": error.to_string()}))),
        Err(error) => outcome(Err(error)),
    }
}

#[derive(Deserialize)]
struct BindingRequest {
    instance_id: String,
}

async fn binding(State(host): State<Host>, Json(request): Json<BindingRequest>) -> Json<Value> {
    Json(host.binding(&request.instance_id).await)
}

#[derive(Deserialize)]
struct StopRequest {
    generation: Option<u64>,
    instance_id: Option<String>,
}

#[derive(Deserialize)]
struct IdleStopRequest {
    generation: u64,
}

async fn stop_idle(State(host): State<Host>, Json(request): Json<IdleStopRequest>) -> (StatusCode, Json<Value>) {
    match tokio::spawn(async move { host.stop_idle(request.generation).await }).await
        .unwrap_or_else(|_| Err(io::Error::other("Codex idle cleanup task stopped"))) {
        Ok(stopped) => (StatusCode::OK, Json(json!({"success": true, "stopped": stopped}))),
        Err(error) if error.kind() == io::ErrorKind::InvalidInput =>
            (StatusCode::CONFLICT, Json(json!({"success": false, "error": error.to_string()}))),
        Err(error) => outcome(Err(error)),
    }
}

async fn stop_all(State(host): State<Host>) -> (StatusCode, Json<Value>) {
    outcome(tokio::spawn(async move { host.stop_all().await }).await
        .unwrap_or_else(|_| Err(io::Error::other("Codex stop task stopped"))))
}

async fn stop(State(host): State<Host>, Json(request): Json<StopRequest>) -> (StatusCode, Json<Value>) {
    let result = tokio::spawn(async move {
        match (request.generation, request.instance_id) {
            (Some(generation), None) => host.stop(generation).await,
            (None, Some(id)) => host.stop_runtime(&id).await,
            _ => Err(io::Error::new(io::ErrorKind::InvalidInput, "Missing Codex stop target")),
        }
    }).await.unwrap_or_else(|_| Err(io::Error::other("Codex stop task stopped")));
    if let Err(error) = &result {
        if error.kind() == io::ErrorKind::InvalidInput {
            return (StatusCode::CONFLICT, Json(json!({"success": false, "error": error.to_string()})));
        }
    }
    outcome(result)
}

impl Host {
    pub(crate) fn runtime_for_generation(&self, generation: u64) -> Option<String> {
        self.instances.read().unwrap().iter().find_map(|(id, slot)| {
            slot.current().filter(|child| child.generation() == generation && child.is_running_fast()).map(|_| id.clone())
        })
    }

    pub(crate) fn resolve(&self, generation: Option<u64>, instance_id: Option<&str>, profile: &str) -> io::Result<Codex> {
        if let Some(generation) = generation {
            let child = self.by_generation(generation).map(|(_, child)| child).ok_or_else(stale_binding)?;
            if child.profile() != profile || !child.is_running_fast() || instance_id.is_some_and(|id| self.runtime_for_generation(generation).as_deref() != Some(id)) { return Err(stale_binding()); }
            return Ok(child);
        }
        let key = instance_id.unwrap_or(LEGACY_INSTANCE);
        if let Some(child) = self
            .instances
            .read()
            .unwrap()
            .get(key)
            .and_then(|instance| instance.current())
        {
            if instance_id.is_some() || child.profile() == profile {
                return Ok(child);
            }
        }
        // An implicit route may use the unique active instance for this profile.
        if instance_id.is_none() {
            let guard = self.instances.read().unwrap();
            let mut active = guard.values().filter_map(|inst| inst.current())
                .filter(|child| child.profile() == profile);
            if let Some(first) = active.next() {
                if active.next().is_none() {
                    return Ok(first);
                }
            }
        }
        Err(io::Error::new(
            io::ErrorKind::NotFound,
            "Codex has no active runtime binding",
        ))
    }

    pub(crate) async fn snapshot(&self) -> Value {
        let slots: Vec<_> = self.instances.read().unwrap().iter()
            .map(|(id, instance)| (id.clone(), instance.clone())).collect();
        let instances: Vec<_> = futures_util::future::join_all(slots.into_iter().map(|(id, instance)| async move {
            if let Some(child) = instance.current() {
                let mut row = codex_stdio::codex_status(&child).await;
                row["instanceId"] = json!(id);
                 row["profile"] = json!(child.profile());
                Some(row)
            } else if instance.operation.try_lock().is_err() {
                // The native owner may still be starting before publishing its child.
                Some(json!({"instanceId": id, "bound": true, "phase": "unknown", "running": false}))
            } else {
                None
            }
        })).await.into_iter().flatten().collect();
        json!({"success": true, "instances": instances})
    }
}

async fn inventory(State(host): State<Host>) -> Json<Value> {
    Json(host.snapshot().await)
}

async fn select(State(host): State<Host>, mut request: Request, next: Next) -> Response {
    let current = if let Some(expected) = request.headers().get("x-agclio-codex-generation") {
        let selected = expected.to_str().ok().and_then(|value| value.parse::<u64>().ok())
            .and_then(|generation| host.by_generation(generation));
        if selected.is_none() {
            return (StatusCode::CONFLICT, Json(json!({
                "success": false, "error": "Codex binding changed; reconnect before retrying",
                "outcome": "notDispatched", "codex_unavailable": true
            }))).into_response();
        }
        selected.map(|(_, child)| child)
    } else {
        host.instances.read().unwrap().get(LEGACY_INSTANCE).and_then(|instance| instance.current())
    };
    if let Some(codex) = current {
        request.extensions_mut().insert(codex);
        return next.run(request).await;
    }
    if request.uri().path() == "/api/codex/status" {
        // Do not report an idle host while a bind/stop operation is in flight.
        let instance = host.instances.read().unwrap().get(LEGACY_INSTANCE).cloned();
        if instance.as_ref().is_some_and(|instance|
            instance.operation.try_lock().map_or(true, |_| instance.current().is_some())) {
            return (StatusCode::SERVICE_UNAVAILABLE, Json(json!({
                "success": false, "error": "Codex binding changed"
            }))).into_response();
        }
        return Json(json!({"success": true, "running": false, "bound": false})).into_response();
    }
    if let Some((broker, _)) = host.host_requests.get() {
        let profile = request
            .headers()
            .get("x-agclio-profile")
            .and_then(|v| v.to_str().ok())
            .map(str::trim)
            .filter(|v| !v.is_empty())
            .map(str::to_owned)
            .or_else(|| broker.current_binding().map(|b| b.profile))
            .unwrap_or_else(|| "default".to_owned());
        let runtime_id = request
            .headers()
            .get("x-agclio-runtime-id")
            .and_then(|v| v.to_str().ok())
            .map(str::trim)
            .filter(|v| !v.is_empty())
            .map(str::to_owned);
        match broker
            .request(crate::session_runtime::host_requests::HostRequest {
                provider: crate::session_runtime::types::ProviderId::Codex,
                profile,
                runtime_id: runtime_id.clone(),
                conversation_id: None,
                kind: "prepare".to_owned(),
                intent: json!({ "operation": "providerRead" }),
            })
            .await
        {
            Ok(receipt) => {
                let woken_runtime = receipt
                    .get("runtimeId")
                    .and_then(|v| v.as_str())
                    .filter(|s| !s.is_empty())
                    .or(runtime_id.as_deref());
                let woken = {
                    let map = host.instances.read().unwrap();
                    woken_runtime
                        .and_then(|rt| map.get(rt).and_then(|i| i.current()))
                        .or_else(|| map.get(LEGACY_INSTANCE).and_then(|i| i.current()))
                        .or_else(|| {
                            let mut live = map.values().filter_map(|i| i.current());
                            let first = live.next()?;
                            if live.next().is_none() { Some(first) } else { None }
                        })
                };
                if let Some(codex) = woken {
                    request.extensions_mut().insert(codex);
                    return next.run(request).await;
                }
            }
            Err(err) => {
                return (err.status, Json(json!({
                    "success": false, "codex_unavailable": true, "error": err.message
                }))).into_response();
            }
        }
    }
    (StatusCode::SERVICE_UNAVAILABLE, Json(json!({
        "success": false, "codex_unavailable": true, "error": "Codex has no active runtime binding"
    }))).into_response()
}

pub(crate) fn routes<S: Clone + Send + Sync + 'static>(
    core: PathBuf, shutdown: watch::Receiver<bool>,
    video: Option<codex_stdio::VideoMcp>,
) -> io::Result<(Router<S>, Host)> {
    if !core.is_absolute() || !core.is_file() {
        return Err(io::Error::other("Invalid runtime core path"));
    }
    let core: Arc<str> = core.into_os_string().into_string()
        .map_err(|_| io::Error::other("Invalid runtime core path encoding"))?.into();
    let host = Host {
        core,
        video,
        instances: Arc::new(RwLock::new(BTreeMap::new())),
        shutdown,
        host_requests: Arc::default(),
    };
    let router = codex_stdio::protocol_routes()
        .route_layer(middleware::from_fn_with_state(host.clone(), select))
        .merge(Router::new()
            .route("/api/local/codex/bind", post(bind))
            .route("/api/local/codex/binding", post(binding))
            .route("/api/local/codex/stop", post(stop))
            .route("/api/local/codex/stop-idle", post(stop_idle))
            .route("/api/local/codex/stop-all", post(stop_all))
            .route("/api/local/codex/inventory", get(inventory))
            .layer(axum::extract::DefaultBodyLimit::max(256 * 1024))
            .with_state(host.clone()));
    Ok((router, host))
}

#[cfg(test)]
mod wake_tests {
    use super::*;
    use crate::session_runtime::host_requests::{HostRequests, Receipt};

    #[tokio::test]
    async fn sleeping_codex_rpc_triggers_host_prepare_request() {
        let (_shutdown_tx, shutdown_rx) = watch::channel(false);
        let (router, host) = routes::<()>(std::env::current_exe().unwrap(), shutdown_rx, None).unwrap();
        let broker = HostRequests::new("c".repeat(64)).unwrap();
        host.attach_host_requests(broker.clone(), SessionStore::new());
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let server = tokio::spawn(async move {
            let _ = axum::serve(listener, router).await;
        });
        let client = reqwest::Client::builder().no_proxy().build().unwrap();
        let req_task = tokio::spawn(async move {
            client
                .post(format!("http://{addr}/api/codex/rpc"))
                .header("x-agclio-profile", "work")
                .json(&json!({"method": "account/read", "params": {}}))
                .send()
                .await
                .unwrap()
        });
        let emitted = broker.next().await.expect("prepare host request");
        assert_eq!(emitted["request"]["kind"], "prepare");
        assert_eq!(emitted["request"]["provider"], "codex");
        assert_eq!(emitted["request"]["profile"], "work");
        let id = emitted["requestId"].as_u64().unwrap();
        assert!(broker.complete(Receipt {
            request_id: id,
            success: false,
            result: serde_json::Value::Null,
            error: Some("codex offline in test".into()),
        }));
        let resp = req_task.await.unwrap();
        assert_eq!(resp.status(), reqwest::StatusCode::SERVICE_UNAVAILABLE);
        server.abort();
    }
}
