//! Native ACP v1/v2 session plan projection.

use crate::session_runtime::{store::SessionStore, types::{SessionDelta, SessionKey}};
use serde_json::{Value, json};

pub(super) fn project_plan(store: &SessionStore, key: &SessionKey, update: &Value, kind: &str) {
    match kind {
        "plan" => {
            let entries = parse_acp_plan_entries(update.get("entries"));
            store.apply_delta(key, SessionDelta::PlanUpdated {
                plan: crate::session_runtime::types::SessionPlan {
                    plan_id: "default".to_owned(),
                    kind: "items".to_owned(),
                    explanation: None,
                    entries,
                    markdown: None,
                    path: None,
                },
            });
            store.apply_delta(key, SessionDelta::NativeExtPatched { patch: json!({ "plan": update["entries"] }) });
        }
        "plan_update" => {
            if let Some(plan_obj) = update.get("plan").and_then(Value::as_object) {
                let plan_id = plan_obj
                    .get("planId")
                    .and_then(Value::as_str)
                    .filter(|s| !s.is_empty())
                    .unwrap_or("default")
                    .to_owned();
                let kind = plan_obj
                    .get("type")
                    .and_then(Value::as_str)
                    .filter(|s| !s.is_empty())
                    .unwrap_or("items")
                    .to_owned();
                let entries = if kind == "items" {
                    parse_acp_plan_entries(plan_obj.get("entries"))
                } else {
                    Vec::new()
                };
                let markdown = if kind == "markdown" {
                    plan_obj.get("content").and_then(Value::as_str).map(str::to_owned)
                } else {
                    None
                };
                let path = plan_obj
                    .get("path")
                    .and_then(Value::as_str)
                    .filter(|s| !s.is_empty())
                    .map(str::to_owned);
                store.apply_delta(key, SessionDelta::PlanUpdated {
                    plan: crate::session_runtime::types::SessionPlan {
                        plan_id,
                        kind,
                        explanation: None,
                        entries,
                        markdown,
                        path,
                    },
                });
            }
        }
        "plan_removed" => {
            if let Some(plan_id) = update.get("planId").and_then(Value::as_str).filter(|s| !s.is_empty()) {
                store.apply_delta(key, SessionDelta::PlanRemoved {
                    plan_id: plan_id.to_owned(),
                });
            }
        }
        _ => {}
    }
}

fn parse_acp_plan_entries(raw: Option<&Value>) -> Vec<crate::session_runtime::types::PlanEntry> {
    raw.and_then(Value::as_array)
        .into_iter()
        .flatten()
        .filter_map(|item| {
            let obj = item.as_object()?;
            let content = obj.get("content").and_then(Value::as_str)?.trim();
            if content.is_empty() {
                return None;
            }
            let status = match obj.get("status").and_then(Value::as_str).unwrap_or("pending") {
                "inProgress" => "in_progress",
                other => other,
            }
            .to_owned();
            let priority = obj
                .get("priority")
                .and_then(Value::as_str)
                .filter(|s| !s.is_empty())
                .map(str::to_owned);
            Some(crate::session_runtime::types::PlanEntry {
                content: content.to_owned(),
                status,
                priority,
            })
        })
        .collect()
}
