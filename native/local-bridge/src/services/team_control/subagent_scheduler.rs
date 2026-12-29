//! Canonical MCP Subagent Scheduling & Status Projection owned by Rust TeamControl.
//!
//! Centralizes delegation prompt assembly, idempotency-key & read-only capability
//! validation, follow-up message formatting, and MCP status tree rendering so
//! Kotlin `TeamOrchestrator` / `NativeTeamRuntime` remain thin transport adapters.

use super::admission::{caller_scope, descendant};
use super::{TeamControlPlane, err_json, ok_json};
use axum::{Json, extract::State, http::StatusCode, response::Response};
use serde::Deserialize;
use serde_json::{Map, Value, json};

const MAX_HANDOFF_CONTEXT_CHARS: usize = 8_000;
const STATUS_INTERNAL_FIELDS: &[&str] = &["native_owner", "last_native_turn_id", "binding_epoch"];

const READ_ONLY_PROMPT_SUFFIX: &str = "\n\n[READ-ONLY MODE] Do not modify files, run mutating commands, or commit changes. Inspect and report findings only.";
const STATUS_ACTIVE_GUIDANCE: &str = "Active child agents are still running and will report back automatically when finished. Avoid tight status-polling loops.";

#[derive(Debug, Deserialize)]
#[serde(tag = "action", rename_all = "snake_case")]
pub(super) enum SubagentScheduleAction {
    PrepareDelegation {
        profile_id: String,
        display_name: String,
        agent_kind: String,
        #[serde(default)]
        profile_role_instructions: String,
        #[serde(default)]
        requested_title: String,
        #[serde(default)]
        requested_role: Option<String>,
        raw_prompt: String,
        #[serde(default)]
        handoff_context: Option<Value>,
        #[serde(default)]
        workspace_strategy: Option<String>,
        #[serde(default)]
        worktree_path: Option<String>,
        #[serde(default)]
        read_only: bool,
        #[serde(default = "default_true")]
        supports_read_only: bool,
        #[serde(default)]
        idempotency_key: Option<String>,
    },
    FormatFollowUp {
        #[serde(default)]
        message: String,
        #[serde(default)]
        role_instructions: Option<String>,
        #[serde(default)]
        mode: Option<String>,
    },
    RenderStatus {
        caller: String,
        epoch: String,
        #[serde(default)]
        target: Option<String>,
    },
}

fn default_true() -> bool {
    true
}

fn valid_idempotency_key(key: &str) -> bool {
    !key.is_empty()
        && key.len() <= 128
        && key
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'.' | b'_' | b'-'))
}

fn clip_chars(raw: &str, max_chars: usize) -> String {
    let trimmed = raw.trim();
    if trimmed.chars().count() <= max_chars {
        return trimmed.to_owned();
    }
    if max_chars <= 1 {
        return trimmed.chars().take(max_chars).collect();
    }
    let prefix: String = trimmed.chars().take(max_chars - 1).collect();
    format!("{}…", prefix.trim_end())
}

fn format_handoff_context(value: Option<&Value>) -> Option<String> {
    let val = value?;
    let raw = match val {
        Value::Null => return None,
        Value::String(s) => s.trim().to_owned(),
        Value::Array(items) => {
            let lines: Vec<String> = items
                .iter()
                .filter_map(|item| match item {
                    Value::String(s) => {
                        let t = s.trim();
                        (!t.is_empty()).then(|| format!("- {t}"))
                    }
                    Value::Null => None,
                    other => Some(format!("- {other}")),
                })
                .collect();
            if lines.is_empty() {
                return None;
            }
            lines.join("\n")
        }
        Value::Object(map) if map.is_empty() => return None,
        other => serde_json::to_string_pretty(other).unwrap_or_else(|_| other.to_string()),
    };
    if raw.is_empty() {
        return None;
    }
    Some(clip_chars(&raw, MAX_HANDOFF_CONTEXT_CHARS))
}

fn is_terminal_status(status: &str) -> bool {
    matches!(status, "COMPLETED" | "FAILED" | "CANCELLED" | "INTERRUPTED")
}

