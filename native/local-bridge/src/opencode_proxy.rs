use crate::loopback_proxy::{loopback_client, relay};
use axum::{
    extract::{Request, State},
    http::{HeaderMap, StatusCode},
    response::{IntoResponse, Response},
    routing::{any, get},
    Json, Router,
};
use reqwest::{Client, Url};
use serde::Deserialize;
use serde_json::json;
use std::{
    error::Error,
    fs::OpenOptions,
    io::Read,
    os::unix::fs::{MetadataExt, OpenOptionsExt, PermissionsExt},
    path::{Path, PathBuf},
    sync::{Arc, atomic::{AtomicBool, Ordering}},
    time::Duration,
};
use tokio::sync::watch;

#[path = "opencode_mcp.rs"] mod mcp;
#[path = "opencode_usage_home.rs"] mod usage_home;
pub(crate) use usage_home::UsageHome;

type Instances = Arc<std::sync::Mutex<std::collections::BTreeMap<String, Arc<Endpoint>>>>;
// Only remember the native authorization response for a browser callback.
type OAuthKey = (Option<String>, String);

const PREFIX: &str = "/api/opencode/x";
const GENERATION_HEADER: &str = "x-agclio-opencode-generation";
// OpenCode exposes no app-wide proof that every location, background
// task and approval is idle. Only generations never handed to a potentially
// active client are eligible. This latch belongs to the native generation.
struct IdleAdmission {
    reads: usize,
    used: bool,
    closed: bool,
    in_flight: usize,
    last_activity: std::time::Instant,
}
impl Default for IdleAdmission {
    fn default() -> Self {
        Self {
            reads: 0,
            used: false,
            closed: false,
            in_flight: 0,
            last_activity: std::time::Instant::now(),
        }
    }
}
struct ReadLease<'a>(&'a std::sync::Mutex<IdleAdmission>);
impl Drop for ReadLease<'_> {
    fn drop(&mut self) { self.0.lock().unwrap().reads -= 1; }
}
struct ActivityLease(Arc<Endpoint>);
impl Drop for ActivityLease {
    fn drop(&mut self) {
        let mut idle = self.0.idle.lock().unwrap();
        idle.in_flight = idle.in_flight.saturating_sub(1);
        idle.last_activity = std::time::Instant::now();
    }
}

#[derive(Deserialize)]
struct Endpoint {
    port: u16,
    #[serde(default)]
    username: Option<String>,
    password: String,
    #[serde(default)]
    generation: Option<String>,
    #[serde(default)]
    profile: Option<String>,
    #[serde(skip)]
    usage_home: Option<UsageHome>,
    #[serde(skip)]
    idle: std::sync::Mutex<IdleAdmission>,
}

impl Endpoint {
    fn auth_username(&self) -> &str {
        self.username
            .as_deref()
            .map(str::trim)
            .filter(|u| !u.is_empty())
            .unwrap_or("opencode")
    }
    fn admit_read(&self) -> Option<ReadLease<'_>> {
        let mut idle = self.idle.lock().unwrap();
        if idle.closed { return None; }
        idle.reads += 1;
        Some(ReadLease(&self.idle))
    }

    fn pin(&self) -> bool {
        let mut idle = self.idle.lock().unwrap();
        if idle.closed { return false; }
        idle.used = true;
        idle.last_activity = std::time::Instant::now();
        true
    }

    fn admit_activity(self: &Arc<Self>) -> Option<ActivityLease> {
        let mut idle = self.idle.lock().unwrap();
        if idle.closed { return None; }
        idle.used = true;
        idle.in_flight += 1;
        idle.last_activity = std::time::Instant::now();
        Some(ActivityLease(Arc::clone(self)))
    }

    fn close_unused(&self) -> bool {
        let mut idle = self.idle.lock().unwrap();
        if idle.closed || idle.used || idle.reads != 0 || idle.in_flight != 0 { return false; }
        idle.closed = true;
        true
    }

    fn close_idle_after(&self, idle_after: Duration) -> bool {
        let mut idle = self.idle.lock().unwrap();
        if idle.closed || idle.reads != 0 || idle.in_flight != 0 {
            return false;
        }
        if idle.last_activity.elapsed() < idle_after {
            return false;
        }
        idle.closed = true;
        true
    }

    fn read(path: &Path) -> Option<Self> {
        let file = OpenOptions::new()
            .read(true)
            .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
            .open(path)
            .ok()?;
        let stat = file.metadata().ok()?;
        if !stat.is_file() || stat.permissions().mode() & 0o077 != 0 ||
            stat.uid() != unsafe { libc::geteuid() } {
            return None;
        }
        let mut bytes = Vec::new();
        file.take(4097).read_to_end(&mut bytes).ok()?;
        if bytes.len() > 4096 {
            return None;
        }
        let endpoint: Self = serde_json::from_slice(&bytes).ok()?;
        if endpoint.port == 0 || endpoint.password.is_empty() {
            return None;
        }
        Some(endpoint)
    }
}

#[derive(Clone)]
enum Upstream {
    Fixed(Arc<Endpoint>),
    Published(PathBuf),
    Instances(Instances),
    Owned(Arc<Endpoint>, Arc<AtomicBool>),
}

#[derive(Clone)]
pub(crate) struct OpenCodeProxy {
    client: Client,
    upstream: Upstream,
    listener_port: u16,
    oauth: Arc<std::sync::Mutex<std::collections::BTreeMap<OAuthKey, serde_json::Value>>>,
    owner:Option<crate::agy_hub_owner::Identity>,
    runtime_generations: Arc<std::sync::Mutex<std::collections::BTreeMap<String, String>>>,
    host_requests: Arc<std::sync::OnceLock<crate::session_runtime::host_requests::HostRequests>>,
}

