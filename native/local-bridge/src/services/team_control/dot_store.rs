//! Durable Dot Solo & Group Chat conversation storage owned by Rust TeamControl.
//!
//! Stores host-global thread index and message rows in the app SQLite DB,
//! protected by the shared `ControlStore` mutation lock and transactions, 500-message tail
//! retention, and crash-recovery reconciliation (`STREAMING`/`QUEUED` -> `ABORTED`).

use super::{TeamControlPlane, err_json, ok_json};
#[path = "dot_history_visibility.rs"]
mod history_visibility;
pub(crate) use history_visibility::history_hidden_native_ids;
use super::dot_group_queue::{Command, GroupQueue, GroupDispatchRef, GroupNativeBinding, NativeDispatchEvidence};
use crate::session_runtime::{driver::DriverError, types::{ProviderId, SessionKey}};
use axum::{Json, extract::State, http::StatusCode, response::Response};
use serde::Deserialize;
use std::collections::BTreeMap;
use serde_json::{Value, json};
use std::fs;
use std::io;
use std::path::{Path, PathBuf};


const DOT_REL_DIR: &str = ".antigem_bridge/team-control/dot";
const THREADS_DIR_NAME: &str = "threads";
const INDEX_FILENAME: &str = "threads_index.json";
const MAX_PERSISTED_MESSAGES: usize = 500;
#[path = "dot_store_sqlite.rs"]
mod sqlite;
use sqlite::{read_document,save_document,document_exists,delete_document};
pub(crate) use sqlite::persisted_room_values;

#[derive(Debug, Deserialize)]
#[serde(tag = "action", rename_all = "snake_case")]
pub(super) enum DotStoreAction {
    LoadIndex,
    DeleteRoom { thread_id: String },
    SaveIndex {
        index: Value,
    },
    LoadMessages {
        thread_id: String,
    },
    SaveMessages {
        thread_id: String,
        messages: Vec<Value>,
    },
    ClearMessages {
        thread_id: String,
    },
    GroupDispatch {
        thread_id: String,
        #[serde(flatten)]
        command: Command,
    },
    SyncHistory {
        thread_id: Option<String>,
        writer: String,
        changes: Vec<JournalChange>,
    },
}

/// Scope-local append log. Value, dispatch queue, and accepted watermark commit together.
#[derive(Debug, Deserialize)]
pub(super) struct JournalChange {
    seq: u64,
    #[serde(flatten)]
    operation: HistoryOperation,
}

#[derive(Debug, Deserialize)]
#[serde(tag = "kind", rename_all = "snake_case")]
enum HistoryOperation {
    Import { value: Value },
    Index { value: Value, previous: Value },
    Upsert { item: Value },
    SetReactions { id: String, reactions: Vec<Value> },
    Remove { id: String },
    Clear,
    EnqueueGroup { item: Value, visible: bool },
    CancelGroup,
}

#[derive(serde::Serialize, serde::Deserialize)]
struct HistoryDocument {
    value: Value,
    #[serde(default)]
    accepted: BTreeMap<String, u64>,
    #[serde(default)]
    group_queue: GroupQueue,
}

fn read_legacy_document(path: &Path, default: Value) -> io::Result<HistoryDocument> {
    let raw = match fs::read(path) {
        Ok(raw) => raw,
        Err(err) if err.kind() == io::ErrorKind::NotFound => return Ok(HistoryDocument { value: default, accepted: BTreeMap::new(), group_queue: GroupQueue::default() }),
        Err(err) => return Err(err),
    };
    let parsed: Value = serde_json::from_slice(&raw).map_err(io::Error::other)?;
    if parsed.get("value").is_some() && parsed.get("accepted").is_some() {
        serde_json::from_value(parsed).map_err(io::Error::other)
    } else {
        Ok(HistoryDocument { value: parsed, accepted: BTreeMap::new(), group_queue: GroupQueue::default() })
    }
}

fn replace_document(path: &Path, value: Value) -> io::Result<()> {
    let mut document = read_document(path, Value::Null)?;
    document.value = value;
    save_document(path, &document)
}

fn combine_ids(old: &Value, incoming: &Value) -> Value {
    let mut rows = old.as_array().cloned().unwrap_or_default();
    for item in incoming.as_array().into_iter().flatten() {
        if !rows.contains(item) { rows.push(item.clone()); }
    }
    Value::Array(rows)
}

fn is_deleted(index: &Value, id: &str) -> bool {
    index["deletedRoomIds"].as_array().is_some_and(|ids| ids.iter().any(|v| v.as_str() == Some(id)))
}

fn delete_room_index(index: &mut Value, id: &str) -> io::Result<()> {
    if matches!(id, "dot-stream-solo" | "dot-stream-group" | "dot-room-video" | "dot-room-novel") {
        return Err(io::Error::other("Built-in Dot room cannot be deleted"));
    }
    if is_deleted(index, id) { return Ok(()); }
    let rows = index["threads"].as_array_mut().ok_or_else(|| io::Error::other("Dot room not found"))?;
    let at = rows.iter().position(|v| v["id"] == id && v["mode"] == "GROUP_CHAT")
        .ok_or_else(|| io::Error::other("Custom Dot group not found"))?;
    let removed = rows.remove(at);
    index["hiddenBackendConversationIds"] = combine_ids(&index["hiddenBackendConversationIds"], &removed["boundBackendConversationIds"]);
    index["deletedRoomIds"] = combine_ids(&index["deletedRoomIds"], &json!([id]));
    index["pendingRoomCleanupIds"] = combine_ids(&index["pendingRoomCleanupIds"], &json!([id]));
    if index["activeThreadId"] == id { index["activeThreadId"] = json!("dot-stream-solo"); }
    Ok(())
}

