use super::compiler::{deliver_working_memory, finalize_curated_packet, prepare_candidate_pool, role_allows_author_memory, verify_packet_isolation};
use super::model::*;
use super::store::{JsonlGraphStore, MemoryStore};
use crate::services::mcp_protocol::negotiate_mcp_protocol_version;
use axum::{
    extract::{Path as AxumPath, Query, State},
    http::{HeaderMap, Method, StatusCode},
    response::{IntoResponse, Response},
    routing::{any, post},
    Json, Router,
};
use serde::Deserialize;
use serde_json::{json, Value};
use std::collections::HashMap;
use std::path::{Component, Path, PathBuf};
use std::sync::{Arc, RwLock};

#[derive(Clone)]
pub struct NovelMemoryState {
    pub projects_dir: PathBuf,
    pub home_dir: Option<PathBuf>,
    stores: Arc<RwLock<HashMap<PathBuf, Arc<JsonlGraphStore>>>>,
}

impl NovelMemoryState {
    pub fn new(projects_dir: PathBuf) -> Self {
        Self {
            projects_dir,
            home_dir: None,
            stores: Arc::new(RwLock::new(HashMap::new())),
        }
    }

    pub fn with_home(projects_dir: PathBuf, home_dir: PathBuf) -> Self {
        Self {
            projects_dir,
            home_dir: Some(home_dir),
            stores: Arc::new(RwLock::new(HashMap::new())),
        }
    }

    pub fn recall_author_memory(&self, project_root: &Path, cue: &CompileCue) -> String {
        if !role_allows_author_memory(&cue.role) {
            return String::new();
        }
        let Some(home) = self.home_dir.as_deref() else {
            return String::new();
        };
        let query = if cue.scene_goal.trim().is_empty() {
            cue.focus_entities.join(" ")
        } else {
            cue.scene_goal.clone()
        };
        let project_str = project_root.to_string_lossy();
        let mut blocks: Vec<String> = Vec::new();
        for ns in [Some("dot"), None] {
            if let Some(raw) = crate::services::mcp_memory::recall_memory_text_with_namespace(
                home,
                ns,
                Some(&project_str),
                &query,
            ) {
                let t = raw.trim();
                if !t.is_empty() && !blocks.iter().any(|existing| existing == t) {
                    blocks.push(t.to_owned());
                }
            }
        }
        if blocks.is_empty() {
            String::new()
        } else {
            blocks.join("\n\n").chars().take(1200).collect()
        }
    }

    pub fn resolve_store(
        &self,
        project_path: Option<&str>,
        project: Option<&str>,
    ) -> Result<Arc<JsonlGraphStore>, String> {
        let root = self.resolve_project_root(project_path, project)?;
        if let Ok(guard) = self.stores.read() {
            if let Some(existing) = guard.get(&root) {
                return Ok(existing.clone());
            }
        }
        let opened = Arc::new(JsonlGraphStore::open(&root)?);
        if let Ok(mut guard) = self.stores.write() {
            let max_stores = if crate::bootstrap::android().is_some() { 4 } else { 16 };
            while guard.len() >= max_stores {
                let victim = guard
                    .iter()
                    .find(|(k, v)| *k != &root && Arc::strong_count(v) == 1)
                    .or_else(|| guard.iter().find(|(k, _)| *k != &root))
                    .map(|(k, _)| k.clone());
                let Some(victim) = victim else { break };
                guard.remove(&victim);
            }
            guard.insert(root, opened.clone());
        }
        Ok(opened)
    }

    fn resolve_project_root(
        &self,
        project_path: Option<&str>,
        project: Option<&str>,
    ) -> Result<PathBuf, String> {
        if let Some(raw_path) = project_path.map(str::trim).filter(|s| !s.is_empty()) {
            let candidate = PathBuf::from(raw_path);
            if !candidate.is_absolute() {
                return Err("project_path must be an absolute path".to_owned());
            }
            if candidate
                .components()
                .any(|c| matches!(c, Component::ParentDir))
            {
                return Err("project_path cannot contain '..'".to_owned());
            }
            if !candidate.is_dir() {
                return Err(format!("project_path does not exist or is not a directory: '{raw_path}'"));
            }
            return Ok(candidate);
        }

        if let Some(proj_name) = project.map(str::trim).filter(|s| !s.is_empty()) {
            let p = Path::new(proj_name);
            if p.is_absolute()
                || p.components()
                    .any(|c| !matches!(c, Component::Normal(_)))
            {
                return Err(format!("invalid project name: '{proj_name}'"));
            }
            return Ok(self.projects_dir.join(proj_name));
        }

        Err("either 'project_path' or 'project' is required".to_owned())
    }
}

#[allow(dead_code)]
pub fn routes<S>(projects_dir: PathBuf) -> Router<S>
where
    S: Clone + Send + Sync + 'static,
{
    let state = NovelMemoryState::new(projects_dir);
    Router::new()
        .route("/api/mcp/novel-memory", post(novel_memory_mcp))
        .route("/api/novel-memory/{*route}", any(novel_memory_http))
        .with_state(state)
}

pub fn routes_with_home<S>(projects_dir: PathBuf, home_dir: PathBuf) -> Router<S>
where
    S: Clone + Send + Sync + 'static,
{
    let state = NovelMemoryState::with_home(projects_dir, home_dir);
    Router::new()
        .route("/api/mcp/novel-memory", post(novel_memory_mcp))
        .route("/api/novel-memory/{*route}", any(novel_memory_http))
        .with_state(state)
}

#[derive(Deserialize, Default)]
pub struct ProjectQuery {
    project_path: Option<String>,
    project: Option<String>,
    status: Option<String>,
    node_id: Option<String>,
    manifest_id: Option<String>,
    kind: Option<String>,
    character_id: Option<String>,
    entity_id: Option<String>,
    up_to_story_seq: Option<u64>,
    only_open: Option<bool>,
    limit: Option<usize>,
}

pub async fn novel_memory_http(
    State(state): State<NovelMemoryState>,
    AxumPath(route): AxumPath<String>,
    method: Method,
    Query(query): Query<ProjectQuery>,
    body: axum::body::Bytes,
) -> Response {
    let route_clean = route.trim_matches('/').to_owned();
    let body_json: Value = if body.is_empty() {
        json!({})
    } else {
        match serde_json::from_slice(&body) {
            Ok(v) => v,
            Err(e) => {
                return (
                    StatusCode::BAD_REQUEST,
                    Json(json!({ "ok": false, "error": format!("invalid json body: {e}") })),
                )
                    .into_response();
            }
        }
    };

    let outcome = tokio::task::spawn_blocking(move || {
        dispatch_http(&state, &method, &route_clean, &query, &body_json)
    })
    .await;

    match outcome {
        Ok(Ok(val)) => (StatusCode::OK, Json(json!({ "ok": true, "data": val }))).into_response(),
        Ok(Err((code, msg))) => (code, Json(json!({ "ok": false, "error": msg }))).into_response(),
        Err(e) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(json!({ "ok": false, "error": format!("worker error: {e}") })),
        )
            .into_response(),
    }
}

