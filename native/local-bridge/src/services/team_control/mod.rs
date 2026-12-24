//! Headless Rust Team Control Plane & Lifecycle Manager.
//!
//! Owns durable team tree state, crash-safe atomic persistence, Paseo-grade
//! durable mailbox with Stop-hold & 2s/10s wakeup coalescing, WaitingOn
//! dependency graph with loop suppression, cycle-checked Task DAG, per-node
//! shadow-git checkpoint refs, and monotonic `{epoch, seq}` cursor replay.

pub mod events;
mod roles;
mod role_templates;
pub(crate) use group_files::run_group_files_tool;
pub(crate) use roles::run_roles_tool;
pub mod graph;
pub mod mailbox;
pub mod model;
mod dispatch;
mod admission;
mod nodes;
mod rooms;
mod group_files;
mod chat_routing;
mod chat_context;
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
    ControlHealthSnapshot, DeliveryMode, MailboxStatus, PersistedControlState, RecoveryStats,
    TaskDagNode, TaskStatus, TeamCheckpointRef, TeamNodeRecord, TeamNodeStatus,
    TeamProviderCapabilities, WakeupNotice, clip_summary,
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
    save_lock: Arc<Mutex<()>>,
    session_runtime: Arc<std::sync::RwLock<Option<crate::session_runtime::SessionRuntime>>>,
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
            save_lock: Arc::new(Mutex::new(())),
            session_runtime: Arc::new(std::sync::RwLock::new(None)),
        }
    }

    pub(crate) fn host_work_reader(&self)->Arc<dyn Fn()->bool+Send+Sync>{let inner=self.inner.clone();Arc::new(move||{let Ok(inner)=inner.try_lock() else{return true};let state=&inner.state;state.nodes.values().any(|n|!n.status.is_terminal()&&n.status!=TeamNodeStatus::Idle)||state.mailbox.iter().any(|m|matches!(m.status,MailboxStatus::Queued|MailboxStatus::Held))||state.attempts.values().any(|a|matches!(a.state.as_str(),"reserved"|"uncertain"))||!graph::ready_tasks(&state.tasks,None).is_empty()})}
    pub(crate) fn workspace_lease_reader(&self)->Arc<dyn Fn(Option<&str>,&str)->bool+Send+Sync>{let inner=self.inner.clone();Arc::new(move|runtime_id,path|{let inner=inner.lock().unwrap_or_else(|e|e.into_inner());let state=&inner.state;let matches_runtime=|owner:Option<&str>|!owner.zip(runtime_id).is_some_and(|(a,b)|a!=b);let inside=|cwd:&str|std::path::Path::new(cwd).starts_with(std::path::Path::new(path));state.nodes.values().any(|n|!n.status.is_terminal()&&matches_runtime(n.native_owner.as_ref().and_then(|o|o.runtime_id.as_deref()))&&n.worktree_path.as_deref().is_some_and(inside))||state.attempts.values().any(|a|matches!(a.state.as_str(),"reserved"|"uncertain")&&matches_runtime(state.roots.get(&a.root).map(|r|r.runtime_id.as_str()))&&a.workspace_path.as_deref().is_none_or(inside))})}
    pub(crate) fn attach_session_runtime(&self, runtime: crate::session_runtime::SessionRuntime) {
        *self.session_runtime.write().unwrap_or_else(|e| e.into_inner()) = Some(runtime);
    }

    pub(crate) fn session_runtime(&self) -> Option<crate::session_runtime::SessionRuntime> {
        self.session_runtime.read().unwrap_or_else(|e| e.into_inner()).clone()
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
                        let _=tokio::task::spawn_blocking(move||{nodes::reconcile_native_turns(&p);p.tick_supervisor(now_ms())}).await;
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
            let _save_guard = self.save_lock.lock().unwrap_or_else(|e| e.into_inner());
            let already_saved = {
                let guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
                captured_gen <= guard.saved_gen
            };
            if !already_saved {
                self.store.save(&state_snapshot)?;
                let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
                guard.saved_gen = guard.saved_gen.max(captured_gen);
            }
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

    // Caller holds save_lock -> inner, with an exact pre-mutation snapshot. Never publish a decision before disk confirms it.
    fn persist_locked_mutation(&self,inner:&mut ControlInner,before:PersistedControlState,ts:u64)->std::io::Result<()> {
        inner.state.updated_at_ms=ts;
        if let Err(error)=self.store.save(&inner.state){inner.state=before;return Err(error)}
        inner.mark_dirty();inner.saved_gen=inner.dirty_gen;Ok(())
    }

    pub fn routes<S: Clone + Send + Sync + 'static>(&self) -> Router<S> {
        Router::new()
            .route("/api/local/team/control/health", get(handle_health))
            .route("/api/local/team/control/snapshot", get(handle_snapshot))
            .route("/api/local/team/control/events", get(handle_events))
            .route("/api/local/team/control/nodes", post(nodes::handle_nodes))
            .route("/api/local/team/control/dispatch", post(dispatch::handle_dispatch))
            .route("/api/local/team/control/admission",post(admission::handle))
            .route("/api/local/team/control/roles", post(roles::handle))
            .route("/api/local/team/control/mailbox", post(handle_mailbox))
            .route(
                "/api/local/team/control/subscriptions",
                post(handle_subscriptions),
            )
            .route("/api/local/team/control/tasks", post(handle_tasks))
            .route("/api/local/team/control/group-files", post(group_files::handle))
            .route(
                "/api/local/team/control/checkpoints",
                post(handle_checkpoints),
            )
            .route("/api/local/team/control/rooms", post(rooms::handle_rooms))
            .route("/api/local/team/control/rooms/chat-routing", post(chat_routing::handle))
            .route("/api/local/team/control/rooms/chat-context",
                post(chat_context::handle).layer(axum::extract::DefaultBodyLimit::max(8 * 1024 * 1024)))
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

    let room_configs: Vec<&model::RoomConfigRecord> = guard
        .state
        .room_configs
        .values()
        .filter(|r| match root_filter {
            Some(root) => r.root_session_id == root,
            None => true,
        })
        .collect();
    let mut room_messages: std::collections::BTreeMap<String, Vec<model::RoomMessageRecord>> =
        std::collections::BTreeMap::new();
    for (root, msgs) in &guard.state.room_messages {
        if root_filter.is_none() || root_filter == Some(root.as_str()) {
            room_messages.insert(root.clone(), msgs.clone());
        }
    }
    let member_read_cursors: std::collections::BTreeMap<String, u64> = guard
        .state
        .member_read_cursors
        .iter()
        .filter(|(k, _)| match root_filter {
            Some(root) => k.starts_with(&format!("{root}:")),
            None => true,
        })
        .map(|(k, v)| (k.clone(), *v))
        .collect();

    let root_receipt_scopes:std::collections::BTreeMap<_,_>=guard.state.roots.iter().filter(|(id,_)|root_filter.is_none()||root_filter==Some(id.as_str())).map(|(id,scope)|(id,&scope.receipt_scope)).collect();
    ok_json(json!({
        "epoch": guard.events.epoch(),
        "seq": guard.events.seq(),
        "nodes": nodes,
        "root_receipt_scopes":root_receipt_scopes,
        "mailbox": mailbox,
        "pending_wakeups": pending_wakeups,
        "subscriptions": subscriptions,
        "tasks": tasks,
        "room_configs": room_configs,
        "room_messages": room_messages,
        "member_read_cursors": member_read_cursors,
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
enum MailboxAction {
    Enqueue {
        recipient_session_id: String,
        sender_session_id: String,
        #[serde(default)]
        mode: DeliveryMode,
        body: String,
        #[serde(default)]
        from_subscription: bool,
        #[serde(default)]
        recorded_delivery: bool,
        source_turn: Option<u32>,
    },
    Claim {
        recipient_session_id: String,
    },
    Ack {
        message_id: String,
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

async fn handle_mailbox(
    State(plane): State<TeamControlPlane>,
    Json(req): Json<MailboxAction>,
) -> Response {
    let ts = now_ms();
    // The claim becomes externally visible only after the existing atomic Team store commits it.
    let _save_guard=plane.save_lock.lock().unwrap_or_else(|e|e.into_inner());
    let mut guard = plane.inner.lock().unwrap_or_else(|e| e.into_inner());
    let inner = &mut *guard;
    let before=inner.state.clone();
    macro_rules! commit {() => { if let Err(err)=plane.persist_locked_mutation(inner,before,ts){return err_json(StatusCode::INTERNAL_SERVER_ERROR,format!("Team mailbox persistence failed: {err}"));} }}

    match req {
        MailboxAction::Enqueue {
            recipient_session_id,
            sender_session_id,
            mode,
            body,
            from_subscription,
            recorded_delivery,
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
            if recorded_delivery && from_subscription {return err_json(StatusCode::BAD_REQUEST,"A native accepted receipt cannot be a queued wakeup");}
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
            let enqueued = if recorded_delivery {Ok(mailbox::record_delivered(&mut inner.state.mailbox,recipient_session_id,sender_session_id,mode,body,source_turn,ts))} else {mailbox::enqueue_message(
                &mut inner.state.mailbox,
                recipient_session_id,
                sender_session_id,
                mode,
                caps.as_ref(),
                body,
                from_subscription,
                source_turn,
                ts,
            )};
            match enqueued {
                Ok(res) => {
                    commit!();
                    let ev = inner.events.emit(
                        if recorded_delivery {"mailbox_delivery_recorded"} else {"mailbox_enqueued"},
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
            if claimed.is_some() {commit!();}
            ok_json(json!({ "message": claimed }))
        }
        MailboxAction::Ack {
            message_id,
            delivered,
        } => match mailbox::resolve_dispatching(&mut inner.state.mailbox, &message_id, delivered, ts)
        {
            Some(msg) => {
                commit!();
                let root_id=inner.state.nodes.get(&msg.recipient_session_id).map(|n|n.root_session_id.clone());
                inner.events.emit(if delivered {"mailbox_delivered"} else {"mailbox_uncertain"},root_id,serde_json::to_value(&msg).unwrap_or(Value::Null),ts,Some(&plane.ws_hub));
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
            if held > 0 {commit!();}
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
            if resumed > 0 {commit!();}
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
                commit!();
                TeamControlPlane::emit_flushed_wakeups(inner, &flushed, ts, &plane.ws_hub);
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
