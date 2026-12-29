//! Read-only user-facing attempt facts; do not expose the private request receipt/fingerprint.
use super::model::PersistedControlState;
use serde_json::{Value,json};

pub(super) fn snapshot_attempts(state:&PersistedControlState,root_filter:Option<&str>)->Vec<Value>{
    state.attempts.values().filter(|a|root_filter.is_none_or(|root|a.root==root)).map(|a|json!({
        "attempt_id":a.attempt_id,"task_id":a.task_id,"root_session_id":a.root,
        "parent_session_id":a.caller,"binding_epoch":a.epoch,"title":a.title,
        "agent_kind":a.agent_kind,"model_id":a.model_id,"status":a.state,
        "observed_at_ms":a.observed_at_ms,
        "workspace_path": if a.workspace_prepared { a.workspace_path.as_deref() } else { None },
        "child_session_id":a.owner.as_ref().map(|owner|super::admission::node_id(owner,&a.epoch)),
    })).collect()
}
