//! Native Claude Code `TodoWrite` and `TaskCreate` / `TaskUpdate` projection into `SessionPlan`.

use crate::session_runtime::{

    types::{PlanEntry, SessionDelta, SessionKey, SessionPlan},
};
use serde_json::{Map, Value, json};
use super::ClaudeEventStore;

const TODO_PLAN_ID: &str = "claude-todos";
const TASK_PLAN_ID: &str = "claude-tasks";

/// Normalizes Claude Code todo/task status strings onto the shared `PlanEntry.status` vocabulary.
fn normalize_status(raw: Option<&str>) -> &'static str {
    match raw.map(str::trim).unwrap_or("pending") {
        "in_progress" | "inProgress" | "in-progress" => "in_progress",
        "completed" | "done" => "completed",
        "cancelled" | "canceled" => "cancelled",
        "deleted" => "deleted",
        _ => "pending",
    }
}

/// Projects a Claude Code `TodoWrite`, `TaskCreate`, or `TaskUpdate` `tool_use` input
/// into `SessionDelta::PlanUpdated` / `SessionDelta::PlanRemoved`.
pub(super) fn project_tool_use_plan(
    store: &ClaudeEventStore<'_>,
    key: &SessionKey,
    tool_use_id: &str,
    tool_name: &str,
    input: &Value,
) {
    match tool_name {
        "TodoWrite" => project_todo_write(store, key, input),
        "TaskCreate" => project_task_create(store, key, tool_use_id, input),
        "TaskUpdate" => project_task_update(store, key, input),
        _ => {}
    }
}

/// Reconciles a paired `TaskCreate` `tool_result` so its canonical server-assigned `task.id`
/// replaces the provisional `tool_use_id` key stored when `TaskCreate` was emitted.
pub(super) fn project_tool_result_plan(
    store: &ClaudeEventStore<'_>,
    key: &SessionKey,
    tool_use_id: &str,
    is_error: bool,
    tool_use_result: &Value,
    result_text: &str,
) {
    if tool_use_id.is_empty() {
        return;
    }
    let mut tasks = read_tracked_tasks(store, key);
    let Some(pos) = tasks.iter().position(|t| t["id"].as_str() == Some(tool_use_id)) else {
        return;
    };
    if is_error {
        tasks.remove(pos);
        commit_tracked_tasks(store, key, tasks);
        return;
    }
    let resolved_id = tool_use_result["task"]["id"]
        .as_str()
        .or_else(|| tool_use_result["id"].as_str())
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_owned)
        .or_else(|| {
            serde_json::from_str::<Value>(result_text).ok().and_then(|parsed| {
                parsed["task"]["id"]
                    .as_str()
                    .or_else(|| parsed["id"].as_str())
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .map(str::to_owned)
            })
        });
    let Some(canonical_id) = resolved_id else {
        return;
    };
    if canonical_id == tool_use_id {
        return;
    }
    if let Some(obj) = tasks[pos].as_object_mut() {
        obj.insert("id".to_owned(), Value::String(canonical_id));
    }
    commit_tracked_tasks(store, key, tasks);
}

fn parse_todo_write_entries(input: &Value) -> Option<Vec<PlanEntry>> {
    let items = input.get("todos").and_then(Value::as_array)?;
    let entries: Vec<PlanEntry> = items
        .iter()
        .filter_map(|item| {
            let obj = item.as_object()?;
            let status = normalize_status(obj.get("status").and_then(Value::as_str));
            if status == "deleted" {
                return None;
            }
            let active_form = obj
                .get("activeForm")
                .or_else(|| obj.get("active_form"))
                .and_then(Value::as_str)
                .map(str::trim)
                .filter(|s| !s.is_empty());
            let content = obj
                .get("content")
                .and_then(Value::as_str)
                .map(str::trim)
                .filter(|s| !s.is_empty());
            let display = if status == "in_progress" {
                active_form.or(content)?
            } else {
                content.or(active_form)?
            };
            let priority = obj
                .get("priority")
                .and_then(Value::as_str)
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(str::to_owned);
            Some(PlanEntry {
                content: display.to_owned(),
                status: status.to_owned(),
                priority,
            })
        })
        .collect();
    Some(entries)
}

