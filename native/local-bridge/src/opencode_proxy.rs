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

type Health = Arc<tokio::sync::Mutex<(tokio::time::Instant, Option<String>)>>;
type OAuthSlot = Arc<tokio::sync::Mutex<Option<NativeOAuth>>>;
type OAuthKey = (Option<String>, String);

struct NativeOAuth {
    request: serde_json::Value,
    attempt_id: String,
    reply: serde_json::Value,
}
const HEALTH_TTL: Duration = Duration::from_secs(3);
const HEALTH_TIMEOUT: Duration = Duration::from_millis(850);

const PREFIX: &str = "/api/opencode/x";
const GENERATION_HEADER: &str = "x-agclio-opencode-generation";
#[derive(Deserialize)]
struct Endpoint {
    port: u16,
    password: String,
    #[serde(default)]
    generation: Option<String>,
}

impl Endpoint {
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
    Instances(PathBuf),
    Owned(Arc<Endpoint>, Arc<AtomicBool>),
}

#[derive(Clone)]
pub(crate) struct OpenCodeProxy {
    client: Client,
    upstream: Upstream,
    listener_port: u16,
    health: Arc<std::sync::Mutex<std::collections::BTreeMap<String, Health>>>,
    oauth: Arc<std::sync::Mutex<std::collections::BTreeMap<OAuthKey, OAuthSlot>>>,
    owner:Option<crate::agy_hub_owner::Identity>,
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
            password: password.to_owned(),
            generation: None,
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
            Self::with_upstream(Upstream::Instances(path))
        } else {
            Self::with_upstream(Upstream::Published(path))
        }
    }

    fn with_upstream(upstream: Upstream) -> Result<Self, Box<dyn Error>> {
        Ok(Self {
            upstream,
            listener_port: 0,
            health: Arc::default(),
            oauth: Arc::default(),
            owner:None,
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
            Upstream::Instances(directory) => {
                let generation = generation?;
                if generation.len() != 36 || !generation.bytes().all(|b| b.is_ascii_hexdigit() || b == b'-') {
                    return None;
                }
                let endpoint = Endpoint::read(&directory.join(format!("{generation}.json")))?;
                if endpoint.generation.as_deref() != Some(generation) { return None; }
                Arc::new(endpoint)
            }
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

    async fn forget_oauth(&self, key: OAuthKey, attempt_id: &str) {
        let slot = self.oauth.lock().unwrap().get(&key).cloned();
        if let Some(slot) = slot {
            let mut attempt = slot.lock().await;
            if attempt.as_ref().is_some_and(|previous| previous.attempt_id == attempt_id) {
                *attempt = None;
            }
        }
    }

    pub(crate) fn manages_instances(&self) -> bool {
        matches!(self.upstream, Upstream::Instances(_))
    }

    pub(crate) async fn startup_version(&self, port: u16, password: &str) -> Option<String> {
        probe_version(&self.client, &Endpoint { port, password: password.to_owned(), generation: None }).await
    }

    pub(crate) fn publish(&self, port: u16, password: &str, generation: &str, version: &str) -> std::io::Result<PathBuf> {
        use std::io;
        let Upstream::Instances(directory) = &self.upstream else {
            return Err(io::Error::other("OpenCode instance directory is unavailable"));
        };
        let mut file = tempfile::NamedTempFile::new_in(directory)?;
        serde_json::to_writer(file.as_file_mut(), &json!({
            "port": port, "password": password, "generation": generation
        }))?;
        let path = directory.join(format!("{generation}.json"));
        file.persist_noclobber(&path).map_err(|failure| failure.error)?;
        self.health.lock().unwrap().insert(generation.to_owned(), Arc::new(tokio::sync::Mutex::new(
            (tokio::time::Instant::now(), Some(version.to_owned())))));
        Ok(path)
    }

    pub(crate) fn unpublish(&self, generation: &str, path: &Path) {
        let _ = std::fs::remove_file(path);
        self.health.lock().unwrap().remove(generation);
        self.oauth.lock().unwrap().retain(|(owner, _), _| owner.as_deref() != Some(generation));
    }

    async fn observed_version(&self, endpoint: &Endpoint) -> Option<String> {
        let health = endpoint.generation.as_ref()
            .and_then(|generation| self.health.lock().unwrap().get(generation).cloned());
        let Some(health) = health else {
            // Managed generations are admitted by publish and retired by unpublish.
            // A stale endpoint read must not recreate a health observation.
            if self.manages_instances() { return None; }
            return tokio::time::timeout(HEALTH_TIMEOUT, probe_version(&self.client, endpoint))
                .await.ok().flatten();
        };
        let mut observation = health.lock().await;
        if observation.0.elapsed() >= HEALTH_TTL {
            let version = tokio::time::timeout(HEALTH_TIMEOUT, probe_version(&self.client, endpoint))
                .await.ok().flatten();
            *observation = (tokio::time::Instant::now(), version);
        }
        // The process may have exited during the request.
        if endpoint.generation.as_ref().is_some_and(|generation|
            self.health.lock().unwrap().get(generation).is_some_and(|current| Arc::ptr_eq(current, &health))) {
            observation.1.clone()
        } else {
            None
        }
    }

    pub(crate) async fn reload(&self, headers: &HeaderMap) -> Result<(), StatusCode> {
        let endpoint = self.request_endpoint(headers)?;
        let response = self.client
            .post(format!("http://127.0.0.1:{}/api/location/reload", endpoint.port))
            .basic_auth("opencode", Some(&endpoint.password))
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
    let endpoint = Arc::new(Endpoint {port,password,generation:None});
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

fn failure(status: StatusCode, error: &str) -> Response {
    (
        status,
        Json(json!({
            "success": false,
            "error": error,
            "opencode_unavailable": status.is_server_error()
        })),
    )
        .into_response()
}

fn info_version(info: &serde_json::Value) -> Option<&str> {
    info.get("version")?.as_str().filter(|version| !version.trim().is_empty())
}

async fn status(State(upstream): State<OpenCodeProxy>, headers: HeaderMap) -> Response {
    let endpoint = match upstream.request_endpoint(&headers) {
        Ok(endpoint) => endpoint,
        Err(status) => return failure(status, "OpenCode binding is unavailable"),
    };
    match upstream.observed_version(&endpoint).await {
        Some(version) => Json(json!({"success":true,"installed":true,"running":true,"version":version})).into_response(),
        None => failure(StatusCode::SERVICE_UNAVAILABLE,"OpenCode did not return native status"),
    }
}


async fn probe_version(client:&Client, endpoint:&Endpoint)->Option<String> {
    let mut response = client.get(format!("http://127.0.0.1:{}/api/info", endpoint.port))
        .basic_auth("opencode",Some(&endpoint.password)).timeout(Duration::from_secs(5)).send().await.ok()?;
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
        Err(status) => return failure(status, "OpenCode binding is unavailable"),
    };
    let result=async{
        let mut response=upstream.client.get(format!("http://127.0.0.1:{}/api/credential",endpoint.port))
            .basic_auth("opencode",Some(&endpoint.password)).timeout(Duration::from_secs(20)).send().await.ok()?;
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
        Err(status) => return failure(status, "OpenCode binding is unavailable"),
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
        let slots: Vec<_> = upstream.oauth.lock().unwrap().iter()
            .filter(|((owner, _), _)| owner.as_deref() == Some(generation))
            .map(|(_, slot)| slot.clone()).collect();
        let mut matched = false;
        for slot in slots {
            let attempt = slot.lock().await;
            if attempt.as_ref().is_some_and(|attempt| matches_callback(&attempt.reply, &target)) {
                matched = true;
                break;
            }
        }
        matched
    } else {
        upstream.owner.is_some_and(|owner| crate::agy_hub_owner::owned_listeners(owner, port).is_ok())
    };
    if !owned {
        return failure(StatusCode::CONFLICT, "OAuth callback does not belong to the active OpenCode authorization");
    }
    if target.set_host(Some("127.0.0.1")).is_err(){return failure(StatusCode::BAD_REQUEST,"Invalid callback host");}
    target.set_fragment(None);
    // No credentials, redirects or callback response body leave this request.
    match upstream.client.get(target).timeout(Duration::from_secs(20)).send().await{
        Ok(response) if response.status().is_success()||response.status().is_redirection()=>
            Json(json!({"success":true,"status":response.status().as_u16()})).into_response(),
        _=>failure(StatusCode::BAD_GATEWAY,"OpenCode OAuth callback failed or expired"),
    }
}

async fn forward(State(upstream): State<OpenCodeProxy>, request: Request) -> Response {
    let endpoint = match upstream.request_endpoint(request.headers()) {
        Ok(endpoint) => endpoint,
        Err(status) => return failure(status, "OpenCode binding is unavailable"),
    };
    let Some(target) = target(&request, endpoint.port) else {
        return failure(StatusCode::BAD_REQUEST, "Invalid OpenCode API path");
    };
    if request.method() == axum::http::Method::POST && oauth_start_path(&target) {
        return start_oauth(upstream, endpoint, target, request).await;
    }
    if request.method() == axum::http::Method::DELETE && oauth_status_path(&target) {
        let cancelled = oauth_attempt_key(&endpoint, &target);
        let response = relay(&upstream.client, request, target, |outbound| {
            outbound.basic_auth("opencode", Some(&endpoint.password))
        }).await.unwrap_or_else(|_| failure(StatusCode::BAD_GATEWAY, "OpenCode did not answer"));
        if response.status().is_success() {
            if let Some((key, attempt_id)) = cancelled {
                upstream.forget_oauth(key, &attempt_id).await;
            }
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
        outbound.basic_auth("opencode", Some(&endpoint.password))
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
    let key = (endpoint.generation.clone(), target.as_str().to_owned());
    let slot = proxy.oauth.lock().unwrap().entry(key).or_default().clone();
    // A disconnected settings page does not abandon a native login start.
    // The slot serializes starts only for this provider/location/instance.
    match tokio::spawn(async move {
        let mut attempt = slot.lock().await;
        if let Some(previous) = attempt.as_ref() {
            let mut status_url = target.clone();
            if let Ok(mut segments) = status_url.path_segments_mut() {
                segments.push(&previous.attempt_id);
            }
            let response = match proxy.client.get(status_url)
                .basic_auth("opencode", Some(&endpoint.password)).timeout(Duration::from_secs(8)).send().await {
                Ok(response) => response,
                Err(_) => return failure(StatusCode::BAD_GATEWAY, "OpenCode authorization status unavailable"),
            };
            if !response.status().is_success() {
                if response.status() != StatusCode::NOT_FOUND {
                    return crate::loopback_proxy::stream_response(response);
                }
            } else {
                let status: serde_json::Value = match response.json().await {
                    Ok(status) => status,
                    Err(_) => return failure(StatusCode::BAD_GATEWAY, "OpenCode authorization status unavailable"),
                };
                if oauth_pending(&status) {
                    if previous.request == body {
                        return Json(previous.reply.clone()).into_response();
                    }
                    return failure(StatusCode::CONFLICT, "OpenCode already has an active authorization");
                }
                if !matches!(oauth_data(&status)["status"].as_str(), Some("complete" | "failed" | "expired")) {
                    return failure(StatusCode::BAD_GATEWAY, "OpenCode authorization status unavailable");
                }
            }
            *attempt = None;
        }
        let response = match proxy.client.post(target).basic_auth("opencode", Some(&endpoint.password))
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
        if let Some(id) = oauth_data(&reply)["attemptID"].as_str() {
            *attempt = Some(NativeOAuth { request: body,
                attempt_id: id.to_owned(), reply: reply.clone() });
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

fn oauth_attempt_key(endpoint: &Endpoint, target: &Url) -> Option<(OAuthKey, String)> {
    let mut base = target.clone();
    let id = base.path_segments()?.last()?.to_owned();
    base.path_segments_mut().ok()?.pop();
    Some(((endpoint.generation.clone(), base.to_string()), id))
}

fn oauth_pending(value: &serde_json::Value) -> bool {
    oauth_data(value)["status"] == "pending"
}

async fn wait_oauth_status(proxy: &OpenCodeProxy, endpoint: &Endpoint, target: Url) -> Response {
    let deadline = tokio::time::Instant::now() + Duration::from_secs(30);
    loop {
        let response = match proxy.client.get(target.clone())
            .basic_auth("opencode", Some(&endpoint.password))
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
            if let Some((key, id)) = oauth_attempt_key(endpoint, &target) {
                proxy.forget_oauth(key, &id).await;
            }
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
    #[tokio::test]
    async fn native_oauth_start_reuses_attempt_and_cancel_releases_it() {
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
            port, password: "test".into(), generation: None,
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
        for response in [first, duplicate] {
            assert!(response.status().is_success());
            let bytes = axum::body::to_bytes(response.into_body(), 1024 * 1024).await.unwrap();
            let body: serde_json::Value = serde_json::from_slice(&bytes).unwrap();
            assert_eq!(oauth_data(&body)["attemptID"], "attempt-1");
        }
        assert_eq!(starts.load(Ordering::SeqCst), 1);
        let different_account = forward(State(proxy.clone()), start("browser", "second")).await;
        assert_eq!(different_account.status(), StatusCode::CONFLICT);
        let other = forward(State(proxy.clone()), start("device", "first")).await;
        assert_eq!(other.status(), StatusCode::CONFLICT);
        let cancel = Request::builder().method("DELETE")
            .uri("/api/opencode/x/integration/github/connect/oauth/attempt-1?location%5Bdirectory%5D=%2Froot")
            .body(Body::empty()).unwrap();
        assert!(forward(State(proxy.clone()), cancel).await.status().is_success());
        assert!(forward(State(proxy), start("device", "first")).await.status().is_success());
        assert_eq!(starts.load(Ordering::SeqCst), 2);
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
        let endpoint = Endpoint { port: 1234, password: "test".into(), generation: Some("instance-a".into()) };
        let start = url("/api/integration/github/connect/oauth?location%5Bdirectory%5D=%2Froot");
        let status = url("/api/integration/github/connect/oauth/attempt?location%5Bdirectory%5D=%2Froot");
        let (key, id) = oauth_attempt_key(&endpoint, &status).unwrap();
        assert_eq!(key, (Some("instance-a".into()), start.to_string()));
        assert_eq!(id, "attempt");
        assert!(oauth_pending(&json!({"data": {"status": "pending"}})));
        assert!(oauth_pending(&json!({"status": "pending"})));
        for status in ["complete", "failed", "expired", "unknown"] {
            assert!(!oauth_pending(&json!({"data": {"status": status}})));
        }
    }

    #[tokio::test]
    async fn published_health_is_shared_and_removed_with_generation() {
        let directory = tempfile::tempdir().unwrap();
        std::fs::set_permissions(directory.path(), std::fs::Permissions::from_mode(0o700)).unwrap();
        let proxy = OpenCodeProxy::published(directory.path().to_path_buf()).unwrap();
        let generation = "00000000-0000-0000-0000-000000000001";
        let path = proxy.publish(12345, "test-password", generation, "native-version").unwrap();
        let endpoint = proxy.endpoint(Some(generation)).unwrap();
        assert_eq!(proxy.observed_version(&endpoint).await.as_deref(), Some("native-version"));
        proxy.unpublish(generation, &path);
        assert!(proxy.endpoint(Some(generation)).is_none());
        assert!(!proxy.health.lock().unwrap().contains_key(generation));
        assert_eq!(proxy.observed_version(&endpoint).await, None);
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
