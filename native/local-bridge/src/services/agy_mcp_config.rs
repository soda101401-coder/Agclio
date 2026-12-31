//! AGY Hub user MCP configuration. Android uses the real CLI's storage
//! volume, not the unmounted guest rootfs shadow of HOME.
use super::agy_extras::lock_runtime_storage;
use super::mcp_memory::{persistence_scope, SharedStoreState};
use super::storage::{resolve_profile, ProfileLocks};
#[path = "agy_mcp_edit.rs"]
mod edit;
use crate::session_runtime::host_requests::HostRequests;
use axum::{
    extract::State,
    http::{HeaderMap, Method, StatusCode},
    response::{IntoResponse, Response},
    routing::{any,post},
    Json, Router,
};
use serde_json::{json, Value};
use std::{
    fs::{self, OpenOptions},
    io::{self, Write},
    os::unix::fs::{MetadataExt, OpenOptionsExt},
    path::{Path, PathBuf},
    time::UNIX_EPOCH,
};

#[derive(Clone)]
struct ConfigState {
    home_dir: PathBuf,
    host: Option<HostRequests>,
    locks: ProfileLocks,
}

pub(super) fn routes<S: Clone + Send + Sync + 'static>(home_dir: PathBuf, host: Option<HostRequests>) -> Router<S> {
    Router::new()
        .route("/api/mcp/config", any(mcp_config))
        .route("/api/mcp/config/edit",post(edit::perform))
        .with_state(ConfigState { home_dir, host, locks: ProfileLocks::new() })
}

fn mcp_config_paths(home: &Path) -> [PathBuf; 2] {
    ["config", "antigravity"].map(|dir| home.join(".gemini").join(dir).join("mcp_config.json"))
}

fn directory_stamp(path: &Path) -> io::Result<String> {
    if path.canonicalize()? != path {
        return Err(io::Error::new(io::ErrorKind::PermissionDenied, "Redirected AGY configuration scope"));
    }
    let metadata = fs::symlink_metadata(path)?;
    if !metadata.is_dir() {
        return Err(io::Error::new(io::ErrorKind::InvalidData, "Invalid AGY configuration scope"));
    }
    Ok(format!("{}:{}", metadata.dev(), metadata.ino()))
}

fn managed_home(root: &Path, runtime: &str, profile: &str, install_identity: &str) -> io::Result<PathBuf> {
    let root = root.canonicalize()?;
    let (installation, home) = if runtime == "app:termux" && profile == "default" {
        let home = root.join("home");
        (home.clone(), home)
    } else if let Some(distro) = runtime.strip_prefix("app:linux:").filter(|distro|
        distro.starts_with("agclio-") && distro.len() <= 80 &&
        distro.bytes().all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'-')
    ).filter(|_| persistence_scope::shared_profile(profile)) {
        (
            root.join("linux-runtimes").join(distro),
            root.join("agent-data/profiles").join(profile).join("agy-home"),
        )
    } else {
        return Err(io::Error::new(io::ErrorKind::InvalidInput, "Unsupported AGY MCP runtime/profile"));
    };
    if directory_stamp(&installation)? != install_identity {
        return Err(io::Error::new(io::ErrorKind::WouldBlock, "AGY installation changed"));
    }
    directory_stamp(&home)?;
    // An absent config is valid; an existing redirected native directory is not.
    for path in [home.join(".gemini"), home.join(".gemini/config"), home.join(".gemini/antigravity")] {
        match directory_stamp(&path) {
            Ok(_) => {}
            Err(err) if err.kind() == io::ErrorKind::NotFound
                && fs::symlink_metadata(&path).is_err_and(|e| e.kind() == io::ErrorKind::NotFound) => {}
            Err(err) => return Err(err),
        }
    }
    Ok(home)
}

// Resolve a legacy config only when the primary file is absent, not when it is corrupt.
fn valid_mcp_config(value: &Value) -> bool {
    value.as_object().is_some_and(|obj| obj.get("mcpServers").is_none_or(Value::is_object))
}

