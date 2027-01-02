//! Bind Git to an Android-selected runtime rather than the host PATH.
//! The authenticated caller supplies a complete, immutable launch prefix.
//! A request carries the binding generation; a concurrent switch cannot
//! silently run it with another guest HOME or another Git executable.
use axum::{
    extract::{Request, State},
    http::StatusCode,
    middleware::Next,
    response::{IntoResponse, Response},
    Json,
};
use serde::Deserialize;
use crate::session_runtime::host_requests::HostRequests;
use serde_json::json;
use super::fs_actions::{event_line, ProgressSender};
use std::{
    collections::BTreeMap,
    io,
    path::{Path, PathBuf},
    process::Stdio,
    sync::{Arc, Weak, atomic::{AtomicU64, Ordering}},
    time::Duration,
};
use tokio::{
    io::{AsyncRead, AsyncReadExt, AsyncWriteExt},
    process::Command,
    sync::RwLock,
    time::timeout,
};

#[derive(Clone, Debug, Deserialize, PartialEq, Eq)]
pub struct GitPlan {
    argv: Vec<String>,
    cwd: String,
    env: BTreeMap<String, String>,
    guest_root: String,
    #[serde(default)]
    persistence: Option<PersistencePlan>,
    #[serde(default)]
    native_read: Option<NativeGitPlan>,
    #[serde(default)]
    lease_environment: Option<String>,
    #[serde(default)]
    lease_identity: Option<String>,
}
#[derive(Clone, Debug, Deserialize, PartialEq, Eq)]
#[serde(deny_unknown_fields)]
struct CloneSelection {
    profile: String,
    runtime_id: String,
    install_identity: String,
    executor_revision: u64,
    owner_generation: String,
}
#[derive(Clone, Debug, Deserialize, PartialEq, Eq)]
struct PersistencePlan {
    environment: String,
    home_identity: String,
    git: String,
    #[serde(default)]
    native: Option<NativeGitPlan>,
}
#[derive(Clone, Debug, Deserialize, PartialEq, Eq)]
struct NativeGitPlan {
    git: String,
    cwd: String,
    env: BTreeMap<String, String>,
}

pub(super) struct Binding {
    generation: u64,
    current: Weak<RwLock<Option<Arc<Binding>>>>,
    host_requests: Option<HostRequests>,
    lease_paths: Option<(PathBuf,PathBuf)>,
    work: crate::session_runtime::work_admission::NativeWorkAdmission,
    core: PathBuf,
    root: PathBuf,
    plan: GitPlan,
}

#[derive(Clone)]
pub struct GitRuntime {
    core: Option<PathBuf>,
    root: PathBuf,
    current: Arc<RwLock<Option<Arc<Binding>>>>,
    host_requests: Option<HostRequests>,
    lease_root: Option<PathBuf>,
    work: crate::session_runtime::work_admission::NativeWorkAdmission,
    next: Arc<AtomicU64>,
}

tokio::task_local! {
    static BINDING: Arc<Binding>;
    static STANDALONE_ROOT: PathBuf;
}

impl GitRuntime {
    pub fn new(root: PathBuf) -> Self {
        Self {
            core: crate::bootstrap::runtime_core(),
            root,
            current: Arc::new(RwLock::new(None)),
            host_requests: None,
            lease_root: crate::bootstrap::persistence_lease_root(),
            work: Default::default(),
            next: Arc::new(AtomicU64::new(1)),
        }
    }

    pub(super) fn with_host_requests(mut self, host_requests: Option<HostRequests>) -> Self {
        self.host_requests = host_requests;
        self
    }

    pub(super) fn with_work_admission(mut self, work: crate::session_runtime::work_admission::NativeWorkAdmission) -> Self {
        self.work = work;
        self
    }

    /// Maintenance uses the same captured runtime binding as a request.
    /// The weak owner ends the loop when the checkpoint router is dropped.
    pub(super) fn start_checkpoint_maintenance(&self,state:super::mcp_memory::SharedStoreState){
        let Ok(handle)=tokio::runtime::Handle::try_current()else{return;};
        let current=Arc::downgrade(&self.current);
        let host=self.core.is_some();
        let work=self.work.clone();
        handle.spawn(async move{
            tokio::time::sleep(Duration::from_secs(120)).await;
            loop{
                let Some(owner)=current.upgrade()else{break;};
                let binding=owner.read().await.clone();
                drop(owner);
                // Never guess a guest HOME or reuse a different environment's
                // Git. Inactive environments are swept when next selected.
                if !host||binding.is_some(){
                    let state=state.clone();
                    let Some(lease)=work.acquire()else{break;};
                    match tokio::task::spawn_blocking(move||{let _lease=lease;super::mcp_memory::checkpoint_maintenance(&state,binding)}).await{
                        Ok(Ok(()))=>{},
                        Ok(Err(e))=>eprintln!("[agclio:git] checkpoint maintenance: {e}"),
                        Err(e)=>eprintln!("[agclio:git] checkpoint maintenance worker: {e}"),
                    }
                }
                #[cfg(target_os = "android")]
                tokio::time::sleep(Duration::from_secs(1800)).await;
                #[cfg(not(target_os = "android"))]
                tokio::time::sleep(Duration::from_secs(600)).await;
            }
        });
    }

