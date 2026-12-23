//! Built-in Team Orchestration MCP Server (`/api/mcp/team`) — JSON-RPC 2.0 Streamable HTTP.
//! Bridges team orchestration tool calls from agent sessions to the host controller via `WsHub`
//! and local token/pending/respond endpoints.

use axum::{
    extract::State,
    http::{HeaderMap, StatusCode},
    response::{IntoResponse, Response},
    routing::{get, post},
    Json, Router,
};
use serde::Deserialize;
use serde_json::{json, Value};
use std::{
    collections::HashMap,
    sync::{
        atomic::{AtomicU64, Ordering},
        Arc, Mutex,
    },
    time::{Duration, SystemTime, UNIX_EPOCH},
};
use tokio::sync::oneshot;

use super::ws_hub;

pub const TEAM_SESSION_HEADER: &str = "x-agclio-team-session";
pub const TEAM_TOKEN_HEADER: &str = "x-agclio-team-token";
const DEFAULT_TOOL_TIMEOUT_SECS: u64 = 30;

static REQUEST_COUNTER: AtomicU64 = AtomicU64::new(1);

#[derive(Debug, Clone)]
pub struct SessionTokenRecord {
    pub token: String,
    #[allow(dead_code)]
    pub depth: u32,
    pub allow_spawn: bool,
}

#[derive(Debug, Clone)]
pub struct TeamToolReply {
    pub ok: bool,
    pub text: String,
    pub structured: Option<Value>,
}

struct PendingToolCall {
    request_id: String,
    caller_session_id: String,
    tool: String,
    arguments: Value,
    created_at_ms: u64,
    tx: Option<oneshot::Sender<TeamToolReply>>,
}

#[derive(Clone)]
pub struct TeamMcpState {
    ws_hub: ws_hub::WsHub,
    tokens: Arc<Mutex<HashMap<String, SessionTokenRecord>>>,
    pending: Arc<Mutex<HashMap<String, PendingToolCall>>>,
    timeout: Duration,
}

impl TeamMcpState {
    pub fn new(ws_hub: ws_hub::WsHub) -> Self {
        Self::with_timeout(ws_hub, Duration::from_secs(DEFAULT_TOOL_TIMEOUT_SECS))
    }

    pub fn with_timeout(ws_hub: ws_hub::WsHub, timeout: Duration) -> Self {
        Self {
            ws_hub,
            tokens: Arc::new(Mutex::new(HashMap::new())),
            pending: Arc::new(Mutex::new(HashMap::new())),
            timeout,
        }
    }
}

pub(super) fn model_routes<S: Clone + Send + Sync + 'static>(state: TeamMcpState) -> Router<S> {
    Router::new()
        .route("/api/mcp/team", post(team_mcp).layer(axum::extract::DefaultBodyLimit::max(64 * 1024)))
        .with_state(state)
}

pub(super) fn app_routes<S: Clone + Send + Sync + 'static>(state: TeamMcpState) -> Router<S> {
    Router::new()
        .route("/api/local/team/tokens", post(manage_tokens))
        .route("/api/local/team/pending", get(list_pending))
        .route("/api/local/team/respond", post(respond_pending))
        .with_state(state)
}

fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

fn next_request_id() -> String {
    let seq = REQUEST_COUNTER.fetch_add(1, Ordering::Relaxed);
    let ts = now_ms();
    let pid = std::process::id();
    format!("teamreq-{ts}-{pid}-{seq}")
}

fn constant_time_eq(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    let mut diff = 0u8;
    for (&x, &y) in a.iter().zip(b.iter()) {
        diff |= x ^ y;
    }
    diff == 0
}

fn mcp_json_ok(id: Value, result: Value) -> Response {
    (
        StatusCode::OK,
        Json(json!({ "jsonrpc": "2.0", "id": id, "result": result })),
    )
        .into_response()
}

