//! Actual native verification transport; no agent or Git state ownership.
use super::*;
use crate::session_runtime::host_requests::HostRequest;
use std::{
    process::Stdio,
    time::{Duration, Instant},
};
use tokio::io::{AsyncRead, AsyncReadExt};
impl Service {
    pub(super) async fn execute_check(
        &self,
        ctx: &DriverContext,
        w: &ComparisonWorktree,
        check: &Check,
    ) -> Result<CheckResult, DriverError> {
        if let Some(host) = self.runtime.host_requests_handle() {
            let runtime = ctx
                .runtime_id
                .clone()
                .ok_or_else(|| DriverError::bad_request("Select runtime"))?;
            let reply=host.request(HostRequest{provider:ProviderId::Acp,profile:ctx.profile.clone(),
                runtime_id:Some(runtime.clone()),conversation_id:None,kind:"workspaceGit".into(),
                intent:json!({"project":w.path,"operation":"comparison_verify","binding":w.binding,
                    "args":{"argv":check.argv,"timeoutSeconds":check.timeout_seconds,"common":w.common,"head":w.head}})}).await?;
            if reply["runtimeId"].as_str() != Some(runtime.as_str())
                || reply["binding"].as_str() != w.binding.as_deref()
            {
                return Err(DriverError::conflict("Native verification binding changed"));
            }
            let exit = reply["exitCode"]
                .as_i64()
                .and_then(|v| i32::try_from(v).ok())
                .ok_or_else(|| DriverError::internal("Native exit receipt missing"))?;
            let elapsed = reply["elapsedMs"]
                .as_u64()
                .ok_or_else(|| DriverError::internal("Native timing receipt missing"))?;
            let output = reply["output"]
                .as_str()
                .ok_or_else(|| DriverError::internal("Native output receipt missing"))?;
            let (output, cut) = clip(output);
            return Ok(CheckResult {
                label: check.label.clone(),
                head: w.head.clone(),
                exit_code: Some(exit),
                elapsed_ms: Some(elapsed),
                output,
                output_truncated: cut || reply["outputTruncated"] == true,
                error: None,
                checked_tracked_fingerprint: w.tracked_fingerprint.clone(),
                untracked_entries_before: w.untracked_count,
                untracked_entries_after: None,
            });
        }
        let root = self
            .root
            .clone()
            .ok_or_else(|| DriverError::unavailable("Native projects root unavailable"))?;
        super::super::git_runtime::standalone_scope(root, async {
            super::super::git::validate_standalone_path(&w.path, false)
                .map_err(DriverError::bad_request)?;
            standalone_check(w, check).await
        })
        .await
    }
}
const OUTPUT_LIMIT: usize = 65536;
fn clip(s: &str) -> (String, bool) {
    let mut n = s.len().min(OUTPUT_LIMIT);
    while !s.is_char_boundary(n) {
        n -= 1;
    }
    (s[..n].to_owned(), n < s.len())
}
async fn drain(mut stream: impl AsyncRead + Unpin) -> io::Result<(Vec<u8>, bool)> {
    let mut data = Vec::new();
    let mut truncated = false;
    let mut bytes = [0u8; 8192];
    loop {
        let n = stream.read(&mut bytes).await?;
        if n == 0 {
            break;
        }
        let keep = n.min(OUTPUT_LIMIT.saturating_sub(data.len()));
        data.extend_from_slice(&bytes[..keep]);
        truncated |= keep < n;
    }
    Ok((data, truncated))
}
async fn standalone_check(w: &ComparisonWorktree, c: &Check) -> Result<CheckResult, DriverError> {
    // Never inherit bridge authorization credentials into the user command.
    let mut cmd = tokio::process::Command::new(&c.argv[0]);
    for (k, _) in std::env::vars_os() {
        if let Some(name) = k.to_str() {
            let n = name.to_ascii_uppercase();
            if n.starts_with("AGCLIO_")
                || n.starts_with("GIT_")
                || [
                    "TOKEN",
                    "SECRET",
                    "API_KEY",
                    "PASSWORD",
                    "CREDENTIAL",
                    "PRIVATE_KEY",
                ]
                .iter()
                .any(|p| n.contains(p))
            {
                cmd.env_remove(name);
            }
        }
    }
    cmd.args(&c.argv[1..])
        .current_dir(&w.path)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .kill_on_drop(true);
    #[cfg(unix)]
    cmd.process_group(0);
    let start = Instant::now();
    let mut child = cmd
        .spawn()
        .map_err(|_| DriverError::unavailable("Verification command could not be started"))?;
    let group = child.id();
    let stdout = child
        .stdout
        .take()
        .ok_or_else(|| DriverError::internal("No output pipe"))?;
    let stderr = child
        .stderr
        .take()
        .ok_or_else(|| DriverError::internal("No error pipe"))?;
    let outcome = tokio::time::timeout(Duration::from_secs(c.timeout_seconds), async {
        tokio::try_join!(child.wait(), drain(stdout), drain(stderr))
    })
    .await;
    match outcome {
        Ok(Ok((status, (out, t1), (err, t2)))) => {
            let mut data = out;
            let keep = err.len().min(OUTPUT_LIMIT.saturating_sub(data.len()));
            data.extend_from_slice(&err[..keep]);
            let (output, t3) = clip(&String::from_utf8_lossy(&data));
            Ok(CheckResult {
                label: c.label.clone(),
                head: w.head.clone(),
                exit_code: status.code(),
                elapsed_ms: Some(start.elapsed().as_millis() as u64),
                output,
                output_truncated: t1 || t2 || keep < err.len() || t3,
                error: status
                    .code()
                    .is_none()
                    .then(|| "Native process terminated without an exit code".into()),
                checked_tracked_fingerprint: w.tracked_fingerprint.clone(),
                untracked_entries_before: w.untracked_count,
                untracked_entries_after: None,
            })
        }
        _ => {
            // Native child groups are not a security sandbox. No claim of reaping
            // independently detached descendants; uncertainty blocks auto replay.
            #[cfg(unix)]
            if let Some(pid) = group.filter(|_| child.id() == group) {
                unsafe {
                    libc::kill(-(pid as i32), libc::SIGKILL);
                }
            }
            let _ = child.kill().await;
            Err(DriverError::unavailable(
                "Verification command timed out or output receipt unavailable",
            ))
        }
    }
}
