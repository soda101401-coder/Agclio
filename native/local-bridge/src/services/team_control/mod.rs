//! Headless Rust Team Control Plane & Lifecycle Manager.
//!
//! Owns durable team tree state, crash-safe atomic persistence, Paseo-grade
//! durable mailbox with Stop-hold & 2s/10s wakeup coalescing, WaitingOn
//! dependency graph with loop suppression, cycle-checked Task DAG, per-node
//! shadow-git checkpoint refs, and monotonic `{epoch, seq}` cursor replay.

pub mod events;
pub mod graph;
pub mod mailbox;
pub mod model;
pub mod store;

use crate::services::ws_hub::WsHub;
use axum::{
    Json, Router,
    extract::{Query, State},
    http::StatusCode,
    response::{IntoResponse, Response},
    routing::{get, post},
};
use events::{EventLog, EventReplayResult};
use model::{
    ControlHealthSnapshot, DEFAULT_ROOM_MAX_AUTO_ROUNDS, DeliveryMode, MAX_ROOM_MESSAGES_PER_ROOM,
    MailboxStatus, PersistedControlState, RecoveryStats, RoomRoutingPolicy, TaskDagNode,
    TaskStatus, TeamCheckpointRef, TeamNodeRecord, TeamNodeStatus, TeamProviderCapabilities,
    TeamRoomMember, TeamRoomMessage, TeamRoomMode, TeamRoomRecord, WakeupNotice, clip_summary,
};
use serde::Deserialize;
use serde_json::{Value, json};
use std::path::PathBuf;
use std::sync::{Arc, Mutex};
use std::time::{Duration, SystemTime, UNIX_EPOCH};
use store::ControlStore;
use tokio::sync::watch;
use tokio::task::JoinHandle;

const SUPERVISOR_TICK_MS: u64 = 500;

fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

fn generate_boot_epoch() -> String {
    let ts = now_ms();
    let pid = std::process::id();
    format!("tc-{ts}-{pid}")
}

struct ControlInner {
    state: PersistedControlState,
    events: EventLog,
    recovery: RecoveryStats,
    dirty_gen: u64,
    saved_gen: u64,
    ready: bool,
}

impl ControlInner {
    fn mark_dirty(&mut self) {
        self.dirty_gen = self.dirty_gen.saturating_add(1);
    }

    fn is_dirty(&self) -> bool {
        self.dirty_gen > self.saved_gen
    }
}

#[derive(Clone)]
pub struct TeamControlPlane {
    store: ControlStore,
    ws_hub: WsHub,
    inner: Arc<Mutex<ControlInner>>,
}

pub struct TeamControlHandle {
    plane: TeamControlPlane,
    supervisor: Option<JoinHandle<()>>,
}

impl TeamControlHandle {
    pub fn plane(&self) -> TeamControlPlane {
        self.plane.clone()
    }

    pub async fn shutdown(mut self) -> std::io::Result<()> {
        if let Some(task) = self.supervisor.take() {
            let _ = tokio::time::timeout(Duration::from_secs(5), task).await;
        }
        let plane = self.plane.clone();
        tokio::task::spawn_blocking(move || plane.shutdown_flush())
            .await
            .map_err(|err| std::io::Error::other(format!("Team control flush join error: {err}")))?
    }
}

impl TeamControlPlane {
    pub fn new(home_dir: PathBuf, ws_hub: WsHub) -> Self {
        let store = ControlStore::new(&home_dir);
        let epoch = generate_boot_epoch();
        Self {
            store,
            ws_hub,
            inner: Arc::new(Mutex::new(ControlInner {
                state: PersistedControlState::default(),
                events: EventLog::new(epoch),
                recovery: RecoveryStats::default(),
                dirty_gen: 0,
                saved_gen: 0,
                ready: false,
            })),
        }
    }

    /// Synchronously load durable state from disk and reconcile any interrupted
    /// nodes, in-flight mailbox entries, or tasks before the bridge announces `Ready`.
    pub fn load_and_recover(&self) -> std::io::Result<RecoveryStats> {
        let ts = now_ms();
        let (persisted, stats) = self.store.load_and_recover(ts)?;
        let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        guard.state = persisted;
        guard.recovery = stats.clone();
        guard.ready = true;
        guard.dirty_gen = 0;
        guard.saved_gen = 0;
        guard.events.emit(
            "control_plane_ready",
            None,
            json!({
                "recovered_nodes": stats.recovered_nodes,
                "recovered_messages": stats.recovered_messages,
                "recovered_tasks": stats.recovered_tasks,
                "corrupt_backup_created": stats.corrupt_backup_created,
            }),
            ts,
            Some(&self.ws_hub),
        );
        Ok(stats)
    }

    /// Spawn the background lifecycle supervisor loop (wakeup coalescer + periodic flush).
    pub fn start_supervisor(&self, mut shutdown: watch::Receiver<bool>) -> TeamControlHandle {
        let plane = self.clone();
        let task = tokio::spawn(async move {
            let mut ticker = tokio::time::interval(Duration::from_millis(SUPERVISOR_TICK_MS));
            ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
            loop {
                tokio::select! {
                    _ = ticker.tick() => {
                        let p = plane.clone();
                        let _ = tokio::task::spawn_blocking(move || p.tick_supervisor(now_ms())).await;
                    }
                    changed = shutdown.changed() => {
                        if changed.is_err() || *shutdown.borrow() {
                            break;
                        }
                    }
                }
            }
        });
        TeamControlHandle {
            plane: self.clone(),
            supervisor: Some(task),
        }
    }