fn mcp_http_err(status: StatusCode, id: Value, code: i64, message: &str) -> Response {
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

fn mcp_json_err(id: Value, code: i64, message: &str) -> Response {
    mcp_http_err(StatusCode::OK, id, code, message)
}

fn negotiate_mcp_protocol_version(req: &Value, headers: &HeaderMap) -> &'static str {
    let requested = req
        .get("params")
        .and_then(|p| p.get("protocolVersion"))
        .and_then(Value::as_str)
        .or_else(|| headers.get("mcp-protocol-version").and_then(|v| v.to_str().ok()))
        .map(str::trim);
    match requested {
        Some("2025-03-26") | None => "2025-03-26",
        // The stateless 2026 protocol does not use initialize; negotiate the latest legacy version.
        _ => "2025-11-25",
    }
}

fn mcp_tool_result(
    id: Value,
    text: String,
    structured: Option<Value>,
    is_error: bool,
) -> Response {
    let mut result = json!({
        "content": [{ "type": "text", "text": text }],
        "isError": is_error,
    });
    if let Some(structured_content) = structured
        && !structured_content.is_null()
        && let Some(obj) = result.as_object_mut()
    {
        obj.insert("structuredContent".to_owned(), structured_content);
    }
    mcp_json_ok(id, result)
}

fn authenticate(
    state: &TeamMcpState,
    headers: &HeaderMap,
) -> Option<(String, SessionTokenRecord)> {
    let session_id = headers
        .get(TEAM_SESSION_HEADER)
        .and_then(|v| v.to_str().ok())
        .map(str::trim)
        .filter(|v| !v.is_empty())?;
    let provided_token = headers
        .get(TEAM_TOKEN_HEADER)
        .and_then(|v| v.to_str().ok())
        .map(str::trim)
        .filter(|v| !v.is_empty())?;

    let record = {
        let tokens = state.tokens.lock().unwrap_or_else(|e| e.into_inner());
        tokens.get(session_id).cloned()?
    };

    if constant_time_eq(record.token.as_bytes(), provided_token.as_bytes()) {
        Some((session_id.to_owned(), record))
    } else {
        None
    }
}

fn mcp_team_instructions(allow_spawn: bool) -> &'static str {
    if allow_spawn {
        concat!(
            "agclio-team: coordinate specialist agents with list_profiles, create_child_agent, ",
            "send_to_agent, get_agent_status, and cancel_agent. Check profile capabilities in list_profiles ",
            "before setting read_only or choosing steer/interrupt delivery. Pass handoff_context for structured ",
            "cross-model handoffs, set a unique idempotency_key for each new child (reuse it after an uncertain ",
            "response to recover the original receipt without starting another child), and wait for automatic ",
            "[Team Child Update] delivery instead of polling get_agent_status in a loop."
        )
    } else {
        concat!(
            "agclio-team: inspect profiles and coordinate existing agents with list_profiles, ",
            "send_to_agent, get_agent_status, and cancel_agent. Check profile capabilities in list_profiles ",
            "before choosing steer or interrupt delivery, and rely on automatic [Team Child Update] delivery ",
            "instead of polling get_agent_status in a loop. Spawning child agents is disabled for this session."
        )
    }
}