    pub async fn bind(State(state): State<Self>, Json(plan): Json<GitPlan>) -> Response {
        if plan.persistence.is_some(){return failure(StatusCode::BAD_REQUEST,"use checkpoint Git binding endpoint");}
        Self::install(state,plan).await
    }
    pub async fn bind_checkpoint(State(state): State<Self>, Json(plan): Json<GitPlan>) -> Response {
        if plan.persistence.is_none(){return failure(StatusCode::BAD_REQUEST,"missing checkpoint Git identity");}
        Self::install(state,plan).await
    }
    async fn install(state:Self,plan:GitPlan)->Response{
        let Some(core) = state.core.as_ref() else {
            return failure(StatusCode::NOT_IMPLEMENTED, "Git runtime binding is unavailable");
        };
        // Termux sees the same host project tree. Checkpoint storage identity
        // remains scoped to its original runtime regardless of Git executable.
        let native_root = plan.persistence.as_ref().is_none_or(|p|p.environment=="termux") &&
            state.root.canonicalize().map(|root| root == Path::new(&plan.guest_root)).unwrap_or(false);
        if !core.is_absolute() || !Path::new(&plan.cwd).is_absolute() ||
            !plan.argv.first().is_some_and(|p| Path::new(p).is_absolute()) ||
            !(plan.guest_root == "/opt/agclio/projects" || native_root) ||
            plan.argv.iter().any(|v| v.contains('\0')) ||
            plan.env.iter().any(|(k,v)| k.is_empty() || k.contains('=') || k.contains('\0') || v.contains('\0')) ||
            plan.native_read.as_ref().is_some_and(|n| !Path::new(&n.git).is_absolute() || !Path::new(&n.cwd).is_absolute() ||
                n.git.contains('\0') || n.cwd.contains('\0') ||
                n.env.iter().any(|(k,v)| k.is_empty() || k.contains('=') || k.contains('\0') || v.contains('\0'))) ||
            plan.persistence.as_ref().is_some_and(|p| (p.environment!="termux"&&!p.environment.starts_with("agclio-")) ||
                (p.environment=="termux" && !native_root) || (p.environment!="termux" && plan.guest_root!="/opt/agclio/projects") ||
                p.environment.len()>80 || !p.environment.bytes().all(|b|b.is_ascii_lowercase()||b.is_ascii_digit()||b==b'-') ||
                p.home_identity.split_once(':').is_none_or(|(d,i)| d.parse::<u64>().is_err()||i.parse::<u64>().is_err()) ||
                !Path::new(&p.git).is_absolute() || p.git.contains('\0') ||
                p.native.as_ref().is_some_and(|n| !Path::new(&n.git).is_absolute() || !Path::new(&n.cwd).is_absolute() ||
                    n.git.contains('\0') || n.cwd.contains('\0') ||
                    n.env.iter().any(|(k,v)| k.is_empty() || k.contains('=') || k.contains('\0') || v.contains('\0')))) {
            return failure(StatusCode::BAD_REQUEST, "Invalid Git runtime plan");
        }
        let lease_paths = match (state.lease_root.as_ref(), plan.persistence.as_ref()) {
            (None, _) | (_, Some(_)) => None, // checkpoints already have their own scoped transaction lease
            (Some(_), None) if plan.lease_environment.is_none() &&
                !state.host_requests.as_ref().is_some_and(|h|h.has_android_binding()) => None,
            (Some(root), None) => {
                let env = plan.lease_environment.as_deref().or_else(|| plan.persistence.as_ref().map(|p|p.environment.as_str()));
                let Some(env) = env.filter(|name| valid_environment(name)) else {
                    return failure(StatusCode::BAD_REQUEST, "Missing Git environment lease identity");
                };
                if state.host_requests.as_ref().is_some_and(|host|host.has_android_binding()) &&
                    plan.lease_identity.as_ref().is_none_or(|id|!valid_install_identity(id)) {
                    return failure(StatusCode::BAD_REQUEST,"Missing Git installed environment identity");
                }
                let Some(no_backup) = root.parent() else {return failure(StatusCode::INTERNAL_SERVER_ERROR, "Git lease root invalid");};
                let directory = root.join(env);
                if root.file_name().and_then(|n|n.to_str()) != Some("linux-environment-leases-v1")
                    || directory.canonicalize().ok().as_ref() != Some(&directory) || !directory.is_dir() {
                    return failure(StatusCode::CONFLICT, "Git environment lease unavailable");
                }
                Some((no_backup.join("linux-environment-admission-v1.lock"),directory.join("use.lock")))
            }
        };
        let mut current = state.current.write().await;
        if let Some(binding) = current.as_ref().filter(|b| b.plan == plan) {
            return Json(json!({"success": true, "generation": binding.generation.to_string()})).into_response();
        }
        let generation = state.next.fetch_add(1, Ordering::Relaxed);
        *current = Some(Arc::new(Binding {
            generation, current: Arc::downgrade(&state.current), host_requests: state.host_requests.clone(),
            lease_paths, work: state.work.clone(), core: core.clone(), root: state.root.clone(), plan,
        }));
        Json(json!({"success": true, "generation": generation.to_string()})).into_response()
    }

    pub async fn checkpoint_route(State(state): State<Self>, request: Request, next: Next) -> Response {
        let operation=request.uri().path().trim_end_matches('/').rsplit('/').next().unwrap_or("");
        if matches!(operation,"settings"|"history"|"lookup"|"bind"){return next.run(request).await;}
        Self::route(State(state),request,next).await
    }

