//! Driver-agnostic projection helpers for canonical `SessionSubagent` and DSH `SessionPlan` deltas.

use serde_json::Value;

use super::super::{
    store::SessionStore,
    subagent_types::{AcpSubagentActivity, AcpSubagentState, SessionSubagent},
    types::{now_ms, PlanEntry, SessionDelta, SessionKey, SessionPlan, ToolRecord},
};

fn non_empty_str<'a>(val: &'a Value, keys: &[&str]) -> Option<&'a str> {
    keys.iter()
        .find_map(|k| val.get(*k).and_then(Value::as_str))
        .map(str::trim)
        .filter(|s| !s.is_empty())
}

fn normalize_subagent_status(raw: Option<&str>) -> String {
    match raw.map(|s| s.trim().to_ascii_lowercase()).as_deref() {
        Some("running" | "in_progress" | "inprogress" | "started" | "active" | "pending") => {
            "running".to_owned()
        }
        Some("waiting_approval" | "awaiting_approval" | "waitingapproval") => {
            "waiting_approval".to_owned()
        }
        Some("waiting_input" | "awaiting_input" | "waitinginput") => "waiting_input".to_owned(),
        Some("completed" | "done" | "success" | "succeeded") => "completed".to_owned(),
        Some("failed" | "error" | "errored") => "failed".to_owned(),
        Some("canceled" | "cancelled" | "aborted" | "stopped" | "terminated" | "interrupted" | "shutdown") => {
            "canceled".to_owned()
        }
        _ => "unknown".to_owned(),
    }
}

/// Project an ACP v1 `subagent_update` notification into a canonical `SessionDelta::SubagentUpdated`.
///
/// Follows ACP v1 `SubagentUpdate` JSON Merge Patch semantics:
/// - Standard foreground state uses nested `state.state`; legacy status
///   spellings are display-only compatibility.
/// - Omitted state preserves; explicit null or unknown removes confirmation.
pub(crate) fn project_acp_subagent(store: &SessionStore, key: &SessionKey, update: &Value) {
    project_acp_subagent_owned(store, key, update, None);
}

