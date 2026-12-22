pub(crate) mod confirmed;
pub mod diff;
pub mod ingestion;
pub mod metrics;
pub mod projection;
pub mod types;
mod step_details;

use crate::services::ws_hub::WsHub;
use crate::trajectory::metrics::{
    derive_run_state, update_context_window_state, update_session_usage_summary,
};
use crate::trajectory::projection::{project_steps_from, project_steps_to_messages};
use crate::trajectory::ingestion::is_user_input_step;
use crate::trajectory::types::{
    AgentRunSnapshot, CascadeRunStatus, ContextWindowState, ExecutorTerminationReason,
    ProjectedMessage, RawAgentStateUpdate, RawStep, SessionUsageSnapshot,
};
use axum::extract::{DefaultBodyLimit, Query, State};
use axum::http::{HeaderMap, StatusCode};
use crate::services::storage::{ENV_HEADER, resolve_profile};
use axum::routing::{get, post};
use axum::{Json, Router};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::collections::{BTreeMap, HashMap, HashSet};
use std::sync::Arc;
use tokio::sync::RwLock;

pub const CAPABILITY: &str = "trajectory-engine-v1";

const MAX_SESSIONS: usize = 64;
const MAX_ACTIVE_STEPS_PER_SESSION: usize = 4_096;
const MAX_BODY_BYTES: usize = 16 * 1024 * 1024;

fn now_ms() -> i64 {
    chrono::Utc::now().timestamp_millis()
}

#[derive(Default)]
struct SessionState {
    conversation_id: String,
    trajectory_id: String,
    revision: u64,
    last_access_seq: u64,
    had_active_run: bool,
    status: CascadeRunStatus,
    termination: ExecutorTerminationReason,
    active_steps: BTreeMap<i32, RawStep>,
    step_hooks: BTreeMap<i32, Value>,
    user_responded_steps: HashSet<i32>,
    seen_compacted_steps: HashSet<i32>,
    last_estimated_after_compaction: bool,
    turn_cost_by_key: BTreeMap<String, f64>,
    session_cost_usd: Option<f64>,
    context_state: ContextWindowState,
    run_state: AgentRunSnapshot,
    session_usage: SessionUsageSnapshot,
    messages: Vec<ProjectedMessage>,
}

impl SessionState {
    fn new(conversation_id: String) -> Self {
        Self {
            conversation_id: conversation_id.clone(),
            session_usage: SessionUsageSnapshot {
                conversation_id,
                source: "unknown".to_string(),
                ..Default::default()
            },
            ..Default::default()
        }
    }

