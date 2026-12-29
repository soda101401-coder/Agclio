//! HTTP request handling and verification orchestration for workspace comparisons.

use super::{
    CheckResult, DriverContext, DriverError, HeaderMap, Operation, Plan, Record, Request, Service,
    SessionKey, Verification, VerifyState, checked_slot, idle, usage, valid_id,
};
use crate::session_runtime::{err_response, transport_context};
use axum::{
    Json, extract::State,
    response::{IntoResponse, Response},
};
use serde_json::{Value, json};

pub(super) async fn handle(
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
    if matches!(&req.operation, Operation::Capabilities) {
        return Ok(json!({
            "parallelDispatchSupported": s.parallel_allowed(),
        }));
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
    let _active = s.runtime.command_lease()?;
    if s.runtime.is_shutting_down() {
        return Err(DriverError::unavailable("Bridge is shutting down"));
    }
    let r = match req.operation {
        Operation::Prepare {
            dispatch_mode,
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
                    dispatch_mode,
                    project,
                    repository_id,
                    base_sha,
                    task,
                    checks,
                },
            )
            .await?
        }
        Operation::Get | Operation::Capabilities => unreachable!(),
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
                    s.dispatch(&ctx, &mut r, slot, headers, gate).await?;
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