pub(super) fn room_deleted(home: &Path, id: &str) -> io::Result<bool> {
    Ok(is_deleted(&read_document(&index_path(home), Value::Null)?.value, id))
}

/// Only fields changed by this UI intent are written; bindings are add-only and never lost.
fn merge_index(authority: &mut Value, incoming: &Value, previous: Option<&Value>) {
    if !authority.is_object() {
        *authority = incoming.clone();
        return;
    }
    if previous.is_some_and(|old| old.get("activeThreadId") != incoming.get("activeThreadId")) {
        if let Some(active) = incoming.get("activeThreadId") { authority["activeThreadId"] = active.clone(); }
    }
    authority["hiddenBackendConversationIds"] = combine_ids(&authority["hiddenBackendConversationIds"], &incoming["hiddenBackendConversationIds"]);
    let mut rows = authority["threads"].as_array().cloned().unwrap_or_default();
    for item in incoming["threads"].as_array().into_iter().flatten() {
        let Some(id) = item["id"].as_str() else { continue; };
        if is_deleted(authority, id) { continue; }
        let Some(current) = rows.iter_mut().find(|row| row["id"].as_str() == Some(id)) else {
            rows.push(item.clone()); continue;
        };
        let old = previous.and_then(|base| base["threads"].as_array()).and_then(|rows| rows.iter().find(|row| row["id"].as_str() == Some(id)));
        let (Some(new_fields), Some(current_fields)) = (item.as_object(), current.as_object_mut()) else { continue; };
        for (key, value) in new_fields {
            if key == "boundBackendConversationIds" || key == "boundTeamRootIds" {
                let merged = combine_ids(current_fields.get(key).unwrap_or(&Value::Null), value);
                current_fields.insert(key.clone(), merged);
            } else if previous.is_some() && old.and_then(|row| row.get(key)) != Some(value) {
                current_fields.insert(key.clone(), value.clone());
            } else if !current_fields.contains_key(key) {
                current_fields.insert(key.clone(), value.clone());
            }
        }
    }
    if authority["activeThreadId"].as_str().is_some_and(|id| is_deleted(authority, id)) {
        authority["activeThreadId"] = json!("dot-stream-solo");
    }
    authority["threads"] = Value::Array(rows);
}

fn apply_history_change(value: &mut Value, operation: HistoryOperation, index: bool) -> io::Result<()> {
    match (index, operation) {
        (true, HistoryOperation::Import { value: incoming }) if incoming.is_object() => merge_index(value, &incoming, None),
        (true, HistoryOperation::Index { value: incoming, previous }) if incoming.is_object() => merge_index(value, &incoming, Some(&previous)),
        (false, operation) => {
            let rows = value.as_array_mut().ok_or_else(|| io::Error::other("Invalid Dot message array"))?;
            match operation {
                HistoryOperation::Import { value: incoming } => {
                    for item in incoming.as_array().ok_or_else(|| io::Error::other("Invalid Dot import"))? {
                        let Some(id) = item["id"].as_str() else { continue; };
                        if !rows.iter().any(|row| row["id"].as_str() == Some(id)) { rows.push(item.clone()); }
                    }
                    // Legacy offline rows may precede the canonical tail.
                    rows.sort_by_key(|row| row["ts"].as_i64().unwrap_or(0));
                }
                HistoryOperation::Upsert { mut item } => {
                    let id = item["id"].as_str().ok_or_else(|| io::Error::other("Dot item missing id"))?;
                    if let Some(row) = rows.iter_mut().find(|row| row["id"].as_str() == Some(id)) {
                        if let Some(reactions) = row.get("reactions") { item["reactions"] = reactions.clone(); }
                        *row = item;
                    } else { rows.push(item); }
                }
                HistoryOperation::SetReactions { id, reactions } => {
                    // A removed/evicted message is never recreated by a late reaction.
                    if let Some(row) = rows.iter_mut().find(|row| row["id"].as_str() == Some(id.as_str())) {
                        let valid = row["type"] == "user" || (row["type"] == "dot" && row["failed"] != true &&
                            row["groupStatus"].as_str().unwrap_or("COMPLETED") == "COMPLETED");
                        if valid { row["reactions"] = Value::Array(reactions); }
                    }
                }
                HistoryOperation::Remove { id } => rows.retain(|row| row["id"].as_str() != Some(id.as_str())),
                HistoryOperation::Clear => rows.clear(),
                HistoryOperation::EnqueueGroup { .. } | HistoryOperation::CancelGroup => return Err(io::Error::other("Group dispatch requires document transaction")),
                HistoryOperation::Index { .. } => return Err(io::Error::other("Index operation on Dot thread")),
            }
            if rows.len() > MAX_PERSISTED_MESSAGES { rows.drain(..rows.len()-MAX_PERSISTED_MESSAGES); }
        }
        _ => return Err(io::Error::other("Invalid Dot index operation")),
    }
    Ok(())
}

