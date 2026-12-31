//! One real lease per native video tool invocation. The final lease owns idle.
use super::{VideoStudioState, announce_activity};
use std::collections::HashMap;
use std::sync::{Arc, Mutex};

#[derive(Clone, Default)]
pub(super) struct VideoActivities(Arc<Mutex<Active>>);

#[derive(Default)]
struct Active {
    next: u64,
    plans: HashMap<String, Vec<(u64, &'static str)>>,
}

pub(super) struct VideoActivityLease {
    state: VideoStudioState,
    plan_id: String,
    token: u64,
    finished: bool,
}

impl VideoActivities {
    pub(super) fn current(&self, plan_id: &str) -> (&'static str, bool) {
        let active = self.0.lock().unwrap_or_else(|e| e.into_inner());
        let phase = active
            .plans
            .get(plan_id)
            .and_then(|leases| leases.last())
            .map(|(_, phase)| *phase);
        (phase.unwrap_or("ready"), phase.is_some())
    }

    pub(super) fn begin(
        state: &VideoStudioState,
        plan_id: &str,
        phase: &'static str,
    ) -> VideoActivityLease {
        let mut active = state.activities.0.lock().unwrap_or_else(|e| e.into_inner());
        active.next = active.next.wrapping_add(1);
        let token = active.next;
        active
            .plans
            .entry(plan_id.to_owned())
            .or_default()
            .push((token, phase));
        // Broadcast while the tiny activity lock owns the transition; simultaneous
        // starts and finishes cannot publish their state out of order.
        announce_activity(state, plan_id, phase, true, None, None);
        VideoActivityLease {
            state: state.clone(),
            plan_id: plan_id.to_owned(),
            token,
            finished: false,
        }
    }
}

impl VideoActivityLease {
    pub(super) fn finish(mut self, version: Option<u32>, duration: Option<u64>) {
        self.release(version, duration);
    }

    fn release(&mut self, version: Option<u32>, duration: Option<u64>) {
        if self.finished {
            return;
        }
        self.finished = true;
        let mut active = self
            .state
            .activities
            .0
            .lock()
            .unwrap_or_else(|e| e.into_inner());
        let Some(leases) = active.plans.get_mut(&self.plan_id) else {
            return;
        };
        let Some(index) = leases.iter().position(|(token, _)| *token == self.token) else {
            return;
        };
        leases.remove(index);
        let phase = leases.last().map(|(_, phase)| *phase);
        if phase.is_none() {
            active.plans.remove(&self.plan_id);
        }
        announce_activity(
            &self.state,
            &self.plan_id,
            phase.unwrap_or("ready"),
            phase.is_some(),
            version.filter(|_| phase.is_none()),
            duration.filter(|_| phase.is_none()),
        );
    }
}

impl Drop for VideoActivityLease {
    fn drop(&mut self) {
        // An aborted request still ends its own lease, not every other agent's work.
        self.release(None, None);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn overlapping_agents_and_cancel_release_only_their_own_lease() {
        let dir = tempfile::tempdir().unwrap();
        let state = super::super::tests::test_state(dir.path());
        let mut events = state.ws_hub.subscribe_for_test();
        let first = VideoActivities::begin(&state, "plan-a", "planning");
        let second = VideoActivities::begin(&state, "plan-a", "reviewing");
        let unrelated = VideoActivities::begin(&state, "plan-b", "exporting");
        first.finish(Some(24), Some(1800));
        assert_eq!(state.activities.current("plan-a"), ("reviewing", true));
        assert_eq!(state.activities.current("plan-b"), ("exporting", true));
        drop(second); // native invocation was cancelled
        assert_eq!(state.activities.current("plan-a"), ("ready", false));
        unrelated.finish(Some(2), Some(200));

        let mut found = Vec::new();
        while let Ok(event) = events.try_recv() {
            let event: serde_json::Value = serde_json::from_str(event.as_str()).unwrap();
            assert_eq!(event["type"], "video.activity.updated");
            found.push(event["payload"].clone());
        }
        assert_eq!(found.len(), 6);
        assert_eq!(found[3]["planId"], "plan-a");
        assert_eq!(found[3]["phase"], "reviewing");
        assert_eq!(found[3]["running"], true);
        assert!(found[3].get("version").is_none());
        assert_eq!(found[4]["planId"], "plan-a");
        assert_eq!(found[4]["phase"], "ready");
        assert_eq!(found[4]["running"], false);
        assert_eq!(found[5]["planId"], "plan-b");
        assert_eq!(found[5]["version"], 2);
        assert_eq!(found[5]["running"], false);
        assert!(state.activities.0.lock().unwrap().plans.is_empty());
    }
}