impl OpenCodeProxy {
    pub(crate) fn new(port: u16, password_file: &Path) -> Result<Self, Box<dyn Error>> {
        let file = OpenOptions::new().read(true)
            .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK).open(password_file)?;
        let stat = file.metadata()?;
        if !stat.is_file() || stat.permissions().mode() & 0o077 != 0 ||
            stat.uid() != unsafe { libc::geteuid() } {
            return Err("OpenCode password file must be private and owned by the service user".into());
        }
        let mut value = String::new();
        file.take(4097).read_to_string(&mut value)?;
        let password = value.trim_end_matches(['\r', '\n']);
        if port == 0 || value.len() > 4096 || password.is_empty() {
            return Err("invalid OpenCode upstream credentials".into());
        }
        Self::with_upstream(Upstream::Fixed(Arc::new(Endpoint {
            port,
            username: None,
            password: password.to_owned(),
            generation: None, profile: None, usage_home: None, idle: Default::default(),
        })))
    }

    pub(crate) fn published(path: PathBuf) -> Result<Self, Box<dyn Error>> {
        if !path.is_absolute() {
            return Err("OpenCode endpoint file must be absolute".into());
        }
        if path.is_dir() {
            let metadata = std::fs::symlink_metadata(&path)?;
            if !metadata.is_dir() || metadata.mode() & 0o077 != 0 ||
                metadata.uid() != unsafe { libc::geteuid() } {
                return Err("OpenCode instance directory must be private and owned by the service user".into());
            }
            // Accept the former managed-directory argument for older app launchers.
            Self::managed()
        } else {
            Self::with_upstream(Upstream::Published(path))
        }
    }

    pub(crate) fn managed() -> Result<Self, Box<dyn Error>> {
        Self::with_upstream(Upstream::Instances(Arc::default()))
    }

    fn with_upstream(upstream: Upstream) -> Result<Self, Box<dyn Error>> {
        Ok(Self {
            upstream,
            listener_port: 0,
            oauth: Arc::default(),
            owner:None,
            runtime_generations: Arc::default(),
            host_requests: Arc::default(),
            client: loopback_client()?,
        })
    }

    pub(crate) fn bind_listener(&mut self, port: u16) -> Result<(), &'static str> {
        if matches!(&self.upstream, Upstream::Fixed(endpoint) if endpoint.port == port) {
            return Err("OpenCode upstream cannot be the bridge itself");
        }
        self.listener_port = port;
        Ok(())
    }

    fn endpoint(&self, generation: Option<&str>) -> Option<Arc<Endpoint>> {
        let endpoint = match &self.upstream {
            Upstream::Fixed(endpoint) => endpoint.clone(),
            Upstream::Published(path) => Arc::new(Endpoint::read(path)?),
            Upstream::Instances(instances) => instances.lock().unwrap().get(generation?)?.clone(),
            Upstream::Owned(endpoint, live) if live.load(Ordering::Acquire) => endpoint.clone(),
            Upstream::Owned(_, _) => return None,
        };
        (endpoint.port != self.listener_port).then_some(endpoint)
    }

    fn request_endpoint(&self, headers: &HeaderMap) -> Result<Arc<Endpoint>, StatusCode> {
        let generation = headers.get(GENERATION_HEADER).and_then(|value| value.to_str().ok());
        let endpoint = self.endpoint(generation).ok_or_else(|| {
            if matches!(self.upstream, Upstream::Instances(_)) && generation.is_some() {
                StatusCode::CONFLICT
            } else {
                StatusCode::SERVICE_UNAVAILABLE
            }
        })?;
        if endpoint.generation.as_deref().is_some_and(|expected| Some(expected) != generation) {
            return Err(StatusCode::CONFLICT);
        }
        Ok(endpoint)
    }

    pub(crate) fn requires_generation(&self) -> bool {
        matches!(&self.upstream, Upstream::Instances(_))
    }

    pub(crate) fn resolve_upstream(&self, generation: Option<&str>) -> Option<(u16, String, Client)> {
        let (port, _username, password, client) = self.resolve_upstream_auth(generation)?;
        Some((port, password, client))
    }

    pub(crate) fn resolve_upstream_auth(&self, generation: Option<&str>) -> Option<(u16, String, String, Client)> {
        let endpoint = match (&self.upstream, generation) {
            (Upstream::Instances(instances), None) => {
                let guard = instances.lock().unwrap();
                if guard.len() == 1 {
                    guard.values().next().cloned()
                } else {
                    None
                }
            }
            _ => self.endpoint(generation),
        }?;
        if endpoint.port == self.listener_port {
            return None;
        }
        Some((
            endpoint.port,
            endpoint.auth_username().to_owned(),
            endpoint.password.clone(),
            self.client.clone(),
        ))
    }

    pub(crate) fn manages_instances(&self) -> bool {
        matches!(self.upstream, Upstream::Instances(_))
    }

    pub(crate) async fn startup_version(&self, port: u16, password: &str) -> Option<String> {
        probe_version(&self.client, &Endpoint { port, username: None, password: password.to_owned(), generation: None, profile: None, usage_home: None, idle: Default::default() }).await
    }

    pub(crate) fn publish(&self, port: u16, password: &str, generation: &str) -> std::io::Result<()> {
        self.publish_scoped(port,password,generation,None,None)
    }
    fn publish_scoped(&self, port:u16,password:&str,generation:&str,profile:Option<&str>,usage_home:Option<UsageHome>)->std::io::Result<()> {
        let Upstream::Instances(instances) = &self.upstream else {
            return Err(std::io::Error::other("OpenCode managed upstream unavailable"));
        };
        let endpoint = Arc::new(Endpoint { port, username: None, password: password.to_owned(), generation: Some(generation.to_owned()), profile:profile.map(str::to_owned), usage_home, idle: Default::default() });
        instances.lock().unwrap().insert(generation.to_owned(), endpoint);
        Ok(())
    }

    pub(crate) fn publish_for_runtime(&self, runtime_id: &str, port: u16, password: &str, generation: &str) -> std::io::Result<()> {
        self.publish_for_runtime_scoped(runtime_id,port,password,generation,None)
    }

    pub(crate) fn publish_for_runtime_scoped(&self,runtime_id:&str,port:u16,password:&str,generation:&str,profile:Option<&str>)->std::io::Result<()> {
        self.publish_for_runtime_with_usage(runtime_id,port,password,generation,profile,None)
    }

    pub(crate) fn publish_for_runtime_with_usage(&self,runtime_id:&str,port:u16,password:&str,generation:&str,profile:Option<&str>,home:Option<UsageHome>)->std::io::Result<()> {
        self.publish_scoped(port,password,generation,profile,home)?;
        self.runtime_generations.lock().unwrap().insert(runtime_id.to_owned(),generation.to_owned());
        Ok(())
    }

    /// Only Rust's Android-managed process publication can attach a device usage home.
    pub(crate) fn device_usage_binding(&self,profile:&str,generation:&str)->Option<(String,String)> {
        if !self.manages_instances() { return None; }
        let runtime=self.runtime_for_generation(generation)?;
        let endpoint=self.endpoint(Some(generation))?;
        if endpoint.profile.as_deref()!=Some(profile) || endpoint.idle.lock().unwrap().closed { return None; }
        let home=endpoint.usage_home.as_ref()?.current_identity()?;
        (self.generation_for_runtime(&runtime).as_deref()==Some(generation)).then_some((runtime,home))
    }

    pub(crate) fn profile_for_generation(&self,generation:&str)->Option<String>{
        self.endpoint(Some(generation))?.profile.clone()
    }

    pub(crate) fn generation_for_runtime(&self, runtime_id: &str) -> Option<String> {
        let generation = self.runtime_generations.lock().unwrap().get(runtime_id).cloned()?;
        self.endpoint(Some(&generation)).map(|_| generation)
    }

    pub(crate) fn runtime_for_generation(&self, generation: &str) -> Option<String> {
        self.runtime_generations.lock().unwrap().iter().find(|(_, g)| g.as_str() == generation)
            .map(|(runtime, _)| runtime.clone())
    }

    pub(crate) fn pin_managed(&self, generation: &str) -> bool {
        self.manages_instances() && self.endpoint(Some(generation)).is_some_and(|e| e.pin())
    }

    pub(crate) fn attach_host_requests(&self, broker: crate::session_runtime::host_requests::HostRequests) {
        let _ = self.host_requests.set(broker);
    }

    pub(crate) fn policy_protected(&self, generation: &str) -> bool {
        if !self.manages_instances() {
            return true;
        }
        if self.oauth.lock().unwrap().keys().any(|(owner, _)| owner.as_deref() == Some(generation)) {
            return true;
        }
        self.endpoint(Some(generation)).is_none_or(|e| {
            let idle = e.idle.lock().unwrap();
            idle.closed || idle.in_flight > 0 || idle.reads > 0
        })
    }

    pub(crate) fn close_unused_generation(&self, generation: &str) -> bool {
        self.manages_instances() && self.endpoint(Some(generation)).is_some_and(|e| e.close_unused())
    }

    pub(crate) fn close_idle_generation(&self, generation: &str, idle_after: Duration) -> bool {
        if !self.manages_instances() {
            return false;
        }
        if self.oauth.lock().unwrap().keys().any(|(owner, _)| owner.as_deref() == Some(generation)) {
            return false;
        }
        self.endpoint(Some(generation)).is_some_and(|e| e.close_idle_after(idle_after))
    }

    pub(crate) fn unpublish(&self, generation: &str) {
        if let Upstream::Instances(instances) = &self.upstream {
            instances.lock().unwrap().remove(generation);
        }
        self.runtime_generations.lock().unwrap().retain(|_, current| current.as_str() != generation);
        self.oauth.lock().unwrap().retain(|(owner, _), _| owner.as_deref() != Some(generation));
    }

    async fn observed_version(&self, endpoint: &Arc<Endpoint>) -> Option<String> {
        let version = probe_version(&self.client, endpoint).await?;
        // The native process can exit while its reply is in flight.
        self.endpoint(endpoint.generation.as_deref())
            .filter(|current| Arc::ptr_eq(current, endpoint) || matches!(&self.upstream, Upstream::Published(_)))
            .map(|_| version)
    }

    pub(crate) async fn reload(&self, headers: &HeaderMap) -> Result<(), StatusCode> {
        let endpoint = self.request_endpoint(headers)?;
        let Some(_activity) = endpoint.admit_activity() else { return Err(StatusCode::CONFLICT); };
        let response = self.client
            .post(format!("http://127.0.0.1:{}/api/location/reload", endpoint.port))
            .basic_auth(endpoint.auth_username(), Some(&endpoint.password))
            .json(&json!({}))
            .timeout(Duration::from_secs(15))
            .send().await.map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        if response.status().is_success() { Ok(()) } else { Err(response.status()) }
    }
}