    fn emit_flushed_wakeups(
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

    /// Flush ready 2s/10s wakeup batches and persist dirty state to disk.
    pub fn tick_supervisor(&self, ts: u64) -> std::io::Result<usize> {
        let (flushed_count, snapshot_to_save) = {
            let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
            let inner = &mut *guard;
            let nodes_ref = &inner.state.nodes;
            let flushed = mailbox::drain_ready_wakeup_batches(
                &mut inner.state.pending_wakeups,
                &mut inner.state.mailbox,
                |parent_id| nodes_ref.get(parent_id).map(|n| n.capabilities.clone()),
                ts,
                false,
            );
            Self::emit_flushed_wakeups(inner, &flushed, ts, &self.ws_hub);
            if !flushed.is_empty() {
                inner.mark_dirty();
            }
            let snapshot = if inner.is_dirty() {
                inner.state.updated_at_ms = ts;
                Some((inner.dirty_gen, inner.state.clone()))
            } else {
                None
            };
            (flushed.len(), snapshot)
        };

        if let Some((captured_gen, state_snapshot)) = snapshot_to_save {
            self.store.save(&state_snapshot)?;
            let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
            guard.saved_gen = guard.saved_gen.max(captured_gen);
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
        self.store.save(&snapshot)?;
        let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        guard.saved_gen = guard.saved_gen.max(captured_gen);
        Ok(())
    }

    /// Non-blocking snapshot for `/api/local/services/inventory` and `/api/local/team/control/health`.
    pub fn health_snapshot_json(&self) -> Value {
        let Ok(guard) = self.inner.try_lock() else {
            return json!({
                "ready": true,
                "busy": true,
            });
        };
        let active_nodes = guard
            .state
            .nodes
            .values()
            .filter(|n| n.status.is_active())
            .count();
        let queued_messages = guard
            .state
            .mailbox
            .iter()
            .filter(|m| m.status == MailboxStatus::Queued)
            .count();
        let held_messages = guard
            .state
            .mailbox
            .iter()
            .filter(|m| m.status == MailboxStatus::Held)
            .count();
        let ready_tasks = graph::ready_tasks(&guard.state.tasks, None).len();
        let snap = ControlHealthSnapshot {
            ready: guard.ready,
            epoch: guard.events.epoch().to_owned(),
            seq: guard.events.seq(),
            total_nodes: guard.state.nodes.len(),
            active_nodes,
            queued_messages,
            held_messages,
            pending_wakeup_batches: guard.state.pending_wakeups.len(),
            total_tasks: guard.state.tasks.len(),
            ready_tasks,
            subscriptions: guard.state.subscriptions.len(),
            dirty: guard.is_dirty(),
            recovery: guard.recovery.clone(),
        };
        serde_json::to_value(snap).unwrap_or_else(|_| json!({"ready": true}))
    }

    pub fn routes<S: Clone + Send + Sync + 'static>(&self) -> Router<S> {
        Router::new()
            .route("/api/local/team/control/health", get(handle_health))
            .route("/api/local/team/control/snapshot", get(handle_snapshot))
            .route("/api/local/team/control/events", get(handle_events))
            .route("/api/local/team/control/nodes", post(handle_nodes))
            .route("/api/local/team/control/mailbox", post(handle_mailbox))
            .route(
                "/api/local/team/control/subscriptions",
                post(handle_subscriptions),
            )
            .route("/api/local/team/control/tasks", post(handle_tasks))
            .route(
                "/api/local/team/control/checkpoints",
                post(handle_checkpoints),
            )
            .route("/api/local/team/control/rooms", post(handle_rooms))
            .with_state(self.clone())
    }
}

fn ok_json(mut payload: Value) -> Response {
    if let Some(obj) = payload.as_object_mut() {
        obj.insert("ok".to_owned(), Value::Bool(true));
        obj.insert("success".to_owned(), Value::Bool(true));
    }
    (StatusCode::OK, Json(payload)).into_response()
}

fn err_json(status: StatusCode, message: impl Into<String>) -> Response {
    (
        status,
        Json(json!({
            "ok": false,
            "success": false,
            "error": message.into(),
        })),
    )
        .into_response()
}

// ---------------------------------------------------------------------------
// HTTP Handlers
// ---------------------------------------------------------------------------

async fn handle_health(State(plane): State<TeamControlPlane>) -> Response {
    ok_json(json!({ "health": plane.health_snapshot_json() }))
}

#[derive(Debug, Deserialize)]
struct SnapshotQuery {
    root_id: Option<String>,
}

async fn handle_snapshot(
    State(plane): State<TeamControlPlane>,
    Query(query): Query<SnapshotQuery>,
) -> Response {
    let root_filter = query
        .root_id
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty());
    let guard = plane.inner.lock().unwrap_or_else(|e| e.into_inner());
    let nodes: Vec<&TeamNodeRecord> = guard
        .state
        .nodes
        .values()
        .filter(|n| match root_filter {
            Some(r) => n.root_session_id == r,
            None => true,
        })
        .collect();
    let node_ids: std::collections::HashSet<&str> =
        nodes.iter().map(|n| n.session_id.as_str()).collect();
    let mailbox: Vec<_> = guard
        .state
        .mailbox
        .iter()
        .filter(|m| {
            root_filter.is_none() || node_ids.contains(m.recipient_session_id.as_str())
        })
        .collect();
    let tasks: Vec<_> = guard
        .state
        .tasks
        .values()
        .filter(|t| match root_filter {
            Some(r) => t.root_session_id == r,
            None => true,
        })
        .collect();
    let subscriptions: Vec<_> = guard
        .state
        .subscriptions
        .iter()
        .filter(|e| {
            root_filter.is_none()
                || node_ids.contains(e.subscriber_session_id.as_str())
                || node_ids.contains(e.target_session_id.as_str())
        })
        .collect();
    let pending_wakeups: Vec<_> = guard
        .state
        .pending_wakeups
        .values()
        .filter(|b| root_filter.is_none() || node_ids.contains(b.parent_session_id.as_str()))
        .collect();
    let rooms: Vec<&TeamRoomRecord> = guard
        .state
        .rooms
        .values()
        .filter(|rm| match root_filter {
            Some(r) => rm.room_id == r,
            None => true,
        })
        .collect();
    let room_messages: Vec<&TeamRoomMessage> = guard
        .state
        .room_messages
        .iter()
        .filter(|m| match root_filter {
            Some(r) => m.room_id == r,
            None => true,
        })
        .collect();