fn sync_document(path: &Path, index: bool, writer: String, mut changes: Vec<JournalChange>) -> io::Result<Value> {
    let mut document = read_document(path, if index { Value::Null } else { json!([]) })?;
    let mut accepted = *document.accepted.get(&writer).unwrap_or(&0);
    let prior = accepted;
    changes.sort_by_key(|change| change.seq);
    for change in changes {
        if change.seq <= accepted { continue; }
        match change.operation {
            HistoryOperation::EnqueueGroup { item, visible } if !index => {
                let id = item["id"].as_str().ok_or_else(|| io::Error::other("Group wave missing message id"))?.to_owned();
                if visible { apply_history_change(&mut document.value, HistoryOperation::Upsert { item }, false)?; }
                document.group_queue.enqueue(id);
            }
            HistoryOperation::CancelGroup if !index => document.group_queue.cancel(),
            HistoryOperation::Clear if !index => {
                apply_history_change(&mut document.value, HistoryOperation::Clear, false)?;
                document.group_queue.cancel();
                document.group_queue.clear_receipts();
            }
            operation => apply_history_change(&mut document.value, operation, index)?,
        }
        accepted = change.seq;
    }
    if accepted != prior {
        document.accepted.insert(writer, accepted);
        save_document(path, &document)?;
    }
    Ok(json!({ "value": document.value, "accepted": accepted, "groupPending": document.group_queue.pending(), "queueRevision": document.group_queue.revision(), "terminalPayloads": document.group_queue.terminal_ids(), "groupPresence": document.group_queue.presence_json() }))
}

fn validate_thread_id(raw: &str) -> Result<&str, (StatusCode, String)> {
    let trimmed = raw.trim();
    if trimmed.is_empty()
        || trimmed.len() > 96
        || !trimmed
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
    {
        return Err((
            StatusCode::BAD_REQUEST,
            "Invalid Dot thread_id: expected 1..=96 ASCII letters, digits, '-' or '_'".to_owned(),
        ));
    }
    Ok(trimmed)
}

fn dot_root(home_dir: &Path) -> PathBuf {
    home_dir.join(DOT_REL_DIR)
}

fn index_path(home_dir: &Path) -> PathBuf {
    dot_root(home_dir).join(INDEX_FILENAME)
}

fn thread_path(home_dir: &Path, thread_id: &str) -> PathBuf {
    dot_root(home_dir)
        .join(THREADS_DIR_NAME)
        .join(format!("{thread_id}.json"))
}

/// Reconciles interrupted streaming/queued Dot bubbles left behind by an app or bridge crash.
fn reconcile_interrupted_messages(messages: &mut Vec<Value>) -> usize {
    if messages.len() > MAX_PERSISTED_MESSAGES {
        let drop_count = messages.len() - MAX_PERSISTED_MESSAGES;
        messages.drain(0..drop_count);
    }
    let mut recovered = 0usize;
    for item in messages.iter_mut() {
        let Some(obj) = item.as_object_mut() else {
            continue;
        };
        if obj.get("type").and_then(Value::as_str) != Some("dot") {
            continue;
        }
        let status = obj
            .get("groupStatus")
            .and_then(Value::as_str)
            .unwrap_or("");
        if status == "STREAMING" || status == "QUEUED" {
            obj.insert("groupStatus".to_owned(), Value::String("ABORTED".to_owned()));
            recovered += 1;
        }
    }
    recovered
}


fn mutate_native_group(
    plane:&TeamControlPlane, reference:&GroupDispatchRef, update:impl FnOnce(&mut GroupQueue)->bool,
)->Result<bool,DriverError> {
    let tid=validate_thread_id(&reference.room_id).map_err(|(_,message)|DriverError::bad_request(message))?;
    plane.store.with_home_lock(|home|{
        if room_deleted(home, tid)? { return Ok(false); }
        let path=thread_path(home,tid);
        let mut document=read_document(&path,json!([]))?;
        let changed=update(&mut document.group_queue);
        if changed {save_document(&path,&document)?;}
        Ok(changed)
    }).map_err(|_|DriverError::internal("Group native dispatch journal is unconfirmed"))
}

pub(super) async fn bind_native_group(
    plane:&TeamControlPlane, reference:&GroupDispatchRef, binding:GroupNativeBinding,
)->Result<(),DriverError>{
    let plane=plane.clone();let reference=reference.clone();
    let changed=tokio::task::spawn_blocking(move||mutate_native_group(&plane,&reference,|queue|queue.bind_native(&reference,binding)))
        .await.map_err(|_|DriverError::internal("Group dispatch journal unavailable"))??;
    if changed {Ok(())}else{Err(DriverError::conflict("Group member dispatch was already bound or its claim changed"))}
}

pub(super) async fn record_native_group(
    plane:&TeamControlPlane,reference:&GroupDispatchRef,binding:&GroupNativeBinding,evidence:NativeDispatchEvidence,
)->Result<(),DriverError>{
    let plane=plane.clone();let reference=reference.clone();let binding=binding.clone();
    let changed=tokio::task::spawn_blocking(move||mutate_native_group(&plane,&reference,|queue|queue.record_native(&reference,&binding,evidence)))
        .await.map_err(|_|DriverError::internal("Group dispatch receipt journal unavailable"))??;
    if changed {Ok(())}else{Err(DriverError::conflict("Group member native dispatch receipt is unconfirmed"))}
}

/// Retry only unfinished cleanup during the existing index sync; no timer or CLI wake.
fn finish_room_cleanup(plane: &TeamControlPlane, home: &Path, index: &mut HistoryDocument) -> io::Result<()> {
    let pending = index.value["pendingRoomCleanupIds"].as_array().cloned().unwrap_or_default();
    if pending.is_empty() { return Ok(()); }
    let remaining = pending.into_iter().filter(|entry| {
        let Some(id) = entry.as_str().filter(|id| validate_thread_id(id).is_ok() && is_deleted(&index.value, id)) else { return false; };
        let messages = delete_document(&thread_path(home, id));
        let metadata = super::group_files::delete_room_locked(&plane.store, id);
        messages.is_err() || metadata.is_err()
    }).collect::<Vec<_>>();
    index.value["pendingRoomCleanupIds"] = json!(remaining);
    save_document(&index_path(home), index)
}

