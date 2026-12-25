use super::{
    connection::{Connection, REQUEST_TIMEOUT},
    native_phase, paseo_approval, request,
};
use crate::session_runtime::{
    driver::DriverError,
    store::{SessionStore, apply_delta_to_snapshot},
    types::{
        RunState, SessionDelta, SessionKey, SessionMessage, SessionSnapshot, ToolRecord, now_ms,
    },
};
use serde_json::{Value, json};
use std::{
    sync::{Arc, Mutex},
    time::Duration,
};
use tokio::sync::{Mutex as AsyncMutex, Notify};

pub(super) fn project_timeline_row(
    store: &SessionStore,
    key: &SessionKey,
    item: &Value,
    seq: Option<u64>,
) {
    if let Some(delta) = timeline_delta(item, seq) {
        store.apply_delta(key, delta);
    }
}

fn native_timeline_item(wrapper:&Value)->Value{
 let mut item=wrapper.get("item").unwrap_or(wrapper).clone();
 if let Some(turn)=wrapper["turnId"].as_str().filter(|s|!s.is_empty()){if let Some(o)=item.as_object_mut(){o.insert("turnId".into(),json!(turn));}}
 if wrapper["rejected"]==true{if let Some(o)=item.as_object_mut(){o.insert("rejected".into(),json!(true));}}
 item
}
fn timeline_delta(item: &Value, seq: Option<u64>) -> Option<SessionDelta> {
    let mut item = item.clone();
    let fields = item.as_object_mut()?;
    let preferred_id = fields
        .get("clientMessageId")
        .filter(|_| {
            fields
                .get("type")
                .is_some_and(|kind| kind == "user_message")
        })
        .or_else(|| fields.get("messageId"))
        .and_then(Value::as_str)
        .filter(|id| !id.is_empty())
        .map(str::to_owned);
    if let Some(id) = preferred_id {
        fields.insert("id".into(), json!(id));
    } else if let Some(seq) = seq {
        fields
            .entry("id")
            .or_insert_with(|| json!(format!("paseo-{seq}")));
    }
    if let Some(id) = fields.get("id").cloned() {
        fields.entry("messageId").or_insert(id);
    }
    event_delta(&item)
}
/// Projects native Paseo timeline events into `SessionStore`
/// (user/assistant messages, reasoning, tool_call, compaction, permission_request, status).
pub(crate) fn project_paseo_event(store: &SessionStore, key: &SessionKey, ev: &Value) {
    if let Some(delta) = event_delta(ev) {
        store.apply_delta(key, delta);
    }
}