fn read_mcp_config(home: &Path) -> io::Result<(PathBuf, Value)> {
    let paths = mcp_config_paths(home);
    for path in &paths {
        match fs::symlink_metadata(path) {
            Ok(meta) if !meta.is_file() => return Err(io::Error::new(io::ErrorKind::InvalidData, "MCP configuration is not a regular file")),
            Ok(_) => {
                let content = fs::read_to_string(path)?;
                if content.trim().is_empty() {
                    return Ok((path.clone(), json!({"mcpServers": {}})));
                }
                let value: Value = serde_json::from_str(&content).map_err(|err| io::Error::new(io::ErrorKind::InvalidData, err))?;
                if !valid_mcp_config(&value) {
                    return Err(io::Error::new(io::ErrorKind::InvalidData, "Invalid MCP configuration"));
                }
                return Ok((path.clone(), value));
            }
            Err(e) if e.kind() == io::ErrorKind::NotFound => {}
            Err(e) => return Err(e),
        }
    }
    Ok((paths[0].clone(), json!({"mcpServers": {}})))
}

fn decode_mcp_config(body: Value) -> io::Result<Value> {
    let value = if let Some(content) = body.get("content") {
        let text = content.as_str().ok_or_else(|| io::Error::other("content must be a JSON string"))?;
        serde_json::from_str(text).map_err(io::Error::other)?
    } else if let Some(config) = body.get("config") {
        config.clone()
    } else {
        body
    };
    if !valid_mcp_config(&value) {
        return Err(io::Error::other("Invalid MCP configuration"));
    }
    Ok(value)
}

fn write_mcp_config(path: &Path, value: &Value) -> io::Result<()> {
    let parent = path.parent().ok_or_else(|| io::Error::other("Missing MCP config directory"))?;
    fs::create_dir_all(parent)?;
    let bytes = serde_json::to_vec_pretty(value).map_err(io::Error::other)?;
    let stamp = std::time::SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or_default().as_nanos();
    let temporary = parent.join(format!(".mcp-config-{}-{stamp}.tmp", std::process::id()));
    let mut file = OpenOptions::new().write(true).create_new(true).mode(0o600).open(&temporary)?;
    let result = (|| {
        file.write_all(&bytes)?;
        file.sync_all()?;
        drop(file);
        fs::rename(&temporary, path)?;
        Ok(())
    })();
    if result.is_err() { let _ = fs::remove_file(&temporary); }
    result
}

fn mcp_error(status: StatusCode, error: &str) -> Response {
    (status, Json(json!({"success": false, "error": error}))).into_response()
}

fn storage_error(error: io::Error) -> Response {
    let (status, message) = match error.kind() {
        io::ErrorKind::PermissionDenied => (StatusCode::FORBIDDEN, "Native MCP configuration access denied"),
        io::ErrorKind::AlreadyExists => (StatusCode::CONFLICT, "Native MCP configuration changed; refresh before editing"),
        io::ErrorKind::WouldBlock | io::ErrorKind::NotFound => (StatusCode::CONFLICT, "Native MCP configuration scope changed or is unavailable"),
        io::ErrorKind::InvalidInput | io::ErrorKind::InvalidData => (StatusCode::UNPROCESSABLE_ENTITY, "Invalid native MCP configuration or scope"),
        _ => (StatusCode::INTERNAL_SERVER_ERROR, "Native MCP configuration I/O failed"),
    };
    mcp_error(status, message)
}