fn project_todo_write(store: &ClaudeEventStore<'_>, key: &SessionKey, input: &Value) {
    let Some(entries) = parse_todo_write_entries(input) else { return; };
    if entries.is_empty() {
        store.apply_delta(
            key,
            SessionDelta::PlanRemoved {
                plan_id: TODO_PLAN_ID.to_owned(),
            },
        );
    } else {
        store.apply_delta(
            key,
            SessionDelta::PlanUpdated {
                plan: SessionPlan {
                    plan_id: TODO_PLAN_ID.to_owned(),
                    kind: "items".to_owned(),
                    explanation: None,
                    entries,
                    markdown: None,
                    path: None,
                },
            },
        );
    }
}

fn project_task_create(store: &ClaudeEventStore<'_>, key: &SessionKey, tool_use_id: &str, input: &Value) {
    let Some(obj) = input.as_object() else {
        return;
    };
    let subject = obj
        .get("subject")
        .or_else(|| obj.get("content"))
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty());
    let active_form = obj
        .get("activeForm")
        .or_else(|| obj.get("active_form"))
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty());
    let Some(subject_text) = subject.or(active_form) else {
        return;
    };
    let priority = obj
        .get("metadata")
        .and_then(|m| m.get("priority"))
        .or_else(|| obj.get("priority"))
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty());

    let mut tasks = read_tracked_tasks(store, key);
    let task_id = if tool_use_id.is_empty() {
        format!("task-{}", tasks.len() + 1)
    } else {
        tool_use_id.to_owned()
    };
    let mut entry = Map::new();
    entry.insert("id".to_owned(), Value::String(task_id.clone()));
    entry.insert("subject".to_owned(), Value::String(subject_text.to_owned()));
    if let Some(af) = active_form {
        entry.insert("activeForm".to_owned(), Value::String(af.to_owned()));
    }
    entry.insert("status".to_owned(), Value::String("pending".to_owned()));
    if let Some(p) = priority {
        entry.insert("priority".to_owned(), Value::String(p.to_owned()));
    }
    if let Some(existing) = tasks.iter_mut().find(|t| t["id"].as_str() == Some(task_id.as_str())) {
        *existing = Value::Object(entry);
    } else {
        tasks.push(Value::Object(entry));
    }
    commit_tracked_tasks(store, key, tasks);
}

fn project_task_update(store: &ClaudeEventStore<'_>, key: &SessionKey, input: &Value) {
    let Some(obj) = input.as_object() else {
        return;
    };
    let Some(task_id) = obj
        .get("taskId")
        .or_else(|| obj.get("id"))
        .or_else(|| obj.get("task_id"))
        .and_then(|v| {
            v.as_str()
                .map(str::to_owned)
                .or_else(|| v.as_u64().map(|n| n.to_string()))
                .or_else(|| v.as_i64().map(|n| n.to_string()))
        })
        .filter(|s| !s.trim().is_empty())
    else {
        return;
    };

    let mut tasks = read_tracked_tasks(store, key);
    let next_status = obj
        .get("status")
        .and_then(Value::as_str)
        .map(|s| normalize_status(Some(s)));
    let Some(pos) = tasks.iter().position(|t| t["id"].as_str() == Some(task_id.as_str())) else {
        return;
    };
    if next_status == Some("deleted") {
        tasks.remove(pos);
        commit_tracked_tasks(store, key, tasks);
        return;
    }
    if let Some(entry) = tasks[pos].as_object_mut() {
        if let Some(st) = next_status {
            entry.insert("status".to_owned(), Value::String(st.to_owned()));
        }
        if let Some(subj) = obj
            .get("subject")
            .or_else(|| obj.get("content"))
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|s| !s.is_empty())
        {
            entry.insert("subject".to_owned(), Value::String(subj.to_owned()));
        }
        if let Some(af) = obj
            .get("activeForm")
            .or_else(|| obj.get("active_form"))
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|s| !s.is_empty())
        {
            entry.insert("activeForm".to_owned(), Value::String(af.to_owned()));
        }
        if let Some(p) = obj
            .get("metadata")
            .and_then(|m| m.get("priority"))
            .or_else(|| obj.get("priority"))
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|s| !s.is_empty())
        {
            entry.insert("priority".to_owned(), Value::String(p.to_owned()));
        }
    }
    commit_tracked_tasks(store, key, tasks);
}