/// Native Linux server owns the daemon through the existing Runtime stdio supervisor.
/// Android's local owner and the explicit external proxy contract are unchanged.
pub(crate) async fn start_owned(core: &Path, binary: &Path, home: &Path, config:crate::opencode_config::RemoteConfig, shutdown: watch::Receiver<bool>)
    -> Result<(OpenCodeProxy, tokio::task::JoinHandle<std::io::Result<()>>), Box<dyn Error>> {
    use crate::runtime_stdio::{launch_runtime, terminate};
    use std::{collections::BTreeMap, io, net::{Ipv4Addr, TcpListener}};
    if !core.is_absolute() || !core.is_file() || !binary.is_absolute() || !binary.is_file() ||
        !home.is_absolute() || !home.is_dir() {
        return Err("invalid fixed OpenCode deployment".into());
    }
    let port = TcpListener::bind((Ipv4Addr::LOCALHOST, 0))?.local_addr()?.port();
    let mut secret = [0u8; 32];
    std::fs::File::open("/dev/urandom")?.read_exact(&mut secret)?;
    let password = hex::encode(secret);
    let mut env: BTreeMap<String,String> = std::env::vars_os()
        .filter_map(|(k,v)| Some((k.into_string().ok()?, v.into_string().ok()?))).collect();
    env.insert("HOME".into(), home.to_str().ok_or("invalid OpenCode HOME")?.into());
    env.insert("OPENCODE_PASSWORD".into(), password.clone());
    env.insert("OPENCODE_SERVER_PASSWORD".into(), password.clone());
    env.insert("OPENCODE_DISABLE_AUTOUPDATE".into(), "1".into());
    env.insert("OPENCODE_CONFIG".into(),config.path().to_str().ok_or("Invalid OpenCode overlay")?.into());
    let frame = serde_json::to_vec(&json!({"argv":[binary.to_str().ok_or("invalid OpenCode binary")?,
        "serve","--hostname","127.0.0.1","--port",&port.to_string()],
        "env":env,"owned_tree":true}))?;
    if frame.len()>256*1024 { return Err("OpenCode launch environment too large".into()); }
    let username = env.get("OPENCODE_SERVER_USERNAME").or_else(|| env.get("OPENCODE_USERNAME")).cloned();
    let endpoint = Arc::new(Endpoint {port,username,password,generation:None,profile:None,usage_home:None,idle:Default::default()});
    let live = Arc::new(AtomicBool::new(false));
    let mut proxy = OpenCodeProxy::with_upstream(Upstream::Owned(endpoint.clone(),live.clone()))?;
    let (mut child, input, mut output, mut errors) = launch_runtime(core,home,&frame,None).await?;
    let owner=match child.id().map(crate::agy_hub_owner::Identity::capture).transpose(){
        Ok(Some(owner))=>owner,
        _=>{drop(input);terminate(&mut child).await?;return Err("OpenCode Runtime owner unconfirmed".into());}
    };
    proxy.owner=Some(owner);
    // Native logs may contain credentials. Drain, but never export raw output.
    let stdout = tokio::spawn(async move { let _=tokio::io::copy(&mut output,&mut tokio::io::sink()).await; });
    let stderr = tokio::spawn(async move { let _=tokio::io::copy(&mut errors,&mut tokio::io::sink()).await; });
    let ready = tokio::select! {
        result = tokio::time::timeout(Duration::from_secs(35), async {
            loop {
                if child.try_wait()?.is_some() { return Err(io::Error::other("OpenCode process exited during startup")); }
                if probe_version(&proxy.client,&endpoint).await.is_some() && child.try_wait()?.is_none() &&
                    crate::agy_hub_owner::owned_listeners(owner,port).is_ok() {
                    return Ok::<(),io::Error>(());
                }
                tokio::time::sleep(Duration::from_millis(250)).await;
            }
        }) => result.unwrap_or_else(|_|Err(io::Error::other("OpenCode native readiness timed out"))),
        _ = crate::wait_for_shutdown(shutdown.clone()) => Err(io::Error::other("Bridge stopping")),
    };
    if let Err(error) = ready {
        drop(input);
        let cleanup = terminate(&mut child).await;
        stdout.abort(); stderr.abort();
        cleanup?;
        return Err(error.into());
    }
    live.store(true,Ordering::Release);
    let cleanup = tokio::spawn(async move {
        let _input = input;
        let _config=config;
        let status = tokio::select! {
            status = child.wait() => status,
            _ = crate::wait_for_shutdown(shutdown) => {
                live.store(false,Ordering::Release);
                terminate(&mut child).await
            },
        };
        live.store(false,Ordering::Release);
        stdout.abort(); stderr.abort();
        let status=status?;
        if status.code()==Some(125) || status.code().is_none() {
            return Err(io::Error::other("OpenCode Runtime cleanup not confirmed"));
        }
        Ok(())
    });
    Ok((proxy,cleanup))
}