const BROWSER_NAME: &str = "web_preview_mcp";
const PHONE_NAME: &str = "android_automation_mcp";
fn app_listener_transport(config:&Value,path:&str)->bool {
    let Some(url)=config["serverUrl"].as_str().and_then(|raw|url::Url::parse(raw).ok()) else{return false};
    config.as_object().is_some_and(|o|o.len()==2)
        &&url.scheme()=="http"&&url.host_str()==Some("127.0.0.1")&&url.port().is_some()
        &&url.path()==path&&url.username().is_empty()&&url.password().is_none()
        &&url.query().is_none()&&url.fragment().is_none()
        &&config["headers"].as_object().is_some_and(|h|h.len()==1
            &&h.get("X-Device-Id").and_then(Value::as_str).is_some_and(|id|id.len()>5))
}
fn browser_transport(config:&Value)->bool { app_listener_transport(config,"/web-preview") }
fn prepare_browser(servers:&mut Value, wanted:&Value)->bool {
    let Some(rows)=servers.as_object_mut() else{return false};
    // The shared catalog's canonical/legacy registration remains its own owner's
    // responsibility. Do not create a second endpoint or overwrite a foreign config.
    if rows.iter().any(|(name,row)| name!=BROWSER_NAME&&(
        name.eq_ignore_ascii_case(BROWSER_NAME)||name=="agclio_web_preview__f41816253014"
        ||name=="agclio_web_preview_mcp_f41816253014"||row["serverUrl"]==wanted["serverUrl"])) {return false}
    if let Some(existing)=rows.get(BROWSER_NAME) {
        if existing==wanted||!browser_transport(existing)||existing["headers"]!=wanted["headers"] {return false}
    }
    rows.insert(BROWSER_NAME.into(),wanted.clone());true
}

fn prepare_phone(servers:&mut Value,wanted:&Value)->bool {
    let Some(rows)=servers.as_object_mut() else{return false};
    // A separately managed registration (including the older catalog-derived name)
    // owns its transport. Do not publish a duplicate or mutate user config.
    if rows.iter().any(|(name,row)|name!=PHONE_NAME&&(
        name.eq_ignore_ascii_case(PHONE_NAME)||row["serverUrl"]==wanted["serverUrl"]||
        app_listener_transport(row,"/android")&&row["headers"]==wanted["headers"])) {return false}
    if let Some(existing)=rows.get(PHONE_NAME) {
        if existing==wanted||!app_listener_transport(existing,"/android")||
            existing["headers"]!=wanted["headers"] {return false}
    }
    rows.insert(PHONE_NAME.into(),wanted.clone());true
}

