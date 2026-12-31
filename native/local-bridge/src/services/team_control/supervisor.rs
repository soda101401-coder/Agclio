//! Event-driven flush and native mailbox observation for the Team owner.
use super::*;
use tokio::sync::watch;
use tokio::time::Instant;

/// Preserve the existing maximum delay for a dirty non-critical save or failed
/// drain, without an always-on timer when the plane has no work.
const FLUSH_RETRY_MS: u64 = 500;

impl TeamControlPlane {
    pub(super) fn supervisor_delay(&self, ts: u64) -> Option<Duration> {
        let inner = match self.inner.try_lock() {
            Ok(inner) => inner,
            Err(std::sync::TryLockError::Poisoned(err)) => err.into_inner(),
            Err(std::sync::TryLockError::WouldBlock) => {
                return Some(Duration::from_millis(FLUSH_RETRY_MS));
            }
        };
        let dirty = inner.is_dirty().then_some(FLUSH_RETRY_MS);
        let wakeup = inner
            .state
            .pending_wakeups
            .values()
            .map(mailbox::wakeup_deadline_ms)
            .min()
            .map(|deadline| {
                if deadline <= ts {
                    FLUSH_RETRY_MS
                } else {
                    deadline - ts
                }
            });
        dirty
            .into_iter()
            .chain(wakeup)
            .min()
            .map(Duration::from_millis)
    }

    /// Native receipts use the existing store signal. Dirty mutations and
    /// retained notices arm just one deadline; an empty plane sleeps indefinitely.
    pub fn start_supervisor(&self, mut shutdown: watch::Receiver<bool>) -> TeamControlHandle {
        let plane = self.clone();
        let work = self
            .inner
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .work_changed
            .clone();
        let mut run_changes = self
            .session_runtime()
            .map(|runtime| runtime.store().subscribe_run_changes());
        let task = tokio::spawn(async move {
            let reconcile = || {
                let p = plane.clone();
                tokio::task::spawn_blocking(move || nodes::reconcile_native_turns(&p))
            };
            let _ = reconcile().await;
            let next = || {
                plane
                    .supervisor_delay(now_ms())
                    .map(|delay| Instant::now() + delay)
            };
            let mut deadline = next();
            loop {
                if *shutdown.borrow() {
                    break;
                }
                tokio::select! {
                    changed = async {
                        match run_changes.as_mut() {
                            Some(receiver) => receiver.changed().await,
                            None => std::future::pending().await,
                        }
                    } => {
                        if changed.is_err() { run_changes = None; continue; }
                        let _ = reconcile().await;
                    }
                    _ = work.notified() => {
                        // Never postpone a previously scheduled dirty save just
                        // because another mutation arrived before the deadline.
                        deadline = next().map(|candidate| deadline.map_or(candidate, |old| old.min(candidate)));
                        if run_changes.is_none() {
                            run_changes = plane.session_runtime().map(|runtime| runtime.store().subscribe_run_changes());
                            if run_changes.is_some() { let _ = reconcile().await; }
                        }
                    }
                    _ = async {
                        match deadline {
                            Some(at) => tokio::time::sleep_until(at).await,
                            None => std::future::pending().await,
                        }
                    } => {
                        let p = plane.clone();
                        let _ = tokio::task::spawn_blocking(move || p.tick_supervisor(now_ms())).await;
                        // A full mailbox / failed save retains the work and
                        // retries at the previous bounded interval, not a spin.
                        deadline = next();
                    }
                    changed = shutdown.changed() => {
                        if changed.is_err() || *shutdown.borrow() { break; }
                    }
                }
            }
        });
        TeamControlHandle {
            plane: self.clone(),
            supervisor: Some(task),
        }
    }

    pub(super) fn emit_flushed_wakeups(
        inner: &mut ControlInner,
        flushed: &[model::MailboxMessage],
        ts: u64,
        ws_hub: &WsHub,
    ) {
        for msg in flushed {
            let root_id = inner
                .state
                .nodes
                .get(&msg.recipient_session_id)
                .map(|n| n.root_session_id.clone());
            inner.events.emit(
                "wakeup_batch_flushed",
                root_id,
                json!({
                    "message_id": msg.message_id,
                    "recipient_session_id": msg.recipient_session_id,
                    "sender_session_id": msg.sender_session_id,
                    "effective_mode": msg.effective_mode,
                    "body": msg.body,
                }),
                ts,
                Some(ws_hub),
            );
        }
    }

    /// Low-priority flush or retained urgent result retry. Persist before broadcasting.
    pub fn tick_supervisor(&self, ts: u64) -> std::io::Result<usize> {
        let _save = self.save_lock.lock().unwrap_or_else(|e| e.into_inner());
        let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        let inner = &mut *guard;
        let mut flushed_count = 0;
        if inner
            .state
            .pending_wakeups
            .values()
            .any(|batch| mailbox::wakeup_deadline_ms(batch) <= ts)
        {
            let before = inner.state.clone();
            let nodes_ref = &inner.state.nodes;
            let flushed = mailbox::drain_ready_wakeup_batches(
                &mut inner.state.pending_wakeups,
                &mut inner.state.mailbox,
                |parent_id| nodes_ref.get(parent_id).map(|n| n.capabilities.clone()),
                ts,
                false,
            );
            if !flushed.is_empty() {
                self.persist_locked_mutation(inner, before, ts)?;
                Self::emit_flushed_wakeups(inner, &flushed, ts, &self.ws_hub);
                flushed_count = flushed.len();
            }
        }
        if inner.is_dirty() {
            inner.state.updated_at_ms = ts;
            self.store.save(&inner.state)?;
            inner.saved_gen = inner.dirty_gen;
        }
        Ok(flushed_count)
    }

    /// Final shutdown drain: force-flush pending wakeup batches and atomically persist state.
    pub fn shutdown_flush(&self) -> std::io::Result<()> {
        let ts = now_ms();
        let (captured_gen, snapshot) = {
            let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
            let inner = &mut *guard;
            let nodes_ref = &inner.state.nodes;
            let flushed = mailbox::drain_ready_wakeup_batches(
                &mut inner.state.pending_wakeups,
                &mut inner.state.mailbox,
                |parent_id| nodes_ref.get(parent_id).map(|n| n.capabilities.clone()),
                ts,
                true,
            );
            if !flushed.is_empty() {
                inner.mark_dirty();
            }
            inner.state.updated_at_ms = ts;
            (inner.dirty_gen, inner.state.clone())
        };
        let _save_guard = self.save_lock.lock().unwrap_or_else(|e| e.into_inner());
        let already_saved = {
            let guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
            captured_gen <= guard.saved_gen
        };
        if !already_saved {
            self.store.save(&snapshot)?;
            let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
            guard.saved_gen = guard.saved_gen.max(captured_gen);
        }
        Ok(())
    }
}
