//! Group dispatch lifecycle, stored with the Dot history transaction. A claim is not native delivery.

use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::collections::BTreeMap;
use std::io;

#[derive(Default, Serialize, Deserialize)]
pub(super) struct GroupQueue {
    waves: Vec<Wave>,
    #[serde(default)]
    revision: u64,
}

#[derive(Serialize, Deserialize)]
struct Wave {
    message_id: String,
    state: WaveState,
    #[serde(default)]
    worker: String,
    #[serde(default)]
    claim_id: String,
    #[serde(default)]
    attempts: BTreeMap<String, Attempt>,
}

#[derive(Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
enum WaveState { Queued, Claimed, Completed, Failed, Cancelled, Unknown }

#[derive(Serialize, Deserialize)]
struct Attempt {
    member_id: String,
    state: AttemptState,
    #[serde(default)]
    session_id: String,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub(super) enum AttemptState { Reserved, Accepted, Completed, Failed, Cancelled, Unknown }

#[derive(Debug, Deserialize)]
#[serde(tag = "operation", rename_all = "snake_case")]
pub(super) enum Command {
    Claim { worker: String, claim_id: String },
    Reserve { worker: String, claim_id: String, attempt_id: String, member_id: String },
    Observe { worker: String, claim_id: String, attempt_id: String, session_id: String },
    Settle { worker: String, claim_id: String, attempt_id: String, state: AttemptState, #[serde(default)] session_id: String },
    Finish { worker: String, claim_id: String, successful: bool, #[serde(default)] abandoned: bool },
}

impl GroupQueue {
    pub(super) fn revision(&self) -> u64 { self.revision }

    pub(super) fn terminal_ids(&self) -> Vec<&str> {
        self.waves.iter().filter(|w| !matches!(w.state, WaveState::Queued | WaveState::Claimed))
            .map(|w| w.message_id.as_str()).collect()
    }

    pub(super) fn pending(&self) -> bool {
        self.waves.iter().any(|w| w.state == WaveState::Queued)
    }

    pub(super) fn enqueue(&mut self, message_id: String) {
        if self.waves.iter().any(|w| w.message_id == message_id) { return; }
        self.revision = self.revision.saturating_add(1);
        self.waves.push(Wave { message_id, state: WaveState::Queued, worker: String::new(),
            claim_id: String::new(), attempts: BTreeMap::new() });
    }

    pub(super) fn cancel(&mut self) {
        let mut changed = false;
        for wave in &mut self.waves {
            match wave.state {
                WaveState::Queued => { wave.state = WaveState::Cancelled; changed = true; },
                WaveState::Claimed => {
                    changed = true;
                    wave.state = if wave.attempts.is_empty() { WaveState::Cancelled } else { WaveState::Unknown };
                    wave.unknown_unsettled();
                }
                _ => {}
            }
        }
        if changed { self.revision = self.revision.saturating_add(1); }
    }

    fn claim_mut(&mut self, worker: &str, claim: &str) -> Option<&mut Wave> {
        self.waves.iter_mut().find(|w| w.state == WaveState::Claimed && w.worker == worker && w.claim_id == claim)
    }

    pub(super) fn apply(&mut self, command: Command) -> io::Result<Value> {
        let mut changed = false;
        let result = match command {
            Command::Claim { worker, claim_id } => {
                // The worker is a process lifetime identity. Never recover a dispatch from a
                // predecessor once it reserved an attempt: the native send may have occurred.
                for wave in &mut self.waves {
                    if wave.state == WaveState::Claimed && (wave.worker != worker || wave.claim_id != claim_id) {
                        wave.state = if wave.attempts.is_empty() { WaveState::Queued } else { WaveState::Unknown };
                        wave.unknown_unsettled();
                        changed = true;
                    }
                }
                if let Some(active) = self.waves.iter().find(|w| w.state == WaveState::Claimed) {
                    if active.worker == worker && active.claim_id == claim_id {
                        json!({ "messageId": active.message_id, "claimId": active.claim_id })
                    } else { json!({}) }
                } else if let Some(wave) = self.waves.iter_mut().find(|w| w.state == WaveState::Queued) {
                    wave.state = WaveState::Claimed;
                    wave.worker = worker;
                    wave.claim_id = claim_id;
                    changed = true;
                    json!({ "messageId": wave.message_id, "claimId": wave.claim_id })
                } else { json!({}) }
            }
            Command::Reserve { worker, claim_id, attempt_id, member_id } => {
                let mut reserved = false;
                if let Some(wave) = self.claim_mut(&worker, &claim_id) {
                    // An ambiguous reservation response is never authorization to deliver twice.
                    if !wave.attempts.contains_key(&attempt_id) {
                        wave.attempts.insert(attempt_id, Attempt { member_id, state: AttemptState::Reserved, session_id: String::new() });
                        reserved = true;
                        changed = true;
                    }
                }
                json!({"reserved": reserved})
            }
            Command::Observe { worker, claim_id, attempt_id, session_id } => {
                if let Some(attempt) = self.claim_mut(&worker, &claim_id).and_then(|w| w.attempts.get_mut(&attempt_id)) {
                    if matches!(attempt.state, AttemptState::Reserved | AttemptState::Accepted) {
                        attempt.state = AttemptState::Accepted;
                        attempt.session_id = session_id;
                        changed = true;
                    }
                }
                json!({})
            }
            Command::Settle { worker, claim_id, attempt_id, state, session_id } => {
                if let Some(attempt) = self.waves.iter_mut().find(|w| w.worker == worker && w.claim_id == claim_id)
                    .and_then(|w| w.attempts.get_mut(&attempt_id)) {
                    if matches!(attempt.state, AttemptState::Reserved | AttemptState::Accepted | AttemptState::Unknown) &&
                        !matches!(state, AttemptState::Reserved | AttemptState::Accepted) {
                        attempt.state = state;
                        if !session_id.is_empty() { attempt.session_id = session_id; }
                        changed = true;
                    }
                }
                json!({})
            }
            Command::Finish { worker, claim_id, successful, abandoned } => {
                let mut finished = false;
                if let Some(wave) = self.claim_mut(&worker, &claim_id) {
                    wave.unknown_unsettled();
                    wave.state = if abandoned && wave.attempts.is_empty() {
                        WaveState::Queued
                    } else if abandoned || wave.attempts.values().any(|a| a.state == AttemptState::Unknown) {
                        WaveState::Unknown
                    } else if !successful || wave.attempts.values().any(|a| a.state == AttemptState::Failed) {
                        WaveState::Failed
                    } else if wave.attempts.values().any(|a| a.state == AttemptState::Cancelled) {
                        WaveState::Cancelled
                    } else { WaveState::Completed };
                    finished = wave.state != WaveState::Queued;
                    changed = true;
                }
                json!({"finished": finished})
            }
        };
        let mut result = result;
        if changed { self.revision = self.revision.saturating_add(1); }
        result["queueRevision"] = json!(self.revision);
        result["pending"] = json!(self.pending());
        result["changed"] = json!(changed);
        result["unknown"] = json!(self.waves.iter().filter(|w| w.state == WaveState::Unknown).map(|w| &w.message_id).collect::<Vec<_>>());
        result["terminalPayloads"] = json!(self.terminal_ids());
        Ok(result)
    }
}

impl Wave {
    fn unknown_unsettled(&mut self) {
        for attempt in self.attempts.values_mut() {
            if matches!(attempt.state, AttemptState::Reserved | AttemptState::Accepted) {
                attempt.state = AttemptState::Unknown;
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn command(queue: &mut GroupQueue, value: Value) -> Value {
        queue.apply(serde_json::from_value(value).unwrap()).unwrap()
    }
    fn claim(queue: &mut GroupQueue, worker: &str, id: &str) -> Value {
        command(queue, json!({"operation":"claim","worker":worker,"claim_id":id}))
    }
    fn reserve(queue: &mut GroupQueue, worker: &str, id: &str, attempt: &str, member: &str) -> Value {
        command(queue, json!({"operation":"reserve","worker":worker,"claim_id":id,"attempt_id":attempt,"member_id":member}))
    }

    #[test]
    fn only_unattempted_native_delivery_recovers_after_process_restart() {
        let mut q = GroupQueue::default();
        q.enqueue("original".into());
        q.enqueue("next".into());
        assert_eq!(claim(&mut q, "before", "claim")["messageId"], "original");
        let raw = serde_json::to_vec(&q).unwrap();
        let mut q: GroupQueue = serde_json::from_slice(&raw).unwrap();
        assert_eq!(claim(&mut q, "after", "claim2")["messageId"], "original");
        assert_eq!(reserve(&mut q, "after", "claim2", "a", "m")["reserved"], true);
        assert_eq!(reserve(&mut q, "after", "claim2", "a", "m")["reserved"], false);
        let raw = serde_json::to_vec(&q).unwrap();
        let mut q: GroupQueue = serde_json::from_slice(&raw).unwrap();
        assert_eq!(claim(&mut q, "after2", "claim3")["messageId"], "next");
        assert!(q.waves[0].state == WaveState::Unknown);
        assert!(q.waves[0].attempts["a"].state == AttemptState::Unknown);
        q.enqueue("original".into());
        assert_eq!(q.waves.len(), 2);
    }

    #[test]
    fn concurrent_members_have_distinct_native_attempt_receipts_and_cancel_clears_pending() {
        let mut q = GroupQueue::default();
        q.enqueue("first".into()); q.enqueue("queued".into());
        claim(&mut q, "worker", "claim");
        assert_eq!(reserve(&mut q, "worker", "claim", "a", "m1")["reserved"], true);
        assert_eq!(reserve(&mut q, "worker", "claim", "b", "m2")["reserved"], true);
        command(&mut q,json!({"operation":"settle","worker":"worker","claim_id":"claim","attempt_id":"a","state":"completed"}));
        q.cancel();
        assert!(!q.pending());
        assert!(q.waves[0].attempts["a"].state == AttemptState::Completed);
        assert!(q.waves[0].attempts["b"].state == AttemptState::Unknown);
        assert!(q.waves[1].state == WaveState::Cancelled);
    }
}