fn event_delta(ev: &Value) -> Option<SessionDelta> {
    match ev["type"].as_str() {
        Some("message") | Some("assistant_message") | Some("user_message") => {
            let default_role = if ev["type"].as_str() == Some("user_message") {
                "user"
            } else {
                "assistant"
            };
            let mut meta = ev["meta"].as_object().cloned().unwrap_or_default();
            // A daemon descriptor is not an app file, nor an authorization to fetch a URL.
            if let Some(files)=ev.get("attachments").or_else(||ev["meta"].get("attachments")).and_then(Value::as_array){
                let safe:Vec<_>=files.iter().filter_map(Value::as_object).take(32).map(|file|{
                    let mut item=serde_json::Map::new();
                    for field in ["id","name","fileName","title","mimeType","mediaType","mime","type","size"]{
                        if let Some(value)=file.get(field).filter(|value|value.is_u64()||value.as_str().is_some_and(|s|s.len()<=512)){
                            item.insert(field.to_owned(),value.clone());
                        }
                    }
                    if !item.contains_key("name")&&!item.contains_key("fileName"){
                        if let Some(name)=file.get("path").and_then(Value::as_str).and_then(|s|std::path::Path::new(s).file_name()).and_then(|s|s.to_str()){
                            item.insert("name".to_owned(),json!(name));
                        }
                    }
                    Value::Object(item)
                }).collect();
                meta.insert("attachments".into(),json!(safe));
            }else{meta.remove("attachments");}
            for field in ["clientMessageId", "timestamp", "rejected"] {
                if let Some(value) = ev.get(field) {
                    meta.insert(field.into(), value.clone());
                }
            }
            Some(SessionDelta::MessageUpsert {
                message: SessionMessage {
                    id: ev["id"].as_str().unwrap_or("paseo-msg").to_owned(),
                    role: ev["role"].as_str().unwrap_or(default_role).to_owned(),
                    text: ev["text"].as_str().unwrap_or("").to_owned(),
                    thought: None,
                    tool_calls: Vec::new(),
                    turn_id: ev["turnId"].as_str().map(str::to_owned),
                    streaming: false,
                    meta: Value::Object(meta),
                    updated_at_ms: now_ms(),
                    blocks: Vec::new(),
                    content_rev: 0,
                },
            })
        }
        Some("reasoning") => Some(SessionDelta::ThoughtAppend {
            message_id: ev["messageId"].as_str().unwrap_or("paseo-live").to_owned(),
            turn_id: None,
            delta: ev["text"]
                .as_str()
                .or_else(|| ev["delta"].as_str())?
                .to_owned(),
        }),
        Some("tool_call") => Some(SessionDelta::ToolRecordUpsert {
            message_id: ev["messageId"].as_str().unwrap_or("paseo-live").to_owned(),
            turn_id: None,
            tool: ToolRecord {
                id: ev["callId"]
                    .as_str()
                    .or_else(|| ev["id"].as_str())?
                    .to_owned(),
                kind: ev["kind"].as_str().unwrap_or("mcp").to_owned(),
                name: ev["name"].as_str().unwrap_or("tool").to_owned(),
                status: ev["status"].as_str().unwrap_or("RUNNING").to_owned(),
                command: ev["command"].as_str().map(str::to_owned),
                output: ev["output"].as_str().unwrap_or("").to_owned(),
                exit_code: ev["exitCode"].as_i64().map(|v| v as i32),
                meta: ev["meta"].clone(),
            },
        }),
        Some("compaction") => Some(SessionDelta::MessageUpsert {
            message: SessionMessage {
                id: ev["id"].as_str().unwrap_or("paseo-compact").to_owned(),
                role: "summary".to_owned(),
                text: ev["summary"]
                    .as_str()
                    .unwrap_or("Context compacted")
                    .to_owned(),
                thought: None,
                tool_calls: Vec::new(),
                turn_id: None,
                streaming: false,
                meta: ev.clone(),
                updated_at_ms: now_ms(),
                blocks: Vec::new(),
                content_rev: 0,
            },
        }),
        Some("permission_request") => {
            paseo_approval(ev).map(|approval| SessionDelta::ApprovalAdded { approval })
        }
        Some("status") | Some("agent_status") => {
            let phase = native_phase(ev["status"].as_str());
            Some(SessionDelta::RunStateChanged {
                run_state: RunState {
                    phase,
                    active_turn_id: None,
                    status_text: ev["detail"].as_str().map(str::to_owned),
                    error: ev["error"].as_str().map(str::to_owned),
                },
            })
        }
        _ => None,
    }
}

#[derive(Default)]
struct TimelineState {
    observed: u64,
    invalidated: bool,
    closed: bool,
    epoch: Option<String>,
    seq: Option<u64>,
    pending: Vec<(String, u64, Value)>,
}

#[derive(Default)]
pub(super) struct TimelineSync {
    state: Mutex<TimelineState>,
    refresh: AsyncMutex<()>,
    changed: Notify,
}