    fn apply_update(&mut self, update: RawAgentStateUpdate, now: i64) {
        if !update.trajectory_id.trim().is_empty() {
            self.trajectory_id = update.trajectory_id;
        }
        if !matches!(update.status, CascadeRunStatus::Unspecified | CascadeRunStatus::Unknown) {
            self.status = update.status;
        }
        let mut dirty_step = None;
        let mut rebuild = !update.turn_cost_by_key.is_empty();
        if matches!(
            update.status,
            CascadeRunStatus::Running | CascadeRunStatus::Busy | CascadeRunStatus::Canceling
        ) {
            self.had_active_run = true;
        }

        if let Some(main) = update.main_trajectory_update {
            if let Some(su) = main.steps_update {
                let mut next_index = self.active_steps.last_key_value()
                    .map_or(0, |(&index, _)| index.saturating_add(1));
                for (pos, step) in su.steps.into_iter().enumerate() {
                    let idx = su
                        .indices
                        .get(pos)
                        .copied()
                        .or(step.step_index)
                        .unwrap_or(next_index);
                    next_index = next_index.max(idx.saturating_add(1));
                    dirty_step = Some(dirty_step.map_or(idx, |previous: i32| previous.min(idx)));
                    self.active_steps.insert(idx, step);
                }
            }
            if let Some(em) = main.executor_metadatas_update {
                if let Some(last) = em.executor_metadatas.last() {
                    if last.termination_reason != ExecutorTerminationReason::Unspecified {
                        self.termination = last.termination_reason;
                    }
                }
            }
        }

        for (k, v) in update.step_hooks {
            dirty_step = Some(dirty_step.map_or(k, |previous| previous.min(k)));
            self.step_hooks.insert(k, v);
        }
        for (k, v) in update.turn_cost_by_key {
            self.turn_cost_by_key.insert(k, v);
        }
        if let Some(cost) = update.session_cost_usd.filter(|c| *c > 0.0) {
            self.session_cost_usd = Some(cost);
        }

        // Enforce bounded step map size
        while self.active_steps.len() > MAX_ACTIVE_STEPS_PER_SESSION {
            if let Some(&first_key) = self.active_steps.keys().next() {
                rebuild = true;
                self.active_steps.remove(&first_key);
                self.step_hooks.remove(&first_key);
                self.user_responded_steps.remove(&first_key);
                self.seen_compacted_steps.remove(&first_key);
            } else {
                break;
            }
        }

        let is_running = matches!(self.status, CascadeRunStatus::Running | CascadeRunStatus::Busy);
        update_context_window_state(
            &mut self.context_state,
            &mut self.seen_compacted_steps,
            &mut self.last_estimated_after_compaction,
            &self.active_steps,
            update.context_window_usage.as_ref(),
            update.compaction_info.as_ref(),
            is_running,
            now,
        );

        let turn_id = if !self.trajectory_id.is_empty() {
            Some(self.trajectory_id.clone())
        } else {
            Some(self.conversation_id.clone())
        };
        self.run_state = derive_run_state(
            &self.run_state,
            self.status,
            self.termination,
            &self.active_steps,
            &self.user_responded_steps,
            self.context_state.is_compacting,
            self.had_active_run,
            turn_id,
            now,
        );

        let tail_start = if rebuild {
            i32::MIN
        } else {
            let before = dirty_step.unwrap_or(i32::MAX);
            self.active_steps.range(..before).rev()
                .find(|(_, step)| is_user_input_step(step))
                .map_or(i32::MIN, |(&index, _)| index)
        };
        self.messages.retain(|message| message.end_step_index < tail_start);
        let assistant_offset = self.messages.iter().filter(|message| message.role == "assistant").count();
        self.messages.extend(project_steps_from(
            &self.conversation_id,
            self.active_steps.range(tail_start..).map(|(&index, step)| (index, step)),
            &self.step_hooks,
            &self.user_responded_steps,
            &self.turn_cost_by_key,
            is_running,
            self.run_state.is_waiting_interaction,
            assistant_offset,
        ));

        self.session_usage = update_session_usage_summary(
            &self.conversation_id,
            &self.messages,
            self.session_cost_usd,
            now,
        );
        self.revision = self.revision.saturating_add(1);
    }
}

#[derive(Default)]
struct StoreInner {
    sessions: HashMap<(String, String), SessionState>,
    access_seq: u64,
}

impl StoreInner {
    fn touch_or_create(&mut self, profile: &str, conv_id: &str) -> &mut SessionState {
        let key = (profile.to_owned(), conv_id.to_owned());
        self.access_seq = self.access_seq.saturating_add(1);
        let seq = self.access_seq;
        if !self.sessions.contains_key(&key) {
            if self.sessions.len() >= MAX_SESSIONS {
                if let Some(evict_key) = self
                    .sessions
                    .iter()
                    .min_by_key(|(_, s)| s.last_access_seq)
                    .map(|(k, _)| k.clone())
                {
                    self.sessions.remove(&evict_key);
                }
            }
            self.sessions
                .insert(key.clone(), SessionState::new(conv_id.to_string()));
        }
        let s = self.sessions.get_mut(&key).expect("session just inserted");
        s.last_access_seq = seq;
        s
    }
}

#[derive(Clone)]
pub struct TrajectoryStore {
    inner: Arc<RwLock<StoreInner>>,
    ws_hub: WsHub,
}

impl TrajectoryStore {
    pub fn new(ws_hub: WsHub) -> Self {
        Self {
            inner: Arc::new(RwLock::new(StoreInner::default())),
            ws_hub,
        }
    }

