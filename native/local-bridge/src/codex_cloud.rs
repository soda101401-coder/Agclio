//! Native Cloud task commands for a fixed, server-managed Codex deployment.
use crate::runtime_stdio::{launch_runtime, terminate};
use axum::{extract::{DefaultBodyLimit, State}, routing::post, Json, Router};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::{collections::BTreeMap, io, path::{Path, PathBuf}, sync::Arc, time::Duration};
use tokio::{io::{AsyncRead, AsyncReadExt, AsyncWriteExt}, sync::{Mutex, watch}, time::{timeout_at, Instant}};

const LIMIT: u64 = 2 * 1024 * 1024;

fn invalid(message: &str) -> io::Error { io::Error::other(message.to_owned()) }

#[derive(Default, Deserialize)]
#[serde(default, deny_unknown_fields)]
struct CloudRequest {
    operation: String,
    task_id: String,
    environment: String,
    branch: String,
    prompt: String,
    cursor: String,
    workspace: String,
    attempt: u8,
    digest: String,
}

fn checked_arg(value: &str, max: usize) -> io::Result<String> {
    if value.is_empty() || value.len() > max || value.starts_with('-') ||
        value.contains(['\0', '\r', '\n']) {
        return Err(invalid("Invalid Cloud argument"));
    }
    Ok(value.to_owned())
}

impl CloudRequest {
    fn args(&self) -> io::Result<Vec<String>> {
        if self.attempt > 4 { return Err(invalid("Invalid Cloud attempt")); }
        let mut args = vec!["cloud".to_owned()];
        match self.operation.as_str() {
            "list" => {
                args.extend(["list", "--json", "--limit", "20"].map(str::to_owned));
                if !self.cursor.is_empty() { args.extend(["--cursor".into(), checked_arg(&self.cursor, 4096)?]); }
            }
            "submit" => {
                if self.prompt.trim().is_empty() || self.prompt.len() > 65536 || self.prompt.contains('\0') {
                    return Err(invalid("Invalid Cloud prompt"));
                }
                args.extend(["exec".into(), "--env".into(), checked_arg(&self.environment, 512)?, "--attempts".into(), "1".into()]);
                if !self.branch.is_empty() { args.extend(["--branch".into(), checked_arg(&self.branch, 512)?]); }
                args.extend(["--".into(), self.prompt.clone()]);
            }
            "status" | "diff" | "apply" => {
                if self.operation == "apply" && (self.attempt == 0 || self.workspace.is_empty() ||
                    self.digest.len() != 64 || !self.digest.bytes().all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))) {
                    return Err(invalid("Review a specific attempt and select a repository first"));
                }
                args.push(if self.operation == "apply" { "diff".into() } else { self.operation.clone() });
                args.push(checked_arg(&self.task_id, 512)?);
                if self.operation != "status" && self.attempt > 0 {
                    args.extend(["--attempt".into(), self.attempt.to_string()]);
                }
            }
            _ => return Err(invalid("Unknown Cloud operation")),
        }
        Ok(args)
    }
}

#[derive(Serialize)]
struct Output {
    output: String,
    exit_code: i32,
    #[serde(skip_serializing_if = "Option::is_none")]
    digest: Option<String>,
}

fn digest(text: &str) -> String { hex::encode(Sha256::digest(text.as_bytes())) }

async fn bounded(reader: impl AsyncRead + Unpin) -> io::Result<Vec<u8>> {
    let mut output = Vec::new();
    reader.take(LIMIT + 1).read_to_end(&mut output).await?;
    if output.len() as u64 > LIMIT { return Err(invalid("Cloud output exceeded limit")); }
    Ok(output)
}

#[derive(Clone)]
pub(crate) struct Cloud {
    core: PathBuf,
    binary: String,
    cwd: PathBuf,
    env: Arc<BTreeMap<String, String>>,
    gate: Arc<Mutex<()>>,
    shutdown: watch::Receiver<bool>,
}

impl Cloud {
    pub(crate) fn new(core: String, binary: String, shutdown: watch::Receiver<bool>) -> io::Result<Self> {
        if !Path::new(&core).is_absolute() || !Path::new(&binary).is_absolute() {
            return Err(invalid("Absolute Cloud executable paths required"));
        }
        Ok(Self {
            core: core.into(), binary, cwd: std::env::current_dir()?,
            env: Arc::new(std::env::vars_os().filter_map(|(k,v)| Some((k.into_string().ok()?,v.into_string().ok()?))).collect()),
            gate: Arc::new(Mutex::new(())), shutdown,
        })
    }

