use super::{io, BTreeMap, BTreeSet, Codex, Value};

/// Per-process admission state. A call timing out cannot prove the turn was not submitted.
#[derive(Default)]
pub(super) struct TurnGate {
    starting: BTreeMap<u64, String>,
    restricted_starts: BTreeSet<u64>,
    restricted_turns: BTreeSet<(String, String)>,
    active: BTreeSet<(String, String)>,
    completed_while_starting: BTreeSet<(String, String)>,
    uncertain: bool,
    goal_mutations: BTreeMap<u64, (String, bool, bool)>,
    protected_goals: BTreeSet<String>,
    realtime_threads: BTreeSet<String>,
}

impl TurnGate {
    pub(super) fn is_busy(&self) -> bool {
        self.uncertain || !self.starting.is_empty() || !self.active.is_empty() ||
            !self.goal_mutations.is_empty() || !self.protected_goals.is_empty() ||
            !self.realtime_threads.is_empty()
    }

    pub(super) fn interrupt_candidate(&self, thread_id: &str) -> Result<Option<String>, &'static str> {
        if self.starting.values().any(|thread| thread == thread_id) {
            return Err("The Codex turn is still starting");
        }
        let start = (thread_id.to_owned(), String::new());
        let mut turns = self.active.range(start..).take_while(|(thread, _)| thread == thread_id);
        let turn = turns.next().map(|(_, turn)| turn.clone());
        if turns.next().is_some() {
            return Err("Codex reports multiple active turns for this thread");
        }
        Ok(turn)
    }

    pub(super) fn owns_phone_turn(&self, thread: &str, turn: &str) -> bool {
        self.interrupt_candidate(thread).ok().flatten().as_deref() == Some(turn)
            && !self.restricted_turns.contains(&(thread.to_owned(), turn.to_owned()))
    }

    pub(super) fn admit(&mut self, id: u64, params: &Value) {
        if let Some(thread) = identifier(&params["threadId"]).filter(|_| self.starting.len() < 4096) {
            if crate::permissions::codex::restricts_device_tools(params) {
                self.restricted_starts.insert(id);
            }
            self.starting.insert(id, thread.to_owned());
        } else {
            self.uncertain = true;
        }
    }

    /// Rolls back admission state ONLY when zero bytes were written to Codex stdin.
    pub(super) fn cancel_unwritten(&mut self, id: u64) {
        self.restricted_starts.remove(&id);
        self.starting.remove(&id);
        self.goal_mutations.remove(&id);
        self.completed_while_starting.retain(|(thread, _)| self.starting.values().any(|t| t == thread));
    }

    pub(super) fn clear_on_exit(&mut self) {
        self.restricted_starts.clear();
        self.restricted_turns.clear();
        self.starting.clear();
        self.active.clear();
        self.completed_while_starting.clear();
        self.goal_mutations.clear();
        self.protected_goals.clear();
        self.realtime_threads.clear();
        self.uncertain = false;
    }

    pub(super) fn admit_goal(&mut self, id: u64, method: &str, params: &Value) {
        if !matches!(method, "thread/goal/set" | "thread/goal/clear") {
            return;
        }
        if let Some(thread) = identifier(&params["threadId"]).filter(|_| self.goal_mutations.len() < 4096) {
            self.goal_mutations.insert(id, (thread.to_owned(), method == "thread/goal/clear", false));
        } else {
            self.uncertain = true;
        }
    }

    fn goal_status(&mut self, thread: &str, status: &Value) {
        if matches!(status.as_str(), Some("paused" | "complete" | "blocked" | "usageLimited" | "budgetLimited")) {
            self.protected_goals.remove(thread);
        } else {
            // Unknown status is potentially runnable. Protect until authoritative reconciliation.
            self.protected_goals.insert(thread.to_owned());
        }
    }

    fn goal_reply(&mut self, id: u64, reply: &Value) {
        let Some((thread, clear, superseded)) = self.goal_mutations.remove(&id) else { return };
        if superseded || reply["error"]["code"].is_number() {
            return;
        }
        if !reply["error"].is_null() {
            self.protected_goals.insert(thread);
            return;
        }
        if clear && reply["result"]["cleared"].as_bool() == Some(true) {
            self.protected_goals.remove(&thread);
        } else if !clear && reply["result"]["goal"]["threadId"].as_str() == Some(thread.as_str()) {
            self.goal_status(&thread, &reply["result"]["goal"]["status"]);
        } else {
            self.protected_goals.insert(thread);
        }
    }

    pub(super) fn reply(&mut self, id: u64, reply: &Value) {
        self.goal_reply(id, reply);
        let Some(thread) = self.starting.remove(&id) else { return };
        let restricted = self.restricted_starts.remove(&id);
        if !reply["error"].is_null() && !reply["error"]["code"].is_number() {
            self.uncertain = true;
        } else if reply["error"].is_null() {
            if let Some(turn) = identifier(&reply["result"]["turn"]["id"]) {
                let key = (thread, turn.to_owned());
                if !self.completed_while_starting.contains(&key) {
                    if restricted { self.restricted_turns.insert(key.clone()); }
                    self.active.insert(key);
                }
            } else {
                self.uncertain = true;
            }
        }
        self.completed_while_starting.retain(|(thread, _)| self.starting.values().any(|id| id == thread));
    }

    pub(super) fn event(&mut self, method: &str, params: &Value) {
        if matches!(method, "thread/realtime/started" | "thread/realtime/closed") {
            if let Some(thread) = identifier(&params["threadId"]) {
                if method == "thread/realtime/started" {
                    self.realtime_threads.insert(thread.to_owned());
                } else {
                    self.realtime_threads.remove(thread);
                }
            }
            return;
        }
        if matches!(method, "thread/goal/updated" | "thread/goal/cleared") {
            let Some(thread) = identifier(&params["threadId"]) else {
                self.uncertain = true;
                return;
            };
            if method == "thread/goal/cleared" {
                self.protected_goals.remove(thread);
            } else {
                self.goal_status(thread, &params["goal"]["status"]);
            }
            // On the ordered stdout stream, a later RPC acknowledgement may describe the
            // pre-notification state. It still ends admission, not the notification state.
            for (owner, _, superseded) in self.goal_mutations.values_mut() {
                if owner == thread {
                    *superseded = true;
                }
            }
            return;
        }
        if !matches!(method, "turn/started" | "turn/completed") {
            return;
        }
        let Some((thread, turn)) = identifier(&params["threadId"]).zip(identifier(&params["turn"]["id"])) else {
            self.uncertain = true;
            return;
        };
        let key = (thread.to_owned(), turn.to_owned());
        if method == "turn/started" {
            self.active.insert(key);
        } else {
            self.restricted_turns.remove(&key);
            self.active.remove(&key);
            if self.starting.values().any(|id| id == thread) {
                if self.completed_while_starting.len() < 4096 {
                    self.completed_while_starting.insert(key);
                } else {
                    self.uncertain = true;
                }
            }
        }
    }
}