fn dispatch_http(
    state: &NovelMemoryState,
    method: &Method,
    route: &str,
    query: &ProjectQuery,
    body: &Value,
) -> Result<Value, (StatusCode, String)> {
    let project_path = body
        .get("project_path")
        .and_then(Value::as_str)
        .or(query.project_path.as_deref());
    let project = body
        .get("project")
        .and_then(Value::as_str)
        .or(query.project.as_deref());

    let store = state
        .resolve_store(project_path, project)
        .map_err(|e| (StatusCode::BAD_REQUEST, e))?;

    match (method, route) {
        (&Method::GET, "stats") => {
            let stats = store.stats().map_err(internal_err)?;
            Ok(serde_json::to_value(stats).map_err(ser_err)?)
        }
        (&Method::GET, "candidates") => {
            let status_filter = match query.status.as_deref().map(str::trim) {
                Some("pending") => Some(CandidateStatus::Pending),
                Some("committed") => Some(CandidateStatus::Committed),
                Some("rejected") => Some(CandidateStatus::Rejected),
                None | Some("") => None,
                Some(other) => {
                    return Err((
                        StatusCode::BAD_REQUEST,
                        format!("invalid candidate status filter: '{other}'"),
                    ));
                }
            };
            let list = store.list_candidates(status_filter).map_err(internal_err)?;
            Ok(serde_json::to_value(list).map_err(ser_err)?)
        }
        (&Method::GET, "opportunities") => {
            let list = store.list_opportunities().map_err(internal_err)?;
            Ok(serde_json::to_value(list).map_err(ser_err)?)
        }
        (&Method::GET, "trace") => {
            let node_id = query
                .node_id
                .as_deref()
                .filter(|s| !s.trim().is_empty())
                .ok_or_else(|| (StatusCode::BAD_REQUEST, "node_id is required".to_owned()))?;
            let report = store.trace_node(node_id).map_err(not_found_or_bad)?;
            Ok(serde_json::to_value(report).map_err(ser_err)?)
        }
        (&Method::GET, "manifest") => {
            let manifest_id = query
                .manifest_id
                .as_deref()
                .filter(|s| !s.trim().is_empty())
                .ok_or_else(|| (StatusCode::BAD_REQUEST, "manifest_id is required".to_owned()))?;
            let manifest = store.load_manifest(manifest_id).map_err(not_found_or_bad)?;
            Ok(serde_json::to_value(manifest.model_view()).map_err(ser_err)?)
        }
        (&Method::POST, "compile") => {
            let cue: CompileCue = parse_cue(body)?;
            let project_root = state
                .resolve_project_root(project_path, project)
                .map_err(|e| (StatusCode::BAD_REQUEST, e))?;
            let author_mem = state.recall_author_memory(&project_root, &cue);
            let res = deliver_working_memory(store.as_ref(), cue, author_mem).map_err(bad_req)?;
            Ok(serde_json::to_value(res).map_err(ser_err)?)
        }
        (&Method::POST, "propose-delta") => {
            let proposal: StateDeltaProposal = parse_proposal(body)?;
            let cand = store.propose_delta(proposal).map_err(bad_req)?;
            Ok(serde_json::to_value(cand).map_err(ser_err)?)
        }
        (&Method::POST, "propose-opportunity") => {
            let proposal: EmergentOpportunityProposal = parse_opportunity(body)?;
            let opp = store.propose_opportunity(proposal).map_err(bad_req)?;
            Ok(serde_json::to_value(opp).map_err(ser_err)?)
        }
        (&Method::POST, "commit") => {
            let cid = req_str(body, "candidate_id")?;
            let note = body.get("review_note").and_then(Value::as_str).map(str::to_owned);
            let committed = store
                .commit_candidate(cid, note)
                .map_err(|e| (StatusCode::CONFLICT, e))?;
            Ok(serde_json::to_value(committed).map_err(ser_err)?)
        }
        (&Method::POST, "reject") => {
            let cid = req_str(body, "candidate_id")?;
            let note = body.get("review_note").and_then(Value::as_str).map(str::to_owned);
            let rejected = store
                .reject_candidate(cid, note)
                .map_err(|e| (StatusCode::CONFLICT, e))?;
            Ok(serde_json::to_value(rejected).map_err(ser_err)?)
        }
        (&Method::POST, "mark-stale") => {
            let file_path = req_str(body, "file_path")?;
            let new_sha = body.get("new_content_sha256").and_then(Value::as_str);
            let reason = body
                .get("reason")
                .and_then(Value::as_str)
                .unwrap_or("source_changed");
            let res = store
                .mark_stale(file_path, new_sha, reason)
                .map_err(internal_err)?;
            Ok(serde_json::to_value(res).map_err(ser_err)?)
        }
        (&Method::POST, "stage-anchor") => {
            let label = req_str(body, "label")?;
            let up_to_story_seq = body
                .get("up_to_story_seq")
                .and_then(Value::as_u64)
                .ok_or_else(|| (StatusCode::BAD_REQUEST, "up_to_story_seq is required".to_owned()))?;
            let narrative_summary = body
                .get("narrative_summary")
                .and_then(Value::as_str)
                .map(str::to_owned);
            let anchor = store
                .create_stage_anchor(label, up_to_story_seq, narrative_summary)
                .map_err(internal_err)?;
            Ok(serde_json::to_value(anchor).map_err(ser_err)?)
        }
        (&Method::POST, "prepare-candidates") => {
            let cue: CompileCue = parse_cue(body)?;
            let pool_char_budget = body
                .get("pool_char_budget")
                .and_then(Value::as_u64)
                .map(|v| v as usize);
            let story_package_id = body
                .get("story_package_id")
                .and_then(Value::as_str)
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(str::to_owned);
            let project_root = state
                .resolve_project_root(project_path, project)
                .map_err(|e| (StatusCode::BAD_REQUEST, e))?;
            let author_mem = state.recall_author_memory(&project_root, &cue);
            let pool = prepare_candidate_pool(
                store.as_ref(),
                cue,
                pool_char_budget,
                story_package_id,
                author_mem,
            )
            .map_err(internal_err)?;
            Ok(serde_json::to_value(pool).map_err(ser_err)?)
        }
        (&Method::POST, "finalize-packet") => {
            let req: FinalizePacketRequest = parse_finalize(body)?;
            let res = finalize_curated_packet(store.as_ref(), req).map_err(bad_req)?;
            Ok(serde_json::to_value(res).map_err(ser_err)?)
        }
        (&Method::GET, "artifacts") => {
            let kind_filter = parse_artifact_kind(query.kind.as_deref())?;
            let list = store
                .list_workspace_artifacts(kind_filter)
                .map_err(internal_err)?;
            Ok(serde_json::to_value(list).map_err(ser_err)?)
        }
        (&Method::POST, "artifacts") => {
            let proposal: WorkspaceArtifactProposal = parse_artifact(body)?;
            let art = store.record_workspace_artifact(proposal).map_err(bad_req)?;
            Ok(serde_json::to_value(art).map_err(ser_err)?)
        }
        (&Method::POST, "approve-artifact") => {
            let aid = req_str(body, "artifact_id")?;
            let note = body
                .get("approval_note")
                .and_then(Value::as_str)
                .map(str::to_owned);
            let art = store
                .approve_workspace_artifact(aid, note)
                .map_err(|e| (StatusCode::CONFLICT, e))?;
            Ok(serde_json::to_value(art).map_err(ser_err)?)
        }
        (&Method::POST, "close-artifact") => {
            let aid = req_str(body, "artifact_id")?;
            let target_status = parse_close_status(body.get("status").and_then(Value::as_str))?;
            let note = body.get("note").and_then(Value::as_str).map(str::to_owned);
            let art = store
                .close_workspace_artifact(aid, target_status, note)
                .map_err(not_found_or_bad)?;
            Ok(serde_json::to_value(art).map_err(ser_err)?)
        }
        (&Method::POST, "sync-prose") => {
            let file_path = req_str(body, "file_path")?;
            let story_seq = body
                .get("story_seq")
                .and_then(Value::as_u64)
                .ok_or_else(|| (StatusCode::BAD_REQUEST, "story_seq is required".to_owned()))?;
            let chapter_label = body.get("chapter_label").and_then(Value::as_str);
            let producer_role = body
                .get("producer_role")
                .and_then(Value::as_str)
                .unwrap_or("novel-memory-keeper");
            let project_root = state
                .resolve_project_root(project_path, project)
                .map_err(|e| (StatusCode::BAD_REQUEST, e))?;
            let report = store
                .sync_prose_file(&project_root, file_path, story_seq, chapter_label, producer_role)
                .map_err(bad_req)?;
            Ok(serde_json::to_value(report).map_err(ser_err)?)
        }
        (&Method::GET, "inbox") => {
            let inbox = store.memory_inbox().map_err(internal_err)?;
            Ok(serde_json::to_value(inbox).map_err(ser_err)?)
        }
        (&Method::POST, "query-evidence") => {
            let req = parse_evidence_query(body)?;
            let report = store.query_evidence(req).map_err(bad_req)?;
            Ok(serde_json::to_value(report).map_err(ser_err)?)
        }
        (&Method::POST, "verify-isolation") => {
            let manifest_id = req_str(body, "manifest_id")?;
            let canaries = parse_canary_list(body);
            let report = verify_packet_isolation(store.as_ref(), manifest_id, &canaries)
                .map_err(not_found_or_bad)?;
            Ok(serde_json::to_value(report).map_err(ser_err)?)
        }
        (&Method::POST, "foreshadowing") => {
            let update = parse_foreshadowing_update(body)?;
            let thread = store.record_foreshadowing(update).map_err(bad_req)?;
            Ok(serde_json::to_value(thread).map_err(ser_err)?)
        }
        (&Method::GET, "foreshadowing") => {
            let q = ForeshadowingQuery {
                status: parse_foreshadowing_status(query.status.as_deref())?,
                kind: parse_open_thread_kind(query.kind.as_deref())?,
                entity_id: query.entity_id.clone(),
                up_to_story_seq: query.up_to_story_seq,
                only_open: query.only_open.unwrap_or(false),
            };
            let list = store.list_foreshadowing(q).map_err(internal_err)?;
            Ok(serde_json::to_value(list).map_err(ser_err)?)
        }
        (&Method::POST, "character-state") => {
            let update = parse_character_state_update(body)?;
            let res = store.update_character_state(update).map_err(bad_req)?;
            Ok(serde_json::to_value(res).map_err(ser_err)?)
        }
        (&Method::GET, "character-trajectory") => {
            let char_id = query
                .character_id
                .as_deref()
                .filter(|s| !s.trim().is_empty())
                .ok_or_else(|| (StatusCode::BAD_REQUEST, "character_id is required".to_owned()))?;
            let report = store
                .character_trajectory(char_id, query.up_to_story_seq, query.limit.unwrap_or(10))
                .map_err(bad_req)?;
            Ok(serde_json::to_value(report).map_err(ser_err)?)
        }
        _ => Err((
            StatusCode::NOT_FOUND,
            format!("unknown novel-memory route: {} /api/novel-memory/{route}", method),
        )),
    }
}

