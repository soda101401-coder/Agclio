use super::model::{ControlEvent, MAX_EVENT_RING_SIZE};
use crate::services::ws_hub::WsHub;
use serde::Serialize;
use serde_json::{Value, json};
use std::collections::VecDeque;

#[derive(Debug, Clone, Serialize)]
#[serde(tag = "status", rename_all = "snake_case")]
pub enum EventReplayResult {
    Current {
        epoch: String,
        seq: u64,
    },
    Replay {
        epoch: String,
        seq: u64,
        events: Vec<ControlEvent>,
    },
    ResyncRequired {
        epoch: String,
        seq: u64,
        reason: String,
    },
}

pub struct EventLog {
    epoch: String,
    seq: u64,
    ring: VecDeque<ControlEvent>,
    capacity: usize,
}

impl EventLog {
    pub fn new(epoch: String) -> Self {
        Self::with_capacity(epoch, MAX_EVENT_RING_SIZE)
    }

    pub fn with_capacity(epoch: String, capacity: usize) -> Self {
        Self {
            epoch,
            seq: 0,
            ring: VecDeque::with_capacity(capacity.min(MAX_EVENT_RING_SIZE)),
            capacity: capacity.max(1),
        }
    }

    pub fn epoch(&self) -> &str {
        &self.epoch
    }

    pub fn seq(&self) -> u64 {
        self.seq
    }

    pub fn emit(
        &mut self,
        kind: impl Into<String>,
        root_session_id: Option<String>,
        payload: Value,
        timestamp_ms: u64,
        ws_hub: Option<&WsHub>,
    ) -> ControlEvent {
        self.seq = self.seq.saturating_add(1);
        let event = ControlEvent {
            epoch: self.epoch.clone(),
            seq: self.seq,
            timestamp_ms,
            kind: kind.into(),
            root_session_id,
            payload,
        };
        if self.ring.len() >= self.capacity {
            self.ring.pop_front();
        }
        self.ring.push_back(event.clone());

        if let Some(hub) = ws_hub {
            hub.broadcast(&json!({
                "type": "team_control_event",
                "epoch": event.epoch,
                "seq": event.seq,
                "timestamp_ms": event.timestamp_ms,
                "kind": event.kind,
                "root_session_id": event.root_session_id,
                "payload": event.payload,
            }));
        }
        event
    }

    /// Paseo-style cursor freshness check:
    /// - Matching epoch & exact head seq => Current (zero fetch)
    /// - Matching epoch & cursor within retained ring => Replay ordered delta
    /// - Epoch mismatch or evicted cursor => ResyncRequired
    pub fn query_since(
        &self,
        client_epoch: Option<&str>,
        after_seq: Option<u64>,
        root_filter: Option<&str>,
    ) -> EventReplayResult {
        let Some(req_epoch) = client_epoch.map(str::trim).filter(|s| !s.is_empty()) else {
            return EventReplayResult::ResyncRequired {
                epoch: self.epoch.clone(),
                seq: self.seq,
                reason: "missing_epoch".to_owned(),
            };
        };

        if req_epoch != self.epoch {
            return EventReplayResult::ResyncRequired {
                epoch: self.epoch.clone(),
                seq: self.seq,
                reason: "epoch_changed".to_owned(),
            };
        }

        let cursor = after_seq.unwrap_or(0);
        if cursor > self.seq {
            return EventReplayResult::ResyncRequired {
                epoch: self.epoch.clone(),
                seq: self.seq,
                reason: "cursor_ahead".to_owned(),
            };
        }

        if cursor == self.seq {
            return EventReplayResult::Current {
                epoch: self.epoch.clone(),
                seq: self.seq,
            };
        }

        let oldest_available = self.ring.front().map(|e| e.seq).unwrap_or(self.seq.saturating_add(1));
        if cursor.saturating_add(1) < oldest_available {
            return EventReplayResult::ResyncRequired {
                epoch: self.epoch.clone(),
                seq: self.seq,
                reason: "cursor_expired".to_owned(),
            };
        }

        let events = self
            .ring
            .iter()
            .filter(|e| e.seq > cursor)
            .filter(|e| match root_filter {
                Some(root) => e.root_session_id.as_deref() == Some(root),
                None => true,
            })
            .cloned()
            .collect();

        EventReplayResult::Replay {
            epoch: self.epoch.clone(),
            seq: self.seq,
            events,
        }
    }
}