fn mcp_team_tools_schema(allow_spawn: bool) -> Value {
    let mut tools = vec![json!({
        "name": "list_profiles",
        "description": "List available agent profiles configured for team orchestration.",
        "annotations": {
            "readOnlyHint": true,
            "destructiveHint": false,
            "idempotentHint": true,
            "openWorldHint": false
        },
        "inputSchema": {
            "type": "object",
            "properties": {
                "provider": {
                    "type": "string",
                    "description": "Optional AgentKind filter (e.g. CODEX, CLAUDE, OPENCODE, DSH, AGY)"
                },
                "include_unavailable": {
                    "type": "boolean",
                    "description": "Whether to include currently unavailable profiles (default false)"
                }
            }
        }
    })];

    if allow_spawn {
        tools.push(json!({
            "name": "create_child_agent",
            "description": "Spawn a new child agent session from a profile with an initial task.",
            "annotations": {
                "readOnlyHint": false,
                "destructiveHint": true,
                "idempotentHint": false,
                "openWorldHint": true
            },
            "inputSchema": {
                "type": "object",
                "properties": {
                    "profile_id": {
                        "type": "string",
                        "description": "Profile identifier returned by list_profiles"
                    },
                    "task": {
                        "type": "string",
                        "description": "Initial task prompt for the child agent"
                    },
                    "name": {
                        "type": "string",
                        "description": "Optional display name for the child agent"
                    },
                    "role_instructions": {
                        "type": "string",
                        "description": "Optional responsibilities for this child. Overrides the profile instructions for this session only."
                    },
                    "handoff_context": {
                        "type": ["string", "object"],
                        "description": "Optional structured handoff context for cross-model delegation (plain string or JSON object with summary, decisions, files, constraints, open_questions)"
                    },
                    "workspace": {
                        "type": "string",
                        "description": "Optional working directory or worktree path"
                    },
                    "worktree_path": {
                        "type": "string",
                        "description": "Alias for workspace: optional working directory or git worktree path"
                    },
                    "idempotency_key": {
                        "type": "string",
                        "pattern": "^[A-Za-z0-9._-]{1,128}$",
                        "description": "Stable key for this dispatch. Reusing it returns the original receipt without starting another child, even after restart."
                    },
                    "read_only": {
                        "type": "boolean",
                        "description": "When true, restricts the child agent to read-only inspection (requires capabilities.read_only = true)"
                    }
                },
                "required": ["profile_id", "task"]
            }
        }));
    }

    tools.push(json!({
        "name": "send_to_agent",
        "description": "Send a message or follow-up instruction to an existing team agent session.",
        "annotations": {
            "readOnlyHint": false,
            "destructiveHint": true,
            "idempotentHint": false,
            "openWorldHint": true
        },
        "inputSchema": {
            "type": "object",
            "properties": {
                "agent_id": {
                    "type": "string",
                    "description": "Target agent session identifier"
                },
                "message": {
                    "type": "string",
                    "description": "Message content to deliver to the agent. Required unless role_instructions is supplied."
                },
                "role_instructions": {
                    "type": "string",
                    "description": "Replace this active descendant's responsibilities for the current team session. An empty string clears them."
                },
                "mode": {
                    "type": "string",
                    "enum": ["steer", "queue", "interrupt"],
                    "description": "Delivery mode (default queue, or steer for a role update). Unsupported steer/interrupt automatically falls back to queue when supported."
                }
            },
            "required": ["agent_id"],
            "anyOf": [{"required": ["message"]}, {"required": ["role_instructions"]}]
        }
    }));

    tools.push(json!({
        "name": "get_agent_status",
        "description": "Retrieve the status and summary of a team agent, or the full team tree when agent_id is omitted.",
        "annotations": {
            "readOnlyHint": true,
            "destructiveHint": false,
            "idempotentHint": true,
            "openWorldHint": false
        },
        "inputSchema": {
            "type": "object",
            "properties": {
                "agent_id": {
                    "type": "string",
                    "description": "Optional target agent session identifier; omit to inspect the whole team tree"
                }
            }
        }
    }));

    tools.push(json!({
        "name": "cancel_agent",
        "description": "Cancel a running team agent session.",
        "annotations": {
            "readOnlyHint": false,
            "destructiveHint": true,
            "idempotentHint": true,
            "openWorldHint": false
        },
        "inputSchema": {
            "type": "object",
            "properties": {
                "agent_id": {
                    "type": "string",
                    "description": "Target agent session identifier"
                },
                "reason": {
                    "type": "string",
                    "description": "Optional cancellation reason"
                }
            },
            "required": ["agent_id"]
        }
    }));

    json!({ "tools": tools })
}

fn is_known_tool(name: &str) -> bool {
    matches!(
        name,
        "list_profiles"
            | "create_child_agent"
            | "send_to_agent"
            | "get_agent_status"
            | "cancel_agent"
    )
}