async fn mcp_config(
    State(state): State<ConfigState>,
    headers: HeaderMap,
    method: Method,
    body: Option<Json<Value>>,
) -> Response {
    if method != Method::GET && method != Method::POST {
        return StatusCode::METHOD_NOT_ALLOWED.into_response();
    }
    // Cold Hub launch reads its MCP file before the first readiness event.
    // Resolve and lock the same real volume as the native configuration editor.
    if method == Method::POST && body.as_ref().is_some_and(|v| v.0.get("prepareVideo").is_some()||v.0.get("prepareBrowser").is_some()||v.0.get("preparePhone").is_some()) {
        let request=&body.as_ref().unwrap().0;
        if !request.as_object().is_some_and(|o|o.keys().all(|k|k=="prepareVideo"||k=="prepareBrowser"||k=="preparePhone"))
            ||request.get("prepareVideo").is_some_and(|v|v!=true)
            ||request.get("prepareBrowser").is_some_and(|v|!browser_transport(v))
            ||request.get("preparePhone").is_some_and(|v|!app_listener_transport(v,"/android")) {
            return mcp_error(StatusCode::BAD_REQUEST,"Invalid built-in MCP transport");
        }
        let browser=request.get("prepareBrowser").cloned();
        let phone=request.get("preparePhone").cloned();
        let video=state.host.as_ref().and_then(|host| host.video()).cloned().filter(|_|request["prepareVideo"]==true);
        if browser.is_none()&&video.is_none()&&phone.is_none(){
            return mcp_error(StatusCode::SERVICE_UNAVAILABLE,"Local Video Studio unavailable");
        }
        let access = match ConfigAccess::resolve(state, headers).await {
            Ok(access) => access,
            Err(response) => return response,
        };
        return match access.run(move |home| {
            let (path, mut config) = read_mcp_config(home)?;
            let name = crate::services::video_transport::NAME;
            let mut changed=false;
            if let Some(next) = video.and_then(|v|v.transport(&config["mcpServers"], crate::session_runtime::types::ProviderId::Agy)) {
                config["mcpServers"][name] = next;
                changed=true;
            }
            if let Some(wanted)=browser {
                if config.get("mcpServers").is_none(){config["mcpServers"]=json!({});}
                changed|=prepare_browser(&mut config["mcpServers"],&wanted);
            }
            if let Some(wanted)=phone {
                if config.get("mcpServers").is_none(){config["mcpServers"]=json!({});}
                changed|=prepare_phone(&mut config["mcpServers"],&wanted);
            }
            if changed {
                write_mcp_config(&path, &config)?;
                if read_mcp_config(home)?.1 != config {
                    return Err(io::Error::other("AGY built-in MCP write unconfirmed"));
                }
            }
            Ok(())
        }).await {
            Ok(()) => Json(json!({"success":true})).into_response(),
            Err(response) => response,
        };
    }
    let (decoded, expected) = if method == Method::POST {
        let Some(Json(body)) = body else {
            return mcp_error(StatusCode::BAD_REQUEST, "Missing JSON body");
        };
        let expected = match body.get("expectedContent") {
            Some(Value::String(text)) => match serde_json::from_str::<Value>(text) {
                Ok(value) if valid_mcp_config(&value) => Some(value),
                _ => return mcp_error(StatusCode::BAD_REQUEST, "Invalid original MCP configuration"),
            },
            None => None,
            Some(_) => return mcp_error(StatusCode::BAD_REQUEST, "Invalid original MCP configuration"),
        };
        match decode_mcp_config(body) {
            Ok(value) => (Some(value), expected),
            Err(_) => return mcp_error(StatusCode::BAD_REQUEST, "Invalid MCP configuration"),
        }
    } else {
        (None, None)
    };
    let apply = move |home: &Path| -> io::Result<Value> {
        let (path, current) = read_mcp_config(home)?;
        if let Some(value) = decoded {
            if expected.as_ref().is_some_and(|base| base != &current) {
                return Err(io::Error::new(io::ErrorKind::AlreadyExists, "Native MCP configuration changed"));
            }
            write_mcp_config(&path, &value)?;
            Ok(json!({"success": true, "path": path}))
        } else {
            Ok(json!({"success": true, "path": path, "content": current.to_string(), "config": current}))
        }
    };
    match ConfigAccess::resolve(state, headers).await {
        Ok(access) => match access.run(apply).await {
            Ok(receipt) => Json(receipt).into_response(), Err(response) => response,
        },
        Err(response) => response,
    }
}