// ============================================================================
// MCP JSON-RPC Endpoint: POST /api/mcp/novel-memory
// ============================================================================

pub const NOVEL_ROLE_HEADER: &str = "x-agclio-novel-role";

pub async fn novel_memory_mcp(
    State(state): State<NovelMemoryState>,
    headers: HeaderMap,
    Json(req): Json<Value>,
) -> Response {
    let method = req.get("method").and_then(Value::as_str).unwrap_or("");
    let id = req.get("id").cloned();

    if headers.contains_key(axum::http::header::ORIGIN) {
        return mcp_http_err(
            StatusCode::FORBIDDEN,
            id.unwrap_or(Value::Null),
            -32001,
            "Browser origins are not accepted",
        );
    }
    if let Some(host_val) = headers.get(axum::http::header::HOST) {
        if !host_val.to_str().is_ok_and(crate::auth::is_loopback_host) {
            return mcp_http_err(
                StatusCode::FORBIDDEN,
                id.unwrap_or(Value::Null),
                -32001,
                "Non-loopback Host header is not accepted",
            );
        }
    }

    if id.is_none() || method.starts_with("notifications/") {
        return StatusCode::ACCEPTED.into_response();
    }
    let id = id.unwrap_or(Value::Null);
    let protocol_version = negotiate_mcp_protocol_version(&req, &headers);

    match method {
        "initialize" => (
            StatusCode::OK,
            [("mcp-protocol-version", protocol_version)],
            Json(json!({
                "jsonrpc": "2.0",
                "id": id,
                "result": {
                    "protocolVersion": protocol_version,
                    "capabilities": { "tools": {} },
                    "serverInfo": { "name": "agclio-novel-memory", "version": "1.0.0" },
                    "instructions": "Long-form novel memory engine with epistemic isolation, dual-exit candidate governance, deterministic working-memory compilation, and ContextManifest auditing."
                }
            })),
        )
            .into_response(),
        "ping" => mcp_json_ok(id, json!({})),
        "tools/list" => mcp_json_ok(id, mcp_tools_schema()),
        "tools/call" => {
            let params = req.get("params").cloned().unwrap_or_else(|| json!({}));
            let tool_name = params
                .get("name")
                .and_then(Value::as_str)
                .unwrap_or("")
                .to_owned();
            let args = params
                .get("arguments")
                .cloned()
                .unwrap_or_else(|| json!({}));

            let locked_role = headers
                .get(NOVEL_ROLE_HEADER)
                .and_then(|v| v.to_str().ok())
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(str::to_owned);
            let outcome = tokio::task::spawn_blocking(move || {
                execute_mcp_tool(&state, &tool_name, &args, locked_role.as_deref())
            })
            .await;

            match outcome {
                Ok(Ok(val)) => {
                    let text = serde_json::to_string_pretty(&val).unwrap_or_else(|_| "{}".to_owned());
                    mcp_tool_result(id, text, false)
                }
                Ok(Err(msg)) => mcp_tool_result(id, msg, true),
                Err(e) => mcp_tool_result(id, format!("internal worker error: {e}"), true),
            }
        }
        _ => mcp_http_err(
            StatusCode::OK,
            id,
            -32601,
            &format!("Method not found: {method}"),
        ),
    }
}