    ok_json(json!({
        "epoch": guard.events.epoch(),
        "seq": guard.events.seq(),
        "nodes": nodes,
        "mailbox": mailbox,
        "pending_wakeups": pending_wakeups,
        "subscriptions": subscriptions,
        "tasks": tasks,
        "rooms": rooms,
        "room_messages": room_messages,
        "recovery": guard.recovery,
    }))
}

#[derive(Debug, Deserialize)]
struct EventsQuery {
    epoch: Option<String>,
    after_seq: Option<u64>,
    root_id: Option<String>,
}

async fn handle_events(
    State(plane): State<TeamControlPlane>,
    Query(query): Query<EventsQuery>,
) -> Response {
    let guard = plane.inner.lock().unwrap_or_else(|e| e.into_inner());
    let replay: EventReplayResult = guard.events.query_since(
        query.epoch.as_deref(),
        query.after_seq,
        query
            .root_id
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty()),
    );
    ok_json(serde_json::to_value(replay).unwrap_or_else(|_| json!({})))
}

#[derive(Debug, Deserialize)]
#[serde(tag = "action", rename_all = "snake_case")]
enum NodeAction {
    Upsert {
        session_id: String,
        root_session_id: String,
        parent_session_id: Option<String>,
        #[serde(default)]
        depth: u32,
        #[serde(default)]
        profile_id: String,
        #[serde(default)]
        agent_kind: String,
        #[serde(default)]
        model_id: String,
        #[serde(default)]
        title: String,
        #[serde(default = "default_running")]
        status: TeamNodeStatus,
        #[serde(default)]
        read_only: bool,
        worktree_path: Option<String>,
        #[serde(default)]
        binding_epoch: String,
        #[serde(default)]
        capabilities: TeamProviderCapabilities,
    },
    Phase {
        session_id: String,
        status: TeamNodeStatus,
        summary: Option<String>,
        triggered_by: Option<String>,
    },
    Heartbeat {
        session_id: String,
    },
    TurnFinished {
        session_id: String,
        status: TeamNodeStatus,
        #[serde(default)]
        summary: String,
        checkpoint_id: Option<String>,
        #[serde(default)]
        immediate_wake: bool,
        #[serde(default)]
        suppress_wakeup: bool,
    },
    CloseRoot {
        root_session_id: String,
    },
    Dismiss {
        session_id: String,
    },
}

fn default_running() -> TeamNodeStatus {
    TeamNodeStatus::Running
}