fn read_tracked_tasks(store: &ClaudeEventStore<'_>, key: &SessionKey) -> Vec<Value> {
    store
        .snapshot(key)
        .and_then(|snap| snap.native_ext.get("claudeTasks").and_then(Value::as_array).cloned())
        .unwrap_or_default()
}

fn tracked_task_entries(tasks: &[Value]) -> Vec<PlanEntry> {
    let entries: Vec<PlanEntry> = tasks
        .iter()
        .filter_map(|t| {
            let status = normalize_status(t["status"].as_str());
            if status == "deleted" {
                return None;
            }
            let subject = t["subject"].as_str().map(str::trim).filter(|s| !s.is_empty());
            let active_form = t["activeForm"].as_str().map(str::trim).filter(|s| !s.is_empty());
            let display = if status == "in_progress" {
                active_form.or(subject)?
            } else {
                subject.or(active_form)?
            };
            let priority = t["priority"]
                .as_str()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(str::to_owned);
            Some(PlanEntry {
                content: display.to_owned(),
                status: status.to_owned(),
                priority,
            })
        })
        .collect();
    entries
}

/// Recover only actual persisted native TodoWrite input or the native task-ID
/// ledger of an old snapshot. Do not guess a task list from unrelated tools.
pub(crate) fn recover_legacy_plans(snapshot: &mut crate::session_runtime::types::SessionSnapshot) {
    if !snapshot.plans.is_empty() { return; }
    if let Some(tool) = snapshot.messages.iter().rev().flat_map(|message| message.tool_calls.iter().rev())
        .find(|tool| tool.name == "TodoWrite" && !matches!(tool.status.to_ascii_uppercase().as_str(), "FAILED" | "ERROR" | "REJECTED" | "CANCELED" | "CANCELLED" | "ABORTED")) {
        let input = tool.meta.get("input").unwrap_or(&tool.meta);
        let raw_input = tool.meta.get("inputRaw").and_then(Value::as_str).and_then(|raw| serde_json::from_str::<Value>(raw).ok());
        if let Some(entries) = parse_todo_write_entries(input).or_else(|| raw_input.as_ref().and_then(parse_todo_write_entries)).filter(|entries| !entries.is_empty()) {
            snapshot.plans.push(SessionPlan { plan_id: TODO_PLAN_ID.into(), kind: "items".into(),
                explanation: None, entries, markdown: None, path: None });
        }
    }
    if let Some(tasks) = snapshot.native_ext.get("claudeTasks").and_then(Value::as_array) {
        let entries = tracked_task_entries(tasks);
        if !entries.is_empty() {
            snapshot.plans.push(SessionPlan { plan_id: TASK_PLAN_ID.into(), kind: "items".into(),
                explanation: None, entries, markdown: None, path: None });
        }
    }
}

fn commit_tracked_tasks(store: &ClaudeEventStore<'_>, key: &SessionKey, tasks: Vec<Value>) {
    store.apply_delta(
        key,
        SessionDelta::NativeExtPatched {
            patch: json!({ "claudeTasks": tasks }),
        },
    );
    let entries = tracked_task_entries(&tasks);
    if entries.is_empty() {
        store.apply_delta(
            key,
            SessionDelta::PlanRemoved {
                plan_id: TASK_PLAN_ID.to_owned(),
            },
        );
    } else {
        store.apply_delta(
            key,
            SessionDelta::PlanUpdated {
                plan: SessionPlan {
                    plan_id: TASK_PLAN_ID.to_owned(),
                    kind: "items".to_owned(),
                    explanation: None,
                    entries,
                    markdown: None,
                    path: None,
                },
            },
        );
    }
}