    pub async fn route(State(state): State<Self>, request: Request, next: Next) -> Response {
        if state.core.is_none() {
            // Standalone bridge running directly in a Linux environment.
            return STANDALONE_ROOT
                .scope(state.root.clone(), next.run(request))
                .await;
        }
        let generation = request.headers().get("x-agclio-git-generation")
            .and_then(|v| v.to_str().ok()).and_then(|v| v.parse::<u64>().ok());
        let binding = state.current.read().await.clone();
        match binding.filter(|b| Some(b.generation) == generation) {
            Some(binding) => BINDING.scope(binding, next.run(request)).await,
            None => failure(StatusCode::CONFLICT, "Git runtime binding changed; retry the request"),
        }
    }
}


/// A request captures its binding before entering spawn_blocking. The
/// checkpoint binding is independent from ordinary Git UI operations.
pub(super) fn captured()->Option<Arc<Binding>>{BINDING.try_with(Arc::clone).ok()}
impl Binding{
    pub(super) fn reserve_work(&self)->io::Result<crate::session_runtime::work_admission::WorkLease> { self.work.acquire_io() }
    pub(super) fn lock_environment(&self)->io::Result<Option<(std::fs::File,std::fs::File)>> {
        let Some((global,env))=&self.lease_paths else{return Ok(None);};
        let held=(shared_git_lock(global)?,shared_git_lock(env)?);
        // The rootfs may have been atomically replaced by maintenance before
        // we acquired the shared use.lock, even if Android's heartbeat has
        // not yet sampled the new directory. Verify the actual pinned inode.
        if let Some(expected)=&self.plan.lease_identity {
            let app=global.parent().and_then(Path::parent).ok_or_else(||io::Error::other("Git application lease root invalid"))?;
            let environment=self.plan.lease_environment.as_deref().ok_or_else(||io::Error::other("Git environment lease missing"))?;
            let installed=if environment=="termux"{app.join("files/home")}else{app.join("files/linux-runtimes").join(environment)};
            if install_identity(&installed)?!=*expected {
                return Err(io::Error::new(io::ErrorKind::WouldBlock,"Git installed environment changed"));
            }
        }
        Ok(Some(held))
    }
    // Capture clone's selected Android identity from this authenticated
    // request, not from mutable Git binding state shared with ordinary reads.
    pub(super) async fn capture_clone_stamp(&self, headers: &axum::http::HeaderMap)->io::Result<Option<serde_json::Value>> {
        let Some(host)=self.host_requests.as_ref().filter(|h|h.has_android_binding()) else {return Ok(None);};
        let selection:CloneSelection=serde_json::from_str(headers.get("x-agclio-git-clone-selection")
            .and_then(|v|v.to_str().ok()).ok_or_else(||io::Error::new(io::ErrorKind::WouldBlock,"Android clone selection required"))?)
            .map_err(io::Error::other)?;
        let environment=self.plan.lease_environment.as_deref().ok_or_else(||io::Error::other("Git environment lease unavailable"))?;
        let runtime=if environment=="termux"{"app:termux".to_owned()}else{format!("app:linux:{environment}")};
        if runtime!=selection.runtime_id || self.plan.lease_identity.as_deref()!=Some(selection.install_identity.as_str()) {
            return Err(io::Error::other("Git clone environment changed"));
        }
        let stamp=host.selected_runtime_stamp(&selection.profile,&selection.runtime_id).await
            .map_err(|error|io::Error::other(error.message))?;
        if stamp["installIdentity"]!=selection.install_identity ||
            stamp["executorRevision"].as_u64()!=Some(selection.executor_revision) ||
            stamp["ownerGeneration"]!=selection.owner_generation {
            return Err(io::Error::new(io::ErrorKind::WouldBlock,"Android clone runtime selection changed"));
        }
        Ok(Some(stamp))
    }
    // Serialize only the final atomic publication with binding replacement.
    pub(super) async fn while_current<T>(&self, stamp: Option<&serde_json::Value>, action: impl FnOnce() -> io::Result<T>) -> io::Result<T> {
        let owner = self.current.upgrade().ok_or_else(|| io::Error::other("Git runtime owner stopped"))?;
        let current = owner.read().await;
        if !current.as_ref().is_some_and(|b| b.generation == self.generation) {
            return Err(io::Error::new(io::ErrorKind::Interrupted, "Git runtime changed during clone"));
        }
        if let Some(host) = self.host_requests.as_ref().filter(|h| h.has_android_binding()) {
            let stamp = stamp.ok_or_else(|| io::Error::new(io::ErrorKind::WouldBlock, "Android clone selection not confirmed"))?;
            // The broker holds the same mutex as heartbeat publication across
            // this synchronous closure, including the final no-replace rename.
            host.with_selected_runtime_stamp(stamp, action)
        } else { action() }
    }
    pub(super) fn persistence_identity(&self)->Option<(&str,&str)>{
        self.plan.persistence.as_ref().map(|p|(p.environment.as_str(),p.home_identity.as_str()))
    }
    pub(super) fn persistence_matches(&self,environment:&str,home_identity:&str)->bool{
        self.plan.persistence.as_ref().is_some_and(|p|p.environment==environment&&p.home_identity==home_identity)
    }
    pub(super) fn shared_root(&self)->&Path{&self.root}
    pub(super) fn has_native_checkpoint(&self)->bool {
        self.plan.persistence.as_ref().is_some_and(|p|p.native.is_some())
    }

