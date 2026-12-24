use super::model::{
    MailboxMessage, MailboxStatus, SubscriptionEdge, TaskDagNode, TaskStatus, TeamNodeRecord,
    TeamNodeStatus,
};
use serde::Serialize;
use std::collections::{BTreeMap, HashSet};

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct WaitingOnSummary {
    pub session_id: String,
    pub active_children: usize,
    pub active_subscriptions: usize,
    pub pending_mailbox: usize,
    pub total_waiting_on: usize,
    pub settled: bool,
}

/// Add a subscription edge `subscriber -> target`, rejecting self-loops and cycles.
pub fn add_subscription(
    subscriptions: &mut Vec<SubscriptionEdge>,
    subscriber_session_id: String,
    target_session_id: String,
    bound_to_parent: bool,
    now_ms: u64,
) -> Result<SubscriptionEdge, String> {
    if subscriber_session_id.trim().is_empty() || target_session_id.trim().is_empty() {
        return Err("subscriber_session_id and target_session_id are required".to_owned());
    }
    if subscriber_session_id == target_session_id {
        return Err("cannot subscribe a session to itself".to_owned());
    }
    if let Some(existing) = subscriptions.iter().find(|e| {
        e.subscriber_session_id == subscriber_session_id && e.target_session_id == target_session_id
    }) {
        return Ok(existing.clone());
    }
    // Check if target can already reach subscriber (which would introduce a waiting cycle).
    if subscription_reaches(subscriptions, &target_session_id, &subscriber_session_id) {
        return Err(format!(
            "subscription {subscriber_session_id} -> {target_session_id} would create a cycle"
        ));
    }
    let edge = SubscriptionEdge {
        subscriber_session_id,
        target_session_id,
        bound_to_parent,
        last_notified_turn: 0,
        created_at_ms: now_ms,
    };
    subscriptions.push(edge.clone());
    Ok(edge)
}

pub fn remove_subscription(
    subscriptions: &mut Vec<SubscriptionEdge>,
    subscriber_session_id: &str,
    target_session_id: &str,
) -> bool {
    let before = subscriptions.len();
    subscriptions.retain(|e| {
        !(e.subscriber_session_id == subscriber_session_id
            && e.target_session_id == target_session_id)
    });
    subscriptions.len() != before
}

fn subscription_reaches(
    subscriptions: &[SubscriptionEdge],
    start: &str,
    goal: &str,
) -> bool {
    let mut visited = HashSet::new();
    let mut stack = vec![start];
    while let Some(cur) = stack.pop() {
        if cur == goal {
            return true;
        }
        if !visited.insert(cur) {
            continue;
        }
        for edge in subscriptions {
            if edge.subscriber_session_id == cur {
                stack.push(edge.target_session_id.as_str());
            }
        }
    }
    false
}

/// Paseo-style loop suppression: if a turn on `target` was triggered solely by a notification
/// from `subscriber`, do NOT bounce a `finished` notification back to `subscriber`.
/// Errors and cancellations are never suppressed.
pub fn should_suppress_completion_notice(
    target: &TeamNodeRecord,
    subscriber_session_id: &str,
) -> bool {
    if matches!(
        target.status,
        TeamNodeStatus::Failed | TeamNodeStatus::Cancelled | TeamNodeStatus::Interrupted
    ) {
        return false;
    }
    target.last_triggered_by.as_deref() == Some(subscriber_session_id)
}