    pub fn routes<S: Clone + Send + Sync + 'static>(self) -> Router<S> {
        confirmed::routes().merge(Router::new()
            .route("/api/trajectory/ingest", post(handle_ingest))
            .route("/api/trajectory/project", post(handle_project))
            .route("/api/trajectory/get", get(handle_get))
            .route("/api/trajectory/metrics", get(handle_metrics))
            .route("/api/trajectory/reset", post(handle_reset))
            .layer(DefaultBodyLimit::max(MAX_BODY_BYTES))
            .with_state(self))
    }
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct IngestRequest {
    #[serde(default)]
    profile: Option<String>,
    conversation_id: String,
    update: RawAgentStateUpdate,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct ProjectRequest {
    #[serde(default)]
    conversation_id: Option<String>,
    #[serde(default)]
    steps: Vec<RawStep>,
    #[serde(default)]
    step_hooks: BTreeMap<i32, Value>,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct ConvQuery {
    conversation_id: String,
    #[serde(default)]
    profile: Option<String>,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct ResetRequest {
    #[serde(default)]
    profile: Option<String>,
    conversation_id: String,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
struct IngestResponse {
    success: bool,
    conversation_id: String,
    revision: u64,
    run_state: AgentRunSnapshot,
    context_state: ContextWindowState,
    session_usage: SessionUsageSnapshot,
    message_count: usize,
    messages: Vec<ProjectedMessage>,
}

fn trajectory_profile(headers: &HeaderMap, explicit: Option<&str>) -> std::io::Result<String> {
    let profile = resolve_profile(headers)?;
    let Some(explicit) = explicit.map(str::trim).filter(|value| !value.is_empty()) else {
        return Ok(profile);
    };
    let mut declared = HeaderMap::new();
    declared.insert(ENV_HEADER, explicit.parse().map_err(std::io::Error::other)?);
    let declared_profile = resolve_profile(&declared)?;
    if headers.contains_key(ENV_HEADER) && profile != declared_profile {
        return Err(std::io::Error::new(std::io::ErrorKind::InvalidInput, "trajectory profile mismatch"));
    }
    Ok(declared_profile)
}

fn bad_profile() -> (StatusCode, Json<Value>) {
    (StatusCode::BAD_REQUEST, Json(json!({ "success": false, "error": "invalid trajectory profile" })))
}

async fn handle_ingest(
    State(store): State<TrajectoryStore>,
    headers: HeaderMap,
    Json(req): Json<IngestRequest>,
) -> (StatusCode, Json<Value>) {
    let conv_id = req.conversation_id.trim().to_string();
    if conv_id.is_empty() || conv_id.len() > 256 {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({ "success": false, "error": "invalid conversationId" })),
        );
    }
    let Ok(profile) = trajectory_profile(&headers, req.profile.as_deref()) else {
        return bad_profile();
    };

    let (resp, prev_phase) = {
        let mut guard = store.inner.write().await;
        let session = guard.touch_or_create(&profile, &conv_id);
        let prev_phase = session.run_state.phase;
        session.apply_update(req.update, now_ms());
        let resp = IngestResponse {
            success: true,
            conversation_id: conv_id.clone(),
            revision: session.revision,
            run_state: session.run_state.clone(),
            context_state: session.context_state.clone(),
            session_usage: session.session_usage.clone(),
            message_count: session.messages.len(),
            messages: session.messages.clone(),
        };
        (resp, prev_phase)
    };

    store.ws_hub.broadcast_v1(
        &profile,
        "TrajectoryUpdated",
        &json!({
            "conversationId": resp.conversation_id,
            "revision": resp.revision,
            "messageCount": resp.message_count,
        }),
    );
    if resp.run_state.phase != prev_phase {
        store.ws_hub.broadcast_v1(
            &profile,
            "RunStateChanged",
            &json!({
                "conversationId": resp.conversation_id,
                "revision": resp.revision,
                "runState": resp.run_state,
            }),
        );
    }

    (StatusCode::OK, Json(json!(resp)))
}

async fn handle_project(Json(req): Json<ProjectRequest>) -> (StatusCode, Json<Value>) {
    let conv_id = req
        .conversation_id
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .unwrap_or("stateless");
    let mut map = BTreeMap::new();
    for (idx, step) in req.steps.into_iter().enumerate() {
        let key = step.step_index.unwrap_or(idx as i32);
        map.insert(key, step);
    }
    let messages = project_steps_to_messages(
        conv_id,
        &map,
        &req.step_hooks,
        &HashSet::new(),
        &BTreeMap::new(),
        false,
        false,
    );
    (
        StatusCode::OK,
        Json(json!({
            "success": true,
            "conversationId": conv_id,
            "messages": messages,
        })),
    )
}

async fn handle_get(
    State(store): State<TrajectoryStore>,
    headers: HeaderMap,
    Query(q): Query<ConvQuery>,
) -> (StatusCode, Json<Value>) {
    let Ok(profile) = trajectory_profile(&headers, q.profile.as_deref()) else {
        return bad_profile();
    };
    let guard = store.inner.read().await;
    let Some(session) = guard.sessions.get(&(profile, q.conversation_id.trim().to_owned())) else {
        return (
            StatusCode::NOT_FOUND,
            Json(json!({ "success": false, "error": "conversation not found" })),
        );
    };
    (
        StatusCode::OK,
        Json(json!({
            "success": true,
            "conversationId": session.conversation_id,
            "revision": session.revision,
            "messages": session.messages,
            "runState": session.run_state,
            "contextState": session.context_state,
            "sessionUsage": session.session_usage,
        })),
    )
}

async fn handle_metrics(
    State(store): State<TrajectoryStore>,
    headers: HeaderMap,
    Query(q): Query<ConvQuery>,
) -> (StatusCode, Json<Value>) {
    let Ok(profile) = trajectory_profile(&headers, q.profile.as_deref()) else {
        return bad_profile();
    };
    let guard = store.inner.read().await;
    let Some(session) = guard.sessions.get(&(profile, q.conversation_id.trim().to_owned())) else {
        return (
            StatusCode::NOT_FOUND,
            Json(json!({ "success": false, "error": "conversation not found" })),
        );
    };
    (
        StatusCode::OK,
        Json(json!({
            "success": true,
            "conversationId": session.conversation_id,
            "revision": session.revision,
            "runState": session.run_state,
            "contextState": session.context_state,
            "sessionUsage": session.session_usage,
        })),
    )
}

async fn handle_reset(
    State(store): State<TrajectoryStore>,
    headers: HeaderMap,
    Json(req): Json<ResetRequest>,
) -> (StatusCode, Json<Value>) {
    let conv_id = req.conversation_id.trim().to_string();
    if conv_id.is_empty() || conv_id.len() > 256 {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({ "success": false, "error": "invalid conversationId" })),
        );
    }
    let Ok(profile) = trajectory_profile(&headers, req.profile.as_deref()) else {
        return bad_profile();
    };

    let revision = {
        let mut guard = store.inner.write().await;
        let key = (profile.clone(), conv_id.clone());
        let next_rev = guard
            .sessions
            .get(&key)
            .map(|s| s.revision.saturating_add(1))
            .unwrap_or(1);
        let mut fresh = SessionState::new(conv_id.clone());
        fresh.revision = next_rev;
        guard.sessions.insert(key, fresh);
        next_rev
    };

    store.ws_hub.broadcast_v1(
        &profile,
        "TrajectoryReset",
        &json!({
            "conversationId": conv_id,
            "revision": revision,
        }),
    );

    (
        StatusCode::OK,
        Json(json!({
            "success": true,
            "conversationId": conv_id,
            "revision": revision,
        })),
    )
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::trajectory::types::{RawMainTrajectoryUpdate, RawPlannerResponse, RawStepsUpdate};

    #[tokio::test]
    async fn lru_eviction_and_ingest_revision_bump() {
        let store = TrajectoryStore::new(WsHub::new());
        let update = RawAgentStateUpdate {
            conversation_id: "c1".to_string(),
            status: CascadeRunStatus::Idle,
            main_trajectory_update: Some(RawMainTrajectoryUpdate {
                steps_update: Some(RawStepsUpdate {
                    indices: vec![0],
                    steps: vec![RawStep {
                        step_type: "CORTEX_STEP_TYPE_PLANNER_RESPONSE".to_string(),
                        planner_response: Some(RawPlannerResponse {
                            response: "done".to_string(),
                            ..Default::default()
                        }),
                        ..Default::default()
                    }],
                    total_length: 1,
                }),
                ..Default::default()
            }),
            ..Default::default()
        };

        let (status, Json(body)) = handle_ingest(
            State(store.clone()),
            HeaderMap::new(),
            Json(IngestRequest {
                profile: None,
                conversation_id: "c1".to_string(),
                update,
            }),
        )
        .await;
        assert_eq!(status, StatusCode::OK);
        assert_eq!(body["revision"].as_u64(), Some(1));
        assert_eq!(body["messageCount"].as_u64(), Some(1));

        let (reset_status, Json(reset_body)) = handle_reset(
            State(store),
            HeaderMap::new(),
            Json(ResetRequest {
                profile: None,
                conversation_id: "c1".to_string(),
            }),
        )
        .await;
        assert_eq!(reset_status, StatusCode::OK);
        assert_eq!(reset_body["revision"].as_u64(), Some(2));
    }
}