async fn handle_nodes(
    State(plane): State<TeamControlPlane>,
    Json(req): Json<NodeAction>,
) -> Response {
    let ts = now_ms();
    let mut guard = plane.inner.lock().unwrap_or_else(|e| e.into_inner());
    let inner = &mut *guard;

    match req {
        NodeAction::Upsert {
            session_id,
            root_session_id,
            parent_session_id,
            depth,
            profile_id,
            agent_kind,
            model_id,
            title,
            status,
            read_only,
            worktree_path,
            binding_epoch,
            capabilities,
        } => {
            if session_id.trim().is_empty() || root_session_id.trim().is_empty() {
                return err_json(
                    StatusCode::BAD_REQUEST,
                    "session_id and root_session_id are required",
                );
            }
            let existing = inner.state.nodes.get(&session_id).cloned();
            let record = TeamNodeRecord {
                session_id: session_id.clone(),
                root_session_id: root_session_id.clone(),
                parent_session_id: parent_session_id.or_else(|| existing.as_ref().and_then(|e| e.parent_session_id.clone())),
                depth,
                profile_id,
                agent_kind,
                model_id,
                title,
                status,
                turn_count: existing.as_ref().map(|e| e.turn_count).unwrap_or(0),
                read_only,
                worktree_path: worktree_path.or_else(|| existing.as_ref().and_then(|n| n.worktree_path.clone())),
                binding_epoch,
                last_summary: existing.as_ref().map(|e| e.last_summary.clone()).unwrap_or_default(),
                error: existing.as_ref().and_then(|e| e.error.clone()),
                capabilities,
                checkpoints: existing.as_ref().map(|e| e.checkpoints.clone()).unwrap_or_default(),
                last_triggered_by: existing.as_ref().and_then(|e| e.last_triggered_by.clone()),
                last_heartbeat_ms: ts,
                created_at_ms: existing.as_ref().map(|e| e.created_at_ms).unwrap_or(ts),
                updated_at_ms: ts,
            };
            inner.state.nodes.insert(session_id.clone(), record.clone());
            inner.mark_dirty();
            let ev = inner.events.emit(
                "node_upserted",
                Some(root_session_id),
                serde_json::to_value(&record).unwrap_or(Value::Null),
                ts,
                Some(&plane.ws_hub),
            );
            ok_json(json!({
                "epoch": ev.epoch,
                "seq": ev.seq,
                "node": record,
            }))
        }

        NodeAction::Phase {
            session_id,
            status,
            summary,
            triggered_by,
        } => {
            let Some(node) = inner.state.nodes.get_mut(&session_id) else {
                return err_json(StatusCode::NOT_FOUND, format!("Session not found: {session_id}"));
            };
            node.status = status;
            if let Some(s) = summary {
                node.last_summary = clip_summary(&s);
            }
            if triggered_by.is_some() {
                node.last_triggered_by = triggered_by;
            }
            node.last_heartbeat_ms = ts;
            node.updated_at_ms = ts;
            let updated = node.clone();
            inner.mark_dirty();
            let ev = inner.events.emit(
                "node_phase_changed",
                Some(updated.root_session_id.clone()),
                serde_json::to_value(&updated).unwrap_or(Value::Null),
                ts,
                Some(&plane.ws_hub),
            );
            ok_json(json!({
                "epoch": ev.epoch,
                "seq": ev.seq,
                "node": updated,
            }))
        }

        NodeAction::Heartbeat { session_id } => {
            let Some(node) = inner.state.nodes.get_mut(&session_id) else {
                return err_json(StatusCode::NOT_FOUND, format!("Session not found: {session_id}"));
            };
            node.last_heartbeat_ms = ts;
            node.updated_at_ms = ts;
            ok_json(json!({
                "session_id": session_id,
                "last_heartbeat_ms": ts,
            }))
        }

        NodeAction::TurnFinished {
            session_id,
            status,
            summary,
            checkpoint_id,
            immediate_wake,
            suppress_wakeup,
        } => {
            let Some(existing) = inner.state.nodes.get(&session_id).cloned() else {
                return err_json(StatusCode::NOT_FOUND, format!("Session not found: {session_id}"));
            };

            let waiting_summary = graph::compute_waiting_on(
                &session_id,
                &inner.state.nodes,
                &inner.state.subscriptions,
                &inner.state.mailbox,
            );

            // If child reports COMPLETED while still waiting on active descendants/subscriptions,
            // keep it IDLE rather than prematurely waking its parent.
            let effective_status = if status == TeamNodeStatus::Completed && waiting_summary.total_waiting_on > 0 {
                TeamNodeStatus::Idle
            } else {
                status
            };

            let clipped = clip_summary(&summary);
            let updated = {
                let node = inner.state.nodes.get_mut(&session_id).unwrap();
                node.turn_count = node.turn_count.saturating_add(1);
                node.status = effective_status;
                if !clipped.is_empty() {
                    node.last_summary = clipped.clone();
                }
                node.last_heartbeat_ms = ts;
                node.updated_at_ms = ts;
                node.clone()
            };

            // Determine wake targets: parent (if settled/terminal) + any explicit subscribers,
            // applying Paseo-style loop suppression.
            let mut wake_targets: Vec<String> = Vec::new();
            if effective_status.is_terminal() && !suppress_wakeup {
                if let Some(parent_id) = updated.parent_session_id.as_ref() {
                    if !graph::should_suppress_completion_notice(&updated, parent_id) {
                        wake_targets.push(parent_id.clone());
                    }
                }
                for sub in &mut inner.state.subscriptions {
                    if sub.target_session_id == session_id
                        && sub.last_notified_turn < updated.turn_count
                        && !wake_targets.contains(&sub.subscriber_session_id)
                        && !graph::should_suppress_completion_notice(
                            &updated,
                            &sub.subscriber_session_id,
                        )
                    {
                        sub.last_notified_turn = updated.turn_count;
                        wake_targets.push(sub.subscriber_session_id.clone());
                    }
                }
            }

            let agent_label = if updated.model_id.trim().is_empty() {
                updated.agent_kind.clone()
            } else {
                format!("{}/{}", updated.agent_kind, updated.model_id)
            };

            let mut buffered_for = Vec::new();
            let mut flushed_messages = Vec::new();
            for target_parent in wake_targets {
                let notice = WakeupNotice {
                    child_session_id: updated.session_id.clone(),
                    child_title: if updated.title.trim().is_empty() {
                        updated.profile_id.clone()
                    } else {
                        updated.title.clone()
                    },
                    agent_label: agent_label.clone(),
                    status: effective_status,
                    turns: updated.turn_count,
                    read_only: updated.read_only,
                    worktree_path: updated.worktree_path.clone(),
                    checkpoint_id: checkpoint_id.clone(),
                    summary: clipped.clone(),
                    completed_at_ms: ts,
                };
                mailbox::buffer_wakeup_notice(
                    &mut inner.state.pending_wakeups,
                    target_parent.clone(),
                    notice,
                    ts,
                );
                buffered_for.push(target_parent);
            }

            if immediate_wake && !buffered_for.is_empty() {
                let nodes_ref = &inner.state.nodes;
                flushed_messages = mailbox::drain_wakeup_batches_filtered(
                    &mut inner.state.pending_wakeups,
                    &mut inner.state.mailbox,
                    |pid| nodes_ref.get(pid).map(|n| n.capabilities.clone()),
                    ts,
                    true,
                    Some(&buffered_for),
                );
                TeamControlPlane::emit_flushed_wakeups(inner, &flushed_messages, ts, &plane.ws_hub);
            }

            inner.mark_dirty();
            let ev = inner.events.emit(
                "node_turn_finished",
                Some(existing.root_session_id),
                json!({
                    "node": updated,
                    "buffered_wake_targets": buffered_for,
                    "flushed_messages": flushed_messages,
                }),
                ts,
                Some(&plane.ws_hub),
            );
            ok_json(json!({
                "epoch": ev.epoch,
                "seq": ev.seq,
                "node": updated,
                "buffered_wake_targets": buffered_for,
                "flushed_messages": flushed_messages,
            }))
        }

        NodeAction::CloseRoot { root_session_id } => {
            let mut closed = 0usize;
            let mut root_sessions = std::collections::HashSet::new();
            root_sessions.insert(root_session_id.clone());
            for node in inner.state.nodes.values_mut() {
                if node.root_session_id == root_session_id {
                    root_sessions.insert(node.session_id.clone());
                    if node.status.is_active() {
                        node.status = TeamNodeStatus::Cancelled;
                        node.updated_at_ms = ts;
                        closed += 1;
                    }
                }
            }
            // Purge subscriptions, buffered wakeups, and undelivered mail for the closed root so
            // tick_supervisor never flushes stale wakes after a team closes.
            inner.state.subscriptions.retain(|s| {
                !root_sessions.contains(&s.subscriber_session_id)
                    && !root_sessions.contains(&s.target_session_id)
            });
            inner.state.pending_wakeups.retain(|parent_id, batch| {
                if root_sessions.contains(parent_id) {
                    return false;
                }
                batch.notices.retain(|n| !root_sessions.contains(&n.child_session_id));
                !batch.notices.is_empty()
            });
            for msg in &mut inner.state.mailbox {
                if (root_sessions.contains(&msg.recipient_session_id)
                    || root_sessions.contains(&msg.sender_session_id))
                    && matches!(
                        msg.status,
                        MailboxStatus::Queued | MailboxStatus::Held | MailboxStatus::Dispatching
                    )
                {
                    msg.status = MailboxStatus::Cancelled;
                    msg.updated_at_ms = ts;
                }
            }
            inner.mark_dirty();
            let ev = inner.events.emit(
                "root_closed",
                Some(root_session_id.clone()),
                json!({ "root_session_id": root_session_id, "closed_nodes": closed }),
                ts,
                Some(&plane.ws_hub),
            );
            ok_json(json!({
                "epoch": ev.epoch,
                "seq": ev.seq,
                "closed_nodes": closed,
            }))
        }

        NodeAction::Dismiss { session_id } => {
            let Some(removed) = inner.state.nodes.remove(&session_id) else {
                return err_json(StatusCode::NOT_FOUND, format!("Session not found: {session_id}"));
            };
            inner.state.subscriptions.retain(|s| {
                s.subscriber_session_id != session_id && s.target_session_id != session_id
            });
            inner.state.pending_wakeups.remove(&session_id);
            for batch in inner.state.pending_wakeups.values_mut() {
                batch.notices.retain(|n| n.child_session_id != session_id);
            }
            inner.state.pending_wakeups.retain(|_, batch| !batch.notices.is_empty());
            inner.state.mailbox.retain(|m| {
                m.recipient_session_id != session_id && m.sender_session_id != session_id
            });
            inner.mark_dirty();
            let ev = inner.events.emit(
                "node_dismissed",
                Some(removed.root_session_id),
                json!({ "session_id": session_id }),
                ts,
                Some(&plane.ws_hub),
            );
            ok_json(json!({
                "epoch": ev.epoch,
                "seq": ev.seq,
                "dismissed": true,
            }))
        }
    }
}

