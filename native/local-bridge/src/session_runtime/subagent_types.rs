//! Canonical subagent state stored directly on `SessionSnapshot`.

use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SessionSubagent {
    pub subagent_id: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub child_session_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub role: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub agent_type: Option<String>,
    /// Canonical status: "running" | "waiting_approval" | "waiting_input" | "completed" | "failed" | "canceled"
    pub status: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub task_prompt: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub result_summary: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub turn_id: Option<String>,
    #[serde(default)]
    pub updated_at_ms: i64,
    #[serde(default)]
    pub can_cancel: bool,
}

fn non_blank(opt: &Option<String>) -> Option<&str> {
    opt.as_deref().map(str::trim).filter(|s| !s.is_empty())
}

fn status_rank(status: &str) -> u8 {
    match status.trim().to_ascii_lowercase().as_str() {
        "completed" | "done" | "success" | "succeeded" | "failed" | "error" | "canceled"
        | "cancelled" => 3,
        "waiting_approval" | "waiting_input" => 2,
        "running" | "pending" | "in_progress" | "active" => 1,
        _ => 0,
    }
}

fn is_terminal_status(status: &str) -> bool {
    status_rank(status) == 3
}

/// Upsert a `SessionSubagent` with JSON Merge Patch field preservation and
/// out-of-order monotonic status protection (terminal states are not regressed
/// by stale non-terminal updates with `updated_at_ms <= existing.updated_at_ms`).
pub(crate) fn upsert_subagent(list: &mut Vec<SessionSubagent>, mut incoming: SessionSubagent) {
    let incoming_id = incoming.subagent_id.trim();
    if incoming_id.is_empty() {
        return;
    }
    let incoming_child = non_blank(&incoming.child_session_id).map(str::to_owned);
    let existing = list.iter_mut().find(|item| {
        item.subagent_id == incoming_id
            || incoming_child
                .as_deref()
                .is_some_and(|cid| item.child_session_id.as_deref() == Some(cid))
    });
    if let Some(prev) = existing {
        let prev_rank = status_rank(&prev.status);
        let next_rank = status_rank(&incoming.status);
        let keep_prev_status = next_rank == 0
            || (prev_rank == 3
                && next_rank < 3
                && incoming.updated_at_ms <= prev.updated_at_ms);
        if !keep_prev_status {
            prev.status = incoming.status;
        }
        if non_blank(&incoming.child_session_id).is_some() {
            prev.child_session_id = incoming.child_session_id;
        }
        if non_blank(&incoming.role).is_some() {
            prev.role = incoming.role;
        }
        if non_blank(&incoming.agent_type).is_some() {
            prev.agent_type = incoming.agent_type;
        }
        if non_blank(&incoming.task_prompt).is_some() {
            prev.task_prompt = incoming.task_prompt;
        }
        if non_blank(&incoming.result_summary).is_some() {
            prev.result_summary = incoming.result_summary;
        }
        if non_blank(&incoming.turn_id).is_some() {
            prev.turn_id = incoming.turn_id;
        }
        prev.updated_at_ms = prev.updated_at_ms.max(incoming.updated_at_ms);
        prev.can_cancel = if is_terminal_status(&prev.status) {
            false
        } else {
            incoming.can_cancel || prev.can_cancel
        };
    } else {
        if is_terminal_status(&incoming.status) {
            incoming.can_cancel = false;
        }
        list.push(incoming);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample(id: &str, status: &str, ts: i64) -> SessionSubagent {
        SessionSubagent {
            subagent_id: id.to_owned(),
            child_session_id: Some(format!("child-{id}")),
            role: Some("explorer".to_owned()),
            agent_type: Some("Explore".to_owned()),
            status: status.to_owned(),
            task_prompt: Some("Inspect bridge".to_owned()),
            result_summary: None,
            turn_id: Some("turn-1".to_owned()),
            updated_at_ms: ts,
            can_cancel: true,
        }
    }

    #[test]
    fn upsert_merges_non_blank_fields_and_clears_cancel_on_terminal() {
        let mut list = Vec::new();
        upsert_subagent(&mut list, sample("sa-1", "running", 100));
        let mut patch = sample("sa-1", "completed", 200);
        patch.role = None;
        patch.task_prompt = None;
        patch.result_summary = Some("Found 3 callers".to_owned());
        upsert_subagent(&mut list, patch);

        assert_eq!(list.len(), 1);
        assert_eq!(list[0].status, "completed");
        assert_eq!(list[0].role.as_deref(), Some("explorer"));
        assert_eq!(list[0].task_prompt.as_deref(), Some("Inspect bridge"));
        assert_eq!(list[0].result_summary.as_deref(), Some("Found 3 callers"));
        assert!(!list[0].can_cancel);
    }

    #[test]
    fn upsert_blocks_stale_non_terminal_regression() {
        let mut list = Vec::new();
        upsert_subagent(&mut list, sample("sa-1", "completed", 200));
        upsert_subagent(&mut list, sample("sa-1", "running", 150));

        assert_eq!(list[0].status, "completed");
        assert_eq!(list[0].updated_at_ms, 200);
    }
}