struct PendingCleanupGuard {
    pending: Arc<Mutex<HashMap<String, PendingToolCall>>>,
    request_id: String,
}

impl Drop for PendingCleanupGuard {
    fn drop(&mut self) {
        let mut pending = self.pending.lock().unwrap_or_else(|e| e.into_inner());
        pending.remove(&self.request_id);
    }
}

pub async fn team_mcp(
    State(state): State<TeamMcpState>,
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

    if id.is_none() || method.starts_with("notifications/") {
        return StatusCode::ACCEPTED.into_response();
    }
    let id = id.unwrap_or(Value::Null);

    let Some((caller_session_id, session)) = authenticate(&state, &headers) else {
        return mcp_http_err(
            StatusCode::UNAUTHORIZED,
            id,
            -32001,
            "Unauthorized team MCP session",
        );
    };
    let protocol_version = negotiate_mcp_protocol_version(&req, &headers);

    match method {
        "initialize" => mcp_json_ok(
            id,
            json!({
                "protocolVersion": protocol_version,
                "capabilities": { "tools": {} },
                "serverInfo": { "name": "agclio-team", "version": "1.0.0" },
                "instructions": mcp_team_instructions(session.allow_spawn),
            }),
        ),
        "ping" => mcp_json_ok(id, json!({})),
        "tools/list" => mcp_json_ok(id, mcp_team_tools_schema(session.allow_spawn)),
        "tools/call" => {
            let params = req.get("params").cloned().unwrap_or_else(|| json!({}));
            let tool_name = params
                .get("name")
                .and_then(Value::as_str)
                .unwrap_or("")
                .trim()
                .to_owned();
            let arguments = params
                .get("arguments")
                .cloned()
                .unwrap_or_else(|| json!({}));

            if !is_known_tool(&tool_name) {
                return mcp_tool_result(id, format!("Unknown tool: {tool_name}"), None, true);
            }
            if tool_name == "create_child_agent" && !session.allow_spawn {
                return mcp_tool_result(
                    id,
                    "create_child_agent is disabled for this session".to_owned(),
                    None,
                    true,
                );
            }

            let request_id = next_request_id();
            let created_at_ms = now_ms();
            let (tx, rx) = oneshot::channel::<TeamToolReply>();

            {
                let mut pending = state.pending.lock().unwrap_or_else(|e| e.into_inner());
                pending.insert(
                    request_id.clone(),
                    PendingToolCall {
                        request_id: request_id.clone(),
                        caller_session_id: caller_session_id.clone(),
                        tool: tool_name.clone(),
                        arguments: arguments.clone(),
                        created_at_ms,
                        tx: Some(tx),
                    },
                );
            }

            let cleanup = PendingCleanupGuard {
                pending: state.pending.clone(),
                request_id: request_id.clone(),
            };

            state.ws_hub.broadcast(&json!({
                "type": "team_mcp_request",
                "request_id": request_id,
                "caller_session_id": caller_session_id,
                "tool": tool_name,
                "arguments": arguments,
            }));

            let awaited = tokio::time::timeout(state.timeout, rx).await;
            drop(cleanup);

            match awaited {
                Ok(Ok(reply)) => mcp_tool_result(id, reply.text, reply.structured, !reply.ok),
                Ok(Err(_)) => mcp_tool_result(
                    id,
                    "Team tool request closed before a response was delivered".to_owned(),
                    None,
                    true,
                ),
                Err(_) => mcp_tool_result(
                    id,
                    format!(
                        "Team tool '{tool_name}' timed out after {}s",
                        state.timeout.as_secs()
                    ),
                    None,
                    true,
                ),
            }
        }
        _ => mcp_json_err(id, -32601, "Method not found"),
    }
}

#[derive(Deserialize)]
struct TokenRequest {
    action: String,
    session_id: String,
    #[serde(default)]
    token: Option<String>,
    #[serde(default)]
    depth: u32,
    #[serde(default = "default_allow_spawn")]
    allow_spawn: bool,
}