#[derive(Debug, Deserialize)]
#[serde(tag = "action", rename_all = "snake_case")]
enum MailboxAction {
    Enqueue {
        recipient_session_id: String,
        sender_session_id: String,
        #[serde(default)]
        mode: DeliveryMode,
        body: String,
        #[serde(default)]
        from_subscription: bool,
        source_turn: Option<u32>,
    },
    Claim {
        recipient_session_id: String,
    },
    Ack {
        message_id: String,
        #[serde(default = "default_ack_delivered")]
        delivered: bool,
    },
    Hold {
        recipient_session_id: String,
    },
    Resume {
        recipient_session_id: String,
    },
    FlushWakeups {
        #[serde(default)]
        force_all: bool,
    },
}

fn default_ack_delivered() -> bool {
    true
}

async fn handle_mailbox(
    State(plane): State<TeamControlPlane>,
    Json(req): Json<MailboxAction>,
) -> Response {
    let ts = now_ms();
    let mut guard = plane.inner.lock().unwrap_or_else(|e| e.into_inner());
    let inner = &mut *guard;

    match req {
        MailboxAction::Enqueue {
            recipient_session_id,
            sender_session_id,
            mode,
            body,
            from_subscription,
            source_turn,
        } => {
            if recipient_session_id.trim().is_empty()
                || sender_session_id.trim().is_empty()
                || body.trim().is_empty()
            {
                return err_json(
                    StatusCode::BAD_REQUEST,
                    "recipient_session_id, sender_session_id, and body are required",
                );
            }
            let caps = inner
                .state
                .nodes
                .get(&recipient_session_id)
                .map(|n| n.capabilities.clone());
            let root_id = inner
                .state
                .nodes
                .get(&recipient_session_id)
                .map(|n| n.root_session_id.clone());
            match mailbox::enqueue_message(
                &mut inner.state.mailbox,
                recipient_session_id,
                sender_session_id,
                mode,
                caps.as_ref(),
                body,
                from_subscription,
                source_turn,
                ts,
            ) {
                Ok(res) => {
                    inner.mark_dirty();
                    let ev = inner.events.emit(
                        "mailbox_enqueued",
                        root_id,
                        serde_json::to_value(&res.message).unwrap_or(Value::Null),
                        ts,
                        Some(&plane.ws_hub),
                    );
                    ok_json(json!({
                        "epoch": ev.epoch,
                        "seq": ev.seq,
                        "message": res.message,
                        "degraded_to_queue": res.degraded_to_queue,
                    }))
                }
                Err(msg) => err_json(StatusCode::BAD_REQUEST, msg),
            }
        }
        MailboxAction::Claim {
            recipient_session_id,
        } => {
            let claimed =
                mailbox::claim_next_queued(&mut inner.state.mailbox, &recipient_session_id, ts);
            if claimed.is_some() {
                inner.mark_dirty();
            }
            ok_json(json!({ "message": claimed }))
        }
        MailboxAction::Ack {
            message_id,
            delivered,
        } => match mailbox::resolve_dispatching(&mut inner.state.mailbox, &message_id, delivered, ts)
        {
            Some(msg) => {
                inner.mark_dirty();
                ok_json(json!({ "message": msg }))
            }
            None => err_json(
                StatusCode::NOT_FOUND,
                format!("Mailbox message not found: {message_id}"),
            ),
        },
        MailboxAction::Hold {
            recipient_session_id,
        } => {
            let held =
                mailbox::hold_queued_for_recipient(&mut inner.state.mailbox, &recipient_session_id, ts);
            if held > 0 {
                inner.mark_dirty();
            }
            ok_json(json!({ "held_count": held }))
        }
        MailboxAction::Resume {
            recipient_session_id,
        } => {
            let resumed = mailbox::resume_held_for_recipient(
                &mut inner.state.mailbox,
                &recipient_session_id,
                ts,
            );
            if resumed > 0 {
                inner.mark_dirty();
            }
            ok_json(json!({ "resumed_count": resumed }))
        }
        MailboxAction::FlushWakeups { force_all } => {
            let nodes_ref = &inner.state.nodes;
            let flushed = mailbox::drain_ready_wakeup_batches(
                &mut inner.state.pending_wakeups,
                &mut inner.state.mailbox,
                |pid| nodes_ref.get(pid).map(|n| n.capabilities.clone()),
                ts,
                force_all,
            );
            if !flushed.is_empty() {
                TeamControlPlane::emit_flushed_wakeups(inner, &flushed, ts, &plane.ws_hub);
                inner.mark_dirty();
            }
            ok_json(json!({ "flushed": flushed }))
        }
    }
}

