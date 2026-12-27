//! Driver-agnostic projection helpers for canonical `SessionSubagent` and DSH `SessionPlan` deltas.

use serde_json::Value;

use super::super::{
    store::SessionStore,
    subagent_types::SessionSubagent,
    types::{now_ms, PlanEntry, SessionDelta, SessionKey, SessionPlan, ToolRecord, ToolStatus},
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
        Some("failed" | "error") => "failed".to_owned(),
        Some("canceled" | "cancelled" | "aborted" | "stopped") => "canceled".to_owned(),
        _ => "running".to_owned(),
    }
}

/// Project an ACP `subagent_update` notification into a canonical `SessionDelta::SubagentUpdated`.
pub(crate) fn project_acp_subagent(store: &SessionStore, key: &SessionKey, update: &Value) {
    let Some(subagent_id) = non_empty_str(
        update,
        &["subagentId", "childSessionId", "sessionId", "id"],
    ) else {
        return;
    };
    let child_session_id = non_empty_str(
        update,
        &["childSessionId", "sessionId", "subagentId"],
    )
    .map(str::to_owned);
    let role = non_empty_str(
        update,
        &["role", "name", "title", "agentRole", "subagentType"],
    )
    .map(str::to_owned);
    let agent_type = non_empty_str(update, &["agentType", "subagentType", "kind"])
        .map(str::to_owned);
    let task_prompt = non_empty_str(
        update,
        &["taskPrompt", "prompt", "task", "description", "message"],
    )
    .map(str::to_owned);
    let result_summary = non_empty_str(update, &["resultSummary", "summary", "output", "error"])
        .map(str::to_owned);
    let turn_id = non_empty_str(update, &["turnId", "turn_id"]).map(str::to_owned);
    let status = normalize_subagent_status(non_empty_str(update, &["status", "state", "phase"]));
    let updated_at_ms = update
        .get("updatedAtMs")
        .or_else(|| update.get("timestampMs"))
        .and_then(Value::as_i64)
        .unwrap_or_else(now_ms);
    let can_cancel = update
        .get("canCancel")
        .and_then(Value::as_bool)
        .unwrap_or(status == "running" || status == "waiting_approval" || status == "waiting_input");
    store.apply_delta(
        key,
        SessionDelta::SubagentUpdated {
            subagent: SessionSubagent {
                subagent_id: subagent_id.to_owned(),
                child_session_id,
                role,
                agent_type,
                status,
                task_prompt,
                result_summary,
                turn_id,
                updated_at_ms,
                can_cancel,
            },
        },
    );
}

fn is_subagent_tool(tool: &ToolRecord) -> bool {
    if tool.kind.eq_ignore_ascii_case("subagent") {
        return true;
    }
    matches!(
        tool.name.trim().to_ascii_lowercase().as_str(),
        "spawn_agent"
            | "wait_agent"
            | "send_input"
            | "close_agent"
            | "resume_agent"
            | "agent"
            | "task"
            | "subagent"
    )
}

