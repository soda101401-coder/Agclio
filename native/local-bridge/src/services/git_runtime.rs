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
}
#[derive(Clone, Debug, Deserialize, PartialEq, Eq)]
struct PersistencePlan {
    environment: String,
    home_identity: String,
    git: String,
}

pub(super) struct Binding {
    generation: u64,
    current: Weak<RwLock<Option<Arc<Binding>>>>,
    core: PathBuf,
    root: PathBuf,
    plan: GitPlan,
}

#[derive(Clone)]
pub struct GitRuntime {
    core: Option<PathBuf>,
    root: PathBuf,
    current: Arc<RwLock<Option<Arc<Binding>>>>,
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
            next: Arc::new(AtomicU64::new(1)),
        }
    }

    /// Maintenance uses the same captured runtime binding as a request.
    /// The weak owner ends the loop when the checkpoint router is dropped.
    pub(super) fn start_checkpoint_maintenance(&self,state:super::mcp_memory::SharedStoreState){
        let Ok(handle)=tokio::runtime::Handle::try_current()else{return;};
        let current=Arc::downgrade(&self.current);
        let host=self.core.is_some();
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
                    match tokio::task::spawn_blocking(move||super::mcp_memory::checkpoint_maintenance(&state,binding)).await{
                        Ok(Ok(()))=>{},
                        Ok(Err(e))=>eprintln!("checkpoint maintenance: {e}"),
                        Err(e)=>eprintln!("checkpoint maintenance worker: {e}"),
                    }
                }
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
        // Termux sees the same host project tree. Checkpoint bindings retain
        // the existing Guest-only storage contract.
        let native_root = plan.persistence.as_ref().is_none_or(|p|p.environment=="termux") &&
            state.root.canonicalize().map(|root| root == Path::new(&plan.guest_root)).unwrap_or(false);
        if !core.is_absolute() || !Path::new(&plan.cwd).is_absolute() ||
            !plan.argv.first().is_some_and(|p| Path::new(p).is_absolute()) ||
            !(plan.guest_root == "/opt/agclio/projects" || native_root) ||
            plan.argv.iter().any(|v| v.contains('\0')) ||
            plan.env.iter().any(|(k,v)| k.is_empty() || k.contains('=') || k.contains('\0') || v.contains('\0')) ||
            plan.persistence.as_ref().is_some_and(|p| (p.environment!="termux"&&!p.environment.starts_with("agclio-")) ||
                (p.environment=="termux" && !native_root) || (p.environment!="termux" && plan.guest_root!="/opt/agclio/projects") ||
                p.environment.len()>80 || !p.environment.bytes().all(|b|b.is_ascii_lowercase()||b.is_ascii_digit()||b==b'-') ||
                p.home_identity.split_once(':').is_none_or(|(d,i)| d.parse::<u64>().is_err()||i.parse::<u64>().is_err()) ||
                !Path::new(&p.git).is_absolute() || p.git.contains('\0')) {
            return failure(StatusCode::BAD_REQUEST, "Invalid Git runtime plan");
        }
        let mut current = state.current.write().await;
        if let Some(binding) = current.as_ref().filter(|b| b.plan == plan) {
            return Json(json!({"success": true, "generation": binding.generation.to_string()})).into_response();
        }
        let generation = state.next.fetch_add(1, Ordering::Relaxed);
        *current = Some(Arc::new(Binding {
            generation, current: Arc::downgrade(&state.current), core: core.clone(), root: state.root.clone(), plan,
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
    // Serialize only the final atomic publication with binding replacement.
    pub(super) async fn while_current<T>(&self, action: impl FnOnce() -> io::Result<T>) -> io::Result<T> {
        let owner = self.current.upgrade().ok_or_else(|| io::Error::other("Git runtime owner stopped"))?;
        let current = owner.read().await;
        if !current.as_ref().is_some_and(|b| b.generation == self.generation) {
            return Err(io::Error::new(io::ErrorKind::Interrupted, "Git runtime changed during clone"));
        }
        action()
    }
    pub(super) fn persistence_identity(&self)->Option<(&str,&str)>{
        self.plan.persistence.as_ref().map(|p|(p.environment.as_str(),p.home_identity.as_str()))
    }
    pub(super) fn persistence_matches(&self,environment:&str,home_identity:&str)->bool{
        self.plan.persistence.as_ref().is_some_and(|p|p.environment==environment&&p.home_identity==home_identity)
    }
    pub(super) fn shared_root(&self)->&Path{&self.root}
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
        argv.extend([p.git.clone(),"-C".to_owned(),dir.to_owned()]);
        argv.extend(args.iter().map(|s|(*s).to_owned()));
        let (ok,out,err)=run_raw(self,argv,stdin,120,32*1024*1024,None).await?;
        if !ok{return Err(io::Error::other(format!("checkpoint Git failed: {}",String::from_utf8_lossy(&err[..err.len().min(600)]))));}
        Ok(out)
    }
}

fn failure(status: StatusCode, message: &str) -> Response {
    (status, Json(json!({"success": false, "error": message}))).into_response()
}

pub(super) async fn standalone_scope<F:std::future::Future>(root:PathBuf,future:F)->F::Output{STANDALONE_ROOT.scope(root,future).await}
pub(super) fn standalone_root() -> Option<PathBuf> {
    STANDALONE_ROOT.try_with(Clone::clone).ok()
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
    let mut argv = binding.plan.argv.clone();
    argv.extend(["-C".to_owned(), guest.to_string_lossy().into_owned()]);
    argv.extend(args.iter().map(|v| (*v).to_owned()));
    let deadline = if args.iter().any(|arg| matches!(*arg, "push" | "pull" | "fetch" | "clone")) { 600 } else { 90 };
    // Let the supervised Git process finish independently of the HTTP caller.
    let sender=sender.cloned();
    tokio::spawn(async move {
        let (ok,stdout,stderr)=run_raw(&binding,argv,b"",deadline,16*1024*1024,sender.as_ref()).await?;
        Ok((ok,String::from_utf8_lossy(&stdout).into_owned(),String::from_utf8_lossy(&stderr).into_owned()))
    }).await.map_err(|e|io::Error::other(format!("Git runtime owner stopped: {e}")))?
}

/// Reusable supervised stdio runner for Git plumbing (including NUL input
/// and binary output). Only authenticated internal bindings can call it.
async fn run_raw(binding: &Binding, argv: Vec<String>, stdin: &[u8], deadline:u64, limit:u64,
    sender: Option<&ProgressSender>)
    -> io::Result<(bool,Vec<u8>,Vec<u8>)> {
    let launch = serde_json::to_vec(&json!({
        "argv": argv, "env": binding.plan.env, "owned_tree": true,
    }))?;
    if launch.len() > 256 * 1024 { return Err(io::Error::other("Git runtime plan is too large")); }
    let parent = std::process::id();
    let nonce = format!("{parent:032x}");
    let mut command = Command::new(&binding.core);
    command.args(["stdio-v1", &nonce, &parent.to_string()])
        .current_dir(&binding.plan.cwd).env_clear();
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
if operation in ("switch.git", "cancel.git"):
    time.sleep(1.5 if operation == "switch.git" else 30)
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
        let runtime = GitRuntime {
            core: Some(core), root: root.clone(), current: Arc::new(RwLock::new(None)),
            next: Arc::new(AtomicU64::new(1)),
        };
        let router = Router::new().route("/api/git/clone", post(super::super::git_clone::route))
            .route_layer(axum::middleware::from_fn_with_state(runtime.clone(), GitRuntime::route))
            .route("/api/local/git/bind", post(GitRuntime::bind)).with_state(runtime);
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let base = format!("http://{}", listener.local_addr().unwrap());
        let server = tokio::spawn(async move { axum::serve(listener, router).await.unwrap(); });
        let http = reqwest::Client::builder().no_proxy().timeout(Duration::from_secs(10)).build().unwrap();
        let bind = |marker: &'static str| {
            let request = http.post(format!("{base}/api/local/git/bind")).json(&json!({
                "argv":["/usr/bin/git"], "cwd":root, "guest_root":root,
                "env":{"GIT_TERMINAL_PROMPT":"0", "MARKER":marker},
            }));
            async move {
                let value: serde_json::Value = request.send().await.unwrap().json().await.unwrap();
                value["generation"].as_str().unwrap().to_owned()
            }
        };
        let use_clone = |generation: &str, name: &str| {
            http.post(format!("{base}/api/git/clone"))
                .header("x-agclio-git-generation", generation)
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
        let mut cancelled = use_clone(&new,"cancel").send().await.unwrap();
        assert!(cancelled.chunk().await.unwrap().is_some());
        drop(cancelled);
        cleanup(&root).await;
        assert!(!root.join("cancel").exists());
        server.abort();
    }
}