/// The original platform/volume stamp is reused by each stage of a single
/// native configuration mutation. No second path resolver or host probe.
#[derive(Clone)]
enum ConfigAccess {
    Android { host: HostRequests, stamp: Value, path: PathBuf, runtime: String, profile: String, lock: std::sync::Arc<tokio::sync::RwLock<()>> },
    Remote { path: PathBuf, headers: HeaderMap, profile: String, lock: std::sync::Arc<tokio::sync::RwLock<()>> },
}
impl ConfigAccess {
    async fn resolve(state: ConfigState, headers: HeaderMap) -> Result<Self,Response> {
        let profile = resolve_profile(&headers).map_err(storage_error)?;
        let lock = state.locks.for_profile(&profile);
        let path = state.home_dir;
        if let Some(host) = state.host.filter(HostRequests::has_android_binding) {
            let runtime = headers.get("x-agclio-agy-mcp-runtime").and_then(|h| h.to_str().ok())
                .ok_or_else(|| mcp_error(StatusCode::BAD_REQUEST,"Missing Android AGY MCP binding"))?.to_owned();
            let stamp = host.selected_runtime_stamp(&profile,&runtime).await
                .map_err(|_| mcp_error(StatusCode::CONFLICT,"Selected Android AGY runtime changed"))?;
            Ok(Self::Android{host,stamp,path,runtime,profile,lock})
        } else { Ok(Self::Remote{path,headers,profile,lock}) }
    }
    fn profile(&self) -> &str {
        match self { Self::Android{profile,..}|Self::Remote{profile,..}=>profile }
    }
    fn runtime(&self) -> Option<&str> {
        match self { Self::Android{runtime,..}=>Some(runtime),Self::Remote{..}=>None }
    }
    async fn run<T:Send+'static>(&self,apply:impl FnOnce(&Path)->io::Result<T>+Send+'static)->Result<T,Response>{
        let access=self.clone();
        // Serialize a real disk read/CAS/write with the old raw route too;
        // do not hold this storage lock across a network reload.
        let lock=match self{Self::Android{lock,..}|Self::Remote{lock,..}=>lock.clone()};
        let guard=lock.write_owned().await;
        let job=tokio::task::spawn_blocking(move|| {
            let _guard=guard;
            match access {
            Self::Android{host,stamp,path,runtime,profile,..}=>host.with_selected_runtime_stamp(&stamp,||{
                let lease_root=crate::bootstrap::persistence_lease_root()
                    .ok_or_else(||io::Error::new(io::ErrorKind::WouldBlock,"Missing Android storage lease directory"))?;
                let environment=runtime.strip_prefix("app:linux:").unwrap_or("termux");
                let _storage=lock_runtime_storage(&lease_root,environment)?;
                let install_identity=stamp["installIdentity"].as_str()
                    .ok_or_else(||io::Error::new(io::ErrorKind::WouldBlock,"Missing AGY installation identity"))?;
                apply(&managed_home(&path,&runtime,&profile,install_identity)?)
            }),
            Self::Remote{path,headers,..}=>{
                let state=SharedStoreState{home_dir:path,memory_namespace:None};
                persistence_scope::with_scope(&state,&headers,|scoped|apply(&scoped.home_dir))
            }
            }
        });
        match job.await {
            Ok(Ok(receipt))=>Ok(receipt),Ok(Err(error))=>Err(storage_error(error)),
            Err(_)=>Err(mcp_error(StatusCode::INTERNAL_SERVER_ERROR,"MCP configuration task stopped")),
        }
    }
}

#[cfg(test)]
mod mcp_config_tests {
    use super::*;

    #[test]
    fn browser_cold_transport_preserves_other_owners_and_rotates_only_exact_host() {
        let browser=|port|json!({"serverUrl":format!("http://127.0.0.1:{port}/web-preview"),"headers":{"X-Device-Id":"fixture"}});
        let mut servers=json!({"native":{"command":"other"}});
        let first=browser(1234);let next=browser(2345);
        assert!(browser_transport(&first));assert!(prepare_browser(&mut servers,&first));
        assert!(!prepare_browser(&mut servers,&first));assert!(prepare_browser(&mut servers,&next));
        assert_eq!(servers[BROWSER_NAME],next);assert_eq!(servers["native"]["command"],"other");
        servers[BROWSER_NAME]["disabled"]=json!(true);
        assert!(!prepare_browser(&mut servers,&first));assert_eq!(servers[BROWSER_NAME]["disabled"],true);
        let mut shared=json!({"agclio_web_preview__f41816253014":first});
        assert!(!prepare_browser(&mut shared,&next));assert!(shared.get(BROWSER_NAME).is_none());
    }