/// Build a canonical `SessionSubagent` from a Codex / OpenCode / Claude subagent `ToolRecord`.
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
            "subagent_type",
            "subagentType",
            "description",
            "name",
        ],
    )
    .map(str::to_owned);
    let agent_type = non_empty_str(
        meta,
        &["agentType", "subagent_type", "subagentType", "agent_type"],
    )
    .map(str::to_owned);
    let task_prompt = non_empty_str(
        meta,
        &["prompt", "task", "message", "description", "input"],
    )
    .map(str::to_owned)
    .or_else(|| {
        tool.command
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_owned)
    });
    let result_summary = {
        let trimmed = tool.output.trim();
        if trimmed.is_empty() {
            None
        } else {
            Some(trimmed.chars().take(240).collect())
        }
    };
    let status = match tool.status {
        ToolStatus::Pending | ToolStatus::Running => "running",
        ToolStatus::Completed => "completed",
        ToolStatus::Failed => "failed",
        ToolStatus::Cancelled => "canceled",
    }
    .to_owned();
    let can_cancel = matches!(tool.status, ToolStatus::Pending | ToolStatus::Running);
    Some(SessionSubagent {
        subagent_id,
        child_session_id,
        role,
        agent_type,
        status,
        task_prompt,
        result_summary,
        turn_id: turn_id.map(str::to_owned),
        updated_at_ms: now_ms(),
        can_cancel,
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

/// Project DSH `projections.values.todos` directly into canonical `SessionPlan`.
pub(crate) fn project_dsh_todos(store: &SessionStore, key: &SessionKey, todos: &Value) {
    let Some(items) = todos.as_array() else {
        return;
    };
    let entries: Vec<PlanEntry> = items
        .iter()
        .filter_map(|item| {
            let content = non_empty_str(item, &["content", "title", "subject", "step", "text"])?;
            let status = if let Some(raw) = non_empty_str(item, &["status", "state"]) {
                raw.to_owned()
            } else if item
                .get("completed")
                .or_else(|| item.get("done"))
                .and_then(Value::as_bool)
                .unwrap_or(false)
            {
                "completed".to_owned()
            } else {
                "pending".to_owned()
            };
            let priority = non_empty_str(item, &["priority"]).map(str::to_owned);
            Some(PlanEntry {
                content: content.to_owned(),
                status,
                priority,
            })
        })
        .collect();
    if entries.is_empty() {
        store.apply_delta(
            key,
            SessionDelta::PlanRemoved {
                plan_id: "dsh-todos".to_owned(),
            },
        );
    } else {
        store.apply_delta(
            key,
            SessionDelta::PlanUpdated {
                plan: SessionPlan {
                    plan_id: "dsh-todos".to_owned(),
                    explanation: None,
                    markdown: None,
                    entries,
                },
            },
        );
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::session_runtime::types::ProviderId;
    use serde_json::json;

    #[test]
    fn projects_acp_subagent_and_dsh_todos_into_snapshot() {
        let store = SessionStore::new();
        let key = SessionKey::new(ProviderId::Acp, "default", "conv-1");
        project_acp_subagent(
            &store,
            &key,
            &json!({
                "subagentId": "sa-9",
                "childSessionId": "child-9",
                "role": "Researcher",
                "status": "running",
                "prompt": "Check docs"
            }),
        );
        project_dsh_todos(
            &store,
            &key,
            &json!([
                { "title": "Inspect bridge", "completed": true },
                { "title": "Wire Android", "status": "in_progress" }
            ]),
        );

        let snap = store.snapshot(&key).expect("snapshot");
        assert_eq!(snap.subagents.len(), 1);
        assert_eq!(snap.subagents[0].subagent_id, "sa-9");
        assert_eq!(snap.subagents[0].child_session_id.as_deref(), Some("child-9"));
        assert_eq!(snap.plans.len(), 1);
        assert_eq!(snap.plans[0].plan_id, "dsh-todos");
        assert_eq!(snap.plans[0].entries.len(), 2);
        assert_eq!(snap.plans[0].entries[0].status, "completed");
        assert_eq!(snap.plans[0].entries[1].status, "in_progress");
    }

    #[test]
    fn projects_codex_tool_record_into_canonical_subagent() {
        let tool = ToolRecord {
            id: "call-1".to_owned(),
            kind: "subagent".to_owned(),
            name: "spawn_agent".to_owned(),
            status: ToolStatus::Running,
            command: Some("Audit store.rs".to_owned()),
            output: String::new(),
            exit_code: None,
            meta: json!({
                "childThreadId": "thr-child-42",
                "role": "explorer",
                "prompt": "Audit store.rs"
            }),
        };
        let sub = build_tool_subagent(&tool, Some("turn-7")).expect("subagent");
        assert_eq!(sub.subagent_id, "thr-child-42");
        assert_eq!(sub.child_session_id.as_deref(), Some("thr-child-42"));
        assert_eq!(sub.turn_id.as_deref(), Some("turn-7"));
        assert_eq!(sub.status, "running");
        assert!(sub.can_cancel);
    }
}