pub(crate) fn project_acp_subagent_owned(store: &SessionStore, key: &SessionKey, update: &Value, execution: Option<&str>) {
    let Some(subagent_id) = non_empty_str(
        update,
        &["sessionId", "subagentId", "childSessionId", "id"],
    ) else {
        return;
    };
    let child_session_id = non_empty_str(
        update,
        &["sessionId", "childSessionId", "subagentId"],
    )
    .map(str::to_owned);
    let role = non_empty_str(
        update,
        &["title", "role", "name", "agentRole", "subagentType"],
    )
    .map(str::to_owned);
    let agent_type = non_empty_str(update, &["agentType", "subagentType", "kind"])
        .map(str::to_owned);
    let task_prompt = non_empty_str(
        update,
        &["description", "taskPrompt", "prompt", "task", "message"],
    )
    .map(str::to_owned);

    let state_obj = update.get("state").and_then(Value::as_object);
    if update["sessionId"].as_str() == Some(key.conversation_id.as_str()) { return; }
    let standard_child = update["sessionId"].as_str() == Some(subagent_id);
    let standard_state = if standard_child {
        if let Some(raw) = update.get("state") {
            if raw.is_null() { Some(AcpSubagentState::Unconfirmed) }
            else if raw["status"].is_string() && raw["state"].is_null() {
                // Legacy status is display-only. If this explicit nonstandard
                // replacement arrives for an already confirmed native child,
                // stop claiming the old foreground state rather than inventing
                // idle/terminal success from an unrelated status spelling.
                execution.filter(|exec| store.inspect_snapshot(key, |s| s.subagents.iter().any(|row|
                    row.subagent_id == subagent_id && row.acp_activity.as_ref().is_some_and(|activity|
                        activity.execution_id.as_deref() == Some(*exec)))).unwrap_or(false))
                    .map(|_| AcpSubagentState::Unconfirmed)
            } else { Some(match raw["state"].as_str() {
                Some("running") => AcpSubagentState::Running,
                Some("requires_action") => AcpSubagentState::RequiresAction,
                Some("idle") => AcpSubagentState::Idle,
                _ => AcpSubagentState::Unknown,
            }) }
        } else { None }
    } else { None };
    let status = if let Some(phase) = standard_state {
        match phase {
            AcpSubagentState::Running => "running",
            AcpSubagentState::RequiresAction => "waiting_input",
            AcpSubagentState::Unknown | AcpSubagentState::Unconfirmed => "unknown",
            AcpSubagentState::Idle => match update["state"]["stopReason"].as_str() {
                Some("error") => "failed",
                Some("cancelled" | "canceled") => "canceled",
                Some("end_turn") => "completed",
                _ => "idle",
            },
        }.to_owned()
    } else if let Some(st) = state_obj {
        let st_val = st.get("status").and_then(Value::as_str).map(|s| s.trim().to_ascii_lowercase());
        let stop_reason = st.get("stopReason").and_then(Value::as_str).map(|s| s.trim().to_ascii_lowercase());
        match (st_val.as_deref(), stop_reason.as_deref()) {
            (_, Some("error" | "failed")) => "failed".to_owned(),
            (_, Some("cancelled" | "canceled" | "aborted")) => "canceled".to_owned(),
            (Some("idle"), _) => "completed".to_owned(),
            (Some(other), _) => normalize_subagent_status(Some(other)),
            (None, Some("end_turn" | "completed" | "max_tokens")) => "completed".to_owned(),
            (None, _) => "unknown".to_owned(),
        }
    } else if update.get("state").is_some_and(Value::is_null) {
        // ACP spec: `state: null` clears unconfirmed activity without asserting idle.
        "unknown".to_owned()
    } else {
        normalize_subagent_status(non_empty_str(update, &["status", "phase"]))
    };

    let result_summary = state_obj
        .and_then(|st| st.get("error"))
        .and_then(|err| err.get("message").and_then(Value::as_str).or_else(|| err.as_str()))
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .or_else(|| non_empty_str(update, &["resultSummary", "summary", "output", "error"]))
        .map(str::to_owned);
    let turn_id = non_empty_str(update, &["turnId", "turn_id"]).map(str::to_owned);
    let updated_at_ms = update
        .get("updatedAtMs")
        .or_else(|| update.get("timestampMs"))
        .and_then(Value::as_i64)
        .unwrap_or_else(now_ms);
    let can_cancel = update
        .get("capabilities")
        .and_then(|c| c.get("cancel"))
        .map(|v| !v.is_null() && v.as_bool() != Some(false))
        .or_else(|| update.get("canCancel").and_then(Value::as_bool))
        .unwrap_or(status == "running" || status == "waiting_approval" || status == "waiting_input");

    // The genuine standard child ID is the parent session's announcement,
    // not a tool/task ID. The caller supplies the existing live native execution
    // only after confirming the connection and its parent route.
    let standard_patch = standard_child && (standard_state.is_some() || update.get("state").is_none() &&
        (execution.is_some() || store.inspect_snapshot(key, |s| s.subagents.iter().any(|row|
            row.subagent_id == subagent_id && row.acp_activity.is_some())).unwrap_or(false)));
    let acp_activity = standard_patch.then(|| AcpSubagentActivity {
        execution_id: execution.map(str::to_owned),
        state: standard_state,
        can_cancel: update.get("capabilities").map(|caps| caps["cancel"].is_object()),
    });
    let parent_tool_call_id = non_empty_str(
        update,
        &["parentToolCallId", "parent_tool_call_id", "toolCallId", "tool_call_id"],
    )
    .map(str::to_owned);
    let delta = SessionDelta::SubagentUpdated {
            subagent: SessionSubagent {
                subagent_id: subagent_id.to_owned(),
                child_session_id,
                parent_tool_call_id,
                role,
                agent_type,
                status,
                task_prompt,
                result_summary,
                turn_id,
                updated_at_ms,
                can_cancel,
                duration_ms: None,
                child_activity: None,
                acp_activity,
            },
        };
    if let Some(execution) = execution {
        store.apply_delta_if(key, delta, |current| current.is_some_and(|s|
            s.native_ext["executionId"].as_str() == Some(execution)));
    } else {
        store.apply_delta(key, delta);
    }
}