fn execute_action(
    plane: &TeamControlPlane,
    action: DotStoreAction,
) -> Result<Value, (StatusCode, String)> {
    match action {
        DotStoreAction::DeleteRoom { thread_id } => {
            let tid = validate_thread_id(&thread_id)?;
            plane.store.with_home_lock(|home| {
                let path = index_path(home);
                let mut index = read_document(&path, Value::Null)?;
                let thread = thread_path(home, tid);
                if !is_deleted(&index.value, tid) && read_document(&thread, json!([]))?.group_queue.has_open_wave() {
                    return Err(io::Error::other("Dot group is still working"));
                }
                delete_room_index(&mut index.value, tid)?;
                save_document(&path, &index)?;
                // Keep the tombstone and pending marker authoritative even if cleanup fails.
                let cleanup = finish_room_cleanup(plane, home, &mut index);
                let cleanup_pending = cleanup.is_err() || index.value["pendingRoomCleanupIds"].as_array()
                    .is_some_and(|ids| ids.iter().any(|id| id == tid));
                Ok(json!({"deleted": true, "threadId": tid, "index": index.value, "cleanupPending": cleanup_pending}))
            }).map_err(|err| (StatusCode::CONFLICT, format!("Failed to delete Dot group: {err}")))
        }
        DotStoreAction::LoadIndex => {
            let result = plane.store.with_home_lock(|home| {
                let path = index_path(home);
                if !document_exists(&path)? {
                    return Ok(json!({ "exists": false, "index": Value::Null }));
                }
                let parsed = read_document(&path, Value::Null)?.value;
                let exists = parsed.is_object();
                Ok(json!({ "exists": exists, "index": parsed }))
            });
            result.map_err(|err| {
                (
                    StatusCode::INTERNAL_SERVER_ERROR,
                    format!("Failed to load Dot index: {err}"),
                )
            })
        }
        DotStoreAction::SaveIndex { index } => {
            if !index.is_object() {
                return Err((
                    StatusCode::BAD_REQUEST,
                    "Dot index payload must be a JSON object".to_owned(),
                ));
            }
            plane
                .store
                .with_home_lock(|home| {
                    let path = index_path(home);
                    let mut doc = read_document(&path, Value::Null)?;
                    let mut incoming = index;
                    if doc.value["deletedRoomIds"].is_array() {
                        incoming["deletedRoomIds"] = doc.value["deletedRoomIds"].clone();
                        incoming["pendingRoomCleanupIds"] = doc.value["pendingRoomCleanupIds"].clone();
                        incoming["hiddenBackendConversationIds"] = combine_ids(&doc.value["hiddenBackendConversationIds"], &incoming["hiddenBackendConversationIds"]);
                        let retained = incoming["threads"].as_array().into_iter().flatten()
                            .filter(|row| row["id"].as_str().is_none_or(|id| !is_deleted(&doc.value, id))).cloned().collect::<Vec<_>>();
                        incoming["threads"] = json!(retained);
                        if incoming["activeThreadId"].as_str().is_some_and(|id| is_deleted(&doc.value, id)) {
                            incoming["activeThreadId"] = json!("dot-stream-solo");
                        }
                    }
                    doc.value = incoming;
                    save_document(&path, &doc)
                })
                .map_err(|err| {
                    (
                        StatusCode::INTERNAL_SERVER_ERROR,
                        format!("Failed to persist Dot index: {err}"),
                    )
                })?;
            Ok(json!({ "saved": true }))
        }
        DotStoreAction::LoadMessages { thread_id } => {
            let tid = validate_thread_id(&thread_id)?.to_owned();
            let result = plane.store.with_home_lock(|home| {
                let path = thread_path(home, &tid);
                if room_deleted(home, &tid)? || !document_exists(&path)? {
                    return Ok(json!({
                        "exists": false,
                        "threadId": tid,
                        "messages": [],
                        "recoveredCount": 0
                    }));
                }
                let mut messages = read_document(&path, json!([]))?.value.as_array().cloned()
                    .ok_or_else(|| io::Error::other("Invalid Dot message array"))?;
                let recovered = reconcile_interrupted_messages(&mut messages);
                Ok(json!({
                    "exists": true,
                    "threadId": tid,
                    "messages": messages,
                    "recoveredCount": recovered
                }))
            });
            result.map_err(|err| {
                (
                    StatusCode::INTERNAL_SERVER_ERROR,
                    format!("Failed to load Dot messages: {err}"),
                )
            })
        }
        DotStoreAction::SaveMessages {
            thread_id,
            mut messages,
        } => {
            let tid = validate_thread_id(&thread_id)?.to_owned();
            if messages.len() > MAX_PERSISTED_MESSAGES {
                let drop_count = messages.len() - MAX_PERSISTED_MESSAGES;
                messages.drain(0..drop_count);
            }
            let saved_count = messages.len();
            plane
                .store
                .with_home_lock(|home| {
                    if room_deleted(home, &tid)? { return Err(io::Error::other("Dot room deleted")); }
                    replace_document(&thread_path(home, &tid), Value::Array(messages))
                })
                .map_err(|err| {
                    (
                        StatusCode::INTERNAL_SERVER_ERROR,
                        format!("Failed to persist Dot messages: {err}"),
                    )
                })?;
            Ok(json!({
                "saved": true,
                "threadId": tid,
                "savedCount": saved_count
            }))
        }
        DotStoreAction::GroupDispatch { thread_id, mut command } => {
            let tid = validate_thread_id(&thread_id)?;
            plane.store.with_home_lock(|home| {
                if room_deleted(home, tid)? { return Err(io::Error::other("Dot room deleted")); }
                let path = thread_path(home, tid);
                let mut document = read_document(&path, json!([]))?;
                // The APP's ordered history outbox remains the only writer of public
                // bubbles. A source may still be staged/syncing when native steering is
                // requested; do not insert it ahead of older unsynced messages. If an
                // authoritative row is already present, it must agree with the request.
                if let Command::ReservePeer { message, active_targets, .. }=&mut command {
                    let existing=document.value.as_array().and_then(|rows|rows.iter().find(|row|row["id"]==message["id"]));
                    if let Some(row)=existing {
                        if row["type"]!="dot" || row["failed"]==true ||
                            !row["groupStatus"].as_str().is_none_or(|s|s=="COMPLETED") ||
                            row["groupMemberId"]!=message["groupMemberId"] || row["text"]!=message["text"] {
                            active_targets.clear();
                        }
                    }
                }
                let result = document.group_queue.apply_with_handoff(command,|binding|{
                    let runtime=plane.session_runtime()?;
                    let provider=ProviderId::parse(&binding.provider)?;
                    let key=SessionKey::validated(&binding.profile,provider,&binding.session_id).ok()?;
                    runtime.store().inspect_snapshot(&key,|snapshot|super::group_native_receipt::terminal(binding,snapshot)).flatten()
                },|binding|{
                    let Some(runtime)=plane.session_runtime() else{return false;};
                    let Some(provider)=ProviderId::parse(&binding.provider) else{return false;};
                    let Ok(key)=SessionKey::validated(&binding.profile,provider,&binding.session_id) else{return false;};
                    if runtime.store().inspect_snapshot(&key,|snapshot|super::group_native_receipt::handoff_ready(binding,snapshot))!=Some(true){return false;}
                    // Existing Team roots can outlive their foreground reply. Do
                    // not transfer an uncertain/active delegated workload. The
                    // nonblocking read avoids lock inversion with the room journal.
                    let Ok(inner)=plane.inner.try_lock() else{return false;};
                    let state=&inner.state;
                    let associated=state.roots.iter().filter(|(_,scope)|{
                        let owner=&scope.owner;
                        owner.profile==binding.profile && owner.provider==provider && owner.conversation_id==binding.session_id
                    });
                    for (root,scope) in associated {
                        let owner=&scope.owner;
                        if owner.runtime_id.as_deref()!=Some(binding.runtime_id.as_str()) ||
                            owner.generation!=binding.generation || owner.execution_id!=binding.execution_id{return false;}
                        if state.nodes.values().any(|node|node.root_session_id==*root && node.parent_session_id.is_some() &&
                            node.binding_epoch==scope.binding_epoch && (!node.status.is_terminal()||node.status==super::model::TeamNodeStatus::Interrupted))
                            || state.attempts.values().any(|a|a.root==*root&&matches!(a.state.as_str(),"reserved"|"uncertain"))
                            || state.tasks.values().any(|task|task.root_session_id==*root&&!task.status.is_terminal())
                            || state.pending_wakeups.contains_key(root)
                            || state.mailbox.iter().any(|entry|entry.recipient_session_id==*root &&
                                !matches!(entry.status,super::model::MailboxStatus::Delivered|super::model::MailboxStatus::Cancelled)) {
                            return false;
                        }
                    }
                    true
                })?;
                if result["changed"] == true { save_document(&path, &document)?; }
                Ok(result)
            }).map_err(|err| (StatusCode::INTERNAL_SERVER_ERROR, format!("Failed to settle group dispatch: {err}")))
        }
        DotStoreAction::SyncHistory { thread_id, writer, changes } => {
            let id = thread_id.as_deref().map(validate_thread_id).transpose()?;
            plane.store.with_home_lock(|home| {
                if let Some(id) = id {
                    if room_deleted(home, id)? {
                        let accepted = changes.iter().map(|change| change.seq).max().unwrap_or(0);
                        return Ok(json!({"value": [], "accepted": accepted, "groupPending": false, "queueRevision": 0, "terminalPayloads": [], "groupPresence": GroupQueue::default().presence_json()}));
                    }
                }
                let path = id.map(|id| thread_path(home, id)).unwrap_or_else(|| index_path(home));
                let mut receipt = sync_document(&path, id.is_none(), writer, changes)?;
                if id.is_none() && receipt["value"]["pendingRoomCleanupIds"].as_array().is_some_and(|ids| !ids.is_empty()) {
                    let mut document = read_document(&path, Value::Null)?;
                    if finish_room_cleanup(plane, home, &mut document).is_ok() {
                        receipt["value"] = document.value;
                    }
                }
                Ok(receipt)
            }).map_err(|err| (StatusCode::INTERNAL_SERVER_ERROR, format!("Failed to sync Dot history: {err}")))
        }
        DotStoreAction::ClearMessages { thread_id } => {
            let tid = validate_thread_id(&thread_id)?.to_owned();
            plane
                .store
                .with_home_lock(|home| {
                    if room_deleted(home, &tid)? { return Err(io::Error::other("Dot room deleted")); }
                    replace_document(&thread_path(home, &tid), json!([]))
                })
                .map_err(|err| {
                    (
                        StatusCode::INTERNAL_SERVER_ERROR,
                        format!("Failed to clear Dot messages: {err}"),
                    )
                })?;
            Ok(json!({
                "cleared": true,
                "threadId": tid
            }))
        }
    }
}