fn authorize_mcp_tool(tool_name: &str, locked_role: Option<&str>) -> Result<(), String> {
    let Some(raw_role) = locked_role.map(str::trim).filter(|s| !s.is_empty()) else {
        return Ok(());
    };
    let role = raw_role.to_lowercase();
    let allowed = match role.as_str() {
        "author" | "owner" | "admin" => true,
        "novel-memory-keeper" | "memory-keeper" | "memory_keeper" | "continuity" | "editor" => {
            matches!(
                tool_name,
                "novel_memory_compile"
                    | "novel_memory_prepare_candidates"
                    | "novel_memory_finalize_packet"
                    | "novel_memory_propose_delta"
                    | "novel_memory_propose_opportunity"
                    | "novel_memory_trace"
                    | "novel_memory_inspect_manifest"
                    | "novel_memory_mark_stale"
                    | "novel_memory_stage_anchor"
                    | "novel_memory_record_artifact"
                    | "novel_memory_list_artifacts"
                    | "novel_memory_close_artifact"
                    | "novel_memory_sync_prose_file"
                    | "novel_memory_inbox"
                    | "novel_memory_query_evidence"
                    | "novel_memory_verify_isolation"
                    | "novel_memory_record_foreshadowing"
                    | "novel_memory_list_foreshadowing"
                    | "novel_memory_update_character_state"
                    | "novel_memory_character_trajectory"
            )
        }
        "novel-upstream-lead" | "upstream" | "planner" | "architect" | "director" => {
            matches!(
                tool_name,
                "novel_memory_compile"
                    | "novel_memory_propose_delta"
                    | "novel_memory_propose_opportunity"
                    | "novel_memory_trace"
                    | "novel_memory_inspect_manifest"
                    | "novel_memory_record_artifact"
                    | "novel_memory_list_artifacts"
                    | "novel_memory_close_artifact"
                    | "novel_memory_inbox"
                    | "novel_memory_query_evidence"
                    | "novel_memory_verify_isolation"
                    | "novel_memory_list_foreshadowing"
                    | "novel_memory_character_trajectory"
            )
        }
        "novel-downstream-lead" | "downstream" => {
            matches!(
                tool_name,
                "novel_memory_compile"
                    | "novel_memory_propose_delta"
                    | "novel_memory_propose_opportunity"
                    | "novel_memory_trace"
                    | "novel_memory_inspect_manifest"
                    | "novel_memory_record_artifact"
                    | "novel_memory_list_artifacts"
                    | "novel_memory_list_foreshadowing"
                    | "novel_memory_character_trajectory"
            )
        }
        _ => {
            // Writers, blind readers, reviewers, and unknown roles may ONLY receive
            // role-locked compiled packets (no raw node tracing or upstream workspace artifacts).
            matches!(tool_name, "novel_memory_compile")
        }
    };
    if allowed {
        Ok(())
    } else {
        Err(format!(
            "role '{raw_role}' is not authorized to invoke '{tool_name}'; author approval or designated curator role is required"
        ))
    }
}