#[derive(Debug, Deserialize)]
#[serde(tag = "action", rename_all = "snake_case")]
enum SubscriptionAction {
    Subscribe {
        subscriber_session_id: String,
        target_session_id: String,
        #[serde(default = "default_bound")]
        bound_to_parent: bool,
    },
    Unsubscribe {
        subscriber_session_id: String,
        target_session_id: String,
    },
    WaitingOn {
        session_id: String,
    },
}

fn default_bound() -> bool {
    true
}

async fn handle_subscriptions(
    State(plane): State<TeamControlPlane>,
    Json(req): Json<SubscriptionAction>,
) -> Response {
    let ts = now_ms();
    let mut guard = plane.inner.lock().unwrap_or_else(|e| e.into_inner());
    let inner = &mut *guard;

    match req {
        SubscriptionAction::Subscribe {
            subscriber_session_id,
            target_session_id,
            bound_to_parent,
        } => match graph::add_subscription(
            &mut inner.state.subscriptions,
            subscriber_session_id,
            target_session_id,
            bound_to_parent,
            ts,
        ) {
            Ok(edge) => {
                inner.mark_dirty();
                ok_json(json!({ "subscription": edge }))
            }
            Err(err) => err_json(StatusCode::BAD_REQUEST, err),
        },
        SubscriptionAction::Unsubscribe {
            subscriber_session_id,
            target_session_id,
        } => {
            let removed = graph::remove_subscription(
                &mut inner.state.subscriptions,
                &subscriber_session_id,
                &target_session_id,
            );
            if removed {
                inner.mark_dirty();
            }
            ok_json(json!({ "removed": removed }))
        }
        SubscriptionAction::WaitingOn { session_id } => {
            let summary = graph::compute_waiting_on(
                &session_id,
                &inner.state.nodes,
                &inner.state.subscriptions,
                &inner.state.mailbox,
            );
            ok_json(json!({ "waiting_on": summary }))
        }
    }
}

#[derive(Debug, Deserialize)]
#[serde(tag = "action", rename_all = "snake_case")]
enum TaskAction {
    Upsert {
        task_id: String,
        root_session_id: String,
        title: String,
        #[serde(default)]
        description: String,
        #[serde(default = "default_task_pending")]
        status: TaskStatus,
        #[serde(default)]
        priority: i32,
        assigned_session_id: Option<String>,
        #[serde(default)]
        depends_on: Vec<String>,
        parent_task_id: Option<String>,
        handoff_context: Option<String>,
    },
    Transition {
        task_id: String,
        status: TaskStatus,
        assigned_session_id: Option<String>,
    },
    Ready {
        root_session_id: Option<String>,
    },
    List {
        root_session_id: Option<String>,
    },
}

fn default_task_pending() -> TaskStatus {
    TaskStatus::Pending
}

async fn handle_tasks(
    State(plane): State<TeamControlPlane>,
    Json(req): Json<TaskAction>,
) -> Response {
    let ts = now_ms();
    let mut guard = plane.inner.lock().unwrap_or_else(|e| e.into_inner());
    let inner = &mut *guard;

    match req {
        TaskAction::Upsert {
            task_id,
            root_session_id,
            title,
            description,
            status,
            priority,
            assigned_session_id,
            depends_on,
            parent_task_id,
            handoff_context,
        } => {
            let created_at_ms = inner
                .state
                .tasks
                .get(&task_id)
                .map(|t| t.created_at_ms)
                .unwrap_or(ts);
            let node = TaskDagNode {
                task_id,
                root_session_id: root_session_id.clone(),
                title,
                description,
                status,
                priority,
                assigned_session_id,
                depends_on,
                parent_task_id,
                handoff_context,
                created_at_ms,
                updated_at_ms: ts,
            };
            match graph::upsert_task(&mut inner.state.tasks, node) {
                Ok(saved) => {
                    inner.mark_dirty();
                    let ev = inner.events.emit(
                        "task_upserted",
                        Some(root_session_id),
                        serde_json::to_value(&saved).unwrap_or(Value::Null),
                        ts,
                        Some(&plane.ws_hub),
                    );
                    ok_json(json!({
                        "epoch": ev.epoch,
                        "seq": ev.seq,
                        "task": saved,
                    }))
                }
                Err(err) => err_json(StatusCode::BAD_REQUEST, err),
            }
        }
        TaskAction::Transition {
            task_id,
            status,
            assigned_session_id,
        } => {
            let Some(task) = inner.state.tasks.get_mut(&task_id) else {
                return err_json(StatusCode::NOT_FOUND, format!("Task not found: {task_id}"));
            };
            task.status = status;
            if assigned_session_id.is_some() {
                task.assigned_session_id = assigned_session_id;
            }
            task.updated_at_ms = ts;
            let saved = task.clone();
            inner.mark_dirty();
            let ready = graph::ready_tasks(&inner.state.tasks, Some(&saved.root_session_id));
            let ev = inner.events.emit(
                "task_transitioned",
                Some(saved.root_session_id.clone()),
                json!({
                    "task": saved,
                    "newly_ready_count": ready.len(),
                }),
                ts,
                Some(&plane.ws_hub),
            );
            ok_json(json!({
                "epoch": ev.epoch,
                "seq": ev.seq,
                "task": saved,
                "ready_tasks": ready,
            }))
        }
        TaskAction::Ready { root_session_id } => {
            let ready = graph::ready_tasks(
                &inner.state.tasks,
                root_session_id
                    .as_deref()
                    .map(str::trim)
                    .filter(|s| !s.is_empty()),
            );
            ok_json(json!({ "tasks": ready }))
        }
        TaskAction::List { root_session_id } => {
            let filter = root_session_id
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty());
            let list: Vec<&TaskDagNode> = inner
                .state
                .tasks
                .values()
                .filter(|t| match filter {
                    Some(r) => t.root_session_id == r,
                    None => true,
                })
                .collect();
            ok_json(json!({ "tasks": list }))
        }
    }
}

