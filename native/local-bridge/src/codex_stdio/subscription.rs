//! Native request dispatch and per-thread subscription ordering.
use super::*;

impl Codex {
    // HTTP callers share one detached operation, even for history reads.
    pub(crate) async fn dispatch(&self, method: String, params: Value, limit: Duration) -> Value {
        let deadline = Instant::now() + limit;
        let server = self.clone();
        tokio::spawn(async move {
            server.call_subscribed(&method, params, deadline).await
        }).await.unwrap_or_else(|_| unknown_outcome("Codex RPC operation stopped"))
    }

    pub(super) async fn call_subscribed(&self, method: &str, mut params: Value, deadline: Instant) -> Value {
        let completed_epoch=params.as_object_mut().and_then(|p|p.remove("_agclio_team_resume_epoch")).and_then(|v|v.as_u64());
        let android_local = cfg!(target_os = "android") && self.execution_id().is_some() && !self.binding.local_sandbox_enabled;
        local_permission_default(method, &mut params, android_local);
        // An active goal can immediately start a native turn; reads, pause and clear must not load a thread.
        let subscribe = needs_subscription(method) || method == "thread/realtime/start"
            || (method == "thread/goal/set" && params["status"].as_str() == Some("active"));
        if changes_subscription(method) || subscribe {
            let per_thread_gate = thread_id(&params).map(|id| self.thread_gate(id));
            let gate = if let Some(ref mutex) = per_thread_gate {
                let Ok(guard) = timeout_at(deadline, mutex.lock()).await else {
                    return not_dispatched("Codex subscription admission timed out");
                };
                if *self.stop_requested.borrow() || Instant::now() >= deadline {
                    return not_dispatched("Codex subscription is stopping or deadline expired");
                }
                Some(guard)
            } else {
                None
            };
            if subscribe {
                if let Some(id) = thread_id(&params) {
                    let subscribed = {
                        let state=self.inner.lock().await;
                        if completed_epoch.is_some_and(|epoch|epoch!=state.account_epoch||!state.subscribed.contains(id)) {
                            return not_dispatched("Original completed Team subscription or account changed");
                        }
                        state.subscribed.contains(id)
                    };
                    if !subscribed {
                        let mut resume_params = json!({"threadId": id, "excludeTurns": true});
                        if !crate::permissions::codex::restricts_device_tools(&params) {
                            self.prepare_video("thread/resume", &mut resume_params, deadline).await;
                        }
                        let resumed = self.call("thread/resume", resume_params.clone(), deadline.saturating_duration_since(Instant::now())).await;
                        if resumed["success"] != true {
                            // The prerequisite resume may be ambiguous, but the requested operation was not sent.
                            let mut failure = resumed;
                            failure["outcome"] = json!("notDispatched");
                            return failure;
                        }
                        if thread_id(&resumed["result"]) != Some(id) {
                            return failed("Codex resumed an unexpected thread");
                        }
                        let mut session = self.inner.lock().await;
                        track_subscription(&mut session, "thread/resume", &resume_params, &resumed["result"]);
                    }
                }
                // The actual work must not hold the subscription lock:
                // approvals, cancellation and other threads remain independent.
                drop(gate);
                return self.call(method, params, deadline.saturating_duration_since(Instant::now())).await;
            }
            self.prepare_video(method, &mut params, deadline).await;
            let result = self.call(method, params.clone(), deadline.saturating_duration_since(Instant::now())).await;
            if result["success"] == true {
                track_subscription(&mut *self.inner.lock().await, method, &params, &result["result"]);
                if matches!(method, "thread/archive" | "thread/delete") {
                    if let Some(thread) = thread_id(&params) {
                        self.retire_browser_tools(thread);
                    }
                }
            }
            drop(gate);
            return result;
        }
        self.call(method, params, deadline.saturating_duration_since(Instant::now())).await
    }
}