/// Build a canonical `SessionSubagent` from Claude Code background task events
/// (`task_started`, `task_progress`, `task_updated`, `task_notification`).
pub(crate) fn build_claude_task_subagent(ev: &Value) -> Option<SessionSubagent> {
    let task_id = non_empty_str(ev, &["task_id", "taskId"])?;
    let tool_use_id = non_empty_str(ev, &["tool_use_id", "toolUseId"]);
    let subagent_id = tool_use_id.unwrap_or(task_id).to_owned();
    let subtype = ev["subtype"].as_str().unwrap_or("");
    let raw_status = non_empty_str(ev, &["status"]);
    let status = match subtype {
        "task_started" | "task_progress" => {
            let norm = normalize_subagent_status(raw_status);
            if norm == "unknown" { "running".to_owned() } else { norm }
        }
        "task_notification" => {
            let norm = normalize_subagent_status(raw_status);
            if norm == "unknown" { "completed".to_owned() } else { norm }
        }
        _ => normalize_subagent_status(raw_status),
    };
    let role = non_empty_str(ev, &["subagent_type", "subagentType", "description"])
        .map(str::to_owned);
    let agent_type = non_empty_str(ev, &["subagent_type", "subagentType"]).map(str::to_owned);
    let task_prompt = non_empty_str(ev, &["description", "prompt"]).map(str::to_owned);
    let result_summary = non_empty_str(ev, &["summary", "output", "error"]).map(str::to_owned);
    let can_cancel = status == "running";
    Some(SessionSubagent {
        subagent_id,
        child_session_id: Some(task_id.to_owned()),
        parent_tool_call_id: tool_use_id.map(str::to_owned),
        role,
        agent_type,
        status,
        task_prompt,
        result_summary,
        turn_id: None,
        updated_at_ms: now_ms(),
        can_cancel,
        duration_ms: None,
        child_activity: None,
        acp_activity: None,
    })
}

fn is_subagent_tool(tool: &ToolRecord) -> bool {
    if matches!(tool.kind.trim().to_ascii_lowercase().as_str(), "subagent" | "collab_agent_tool_call" | "collab_agent") {
        return true;
    }
    matches!(
        tool.name.trim().to_ascii_lowercase().as_str(),
        "spawn_agent"
            | "wait_agent"
            | "send_input"
            | "close_agent"
            | "resume_agent"
            | "followup_task"
            | "interrupt_agent"
            | "agent"
            | "task"
            | "subagent"
            | "collab_agent_tool_call"
            | "invoke_subagent"
    )
}