fn identifier(value: &Value) -> Option<&str> {
    value.as_str().filter(|id| !id.is_empty())
}

impl Codex {
    /// The native session owns every thread's requests. Decide under the same lock
    /// as request publication and reply admission, then release it before reaping.
    pub(crate) async fn stop_if_idle(&self) -> io::Result<bool> {
        {
            let session = self.inner.lock().await;
            if !session.calls.is_empty() || !session.pending.is_empty() ||
                session.reply_writes != 0 || session.login_start.is_some() || session.turns.is_busy() {
                return Ok(false);
            }
            self.stop_requested.send_replace(true);
        }
        self.wait_for_reap().await?;
        Ok(true)
    }

    pub(crate) async fn stop_if_idle_for(&self, idle_after: std::time::Duration) -> io::Result<bool> {
        {
            let session = self.inner.lock().await;
            if !session.calls.is_empty() || !session.pending.is_empty() ||
                session.reply_writes != 0 || session.login_start.is_some() || session.turns.is_busy() {
                return Ok(false);
            }
            if self.last_activity.lock().unwrap_or_else(|e| e.into_inner()).elapsed() < idle_after {
                return Ok(false);
            }
            self.stop_requested.send_replace(true);
        }
        self.wait_for_reap().await?;
        Ok(true)
    }
}

#[cfg(test)]
mod tests {
    use super::TurnGate;
    use serde_json::json;

    #[test]
    fn quiet_realtime_call_keeps_its_owner_until_native_close() {
        let mut gate = TurnGate::default();
        gate.event("thread/realtime/started", &json!({"threadId": "voice"}));
        assert!(gate.is_busy());
        gate.event("thread/realtime/closed", &json!({"threadId": "different"}));
        assert!(gate.is_busy());
        gate.event("thread/realtime/closed", &json!({"threadId": "voice"}));
        assert!(!gate.is_busy());
        gate.event("thread/realtime/started", &json!({"threadId": "voice"}));
        gate.clear_on_exit();
        assert!(!gate.is_busy());
    }

