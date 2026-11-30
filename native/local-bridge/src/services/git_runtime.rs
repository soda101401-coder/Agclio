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
use std::{
    collections::BTreeMap,
    io,
    path::{Path, PathBuf},
    process::Stdio,
    sync::{Arc, atomic::{AtomicU64, Ordering}},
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
}

struct Binding {
    generation: u64,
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
}

impl GitRuntime {
    pub fn new(root: PathBuf) -> Self {
        Self {
            core: std::env::var_os("AGCLIO_RUNTIME_CORE").map(PathBuf::from),
            root,
            current: Arc::new(RwLock::new(None)),
            next: Arc::new(AtomicU64::new(1)),
        }
    }

    pub async fn bind(State(state): State<Self>, Json(plan): Json<GitPlan>) -> Response {
        let Some(core) = state.core.as_ref() else {
            return failure(StatusCode::NOT_IMPLEMENTED, "Git runtime binding is unavailable");
        };
        if !core.is_absolute() || !Path::new(&plan.cwd).is_absolute() ||
            !plan.argv.first().is_some_and(|p| Path::new(p).is_absolute()) ||
            plan.guest_root != "/opt/agclio/projects" ||
            plan.argv.iter().any(|v| v.contains('\0')) ||
            plan.env.iter().any(|(k,v)| k.is_empty() || k.contains('=') || k.contains('\0') || v.contains('\0')) {
            return failure(StatusCode::BAD_REQUEST, "Invalid Git runtime plan");
        }
        let mut current = state.current.write().await;
        if let Some(binding) = current.as_ref().filter(|b| b.plan == plan) {
            return Json(json!({"success": true, "generation": binding.generation.to_string()})).into_response();
        }
        let generation = state.next.fetch_add(1, Ordering::Relaxed);
        *current = Some(Arc::new(Binding {
            generation, core: core.clone(), root: state.root.clone(), plan,
        }));
        Json(json!({"success": true, "generation": generation.to_string()})).into_response()
    }

    pub async fn route(State(state): State<Self>, request: Request, next: Next) -> Response {
        if state.core.is_none() {
            // Standalone bridge running directly in a Linux environment.
            return next.run(request).await;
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

fn failure(status: StatusCode, message: &str) -> Response {
    (status, Json(json!({"success": false, "error": message}))).into_response()
}

pub async fn run_bound(dir: &str, args: &[&str]) -> Option<Result<(bool, String, String), String>> {
    let binding = BINDING.try_with(Arc::clone).ok()?;
    Some(run_owned(binding, dir, args).await.map_err(|e| e.to_string()))
}

async fn read_bounded<R: AsyncRead + Unpin>(reader: R) -> io::Result<Vec<u8>> {
    const LIMIT: u64 = 16 * 1024 * 1024;
    let mut bytes = Vec::new();
    reader.take(LIMIT + 1).read_to_end(&mut bytes).await?;
    if bytes.len() as u64 > LIMIT { return Err(io::Error::other("Git output exceeded limit")); }
    Ok(bytes)
}

async fn run_owned(binding: Arc<Binding>, dir: &str, args: &[&str]) -> io::Result<(bool, String, String)> {
    let root = binding.root.canonicalize()?;
    let project = Path::new(dir).canonicalize()?;
    let relative = project.strip_prefix(&root).map_err(|_| io::Error::other("Git project is outside shared workspace"))?;
    let guest = Path::new(&binding.plan.guest_root).join(relative);
    let mut argv = binding.plan.argv.clone();
    argv.extend(["-C".to_owned(), guest.to_string_lossy().into_owned()]);
    argv.extend(args.iter().map(|v| (*v).to_owned()));
    let launch = serde_json::to_vec(&json!({
        "argv": argv, "env": binding.plan.env, "owned_tree": true,
    }))?;
    if launch.len() > 256 * 1024 { return Err(io::Error::other("Git runtime plan is too large")); }
    let parent = std::process::id();
    let nonce = format!("{parent:032x}");
    let mut child = Command::new(&binding.core)
        .args(["stdio-v1", &nonce, &parent.to_string()])
        .current_dir(&binding.plan.cwd).env_clear()
        .stdin(Stdio::piped()).stdout(Stdio::piped()).stderr(Stdio::piped())
        .kill_on_drop(true).spawn()?;
    let mut writer = child.stdin.take().ok_or_else(|| io::Error::other("Git startup pipe missing"))?;
    let mut reader = child.stdout.take().ok_or_else(|| io::Error::other("Git stdout pipe missing"))?;
    let stderr = child.stderr.take().ok_or_else(|| io::Error::other("Git stderr pipe missing"))?;
    let deadline = if args.iter().any(|arg| matches!(*arg, "push" | "pull" | "fetch")) { 600 } else { 90 };
    let result = timeout(Duration::from_secs(deadline), async {
        let expected = format!("AGCLIO/1 {nonce} {parent}\n");
        let mut handshake = vec![0; expected.len()];
        timeout(Duration::from_secs(3), reader.read_exact(&mut handshake)).await??;
        if handshake != expected.as_bytes() { return Err(io::Error::other("Invalid Git runtime handshake")); }
        writer.write_all(&(launch.len() as u32).to_be_bytes()).await?;
        writer.write_all(&launch).await?;
        drop(writer);
        let (status, stdout, stderr) = tokio::try_join!(
            child.wait(), read_bounded(reader), read_bounded(stderr)
        )?;
        Ok((status.success(), String::from_utf8_lossy(&stdout).into_owned(),
            String::from_utf8_lossy(&stderr).into_owned()))
    }).await;
    match result {
        Ok(Ok(result)) => Ok(result),
        failure => {
            if let Some(pid) = child.id() { unsafe { libc::kill(pid as libc::pid_t, libc::SIGTERM) }; }
            if timeout(Duration::from_secs(3), child.wait()).await.is_err() { let _ = child.kill().await; }
            match failure {
                Ok(Err(e)) => Err(e),
                _ => Err(io::Error::other("Git command timed out")),
            }
        }
    }
}