    // Private shadow repositories have no user hooks, filters, remotes or
    // guest-specific gitfiles. Execute their plumbing directly on the APP
    // filesystem while retaining the scoped HOME transaction and work lease.
    pub(super) async fn checkpoint_native_raw(&self, dir:&str,args:&[&str],stdin:&[u8],env:&BTreeMap<String,String>)->io::Result<Vec<u8>> {
        let native=self.plan.persistence.as_ref().and_then(|p|p.native.as_ref())
            .ok_or_else(||io::Error::other("native checkpoint Git unavailable"))?;
        let mut launch_env=native.env.clone();
        launch_env.retain(|key,_|!key.starts_with("GIT_"));
        launch_env.extend(env.clone());
        let mut argv=vec![native.git.clone(),"-C".to_owned(),dir.to_owned()];
        argv.extend(args.iter().map(|s|(*s).to_owned()));
        let work=self.reserve_work()?;
        let (ok,out,err)=run_raw_owned(self,argv,stdin,120,32*1024*1024,None,work,&native.cwd,&launch_env).await?;
        if !ok{return Err(io::Error::other(format!("checkpoint Git failed: {}",String::from_utf8_lossy(&err[..err.len().min(600)]))));}
        Ok(out)
    }

    pub(super) async fn checkpoint_raw(&self,dir:&str,args:&[&str],stdin:&[u8],env:&BTreeMap<String,String>)->io::Result<Vec<u8>>{
        let p=self.plan.persistence.as_ref().ok_or_else(||io::Error::other("missing checkpoint Git binding"))?;
        // For persistence the immutable argv prefix ends in the guest env
        // executable, not git. Supply Git-specific variables INSIDE guest
        // env, so PRoot/Crest cannot accidentally apply host GIT_DIR.
        let mut argv=self.plan.argv.clone();
        for key in ["GIT_DIR","GIT_WORK_TREE","GIT_INDEX_FILE","GIT_COMMON_DIR","GIT_OBJECT_DIRECTORY",
            "GIT_ALTERNATE_OBJECT_DIRECTORIES","GIT_CONFIG","GIT_CONFIG_COUNT","GIT_CONFIG_PARAMETERS",
            "GIT_EXTERNAL_DIFF","GIT_DIFF_OPTS","GIT_NAMESPACE","GIT_REPLACE_REF_BASE","GIT_PREFIX"]{
            argv.extend(["-u".to_owned(),key.to_owned()]);
        }
        for (key,value) in env{
            if !matches!(key.as_str(),"GIT_DIR"|"GIT_WORK_TREE"|"GIT_INDEX_FILE"|"GIT_CONFIG_NOSYSTEM"|
                "GIT_CONFIG_GLOBAL"|"GIT_TERMINAL_PROMPT"|"GIT_OPTIONAL_LOCKS"|"LC_ALL"|"GIT_ATTR_NOSYSTEM"|"GIT_NO_REPLACE_OBJECTS"){
                return Err(io::Error::other("unsupported checkpoint Git environment variable"));
            }
            argv.push(format!("{key}={value}"));
        }
        argv.extend([p.git.clone(),"-c".to_owned(),format!("safe.directory={dir}"),"-C".to_owned(),dir.to_owned()]);
        argv.extend(args.iter().map(|s|(*s).to_owned()));
        let (ok,out,err)=run_raw(self,argv,stdin,120,32*1024*1024,None).await?;
        if !ok{return Err(io::Error::other(format!("checkpoint Git failed: {}",String::from_utf8_lossy(&err[..err.len().min(600)]))));}
        Ok(out)
    }
}

fn valid_install_identity(id:&str)->bool {
    id.len()<=64 && id.split_once(':').is_some_and(|(dev,ino)|dev.parse::<u64>().is_ok()&&ino.parse::<u64>().is_ok())
}
fn install_identity(path:&Path)->io::Result<String>{
    use std::os::unix::fs::MetadataExt;
    let meta=std::fs::symlink_metadata(path)?;
    if !meta.is_dir()||path.canonicalize()?!=path {
        return Err(io::Error::new(io::ErrorKind::WouldBlock,"Git installed environment path changed"));
    }
    Ok(format!("{}:{}",meta.dev(),meta.ino()))
}

fn valid_environment(name: &str)->bool {
    (name=="termux"||name.starts_with("agclio-")) && name.len()<=80 &&
        name.bytes().all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b==b'-')
}

// The parent and target inode are both anchored before taking an OFD read
// lock. Runtime Core takes its own lock before the handshake as well.
fn shared_git_lock(path:&Path)->io::Result<std::fs::File> {
    use std::os::{fd::AsRawFd,unix::fs::{OpenOptionsExt,MetadataExt}};
    let parent=path.parent().ok_or_else(||io::Error::other("Missing Git lease parent"))?;
    if parent.canonicalize()? != parent {return Err(io::Error::other("Invalid Git lease parent"));}
    let file=std::fs::OpenOptions::new().read(true).write(true).create(true).truncate(false).mode(0o600)
        .custom_flags(libc::O_NOFOLLOW|libc::O_NONBLOCK).open(path)?;
    let metadata=file.metadata()?;
    if !metadata.is_file()||metadata.uid()!=unsafe{libc::geteuid()}||metadata.nlink()!=1||path.canonicalize()?!=path
        || (path.file_name().and_then(|n|n.to_str())==Some("linux-environment-admission-v1.lock") && metadata.mode()&0o022!=0) {
        return Err(io::Error::other("Invalid Git lease inode"));
    }
    let mut request:libc::flock=unsafe{std::mem::zeroed()};
    request.l_type=libc::F_RDLCK as _;
    request.l_whence=libc::SEEK_SET as _;
    if unsafe{libc::fcntl(file.as_raw_fd(),libc::F_OFD_SETLK,&request)}<0 {
        return Err(io::Error::last_os_error());
    }
    Ok(file)
}