fn execute_mcp_tool(
    state: &NovelMemoryState,
    tool_name: &str,
    args: &Value,
    locked_role: Option<&str>,
) -> Result<Value, String> {
    authorize_mcp_tool(tool_name, locked_role)?;
    let project_path = args.get("project_path").and_then(Value::as_str);
    let project = args.get("project").and_then(Value::as_str);
    let store = state.resolve_store(project_path, project)?;

    match tool_name {
        "novel_memory_compile" => {
            let mut cue = parse_cue(args).map_err(|(_, m)| m)?;
            if let Some(role) = locked_role {
                cue.role = role.to_owned();
            }
            let project_root = state.resolve_project_root(project_path, project)?;
            let author_mem = state.recall_author_memory(&project_root, &cue);
            let res = deliver_working_memory(store.as_ref(), cue, author_mem)?;
            serde_json::to_value(res).map_err(|e| e.to_string())
        }
        "novel_memory_propose_delta" => {
            let mut proposal = parse_proposal(args).map_err(|(_, m)| m)?;
            if let Some(role) = locked_role {
                proposal.proposer_role = role.to_owned();
            }
            let cand = store.propose_delta(proposal)?;
            serde_json::to_value(cand).map_err(|e| e.to_string())
        }
        "novel_memory_propose_opportunity" => {
            let mut proposal = parse_opportunity(args).map_err(|(_, m)| m)?;
            if let Some(role) = locked_role {
                proposal.proposer_role = role.to_owned();
            }
            let opp = store.propose_opportunity(proposal)?;
            serde_json::to_value(opp).map_err(|e| e.to_string())
        }
        "novel_memory_commit" => {
            let cid = req_str(args, "candidate_id").map_err(|(_, m)| m)?;
            let note = args.get("review_note").and_then(Value::as_str).map(str::to_owned);
            let committed = store.commit_candidate(cid, note)?;
            serde_json::to_value(committed).map_err(|e| e.to_string())
        }
        "novel_memory_reject" => {
            let cid = req_str(args, "candidate_id").map_err(|(_, m)| m)?;
            let note = args.get("review_note").and_then(Value::as_str).map(str::to_owned);
            let rejected = store.reject_candidate(cid, note)?;
            serde_json::to_value(rejected).map_err(|e| e.to_string())
        }
        "novel_memory_trace" => {
            let node_id = req_str(args, "node_id").map_err(|(_, m)| m)?;
            let report = store.trace_node(node_id)?;
            serde_json::to_value(report).map_err(|e| e.to_string())
        }
        "novel_memory_inspect_manifest" => {
            let manifest_id = req_str(args, "manifest_id").map_err(|(_, m)| m)?;
            let manifest = store.load_manifest(manifest_id)?;
            serde_json::to_value(manifest.model_view()).map_err(|e| e.to_string())
        }
        "novel_memory_mark_stale" => {
            let file_path = req_str(args, "file_path").map_err(|(_, m)| m)?;
            let new_sha = args.get("new_content_sha256").and_then(Value::as_str);
            let reason = args
                .get("reason")
                .and_then(Value::as_str)
                .unwrap_or("source_changed");
            let res = store.mark_stale(file_path, new_sha, reason)?;
            serde_json::to_value(res).map_err(|e| e.to_string())
        }
        "novel_memory_stage_anchor" => {
            let label = req_str(args, "label").map_err(|(_, m)| m)?;
            let up_to_story_seq = args
                .get("up_to_story_seq")
                .and_then(Value::as_u64)
                .ok_or_else(|| "up_to_story_seq is required".to_owned())?;
            let narrative_summary = args
                .get("narrative_summary")
                .and_then(Value::as_str)
                .map(str::to_owned);
            let anchor = store.create_stage_anchor(label, up_to_story_seq, narrative_summary)?;
            serde_json::to_value(anchor).map_err(|e| e.to_string())
        }
        "novel_memory_prepare_candidates" => {
            let cue = parse_cue(args).map_err(|(_, m)| m)?;
            let pool_char_budget = args
                .get("pool_char_budget")
                .and_then(Value::as_u64)
                .map(|v| v as usize);
            let story_package_id = args
                .get("story_package_id")
                .and_then(Value::as_str)
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(str::to_owned);
            let project_root = state.resolve_project_root(project_path, project)?;
            let author_mem = state.recall_author_memory(&project_root, &cue);
            let pool = prepare_candidate_pool(
                store.as_ref(),
                cue,
                pool_char_budget,
                story_package_id,
                author_mem,
            )?;
            serde_json::to_value(pool).map_err(|e| e.to_string())
        }
        "novel_memory_finalize_packet" => {
            let mut req = parse_finalize(args).map_err(|(_, m)| m)?;
            if let Some(role) = locked_role {
                req.curator_role = role.to_owned();
            }
            let res = finalize_curated_packet(store.as_ref(), req)?;
            serde_json::to_value(res).map_err(|e| e.to_string())
        }
        "novel_memory_record_artifact" => {
            let mut proposal = parse_artifact(args).map_err(|(_, m)| m)?;
            if let Some(role) = locked_role {
                proposal.producer_role = role.to_owned();
            }
            let art = store.record_workspace_artifact(proposal)?;
            serde_json::to_value(art).map_err(|e| e.to_string())
        }
        "novel_memory_approve_artifact" => {
            let aid = req_str(args, "artifact_id").map_err(|(_, m)| m)?;
            let note = args
                .get("approval_note")
                .and_then(Value::as_str)
                .map(str::to_owned);
            let art = store.approve_workspace_artifact(aid, note)?;
            serde_json::to_value(art).map_err(|e| e.to_string())
        }
        "novel_memory_list_artifacts" => {
            let kind_filter = parse_artifact_kind(args.get("kind").and_then(Value::as_str))
                .map_err(|(_, m)| m)?;
            let list = store.list_workspace_artifacts(kind_filter)?;
            serde_json::to_value(list).map_err(|e| e.to_string())
        }
        "novel_memory_close_artifact" => {
            let aid = req_str(args, "artifact_id").map_err(|(_, m)| m)?;
            let target_status = parse_close_status(args.get("status").and_then(Value::as_str))
                .map_err(|(_, m)| m)?;
            let note = args.get("note").and_then(Value::as_str).map(str::to_owned);
            let art = store.close_workspace_artifact(aid, target_status, note)?;
            serde_json::to_value(art).map_err(|e| e.to_string())
        }
        "novel_memory_sync_prose_file" => {
            let file_path = req_str(args, "file_path").map_err(|(_, m)| m)?;
            let story_seq = args
                .get("story_seq")
                .and_then(Value::as_u64)
                .ok_or_else(|| "story_seq is required".to_owned())?;
            let chapter_label = args.get("chapter_label").and_then(Value::as_str);
            let producer_role = locked_role
                .or_else(|| args.get("producer_role").and_then(Value::as_str))
                .unwrap_or("novel-memory-keeper");
            let project_root = state.resolve_project_root(project_path, project)?;
            let report = store.sync_prose_file(
                &project_root,
                file_path,
                story_seq,
                chapter_label,
                producer_role,
            )?;
            serde_json::to_value(report).map_err(|e| e.to_string())
        }
        "novel_memory_inbox" => {
            let inbox = store.memory_inbox()?;
            serde_json::to_value(inbox).map_err(|e| e.to_string())
        }
        "novel_memory_query_evidence" => {
            let req = parse_evidence_query(args).map_err(|(_, m)| m)?;
            let report = store.query_evidence(req)?;
            serde_json::to_value(report).map_err(|e| e.to_string())
        }
        "novel_memory_verify_isolation" => {
            let manifest_id = req_str(args, "manifest_id").map_err(|(_, m)| m)?;
            let canaries = parse_canary_list(args);
            let report = verify_packet_isolation(store.as_ref(), manifest_id, &canaries)?;
            serde_json::to_value(report).map_err(|e| e.to_string())
        }
        "novel_memory_record_foreshadowing" => {
            let update = parse_foreshadowing_update(args).map_err(|(_, m)| m)?;
            let thread = store.record_foreshadowing(update)?;
            serde_json::to_value(thread).map_err(|e| e.to_string())
        }
        "novel_memory_list_foreshadowing" => {
            let q = parse_foreshadowing_query(args).map_err(|(_, m)| m)?;
            let list = store.list_foreshadowing(q)?;
            serde_json::to_value(list).map_err(|e| e.to_string())
        }
        "novel_memory_update_character_state" => {
            let update = parse_character_state_update(args).map_err(|(_, m)| m)?;
            let res = store.update_character_state(update)?;
            serde_json::to_value(res).map_err(|e| e.to_string())
        }
        "novel_memory_character_trajectory" => {
            let char_id = req_str(args, "character_id").map_err(|(_, m)| m)?;
            let up_to = args.get("up_to_story_seq").and_then(Value::as_u64);
            let limit = args.get("limit").and_then(Value::as_u64).unwrap_or(10) as usize;
            let report = store.character_trajectory(char_id, up_to, limit)?;
            serde_json::to_value(report).map_err(|e| e.to_string())
        }
        _ => Err(format!("unknown tool: {tool_name}")),
    }
}

