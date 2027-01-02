//! AGY execution state shared by trajectory replay and sparse Hub updates.
use super::{projection::parse_timestamp_ms, tool_projection::map_step_status};
use crate::session_runtime::{
    store::SessionStore,
    subagent_types::SessionSubagent,
    types::{PlanEntry, SessionDelta, SessionKey, SessionPlan, SessionSnapshot, now_ms},
};
use serde_json::Value;

const BOUNDARY: &str = "agy:boundary";
const TASK_PLAN: &str = "agy:tasks";

pub(super) fn discard_boundary(snapshot: &mut SessionSnapshot) {
    snapshot.plans.retain(|plan| plan.plan_id != BOUNDARY);
}

fn text(v: &Value) -> Option<String> {
    v.as_str()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_owned)
}

fn checklist(body: &str, path: Option<String>) -> SessionDelta {
    let mut fence = None;
    let entries: Vec<_> = body
        .lines()
        .filter_map(|line| {
            let line = line.trim();
            if let Some(marker) = ["```", "~~~"].into_iter().find(|m| line.starts_with(*m)) {
                if fence == Some(marker) {
                    fence = None;
                } else if fence.is_none() {
                    fence = Some(marker);
                }
                return None;
            }
            if fence.is_some() {
                return None;
            }
            let line = line
                .strip_prefix(['-', '*', '+'])
                .unwrap_or(line)
                .trim_start();
            let (mark, label) = line.strip_prefix('[')?.split_once(']')?;
            let status = match mark {
                " " => "pending",
                "/" => "in_progress",
                "x" | "X" => "completed",
                _ => return None,
            };
            let content = label.trim();
            (!content.is_empty()).then(|| PlanEntry {
                content: content.into(),
                status: status.into(),
                priority: None,
            })
        })
        .collect();
    if entries.is_empty() {
        return SessionDelta::PlanRemoved {
            plan_id: TASK_PLAN.into(),
        };
    }
    SessionDelta::PlanUpdated {
        plan: SessionPlan {
            plan_id: TASK_PLAN.into(),
            kind: "items".into(),
            entries,
            explanation: None,
            markdown: None,
            path,
        },
    }
}

fn artifacts(list: &Value, mut emit: impl FnMut(SessionDelta)) {
    for item in list.as_array().into_iter().flatten() {
        let kind = &item["artifactMetadata"]["artifactType"];
        let path = text(&item["artifactAbsoluteUri"]);
        let name = item["artifactName"]
            .as_str()
            .filter(|n| !n.is_empty())
            .or(path.as_deref());
        if kind == "ARTIFACT_TYPE_TASK"
            || kind == 3
            || name.is_some_and(|n| n.rsplit('/').next() == Some("task.md"))
        {
            if let Some(body) = item["content"].as_str() {
                emit(checklist(body, path));
            }
        }
    }
}

#[derive(Clone, Copy, PartialEq)]
pub(super) enum Source {
    History,
    Live,
    Background,
}

pub(super) fn step(index: usize, step: &Value, source: Source, mut emit: impl FnMut(SessionDelta)) {
    let status = map_step_status(&step["status"]);
    if source != Source::Background {
        artifacts(&step["checkpoint"]["artifactSnapshots"], &mut emit);
        let action = &step["codeAction"];
        let kind = &action["artifactMetadata"]["artifactType"];
        if status == "SUCCESS" && (kind == "ARTIFACT_TYPE_TASK" || kind == 3) {
            // Only a full write is authoritative. A replacement chunk may omit other tasks.
            if let Some(args) = step["metadata"]["toolCall"]["argumentsJson"]
                .as_str()
                .and_then(|raw| serde_json::from_str::<Value>(raw).ok())
            {
                if let Some(body) = args["CodeContent"].as_str() {
                    emit(checklist(body, text(&args["TargetFile"])));
                }
            }
        }
    }
    let invoke = &step["invokeSubagent"];
    let browser = &step["browserSubagent"];
    if !invoke.is_object() && !browser.is_object() {
        return;
    }
    let specs = invoke["subagents"]
        .as_array()
        .map(Vec::as_slice)
        .unwrap_or_default();
    let results = invoke["results"]
        .as_array()
        .map(Vec::as_slice)
        .unwrap_or_default();
    for slot in 0..specs.len().max(results.len()).max(1) {
        let spec = specs.get(slot).unwrap_or(&Value::Null);
        let child = results
            .get(slot)
            .and_then(|v| text(&v["conversationId"]))
            .or_else(|| {
                (slot == 0)
                    .then(|| text(&invoke["conversationId"]))
                    .flatten()
            });
        // A successful asynchronous spawn says nothing about the child's outcome.
        let detached = invoke["taskMode"] == true || spec["runAsTask"] == true;
        let state = match status {
            _ if browser["skipped"] == true => "canceled",
            "SUCCESS" if detached && source == Source::History => "unknown",
            "SUCCESS" if detached && source == Source::Live => "running",
            "SUCCESS" => "completed",
            "ERROR" => "failed",
            "CANCELED" => "canceled",
            "WAITING" if step["requestedInteraction"]["askQuestion"].is_object() => "waiting_input",
            "WAITING" => "waiting_approval",
            "RUNNING" | "PENDING" => "running",
            _ if source == Source::Background => "running",
            _ => "unknown",
        };
        let meta = &step["metadata"];
        let parent_tool_call_id = text(&meta["parentToolCallId"])
            .or_else(|| text(&meta["toolCallId"]))
            .or_else(|| text(&step["toolCallId"]));
        emit(SessionDelta::SubagentUpdated {
            subagent: SessionSubagent {
                subagent_id: format!("agy:{index}:{slot}"),
                child_session_id: child,
                parent_tool_call_id,
                role: text(&spec["role"])
                    .or_else(|| text(&browser["taskName"]))
                    .or_else(|| text(&invoke["subagentName"])),
                agent_type: text(&spec["typeName"])
                    .or_else(|| browser.is_object().then(|| "browser".into())),
                task_prompt: text(&spec["initialPrompt"])
                    .or_else(|| text(&invoke["prompt"]))
                    .or_else(|| text(&browser["task"])),
                result_summary: text(&browser["result"])
                    .or_else(|| text(&browser["taskSummary"]))
                    .or_else(|| text(&meta["toolSummary"])),
                status: state.into(),
                turn_id: None,
                updated_at_ms: parse_timestamp_ms(&meta["completedAt"])
                    .or_else(|| parse_timestamp_ms(&meta["createdAt"]))
                    .unwrap_or_else(now_ms),
                can_cancel: false,
                duration_ms: None,
                child_activity: None,
                acp_activity: None,
            },
        });
    }
}

