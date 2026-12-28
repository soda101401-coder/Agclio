//! Two alternatives over the existing worktree registry and SessionRuntime.
//! A comparison owns only its immutable task, bindings and verification receipts.
//! It does not own an agent, approval, worktree lifetime or merge policy.
use super::{
    storage::write_json_atomic,
    worktrees::{self, ComparisonWorktree},
};
use crate::session_runtime::{
    SessionRuntime,
    driver::{DriverContext, DriverError},
    types::{ProviderId, RunPhase, SessionKey, SessionSnapshot, UsageSummary},
};
#[cfg(test)]
use crate::session_runtime::transport_context;
use axum::{Router, http::HeaderMap, routing::post};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use std::{
    io,
    path::{Path, PathBuf},
    sync::Arc,
};
use tokio::sync::Mutex;

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct Check {
    label: String,
    argv: Vec<String>,
    timeout_seconds: u64,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct Plan {
    #[serde(default)]
    dispatch_mode: DispatchMode,
    project: String,
    repository_id: String,
    base_sha: String,
    task: String,
    checks: Vec<Check>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct Record {
    id: String,
    profile: String,
    runtime_id: Option<String>,
    plan: Plan,
    alternatives: [Alternative; 2],
    selected: Option<usize>,
}
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct Alternative {
    branch: String,
    path: Option<String>,
    worktree_id: Option<String>,
    key: Option<SessionKey>,
    dispatch: Dispatch,
    before_revision: Option<u64>,
    before_epoch: Option<u64>,
    native_turn_id: Option<String>,
    verification: Option<Verification>,
    #[serde(default)]
    prior_verification_ids: Vec<String>,
}
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
enum Dispatch {
    NotSent,
    Reserved,
    Accepted,
    Unconfirmed,
}
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct Verification {
    request_id: String,
    state: VerifyState,
    results: Vec<CheckResult>,
    usage: Option<UsageSummary>,
    observed_tracked_fingerprint: Option<String>,
    observed_untracked_names_fingerprint: Option<String>,
}
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
enum VerifyState {
    Running,
    Complete,
    Unconfirmed,
}
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct CheckResult {
    label: String,
    head: String,
    exit_code: Option<i32>,
    elapsed_ms: Option<u64>,
    output: String,
    output_truncated: bool,
    error: Option<String>,
    checked_tracked_fingerprint: String,
    untracked_entries_before: usize,
    untracked_entries_after: Option<usize>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Request {
    profile: String,
    runtime_id: Option<String>,
    comparison_id: String,
    #[serde(flatten)]
    operation: Operation,
}
// Keep payloads typed and limited to the intended workbench. Verification
// commands are the user's explicit argv, never a model response or environment.
#[derive(Deserialize)]
#[serde(
    tag = "operation",
    rename_all = "camelCase",
    rename_all_fields = "camelCase"
)]
enum Operation {
    Prepare {
        #[serde(default)]
        dispatch_mode: DispatchMode,
        project: String,
        repository_id: String,
        base_sha: String,
        task: String,
        checks: Vec<Check>,
    },
    Get,
    Capabilities,
    Bind {
        slot: usize,
        provider: ProviderId,
        conversation_id: String,
    },
    Dispatch {
        slot: usize,
    },
    Verify {
        slot: usize,
        request_id: String,
        confirm: bool,
    },
    Select {
        slot: usize,
    },
}
#[derive(Clone)]
struct Service {
    runtime: SessionRuntime,
    root: Option<PathBuf>,
    home: Option<PathBuf>,
    gate: Arc<Mutex<()>>,
}

pub(crate) fn routes<S: Clone + Send + Sync + 'static>(
    runtime: SessionRuntime,
    root: Option<PathBuf>,
) -> Router<S> {
    let home = runtime.store().sync().map(|s| s.home_dir().clone());
    Router::new()
        .route("/api/v2/workspaces/comparisons", post(operations::handle))
        .with_state(Service {
            runtime,
            root,
            home,
            gate: Arc::new(Mutex::new(())),
        })
}
fn valid_id(s: &str) -> bool {
    !s.is_empty()
        && s.len() <= 80
        && s.bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_'))
}
fn oid(s: &str) -> bool {
    matches!(s.len(), 40 | 64)
        && s.bytes()
            .all(|c| c.is_ascii_digit() || matches!(c, b'a'..=b'f'))
        && !s.bytes().all(|c| c == b'0')
}
fn fingerprint(parts: &[&str]) -> String {
    let mut h = Sha256::new();
    for p in parts {
        h.update((p.len() as u64).to_le_bytes());
        h.update(p.as_bytes());
    }
    format!("{:x}", h.finalize())
}
fn validate_plan(plan: &Plan) -> Result<(), DriverError> {
    if !Path::new(&plan.project).is_absolute()
        || plan.project.len() > 4096
        || plan.project.chars().any(char::is_control)
        || plan.repository_id.len() != 64
        || !oid(&plan.repository_id)
        || !oid(&plan.base_sha)
        || plan.task.trim().is_empty()
        || plan.task.len() > 32768
        || plan.task.contains('\0')
        || plan.checks.is_empty()
        || plan.checks.len() > 5
    {
        return Err(DriverError::bad_request("Invalid comparison plan"));
    }
    for check in &plan.checks {
        if check.label.trim().is_empty()
            || check.label.len() > 128
            || check.label.chars().any(char::is_control)
            || check.argv.is_empty()
            || check.argv.len() > 64
            || check.argv[0].trim().is_empty()
            || check
                .argv
                .iter()
                .any(|a| a.len() > 2048 || a.chars().any(char::is_control))
            || check.argv.iter().map(String::len).sum::<usize>() > 8192
            || !(1..=90).contains(&check.timeout_seconds)
        {
            return Err(DriverError::bad_request(
                "Invalid explicit verification command",
            ));
        }
    }
    if plan
        .checks
        .iter()
        .enumerate()
        .any(|(i, a)| plan.checks[..i].iter().any(|b| b.label == a.label))
    {
        return Err(DriverError::bad_request(
            "Verification labels must be unique",
        ));
    }
    Ok(())
}
impl Service {
    fn path(&self, ctx: &DriverContext, id: &str) -> Result<PathBuf, DriverError> {
        if !valid_id(id) {
            return Err(DriverError::bad_request("Invalid comparison ID"));
        }
        let home = self
            .home
            .as_ref()
            .ok_or_else(|| DriverError::unavailable("Durable comparison store unavailable"))?;
        Ok(home
            .join("workspace-comparisons-v1")
            .join(&ctx.profile)
            .join(format!("{id}.json")))
    }
    fn load(&self, ctx: &DriverContext, id: &str) -> Result<Record, DriverError> {
        let path = self.path(ctx, id)?;
        let bytes = std::fs::read(path).map_err(|e| {
            if e.kind() == io::ErrorKind::NotFound {
                DriverError::conflict("Comparison does not exist")
            } else {
                DriverError::unavailable("Comparison store unavailable")
            }
        })?;
        let record: Record = serde_json::from_slice(&bytes)
            .map_err(|_| DriverError::internal("Comparison record damaged"))?;
        if record.profile != ctx.profile || record.runtime_id != ctx.runtime_id || record.id != id {
            return Err(DriverError::conflict(
                "Comparison belongs to another runtime or profile",
            ));
        }
        Ok(record)
    }
    fn save(&self, ctx: &DriverContext, record: &Record) -> Result<(), DriverError> {
        write_json_atomic(&self.path(ctx, &record.id)?, record)
            .map_err(|_| DriverError::internal("Comparison receipt could not be persisted"))
    }
    async fn observe(
        &self,
        ctx: &DriverContext,
        record: &Record,
        slot: usize,
        initial: bool,
    ) -> Result<ComparisonWorktree, DriverError> {
        let a = record
            .alternatives
            .get(slot)
            .ok_or_else(|| DriverError::bad_request("Invalid alternative"))?;
        let path = a
            .path
            .as_deref()
            .ok_or_else(|| DriverError::conflict("Worktree preparation incomplete"))?;
        let w = worktrees::comparison_observe(
            &self.runtime,
            self.root.clone(),
            ctx,
            path,
            &record.plan.repository_id,
            &a.branch,
            &record.plan.base_sha,
            initial,
        )
        .await?;
        if a.worktree_id
            .as_deref()
            .is_some_and(|id| id != w.worktree_id)
            || w.repository_id != record.plan.repository_id
            || w.branch != a.branch
        {
            return Err(DriverError::conflict(
                "Comparison worktree identity changed",
            ));
        }
        Ok(w)
    }
    fn snapshot(
        &self,
        ctx: &DriverContext,
        a: &Alternative,
    ) -> Result<SessionSnapshot, DriverError> {
        let key = a
            .key
            .as_ref()
            .ok_or_else(|| DriverError::conflict("Alternative has no native session"))?;
        if key.profile != ctx.profile {
            return Err(DriverError::conflict("Session belongs to another profile"));
        }
        let s = self
            .runtime
            .store()
            .snapshot(key)
            .ok_or_else(|| DriverError::conflict("Native session disappeared"))?;
        if s.canonical_meta.runtime_id != ctx.runtime_id
            || s.canonical_meta.cwd != a.path
            || s.canonical_meta.archived
        {
            return Err(DriverError::conflict(
                "Native session workspace or runtime changed",
            ));
        }
        Ok(s)
    }
    fn observed_task(&self, ctx: &DriverContext, a: &Alternative, task: &str) -> bool {
        let Ok(current) = self.snapshot(ctx, a) else {
            return false;
        };
        if !idle(&current)
            || current
                .native_ext
                .get("interruptedTurn")
                .is_some_and(|v| !v.is_null())
        {
            return false;
        }
        let Some(epoch) = a.before_epoch else {
            return false;
        };
        self.runtime
            .store()
            .memory_completion_snapshot(&current.key, epoch)
            .is_some_and(|raw| completed_task(a, &raw, task))
    }
    fn view(&self, ctx: &DriverContext, r: &Record) -> Result<Value, DriverError> {
        let mut value = projection(r)?;
        value["parallelDispatchSupported"] = json!(self.parallel_allowed());
        for (i, a) in r.alternatives.iter().enumerate() {
            value["alternatives"][i]["nativeSessionBound"] = json!(self.snapshot(ctx, a).is_ok());
            value["alternatives"][i]["nativeTaskComplete"] =
                json!(self.observed_task(ctx, a, &r.plan.task));
        }
        Ok(value)
    }
    async fn prepare(
        &self,
        ctx: &DriverContext,
        id: &str,
        plan: Plan,
    ) -> Result<Record, DriverError> {
        validate_plan(&plan)?;
        if plan.dispatch_mode == DispatchMode::Parallel && !self.parallel_allowed() {
            return Err(DriverError::not_implemented(
                "Parallel comparison requires a confirmed standalone desktop/remote host",
            ));
        }
        let mut record = if self.path(ctx, id)?.exists() {
            let r = self.load(ctx, id)?;
            if r.plan != plan {
                return Err(DriverError::conflict(
                    "Comparison ID already has a different plan",
                ));
            }
            r
        } else {
            let slug = fingerprint(&[
                &ctx.profile,
                ctx.runtime_id.as_deref().unwrap_or("standalone"),
                &plan.repository_id,
                id,
            ]);
            let make = |i| Alternative {
                branch: format!("agclio-compare-{}-{i}", &slug[..24]),
                path: None,
                worktree_id: None,
                key: None,
                dispatch: Dispatch::NotSent,
                before_revision: None,
                before_epoch: None,
                native_turn_id: None,
                verification: None,
                prior_verification_ids: vec![],
            };
            let r = Record {
                id: id.to_owned(),
                profile: ctx.profile.clone(),
                runtime_id: ctx.runtime_id.clone(),
                plan,
                alternatives: [make('a'), make('b')],
                selected: None,
            };
            self.save(ctx, &r)?;
            r
        };
        if record.alternatives.iter().all(|a| a.worktree_id.is_some()) {
            return Ok(record);
        }
        // Each native add is deterministic, existing branches must still be at the exact base.
        // Partial success is deliberately retained for a safe explicit retry.
        for slot in 0..2 {
            if record.alternatives[slot].path.is_none() {
                let path = worktrees::comparison_create(
                    &self.runtime,
                    self.root.clone(),
                    ctx,
                    &record.plan.project,
                    &record.plan.repository_id,
                    &record.plan.base_sha,
                    &record.alternatives[slot].branch,
                )
                .await?;
                record.alternatives[slot].path = Some(path);
                self.save(ctx, &record)?;
            }
            let _workspace = self.runtime.workspace_read_guard().await;
            let w = self.observe(ctx, &record, slot, true).await?;
            record.alternatives[slot].worktree_id = Some(w.worktree_id);
            if slot == 1
                && (record.alternatives[0].path == record.alternatives[1].path
                    || record.alternatives[0].worktree_id == record.alternatives[1].worktree_id)
            {
                return Err(DriverError::conflict(
                    "Alternatives must occupy distinct worktrees",
                ));
            }
            self.save(ctx, &record)?;
        }
        Ok(record)
    }
}
fn idle(s: &SessionSnapshot) -> bool {
    matches!(s.run_state.phase, RunPhase::Idle | RunPhase::Error)
        && s.run_state.active_turn_id.is_none()
        && s.pending_approvals.is_empty()
        && !s.canonical_meta.compacting
        && s.canonical_meta.queued_count == 0
}
fn completed_task(a: &Alternative, s: &SessionSnapshot, task: &str) -> bool {
    if a.dispatch != Dispatch::Accepted
        || !idle(s)
        || s.run_state.phase != RunPhase::Idle
        || s.native_ext
            .get("interruptedTurn")
            .is_some_and(|v| !v.is_null())
        || !a.before_revision.is_some_and(|r| s.revision > r)
        || s.messages.iter().any(|m| m.streaming)
    {
        return false;
    }
    // Fresh session has exactly this one user prompt. Require actual native
    // terminal evidence, or a sealed assistant in the accepted native turn.
    let users: Vec<_> = s.messages.iter().filter(|m| m.role == "user").collect();
    if users.len() != 1 || users[0].text != task {
        return false;
    }
    let turn = a.native_turn_id.as_deref();
    let team = &s.native_ext["teamTurnReceipt"];
    let acp = &s.native_ext["lastPromptResult"];
    let matches = |id: &Value| {
        id.as_str()
            .is_some_and(|v| !v.is_empty() && turn.is_none_or(|t| t == v))
    };
    if matches(&team["turnId"])
        && team["status"] == "COMPLETED"
        && team["runtimeId"].as_str() == s.canonical_meta.runtime_id.as_deref()
    {
        return true;
    }
    if matches(&acp["turnId"]) && acp["stopReason"] == "end_turn" {
        return true;
    }
    turn.is_some_and(|id| {
        s.messages
            .iter()
            .any(|m| m.role == "assistant" && !m.streaming && m.turn_id.as_deref() == Some(id))
    })
}