fn failure(status: StatusCode, message: &str) -> Response {
    (status, Json(json!({"success": false, "error": message}))).into_response()
}

pub(super) async fn standalone_scope<F:std::future::Future>(root:PathBuf,future:F)->F::Output{STANDALONE_ROOT.scope(root,future).await}
pub(super) fn standalone_root() -> Option<PathBuf> {
    STANDALONE_ROOT.try_with(Clone::clone).ok()
}

/// Resolve a native Git review path to its actual host directory inside this
/// request's existing binding. Native Git still receives guest paths.
pub(super) fn review_host_path(raw: &str, allow_missing_leaf: bool) -> io::Result<PathBuf> {
    if let Some(binding) = captured() {
        review_path_in_roots(&binding.root, Path::new(&binding.plan.guest_root), raw, allow_missing_leaf)
    } else {
        let root = standalone_root().ok_or_else(|| io::Error::other("projects root unavailable"))?;
        let canonical = root.canonicalize()?;
        review_path_in_roots(&canonical, &canonical, raw, allow_missing_leaf)
    }
}

fn review_path_in_roots(root: &Path, guest_root: &Path, raw: &str, allow_missing_leaf: bool) -> io::Result<PathBuf> {
    let root = root.canonicalize()?;
    let path = Path::new(raw);
    if !path.is_absolute() || path.components().any(|c| matches!(c, std::path::Component::ParentDir)) {
        return Err(io::Error::other("Invalid Git review directory"));
    }
    let relative = path.strip_prefix(guest_root).or_else(|_| path.strip_prefix(&root))
        .map_err(|_| io::Error::other("Git review path is outside shared workspace"))?;
    if relative.as_os_str().is_empty() {
        return Err(io::Error::other("Git review requires a project directory"));
    }
    let target = root.join(relative);
    if allow_missing_leaf {
        let parent = target.parent().ok_or_else(|| io::Error::other("Missing Git review parent"))?;
        if parent.canonicalize()? != parent || !parent.starts_with(&root) {
            return Err(io::Error::other("Git review parent changed"));
        }
        match std::fs::symlink_metadata(&target) {
            Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(target),
            Err(e) => return Err(e),
            Ok(_) => return Err(io::Error::other("Git review destination already exists")),
        }
    }
    let metadata = std::fs::symlink_metadata(&target)?;
    if !metadata.is_dir() || target.canonicalize()? != target {
        return Err(io::Error::other("Git review directory changed"));
    }
    Ok(target)
}

#[cfg(test)]
#[test]
fn review_paths_preserve_host_and_guest_identity() {
    let fixture = tempfile::tempdir().unwrap();
    let root = fixture.path().join("projects");
    let repo = root.join("repo");
    std::fs::create_dir_all(&repo).unwrap();
    let root = root.canonicalize().unwrap();
    let repo = repo.canonicalize().unwrap();
    let guest = Path::new("/opt/agclio/projects");
    assert_eq!(review_path_in_roots(&root, guest, "/opt/agclio/projects/repo", false).unwrap(), repo);
    assert_eq!(review_path_in_roots(&root, guest, repo.to_str().unwrap(), false).unwrap(), repo);
    assert_eq!(review_path_in_roots(&root, guest, "/opt/agclio/projects/review", true).unwrap(), root.join("review"));
    assert!(review_path_in_roots(&root, guest, "/opt/agclio/projects/repo", true).is_err());
    assert!(review_path_in_roots(&root, guest, "/opt/agclio/projects/../elsewhere", false).is_err());
    assert!(review_path_in_roots(&root, guest, "/opt/agclio/elsewhere/repo", false).is_err());
    std::os::unix::fs::symlink(fixture.path(), root.join("outside")).unwrap();
    assert!(review_path_in_roots(&root, guest, "/opt/agclio/projects/outside", false).is_err());
}

#[path = "git_native_read.rs"]
mod native_read;

pub(super) async fn run_bound_object(dir: &str, args: &[&str]) -> Option<(bool, String, String)> {
    let binding = BINDING.try_with(Arc::clone).ok()?;
    native_read::object_read(&binding, dir, args).await
}

pub async fn run_bound(dir: &str, args: &[&str]) -> Option<Result<(bool, String, String), String>> {
    let binding = BINDING.try_with(Arc::clone).ok()?;
    Some(run_owned(binding, dir, args).await.map_err(|e| e.to_string()))
}

async fn read_bounded<R: AsyncRead + Unpin>(mut reader: R, limit: u64,
    sender: Option<&ProgressSender>, stream: &str) -> io::Result<Vec<u8>> {
    let mut bytes = Vec::new();
    let mut buffer = [0u8; 4096];
    let mut pending = Vec::new();
    loop {
        let count = reader.read(&mut buffer).await?;
        if count == 0 { break; }
        if bytes.len() as u64 + count as u64 > limit { return Err(io::Error::other("Git output exceeded limit")); }
        bytes.extend_from_slice(&buffer[..count]);
        if let Some(tx) = sender {
            for &byte in &buffer[..count] {
                if byte == b'\n' || byte == b'\r' || pending.len() >= 8192 {
                    if !pending.is_empty() {
                        tx.send(event_line(json!({"type":"output","stream":stream,"text":String::from_utf8_lossy(&pending)})))
                            .await.map_err(|_| io::Error::new(io::ErrorKind::Interrupted,"Git connection closed"))?;
                        pending.clear();
                    }
                    if byte == b'\n' || byte == b'\r' { continue; }
                }
                pending.push(byte);
            }
        }
    }
    if let Some(tx) = sender {
        if !pending.is_empty() {
            tx.send(event_line(json!({"type":"output","stream":stream,"text":String::from_utf8_lossy(&pending)})))
                .await.map_err(|_| io::Error::new(io::ErrorKind::Interrupted,"Git connection closed"))?;
        }
    }
    Ok(bytes)
}