/// Build a canonical `SessionSubagent` from a Codex / OpenCode subagent `ToolRecord`.
pub(crate) fn build_tool_subagent(
    tool: &ToolRecord,
    turn_id: Option<&str>,
) -> Option<SessionSubagent> {
    if !is_subagent_tool(tool) {
        return None;
    }
    let meta = &tool.meta;
    let child_session_id = non_empty_str(
        meta,
        &[
            "childThreadId",
            "childConversationId",
            "childSessionId",
            "sessionId",
            "subagentSessionId",
            "threadId",
            "agentId",
            "subagentId",
        ],
    )
    .or_else(|| {
        meta.get("receiverThreadIds")
            .and_then(Value::as_array)
            .and_then(|arr| arr.first())
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|s| !s.is_empty())
    })
    .map(str::to_owned);
    let subagent_id = child_session_id
        .clone()
        .unwrap_or_else(|| tool.id.clone());
    if subagent_id.trim().is_empty() {
        return None;
    }
    let role = non_empty_str(
        meta,
        &[
            "role",
            "agentRole",
            "subagentRole",
            "subagent_type",
            "subagentType",
            "description",
            "name",
        ],
    )
    .map(str::to_owned)
    .or_else(|| {
        let trimmed = tool.name.trim();
        (!trimmed.is_empty() && !trimmed.eq_ignore_ascii_case("subagent"))
            .then(|| trimmed.to_owned())
    });
    let agent_type = non_empty_str(
        meta,
        &["agentType", "subagent_type", "subagentType", "agent_type", "provider"],
    )
    .map(str::to_owned);
    let task_prompt = non_empty_str(
        meta,
        &["taskPrompt", "prompt", "task", "message", "description", "input"],
    )
    .map(str::to_owned)
    .or_else(|| {
        tool.command
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_owned)
    });
    let result_summary = non_empty_str(meta, &["resultSummary"]).map(str::to_owned).or_else(|| {
        let trimmed = tool.output.trim();
        if trimmed.is_empty() {
            None
        } else {
            Some(trimmed.chars().take(280).collect())
        }
    });
    let status = {
        let norm = normalize_subagent_status(Some(&tool.status));
        if norm == "unknown" { "running".to_owned() } else { norm }
    };
    let parent_tool_call_id = non_empty_str(
        meta,
        &["parentToolCallId", "parent_tool_call_id", "toolCallId", "tool_call_id"],
    )
    .map(str::to_owned)
    .or_else(|| {
        let trimmed = tool.id.trim();
        (!trimmed.is_empty()).then(|| trimmed.to_owned())
    });
    let can_cancel = status == "running";
    Some(SessionSubagent {
        subagent_id,
        child_session_id,
        parent_tool_call_id,
        role,
        agent_type,
        status,
        task_prompt,
        result_summary,
        turn_id: turn_id.map(str::to_owned),
        updated_at_ms: now_ms(),
        can_cancel,
        duration_ms: meta.get("durationMs").and_then(Value::as_i64).filter(|value| *value >= 0),
        child_activity: meta.get("childActivity").and_then(|value| serde_json::from_value(value.clone()).ok()),
        acp_activity: None,
    })
}

pub(crate) fn project_tool_subagent(
    store: &SessionStore,
    key: &SessionKey,
    tool: &ToolRecord,
    turn_id: Option<&str>,
) {
    if let Some(subagent) = build_tool_subagent(tool, turn_id) {
        store.apply_delta(key, SessionDelta::SubagentUpdated { subagent });
    }
}

