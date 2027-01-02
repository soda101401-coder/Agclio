//! Canonical subagent state stored directly on `SessionSnapshot`.

use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SessionSubagent {
    pub subagent_id: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub child_session_id: Option<String>,
    /// Canonical AG-UI 1.0 parent tool-call attribution linking a nested subagent run
    /// back to the triggering tool call in the parent session.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub parent_tool_call_id: Option<String>,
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
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub acp_activity: Option<AcpSubagentActivity>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub duration_ms: Option<i64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub child_activity: Option<SubagentChildActivity>,
}

/// Native child execution digest, owned by the canonical subagent row.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SubagentChildActivity {
    #[serde(default)] pub tool_count: u64,
    #[serde(default, skip_serializing_if = "Option::is_none")] pub last_tool_name: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")] pub last_text_snippet: Option<String>,
    #[serde(default)] pub latest_timestamp_ms: i64,
}

/// The native connection's current foreground snapshot, not a tool-derived
/// child guess. None of the patch fields asserts a state when omitted.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AcpSubagentActivity {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub execution_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub state: Option<AcpSubagentState>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub can_cancel: Option<bool>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum AcpSubagentState {
    Running,
    RequiresAction,
    Idle,
    Unknown,
    // State null or loss of its native connection. No native snapshot is confirmed.
    Unconfirmed,
}

impl AcpSubagentActivity {
    pub(crate) fn confirmed_active(&self, execution_id: &str) -> bool {
        self.execution_id.as_deref() == Some(execution_id) &&
            matches!(self.state, Some(AcpSubagentState::Running | AcpSubagentState::RequiresAction))
    }
}