    pub(crate) fn routes<S: Clone + Send + Sync + 'static>(self) -> Router<S> {
        Router::new().route("/api/codex/cloud", post(handle))
            .layer(DefaultBodyLimit::max(128 * 1024)).with_state(self)
    }

    pub(crate) async fn wait_idle(&self) { let _guard = self.gate.lock().await; }

    async fn run(&self, cwd: &Path, argv: Vec<String>, input: &[u8], deadline: Instant) -> io::Result<Output> {
        if *self.shutdown.borrow() || Instant::now() >= deadline { return Err(invalid("Cloud command interrupted")); }
        let frame = serde_json::to_vec(&json!({"argv":argv,"env":&*self.env,"owned_tree":true}))?;
        if frame.len() > 256 * 1024 { return Err(invalid("Cloud launch frame too large")); }
        let (mut child, mut writer, stdout, stderr) = launch_runtime(&self.core, cwd, &frame, None).await?;
        let send = async move {
            if !input.is_empty() { writer.write_all(input).await?; }
            writer.shutdown().await
        };
        let result = tokio::select! {
            result = timeout_at(deadline, async {
                let (_, status, stdout, stderr) = tokio::try_join!(send, child.wait(), bounded(stdout), bounded(stderr))?;
                let exit_code = status.code().ok_or_else(||invalid("Cloud command terminated by signal"))?;
                let output = if exit_code == 0 {
                    String::from_utf8(stdout).map_err(|_|invalid("Cloud output is not UTF-8"))?
                } else {
                    let output = String::from_utf8_lossy(&stdout);
                    if output.trim().is_empty() { String::from_utf8_lossy(&stderr).into_owned() } else { output.into_owned() }
                };
                Ok::<_,io::Error>(Output { output, exit_code, digest: None })
            }) => result.map_err(|_|invalid("Cloud command timed out; inspect task history or working tree before retrying")).and_then(|r|r),
            _ = crate::wait_for_shutdown(self.shutdown.clone()) => Err(invalid("Bridge stopping; inspect task history or working tree before retrying")),
        };
        if result.is_err() { terminate(&mut child).await?; }
        result
    }

    async fn execute(&self, req: CloudRequest) -> io::Result<Output> {
        let _guard = self.gate.try_lock().map_err(|_|invalid("Cloud operation already running"))?;
        let args = req.args()?;
        let cwd = if req.workspace.is_empty() { self.cwd.clone() } else {
            if !Path::new(&req.workspace).is_absolute() { return Err(invalid("Absolute workspace required")); }
            std::fs::canonicalize(&req.workspace)?
        };
        if !cwd.is_dir() { return Err(invalid("Invalid workspace")); }
        let deadline = Instant::now() + Duration::from_secs(90);
        let mut argv = vec![self.binary.clone()]; argv.extend(args);
        let mut result = self.run(&cwd, argv, &[], deadline).await?;
        if result.exit_code != 0 { return Ok(result); }
        if req.operation == "diff" { result.digest = Some(digest(&result.output)); }
        if req.operation != "apply" { return Ok(result); }
        if result.output.is_empty() || digest(&result.output) != req.digest { return Err(invalid("Cloud diff changed; review again")); }
        let git = |args: &[&str]| std::iter::once("git".to_owned()).chain(args.iter().map(|v|v.to_string())).collect();
        let root = self.run(&cwd, git(&["rev-parse","--show-toplevel"]), &[], deadline).await?;
        if root.exit_code != 0 || Path::new(root.output.trim()) != cwd.as_path() {
            return Err(invalid("Select the root of a Git repository"));
        }
        let clean = self.run(&cwd, git(&["status","--porcelain","--untracked-files=all"]), &[], deadline).await?;
        if clean.exit_code != 0 || !clean.output.trim().is_empty() { return Err(invalid("Working tree must be clean")); }
        let patch = result.output.as_bytes();
        let check = self.run(&cwd, git(&["apply","--check","--"]), patch, deadline).await?;
        if check.exit_code != 0 { return Ok(check); }
        self.run(&cwd, git(&["apply","--"]), patch, deadline).await
    }
}

async fn handle(State(cloud): State<Cloud>, Json(req): Json<CloudRequest>) -> Json<Value> {
    // A client disconnect must not cancel a partially executed native command.
    match tokio::spawn(async move { cloud.execute(req).await }).await {
        Ok(Ok(result)) => Json(json!({"success":true,"result":result})),
        Ok(Err(error)) => Json(json!({"success":false,"error":error.to_string()})),
        Err(_) => Json(json!({"success":false,"error":"Cloud operation interrupted; check task history"})),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn native_cloud_arguments_and_apply_validation() {
        let req = CloudRequest { operation:"submit".into(), environment:"env".into(), prompt:"-- literal prompt".into(), ..Default::default() };
        let args = req.args().unwrap();
        assert_eq!(&args[args.len()-2..], &["--","-- literal prompt"]);
        assert!(CloudRequest { operation:"status".into(),task_id:"--unsafe".into(),..Default::default() }.args().is_err());
        assert!(CloudRequest { operation:"apply".into(), task_id:"task".into(), ..Default::default() }.args().is_err());
        assert_ne!(digest("patch\n"),digest("patch"));
    }
}
