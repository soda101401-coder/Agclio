//! Per-(profile, provider, conversationId) state store with bounded replay and live fanout.

use super::types::{
    now_ms, RunPhase, SessionDelta, SessionEventEnvelope, SessionKey, SessionMessage,
    SessionSnapshot,
};
use serde_json::Value;
use std::{
    collections::{HashMap, VecDeque},
    sync::{Arc, RwLock},
};
use tokio::sync::broadcast;

const MAX_SESSIONS: usize = 128;
const MAX_EVENTS_PER_SESSION: usize = 256;
const BROADCAST_CAPACITY: usize = 512;

struct SessionSlot {
    snapshot: SessionSnapshot,
    events: VecDeque<Arc<SessionEventEnvelope>>,
    tx: broadcast::Sender<Arc<SessionEventEnvelope>>,
    last_touch_ms: i64,
}

impl SessionSlot {
    fn new(key: SessionKey) -> Self {
        let (tx, _) = broadcast::channel(BROADCAST_CAPACITY);
        Self {
            snapshot: SessionSnapshot::empty(key),
            events: VecDeque::new(),
            tx,
            last_touch_ms: now_ms(),
        }
    }

    fn earliest_buffered_revision(&self) -> Option<u64> {
        self.events.front().map(|e| e.revision)
    }

    fn replay_since(&self, since_revision: u64) -> ReplayResult {
        let current = self.snapshot.revision;
        if since_revision == current {
            return ReplayResult::Events(Vec::new());
        }
        if since_revision > current {
            return ReplayResult::FullSnapshot(self.snapshot.clone());
        }
        if let Some(earliest) = self.earliest_buffered_revision() {
            if since_revision + 1 >= earliest {
                let events = self
                    .events
                    .iter()
                    .filter(|ev| ev.revision > since_revision)
                    .cloned()
                    .collect();
                return ReplayResult::Events(events);
            }
        }
        ReplayResult::FullSnapshot(self.snapshot.clone())
    }

    fn push_event(&mut self, event: Arc<SessionEventEnvelope>) {
        self.events.push_back(event.clone());
        while self.events.len() > MAX_EVENTS_PER_SESSION {
            self.events.pop_front();
        }
        let _ = self.tx.send(event);
    }
}

pub enum ReplayResult {
    Events(Vec<Arc<SessionEventEnvelope>>),
    FullSnapshot(SessionSnapshot),
}

#[derive(Clone, Default)]
pub struct SessionStore {
    inner: Arc<RwLock<HashMap<SessionKey, SessionSlot>>>,
}

impl SessionStore {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn snapshot(&self, key: &SessionKey) -> Option<SessionSnapshot> {
        let guard = self.inner.read().unwrap_or_else(|e| e.into_inner());
        guard.get(key).map(|slot| slot.snapshot.clone())
    }

    pub fn snapshot_or_empty(&self, key: &SessionKey) -> SessionSnapshot {
        self.snapshot(key)
            .unwrap_or_else(|| SessionSnapshot::empty(key.clone()))
    }

    /// Atomically subscribes to a session key and returns either incremental events
    /// since `since_revision` or a full snapshot when replay is not possible.
    pub fn subscribe(
        &self,
        key: &SessionKey,
        since_revision: Option<u64>,
    ) -> (
        broadcast::Receiver<Arc<SessionEventEnvelope>>,
        ReplayResult,
    ) {
        let mut guard = self.inner.write().unwrap_or_else(|e| e.into_inner());
        evict_if_needed(&mut guard, key);
        let slot = guard
            .entry(key.clone())
            .or_insert_with(|| SessionSlot::new(key.clone()));
        slot.last_touch_ms = now_ms();
        let rx = slot.tx.subscribe();
        let initial = match since_revision {
            Some(rev) if rev > 0 => slot.replay_since(rev),
            _ => ReplayResult::FullSnapshot(slot.snapshot.clone()),
        };
        (rx, initial)
    }