/// Compute Paseo-style `waitingOn` summary for a session.
/// A session is settled iff its status is `Idle` (or terminal) and `total_waiting_on == 0`.
pub fn compute_waiting_on(
    session_id: &str,
    nodes: &BTreeMap<String, TeamNodeRecord>,
    subscriptions: &[SubscriptionEdge],
    mailbox: &[MailboxMessage],
) -> WaitingOnSummary {
    let active_children = nodes
        .values()
        .filter(|n| n.parent_session_id.as_deref() == Some(session_id) && n.status.is_active())
        .count();

    let active_subscriptions = subscriptions
        .iter()
        .filter(|e| e.subscriber_session_id == session_id)
        .filter(|e| {
            nodes
                .get(&e.target_session_id)
                .map(|n| n.status.is_active())
                .unwrap_or(false)
        })
        .count();

    let pending_mailbox = mailbox
        .iter()
        .filter(|m| {
            m.recipient_session_id == session_id
                && matches!(
                    m.status,
                    MailboxStatus::Queued | MailboxStatus::Dispatching | MailboxStatus::Uncertain
                )
        })
        .count();

    let total_waiting_on = active_children + active_subscriptions + pending_mailbox;
    let is_idle_or_terminal = nodes
        .get(session_id)
        .map(|n| n.status == TeamNodeStatus::Idle || n.status.is_terminal())
        .unwrap_or(true);

    WaitingOnSummary {
        session_id: session_id.to_owned(),
        active_children,
        active_subscriptions,
        pending_mailbox,
        total_waiting_on,
        settled: is_idle_or_terminal && total_waiting_on == 0,
    }
}

/// Insert or update a Task DAG node after verifying no dependency cycle is introduced.
pub fn upsert_task(
    tasks: &mut BTreeMap<String, TaskDagNode>,
    mut node: TaskDagNode,
) -> Result<TaskDagNode, String> {
    if node.task_id.trim().is_empty() || node.root_session_id.trim().is_empty() {
        return Err("task_id and root_session_id are required".to_owned());
    }
    if node.depends_on.iter().any(|dep| dep == &node.task_id) {
        return Err(format!("task {} cannot depend on itself", node.task_id));
    }
    // Deduplicate depends_on while preserving order.
    let mut seen = HashSet::new();
    node.depends_on.retain(|d| !d.trim().is_empty() && seen.insert(d.clone()));

    // Check cycle: if any dependency transitively depends on `node.task_id`, reject.
    for dep in &node.depends_on {
        if task_depends_on(tasks, dep, &node.task_id) {
            return Err(format!(
                "dependency {} -> {} would introduce a cycle in task DAG",
                node.task_id, dep
            ));
        }
    }

    tasks.insert(node.task_id.clone(), node.clone());
    Ok(node)
}

fn task_depends_on(
    tasks: &BTreeMap<String, TaskDagNode>,
    start_id: &str,
    target_id: &str,
) -> bool {
    let mut visited = HashSet::new();
    let mut stack = vec![start_id];
    while let Some(cur) = stack.pop() {
        if cur == target_id {
            return true;
        }
        if !visited.insert(cur) {
            continue;
        }
        if let Some(node) = tasks.get(cur) {
            for dep in &node.depends_on {
                stack.push(dep.as_str());
            }
        }
    }
    false
}

/// Returns true iff `task` is `Pending` and every dependency in `depends_on` is `Completed`.
pub fn is_task_ready(tasks: &BTreeMap<String, TaskDagNode>, task: &TaskDagNode) -> bool {
    if task.status != TaskStatus::Pending {
        return false;
    }
    task.depends_on.iter().all(|dep_id| {
        tasks
            .get(dep_id)
            .map(|dep| dep.status == TaskStatus::Completed)
            .unwrap_or(false)
    })
}

/// Returns all ready tasks for a root (or all roots if `None`), sorted by priority DESC then created_at ASC.
pub fn ready_tasks(
    tasks: &BTreeMap<String, TaskDagNode>,
    root_session_id: Option<&str>,
) -> Vec<TaskDagNode> {
    let mut out: Vec<TaskDagNode> = tasks
        .values()
        .filter(|t| match root_session_id {
            Some(root) => t.root_session_id == root,
            None => true,
        })
        .filter(|t| is_task_ready(tasks, t))
        .cloned()
        .collect();
    out.sort_by(|a, b| {
        b.priority
            .cmp(&a.priority)
            .then_with(|| a.created_at_ms.cmp(&b.created_at_ms))
            .then_with(|| a.task_id.cmp(&b.task_id))
    });
    out
}