async fn run_owned(binding: Arc<Binding>, dir: &str, args: &[&str]) -> io::Result<(bool, String, String)> {
    run_owned_live(binding, dir, args, None).await
}

pub(super) async fn run_owned_live(binding: Arc<Binding>, dir: &str, args: &[&str],
    sender: Option<&ProgressSender>) -> io::Result<(bool, String, String)> {
    let root = binding.root.canonicalize()?;
    let project = Path::new(dir).canonicalize()?;
    let relative = project.strip_prefix(&root).map_err(|_| io::Error::other("Git project is outside shared workspace"))?;
    let guest = Path::new(&binding.plan.guest_root).join(relative);
    let guest_dir = guest.to_string_lossy().into_owned();
    let mut argv = binding.plan.argv.clone();
    argv.extend([
        "-c".to_owned(),
        format!("safe.directory={guest_dir}"),
        "-C".to_owned(),
        guest_dir,
    ]);
    argv.extend(args.iter().map(|v| (*v).to_owned()));
    let deadline = if args.iter().any(|arg| matches!(*arg, "push" | "pull" | "fetch" | "clone")) { 600 } else { 90 };
    // Let the supervised Git process finish independently of the HTTP caller.
    let sender=sender.cloned();
    let work=binding.reserve_work()?;
    tokio::spawn(async move {
        let (ok,stdout,stderr)=run_raw_owned(&binding,argv,b"",deadline,16*1024*1024,sender.as_ref(),work,&binding.plan.cwd,&binding.plan.env).await?;
        Ok((ok,String::from_utf8_lossy(&stdout).into_owned(),String::from_utf8_lossy(&stderr).into_owned()))
    }).await.map_err(|e|io::Error::other(format!("Git runtime owner stopped: {e}")))?
}

/// Reusable supervised stdio runner for Git plumbing (including NUL input
/// and binary output). Only authenticated internal bindings can call it.
async fn run_raw(binding: &Binding, argv: Vec<String>, stdin: &[u8], deadline:u64, limit:u64,
    sender: Option<&ProgressSender>)
    -> io::Result<(bool,Vec<u8>,Vec<u8>)> {
    let work=binding.reserve_work()?;
    run_raw_owned(binding,argv,stdin,deadline,limit,sender,work,&binding.plan.cwd,&binding.plan.env).await
}

async fn run_raw_owned(binding:&Binding,argv:Vec<String>,stdin:&[u8],deadline:u64,limit:u64,
    sender:Option<&ProgressSender>,_work:crate::session_runtime::work_admission::WorkLease,
    cwd:&str, launch_env:&BTreeMap<String,String>)
    -> io::Result<(bool,Vec<u8>,Vec<u8>)> {
    let _lease=binding.lock_environment()?;
    let launch = serde_json::to_vec(&json!({
        "argv": argv, "env": launch_env, "owned_tree": true,
    }))?;
    if launch.len() > 256 * 1024 { return Err(io::Error::other("Git runtime plan is too large")); }
    let parent = std::process::id();
    let nonce = format!("{parent:032x}");
    let mut command = Command::new(&binding.core);
    command.args(["stdio-v1", &nonce, &parent.to_string()])
        .current_dir(cwd).env_clear();
    if let Some((global,env))=&binding.lease_paths {
        command.env("AGCLIO_SHARED_ADMISSION_LOCK",global)
            .env("AGCLIO_ENVIRONMENT_USE_LOCK",env);
    }
    let mut child = command.stdin(Stdio::piped()).stdout(Stdio::piped()).stderr(Stdio::piped())
        .kill_on_drop(true).spawn()?;
    let mut writer = child.stdin.take().ok_or_else(|| io::Error::other("Git startup pipe missing"))?;
    let mut reader = child.stdout.take().ok_or_else(|| io::Error::other("Git stdout pipe missing"))?;
    let stderr = child.stderr.take().ok_or_else(|| io::Error::other("Git stderr pipe missing"))?;
    let result = timeout(Duration::from_secs(deadline), async {
        let execute = async {
        let expected = format!("AGCLIO/1 {nonce} {parent}\n");
        let mut handshake = vec![0; expected.len()];
        timeout(Duration::from_secs(3), reader.read_exact(&mut handshake)).await??;
        if handshake != expected.as_bytes() { return Err(io::Error::other("Invalid Git runtime handshake")); }
        writer.write_all(&(launch.len() as u32).to_be_bytes()).await?;
        writer.write_all(&launch).await?;
        // Write binary stdin while draining both streams. Waiting for the
        // writer first deadlocks when the child produces output before EOF.
        let send = async move {
            if !stdin.is_empty() { writer.write_all(stdin).await?; }
            writer.shutdown().await
        };
        let (_, status, stdout, stderr) = tokio::try_join!(
            send, child.wait(), read_bounded(reader, limit, sender, "stdout"), read_bounded(stderr, limit.min(1024 * 1024), sender, "stderr")
        )?;
        Ok((status.success(), stdout, stderr))
        };
        if let Some(tx) = sender {
            tokio::select! {
                result = execute => result,
                _ = tx.closed() => Err(io::Error::new(io::ErrorKind::Interrupted, "Git connection closed")),
            }
        } else {
            execute.await
        }
    }).await;
    match result {
        Ok(Ok(result)) => Ok(result),
        failure => {
            if let Some(pid) = child.id() { unsafe { libc::kill(pid as libc::pid_t, libc::SIGTERM) }; }
            // Runtime Core is the process-tree supervisor. Never SIGKILL its
            // outer process after a grace timeout: that can orphan the worker
            // before it reaps Git descendants. The native OFD admission lock
            // remains held until the supervisor and its worker have exited.
            match timeout(Duration::from_secs(3), child.wait()).await {
                Ok(Ok(_)) => {}
                // A transient wait error is not an exit receipt. Retry the
                // supervisor wait; never fall through to a dropped child
                // while its process-tree cleanup is still unconfirmed.
                Ok(Err(_)) | Err(_) => {
                    child.wait().await.map_err(|error|
                        io::Error::other(format!("Git supervisor cleanup remains unconfirmed: {error}")))?;
                }
            }
            match failure {
                Ok(Err(e)) => Err(e),
                _ => Err(io::Error::other("Git command timed out")),
            }
        }
    }
}