pub(super) fn execute_action(
    plane: &TeamControlPlane,
    action: SubagentScheduleAction,
) -> Result<Value, (StatusCode, String)> {
    match action {
        SubagentScheduleAction::PrepareDelegation {
            profile_id,
            display_name,
            agent_kind,
            profile_role_instructions,
            requested_title,
            requested_role,
            raw_prompt,
            handoff_context,
            workspace_strategy,
            worktree_path,
            read_only,
            supports_read_only,
            idempotency_key,
        } => {
            if let Some(ref key) = idempotency_key {
                if !valid_idempotency_key(key) {
                    return Err((
                        StatusCode::BAD_REQUEST,
                        "Invalid idempotency_key: use 1–128 letters, digits, dots, dashes or underscores."
                            .to_owned(),
                    ));
                }
            }
            if read_only && !supports_read_only {
                return Err((
                    StatusCode::BAD_REQUEST,
                    format!(
                        "Profile {profile_id} ({agent_kind}) does not support read_only mode. Inspect list_profiles capabilities to pick a read_only-capable profile."
                    ),
                ));
            }
            let workspace_strategy = workspace_strategy.as_deref().unwrap_or("shared");
            if !matches!(workspace_strategy,"shared"|"new_worktree") {
                return Err((StatusCode::BAD_REQUEST,"Unknown Team workspace strategy".into()));
            }
            if workspace_strategy=="new_worktree" && worktree_path.as_ref().is_some_and(|path|!path.trim().is_empty()) {
                return Err((StatusCode::BAD_REQUEST,"Choose a new worktree or an existing workspace path, not both".into()));
            }
            let title = if requested_title.trim().is_empty() {
                display_name.clone()
            } else {
                requested_title.trim().to_owned()
            };
            let role_instructions = requested_role
                .as_deref()
                .map(str::trim)
                .map(str::to_owned)
                .unwrap_or_else(|| profile_role_instructions.trim().to_owned());
            let handoff_section = format_handoff_context(handoff_context.as_ref());

            let mut prompt = String::new();
            if !role_instructions.is_empty() {
                prompt.push_str(&format!(
                    "[Role Instructions ({display_name} / {profile_id})]\n{role_instructions}\n\n"
                ));
            }
            if let Some(ref handoff) = handoff_section {
                prompt.push_str(&format!("[Handoff Context]\n{handoff}\n\n"));
            }
            if !role_instructions.is_empty() || handoff_section.is_some() {
                prompt.push_str("[Delegated Task]\n");
            }
            prompt.push_str(&raw_prompt);
            if read_only {
                prompt.push_str(READ_ONLY_PROMPT_SUFFIX);
            }

            Ok(json!({
                "title": title,
                "roleInstructions": role_instructions,
                "handoffSection": handoff_section,
                "workspaceStrategy": workspace_strategy,
                "prompt": prompt,
            }))
        }
        SubagentScheduleAction::FormatFollowUp {
            message,
            role_instructions,
            mode,
        } => {
            let trimmed_msg = message.trim();
            let trimmed_role = role_instructions.as_deref().map(str::trim);
            if trimmed_msg.is_empty() && trimmed_role.is_none() {
                return Err((
                    StatusCode::BAD_REQUEST,
                    "Missing required argument: message".to_owned(),
                ));
            }
            let effective_raw = mode
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .unwrap_or(if trimmed_role.is_some() {
                    "steer"
                } else {
                    "queue"
                });
            let normalized_mode = match effective_raw.to_ascii_lowercase().as_str() {
                "queue" => "QUEUE",
                "steer" => "STEER",
                "interrupt" => "INTERRUPT",
                other => {
                    return Err((
                        StatusCode::BAD_REQUEST,
                        format!("Invalid delivery mode: {other}"),
                    ));
                }
            };
            let outgoing = match trimmed_role {
                None => trimmed_msg.to_owned(),
                Some(role) if trimmed_msg.is_empty() => {
                    format!("[Updated Role Instructions]\n{role}")
                }
                Some(role) => {
                    format!("[Updated Role Instructions]\n{role}\n\n[Follow-up Task]\n{trimmed_msg}")
                }
            };
            Ok(json!({
                "mode": normalized_mode,
                "outgoing": outgoing,
            }))
        }
        SubagentScheduleAction::RenderStatus {
            caller,
            epoch,
            target,
        } => {
            let inner = plane.inner.lock().unwrap_or_else(|e| e.into_inner());
            let state = &inner.state;
            let (caller_node, _) = caller_scope(state, &caller, &epoch)?;
            let root_id = caller_node.root_session_id.clone();

            let mut rows: Vec<Value> = state
                .nodes
                .values()
                .filter(|row| row.root_session_id == root_id && row.binding_epoch == epoch)
                .filter_map(|row| serde_json::to_value(row).ok())
                .map(|mut val| {
                    if let Some(obj) = val.as_object_mut() {
                        for field in STATUS_INTERNAL_FIELDS {
                            obj.remove(*field);
                        }
                    }
                    val
                })
                .collect();
            rows.sort_by_key(|row| {
                row.get("created_at_ms")
                    .and_then(Value::as_u64)
                    .unwrap_or(0)
            });

            let children: Vec<&Value> = rows
                .iter()
                .filter(|row| {
                    row.get("parent_session_id")
                        .and_then(Value::as_str)
                        .is_some()
                })
                .collect();
            let active_count = children
                .iter()
                .filter(|row| {
                    row.get("status")
                        .and_then(Value::as_str)
                        .is_none_or(|s| !is_terminal_status(s))
                })
                .count();
            let terminal_count = children.len().saturating_sub(active_count);

            let ancestor = target.as_deref().unwrap_or(&caller_node.session_id);
            let has_active_descendants = state.nodes.values().any(|row| {
                row.binding_epoch == epoch
                    && !row.status.is_terminal()
                    && descendant(state, ancestor, &row.session_id, &epoch)
            }) || state.attempts.values().any(|attempt| {
                attempt.epoch == epoch
                    && attempt.root == root_id
                    && matches!(
                        attempt.state.as_str(),
                        "reserved" | "prepared" | "uncertain"
                    )
                    && (attempt.caller == ancestor
                        || descendant(state, ancestor, &attempt.caller, &epoch))
            });

            if let Some(ref target_id) = target {
                let Some(row) = rows.iter().find(|r| {
                    r.get("session_id").and_then(Value::as_str) == Some(target_id.as_str())
                }) else {
                    return Err((
                        StatusCode::NOT_FOUND,
                        format!("Target session not found in caller's Team: {target_id}"),
                    ));
                };
                let status_str = row.get("status").and_then(Value::as_str).unwrap_or("");
                let title = row.get("title").and_then(Value::as_str).unwrap_or("");
                let turn_count = row.get("turn_count").and_then(Value::as_u64).unwrap_or(0);
                let last_summary = row
                    .get("last_summary")
                    .and_then(Value::as_str)
                    .unwrap_or("")
                    .trim();
                let active = if target_id == &root_id {
                    active_count > 0
                } else {
                    !is_terminal_status(status_str)
                };

                let mut text = format!("{target_id} ({title}): {status_str}, turns={turn_count}");
                if !last_summary.is_empty() {
                    text.push('\n');
                    text.push_str(last_summary);
                }
                if active {
                    text.push('\n');
                    text.push_str(STATUS_ACTIVE_GUIDANCE);
                }

                let mut structured = row.clone();
                if active {
                    if let Some(obj) = structured.as_object_mut() {
                        obj.insert(
                            "guidance".to_owned(),
                            Value::String(STATUS_ACTIVE_GUIDANCE.to_owned()),
                        );
                    }
                }
                return Ok(json!({
                    "rootSessionId": root_id,
                    "hasActiveDescendants": has_active_descendants,
                    "text": text,
                    "structured": structured,
                }));
            }

            let mut structured_map = Map::new();
            structured_map.insert("root_session_id".to_owned(), Value::String(root_id.clone()));
            structured_map.insert("active_children".to_owned(), json!(active_count));
            structured_map.insert("terminal_children".to_owned(), json!(terminal_count));
            if active_count > 0 {
                structured_map.insert(
                    "guidance".to_owned(),
                    Value::String(STATUS_ACTIVE_GUIDANCE.to_owned()),
                );
            }
            structured_map.insert("sessions".to_owned(), Value::Array(rows.clone()));

            let mut lines = Vec::with_capacity(rows.len() + 1);
            for row in &rows {
                let sid = row.get("session_id").and_then(Value::as_str).unwrap_or("");
                let depth = row.get("depth").and_then(Value::as_u64).unwrap_or(0);
                let title = row.get("title").and_then(Value::as_str).unwrap_or("");
                let status_str = row.get("status").and_then(Value::as_str).unwrap_or("");
                let turn_count = row.get("turn_count").and_then(Value::as_u64).unwrap_or(0);
                lines.push(format!(
                    "- {sid} (depth={depth}, {title}): {status_str}, turns={turn_count}"
                ));
            }
            if active_count > 0 {
                lines.push(STATUS_ACTIVE_GUIDANCE.to_owned());
            }

            Ok(json!({
                "rootSessionId": root_id,
                "hasActiveDescendants": has_active_descendants,
                "text": lines.join("\n"),
                "structured": Value::Object(structured_map),
            }))
        }
    }
}