#[derive(Debug, Deserialize)]
#[serde(tag = "action", rename_all = "snake_case")]
enum CheckpointAction {
    Record {
        session_id: String,
        checkpoint_id: String,
        workspace: String,
        #[serde(default)]
        turn: u32,
        label: Option<String>,
    },
    List {
        session_id: String,
    },
}

async fn handle_checkpoints(
    State(plane): State<TeamControlPlane>,
    Json(req): Json<CheckpointAction>,
) -> Response {
    let ts = now_ms();
    let mut guard = plane.inner.lock().unwrap_or_else(|e| e.into_inner());
    let inner = &mut *guard;

    match req {
        CheckpointAction::Record {
            session_id,
            checkpoint_id,
            workspace,
            turn,
            label,
        } => {
            if checkpoint_id.trim().is_empty() || workspace.trim().is_empty() {
                return err_json(
                    StatusCode::BAD_REQUEST,
                    "checkpoint_id and workspace are required",
                );
            }
            let Some(node) = inner.state.nodes.get_mut(&session_id) else {
                return err_json(StatusCode::NOT_FOUND, format!("Session not found: {session_id}"));
            };
            let cp = TeamCheckpointRef {
                checkpoint_id,
                workspace,
                turn,
                label,
                created_at_ms: ts,
            };
            node.checkpoints.push(cp.clone());
            node.updated_at_ms = ts;
            let root_id = node.root_session_id.clone();
            inner.mark_dirty();
            let ev = inner.events.emit(
                "node_checkpoint_recorded",
                Some(root_id),
                json!({ "session_id": session_id, "checkpoint": cp }),
                ts,
                Some(&plane.ws_hub),
            );
            ok_json(json!({
                "epoch": ev.epoch,
                "seq": ev.seq,
                "checkpoint": cp,
            }))
        }
        CheckpointAction::List { session_id } => {
            let Some(node) = inner.state.nodes.get(&session_id) else {
                return err_json(StatusCode::NOT_FOUND, format!("Session not found: {session_id}"));
            };
            ok_json(json!({ "checkpoints": node.checkpoints }))
        }
    }
}

#[cfg(test)]
mod tests;

// ---------------------------------------------------------------------------
// Group Chat Rooms (/api/local/team/control/rooms)
// ---------------------------------------------------------------------------

#[derive(Debug, Deserialize)]
#[serde(tag = "action", rename_all = "snake_case")]
enum RoomAction {
    Upsert {
        room_id: String,
        #[serde(default)]
        title: String,
        #[serde(default)]
        mode: TeamRoomMode,
        #[serde(default)]
        routing_policy: RoomRoutingPolicy,
        #[serde(default)]
        max_auto_rounds: Option<u32>,
        #[serde(default)]
        members: Vec<TeamRoomMember>,
    },
    PostMessage {
        room_id: String,
        #[serde(default)]
        message_id: Option<String>,
        sender_id: String,
        #[serde(default)]
        sender_name: String,
        #[serde(default)]
        sender_kind: String,
        content: String,
        #[serde(default)]
        mentions: Vec<String>,
        #[serde(default)]
        reply_to: Option<String>,
        #[serde(default)]
        round_index: u32,
    },
    SetSpeaker {
        room_id: String,
        #[serde(default)]
        active_speaker_id: Option<String>,
    },
    UpdateMemberCursor {
        room_id: String,
        member_id: String,
        #[serde(default)]
        session_id: Option<String>,
        #[serde(default)]
        last_seen_seq: Option<u64>,
        #[serde(default)]
        muted: Option<bool>,
    },
    ClearMessages {
        room_id: String,
    },
    Delete {
        room_id: String,
    },
}