pub(super) fn project_updates(store: &SessionStore, key: &SessionKey, update: &Value) {
    let emit = |delta| {
        store.apply_delta(key, delta);
    };
    let tasks = &update["backgroundTasksUpdate"]["backgroundTasks"];
    for task in tasks.as_array().into_iter().flatten() {
        // BackgroundTasksUpdate.indices are positions in the background list, not step IDs.
        if let Some(idx) = task["taskSnapshot"]["stepIndex"].as_u64() {
            step(idx as usize, &task["step"], Source::Background, emit);
        }
    }
    if !update["artifactSnapshotsUpdate"].is_object()
        && update["fullyIdle"] != true
        && !update["mainTrajectoryUpdate"]["stepsUpdate"]["steps"]
            .as_array()
            .is_some_and(|steps| {
                steps.iter().any(|s| {
                    s["taskBoundary"].is_object()
                        || s["codeAction"]["artifactMetadata"].is_object()
                        || s["checkpoint"].is_object()
                })
            })
    {
        return;
    }
    let idle = update["fullyIdle"] == true && update["status"] == "CASCADE_RUN_STATUS_IDLE";
    let artifacts_update = &update["artifactSnapshotsUpdate"];
    artifacts(&artifacts_update["artifactSnapshots"], emit);
    if artifacts_update["totalLength"] == 0 {
        store.apply_delta_if(
            key,
            SessionDelta::PlanRemoved {
                plan_id: TASK_PLAN.into(),
            },
            |s| s.is_some_and(|s| s.plans.iter().any(|p| p.plan_id == TASK_PLAN)),
        );
    }
    if store.inspect_snapshot(key, |s| {
        s.plans.iter().any(|p| p.plan_id == BOUNDARY)
            && (idle || s.plans.iter().any(|p| p.plan_id == TASK_PLAN))
    }) == Some(true)
    {
        emit(SessionDelta::PlanRemoved {
            plan_id: BOUNDARY.into(),
        });
    }
    // A task boundary is a current activity, never proof that a previous task succeeded.
    if !idle {
        if let Some(boundary) = update["mainTrajectoryUpdate"]["stepsUpdate"]["steps"]
            .as_array()
            .and_then(|rows| {
                rows.iter().rev().find(|s| {
                    s["taskBoundary"].is_object()
                        && matches!(map_step_status(&s["status"]), "SUCCESS" | "RUNNING")
                })
            })
        {
            let task = &boundary["taskBoundary"];
            if let Some(content) = text(&task["taskName"]) {
                let plan = SessionPlan {
                    plan_id: BOUNDARY.into(),
                    kind: "items".into(),
                    entries: vec![PlanEntry {
                        content,
                        status: "in_progress".into(),
                        priority: None,
                    }],
                    explanation: text(&task["taskStatus"]),
                    markdown: None,
                    path: None,
                };
                store.apply_delta_if(key, SessionDelta::PlanUpdated { plan }, |s| {
                    s.is_none_or(|s| !s.plans.iter().any(|p| p.plan_id == TASK_PLAN))
                });
            }
        }
    }
    if idle {
        // Retire orphaned activity without inventing successful results.
        let stale = store
            .inspect_snapshot(key, |s| {
                s.subagents
                    .iter()
                    .filter(|a| a.status == "running" && a.subagent_id.starts_with("agy:"))
                    .map(|a| a.subagent_id.clone())
                    .collect::<Vec<_>>()
            })
            .unwrap_or_default();
        for subagent_id in stale {
            emit(SessionDelta::SubagentRemoved { subagent_id });
        }
    }
}