pub(super) async fn handle(
    State(plane): State<TeamControlPlane>,
    Json(action): Json<SubagentScheduleAction>,
) -> Response {
    match tokio::task::spawn_blocking(move || execute_action(&plane, action)).await {
        Ok(Ok(payload)) => ok_json(payload),
        Ok(Err((status, msg))) => err_json(status, msg),
        Err(_) => err_json(
            StatusCode::SERVICE_UNAVAILABLE,
            "Subagent scheduler task unavailable",
        ),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::services::team_control::admission::{NativeOwner, RootScope};
    use crate::services::team_control::model::{
        TeamNodeRecord, TeamNodeStatus, TeamProviderCapabilities,
    };
    use crate::services::ws_hub::WsHub;
    use crate::session_runtime::types::ProviderId;

    fn test_plane() -> (tempfile::TempDir, TeamControlPlane) {
        let dir = tempfile::tempdir().unwrap();
        let plane = TeamControlPlane::new(dir.path().to_path_buf(), WsHub::new());
        plane.load_and_recover().unwrap();
        (dir, plane)
    }

    #[test]
    fn prepare_delegation_assembles_role_handoff_and_read_only_prompt() {
        let (_dir, plane) = test_plane();
        let out = execute_action(
            &plane,
            SubagentScheduleAction::PrepareDelegation {
                profile_id: "codex-review".to_owned(),
                display_name: "Reviewer".to_owned(),
                agent_kind: "CODEX".to_owned(),
                profile_role_instructions: "Review carefully.".to_owned(),
                requested_title: "".to_owned(),
                requested_role: None,
                raw_prompt: "Check diff".to_owned(),
                handoff_context: Some(json!(["PR #42", "Focus on locks"])),
                workspace_strategy: Some("new_worktree".to_owned()),
                worktree_path: None,
                read_only: true,
                supports_read_only: true,
                idempotency_key: Some("req_123.ok".to_owned()),
            },
        )
        .unwrap();
        assert_eq!(out["title"], "Reviewer");
        let prompt = out["prompt"].as_str().unwrap();
        assert!(prompt.contains("[Role Instructions (Reviewer / codex-review)]"));
        assert!(prompt.contains("[Handoff Context]\n- PR #42\n- Focus on locks"));
        assert_eq!(out["workspaceStrategy"], "new_worktree");
        assert!(prompt.contains("[Delegated Task]\nCheck diff"));
        assert!(prompt.contains("[READ-ONLY MODE]"));
    }

    #[test]
    fn prepare_delegation_rejects_invalid_idempotency_key_and_unsupported_read_only() {
        let (_dir, plane) = test_plane();
        let bad_key = execute_action(
            &plane,
            SubagentScheduleAction::PrepareDelegation {
                profile_id: "p".to_owned(),
                display_name: "P".to_owned(),
                agent_kind: "CODEX".to_owned(),
                profile_role_instructions: "".to_owned(),
                requested_title: "".to_owned(),
                requested_role: None,
                raw_prompt: "hi".to_owned(),
                handoff_context: None,
                workspace_strategy: None,
                worktree_path: None,
                read_only: false,
                supports_read_only: true,
                idempotency_key: Some("bad key with spaces".to_owned()),
            },
        )
        .unwrap_err();
        assert_eq!(bad_key.0, StatusCode::BAD_REQUEST);

        let bad_ro = execute_action(
            &plane,
            SubagentScheduleAction::PrepareDelegation {
                profile_id: "p".to_owned(),
                display_name: "P".to_owned(),
                agent_kind: "CLAUDE".to_owned(),
                profile_role_instructions: "".to_owned(),
                requested_title: "".to_owned(),
                requested_role: None,
                raw_prompt: "hi".to_owned(),
                handoff_context: None,
                workspace_strategy: None,
                worktree_path: None,
                read_only: true,
                supports_read_only: false,
                idempotency_key: None,
            },
        )
        .unwrap_err();
        assert_eq!(bad_ro.0, StatusCode::BAD_REQUEST);
    }

    #[test]
    fn format_follow_up_formats_role_update_and_validates_mode() {
        let (_dir, plane) = test_plane();
        let out = execute_action(
            &plane,
            SubagentScheduleAction::FormatFollowUp {
                message: "Check tests".to_owned(),
                role_instructions: Some("Act as QA".to_owned()),
                mode: None,
            },
        )
        .unwrap();
        assert_eq!(out["mode"], "STEER");
        assert_eq!(
            out["outgoing"],
            "[Updated Role Instructions]\nAct as QA\n\n[Follow-up Task]\nCheck tests"
        );

        let err = execute_action(
            &plane,
            SubagentScheduleAction::FormatFollowUp {
                message: "hi".to_owned(),
                role_instructions: None,
                mode: Some("bogus".to_owned()),
            },
        )
        .unwrap_err();
        assert_eq!(err.0, StatusCode::BAD_REQUEST);
    }

    #[test]
    fn render_status_strips_internal_fields_and_formats_tree_and_target() {
        let (_dir, plane) = test_plane();
        let owner = NativeOwner {
            profile: "work".to_owned(),
            provider: ProviderId::Codex,
            conversation_id: "c1".to_owned(),
            runtime_id: Some("app:linux:debian".to_owned()),
            generation: Some("1".to_owned()),
            execution_id: None,
        };
        {
            let mut inner = plane.inner.lock().unwrap();
            inner.state.roots.insert(
                "root-1".to_owned(),
                RootScope {
                    profile: "work".to_owned(),
                    runtime_id: "app:linux:debian".to_owned(),
                    receipt_scope: "a".repeat(64),
                    binding_epoch: "ep-1".to_owned(),
                    owner: owner.clone(),
                },
            );
            inner.state.nodes.insert(
                "root-1".to_owned(),
                TeamNodeRecord {
                    session_id: "root-1".to_owned(),
                    root_session_id: "root-1".to_owned(),
                    parent_session_id: None,
                    depth: 0,
                    profile_id: "root".to_owned(),
                    agent_kind: "CODEX".to_owned(),
                    model_id: "m".to_owned(),
                    title: "Main".to_owned(),
                    status: TeamNodeStatus::Running,
                    turn_count: 1,
                    read_only: false,
                    worktree_path: None,
                    binding_epoch: "ep-1".to_owned(),
                    native_owner: Some(owner.clone()),
                    last_native_turn_id: Some("turn-1".to_owned()),
                    last_summary: String::new(),
                    error: None,
                    error_code: None,
                    capabilities: TeamProviderCapabilities::default(),
                    checkpoints: vec![],
                    last_triggered_by: None,
                    last_heartbeat_ms: 10,
                    created_at_ms: 10,
                    updated_at_ms: 10,
                },
            );
            inner.state.nodes.insert(
                "child-1".to_owned(),
                TeamNodeRecord {
                    session_id: "child-1".to_owned(),
                    root_session_id: "root-1".to_owned(),
                    parent_session_id: Some("root-1".to_owned()),
                    depth: 1,
                    profile_id: "worker".to_owned(),
                    agent_kind: "CLAUDE".to_owned(),
                    model_id: "m2".to_owned(),
                    title: "Worker".to_owned(),
                    status: TeamNodeStatus::Running,
                    turn_count: 2,
                    read_only: true,
                    worktree_path: None,
                    binding_epoch: "ep-1".to_owned(),
                    native_owner: Some(owner),
                    last_native_turn_id: Some("turn-2".to_owned()),
                    last_summary: "Scanning repo".to_owned(),
                    error: None,
                    error_code: None,
                    capabilities: TeamProviderCapabilities::default(),
                    checkpoints: vec![],
                    last_triggered_by: None,
                    last_heartbeat_ms: 20,
                    created_at_ms: 20,
                    updated_at_ms: 20,
                },
            );
        }

        let tree = execute_action(
            &plane,
            SubagentScheduleAction::RenderStatus {
                caller: "root-1".to_owned(),
                epoch: "ep-1".to_owned(),
                target: None,
            },
        )
        .unwrap();
        assert_eq!(tree["rootSessionId"], "root-1");
        assert_eq!(tree["hasActiveDescendants"], true);
        assert_eq!(tree["structured"]["active_children"], 1);
        assert_eq!(tree["structured"]["terminal_children"], 0);
        let sessions = tree["structured"]["sessions"].as_array().unwrap();
        assert_eq!(sessions.len(), 2);
        assert!(sessions[0].get("native_owner").is_none());
        assert!(sessions[0].get("binding_epoch").is_none());
        assert!(tree["text"].as_str().unwrap().contains("child-1 (depth=1, Worker): RUNNING, turns=2"));

        let single = execute_action(
            &plane,
            SubagentScheduleAction::RenderStatus {
                caller: "root-1".to_owned(),
                epoch: "ep-1".to_owned(),
                target: Some("child-1".to_owned()),
            },
        )
        .unwrap();
        assert!(single["text"].as_str().unwrap().contains("Scanning repo"));
        assert!(single["structured"]["guidance"].as_str().is_some());
    }
}