fn mcp_tools_schema() -> Value {
    let mut schema = json!({
        "tools": [
            {
                "name": "novel_memory_compile",
                "description": "Compile a narrow, role- and story_seq-isolated WorkingSetPacket and persist an auditable ContextManifest.",
                "inputSchema": {
                    "type": "object",
                    "properties": {
                        "project": { "type": "string" },
                        "project_path": { "type": "string" },
                        "role": { "type": "string" },
                        "story_seq": { "type": "integer" },
                        "focus_entities": { "type": "array", "items": { "type": "string" } },
                        "scene_goal": { "type": "string" },
                        "char_budget": { "type": "integer" },
                        "observer_character_id": { "type": "string" },
                        "allowed_epistemic_layers": { "type": "array", "items": { "type": "string" } }
                    },
                    "required": ["role", "story_seq"]
                }
            },
            {
                "name": "novel_memory_propose_delta",
                "description": "Exit A: Propose a StateDeltaCandidate into isolated candidate storage with deterministic continuity pre-checks.",
                "inputSchema": {
                    "type": "object",
                    "properties": {
                        "project": { "type": "string" },
                        "project_path": { "type": "string" },
                        "title": { "type": "string" },
                        "proposer_role": { "type": "string" },
                        "story_seq": { "type": "integer" },
                        "write_origin": {
                            "type": "string",
                            "enum": ["finalized_prose", "author_explicit", "draft"],
                            "description": "Use finalized_prose for reviewed chapter extractions, author_explicit when the author explicitly asks to remember something, and never commit draft into canon."
                        },
                        "author_instruction_excerpt": { "type": "string" },
                        "nodes_to_add": { "type": "array" },
                        "edges_to_add": { "type": "array" },
                        "node_ids_to_resolve": { "type": "array", "items": { "type": "string" } }
                    },
                    "required": ["title", "proposer_role", "story_seq"]
                }
            },
            {
                "name": "novel_memory_propose_opportunity",
                "description": "Exit B: Record an emergent story opportunity into the isolated opportunity pool (never auto-promoted to canon).",
                "inputSchema": {
                    "type": "object",
                    "properties": {
                        "project": { "type": "string" },
                        "project_path": { "type": "string" },
                        "title": { "type": "string" },
                        "description": { "type": "string" },
                        "proposer_role": { "type": "string" },
                        "story_seq": { "type": "integer" },
                        "related_node_ids": { "type": "array", "items": { "type": "string" } },
                        "source_refs": { "type": "array" }
                    },
                    "required": ["title", "description", "proposer_role", "story_seq"]
                }
            },
            {
                "name": "novel_memory_commit",
                "description": "Atomically commit an approved StateDeltaCandidate into accepted canon (blocked if any hard conflict exists).",
                "inputSchema": {
                    "type": "object",
                    "properties": {
                        "project": { "type": "string" },
                        "project_path": { "type": "string" },
                        "candidate_id": { "type": "string" },
                        "review_note": { "type": "string" }
                    },
                    "required": ["candidate_id"]
                }
            },
            {
                "name": "novel_memory_reject",
                "description": "Reject a pending StateDeltaCandidate with an optional review note.",
                "inputSchema": {
                    "type": "object",
                    "properties": {
                        "project": { "type": "string" },
                        "project_path": { "type": "string" },
                        "candidate_id": { "type": "string" },
                        "review_note": { "type": "string" }
                    },
                    "required": ["candidate_id"]
                }
            },
            {
                "name": "novel_memory_trace",
                "description": "Trace a canon node's supersedes lineage, source_refs, and connected edges.",
                "inputSchema": {
                    "type": "object",
                    "properties": {
                        "project": { "type": "string" },
                        "project_path": { "type": "string" },
                        "node_id": { "type": "string" }
                    },
                    "required": ["node_id"]
                }
            },
            {
                "name": "novel_memory_inspect_manifest",
                "description": "Inspect a persisted read-only ContextManifest by manifest_id.",
                "inputSchema": {
                    "type": "object",
                    "properties": {
                        "project": { "type": "string" },
                        "project_path": { "type": "string" },
                        "manifest_id": { "type": "string" }
                    },
                    "required": ["manifest_id"]
                }
            },
            {
                "name": "novel_memory_mark_stale",
                "description": "Reverse-lookup accepted nodes referencing a modified/retracted source file and mark them stale.",
                "inputSchema": {
                    "type": "object",
                    "properties": {
                        "project": { "type": "string" },
                        "project_path": { "type": "string" },
                        "file_path": { "type": "string" },
                        "new_content_sha256": { "type": "string" },
                        "reason": { "type": "string" }
                    },
                    "required": ["file_path"]
                }
            },
            {
                "name": "novel_memory_stage_anchor",
                "description": "Create a rebuildable StageAnchor checkpoint summarizing active nodes, open threads, and optional narrative synthesis up to up_to_story_seq.",
                "inputSchema": {
                    "type": "object",
                    "properties": {
                        "project": { "type": "string" },
                        "project_path": { "type": "string" },
                        "label": { "type": "string" },
                        "up_to_story_seq": { "type": "integer" },
                        "narrative_summary": { "type": "string" }
                    },
                    "required": ["label", "up_to_story_seq"]
                }
            },
            {
                "name": "novel_memory_prepare_candidates",
                "description": "Phase 1 of hybrid Attention (Memory Keeper): enforce all Rust hard gates for a target role and return a wide, strictly legal CandidatePool for semantic curation.",
                "inputSchema": {
                    "type": "object",
                    "properties": {
                        "project": { "type": "string" },
                        "project_path": { "type": "string" },
                        "role": { "type": "string", "description": "Target consumer role (e.g. writer, blind_reader) to filter legal candidates for." },
                        "story_seq": { "type": "integer" },
                        "focus_entities": { "type": "array", "items": { "type": "string" } },
                        "scene_goal": { "type": "string" },
                        "char_budget": { "type": "integer" },
                        "pool_char_budget": { "type": "integer" },
                        "observer_character_id": { "type": "string" },
                        "allowed_epistemic_layers": { "type": "array", "items": { "type": "string" } },
                        "story_package_id": { "type": "string" }
                    },
                    "required": ["role", "story_seq"]
                }
            },
            {
                "name": "novel_memory_finalize_packet",
                "description": "Phase 2 of hybrid Attention (Memory Keeper): validate curated selections against a persisted CandidatePool and emit a narrow WorkingSetPacket + ContextManifest.",
                "inputSchema": {
                    "type": "object",
                    "properties": {
                        "project": { "type": "string" },
                        "project_path": { "type": "string" },
                        "pool_id": { "type": "string" },
                        "curator_role": { "type": "string" },
                        "selections": { "type": "array" },
                        "suppressions": { "type": "array" },
                        "author_memory_override": { "type": "string" },
                        "curator_note": { "type": "string" }
                    },
                    "required": ["pool_id", "curator_role", "selections"]
                }
            },
            {
                "name": "novel_memory_record_artifact",
                "description": "Record a task-scoped A-Workspace handoff artifact (StoryPackage, ChapterDraft, ReviewVerdict, MemoryHandoff) with lineage links.",
                "inputSchema": {
                    "type": "object",
                    "properties": {
                        "project": { "type": "string" },
                        "project_path": { "type": "string" },
                        "kind": { "type": "string", "enum": ["story_package", "chapter_draft", "finalized_prose", "review_verdict", "memory_handoff"] },
                        "title": { "type": "string" },
                        "producer_role": { "type": "string" },
                        "story_seq": { "type": "integer" },
                        "content": { "type": "string" },
                        "derived_from": { "type": "array", "items": { "type": "string" } },
                        "manifest_id": { "type": "string" },
                        "source_refs": { "type": "array" }
                    },
                    "required": ["kind", "title", "producer_role", "story_seq", "content"]
                }
            },
            {
                "name": "novel_memory_approve_artifact",
                "description": "Author-only gate: lock a WorkspaceArtifact (e.g. StoryPackage) as AuthorApproved with immutable sha256.",
                "inputSchema": {
                    "type": "object",
                    "properties": {
                        "project": { "type": "string" },
                        "project_path": { "type": "string" },
                        "artifact_id": { "type": "string" },
                        "approval_note": { "type": "string" }
                    },
                    "required": ["artifact_id"]
                }
            },
            {
                "name": "novel_memory_list_artifacts",
                "description": "List task-scoped A-Workspace artifacts, optionally filtered by kind.",
                "inputSchema": {
                    "type": "object",
                    "properties": {
                        "project": { "type": "string" },
                        "project_path": { "type": "string" },
                        "kind": { "type": "string", "enum": ["story_package", "chapter_draft", "finalized_prose", "review_verdict", "memory_handoff"] }
                    }
                }
            },
            {
                "name": "novel_memory_close_artifact",
                "description": "Close a completed or replaced A-Workspace artifact by transitioning it to superseded or archived.",
                "inputSchema": {
                    "type": "object",
                    "properties": {
                        "project": { "type": "string" },
                        "project_path": { "type": "string" },
                        "artifact_id": { "type": "string" },
                        "status": { "type": "string", "enum": ["superseded", "archived"] },
                        "note": { "type": "string" }
                    },
                    "required": ["artifact_id"]
                }
            },
            {
                "name": "novel_memory_sync_prose_file",
                "description": "Hash a finalized chapter file on disk, automatically mark any drifted memory nodes stale, record a finalized_prose artifact, and report whether incremental extraction is required.",
                "inputSchema": {
                    "type": "object",
                    "properties": {
                        "project": { "type": "string" },
                        "project_path": { "type": "string" },
                        "file_path": { "type": "string" },
                        "story_seq": { "type": "integer", "minimum": 0 },
                        "chapter_label": { "type": "string" }
                    },
                    "required": ["file_path", "story_seq"]
                }
            },
            {
                "name": "novel_memory_inbox",
                "description": "Return actionable memory maintenance queue: stale nodes, pending delta candidates, draft workspace artifacts, opportunity count, and StageAnchor cadence recommendation.",
                "inputSchema": {
                    "type": "object",
                    "properties": {
                        "project": { "type": "string" },
                        "project_path": { "type": "string" }
                    }
                }
            },
            {
                "name": "novel_memory_query_evidence",
                "description": "Multi-hop cross-chapter evidence retrieval grouped by epistemic layer (WorldFact, CharBelief, ReaderKnown, AuthorPlan, AuthorExemption) with exact prose source coordinates. Restricted to memory-keeper, upstream lead, and author.",
                "inputSchema": {
                    "type": "object",
                    "properties": {
                        "project": { "type": "string" },
                        "project_path": { "type": "string" },
                        "entities": { "type": "array", "items": { "type": "string" } },
                        "query_text": { "type": "string" },
                        "up_to_story_seq": { "type": "integer", "minimum": 0 },
                        "max_hops": { "type": "integer", "minimum": 1, "maximum": 3 },
                        "include_archived": { "type": "boolean" }
                    }
                }
            },
            {
                "name": "novel_memory_verify_isolation",
                "description": "Verify payload_sha256 integrity, zero future-seq leaks, zero illegal epistemic layer leaks, and zero canary substring leaks on a persisted WorkingSetPacket and ContextManifest.",
                "inputSchema": {
                    "type": "object",
                    "properties": {
                        "project": { "type": "string" },
                        "project_path": { "type": "string" },
                        "manifest_id": { "type": "string" },
                        "canary_substrings": { "type": "array", "items": { "type": "string" } }
                    },
                    "required": ["manifest_id"]
                }
            }
        ]
    });
    if let Some(arr) = schema.get_mut("tools").and_then(Value::as_array_mut) {
        arr.extend(post_prose_tools_schema());
    }
    schema
}