fn target(request: &Request, port: u16) -> Option<Url> {
    let incoming = request.uri().path_and_query()?.as_str();
    let suffix = incoming.strip_prefix(PREFIX)?;
    let target = Url::parse(&format!("http://127.0.0.1:{port}/api{suffix}")).ok()?;
    (target.path() == "/api" || target.path().starts_with("/api/")).then_some(target)
}

pub(crate) fn routes<S>(upstream: OpenCodeProxy) -> Router<S>
where
    S: Clone + Send + Sync + 'static,
{
    Router::new()
        .route("/api/opencode/status", get(status))
        .route("/api/opencode/credentials", get(credentials))
        .route("/api/opencode/oauth-callback", axum::routing::post(oauth_callback))
        .route(PREFIX, any(forward))
        .route("/api/opencode/x/", any(forward))
        .route("/api/opencode/x/{*rest}", any(forward))
        .with_state(upstream)
}

fn failure_coded(status: StatusCode, code: &'static str, wake_required: bool, error: &str) -> Response {
    let mut body = json!({
        "success": false,
        "code": code,
        "error": error,
        "opencode_unavailable": status.is_server_error()
    });
    if wake_required {
        body["wakeRequired"] = json!(true);
    }
    (status, Json(body)).into_response()
}

fn failure(status: StatusCode, error: &str) -> Response {
    let code = match status {
        StatusCode::BAD_REQUEST => "BAD_REQUEST",
        StatusCode::UNAUTHORIZED => "AUTH_REQUIRED",
        StatusCode::CONFLICT => "CONFLICT",
        StatusCode::BAD_GATEWAY | StatusCode::SERVICE_UNAVAILABLE => "UNAVAILABLE",
        _ => "INTERNAL",
    };
    failure_coded(status, code, false, error)
}

fn sleeping_failure(status: StatusCode, error: &str) -> Response {
    failure_coded(status, "RUNTIME_SLEEPING", true, error)
}

fn info_version(info: &serde_json::Value) -> Option<&str> {
    info.get("version")?.as_str().filter(|version| !version.trim().is_empty())
}

async fn status(State(upstream): State<OpenCodeProxy>, headers: HeaderMap) -> Response {
    let endpoint = match upstream.request_endpoint(&headers) {
        Ok(endpoint) => endpoint,
        Err(status) => return sleeping_failure(status, "OpenCode binding is unavailable"),
    };
    let Some(_lease) = endpoint.admit_read() else {
        return sleeping_failure(StatusCode::CONFLICT, "OpenCode binding is retiring");
    };
    match upstream.observed_version(&endpoint).await {
        Some(version) => Json(json!({"success":true,"installed":true,"running":true,"version":version})).into_response(),
        None => failure(StatusCode::SERVICE_UNAVAILABLE,"OpenCode did not return native status"),
    }
}