fn default_allow_spawn() -> bool {
    true
}

async fn manage_tokens(
    State(state): State<TeamMcpState>,
    Json(req): Json<TokenRequest>,
) -> Response {
    let session_id = req.session_id.trim();
    if session_id.is_empty() {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({ "ok": false, "error": "session_id is required" })),
        )
            .into_response();
    }

    match req.action.trim() {
        "register" => {
            let Some(token) = req
                .token
                .as_deref()
                .map(str::trim)
                .filter(|t| !t.is_empty())
            else {
                return (
                    StatusCode::BAD_REQUEST,
                    Json(json!({ "ok": false, "error": "token is required for register" })),
                )
                    .into_response();
            };
            let mut tokens = state.tokens.lock().unwrap_or_else(|e| e.into_inner());
            tokens.insert(
                session_id.to_owned(),
                SessionTokenRecord {
                    token: token.to_owned(),
                    depth: req.depth,
                    allow_spawn: req.allow_spawn,
                },
            );
            (
                StatusCode::OK,
                Json(json!({
                    "ok": true,
                    "success": true,
                    "session_id": session_id,
                })),
            )
                .into_response()
        }
        "revoke" => {
            let mut tokens = state.tokens.lock().unwrap_or_else(|e| e.into_inner());
            tokens.remove(session_id);
            (
                StatusCode::OK,
                Json(json!({
                    "ok": true,
                    "success": true,
                    "session_id": session_id,
                })),
            )
                .into_response()
        }
        _ => (
            StatusCode::BAD_REQUEST,
            Json(json!({
                "ok": false,
                "error": "Unsupported action; expected 'register' or 'revoke'",
            })),
        )
            .into_response(),
    }
}

async fn list_pending(State(state): State<TeamMcpState>) -> Response {
    let mut items: Vec<(u64, String, Value)> = {
        let pending = state.pending.lock().unwrap_or_else(|e| e.into_inner());
        pending
            .values()
            .map(|entry| {
                (
                    entry.created_at_ms,
                    entry.request_id.clone(),
                    json!({
                        "request_id": entry.request_id,
                        "caller_session_id": entry.caller_session_id,
                        "tool": entry.tool,
                        "arguments": entry.arguments,
                        "created_at_ms": entry.created_at_ms,
                    }),
                )
            })
            .collect()
    };
    items.sort_by(|a, b| a.0.cmp(&b.0).then_with(|| a.1.cmp(&b.1)));
    let requests: Vec<Value> = items.into_iter().map(|(_, _, val)| val).collect();

    (
        StatusCode::OK,
        Json(json!({
            "ok": true,
            "success": true,
            "requests": requests,
        })),
    )
        .into_response()
}

#[derive(Deserialize)]
struct RespondRequest {
    request_id: String,
    #[serde(default = "default_reply_ok")]
    ok: bool,
    #[serde(default)]
    text: String,
    #[serde(default)]
    structured: Option<Value>,
}

fn default_reply_ok() -> bool {
    true
}

async fn respond_pending(
    State(state): State<TeamMcpState>,
    Json(req): Json<RespondRequest>,
) -> Response {
    let request_id = req.request_id.trim();
    let entry = {
        let mut pending = state.pending.lock().unwrap_or_else(|e| e.into_inner());
        pending.remove(request_id)
    };

    if let Some(mut pending_call) = entry
        && let Some(tx) = pending_call.tx.take()
        && tx
            .send(TeamToolReply {
                ok: req.ok,
                text: req.text,
                structured: req.structured,
            })
            .is_ok()
    {
        return (
            StatusCode::OK,
            Json(json!({ "ok": true, "success": true })),
        )
            .into_response();
    }

    (
        StatusCode::NOT_FOUND,
        Json(json!({ "ok": false, "error": "Pending request not found" })),
    )
        .into_response()
}

#[cfg(test)]
#[path = "mcp_team_tests.rs"]
mod tests;