fn post_prose_tools_schema() -> Vec<Value> {
    vec![
        json!(
            {
                "name": "novel_memory_record_foreshadowing",
                "description": "Plant, echo, advance, pay off, or drop a compact post-prose foreshadowing thread (<=200 chars per field; never store setting prose).",
                "inputSchema": {
                    "type": "object",
                    "properties": {
                        "project": { "type": "string" },
                        "project_path": { "type": "string" },
                        "id": { "type": "string" },
                        "kind": { "type": "string", "enum": ["explicit_promise", "unpaid_consequence", "reusable_detail", "loose_hook"] },
                        "cue": { "type": "string", "maxLength": 200 },
                        "entity_ids": { "type": "array", "items": { "type": "string" } },
                        "story_seq": { "type": "integer", "minimum": 0 },
                        "status": { "type": "string", "enum": ["open", "advanced", "paid_off", "dropped"] },
                        "record_echo": { "type": "boolean" },
                        "payoff_note": { "type": "string", "maxLength": 200 },
                        "source_ref": { "type": "object" }
                    },
                    "required": ["story_seq"]
                }
            }),
        json!(
            {
                "name": "novel_memory_list_foreshadowing",
                "description": "Query compact post-prose foreshadowing threads by status, obligation tier, entity, or historical story_seq.",
                "inputSchema": {
                    "type": "object",
                    "properties": {
                        "project": { "type": "string" },
                        "project_path": { "type": "string" },
                        "status": { "type": "string", "enum": ["open", "advanced", "paid_off", "dropped"] },
                        "kind": { "type": "string", "enum": ["explicit_promise", "unpaid_consequence", "reusable_detail", "loose_hook"] },
                        "entity_id": { "type": "string" },
                        "up_to_story_seq": { "type": "integer", "minimum": 0 },
                        "only_open": { "type": "boolean" }
                    }
                }
            }),
        json!(
            {
                "name": "novel_memory_update_character_state",
                "description": "Update a character's single rolling post-prose arc/active state and optionally append a compact cognitive/psychological delta step (<=200 chars per field).",
                "inputSchema": {
                    "type": "object",
                    "properties": {
                        "project": { "type": "string" },
                        "project_path": { "type": "string" },
                        "character_id": { "type": "string" },
                        "story_seq": { "type": "integer", "minimum": 0 },
                        "arc_stage": { "type": "string", "maxLength": 200 },
                        "last_irreversible_action": { "type": "string", "maxLength": 200 },
                        "active_goal": { "type": "string", "maxLength": 200 },
                        "current_condition": { "type": "string", "maxLength": 200 },
                        "cognitive_step": {
                            "type": "object",
                            "properties": {
                                "id": { "type": "string" },
                                "trigger": { "type": "string", "maxLength": 200 },
                                "local_conclusion": { "type": "string", "maxLength": 200 },
                                "psych_shift": { "type": "string", "maxLength": 200 },
                                "transition": { "type": "string", "enum": ["initial", "confirms", "shakes", "reframes", "resolves"] },
                                "target_step_id": { "type": "string" }
                            },
                            "required": ["trigger", "local_conclusion"]
                        },
                        "source_ref": { "type": "object" }
                    },
                    "required": ["character_id", "story_seq"]
                }
            }),
        json!(
            {
                "name": "novel_memory_character_trajectory",
                "description": "Retrieve a character's rolling arc/active state and bounded chronological cognitive/psychological trajectory up to an optional story_seq.",
                "inputSchema": {
                    "type": "object",
                    "properties": {
                        "project": { "type": "string" },
                        "project_path": { "type": "string" },
                        "character_id": { "type": "string" },
                        "up_to_story_seq": { "type": "integer", "minimum": 0 },
                        "limit": { "type": "integer", "minimum": 1, "maximum": 50 }
                    },
                    "required": ["character_id"]
                }
            }
        )
    ]
}

fn parse_cue(v: &Value) -> Result<CompileCue, (StatusCode, String)> {
    let target = v.get("cue").unwrap_or(v);
    serde_json::from_value::<CompileCue>(target.clone())
        .map_err(|e| (StatusCode::BAD_REQUEST, format!("invalid compile cue: {e}")))
}

fn parse_proposal(v: &Value) -> Result<StateDeltaProposal, (StatusCode, String)> {
    let target = v.get("proposal").unwrap_or(v);
    serde_json::from_value::<StateDeltaProposal>(target.clone())
        .map_err(|e| (StatusCode::BAD_REQUEST, format!("invalid delta proposal: {e}")))
}