#[cfg(test)]
mod clone_route_tests {
    use super::*;
    use axum::{routing::post, Router};
    use std::{fs, os::unix::fs::PermissionsExt};

    // Runtime Core's stdio contract is exercised at the real HTTP route.
    // This fixture selects a script instead of a credentialed remote Git.
    const CORE: &str = r#"#!/usr/bin/python3
import json, os, pathlib, struct, sys, time
print("AGCLIO/1", sys.argv[2], sys.argv[3], flush=True)
request = json.loads(sys.stdin.buffer.read(struct.unpack(">I", sys.stdin.buffer.read(4))[0]))
argv = request["argv"]
base = pathlib.Path(argv[argv.index("-C")+1])
assert request["owned_tree"] and argv[-5:-3] == ["clone", "--progress"] and argv[-1] == "checkout"
assert request["env"]["GIT_TERMINAL_PROMPT"] == "0"
checkout = base / "checkout"
checkout.mkdir()
(checkout / ".git").mkdir()
operation = argv[-2].split("/")[-1]
(checkout / "from-selected-runtime").write_text(request["env"]["MARKER"])
print("Receiving objects: 45% (45/100)", file=sys.stderr, flush=True)
if operation in ("switch.git", "same.git", "late.git", "cancel.git"):
    time.sleep(30 if operation == "cancel.git" else 1.5)
elif operation == "conflict.git":
    (base.parent / "conflict").mkdir()
    (base.parent / "conflict" / "original").write_text("keep")
elif operation == "fail.git":
    print("authentication failed", file=sys.stderr, flush=True)
    sys.exit(128)
"#;

    async fn cleanup(root: &Path) {
        timeout(Duration::from_secs(5), async {
            loop {
                if !fs::read_dir(root).unwrap().any(|x| x.unwrap().file_name().to_string_lossy().starts_with(".agclio-stage-")) {
                    break;
                }
                tokio::time::sleep(Duration::from_millis(20)).await;
            }
        }).await.expect("clone stage was not cleaned");
    }