pub(crate) fn subagent_status_active(status: &str) -> bool {
    matches!(status_rank(status), 1 | 2)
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
/// One native identity rule for admission, digest updates, and final wire receipts.
pub(crate) fn resolved_subagent_index(list: &[SessionSubagent], incoming: &SessionSubagent) -> Option<usize> {
    let incoming_id = incoming.subagent_id.trim();
    if incoming_id.is_empty() { return None; }
    let child = non_blank(&incoming.child_session_id);
    list.iter().position(|item| item.subagent_id == incoming_id ||
        child.is_some_and(|id| item.child_session_id.as_deref() == Some(id)))
}

pub(crate) fn upsert_subagent(list: &mut Vec<SessionSubagent>, mut incoming: SessionSubagent) {
    if incoming.subagent_id.trim().is_empty() { return; }
    let existing = resolved_subagent_index(list, &incoming).map(|index| &mut list[index]);
    if let Some(prev) = existing {
        let prev_rank = status_rank(&prev.status);
        let next_rank = status_rank(&incoming.status);
        // Standard ACP state objects replace foreground state, including an
        // explicit unknown/cleared state. They are ordered on their connection.
        // Do not let a display-only event replace a connection-owned receipt.
        let incoming_acp = incoming.acp_activity.take();
        let owned_prior = prev.acp_activity.as_ref().and_then(|a| a.execution_id.as_ref()).is_some();
        let mut acp_merged = false;
        if let Some(mut next) = incoming_acp {
            if !owned_prior || next.execution_id.is_some() {
                let same_connection = prev.acp_activity.as_ref().is_some_and(|old| old.execution_id == next.execution_id);
                if next.state.is_some() || !same_connection {
                    prev.status = incoming.status.clone();
                    // A concrete state replaces its old stop reason and failure information.
                    prev.result_summary = incoming.result_summary.clone();
                }
                if same_connection {
                    if let Some(old) = &prev.acp_activity {
                        next.state = next.state.or(old.state);
                        next.can_cancel = next.can_cancel.or(old.can_cancel);
                    }
                }
                prev.can_cancel = next.can_cancel.unwrap_or(false) && subagent_status_active(&prev.status);
                prev.acp_activity = Some(next);
                acp_merged = true;
            }
        }
        if !acp_merged && !owned_prior {
            let keep_prev_status = next_rank == 0
                || (prev_rank == 3 && next_rank < 3 && incoming.updated_at_ms <= prev.updated_at_ms);
            if !keep_prev_status { prev.status = incoming.status; }
        }
        if non_blank(&incoming.child_session_id).is_some() {
            prev.child_session_id = incoming.child_session_id;
        }
        if non_blank(&incoming.parent_tool_call_id).is_some() {
            prev.parent_tool_call_id = incoming.parent_tool_call_id;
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
        prev.duration_ms = match (prev.duration_ms, incoming.duration_ms) {
            (Some(a), Some(b)) => Some(a.max(b)),
            (a, b) => a.or(b),
        };
        if let Some(activity) = incoming.child_activity.take() {
            if prev.child_activity.as_ref().is_none_or(|old| activity.latest_timestamp_ms >= old.latest_timestamp_ms) {
                prev.child_activity = Some(activity);
            }
        }
        if !acp_merged && !owned_prior {
            prev.can_cancel = if is_terminal_status(&prev.status) { false }
                else { incoming.can_cancel || prev.can_cancel };
        }
    } else {
        if let Some(activity) = &incoming.acp_activity {
            incoming.can_cancel = activity.can_cancel.unwrap_or(false) && subagent_status_active(&incoming.status);
        } else if is_terminal_status(&incoming.status) {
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
            parent_tool_call_id: Some(format!("call-{id}")),
            role: Some("explorer".to_owned()),
            agent_type: Some("Explore".to_owned()),
            status: status.to_owned(),
            task_prompt: Some("Inspect bridge".to_owned()),
            result_summary: None,
            turn_id: Some("turn-1".to_owned()),
            updated_at_ms: ts,
            can_cancel: true,
            acp_activity: None,
            duration_ms: None,
            child_activity: None,
        }
    }

    #[test]
    fn upsert_merges_non_blank_fields_and_clears_cancel_on_terminal() {
        let mut list = Vec::new();
        upsert_subagent(&mut list, sample("sa-1", "running", 100));
        let mut patch = sample("sa-1", "completed", 200);
        patch.parent_tool_call_id = None;
        patch.role = None;
        patch.task_prompt = None;
        patch.result_summary = Some("Found 3 callers".to_owned());
        upsert_subagent(&mut list, patch);

        assert_eq!(list.len(), 1);
        assert_eq!(list[0].status, "completed");
        assert_eq!(list[0].parent_tool_call_id.as_deref(), Some("call-sa-1"));
        assert_eq!(list[0].role.as_deref(), Some("explorer"));
        assert_eq!(list[0].task_prompt.as_deref(), Some("Inspect bridge"));
        assert_eq!(list[0].result_summary.as_deref(), Some("Found 3 callers"));
        assert!(!list[0].can_cancel);
        let wire = serde_json::to_value(&list[0]).expect("serialize subagent");
        assert_eq!(wire["parentToolCallId"].as_str(), Some("call-sa-1"));
    }

    #[test]
    fn upsert_blocks_stale_non_terminal_regression() {
        let mut list = Vec::new();
        upsert_subagent(&mut list, sample("sa-1", "completed", 200));
        upsert_subagent(&mut list, sample("sa-1", "running", 150));

        assert_eq!(list[0].status, "completed");
        assert_eq!(list[0].updated_at_ms, 200);
    }
    #[test]
    fn resolved_identity_and_child_digest_are_native_without_stale_regression() {
        let mut list=Vec::new();
        let mut original=sample("original","completed",200);
        original.duration_ms=Some(80);
        original.child_activity=Some(SubagentChildActivity{tool_count:2, latest_timestamp_ms:200,..Default::default()});
        upsert_subagent(&mut list,original);
        let mut stale=sample("alternate","running",100);
        stale.child_session_id=Some("child-original".into());
        stale.duration_ms=Some(10);
        stale.child_activity=Some(SubagentChildActivity{tool_count:1, latest_timestamp_ms:100,..Default::default()});
        upsert_subagent(&mut list,stale.clone());
        let resolved=resolved_subagent_index(&list,&stale).unwrap();
        assert_eq!(list[resolved].subagent_id,"original");
        assert_eq!(list[resolved].status,"completed");
        assert_eq!(list[resolved].duration_ms,Some(80));
        assert_eq!(list[resolved].child_activity.as_ref().unwrap().tool_count,2);
        assert!(!list[resolved].can_cancel);
    }

}