fn parse_opportunity(v: &Value) -> Result<EmergentOpportunityProposal, (StatusCode, String)> {
    let target = v.get("opportunity").unwrap_or(v);
    serde_json::from_value::<EmergentOpportunityProposal>(target.clone())
        .map_err(|e| (StatusCode::BAD_REQUEST, format!("invalid opportunity proposal: {e}")))
}

fn parse_finalize(v: &Value) -> Result<FinalizePacketRequest, (StatusCode, String)> {
    let target = v.get("finalize").unwrap_or(v);
    serde_json::from_value::<FinalizePacketRequest>(target.clone())
        .map_err(|e| (StatusCode::BAD_REQUEST, format!("invalid finalize packet request: {e}")))
}

fn parse_artifact(v: &Value) -> Result<WorkspaceArtifactProposal, (StatusCode, String)> {
    let target = v.get("artifact").unwrap_or(v);
    serde_json::from_value::<WorkspaceArtifactProposal>(target.clone())
        .map_err(|e| (StatusCode::BAD_REQUEST, format!("invalid workspace artifact proposal: {e}")))
}

fn parse_artifact_kind(
    raw: Option<&str>,
) -> Result<Option<WorkspaceArtifactKind>, (StatusCode, String)> {
    match raw.map(str::trim) {
        None | Some("") => Ok(None),
        Some("story_package") => Ok(Some(WorkspaceArtifactKind::StoryPackage)),
        Some("chapter_draft") => Ok(Some(WorkspaceArtifactKind::ChapterDraft)),
        Some("finalized_prose") => Ok(Some(WorkspaceArtifactKind::FinalizedProse)),
        Some("review_verdict") => Ok(Some(WorkspaceArtifactKind::ReviewVerdict)),
        Some("memory_handoff") => Ok(Some(WorkspaceArtifactKind::MemoryHandoff)),
        Some(other) => Err((
            StatusCode::BAD_REQUEST,
            format!("invalid workspace artifact kind: '{other}'"),
        )),
    }
}

fn parse_close_status(
    raw: Option<&str>,
) -> Result<WorkspaceArtifactStatus, (StatusCode, String)> {
    match raw.map(str::trim) {
        None | Some("") | Some("archived") => Ok(WorkspaceArtifactStatus::Archived),
        Some("superseded") => Ok(WorkspaceArtifactStatus::Superseded),
        Some(other) => Err((
            StatusCode::BAD_REQUEST,
            format!("invalid close status '{other}'; expected 'superseded' or 'archived'"),
        )),
    }
}

fn parse_evidence_query(v: &Value) -> Result<EvidenceQueryRequest, (StatusCode, String)> {
    let target = v.get("query").unwrap_or(v);
    serde_json::from_value::<EvidenceQueryRequest>(target.clone())
        .map_err(|e| (StatusCode::BAD_REQUEST, format!("invalid evidence query: {e}")))
}

fn parse_foreshadowing_update(v: &Value) -> Result<ForeshadowingUpdate, (StatusCode, String)> {
    let target = v.get("foreshadowing").unwrap_or(v);
    serde_json::from_value::<ForeshadowingUpdate>(target.clone())
        .map_err(|e| (StatusCode::BAD_REQUEST, format!("invalid foreshadowing update: {e}")))
}

fn parse_foreshadowing_query(v: &Value) -> Result<ForeshadowingQuery, (StatusCode, String)> {
    let target = v.get("query").unwrap_or(v);
    serde_json::from_value::<ForeshadowingQuery>(target.clone())
        .map_err(|e| (StatusCode::BAD_REQUEST, format!("invalid foreshadowing query: {e}")))
}

fn parse_character_state_update(v: &Value) -> Result<CharacterStateUpdate, (StatusCode, String)> {
    let target = v.get("state").unwrap_or(v);
    serde_json::from_value::<CharacterStateUpdate>(target.clone())
        .map_err(|e| (StatusCode::BAD_REQUEST, format!("invalid character state update: {e}")))
}

fn parse_foreshadowing_status(
    raw: Option<&str>,
) -> Result<Option<ForeshadowingStatus>, (StatusCode, String)> {
    match raw.map(str::trim) {
        None | Some("") => Ok(None),
        Some("open") => Ok(Some(ForeshadowingStatus::Open)),
        Some("advanced") => Ok(Some(ForeshadowingStatus::Advanced)),
        Some("paid_off") => Ok(Some(ForeshadowingStatus::PaidOff)),
        Some("dropped") => Ok(Some(ForeshadowingStatus::Dropped)),
        Some(other) => Err((
            StatusCode::BAD_REQUEST,
            format!("invalid foreshadowing status: '{other}'"),
        )),
    }
}

fn parse_open_thread_kind(
    raw: Option<&str>,
) -> Result<Option<OpenThreadKind>, (StatusCode, String)> {
    match raw.map(str::trim) {
        None | Some("") => Ok(None),
        Some("explicit_promise") => Ok(Some(OpenThreadKind::ExplicitPromise)),
        Some("unpaid_consequence") => Ok(Some(OpenThreadKind::UnpaidConsequence)),
        Some("reusable_detail") => Ok(Some(OpenThreadKind::ReusableDetail)),
        Some("loose_hook") => Ok(Some(OpenThreadKind::LooseHook)),
        Some(other) => Err((
            StatusCode::BAD_REQUEST,
            format!("invalid open_thread kind: '{other}'"),
        )),
    }
}

fn parse_canary_list(v: &Value) -> Vec<String> {
    v.get("canary_substrings")
        .and_then(Value::as_array)
        .map(|arr| {
            arr.iter()
                .filter_map(Value::as_str)
                .map(str::to_owned)
                .collect()
        })
        .unwrap_or_default()
}

fn req_str<'a>(v: &'a Value, key: &str) -> Result<&'a str, (StatusCode, String)> {
    v.get(key)
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .ok_or_else(|| (StatusCode::BAD_REQUEST, format!("'{key}' is required")))
}

fn bad_req(msg: String) -> (StatusCode, String) {
    (StatusCode::BAD_REQUEST, msg)
}

fn internal_err(msg: String) -> (StatusCode, String) {
    (StatusCode::INTERNAL_SERVER_ERROR, msg)
}

fn not_found_or_bad(msg: String) -> (StatusCode, String) {
    if msg.contains("not found") {
        (StatusCode::NOT_FOUND, msg)
    } else {
        (StatusCode::BAD_REQUEST, msg)
    }
}

fn ser_err(e: serde_json::Error) -> (StatusCode, String) {
    (StatusCode::INTERNAL_SERVER_ERROR, e.to_string())
}

fn mcp_json_ok(id: Value, result: Value) -> Response {
    (
        StatusCode::OK,
        Json(json!({ "jsonrpc": "2.0", "id": id, "result": result })),
    )
        .into_response()
}

fn mcp_tool_result(id: Value, text: String, is_error: bool) -> Response {
    mcp_json_ok(
        id,
        json!({
            "content": [{ "type": "text", "text": text }],
            "isError": is_error
        }),
    )
}

fn mcp_http_err(status: StatusCode, id: Value, code: i32, message: &str) -> Response {
    (
        status,
        Json(json!({
            "jsonrpc": "2.0",
            "id": id,
            "error": { "code": code, "message": message }
        })),
    )
        .into_response()
}