    #[tokio::test]
    async fn managed_clone_streams_publishes_only_success_and_fences_owner() {
        let fixture = tempfile::tempdir().unwrap();
        let root = fixture.path().join("projects");
        fs::create_dir(&root).unwrap();
        let core = fixture.path().join("runtime-core");
        fs::write(&core, CORE).unwrap();
        fs::set_permissions(&core, fs::Permissions::from_mode(0o700)).unwrap();
        let broker = HostRequests::new_android("f".repeat(64), "owner".into()).unwrap();
        let runtime = GitRuntime {
            core: Some(core), root: root.clone(), current: Arc::new(RwLock::new(None)),
            host_requests: Some(broker.clone()), lease_root: Some(fixture.path().join("no_backup/linux-environment-leases-v1")),
            work: Default::default(), next: Arc::new(AtomicU64::new(1)),
        };
        let file = tempfile::NamedTempFile::new().unwrap();
        fs::write(file.path(), "123456789abc").unwrap();
        let auth = crate::auth::Auth::from_file(file.path()).unwrap();
        let lease_root=runtime.lease_root.clone().unwrap();
        fs::create_dir_all(lease_root.join("agclio-debian-test")).unwrap();
        let installed=fixture.path().join("files/linux-runtimes/agclio-debian-test");
        fs::create_dir_all(&installed).unwrap();
        let identity=install_identity(&installed).unwrap();
        let work=runtime.work.clone();
        let router: Router<()> = Router::new().route("/api/git/clone", post(super::super::git_clone::route))
            .route_layer(axum::middleware::from_fn_with_state(runtime.clone(), GitRuntime::route))
            .route("/api/local/git/bind", post(GitRuntime::bind)).with_state(runtime)
            .merge(broker.routes())
            .layer(axum::middleware::from_fn_with_state(auth, crate::auth::require_auth));
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let base = format!("http://{}", listener.local_addr().unwrap());
        let server = tokio::spawn(async move { axum::serve(listener, router).await.unwrap(); });
        let http = reqwest::Client::builder().no_proxy().timeout(Duration::from_secs(10)).build().unwrap();
        let heartbeat = |id: &str, revision: u64| {
            let request = http.post(format!("{base}/api/local/session-host/activity"))
                .header("x-ag123456789abc_9qx", "1").header("x-agclio-host-control", "f".repeat(64))
                .json(&json!({"profile":"work","foreground":true,"pressure":false,"focus":null,
                    "backgroundAgeMs":null,"startupRemainingMs":null,"externalWork":false,
                    "runtimeBinding":{"ownerGeneration":"owner","revision":revision,"profile":"work","runtimeId":id,
                    "installIdentity":identity,"installed":true,"executorRevision":0}}));
            async move { assert_eq!(request.send().await.unwrap().status(), StatusCode::OK); }
        };
        heartbeat("app:linux:agclio-debian-test", 1).await;
        let bind = |marker: &'static str| {
            let request = http.post(format!("{base}/api/local/git/bind")).header("x-ag123456789abc_9qx", "1").json(&json!({
                "argv":["/usr/bin/git"], "cwd":root, "guest_root":root,
                "env":{"GIT_TERMINAL_PROMPT":"0", "MARKER":marker},
                "lease_environment":"agclio-debian-test","lease_identity":identity
            }));
            async move {
                let value: serde_json::Value = request.send().await.unwrap().json().await.unwrap();
                value["generation"].as_str().unwrap().to_owned()
            }
        };
        let use_clone = |generation: &str, name: &str| {
            http.post(format!("{base}/api/git/clone"))
                .header("x-ag123456789abc_9qx", "1")
                .header("x-agclio-git-generation", generation)
                .header("x-agclio-git-clone-selection",json!({"profile":"work","runtime_id":"app:linux:agclio-debian-test",
                    "install_identity":identity,"executor_revision":0,"owner_generation":"owner"}).to_string())
                .header("accept","application/x-ndjson")
                .json(&json!({"url":format!("https://example.invalid/{name}.git"),"name":name}))
        };
        let old = bind("first").await;
        let output = use_clone(&old,"success").send().await.unwrap().text().await.unwrap();
        assert!(output.contains("Receiving objects: 45%") && output.contains("\"success\":true"), "{output}");
        assert_eq!(fs::read_to_string(root.join("success/from-selected-runtime")).unwrap(), "first");
        cleanup(&root).await;
        let output = use_clone(&old,"fail").send().await.unwrap().text().await.unwrap();
        assert!(output.contains("authentication failed") && output.contains("\"success\":false"), "{output}");
        assert!(!root.join("fail").exists());
        cleanup(&root).await;
        let output = use_clone(&old,"conflict").send().await.unwrap().text().await.unwrap();
        assert!(output.contains("\"success\":false"), "{output}");
        assert_eq!(fs::read_to_string(root.join("conflict/original")).unwrap(), "keep");
        cleanup(&root).await;
        let mut switching = use_clone(&old,"switch").send().await.unwrap();
        assert!(switching.chunk().await.unwrap().is_some());
        let new = bind("second").await;
        let output = switching.text().await.unwrap();
        assert!(output.contains("Git runtime changed during clone"), "{output}");
        assert!(!root.join("switch").exists());
        cleanup(&root).await;
        assert_eq!(use_clone(&old,"stale").send().await.unwrap().status(), StatusCode::CONFLICT);
        let mut same = use_clone(&new,"same").send().await.unwrap();
        assert!(same.chunk().await.unwrap().is_some());
        assert_eq!(bind("second").await,new,"ordinary read rebind must not supersede an identical Git plan");
        let output = same.text().await.unwrap();
        assert!(output.contains("\"success\":true"), "{output}");
        assert!(root.join("same").is_dir());
        cleanup(&root).await;
        let mut cancelled = use_clone(&new,"cancel").send().await.unwrap();
        assert!(cancelled.chunk().await.unwrap().is_some());
        drop(cancelled);
        cleanup(&root).await;
        assert!(!root.join("cancel").exists());
        // This changes the real Android owner via its authenticated activity
        // endpoint, not via Git bind. Previously the late clone published.
        let mut late = use_clone(&new,"late").send().await.unwrap();
        assert!(late.chunk().await.unwrap().is_some());
        assert!(work.active_count()>0, "native clone must retain host work");
        use std::os::fd::AsRawFd;
        let writer=std::fs::OpenOptions::new().read(true).write(true).open(lease_root.join("agclio-debian-test/use.lock")).unwrap();
        let mut exclusive:libc::flock=unsafe{std::mem::zeroed()};
        exclusive.l_type=libc::F_WRLCK as _;
        exclusive.l_whence=libc::SEEK_SET as _;
        assert_eq!(unsafe{libc::fcntl(writer.as_raw_fd(),libc::F_OFD_SETLK,&exclusive)},-1,
            "maintenance must not replace the active Git environment");
        heartbeat("app:linux:ubuntu", 2).await;
        let output = late.text().await.unwrap();
        assert!(output.contains("\"success\":false"), "{output}");
        assert!(!root.join("late").exists());
        cleanup(&root).await;
        assert_eq!(work.active_count(),0);
        assert_eq!(unsafe{libc::fcntl(writer.as_raw_fd(),libc::F_OFD_SETLK,&exclusive)},0,
            "maintenance can resume after clone cleanup");
        // Same environment ID, stale heartbeat and otherwise stable Git plan:
        // simulate the real rootfs replacement performed under the write lock.
        fs::rename(&installed,installed.with_extension("old")).unwrap();
        fs::create_dir(&installed).unwrap();
        drop(writer);
        heartbeat("app:linux:agclio-debian-test", 3).await;
        let output=use_clone(&new,"replaced").send().await.unwrap().text().await.unwrap();
        assert!(output.contains("Git installed environment changed"),"{output}");
        assert!(!root.join("replaced").exists());
        server.abort();
    }
}

#[cfg(test)]
#[path = "git_native_checkpoint_tests.rs"]
mod git_native_checkpoint_tests;