    /// Replaces the full snapshot for `key` while monotonically advancing revision.
    pub fn replace_snapshot(&self, mut snapshot: SessionSnapshot) -> SessionSnapshot {
        let key = snapshot.key.clone();
        let mut guard = self.inner.write().unwrap_or_else(|e| e.into_inner());
        evict_if_needed(&mut guard, &key);
        let slot = guard
            .entry(key.clone())
            .or_insert_with(|| SessionSlot::new(key.clone()));
        let next_rev = slot.snapshot.revision.max(snapshot.revision).saturating_add(1);
        let ts = now_ms();
        snapshot.revision = next_rev;
        snapshot.updated_at_ms = ts;
        slot.snapshot = snapshot.clone();
        slot.last_touch_ms = ts;
        let event = Arc::new(SessionEventEnvelope {
            key,
            revision: next_rev,
            ts_ms: ts,
            delta: SessionDelta::SnapshotReplaced {
                snapshot: Box::new(snapshot.clone()),
            },
        });
        slot.push_event(event);
        snapshot
    }

    /// Applies an incremental delta to `key`, updates the authoritative snapshot,
    /// and fans out the versioned envelope to active subscribers.
    pub fn apply_delta(&self, key: &SessionKey, delta: SessionDelta) -> Arc<SessionEventEnvelope> {
        let mut guard = self.inner.write().unwrap_or_else(|e| e.into_inner());
        evict_if_needed(&mut guard, key);
        let slot = guard
            .entry(key.clone())
            .or_insert_with(|| SessionSlot::new(key.clone()));
        let ts = now_ms();
        let next_rev = slot.snapshot.revision.saturating_add(1);
        apply_delta_to_snapshot(&mut slot.snapshot, &delta, next_rev, ts);
        slot.last_touch_ms = ts;
        let event = Arc::new(SessionEventEnvelope {
            key: key.clone(),
            revision: next_rev,
            ts_ms: ts,
            delta,
        });
        slot.push_event(event.clone());
        event
    }

    pub fn list_keys_for(&self, profile: &str, provider: Option<super::types::ProviderId>) -> Vec<SessionKey> {
        let guard = self.inner.read().unwrap_or_else(|e| e.into_inner());
        guard
            .keys()
            .filter(|k| k.profile == profile && provider.is_none_or(|p| k.provider == p))
            .cloned()
            .collect()
    }
}

fn evict_if_needed(map: &mut HashMap<SessionKey, SessionSlot>, incoming: &SessionKey) {
    if map.contains_key(incoming) || map.len() < MAX_SESSIONS {
        return;
    }
    let victim = map
        .iter()
        .filter(|(k, slot)| *k != incoming && slot.tx.receiver_count() == 0)
        .min_by_key(|(_, slot)| slot.last_touch_ms)
        .map(|(k, _)| k.clone());
    if let Some(victim) = victim {
        map.remove(&victim);
    }
}