    #[test]
    fn realtime_native_handoff_owns_the_phone_turn_without_client_turn_start() {
        let mut gate = TurnGate::default();
        gate.event("thread/realtime/started", &json!({"threadId":"voice"}));
        // The official realtime backend routes handoffs through its own turn admission.
        // The host receives a turn notification, not a second client turn/start RPC.
        gate.event("turn/started", &json!({"threadId":"voice","turn":{"id":"handoff"}}));
        assert!(gate.owns_phone_turn("voice", "handoff"));
        assert!(!gate.owns_phone_turn("other", "handoff"));
        assert!(!gate.owns_phone_turn("voice", "old"));
        gate.event("turn/completed", &json!({"threadId":"voice","turn":{"id":"handoff","status":"interrupted"}}));
        assert!(!gate.owns_phone_turn("voice", "handoff"));
        assert!(gate.is_busy()); // Voice is still connected after the work turn ends.
        gate.event("thread/realtime/closed", &json!({"threadId":"voice"}));
        assert!(!gate.is_busy());
    }

    #[test]
    fn phone_calls_require_matching_unrestricted_live_turn() {
        let mut gate = TurnGate::default();
        for (id, policy, allowed) in [(1, "readOnly", false), (2, "workspaceWrite", true)] {
            gate.admit(id, &json!({"threadId":"a","sandboxPolicy":{"type":policy}}));
            assert!(!gate.owns_phone_turn("a", "t"));
            gate.reply(id, &json!({"result":{"turn":{"id":"t"}}}));
            assert_eq!(gate.owns_phone_turn("a", "t"), allowed);
            assert!(!gate.owns_phone_turn("b", "t"));
            assert!(!gate.owns_phone_turn("a", "old"));
            gate.event("turn/completed", &json!({"threadId":"a","turn":{"id":"t"}}));
            assert!(!gate.owns_phone_turn("a", "t"));
        }
    }

    #[test]
    fn acknowledges_only_the_matching_turn() {
        let mut gate = TurnGate::default();
        gate.admit(4, &json!({"threadId":"a"}));
        assert!(gate.is_busy());
        gate.reply(4, &json!({"result":{"turn":{"id":"1"}}}));
        gate.event("turn/completed", &json!({"threadId":"b","turn":{"id":"1"}}));
        assert!(gate.is_busy());
        gate.event("turn/completed", &json!({"threadId":"a","turn":{"id":"1"}}));
        assert!(!gate.is_busy());
    }

    #[test]
    fn completion_before_reply_does_not_revive_the_turn() {
        let mut gate = TurnGate::default();
        gate.admit(4, &json!({"threadId":"a"}));
        let params = json!({"threadId":"a","turn":{"id":"1"}});
        gate.event("turn/started", &params);
        gate.event("turn/completed", &params);
        assert!(gate.is_busy());
        gate.reply(4, &json!({"result":{"turn":{"id":"1"}}}));
        assert!(!gate.is_busy());
    }

    #[test]
    fn unknown_outcome_fails_closed_and_explicit_rejection_releases() {
        let mut gate = TurnGate::default();
        gate.admit(4, &json!({"threadId":"a"}));
        gate.reply(5, &json!({"error":{"code":-1}}));
        assert!(gate.is_busy());
        gate.reply(4, &json!({"error":{"code":-1}}));
        assert!(!gate.is_busy());
        gate.admit(6, &json!({"threadId":"a"}));
        gate.reply(6, &json!({"result":{}}));
        assert!(gate.is_busy());
    }

    #[test]
    fn persistent_goal_protects_idle_gaps_and_clears_only_on_confirmed_status() {
        let mut gate = TurnGate::default();
        let params = json!({"threadId":"a"});
        gate.admit_goal(4, "thread/goal/set", &params);
        assert!(gate.is_busy());
        gate.reply(4, &json!({"result":{"goal":{"threadId":"a","status":"active"}}}));
        assert!(gate.is_busy());
        gate.event("turn/completed", &json!({"threadId":"a","turn":{"id":"1"}}));
        assert!(gate.is_busy());
        gate.admit_goal(5, "thread/goal/clear", &params);
        gate.reply(5, &json!({"result":{"cleared":false}}));
        assert!(gate.is_busy());
        gate.admit_goal(6, "thread/goal/set", &params);
        gate.reply(6, &json!({"result":{"goal":{"threadId":"a","status":"paused"}}}));
        assert!(!gate.is_busy());
    }

    #[test]
    fn goal_notification_outweighs_a_delayed_reply() {
        let mut gate = TurnGate::default();
        gate.admit_goal(4, "thread/goal/set", &json!({"threadId":"a"}));
        gate.event("thread/goal/updated", &json!({"threadId":"a","goal":{"status":"complete"}}));
        assert!(gate.is_busy());
        gate.reply(4, &json!({"result":{"goal":{"threadId":"a","status":"active"}}}));
        assert!(!gate.is_busy());
    }
}