async fn probe_version(client:&Client, endpoint:&Endpoint)->Option<String> {
    let mut response = client.get(format!("http://127.0.0.1:{}/api/info", endpoint.port))
        .basic_auth(endpoint.auth_username(),Some(&endpoint.password)).timeout(Duration::from_secs(5)).send().await.ok()?;
    if !response.status().is_success(){return None;}
    let mut body=Vec::new();
    while let Some(chunk)=response.chunk().await.ok()? {
        if body.len()+chunk.len()>64*1024{return None;}
        body.extend_from_slice(&chunk);
    }
    let info:serde_json::Value=serde_json::from_slice(&body).ok()?;
    info_version(&info).map(str::to_owned)
}

// Keep the old masked credential contract. Never return native token values.
async fn credentials(State(upstream):State<OpenCodeProxy>, headers: HeaderMap)->Response {
    let endpoint = match upstream.request_endpoint(&headers) {
        Ok(endpoint) => endpoint,
        Err(status) => return sleeping_failure(status, "OpenCode binding is unavailable"),
    };
    let Some(_lease) = endpoint.admit_read() else {
        return sleeping_failure(StatusCode::CONFLICT, "OpenCode binding is retiring");
    };
    let result=async{
        let mut response=upstream.client.get(format!("http://127.0.0.1:{}/api/credential",endpoint.port))
            .basic_auth(endpoint.auth_username(),Some(&endpoint.password)).timeout(Duration::from_secs(20)).send().await.ok()?;
        if !response.status().is_success(){return None;}
        let mut data=Vec::new();
        while let Some(chunk)=response.chunk().await.ok()?{
            if data.len()+chunk.len()>4*1024*1024{return None;}
            data.extend_from_slice(&chunk);
        }
        let value:serde_json::Value=serde_json::from_slice(&data).ok()?;
        let rows=value["data"].as_array()?;
        let safe:Vec<_>=rows.iter().map(|item|{
            let mut row=serde_json::Map::new();
            for key in ["id","integrationID","label","active"]{
                if let Some(v)=item.get(key).filter(|v|v.is_string()||v.is_boolean()){row.insert(key.into(),v.clone());}
            }
            if let Some(t)=item["value"]["type"].as_str(){row.insert("type".into(),json!(t));}
            serde_json::Value::Object(row)
        }).collect();
        Some(json!({"success":true,"credentials":safe}))
    }.await;
    match result{Some(value)=>Json(value).into_response(),None=>failure(StatusCode::BAD_GATEWAY,"OpenCode credentials unavailable")}
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Callback {url:String}
async fn oauth_callback(State(upstream):State<OpenCodeProxy>,headers:HeaderMap,Json(req):Json<Callback>)->Response{
    let endpoint = match upstream.request_endpoint(&headers) {
        Ok(endpoint) => endpoint,
        Err(status) => return sleeping_failure(status, "OpenCode binding is unavailable"),
    };
    let Some(_activity) = endpoint.admit_activity() else {
        return sleeping_failure(StatusCode::CONFLICT, "OpenCode binding is retiring");
    };
    let Ok(mut target)=Url::parse(req.url.trim()) else{return failure(StatusCode::BAD_REQUEST,"Invalid OAuth callback");};
    if target.scheme()!="http" || !matches!(target.host_str(),Some("127.0.0.1"|"localhost"|"[::1]")) ||
        !target.username().is_empty() || target.password().is_some() ||
        !target.path().to_ascii_lowercase().contains("callback") ||
        !target.query_pairs().any(|(k,v)|matches!(k.as_ref(),"code"|"state")&&!v.is_empty()){
        return failure(StatusCode::BAD_REQUEST,"Invalid loopback OAuth callback");
    }
    let Some(port)=target.port()else{return failure(StatusCode::BAD_REQUEST,"Callback port required");};
    if port == upstream.listener_port || port == endpoint.port {
        return failure(StatusCode::CONFLICT, "OAuth callback listener is not owned by OpenCode");
    }
    let owned = if let Some(generation) = endpoint.generation.as_deref() {
        // Android callbacks belong to the native authorization which returned
        // this redirect URI, not to whichever runtime is selected now.
        upstream.oauth.lock().unwrap().iter()
            .any(|((owner, _), reply)| owner.as_deref() == Some(generation) && matches_callback(reply, &target))
    } else {
        upstream.owner.is_some_and(|owner| crate::agy_hub_owner::owned_listeners(owner, port).is_ok())
    };
    if !owned {
        return failure(StatusCode::CONFLICT, "OAuth callback does not belong to the active OpenCode authorization");
    }
    // RFC 8252 §7.3: normalize `localhost` to IPv4 loopback while preserving `[::1]`.
    if target.host_str() == Some("localhost") && target.set_host(Some("127.0.0.1")).is_err() {
        return failure(StatusCode::BAD_REQUEST, "Invalid callback host");
    }
    target.set_fragment(None);
    // No credentials, redirects or callback response body leave this request.
    match upstream.client.get(target).timeout(Duration::from_secs(20)).send().await{
        Ok(response) if response.status().is_success()||response.status().is_redirection()=>
            Json(json!({"success":true,"status":response.status().as_u16()})).into_response(),
        _=>failure(StatusCode::BAD_GATEWAY,"OpenCode OAuth callback failed or expired"),
    }
}

impl OpenCodeProxy {
    pub(crate) async fn session_auth(&self,generation:Option<&str>,method:axum::http::Method,path:&str,directory:Option<&str>,body:Option<&serde_json::Value>,wait:bool)->Result<serde_json::Value,crate::session_runtime::driver::DriverError>{
        use crate::session_runtime::driver::DriverError;
        let mut headers=HeaderMap::new();if let Some(generation)=generation{headers.insert(GENERATION_HEADER,generation.parse().map_err(|_|DriverError::bad_request("Invalid OpenCode generation"))?);}
        let response=if path=="oauth-callback"{
            let url=body.and_then(|v|v["url"].as_str()).ok_or_else(||DriverError::bad_request("Missing OAuth callback"))?;
            oauth_callback(State(self.clone()),headers,Json(Callback{url:url.to_owned()})).await
        }else if path=="credentials"{credentials(State(self.clone()),headers).await}else{
            let mut url=Url::parse(&format!("http://localhost{PREFIX}/{path}")).map_err(|_|DriverError::bad_request("Invalid authentication route"))?;
            if let Some(directory)=directory{url.query_pairs_mut().append_pair("location[directory]",directory);}
            let uri=format!("{}{}",url.path(),url.query().map(|q|format!("?{q}")).unwrap_or_default());
            let mut builder=Request::builder().uri(uri).method(method).header("content-type","application/json");
            if wait{builder=builder.header("x-agclio-opencode-wait","1");}
            let mut request=builder.body(axum::body::Body::from(body.map(serde_json::Value::to_string).unwrap_or_default())).map_err(|_|DriverError::bad_request("Invalid auth request"))?;
            request.headers_mut().extend(headers);forward(State(self.clone()),request).await
        };
        let status=response.status();if !status.is_success(){return Err(DriverError{status,message:"OpenCode native authentication did not confirm the request".into(),outcome:None});}
        let bytes=axum::body::to_bytes(response.into_body(),2*1024*1024).await.map_err(|_|DriverError::internal("OpenCode authentication response unavailable"))?;
        if bytes.is_empty(){return Ok(json!({"confirmed":true}));}
        serde_json::from_slice(&bytes).map_err(|_|DriverError::internal("OpenCode authentication response invalid"))
    }
}
async fn forward(State(upstream): State<OpenCodeProxy>, request: Request) -> Response {
    let endpoint = match upstream.request_endpoint(request.headers()) {
        Ok(endpoint) => endpoint,
        Err(StatusCode::SERVICE_UNAVAILABLE) if !request.headers().contains_key(GENERATION_HEADER) => {
            if let Some(broker) = upstream.host_requests.get() {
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
                        provider: crate::session_runtime::types::ProviderId::Opencode,
                        profile,
                        runtime_id,
                        conversation_id: None,
                        kind: "prepare".to_owned(),
                        intent: serde_json::json!({ "operation": "providerRead" }),
                    })
                    .await
                {
                    Ok(_) => match upstream.request_endpoint(request.headers()) {
                        Ok(ep) => ep,
                        Err(status) => return sleeping_failure(status, "OpenCode binding is unavailable"),
                    },
                    Err(err) => {
                        return failure_coded(
                            err.status,
                            "RUNTIME_SLEEPING",
                            err.status == StatusCode::SERVICE_UNAVAILABLE,
                            &err.message,
                        );
                    }
                }
            } else {
                return sleeping_failure(StatusCode::SERVICE_UNAVAILABLE, "OpenCode binding is unavailable");
            }
        }
        Err(status) => return sleeping_failure(status, "OpenCode binding is unavailable"),
    };
    let Some(_activity) = endpoint.admit_activity() else {
        return sleeping_failure(StatusCode::CONFLICT, "OpenCode binding is retiring");
    };
    let Some(target) = target(&request, endpoint.port) else {
        return failure(StatusCode::BAD_REQUEST, "Invalid OpenCode API path");
    };
    if request.method() == axum::http::Method::POST && oauth_start_path(&target) {
        return start_oauth(upstream, endpoint, target, request).await;
    }
    if request.method() == axum::http::Method::DELETE && oauth_status_path(&target) {
        let cancelled = (endpoint.generation.clone(), target.to_string());
        let response = relay(&upstream.client, request, target, |outbound| {
            outbound.basic_auth(endpoint.auth_username(), Some(&endpoint.password))
        }).await.unwrap_or_else(|_| failure(StatusCode::BAD_GATEWAY, "OpenCode did not answer"));
        if response.status().is_success() {
            upstream.oauth.lock().unwrap().remove(&cancelled);
        }
        return response;
    }
    // Keep the native OAuth status response unchanged. The bridge waits on
    // the already-selected OpenCode instance instead of waking Android every 3s.
    if request.method() == axum::http::Method::GET
        && request.headers().contains_key("x-agclio-opencode-wait")
        && oauth_status_path(&target)
    {
        return wait_oauth_status(&upstream, &endpoint, target).await;
    }
    relay(&upstream.client, request, target, |outbound| {
        outbound.basic_auth(endpoint.auth_username(), Some(&endpoint.password))
    })
    .await
    .unwrap_or_else(|_| failure(StatusCode::BAD_GATEWAY, "OpenCode did not answer"))
}

