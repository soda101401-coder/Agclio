//! Two alternatives over the existing worktree registry and SessionRuntime.
//! A comparison owns only its immutable task, bindings and verification receipts.
//! It does not own an agent, approval, worktree lifetime or merge policy.
use super::{
    storage::write_json_atomic,
    worktrees::{self, ComparisonWorktree},
};
use crate::session_runtime::{
    SessionRuntime, dispatch_comparison_task,
    driver::{DriverContext, DriverError},
    err_response, transport_context,
    types::{ProviderId, RunPhase, SessionKey, SessionSnapshot, UsageSummary},
};
use axum::{
    Json, Router,
    extract::State,
    http::HeaderMap,
    response::{IntoResponse, Response},
    routing::post,
};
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
        project: String,
        repository_id: String,
        base_sha: String,
        task: String,
        checks: Vec<Check>,
    },
    Get,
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
        .route("/api/v2/workspaces/comparisons", post(handle))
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
        value["paseoFreshCreateSupported"] = json!(false);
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
    let paseo = &s.native_ext["paseoTerminal"];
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
    if matches(&paseo["turnId"]) && paseo["status"] == "turn_completed" {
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

async fn handle(
    State(s): State<Service>,
    headers: HeaderMap,
    Json(req): Json<Request>,
) -> Response {
    let result = execute(s, headers, req).await;
    match result {
        Ok(v) => Json(json!({"success":true,"comparison":v})).into_response(),
        Err(e) => err_response(e),
    }
}
async fn execute(s: Service, headers: HeaderMap, req: Request) -> Result<Value, DriverError> {
    let ctx = transport_context(&headers, Some(req.profile), req.runtime_id)?;
    if s.runtime.host_requests_handle().is_some() && ctx.runtime_id.is_none() {
        return Err(DriverError::bad_request(
            "Select the owning execution environment",
        ));
    }
    let id = req.comparison_id;
    if matches!(&req.operation, Operation::Get) {
        let mut r = s.load(&ctx, &id)?;
        // A running receipt without a live mutator may be from a prior bridge process.
        // Mark it unconfirmed in the view; never restart a command on read.
        if s.gate.try_lock().is_ok() {
            for a in &mut r.alternatives {
                if let Some(v) = a.verification.as_mut() {
                    if v.state == VerifyState::Running {
                        v.state = VerifyState::Unconfirmed;
                    }
                }
            }
        }
        return s.view(&ctx, &r);
    }
    let gate = s
        .gate
        .clone()
        .try_lock_owned()
        .map_err(|_| DriverError::conflict("Comparison operation already running"))?;
    let _active = s.runtime.command_lease();
    if s.runtime.is_shutting_down() {
        return Err(DriverError::unavailable("Bridge is shutting down"));
    }
    let r = match req.operation {
        Operation::Prepare {
            project,
            repository_id,
            base_sha,
            task,
            checks,
        } => {
            s.prepare(
                &ctx,
                &id,
                Plan {
                    project,
                    repository_id,
                    base_sha,
                    task,
                    checks,
                },
            )
            .await?
        }
        Operation::Get => unreachable!(),
        other => {
            let mut r = s.load(&ctx, &id)?;
            // A run left Running after the only bridge owner disappeared is uncertain.
            // An explicit new verification ID may rerun after the user has inspected it.
            for a in &mut r.alternatives {
                if let Some(v) = a.verification.as_mut() {
                    if v.state == VerifyState::Running {
                        v.state = VerifyState::Unconfirmed;
                    }
                }
            }
            match other {
                Operation::Bind {
                    slot,
                    provider,
                    conversation_id,
                } => {
                    checked_slot(slot)?;
                    if provider == ProviderId::Paseo {
                        return Err(DriverError::not_implemented(
                            "Paseo native creation requires its first prompt; fresh session comparison is unavailable",
                        ));
                    }
                    if r.alternatives.iter().any(|a| a.worktree_id.is_none()) {
                        return Err(DriverError::conflict("Prepare both worktrees first"));
                    }
                    let _workspace = s.runtime.workspace_read_guard().await;
                    s.observe(&ctx, &r, slot, true).await?;
                    let key = SessionKey::validated(&ctx.profile, provider, conversation_id)
                        .map_err(DriverError::bad_request)?;
                    if r.alternatives[1 - slot].key.as_ref() == Some(&key) {
                        return Err(DriverError::conflict(
                            "Alternatives need distinct native sessions",
                        ));
                    }
                    if let Some(existing) = r.alternatives[slot].key.as_ref() {
                        if existing != &key {
                            return Err(DriverError::conflict("Alternative is already bound"));
                        }
                    } else {
                        r.alternatives[slot].key = Some(key);
                        let snap = s.snapshot(&ctx, &r.alternatives[slot])?;
                        if !idle(&snap) || snap.messages.iter().any(|m| m.role == "user") {
                            return Err(DriverError::conflict(
                                "Bind a fresh idle session before sending its task",
                            ));
                        }
                        s.save(&ctx, &r)?;
                    }
                }
                Operation::Dispatch { slot } => {
                    checked_slot(slot)?;
                    if r.alternatives.iter().any(|a| a.key.is_none()) {
                        return Err(DriverError::conflict("Bind both native sessions first"));
                    }
                    if r.selected.is_some() {
                        return Err(DriverError::conflict(
                            "Comparison has already been selected",
                        ));
                    }
                    let _workspace = s.runtime.workspace_read_guard().await;
                    if r.alternatives[slot].dispatch == Dispatch::Accepted {
                        s.snapshot(&ctx, &r.alternatives[slot])?;
                    } else {
                        if r.alternatives[slot].dispatch == Dispatch::Unconfirmed
                            || r.alternatives[slot].dispatch == Dispatch::Reserved
                        {
                            // Recovery is transparent rather than blindly replayed. Existing regular
                            // session send receipt remains authoritative for explicit inspection.
                            return Err(DriverError::conflict(
                                "Previous comparison send is unconfirmed; inspect its native session",
                            ));
                        }
                        let other = &r.alternatives[1 - slot];
                        let other_snapshot = s.snapshot(&ctx, other)?;
                        if !idle(&other_snapshot)
                            || (other.dispatch != Dispatch::NotSent
                                && !s.observed_task(&ctx, other, &r.plan.task))
                        {
                            return Err(DriverError::conflict(
                                "Wait for the other native alternative to finish",
                            ));
                        }
                        s.observe(&ctx, &r, slot, true).await?;
                        let snap = s.snapshot(&ctx, &r.alternatives[slot])?;
                        if !idle(&snap) || snap.messages.iter().any(|m| m.role == "user") {
                            return Err(DriverError::conflict("Alternative is no longer fresh"));
                        }
                        let txn = result_digest(&r, slot);
                        r.alternatives[slot].dispatch = Dispatch::Reserved;
                        r.alternatives[slot].before_revision = Some(snap.revision);
                        r.alternatives[slot].before_epoch = Some(snap.bridge_epoch);
                        s.save(&ctx, &r)?;
                        let response = dispatch_comparison_task(
                            s.runtime.clone(),
                            headers,
                            ctx.profile.clone(),
                            ctx.runtime_id.clone(),
                            snap.key,
                            r.plan.task.clone(),
                            txn,
                        )
                        .await;
                        let status = response.status();
                        let body = axum::body::to_bytes(response.into_body(), 2 * 1024 * 1024)
                            .await
                            .ok()
                            .and_then(|b| serde_json::from_slice::<Value>(&b).ok());
                        let accepted = status.is_success()
                            && body.as_ref().is_some_and(|b| {
                                b["success"] == true
                                    && (b["receiptDurable"] == true
                                        || b["deduplicated"] == true
                                            && b["receiptRecovered"] == true)
                            });
                        // Only the underlying native dispatcher can classify a confirmed non-dispatch.
                        // Rejection or transport failure is reported explicitly, not assumed success.
                        let rejected = body.as_ref().is_some_and(|b| {
                            matches!(
                                b["outcome"].as_str(),
                                Some("notDispatched" | "notSupported")
                            )
                        });
                        if accepted {
                            if let Some(b) = body.as_ref() {
                                r.alternatives[slot].native_turn_id = b["result"]["turnId"]
                                    .as_str()
                                    .or_else(|| b["result"]["result"]["turn"]["id"].as_str())
                                    .or_else(|| b["result"]["turn"]["id"].as_str())
                                    .filter(|id| !id.is_empty())
                                    .map(str::to_owned);
                            }
                        }
                        r.alternatives[slot].dispatch = if accepted {
                            Dispatch::Accepted
                        } else if rejected {
                            Dispatch::NotSent
                        } else {
                            Dispatch::Unconfirmed
                        };
                        s.save(&ctx, &r)?;
                        if !accepted {
                            return Err(DriverError::conflict(if rejected {
                                "Native comparison send rejected; inspect session controls"
                            } else {
                                "Native comparison send unconfirmed; inspect its session"
                            }));
                        }
                    }
                }
                Operation::Verify {
                    slot,
                    request_id,
                    confirm,
                } => {
                    checked_slot(slot)?;
                    if !confirm || !valid_id(&request_id) {
                        return Err(DriverError::bad_request(
                            "Confirm the exact verification commands",
                        ));
                    }
                    if r.selected.is_some() {
                        return Err(DriverError::conflict(
                            "Comparison has already been selected",
                        ));
                    }
                    if r.alternatives[slot]
                        .prior_verification_ids
                        .contains(&request_id)
                    {
                        return Err(DriverError::conflict(
                            "A newer verification replaced this request",
                        ));
                    }
                    if r.alternatives[slot]
                        .verification
                        .as_ref()
                        .is_some_and(|v| v.request_id == request_id)
                    {
                        s.save(&ctx, &r)?;
                    } else {
                        let a = &r.alternatives[slot];
                        let snap = s.snapshot(&ctx, a)?;
                        if !s.observed_task(&ctx, a, &r.plan.task) {
                            return Err(DriverError::conflict(
                                "Wait for confirmed native task completion",
                            ));
                        }
                        if !s.observed_task(&ctx, &r.alternatives[1 - slot], &r.plan.task) {
                            return Err(DriverError::conflict(
                                "Wait for both native alternatives before verification",
                            ));
                        }
                        // Persist admission before any command can run. The worker owns the
                        // global comparison gate and a native work lease until receipt saving.
                        if let Some(previous) = r.alternatives[slot].verification.take() {
                            if r.alternatives[slot].prior_verification_ids.len() >= 128 {
                                return Err(DriverError::conflict(
                                    "Comparison verification history is full",
                                ));
                            }
                            r.alternatives[slot]
                                .prior_verification_ids
                                .push(previous.request_id);
                        }
                        r.alternatives[slot].verification = Some(Verification {
                            request_id,
                            state: VerifyState::Running,
                            results: vec![],
                            usage: usage(&snap),
                            observed_tracked_fingerprint: None,
                            observed_untracked_names_fingerprint: None,
                        });
                        s.save(&ctx, &r)?;
                        let view = s.view(&ctx, &r)?;
                        tokio::spawn(async move {
                            let _gate = gate;
                            let _active = _active;
                            s.run_verification(&ctx, &mut r, slot).await;
                        });
                        return Ok(view);
                    }
                }
                Operation::Select { slot } => {
                    checked_slot(slot)?;
                    if r.selected.is_some_and(|v| v != slot) {
                        return Err(DriverError::conflict(
                            "Comparison selection already recorded",
                        ));
                    }
                    let _workspace = s.runtime.workspace_read_guard().await;
                    s.snapshot(&ctx, &r.alternatives[slot])?;
                    if r.selected == Some(slot) {
                        return s.view(&ctx, &r);
                    }
                    for i in 0..2 {
                        let current = s.observe(&ctx, &r, i, false).await?;
                        if !s.observed_task(&ctx, &r.alternatives[i], &r.plan.task) {
                            return Err(DriverError::conflict(
                                "Alternative has not finished its native task",
                            ));
                        }
                        let v = r.alternatives[i]
                            .verification
                            .as_ref()
                            .filter(|v| v.state == VerifyState::Complete)
                            .ok_or_else(|| {
                                DriverError::conflict(
                                    "Both alternatives need complete verification receipts",
                                )
                            })?;
                        if v.observed_tracked_fingerprint.as_deref()
                            != Some(&current.tracked_fingerprint)
                            || v.observed_untracked_names_fingerprint.as_deref()
                                != Some(&current.untracked_names_fingerprint)
                        {
                            return Err(DriverError::conflict(
                                "Working tree changed after verification; rerun checks",
                            ));
                        }
                    }
                    r.selected = Some(slot);
                    s.save(&ctx, &r)?;
                }
                _ => unreachable!(),
            }
            r
        }
    };
    s.view(&ctx, &r)
}

impl Service {
    async fn run_verification(&self, ctx: &DriverContext, record: &mut Record, slot: usize) {
        let _workspace = self.runtime.workspace_read_guard().await;
        let Some(key) = record.alternatives[slot].key.clone() else {
            return;
        };
        let _session = self.runtime.lock_session(&key).await;
        let checks = record.plan.checks.clone();
        let mut success = true;
        for check in checks {
            let result = async {
                if self.runtime.is_shutting_down() {
                    return Err(DriverError::unavailable("Bridge is shutting down"));
                }
                self.snapshot(ctx, &record.alternatives[slot])?;
                if !self.observed_task(ctx, &record.alternatives[slot], &record.plan.task) {
                    return Err(DriverError::conflict("Native session is no longer idle"));
                }
                let w = self.observe(ctx, record, slot, false).await?;
                if record.alternatives[slot]
                    .verification
                    .as_ref()
                    .and_then(|v| v.observed_tracked_fingerprint.as_deref())
                    .is_some_and(|v| v != w.tracked_fingerprint)
                {
                    return Err(DriverError::conflict(
                        "Tracked source changed between checks",
                    ));
                }
                let mut receipt = self.execute_check(ctx, &w, &check).await?;
                let after = self.observe(ctx, record, slot, false).await?;
                let session = self.snapshot(ctx, &record.alternatives[slot])?;
                receipt.untracked_entries_after = Some(after.untracked_count);
                if w.head != after.head
                    || w.worktree_id != after.worktree_id
                    || w.binding != after.binding
                    || w.tracked_fingerprint != after.tracked_fingerprint
                    || !idle(&session)
                {
                    receipt.error = Some(
                        "Workspace changed during verification; result is not comparable".into(),
                    );
                    receipt.exit_code = None;
                }
                Ok((
                    receipt,
                    after.tracked_fingerprint,
                    after.untracked_names_fingerprint,
                ))
            }
            .await;
            let receipt = match result {
                Ok((v, tracked, names)) => {
                    if let Some(state) = record.alternatives[slot].verification.as_mut() {
                        state.observed_tracked_fingerprint = Some(tracked);
                        state.observed_untracked_names_fingerprint = Some(names);
                    }
                    v
                }
                Err(_) => CheckResult {
                    label: check.label.clone(),
                    head: String::new(),
                    exit_code: None,
                    elapsed_ms: None,
                    output: String::new(),
                    output_truncated: false,
                    error: Some("Native verification receipt unconfirmed or scope changed".into()),
                    checked_tracked_fingerprint: String::new(),
                    untracked_entries_before: 0,
                    untracked_entries_after: None,
                },
            };
            let uncertain = receipt.exit_code.is_none();
            if let Some(v) = record.alternatives[slot].verification.as_mut() {
                v.results.push(receipt);
            }
            if self.save(ctx, record).is_err() {
                return;
            }
            if uncertain {
                success = false;
                break;
            }
        }
        if let Some(v) = record.alternatives[slot].verification.as_mut() {
            v.state = if success {
                VerifyState::Complete
            } else {
                VerifyState::Unconfirmed
            };
        }
        let _ = self.save(ctx, record);
    }
}

#[path = "comparison_exec.rs"]
mod executor;
#[cfg(test)]
#[path = "comparison_tests.rs"]
mod tests;