impl TimelineSync {
    pub(super) fn observe(&self, store: &SessionStore, key: &SessionKey, message: &Value) -> bool {
        let payload = &message["payload"];
        if payload["agentId"] != key.conversation_id {
            return false;
        }
        let event = &payload["event"];
        let invalidation = matches!(
            message["type"].as_str(),
            Some("agent.timeline.replacement" | "agent.timeline.rewind")
        );
        if !invalidation && (message["type"] != "agent_stream" || event["type"] != "timeline") {
            return false;
        }

        let mut state = self.state.lock().unwrap();
        if state.closed {
            return true;
        }
        let epoch = payload["epoch"].as_str();
        let seq = payload["seq"].as_u64().or_else(|| event["seq"].as_u64());
        let epoch_changed = epoch
            .zip(state.epoch.as_deref())
            .is_some_and(|(a, b)| a != b);
        let gap = seq
            .zip(state.seq)
            .is_some_and(|(next, prev)| next > prev.saturating_add(1));
        if invalidation || (!state.invalidated && (epoch_changed || gap)) {
            state.observed = state.observed.wrapping_add(1);
            state.pending.clear();
            state.invalidated = true;
            self.changed.notify_one();
        }
        if invalidation {
            return true;
        }
        if state.invalidated {
            match (epoch, seq) {
                (Some(epoch), Some(seq)) if state.pending.len() < 512 => {
                    state
                        .pending
                        .push((epoch.to_owned(), seq, native_timeline_item(event)));
                }
                _ => {
                    // An unpositioned row or buffer overflow needs a newer authoritative read.
                    state.observed = state.observed.wrapping_add(1);
                    state.pending.clear();
                }
            }
            return true;
        }
        if seq.zip(state.seq).is_some_and(|(next, prev)| next <= prev) {
            return true;
        }
        state.observed = state.observed.wrapping_add(1);
        if let Some(epoch) = epoch {
            state.epoch = Some(epoch.to_owned());
        }
        if seq.is_some() {
            state.seq = seq;
        }
        project_timeline_row(store, key, &native_timeline_item(event), seq);
        true
    }

    pub(super) fn close(&self) {
        self.state.lock().unwrap().closed = true;
        self.changed.notify_one();
    }
}

pub(super) fn watch(conn: &Arc<Connection>, store: SessionStore, key: SessionKey) {
    let timeline = conn.timeline.clone();
    let conn = Arc::downgrade(conn);
    tokio::spawn(async move {
        loop {
            timeline.changed.notified().await;
            let mut retry = Duration::from_secs(2);
            loop {
                {
                    let state = timeline.state.lock().unwrap();
                    if state.closed {
                        return;
                    }
                    if !state.invalidated {
                        break;
                    }
                }
                let Some(conn) = conn.upgrade() else {
                    return;
                };
                let result = refresh(&conn, &store, &key).await;
                drop(conn);
                if result.is_err() {
                    tokio::time::sleep(retry).await;
                    retry = (retry * 2).min(Duration::from_secs(16));
                }
            }
        }
    });
}

pub(super) async fn refresh(
    conn: &Connection,
    store: &SessionStore,
    key: &SessionKey,
) -> Result<(), DriverError> {
    let _refresh = conn.timeline.refresh.lock().await;
    let observed = {
        let mut state = conn.timeline.state.lock().unwrap();
        if state.closed {
            return Err(DriverError::unavailable("Paseo connection is closed"));
        }
        // Stop applying rows to the old transcript while reading its replacement.
        // Epoch changes and gaps still force a new read.
        state.invalidated = true;
        // This read begins after all previously buffered rows.
        state.pending.clear();
        state.observed
    };
    let result = refresh_inner(conn, store, key, observed).await;
    if result.is_err() {
        conn.timeline.changed.notify_one();
    }
    result
}