fn matches_callback(reply: &serde_json::Value, callback: &Url) -> bool {
    let Some(authorization) = oauth_data(reply)["url"].as_str().and_then(|url| Url::parse(url).ok()) else {
        return false;
    };
    let Some(redirect) = authorization.query_pairs().find(|(key, _)| key == "redirect_uri")
        .and_then(|(_, value)| Url::parse(&value).ok()) else { return false; };
    let loopback = |url: &Url| matches!(url.host_str(), Some("127.0.0.1" | "localhost" | "[::1]"));
    redirect.scheme() == "http" && loopback(&redirect) && loopback(callback)
        && redirect.port_or_known_default() == callback.port_or_known_default()
        && redirect.path() == callback.path()
        && authorization.query_pairs().find(|(key, _)| key == "state")
            .is_none_or(|(_, state)| callback.query_pairs().any(|(key, value)| key == "state" && value == state))
}

fn oauth_start_path(target: &Url) -> bool {
    target.path_segments().is_some_and(|segments| {
        matches!(segments.collect::<Vec<_>>().as_slice(), ["api", "integration", _, "connect", "oauth"])
    })
}

fn oauth_data(value: &serde_json::Value) -> &serde_json::Value {
    value.get("data").unwrap_or(value)
}

async fn start_oauth(proxy: OpenCodeProxy, endpoint: Arc<Endpoint>, target: Url, request: Request) -> Response {
    let bytes = match axum::body::to_bytes(request.into_body(), 1024 * 1024).await {
        Ok(bytes) => bytes,
        Err(_) => return failure(StatusCode::BAD_REQUEST, "Invalid OpenCode authorization request"),
    };
    let body: serde_json::Value = match serde_json::from_slice(&bytes) {
        Ok(value) => value,
        Err(_) => return failure(StatusCode::BAD_REQUEST, "Invalid OpenCode authorization request"),
    };
    // Forward every start to the CLI. Only the native result identifies the attempt.
    match tokio::spawn(async move {
        let response = match proxy.client.post(target.clone()).basic_auth(endpoint.auth_username(), Some(&endpoint.password))
            .json(&body).timeout(Duration::from_secs(60)).send().await {
            Ok(response) => response,
            Err(_) => return failure(StatusCode::BAD_GATEWAY, "OpenCode did not answer"),
        };
        if !response.status().is_success() { return crate::loopback_proxy::stream_response(response); }
        let status = response.status();
        let reply: serde_json::Value = match response.json().await {
            Ok(reply) => reply,
            Err(_) => return failure(StatusCode::BAD_GATEWAY, "OpenCode did not return authorization"),
        };
        if let (Some(generation), Some(id)) = (&endpoint.generation, oauth_data(&reply)["attemptID"].as_str()) {
            let mut status_url = target;
            if let Ok(mut segments) = status_url.path_segments_mut() {
                segments.push(id);
            }
            proxy.oauth.lock().unwrap().insert((Some(generation.clone()), status_url.to_string()), reply.clone());
        }
        (status, Json(reply)).into_response()
    }).await {
        Ok(response) => response,
        Err(_) => failure(StatusCode::BAD_GATEWAY, "OpenCode authorization worker ended"),
    }
}