#[cfg(test)]
mod tests {
    use super::super::projection::{project_agy_event_inner, snapshot_from_steps};
    use super::*;
    use crate::session_runtime::types::ProviderId;
    use serde_json::json;

    fn session() -> (SessionStore, SessionKey) {
        let key = SessionKey::validated("default", ProviderId::Agy, "cascade").unwrap();
        let store = SessionStore::new();
        store.replace_snapshot(snapshot_from_steps(&key, &[], None));
        (store, key)
    }

    #[test]
    fn sparse_batch_attaches_late_ids_without_duplicates() {
        let (store, key) = session();
        let mut step = json!({"status":2,"invokeSubagent":{"subagents":[{"role":"review","initialPrompt":"check"},{"typeName":"explore"}]}});
        let send = |step: &Value| {
            project_agy_event_inner(
                &store,
                &key,
                &json!({"mainTrajectoryUpdate":{"stepsUpdate":{"steps":[step],"indices":[8]}}}),
            );
        };
        send(&step);
        let snap = store.snapshot(&key).unwrap();
        assert_eq!(snap.subagents.len(), 2);
        assert_eq!(snap.subagents[0].task_prompt.as_deref(), Some("check"));
        assert!(snap.subagents.iter().all(|s| s.status == "running"));
        step["invokeSubagent"]["results"] = json!([{"conversationId":"a"},{"conversationId":"b"}]);
        step["status"] = json!("CORTEX_STEP_STATUS_DONE");
        send(&step);
        let snap = store.snapshot(&key).unwrap();
        assert_eq!(snap.subagents.len(), 2);
        assert_eq!(snap.subagents[1].child_session_id.as_deref(), Some("b"));
        assert!(snap.subagents.iter().all(|s| s.status == "completed"));
    }

    #[test]
    fn background_receipt_uses_spawn_step_and_excludes_commands() {
        let (store, key) = session();
        let mut step = json!({"status":3,"invokeSubagent":{"taskMode":true,"subagentName":"explore","conversationId":"child"}});
        project_agy_event_inner(
            &store,
            &key,
            &json!({"update":{"mainTrajectoryUpdate":{"stepsUpdate":{"steps":[step],"indices":[5]}}}}),
        );
        assert_eq!(store.snapshot(&key).unwrap().subagents[0].status, "running");
        step["status"] = json!(7);
        project_agy_event_inner(
            &store,
            &key,
            &json!({"backgroundTasksUpdate":{"indices":[0,1],"backgroundTasks":[
                {"taskSnapshot":{"stepIndex":5},"step":step},{"taskSnapshot":{"stepIndex":6},"step":{"runCommand":{},"status":2}}
            ]}}),
        );
        let snap = store.snapshot(&key).unwrap();
        assert_eq!(snap.subagents.len(), 1);
        assert_eq!(snap.subagents[0].status, "failed");
    }

    #[test]
    fn checklist_supersedes_boundary_and_replays_from_checkpoint() {
        let (store, key) = session();
        let boundary = json!({"status":3,"taskBoundary":{"taskName":"inspect"}});
        project_agy_event_inner(
            &store,
            &key,
            &json!({"mainTrajectoryUpdate":{"stepsUpdate":{"steps":[boundary]}}}),
        );
        assert_eq!(
            store.snapshot(&key).unwrap().plans[0].entries[0].content,
            "inspect"
        );
        let artifacts = json!([{"artifactName":"task.md","content":"- [x] read\n  - [/] inspect\n- [ ] verify\n```\n- [ ] example\n```"}]);
        let frame = json!({"artifactSnapshotsUpdate":{"artifactSnapshots":artifacts}});
        project_agy_event_inner(&store, &key, &frame);
        let plans = store.snapshot(&key).unwrap().plans;
        assert_eq!(plans.len(), 1);
        assert_eq!(
            plans[0]
                .entries
                .iter()
                .map(|e| e.status.as_str())
                .collect::<Vec<_>>(),
            ["completed", "in_progress", "pending"]
        );
        let history = snapshot_from_steps(
            &key,
            &[json!({"checkpoint":{"artifactSnapshots":artifacts}})],
            None,
        );
        assert_eq!(history.plans, plans);
        let mut clear =
            json!({"conversationId":"other","artifactSnapshotsUpdate":{"totalLength":0}});
        project_agy_event_inner(&store, &key, &clear);
        assert_eq!(store.snapshot(&key).unwrap().plans, plans);
        clear["conversationId"] = json!("cascade");
        project_agy_event_inner(&store, &key, &clear);
        assert!(store.snapshot(&key).unwrap().plans.is_empty());
    }
}