/// The native DSH todos projection is a whole-list replacement. Missing or
/// malformed data is not a removal; only the explicit null/empty projection is.
pub(crate) const DSH_TODOS_PLAN_ID: &str = "dsh-todos";
pub(crate) fn dsh_todos_plan(todos: &Value) -> Option<Option<SessionPlan>> {
    if todos.is_null() { return Some(None); }
    let items = todos.as_array()?;
    if items.is_empty() { return Some(None); }
    let entries: Option<Vec<PlanEntry>> = items.iter().map(|item| {
        let content = item.get("content")?.as_str()?.trim();
        if content.is_empty() { return None; }
        let status = item.get("status")?.as_str()?;
        if !matches!(status, "pending" | "in_progress" | "completed") { return None; }
        Some(PlanEntry { content: content.to_owned(), status: status.to_owned(), priority: None })
    }).collect();
    Some(Some(SessionPlan {
        plan_id: DSH_TODOS_PLAN_ID.to_owned(),
        kind: "items".to_owned(), path: None, explanation: None, markdown: None,
        entries: entries?,
    }))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::session_runtime::types::ProviderId;
    use serde_json::json;

    #[test]
    fn projects_acp_nested_state_and_preserves_status_when_state_omitted() {
        let store = SessionStore::new();
        let key = SessionKey::validated("default", ProviderId::Acp, "conv-1").unwrap();
        project_acp_subagent(
            &store,
            &key,
            &json!({
                "sessionId": "sub-9",
                "title": "Researcher",
                "description": "Check docs",
                "state": { "status": "running" }
            }),
        );
        // Presentation-only patch omitting `state` must preserve `running`.
        project_acp_subagent(
            &store,
            &key,
            &json!({
                "sessionId": "sub-9",
                "description": "Updated description"
            }),
        );
        let mid = store.snapshot(&key).expect("snapshot");
        assert_eq!(mid.subagents[0].status, "running");
        assert_eq!(mid.subagents[0].task_prompt.as_deref(), Some("Updated description"));

        // Nested idle + stopReason=error transitions to failed with error message.
        project_acp_subagent(
            &store,
            &key,
            &json!({
                "sessionId": "sub-9",
                "state": {
                    "status": "idle",
                    "stopReason": "error",
                    "error": { "message": "Timed out" }
                }
            }),
        );
        let done = store.snapshot(&key).expect("snapshot");
        assert_eq!(done.subagents[0].status, "failed");
        assert_eq!(done.subagents[0].result_summary.as_deref(), Some("Timed out"));
        assert!(!done.subagents[0].can_cancel);
    }

    #[test]
    fn official_acp_child_activity_holds_host_after_parent_idle_and_releases_only_on_native_evidence() {
        let store = SessionStore::new();
        let key = SessionKey::validated("default", ProviderId::Acp, "parent").unwrap();
        store.apply_delta(&key, SessionDelta::NativeExtPatched { patch: json!({"executionId":"exec-a","runtimeId":"runtime"}) });
        let update = |payload: Value| project_acp_subagent_owned(&store,&key,&payload,Some("exec-a"));
        update(json!({"sessionId":"child","state":{"state":"running"},"capabilities":{"cancel":{}}}));
        assert_eq!(store.snapshot(&key).unwrap().subagents[0].status,"running");
        assert!(store.any_active_work()); // parent RunState is already idle
        update(json!({"sessionId":"child","title":"worker"}));
        assert!(store.any_active_work());
        update(json!({"sessionId":"child","state":{"state":"requires_action"}}));
        assert_eq!(store.snapshot(&key).unwrap().subagents[0].status,"waiting_input");
        assert!(store.any_active_work());
        update(json!({"sessionId":"child","state":null}));
        let cleared = store.snapshot(&key).unwrap();
        assert_eq!(cleared.subagents[0].status,"unknown");
        assert_eq!(cleared.subagents[0].acp_activity.as_ref().unwrap().state,Some(AcpSubagentState::Unconfirmed));
        assert!(!store.any_active_work());
        update(json!({"sessionId":"child","state":{"state":"running"}}));
        assert!(store.any_active_work());
        update(json!({"sessionId":"child","state":{"state":"idle"}}));
        assert_eq!(store.snapshot(&key).unwrap().subagents[0].status,"idle");
        assert!(!store.any_active_work());
        update(json!({"sessionId":"child","state":{"state":"running"}}));
        update(json!({"sessionId":"child","state":{"state":"idle","stopReason":"error","error":{"message":"native failure"}}}));
        assert_eq!(store.snapshot(&key).unwrap().subagents[0].status,"failed");
        assert!(!store.any_active_work());
        update(json!({"sessionId":"child","state":{"state":"running"}}));
        assert!(store.snapshot(&key).unwrap().subagents[0].result_summary.is_none());
        assert!(store.any_active_work());
        update(json!({"sessionId":"child","state":{"status":"done"}}));
        assert_eq!(store.snapshot(&key).unwrap().subagents[0].status,"unknown");
        assert!(!store.any_active_work());
    }

    #[test]
    fn acp_child_activity_requires_current_native_execution_and_disconnect_does_not_guess_completion() {
        let store = SessionStore::new();
        let key = SessionKey::validated("default", ProviderId::Acp, "parent").unwrap();
        store.apply_delta(&key, SessionDelta::NativeExtPatched { patch: json!({"executionId":"old"}) });
        let active = json!({"sessionId":"child","state":{"state":"running"}});
        project_acp_subagent(&store,&key,&active);
        assert!(!store.any_active_work()); // display-only projection
        project_acp_subagent_owned(&store,&key,&active,Some("old"));
        assert!(store.any_active_work());
        store.apply_delta(&key, SessionDelta::NativeExtPatched { patch: json!({"executionId":"new"}) });
        assert!(!store.any_active_work()); // old receipt cannot hold a new connection
        assert_eq!(store.snapshot(&key).unwrap().subagents[0].status,"unknown");
        project_acp_subagent_owned(&store,&key,&active,Some("old"));
        assert!(!store.any_active_work());
        project_acp_subagent_owned(&store,&key,&active,Some("new"));
        assert!(store.any_active_work());
        store.clear_acp_child_activity(&key,"old");
        assert!(store.any_active_work());
        store.clear_acp_child_activity(&key,"new");
        assert!(!store.any_active_work());
        assert_eq!(store.snapshot(&key).unwrap().subagents[0].status,"unknown");
        project_acp_subagent_owned(&store,&key,&json!({"sessionId":"parent","state":{"state":"running"}}),Some("new"));
        assert!(!store.any_active_work());
    }

    #[test]
    fn projects_claude_background_task_notification_and_dsh_todos() {
        let started = build_claude_task_subagent(&json!({
            "subtype": "task_started",
            "task_id": "bg-1",
            "tool_use_id": "agent-tu-1",
            "subagent_type": "Explore",
            "description": "Audit repo"
        }))
        .expect("started");
        assert_eq!(started.subagent_id, "agent-tu-1");
        assert_eq!(started.parent_tool_call_id.as_deref(), Some("agent-tu-1"));
        assert_eq!(started.status, "running");

        let finished = build_claude_task_subagent(&json!({
            "subtype": "task_notification",
            "task_id": "bg-1",
            "tool_use_id": "agent-tu-1",
            "status": "completed",
            "summary": "Found 2 issues"
        }))
        .expect("finished");
        assert_eq!(finished.status, "completed");
        assert_eq!(finished.result_summary.as_deref(), Some("Found 2 issues"));

        let store = SessionStore::new();
        let key = SessionKey::validated("default", ProviderId::Dsh, "dsh-1").unwrap();
        store.apply_delta(&key, SessionDelta::NativeExtPatched { patch: json!({
            "todos": [
                { "content": "Inspect bridge", "status": "completed" },
                { "content": "Wire Android", "status": "in_progress" }
            ],
            "dshControlSeq": 9
        }) });
        let snap = store.snapshot(&key).expect("snapshot");
        assert_eq!(snap.plans[0].plan_id, "dsh-todos");
        assert_eq!(snap.plans[0].entries.len(), 2);
    }

    #[test]
    fn projects_codex_tool_record_string_status_into_canonical_subagent() {
        let tool = ToolRecord {
            id: "subagent:thr-child-42".to_owned(),
            kind: "subagent".to_owned(),
            name: "explorer".to_owned(),
            status: "RUNNING".to_owned(),
            command: Some("Audit store.rs".to_owned()),
            output: String::new(),
            exit_code: None,
            meta: json!({
                "childThreadId": "thr-child-42",
                "itemType": "collabAgentToolCall"
            }),
        };
        let sub = build_tool_subagent(&tool, Some("turn-7")).expect("subagent");
        assert_eq!(sub.subagent_id, "thr-child-42");
        assert_eq!(sub.child_session_id.as_deref(), Some("thr-child-42"));
        assert_eq!(sub.parent_tool_call_id.as_deref(), Some("subagent:thr-child-42"));
        assert_eq!(sub.role.as_deref(), Some("explorer"));
        assert_eq!(sub.status, "running");
        assert!(sub.can_cancel);
    }

    #[test]
    fn projects_acp_parent_tool_call_id_and_preserves_across_updates() {
        let store = SessionStore::new();
        let key = SessionKey::validated("default", ProviderId::Acp, "parent-acp").unwrap();
        project_acp_subagent(
            &store,
            &key,
            &json!({
                "sessionId": "child-acp-1",
                "parentToolCallId": "tool-call-99",
                "state": { "state": "running" }
            }),
        );
        project_acp_subagent(
            &store,
            &key,
            &json!({
                "sessionId": "child-acp-1",
                "state": { "state": "idle", "stopReason": "end_turn" }
            }),
        );
        let snap = store.snapshot(&key).expect("snapshot");
        assert_eq!(snap.subagents.len(), 1);
        assert_eq!(snap.subagents[0].parent_tool_call_id.as_deref(), Some("tool-call-99"));
        assert_eq!(snap.subagents[0].status, "completed");
    }
}