fn usage(s: &SessionSnapshot) -> Option<UsageSummary> {
    let u = &s.usage;
    (u.total_tokens > 0 || u.input_tokens > 0 || u.output_tokens > 0 || u.cached_input_tokens > 0)
        .then(|| u.clone())
}
fn checked_slot(slot: usize) -> Result<(), DriverError> {
    if slot > 1 {
        Err(DriverError::bad_request("Invalid alternative"))
    } else {
        Ok(())
    }
}
fn projection(record: &Record) -> Result<Value, DriverError> {
    let mut value = serde_json::to_value(record)
        .map_err(|_| DriverError::internal("Comparison projection unavailable"))?;
    for (i, a) in record.alternatives.iter().enumerate() {
        value["alternatives"][i]["clientTxnId"] = json!(result_digest(record, i));
        if let Some(v) = a.verification.as_ref() {
            value["alternatives"][i]["verification"]["passCount"] =
                json!(v.results.iter().filter(|r| r.exit_code == Some(0)).count());
            value["alternatives"][i]["verification"]["checkCount"] =
                json!(record.plan.checks.len());
            value["alternatives"][i]["verification"]["elapsedMs"] =
                json!(v.results.iter().try_fold(0u64, |total, r| {
                    r.elapsed_ms.map(|ms| total.saturating_add(ms))
                }));
            value["alternatives"][i]["verification"]["untrackedContentCovered"] = json!(false);
        }
    }
    Ok(value)
}
fn result_digest(record: &Record, slot: usize) -> String {
    format!(
        "compare-{}-{slot}",
        fingerprint(&[
            &record.profile,
            record.runtime_id.as_deref().unwrap_or("standalone"),
            &record.id
        ])
    )
}

#[path = "comparison_operations.rs"]
mod operations;

#[path = "comparison_dispatch.rs"]
mod dispatch;
use dispatch::DispatchMode;
#[path = "comparison_exec.rs"]
mod executor;
#[cfg(test)]
#[path = "comparison_tests.rs"]
mod tests;