fn apply_delta_to_snapshot(
    snapshot: &mut SessionSnapshot,
    delta: &SessionDelta,
    revision: u64,
    ts_ms: i64,
) {
    snapshot.revision = revision;
    snapshot.updated_at_ms = ts_ms;
    match delta {
        SessionDelta::MessageUpsert { message } => {
            if let Some(existing) = snapshot.messages.iter_mut().find(|m| m.id == message.id) {
                *existing = message.clone();
            } else {
                snapshot.messages.push(message.clone());
            }
        }
        SessionDelta::MessageAppend {
            message_id,
            role,
            turn_id,
            delta: chunk,
        } => {
            if let Some(existing) = snapshot.messages.iter_mut().find(|m| m.id == *message_id) {
                existing.text.push_str(chunk);
                existing.streaming = true;
                existing.updated_at_ms = ts_ms;
            } else {
                snapshot.messages.push(SessionMessage {
                    id: message_id.clone(),
                    role: role.clone(),
                    text: chunk.clone(),
                    thought: None,
                    tool_calls: Vec::new(),
                    turn_id: turn_id.clone(),
                    streaming: true,
                    meta: Value::Null,
                    updated_at_ms: ts_ms,
                });
            }
        }
        SessionDelta::MessageFinish {
            message_id,
            final_text,
        } => {
            if let Some(existing) = snapshot.messages.iter_mut().find(|m| m.id == *message_id) {
                if let Some(text) = final_text {
                    existing.text = text.clone();
                }
                existing.streaming = false;
                existing.updated_at_ms = ts_ms;
            }
        }
        SessionDelta::ThoughtAppend {
            message_id,
            turn_id,
            delta: chunk,
        } => {
            if let Some(existing) = snapshot.messages.iter_mut().find(|m| m.id == *message_id) {
                existing.thought.get_or_insert_with(String::new).push_str(chunk);
                existing.streaming = true;
                existing.updated_at_ms = ts_ms;
            } else {
                snapshot.messages.push(SessionMessage {
                    id: message_id.clone(),
                    role: "assistant".to_owned(),
                    text: String::new(),
                    thought: Some(chunk.clone()),
                    tool_calls: Vec::new(),
                    turn_id: turn_id.clone(),
                    streaming: true,
                    meta: Value::Null,
                    updated_at_ms: ts_ms,
                });
            }
        }
        SessionDelta::ToolRecordUpsert {
            message_id,
            turn_id,
            tool,
        } => {
            let msg = if let Some(existing) = snapshot.messages.iter_mut().find(|m| m.id == *message_id) {
                existing
            } else {
                snapshot.messages.push(SessionMessage {
                    id: message_id.clone(),
                    role: "assistant".to_owned(),
                    text: String::new(),
                    thought: None,
                    tool_calls: Vec::new(),
                    turn_id: turn_id.clone(),
                    streaming: true,
                    meta: Value::Null,
                    updated_at_ms: ts_ms,
                });
                snapshot.messages.last_mut().unwrap()
            };
            if let Some(existing) = msg.tool_calls.iter_mut().find(|t| t.id == tool.id) {
                let prev_output = std::mem::take(&mut existing.output);
                *existing = tool.clone();
                if existing.output.is_empty() && !prev_output.is_empty() {
                    existing.output = prev_output;
                }
            } else {
                msg.tool_calls.push(tool.clone());
            }
            msg.updated_at_ms = ts_ms;
        }
        SessionDelta::ToolOutputAppend {
            message_id,
            tool_id,
            delta: chunk,
        } => {
            if let Some(msg) = snapshot.messages.iter_mut().find(|m| m.id == *message_id) {
                if let Some(tool) = msg.tool_calls.iter_mut().find(|t| t.id == *tool_id) {
                    tool.output.push_str(chunk);
                    msg.updated_at_ms = ts_ms;
                }
            }
        }
        SessionDelta::RunStateChanged { run_state } => {
            snapshot.run_state = run_state.clone();
        }
        SessionDelta::ApprovalAdded { approval } => {
            if let Some(existing) = snapshot
                .pending_approvals
                .iter_mut()
                .find(|a| a.request_id == approval.request_id)
            {
                *existing = approval.clone();
            } else {
                snapshot.pending_approvals.push(approval.clone());
            }
            snapshot.run_state.phase = RunPhase::WaitingApproval;
        }
        SessionDelta::ApprovalResolved { request_id } => {
            snapshot
                .pending_approvals
                .retain(|a| a.request_id != *request_id);
            if snapshot.pending_approvals.is_empty()
                && snapshot.run_state.phase == RunPhase::WaitingApproval
            {
                snapshot.run_state.phase = if snapshot.run_state.active_turn_id.is_some() {
                    RunPhase::Running
                } else {
                    RunPhase::Idle
                };
            }
        }
        SessionDelta::ContextUpdated { context_state } => {
            snapshot.context_state = context_state.clone();
        }
        SessionDelta::UsageUpdated { usage } => {
            snapshot.usage = usage.clone();
        }
        SessionDelta::ConfigUpdated { config_options } => {
            snapshot.config_options = config_options.clone();
        }
        SessionDelta::NativeExtPatched { patch } => {
            merge_json(&mut snapshot.native_ext, patch);
        }
        SessionDelta::SnapshotReplaced { snapshot: next } => {
            let key = snapshot.key.clone();
            *snapshot = (**next).clone();
            snapshot.key = key;
            snapshot.revision = revision;
            snapshot.updated_at_ms = ts_ms;
        }
    }
}

fn merge_json(target: &mut Value, patch: &Value) {
    match (target, patch) {
        (Value::Object(t), Value::Object(p)) => {
            for (k, v) in p {
                if v.is_null() {
                    t.remove(k);
                } else {
                    merge_json(t.entry(k.clone()).or_insert(Value::Null), v);
                }
            }
        }
        (target, patch) => *target = patch.clone(),
    }
}