    #[test]
    fn phone_cold_registration_is_idempotent_and_never_overwrites_other_owners() {
        let phone=|port|json!({"serverUrl":format!("http://127.0.0.1:{port}/android"),"headers":{"X-Device-Id":"fixture"}});
        let first=phone(1234);let next=phone(2345);
        assert!(app_listener_transport(&first,"/android"));
        assert!(!app_listener_transport(&first,"/web-preview"));
        let mut servers=json!({"native":{"command":"private"}});
        assert!(prepare_phone(&mut servers,&first));
        assert!(!prepare_phone(&mut servers,&first));
        assert!(prepare_phone(&mut servers,&next));
        assert_eq!(servers[PHONE_NAME],next);
        assert_eq!(servers["native"]["command"],"private");
        servers[PHONE_NAME]["disabled"]=json!(true);
        assert!(!prepare_phone(&mut servers,&first));
        assert_eq!(servers[PHONE_NAME]["disabled"],true);
        let mut shared=json!({"agclio_android_auto_123456789abc":first});
        assert!(!prepare_phone(&mut shared,&next));
        assert!(shared.get(PHONE_NAME).is_none());
        let mut custom=json!({(PHONE_NAME):{"command":"my-phone"}});
        assert!(!prepare_phone(&mut custom,&next));
        assert_eq!(custom[PHONE_NAME]["command"],"my-phone");
    }
    #[test]
    fn legacy_content_round_trip_and_corrupt_primary_are_safe() {
        let home = tempfile::tempdir().unwrap();
        let [primary, legacy] = mcp_config_paths(home.path());
        let config = json!({"mcpServers": {"private": {"command": "server"}}, "other": true});
        let parsed = decode_mcp_config(json!({"content": config.to_string()})).unwrap();
        assert_eq!(parsed, config);
        assert!(decode_mcp_config(json!({"content": "{invalid"})).is_err());
        write_mcp_config(&legacy, &parsed).unwrap();
        assert_eq!(read_mcp_config(home.path()).unwrap(), (legacy.clone(), config.clone()));
        assert!(!primary.exists());
        fs::create_dir_all(primary.parent().unwrap()).unwrap();
        fs::write(&primary, "{corrupt").unwrap();
        assert!(read_mcp_config(home.path()).is_err());
        assert_eq!(fs::read_to_string(&primary).unwrap(), "{corrupt");
        assert_eq!(serde_json::from_str::<Value>(&fs::read_to_string(legacy).unwrap()).unwrap(), config);
    }

    #[test]
    fn empty_primary_mcp_config_treated_as_empty_servers() {
        let home = tempfile::tempdir().unwrap();
        let [primary, _legacy] = mcp_config_paths(home.path());
        fs::create_dir_all(primary.parent().unwrap()).unwrap();
        fs::write(&primary, "").unwrap();
        assert_eq!(read_mcp_config(home.path()).unwrap(), (primary, json!({"mcpServers": {}})));
    }
    #[test]
    fn independent_linux_config_ignores_the_shadow_home_and_other_profiles() {
        let temp = tempfile::tempdir().unwrap();
        let root = temp.path();
        let installation = root.join("linux-runtimes/agclio-test");
        let shadow = installation.join("rootfs/root");
        let current = root.join("agent-data/profiles/work/agy-home");
        let other = root.join("agent-data/profiles/other/agy-home");
        for (home, label) in [(&shadow, "shadow"), (&other, "other")] {
            let [file, _] = mcp_config_paths(home);
            write_mcp_config(&file, &json!({"mcpServers":{label:{"enabled":true}}})).unwrap();
        }
        fs::create_dir_all(&current).unwrap();
        let [primary, legacy] = mcp_config_paths(&current);
        let config = json!({"mcpServers":{"mine":{"enabled":true}}});
        write_mcp_config(&legacy, &config).unwrap();
        let stamp = directory_stamp(&installation).unwrap();
        let home = managed_home(root, "app:linux:agclio-test", "work", &stamp).unwrap();
        assert_eq!(read_mcp_config(&home).unwrap(), (legacy, config));
        assert!(!primary.exists());
        assert!(managed_home(root, "app:linux:agclio-test", "work", "0:0").is_err());
        assert!(managed_home(root, "app:linux:agclio-test", "../work", &stamp).is_err());
    }

    #[test]
    fn native_termux_home_never_resolves_another_profile_or_redirect() {
        let temp = tempfile::tempdir().unwrap();
        let root = temp.path();
        fs::create_dir(root.join("home")).unwrap();
        let stamp = directory_stamp(&root.join("home")).unwrap();
        assert_eq!(managed_home(root, "app:termux", "default", &stamp).unwrap(), root.join("home"));
        assert!(managed_home(root, "app:termux", "work", &stamp).is_err());
        std::os::unix::fs::symlink(root.join("absent"), root.join("home/.gemini")).unwrap();
        assert!(managed_home(root, "app:termux", "default", &stamp).is_err());
    }
}