pub(super) async fn handle(
    State(plane): State<TeamControlPlane>,
    Json(action): Json<DotStoreAction>,
) -> Response {
    match tokio::task::spawn_blocking(move || execute_action(&plane, action)).await {
        Ok(Ok(payload)) => ok_json(payload),
        Ok(Err((status, msg))) => err_json(status, msg),
        Err(_) => err_json(
            StatusCode::SERVICE_UNAVAILABLE,
            "Dot conversation store task unavailable",
        ),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::services::ws_hub::WsHub;

    fn test_plane() -> (tempfile::TempDir, TeamControlPlane) {
        let dir = tempfile::tempdir().unwrap();
        let plane = TeamControlPlane::new(dir.path().to_path_buf(), WsHub::new());
        plane.load_and_recover().unwrap();
        (dir, plane)
    }

    #[test]
    fn custom_room_deletion_is_receipted_and_stale_journal_cannot_revive_it() {
        let (dir, plane) = test_plane();
        let index = json!({"activeThreadId":"dot-room-custom","threads":[
            {"id":"dot-room-custom","mode":"GROUP_CHAT","boundBackendConversationIds":["native-custom"]},
            {"id":"dot-room-video","mode":"GROUP_CHAT"},
            {"id":"dot-stream-solo","mode":"COORDINATOR"},
            {"id":"dot-room-other","mode":"GROUP_CHAT"}
        ]});
        execute_action(&plane, DotStoreAction::SaveIndex { index:index.clone() }).unwrap();
        execute_action(&plane, DotStoreAction::SaveMessages { thread_id:"dot-room-custom".into(), messages:vec![json!({"id":"private", "type":"user"})] }).unwrap();
        execute_action(&plane, DotStoreAction::SaveMessages { thread_id:"dot-room-other".into(), messages:vec![json!({"id":"other", "type":"user"})] }).unwrap();
        assert!(execute_action(&plane, DotStoreAction::DeleteRoom { thread_id:"dot-room-video".into() }).is_err());
        let queued = execute_action(&plane, DotStoreAction::SyncHistory { thread_id:Some("dot-room-custom".into()), writer:"app".into(), changes:vec![JournalChange { seq:1, operation:HistoryOperation::EnqueueGroup {item:json!({"id":"pending"}),visible:false} }] }).unwrap();
        assert_eq!(queued["groupPending"], true);
        assert!(execute_action(&plane, DotStoreAction::DeleteRoom { thread_id:"dot-room-custom".into() }).is_err());
        execute_action(&plane, DotStoreAction::SyncHistory { thread_id:Some("dot-room-custom".into()), writer:"app".into(), changes:vec![JournalChange { seq:2, operation:HistoryOperation::CancelGroup }] }).unwrap();
        let notes_path = plane.store.data_dir().join("group-files.json");
        fs::write(&notes_path, r#"{"dot-room-custom":[],"dot-room-other":[]}"#).unwrap();
        let receipt = execute_action(&plane, DotStoreAction::DeleteRoom { thread_id:"dot-room-custom".into() }).unwrap();
        assert_eq!(receipt["cleanupPending"], false);
        assert_eq!(serde_json::from_slice::<Value>(&fs::read(notes_path).unwrap()).unwrap(),json!({"dot-room-other":[]}));
        assert_eq!(receipt["deleted"], true);
        assert_eq!(receipt["threadId"], "dot-room-custom");
        assert_eq!(receipt["index"]["deletedRoomIds"], json!(["dot-room-custom"]));
        assert_eq!(receipt["index"]["hiddenBackendConversationIds"], json!(["native-custom"]));
        assert_eq!(receipt["index"]["activeThreadId"], "dot-stream-solo");
        assert!(!document_exists(&thread_path(dir.path(),"dot-room-custom")).unwrap());
        assert!(document_exists(&thread_path(dir.path(),"dot-room-other")).unwrap());
        let stale = execute_action(&plane, DotStoreAction::SyncHistory { thread_id:None, writer:"stale".into(), changes:vec![JournalChange { seq:1, operation: HistoryOperation::Import {value:index} }] }).unwrap();
        assert_eq!(stale["value"]["threads"].as_array().unwrap().len(),3);
        let late = execute_action(&plane, DotStoreAction::SyncHistory { thread_id:Some("dot-room-custom".into()), writer:"late".into(), changes:vec![JournalChange { seq:1, operation:HistoryOperation::Upsert {item:json!({"id":"late"})} }] }).unwrap();
        assert_eq!(late["accepted"],1);
        assert_eq!(late["value"],json!([]));
        assert!(!document_exists(&thread_path(dir.path(),"dot-room-custom")).unwrap());
        assert!(execute_action(&plane, DotStoreAction::DeleteRoom { thread_id:"dot-room-custom".into() }).is_ok());
    }

    #[test]
    fn group_enqueue_and_history_receipt_are_atomic_and_cancel_keeps_user_message() {
        let dir = tempfile::tempdir().unwrap();
        let path = thread_path(dir.path(),"group");
        let enqueue = || vec![JournalChange { seq: 1, operation: HistoryOperation::EnqueueGroup {
            item: json!({"id":"user-1","type":"user","text":"send"}), visible: true,
        }}];
        let first = sync_document(&path, false, "app".into(), enqueue()).unwrap();
        assert_eq!(first["groupPending"], true);
        assert_eq!(first["value"].as_array().unwrap().len(), 1);
        let second = sync_document(&path, false, "app".into(), enqueue()).unwrap();
        assert_eq!(second["value"].as_array().unwrap().len(), 1);
        let cancelled = sync_document(&path, false, "app".into(), vec![JournalChange { seq: 2, operation: HistoryOperation::CancelGroup }]).unwrap();
        assert_eq!(cancelled["groupPending"], false);
        assert_eq!(cancelled["value"], first["value"]);
        assert_eq!(cancelled["terminalPayloads"], json!(["user-1"]));
        let mut doc = read_document(&path, json!([])).unwrap();
        let action: DotStoreAction = serde_json::from_value(json!({"action":"group_dispatch","thread_id":"group","operation":"claim","worker":"restart","claim_id":"claim"})).unwrap();
        let DotStoreAction::GroupDispatch { command: claim, .. } = action else { panic!("wrong group route") };
        assert!(doc.group_queue.apply(claim).unwrap().get("messageId").is_none());
    }

    #[test]
    fn save_and_load_index_roundtrip() {
        let (_dir, plane) = test_plane();
        let initial = execute_action(&plane, DotStoreAction::LoadIndex).unwrap();
        assert_eq!(initial["exists"], false);

        let index = json!({
            "activeThreadId": "dot-stream-group",
            "threads": [{ "id": "dot-stream-group", "title": "Dot", "mode": "GROUP_CHAT" }],
            "hiddenBackendConversationIds": ["conv-1"]
        });
        execute_action(
            &plane,
            DotStoreAction::SaveIndex {
                index: index.clone(),
            },
        )
        .unwrap();

        let loaded = execute_action(&plane, DotStoreAction::LoadIndex).unwrap();
        assert_eq!(loaded["exists"], true);
        assert_eq!(loaded["index"], index);
    }

    #[test]
    fn save_and_load_messages_enforces_500_cap_and_reconciles_interrupted_streaming() {
        let (_dir, plane) = test_plane();
        let mut messages = Vec::new();
        for i in 0..505 {
            messages.push(json!({
                "type": "user",
                "id": format!("u-{i}"),
                "text": format!("msg {i}"),
                "ts": i as u64
            }));
        }
        messages.push(json!({
            "type": "dot",
            "id": "d-streaming",
            "text": "partial",
            "ts": 900,
            "groupStatus": "STREAMING"
        }));
        messages.push(json!({
            "type": "dot",
            "id": "d-queued",
            "text": "",
            "ts": 901,
            "groupStatus": "QUEUED"
        }));

        let saved = execute_action(
            &plane,
            DotStoreAction::SaveMessages {
                thread_id: "dot-stream-group".to_owned(),
                messages,
            },
        )
        .unwrap();
        assert_eq!(saved["savedCount"], MAX_PERSISTED_MESSAGES);

        let loaded = execute_action(
            &plane,
            DotStoreAction::LoadMessages {
                thread_id: "dot-stream-group".to_owned(),
            },
        )
        .unwrap();
        assert_eq!(loaded["exists"], true);
        assert_eq!(loaded["recoveredCount"], 2);
        let arr = loaded["messages"].as_array().unwrap();
        assert_eq!(arr.len(), MAX_PERSISTED_MESSAGES);
        assert_eq!(arr[0]["id"], "u-7");
        assert_eq!(arr[arr.len() - 2]["groupStatus"], "ABORTED");
        assert_eq!(arr[arr.len() - 1]["groupStatus"], "ABORTED");
    }

    #[test]
    fn rejects_path_traversal_thread_ids() {
        let (_dir, plane) = test_plane();
        let err = execute_action(
            &plane,
            DotStoreAction::LoadMessages {
                thread_id: "../etc/passwd".to_owned(),
            },
        )
        .unwrap_err();
        assert_eq!(err.0, StatusCode::BAD_REQUEST);
    }

    #[test]
    fn clear_messages_empties_thread_store() {
        let (_dir, plane) = test_plane();
        execute_action(
            &plane,
            DotStoreAction::SaveMessages {
                thread_id: "dot-stream-solo".to_owned(),
                messages: vec![json!({"type": "user", "id": "u-1", "text": "hi", "ts": 1})],
            },
        )
        .unwrap();
        execute_action(
            &plane,
            DotStoreAction::ClearMessages {
                thread_id: "dot-stream-solo".to_owned(),
            },
        )
        .unwrap();
        let loaded = execute_action(
            &plane,
            DotStoreAction::LoadMessages {
                thread_id: "dot-stream-solo".to_owned(),
            },
        )
        .unwrap();
        assert_eq!(loaded["messages"].as_array().unwrap().len(), 0);
    }
    #[test]
    fn reaction_receipts_only_mutate_existing_message_in_its_room() {
        let dir = tempfile::tempdir().unwrap();
        let path = thread_path(dir.path(),"room");
        let other = thread_path(dir.path(),"other");
        let message = json!({"id":"same","type":"dot","text":"before","nativeFuture":{"keep":true}});
        replace_document(&path, json!([message.clone()])).unwrap();
        replace_document(&other, json!([message.clone()])).unwrap();
        let reactions = vec![json!({"emoji":"👍","count":1,"mine":true})];
        let set = || JournalChange { seq:1, operation:HistoryOperation::SetReactions { id:"same".into(), reactions:reactions.clone() } };
        let receipt = sync_document(&path, false, "app".into(), vec![set()]).unwrap();
        assert_eq!(receipt["value"][0]["reactions"], json!(reactions));
        assert_eq!(receipt["value"][0]["nativeFuture"], message["nativeFuture"]);
        assert_eq!(read_document(&other, json!([])).unwrap().value, json!([message]));
        assert_eq!(sync_document(&path, false, "app".into(), vec![set()]).unwrap(), receipt);
        let clear = JournalChange { seq:2, operation:HistoryOperation::SetReactions { id:"same".into(), reactions:vec![] } };
        sync_document(&path, false, "app".into(), vec![clear]).unwrap();
        let replay = JournalChange { seq:1, operation:HistoryOperation::Upsert { item:json!({"id":"same","type":"dot","text":"final","reactions":reactions}) } };
        assert_eq!(sync_document(&path, false, "provider-replay".into(), vec![replay]).unwrap()["value"][0]["reactions"], json!([]));
        sync_document(&path, false, "app".into(), vec![JournalChange { seq:3, operation:HistoryOperation::Remove{id:"same".into()} }]).unwrap();
        let late = JournalChange { seq:4, operation:HistoryOperation::SetReactions {id:"same".into(), reactions:vec![json!({"emoji":"🌱","count":1,"mine":true})]} };
        assert_eq!(sync_document(&path,false,"app".into(),vec![late]).unwrap()["value"],json!([]));
        assert_eq!(read_document(&path, json!([])).unwrap().value, json!([]));
    }

    #[test]
    fn history_reconnect_preserves_offline_and_canonical_rows_and_retry() {
        let dir = tempfile::tempdir().unwrap();
        let path = thread_path(dir.path(),"thread");
        let old = json!({"type":"dot","id":"old","text":"canonical","ts":1});
        let local = json!({"type":"user","id":"offline","text":"new","ts":2});
        replace_document(&path, json!([old.clone()])).unwrap();
        let import = || vec![JournalChange { seq: 1, operation: HistoryOperation::Import {
            value: json!([{"type":"dot","id":"old","text":"stale","ts":1},local.clone()])
        }}];
        assert_eq!(sync_document(&path, false, "app".into(), import()).unwrap()["value"], json!([old,local]));
        let clear = || vec![JournalChange { seq: 2, operation: HistoryOperation::Clear }];
        assert_eq!(sync_document(&path, false, "app".into(), clear()).unwrap()["value"], json!([]));
        let newer = json!({"type":"user","id":"after-clear","text":"next","ts":3});
        sync_document(&path, false, "other".into(), vec![JournalChange { seq: 1,
            operation: HistoryOperation::Upsert { item: newer.clone() } }]).unwrap();
        // Lost acknowledgement followed by restart must not clear a later write.
        let retry = sync_document(&path, false, "app".into(), clear()).unwrap();
        assert_eq!(retry["accepted"], 2);
        assert_eq!(retry["value"], json!([newer]));
        assert_eq!(sync_document(&path, false, "app".into(), vec![JournalChange { seq: 3,
            operation: HistoryOperation::Remove { id: "after-clear".into() } }]).unwrap()["value"], json!([]));
    }

    #[test]
    fn index_reconciliation_preserves_parallel_owner_bindings_and_explicit_selection() {
        let dir = tempfile::tempdir().unwrap();
        let path = index_path(dir.path());
        let before = json!({"activeThreadId":"solo","threads":[{"id":"solo","boundBackendConversationIds":["base"],"lastPreview":"old"}]});
        let server = json!({"activeThreadId":"solo","threads":[{"id":"solo","boundBackendConversationIds":["base","remote"],"lastPreview":"remote"}]});
        replace_document(&path, server).unwrap();
        let after = json!({"activeThreadId":"group","threads":[{"id":"solo","boundBackendConversationIds":["base","offline"],"lastPreview":"old"}]});
        let result = sync_document(&path, true, "app".into(), vec![JournalChange { seq: 1,
            operation: HistoryOperation::Index { value: after, previous: before } }]).unwrap();
        assert_eq!(result["value"]["activeThreadId"], "group");
        assert_eq!(result["value"]["threads"][0]["boundBackendConversationIds"], json!(["base","remote","offline"]));
        assert_eq!(result["value"]["threads"][0]["lastPreview"], "remote");
    }


    #[test]
    fn sync_history_surfaces_group_presence_and_clear_resets_receipts() {
        let (_dir, plane) = test_plane();
        let tid = "dot-room-presence";
        execute_action(&plane, DotStoreAction::SyncHistory {
            thread_id: Some(tid.into()),
            writer: "app".into(),
            changes: vec![JournalChange {
                seq: 1,
                operation: HistoryOperation::EnqueueGroup {
                    item: json!({"id": "user-1", "type": "user"}),
                    visible: true,
                },
            }],
        }).unwrap();
        execute_action(&plane, DotStoreAction::GroupDispatch {
            thread_id: tid.into(),
            command: serde_json::from_value(json!({
                "operation": "claim_concurrent",
                "worker": "w1",
                "claim_id": "c1"
            })).unwrap(),
        }).unwrap();
        execute_action(&plane, DotStoreAction::GroupDispatch {
            thread_id: tid.into(),
            command: serde_json::from_value(json!({
                "operation": "update_presence",
                "worker": "w1",
                "claim_id": "c1",
                "member_id": "m1",
                "reading": true,
                "receipt": "SPEAKING"
            })).unwrap(),
        }).unwrap();

        let synced = execute_action(&plane, DotStoreAction::SyncHistory {
            thread_id: Some(tid.into()),
            writer: "app".into(),
            changes: vec![],
        }).unwrap();
        assert_eq!(synced["groupPresence"]["running"], true);
        assert_eq!(synced["groupPresence"]["readingMemberIds"], json!(["m1"]));
        assert_eq!(synced["groupPresence"]["receipts"]["user-1"]["m1"], "SPEAKING");

        let cleared = execute_action(&plane, DotStoreAction::SyncHistory {
            thread_id: Some(tid.into()),
            writer: "app".into(),
            changes: vec![JournalChange {
                seq: 2,
                operation: HistoryOperation::Clear,
            }],
        }).unwrap();
        assert_eq!(cleared["groupPresence"]["running"], false);
        assert_eq!(cleared["groupPresence"]["readingMemberIds"], json!([]));
        assert_eq!(cleared["groupPresence"]["receipts"], json!({}));
    }
}