async fn handle_rooms(
    State(plane): State<TeamControlPlane>,
    Json(req): Json<RoomAction>,
) -> Response {
    let now = now_ms();
    let mut guard = plane.inner.lock().unwrap_or_else(|e| e.into_inner());
    let ws = Some(&plane.ws_hub);

    match req {
        RoomAction::Upsert {
            room_id,
            title,
            mode,
            routing_policy,
            max_auto_rounds,
            members,
        } => {
            let room_id = room_id.trim().to_owned();
            if room_id.is_empty() {
                return err_json(StatusCode::BAD_REQUEST, "room_id is required");
            }
            let clamped_rounds = max_auto_rounds
                .unwrap_or(DEFAULT_ROOM_MAX_AUTO_ROUNDS)
                .clamp(1, 20);

            let prev = guard.state.rooms.get(&room_id).cloned();
            let prev_members: std::collections::HashMap<String, TeamRoomMember> = prev
                .as_ref()
                .map(|r| {
                    r.members
                        .iter()
                        .map(|m| (m.member_id.clone(), m.clone()))
                        .collect()
                })
                .unwrap_or_default();

            let merged_members: Vec<TeamRoomMember> = members
                .into_iter()
                .filter(|m| !m.member_id.trim().is_empty())
                .map(|mut m| {
                    m.member_id = m.member_id.trim().to_owned();
                    if let Some(old) = prev_members.get(&m.member_id) {
                        if m.session_id.is_none() {
                            m.session_id = old.session_id.clone();
                        }
                        if m.last_seen_seq == 0 {
                            m.last_seen_seq = old.last_seen_seq;
                        }
                    }
                    m
                })
                .collect();

            let record = TeamRoomRecord {
                room_id: room_id.clone(),
                title: title.trim().to_owned(),
                mode,
                routing_policy,
                max_auto_rounds: clamped_rounds,
                members: merged_members,
                active_speaker_id: prev.as_ref().and_then(|r| r.active_speaker_id.clone()),
                next_message_seq: prev.as_ref().map(|r| r.next_message_seq).unwrap_or(0),
                created_at_ms: prev.as_ref().map(|r| r.created_at_ms).unwrap_or(now),
                updated_at_ms: now,
            };

            guard.state.rooms.insert(room_id.clone(), record.clone());
            guard.mark_dirty();
            guard.events.emit(
                "room_updated",
                Some(room_id),
                json!({ "room": &record }),
                now,
                ws,
            );
            ok_json(json!({ "room": record }))
        }
        RoomAction::PostMessage {
            room_id,
            message_id,
            sender_id,
            sender_name,
            sender_kind,
            content,
            mentions,
            reply_to,
            round_index,
        } => {
            let room_id = room_id.trim().to_owned();
            let sender_id = sender_id.trim().to_owned();
            let trimmed_content = content.trim().to_owned();
            if room_id.is_empty() || sender_id.is_empty() || trimmed_content.is_empty() {
                return err_json(
                    StatusCode::BAD_REQUEST,
                    "room_id, sender_id, and content are required",
                );
            }
            let room = guard
                .state
                .rooms
                .entry(room_id.clone())
                .or_insert_with(|| TeamRoomRecord {
                    room_id: room_id.clone(),
                    title: String::new(),
                    mode: TeamRoomMode::GroupChat,
                    routing_policy: RoomRoutingPolicy::RoundRobin,
                    max_auto_rounds: DEFAULT_ROOM_MAX_AUTO_ROUNDS,
                    members: Vec::new(),
                    active_speaker_id: None,
                    next_message_seq: 0,
                    created_at_ms: now,
                    updated_at_ms: now,
                });
            room.next_message_seq = room.next_message_seq.saturating_add(1);
            let room_seq = room.next_message_seq;
            room.updated_at_ms = now;

            let msg_id = message_id
                .map(|s| s.trim().to_owned())
                .filter(|s| !s.is_empty())
                .unwrap_or_else(|| format!("rm-{}-{}-{}", room_id, room_seq, now));

            let message = TeamRoomMessage {
                message_id: msg_id,
                room_id: room_id.clone(),
                room_seq,
                sender_id,
                sender_name: sender_name.trim().to_owned(),
                sender_kind: sender_kind.trim().to_owned(),
                content: trimmed_content,
                mentions,
                reply_to: reply_to.map(|s| s.trim().to_owned()).filter(|s| !s.is_empty()),
                round_index,
                created_at_ms: now,
            };

            guard.state.room_messages.push(message.clone());
            // Cap persisted message history per room to MAX_ROOM_MESSAGES_PER_ROOM.
            let room_msg_count = guard
                .state
                .room_messages
                .iter()
                .filter(|m| m.room_id == room_id)
                .count();
            if room_msg_count > MAX_ROOM_MESSAGES_PER_ROOM {
                let mut to_drop = room_msg_count - MAX_ROOM_MESSAGES_PER_ROOM;
                guard.state.room_messages.retain(|m| {
                    if m.room_id == room_id && to_drop > 0 {
                        to_drop -= 1;
                        false
                    } else {
                        true
                    }
                });
            }

            guard.mark_dirty();
            guard.events.emit(
                "room_message_posted",
                Some(room_id),
                json!({ "message": &message }),
                now,
                ws,
            );
            ok_json(json!({ "message": message }))
        }
        RoomAction::SetSpeaker {
            room_id,
            active_speaker_id,
        } => {
            let room_id = room_id.trim().to_owned();
            let Some(room) = guard.state.rooms.get_mut(&room_id) else {
                return err_json(StatusCode::NOT_FOUND, "room not found");
            };
            room.active_speaker_id = active_speaker_id
                .map(|s| s.trim().to_owned())
                .filter(|s| !s.is_empty());
            room.updated_at_ms = now;
            let updated = room.clone();
            guard.mark_dirty();
            guard.events.emit(
                "room_updated",
                Some(room_id),
                json!({ "room": &updated }),
                now,
                ws,
            );
            ok_json(json!({ "room": updated }))
        }
        RoomAction::UpdateMemberCursor {
            room_id,
            member_id,
            session_id,
            last_seen_seq,
            muted,
        } => {
            let room_id = room_id.trim().to_owned();
            let member_id = member_id.trim();
            let Some(room) = guard.state.rooms.get_mut(&room_id) else {
                return err_json(StatusCode::NOT_FOUND, "room not found");
            };
            let Some(member) = room.members.iter_mut().find(|m| m.member_id == member_id) else {
                return err_json(StatusCode::NOT_FOUND, "member not found");
            };
            if let Some(sid) = session_id {
                let trimmed = sid.trim();
                member.session_id = if trimmed.is_empty() {
                    None
                } else {
                    Some(trimmed.to_owned())
                };
            }
            if let Some(seq) = last_seen_seq {
                member.last_seen_seq = member.last_seen_seq.max(seq);
            }
            if let Some(m) = muted {
                member.muted = m;
            }
            room.updated_at_ms = now;
            let updated = room.clone();
            guard.mark_dirty();
            guard.events.emit(
                "room_updated",
                Some(room_id),
                json!({ "room": &updated }),
                now,
                ws,
            );
            ok_json(json!({ "room": updated }))
        }
        RoomAction::ClearMessages { room_id } => {
            let room_id = room_id.trim().to_owned();
            guard.state.room_messages.retain(|m| m.room_id != room_id);
            let updated = if let Some(room) = guard.state.rooms.get_mut(&room_id) {
                for m in &mut room.members {
                    m.last_seen_seq = 0;
                    m.session_id = None;
                }
                room.active_speaker_id = None;
                room.updated_at_ms = now;
                Some(room.clone())
            } else {
                None
            };
            guard.mark_dirty();
            guard.events.emit(
                "room_updated",
                Some(room_id.clone()),
                json!({ "room_id": &room_id, "cleared": true }),
                now,
                ws,
            );
            ok_json(json!({ "room": updated }))
        }
        RoomAction::Delete { room_id } => {
            let room_id = room_id.trim().to_owned();
            let removed = guard.state.rooms.remove(&room_id).is_some();
            guard.state.room_messages.retain(|m| m.room_id != room_id);
            guard.mark_dirty();
            guard.events.emit(
                "room_deleted",
                Some(room_id.clone()),
                json!({ "room_id": &room_id }),
                now,
                ws,
            );
            ok_json(json!({ "deleted": removed }))
        }
    }
}