async fn refresh_inner(
    conn: &Connection,
    store: &SessionStore,
    key: &SessionKey,
    observed: u64,
) -> Result<(), DriverError> {
    let mut pages = Vec::new();
    let mut cursor = Value::Null;
    let mut end = Value::Null;
    let mut epoch = Value::Null;
    for _ in 0..1024 {
        let mut fields = json!({
            "agentId": key.conversation_id,
            "direction": if cursor.is_null() { "tail" } else { "before" },
            "limit": 200,
            "projection": "projected",
        });
        if !cursor.is_null() {
            fields["cursor"] = cursor.clone();
        }
        let mut reply = conn
            .call(
                request(
                    "fetch_agent_timeline_request",
                    "fetch_agent_timeline_response",
                    fields,
                ),
                REQUEST_TIMEOUT,
            )
            .await?;
        if cursor.is_null() {
            end = reply["endCursor"].clone();
            epoch = reply["epoch"].clone();
        } else if reply["epoch"] != epoch || reply["reset"] == true {
            break;
        }
        let Value::Array(entries) = reply["entries"].take() else {
            return Err(DriverError::internal("Paseo returned no timeline entries"));
        };
        pages.push(entries);
        if reply["hasOlder"] != true {
            let mut projection = SessionSnapshot::empty(key.clone());
            for entry in pages.iter().rev().flatten() {
                let item=native_timeline_item(entry);
                append_history(&mut projection, &item, entry["seqStart"].as_u64());
            }
            let mut state = conn.timeline.state.lock().unwrap();
            if state.closed || state.observed != observed {
                break;
            }
            let mut end_seq = end["seq"].as_u64();
            for (row_epoch, seq, item) in &state.pending {
                if epoch.as_str() != Some(row_epoch.as_str()) {
                    return Err(DriverError::conflict(
                        "Paseo timeline epoch changed during recovery",
                    ));
                }
                if end_seq.is_some_and(|prev| *seq <= prev) {
                    continue;
                }
                if end_seq.is_some_and(|prev| *seq != prev.saturating_add(1)) {
                    return Err(DriverError::conflict(
                        "Paseo timeline advanced during recovery",
                    ));
                }
                end_seq = Some(*seq);
                append_history(&mut projection, item, Some(*seq));
            }
            let mut snapshot = store.snapshot_or_empty(key);
            let revision = snapshot.revision;
            snapshot.messages = projection.messages;
            if let Some(fields) = snapshot.native_ext.as_object_mut() {
                fields.remove("timelineNeedsRefresh");
                fields.remove("lastTimelineSyncEvent");
            }
            if store
                .replace_snapshot_at_revision(snapshot, Some(revision))
                .is_some()
            {
                state.epoch = epoch.as_str().map(str::to_owned);
                state.seq = end_seq;
                state.pending.clear();
                state.invalidated = false;
                return Ok(());
            }
            break;
        }
        let next = reply["startCursor"].take();
        if next.is_null() || next == cursor {
            break;
        }
        cursor = next;
    }
    Err(DriverError::conflict(
        "Paseo timeline changed during recovery",
    ))
}

fn append_history(projection: &mut SessionSnapshot, item: &Value, seq: Option<u64>) {
    if let Some(
        delta @ (SessionDelta::MessageUpsert { .. }
        | SessionDelta::ThoughtAppend { .. }
        | SessionDelta::ToolRecordUpsert { .. }),
    ) = timeline_delta(item, seq)
    {
        apply_delta_to_snapshot(projection, &delta, 0, now_ms());
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn repeated_rewinds_in_the_same_epoch_each_invalidate_the_timeline() {
        let store = SessionStore::new();
        let key = SessionKey::validated(
            "default",
            crate::session_runtime::types::ProviderId::Paseo,
            "agent",
        )
        .unwrap();
        let timeline = TimelineSync::default();
        for seq in [5, 7] {
            let msg = json!({
                "type": "agent.timeline.rewind",
                "payload": {"agentId": "agent", "epoch": "same", "seq": seq, "retireFromSeq": 3}
            });
            assert!(timeline.observe(&store, &key, &msg));
        }
        let state = timeline.state.lock().unwrap();
        assert!(state.invalidated);
        assert_eq!(state.observed, 2);
    }
}
