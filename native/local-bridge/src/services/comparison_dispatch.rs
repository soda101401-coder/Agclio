//! Owns comparison-only admission and merge of native dispatch receipts.
use super::*;
use crate::session_runtime::dispatch_comparison_task;
use tokio::sync::OwnedMutexGuard;

#[derive(Debug, Default, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) enum DispatchMode {
    #[default]
    Serial,
    Parallel,
}

impl Service {
    pub(super) fn parallel_allowed(&self) -> bool {
        cfg!(any(
            target_os = "linux",
            target_os = "macos",
            target_os = "windows"
        )) && !cfg!(target_os = "android")
            && crate::bootstrap::android().is_none()
            && self.runtime.host_requests_handle().is_none()
            && self
                .root
                .as_ref()
                .is_some_and(|root| root.is_absolute() && root.is_dir())
    }
    fn other_dispatch_admitted(
        &self,
        ctx: &DriverContext,
        r: &Record,
        other: &Alternative,
        snap: &SessionSnapshot,
    ) -> bool {
        let serial = idle(snap)
            && (other.dispatch == Dispatch::NotSent
                || self.observed_task(ctx, other, &r.plan.task));
        if serial {
            return true;
        }
        if r.plan.dispatch_mode != DispatchMode::Parallel || !self.parallel_allowed() {
            return false;
        }
        // A fresh scoped native active turn must have appeared after the stored
        // dispatch admission. A recovered/synthetic snapshot is not evidence.
        matches!(other.dispatch, Dispatch::Accepted | Dispatch::Reserved)
            && other.before_epoch == Some(snap.bridge_epoch)
            && other
                .before_revision
                .is_some_and(|revision| snap.revision > revision)
            && matches!(
                snap.run_state.phase,
                RunPhase::Running | RunPhase::WaitingApproval
            )
            && snap
                .native_ext
                .get("interruptedTurn")
                .is_none_or(Value::is_null)
            && snap.messages.iter().filter(|m| m.role == "user").count() == 1
            && snap
                .messages
                .iter()
                .any(|m| m.role == "user" && m.text == r.plan.task)
            && (snap
                .run_state
                .active_turn_id
                .as_deref()
                .is_some_and(|id| !id.is_empty())
                || other.dispatch == Dispatch::Accepted)
    }
    pub(super) async fn dispatch(
        &self,
        ctx: &DriverContext,
        r: &mut Record,
        slot: usize,
        headers: HeaderMap,
        gate: OwnedMutexGuard<()>,
    ) -> Result<(), DriverError> {
        let s = self;
        if r.plan.dispatch_mode == DispatchMode::Parallel && !s.parallel_allowed() {
            return Err(DriverError::conflict(
                "Parallel comparison requires a confirmed standalone desktop/remote host",
            ));
        }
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
            s.snapshot(ctx, &r.alternatives[slot])?;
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
            let other_snapshot = s.snapshot(ctx, other)?;
            if !s.other_dispatch_admitted(ctx, r, other, &other_snapshot) {
                return Err(DriverError::conflict(
                    "Wait for the other native alternative to finish",
                ));
            }
            s.observe(ctx, r, slot, true).await?;
            let snap = s.snapshot(ctx, &r.alternatives[slot])?;
            if !idle(&snap) || snap.messages.iter().any(|m| m.role == "user") {
                return Err(DriverError::conflict("Alternative is no longer fresh"));
            }
            let txn = result_digest(&r, slot);
            r.alternatives[slot].dispatch = Dispatch::Reserved;
            r.alternatives[slot].before_revision = Some(snap.revision);
            r.alternatives[slot].before_epoch = Some(snap.bridge_epoch);
            s.save(ctx, r)?;
            // Parallel releases only the comparison mutation lock; the existing
            // per-session dispatch/receipt and workspace lease remain in force.
            let parallel = r.plan.dispatch_mode == DispatchMode::Parallel;
            let submitted_key = snap.key.clone();
            let before_revision = r.alternatives[slot].before_revision;
            let before_epoch = r.alternatives[slot].before_epoch;
            let mut gate = Some(gate);
            if parallel {
                drop(gate.take());
            }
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
                            || b["deduplicated"] == true && b["receiptRecovered"] == true)
                });
            // Only the underlying native dispatcher can classify a confirmed non-dispatch.
            // Rejection or transport failure is reported explicitly, not assumed success.
            let rejected = body.as_ref().is_some_and(|b| {
                matches!(
                    b["outcome"].as_str(),
                    Some("notDispatched" | "notSupported")
                )
            });
            // Avoid lock inversion with a workspace writer queued by another
            // request: the native send already returned its receipt.
            drop(_workspace);
            let _receipt_gate = if parallel {
                let guard = s.gate.clone().lock_owned().await;
                // The other slot may have saved its own receipt while this send awaited.
                // Reload instead of overwriting it with the old pre-send record.
                let current = s.load(ctx, &r.id)?;
                let a = &current.alternatives[slot];
                if current.plan != r.plan
                    || a.key.as_ref() != Some(&submitted_key)
                    || a.dispatch != Dispatch::Reserved
                    || a.before_revision != before_revision
                    || a.before_epoch != before_epoch
                {
                    return Err(DriverError::conflict(
                        "Comparison send receipt owner changed",
                    ));
                }
                *r = current;
                Some(guard)
            } else {
                None
            };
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
            s.save(ctx, r)?;
            if !accepted {
                return Err(DriverError::conflict(if rejected {
                    "Native comparison send rejected; inspect session controls"
                } else {
                    "Native comparison send unconfirmed; inspect its session"
                }));
            }
        }
        Ok(())
    }
}