fn oauth_status_path(target: &Url) -> bool {
    let Some(segments) = target.path_segments() else { return false };
    let parts: Vec<_> = segments.collect();
    matches!(parts.as_slice(), ["api", "integration", _, "connect", "oauth", _])
}

fn oauth_pending(value: &serde_json::Value) -> bool {
    oauth_data(value)["status"] == "pending"
}

async fn wait_oauth_status(proxy: &OpenCodeProxy, endpoint: &Endpoint, target: Url) -> Response {
    let deadline = tokio::time::Instant::now() + Duration::from_secs(30);
    loop {
        let response = match proxy.client.get(target.clone())
            .basic_auth(endpoint.auth_username(), Some(&endpoint.password))
            .timeout(Duration::from_secs(8)).send().await {
            Ok(response) => response,
            Err(_) => return failure(StatusCode::BAD_GATEWAY, "OpenCode did not answer"),
        };
        if !response.status().is_success() {
            return crate::loopback_proxy::stream_response(response);
        }
        let status = response.status();
        let value: serde_json::Value = match response.json().await {
            Ok(value) => value,
            Err(_) => return failure(StatusCode::BAD_GATEWAY, "OpenCode did not return OAuth status"),
        };
        if matches!(oauth_data(&value)["status"].as_str(), Some("complete" | "failed" | "expired")) {
            proxy.oauth.lock().unwrap().remove(&(endpoint.generation.clone(), target.to_string()));
        }
        if !oauth_pending(&value) || tokio::time::Instant::now() >= deadline {
            return (status, Json(value)).into_response();
        }
        tokio::time::sleep(Duration::from_secs(3)).await;
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn passive_reads_and_active_admission_exclude_idle_close() {
        let proxy = OpenCodeProxy::managed().unwrap();
        proxy.publish(12345, "test", "read-only").unwrap();
        let endpoint = proxy.endpoint(Some("read-only")).unwrap();
        let lease = endpoint.admit_read().unwrap();
        assert!(!proxy.close_unused_generation("read-only"));
        drop(lease);
        assert!(proxy.close_unused_generation("read-only"));
        assert!(endpoint.admit_read().is_none());
        assert!(!endpoint.pin());

        proxy.publish(12346, "test", "used").unwrap();
        assert!(proxy.pin_managed("used"));
        assert!(!proxy.close_unused_generation("used"));
    }

    #[tokio::test]
    async fn native_oauth_start_forwards_every_explicit_request() {
        use std::sync::atomic::AtomicUsize;
        use axum::{body::Body, routing::{post, get}};
        let starts = Arc::new(AtomicUsize::new(0));
        let native_starts = starts.clone();
        let listener = tokio::net::TcpListener::bind(("127.0.0.1", 0)).await.unwrap();
        let port = listener.local_addr().unwrap().port();
        let native = Router::new()
            .route("/api/integration/github/connect/oauth", post(move || {
                let count = native_starts.fetch_add(1, Ordering::SeqCst) + 1;
                async move { Json(json!({"data":{"attemptID":format!("attempt-{count}"),"url":"https://example.test"}})) }
            }))
            .route("/api/integration/github/connect/oauth/{id}",
                get(|| async { Json(json!({"data":{"status":"pending"}})) })
                    .delete(|| async { Json(json!({"data":true})) }));
        let task = tokio::spawn(async move { axum::serve(listener, native).await.unwrap(); });
        let proxy = OpenCodeProxy::with_upstream(Upstream::Fixed(Arc::new(Endpoint {
            port, username: None, password: "test".into(), generation: None, profile: None, usage_home: None, idle: Default::default(),
        }))).unwrap();
        let start = |method: &str, account: &str| {
            Request::builder().method("POST")
                .uri("/api/opencode/x/integration/github/connect/oauth?location%5Bdirectory%5D=%2Froot")
                .header("content-type", "application/json")
                .body(Body::from(json!({"methodID":method,"answer":{"account":account}}).to_string())).unwrap()
        };
        let first = forward(State(proxy.clone()), start("browser", "first"));
        let duplicate = forward(State(proxy.clone()), start("browser", "first"));
        let (first, duplicate) = tokio::join!(first, duplicate);
        let mut ids = Vec::new();
        for response in [first, duplicate] {
            assert!(response.status().is_success());
            let bytes = axum::body::to_bytes(response.into_body(), 1024 * 1024).await.unwrap();
            let body: serde_json::Value = serde_json::from_slice(&bytes).unwrap();
            ids.push(oauth_data(&body)["attemptID"].as_str().unwrap().to_owned());
        }
        ids.sort();
        assert_eq!(ids, vec!["attempt-1".to_owned(), "attempt-2".to_owned()]);
        assert_eq!(starts.load(Ordering::SeqCst), 2);
        assert!(forward(State(proxy.clone()), start("browser", "second")).await.status().is_success());
        assert!(forward(State(proxy.clone()), start("device", "first")).await.status().is_success());
        let cancel = Request::builder().method("DELETE")
            .uri("/api/opencode/x/integration/github/connect/oauth/attempt-1?location%5Bdirectory%5D=%2Froot")
            .body(Body::empty()).unwrap();
        assert!(forward(State(proxy.clone()), cancel).await.status().is_success());
        assert!(forward(State(proxy), start("device", "first")).await.status().is_success());
        assert_eq!(starts.load(Ordering::SeqCst), 5);
        task.abort();
    }

    #[test]
    fn callback_matches_native_redirect_and_state() {
        let attempt = json!({"data":{"url":"https://example.test/authorize?redirect_uri=http%3A%2F%2Flocalhost%3A1455%2Fauth%2Fcallback&state=abc"}});
        let callback = |url| Url::parse(url).unwrap();
        assert!(matches_callback(&attempt, &callback("http://127.0.0.1:1455/auth/callback?code=xyz&state=abc")));
        assert!(!matches_callback(&attempt, &callback("http://127.0.0.1:1456/auth/callback?code=xyz&state=abc")));
        assert!(!matches_callback(&attempt, &callback("http://127.0.0.1:1455/auth/callback?code=xyz&state=other")));
    }

    #[test]
    fn oauth_wait_only_observes_native_status() {
        let url = |path: &str| Url::parse(&format!("http://127.0.0.1:1234{path}")).unwrap();
        assert!(oauth_start_path(&url("/api/integration/github/connect/oauth?location%5Bdirectory%5D=%2Froot")));
        assert!(!oauth_start_path(&url("/api/integration/github/connect/oauth/attempt")));
        assert!(oauth_status_path(&url("/api/integration/github/connect/oauth/attempt?location%5Bdirectory%5D=%2Froot")));
        assert!(!oauth_status_path(&url("/api/integration/github/connect/oauth")));
        assert!(!oauth_status_path(&url("/api/integration/github/connect/oauth/attempt/complete")));
        assert!(oauth_pending(&json!({"data": {"status": "pending"}})));
        assert!(oauth_pending(&json!({"status": "pending"})));
        for status in ["complete", "failed", "expired", "unknown"] {
            assert!(!oauth_pending(&json!({"data": {"status": status}})));
        }
    }

    #[test]
    fn managed_endpoint_is_removed_with_generation() {
        let proxy = OpenCodeProxy::managed().unwrap();
        let generation = "00000000-0000-0000-0000-000000000001";
        proxy.publish(12345, "test-password", generation).unwrap();
        assert_eq!(proxy.endpoint(Some(generation)).unwrap().port, 12345);
        proxy.unpublish(generation);
        assert!(proxy.endpoint(Some(generation)).is_none());
    }

    #[test]
    fn readiness_requires_native_v2_identity() {
        assert_eq!(info_version(&json!({"version":"2.1.3-beta.1"})), Some("2.1.3-beta.1"));
        assert_eq!(info_version(&json!({"version":"1.2.3"})), Some("1.2.3"));
        assert_eq!(info_version(&json!({"version":""})), None);
        assert_eq!(info_version(&json!({"version":" \t"})), None);
        assert_eq!(info_version(&json!({})), None);
    }
}


// A scoped package mutation must not infer a provider profile from the UI.
#[cfg(test)]
mod published_profile_tests {
    use super::*;
    #[test]
    fn native_publication_retains_actual_profile_and_generation() {
        let proxy=OpenCodeProxy::managed().unwrap();
        proxy.publish_for_runtime_scoped("app:linux:debian",12341,"secret","g-work",Some("work")).unwrap();
        assert_eq!(proxy.generation_for_runtime("app:linux:debian").as_deref(),Some("g-work"));
        assert_eq!(proxy.profile_for_generation("g-work").as_deref(),Some("work"));
        proxy.publish_for_runtime_scoped("app:linux:debian",12342,"secret","g-personal",Some("personal")).unwrap();
        assert_eq!(proxy.generation_for_runtime("app:linux:debian").as_deref(),Some("g-personal"));
        assert_eq!(proxy.profile_for_generation("g-personal").as_deref(),Some("personal"));
        proxy.unpublish("g-work");
        assert!(proxy.profile_for_generation("g-work").is_none());
        assert_eq!(proxy.generation_for_runtime("app:linux:debian").as_deref(),Some("g-personal"));
    }
}

#[cfg(test)]
mod reaper_and_wake_tests {
    use super::*;
    use crate::session_runtime::host_requests::{HostRequests, Receipt};

    #[test]
    fn used_then_idle_generation_is_not_policy_protected() {
        let proxy = OpenCodeProxy::managed().unwrap();
        proxy.publish_for_runtime_scoped("app:linux:debian", 12345, "secret", "gen-1", Some("default")).unwrap();
        let ep = proxy.endpoint(Some("gen-1")).unwrap();
        {
            let _activity = ep.admit_activity().expect("activity lease");
            assert!(proxy.policy_protected("gen-1"));
        }
        // Used previously, now idle with no in-flight requests, reads, or OAuth -> must be reapable.
        assert!(!proxy.policy_protected("gen-1"));
        {
            let _read = ep.admit_read().expect("read lease");
            assert!(proxy.policy_protected("gen-1"));
        }
        assert!(!proxy.policy_protected("gen-1"));
    }

    #[tokio::test]
    async fn sleeping_forward_triggers_host_prepare_request() {
        let proxy = OpenCodeProxy::managed().unwrap();
        let broker = HostRequests::new("a".repeat(64)).unwrap();
        proxy.attach_host_requests(broker.clone());
        let p = proxy.clone();
        let req = Request::builder()
            .uri("/api/opencode/x/health")
            .header("x-agclio-profile", "work")
            .body(axum::body::Body::empty())
            .unwrap();
        let task = tokio::spawn(async move { forward(State(p), req).await });
        let emitted = broker.next().await.expect("prepare host request");
        assert_eq!(emitted["request"]["kind"], "prepare");
        assert_eq!(emitted["request"]["provider"], "opencode");
        assert_eq!(emitted["request"]["profile"], "work");
        let id = emitted["requestId"].as_u64().unwrap();
        assert!(broker.complete(Receipt {
            request_id: id,
            success: false,
            result: serde_json::Value::Null,
            error: Some("host waking declined in test".into()),
        }));
        let resp = task.await.unwrap();
        assert_eq!(resp.status(), StatusCode::SERVICE_UNAVAILABLE);
    }
}
