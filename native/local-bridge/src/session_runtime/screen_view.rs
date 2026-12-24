//! Derived, single-snapshot UI projection (`SessionScreenView`) built from
//! `SessionSnapshot` + `ProviderCapabilities`.
//!
//! Follows the Crux ViewModel and Matrix `matrix-sdk-ui` flat `TimelineItem`
//! pattern so any thin UI shell (Android Compose, iOS SwiftUI, Web React, TUI)
//! can render a session from one atomic immutable object without fragmented
//! flow combination or provider-specific JSON probing.

use super::types::{
    ApprovalItem, ConfigOption, ContextWindowState, MessageBlock, ProviderCapabilities, RunPhase,
    SessionKey, SessionPlan, SessionSnapshot, SlashCommand, ToolRecord, UsageSummary,
};
use serde::{Deserialize, Serialize};
use std::collections::HashMap;

/// Atomic, render-ready view of a single session for any client UI shell.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SessionScreenView {
    pub key: SessionKey,
    pub bridge_epoch: u64,
    pub revision: u64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub title: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub runtime_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub cwd: Option<String>,
    pub timeline: Vec<TimelineItem>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub active_interaction: Option<ActiveInteraction>,
    pub status_hud: StatusHud,
    pub composer_policy: ComposerPolicy,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub banners: Vec<SessionBanner>,
    pub context_state: ContextWindowState,
    pub usage: UsageSummary,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub config_options: Vec<ConfigOption>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub slash_commands: Vec<SlashCommand>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub plans: Vec<SessionPlan>,
    pub updated_at_ms: i64,
}

/// Virtualization-ready flat timeline row with a deterministic `item_id` and
/// `content_hash` so Compose `LazyColumn`, SwiftUI `List`, and Web virtualizers
/// can memoize Markdown/code rendering without re-parsing unchanged items.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TimelineItem {
    pub item_id: String,
    pub message_id: String,
    pub role: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub turn_id: Option<String>,
    pub content_hash: u64,
    #[serde(default)]
    pub streaming: bool,
    #[serde(default)]
    pub aborted: bool,
    pub updated_at_ms: i64,
    pub kind: TimelineItemKind,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(tag = "type", rename_all = "camelCase")]
pub enum TimelineItemKind {
    Text { text: String },
    Reasoning { text: String },
    ToolCall { tool: ToolRecord },
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ActiveInteraction {
    pub item: ApprovalItem,
    pub remaining_count: usize,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StatusHud {
    pub phase: RunPhase,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub active_turn_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub status_text: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
    #[serde(default)]
    pub compacting: bool,
    #[serde(default)]
    pub plan_mode: bool,
    #[serde(default)]
    pub queued_count: u32,
    #[serde(default)] pub queued_items: Vec<super::types::SessionQueueEntry>,
    #[serde(default)] pub queue_details_complete: bool,
    #[serde(default)]
    pub pending_approval_count: usize,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ComposerPolicy {
    pub can_send: bool,
    pub can_cancel: bool,
    pub can_steer: bool,
    pub can_queue: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub disabled_reason: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "kind", rename_all = "camelCase")]
pub enum SessionBanner {
    Archived,
    Compacting,
    PendingApproval { count: usize },
    Error { message: String },
}

fn fnv1a_hash(parts: &[&[u8]]) -> u64 {
    let mut hash: u64 = 0xcbf29ce484222325;
    for part in parts {
        for &b in *part {
            hash ^= b as u64;
            hash = hash.wrapping_mul(0x100000001b3);
        }
        hash ^= 0xff;
        hash = hash.wrapping_mul(0x100000001b3);
    }
    hash
}

fn flag_byte(value: bool) -> [u8; 1] {
    [u8::from(value)]
}

/// Projects a raw `SessionSnapshot` and optional `ProviderCapabilities` into an
/// atomic, render-ready `SessionScreenView`.
pub fn build_screen_view(
    snapshot: &SessionSnapshot,
    capabilities: Option<&ProviderCapabilities>,
) -> SessionScreenView {
    let mut timeline = Vec::with_capacity(snapshot.messages.len() * 2);
    for msg in &snapshot.messages {
        let aborted = msg
            .meta
            .get("aborted")
            .and_then(|v| v.as_bool())
            .unwrap_or(false);
        let stream_flag = flag_byte(msg.streaming);
        let abort_flag = flag_byte(aborted);
        let rev_bytes = msg.content_rev.to_le_bytes();

        if !msg.blocks.is_empty() {
            let tools_by_id: HashMap<&str, &ToolRecord> = msg
                .tool_calls
                .iter()
                .map(|t| (t.id.as_str(), t))
                .collect();
            let mut reasoning_ord = 0usize;
            let mut text_ord = 0usize;
            for block in &msg.blocks {
                match block {
                    MessageBlock::Reasoning { text } => {
                        let item_id = if reasoning_ord == 0 {
                            format!("{}:reasoning", msg.id)
                        } else {
                            format!("{}:reasoning:{}", msg.id, reasoning_ord)
                        };
                        reasoning_ord += 1;
                        let content_hash = fnv1a_hash(&[
                            b"reasoning",
                            item_id.as_bytes(),
                            text.as_bytes(),
                            &rev_bytes,
                            &stream_flag,
                            &abort_flag,
                        ]);
                        timeline.push(TimelineItem {
                            item_id,
                            message_id: msg.id.clone(),
                            role: msg.role.clone(),
                            turn_id: msg.turn_id.clone(),
                            content_hash,
                            streaming: msg.streaming,
                            aborted,
                            updated_at_ms: msg.updated_at_ms,
                            kind: TimelineItemKind::Reasoning { text: text.clone() },
                        });
                    }
                    MessageBlock::ToolCall { tool_id } => {
                        let Some(tool) = tools_by_id.get(tool_id.as_str()) else {
                            continue;
                        };
                        let item_id = format!("{}:tool:{}", msg.id, tool.id);
                        let exit_bytes = tool.exit_code.unwrap_or(i32::MIN).to_le_bytes();
                        let content_hash = fnv1a_hash(&[
                            b"tool",
                            msg.id.as_bytes(),
                            tool.id.as_bytes(),
                            tool.kind.as_bytes(),
                            tool.name.as_bytes(),
                            tool.status.as_bytes(),
                            tool.command.as_deref().unwrap_or("").as_bytes(),
                            tool.output.as_bytes(),
                            &exit_bytes,
                            &rev_bytes,
                            &stream_flag,
                        ]);
                        timeline.push(TimelineItem {
                            item_id,
                            message_id: msg.id.clone(),
                            role: msg.role.clone(),
                            turn_id: msg.turn_id.clone(),
                            content_hash,
                            streaming: msg.streaming && tool.status.eq_ignore_ascii_case("running"),
                            aborted,
                            updated_at_ms: msg.updated_at_ms,
                            kind: TimelineItemKind::ToolCall {
                                tool: (*tool).clone(),
                            },
                        });
                    }
                    MessageBlock::Text { text } => {
                        let item_id = if text_ord == 0 {
                            format!("{}:text", msg.id)
                        } else {
                            format!("{}:text:{}", msg.id, text_ord)
                        };
                        text_ord += 1;
                        let content_hash = fnv1a_hash(&[
                            b"text",
                            item_id.as_bytes(),
                            msg.role.as_bytes(),
                            text.as_bytes(),
                            &rev_bytes,
                            &stream_flag,
                            &abort_flag,
                        ]);
                        timeline.push(TimelineItem {
                            item_id,
                            message_id: msg.id.clone(),
                            role: msg.role.clone(),
                            turn_id: msg.turn_id.clone(),
                            content_hash,
                            streaming: msg.streaming,
                            aborted,
                            updated_at_ms: msg.updated_at_ms,
                            kind: TimelineItemKind::Text { text: text.clone() },
                        });
                    }
                }
            }
            continue;
        }

        if let Some(thought) = msg.thought.as_deref().filter(|t| !t.is_empty()) {
            let item_id = format!("{}:reasoning", msg.id);
            let content_hash = fnv1a_hash(&[
                b"reasoning",
                msg.id.as_bytes(),
                thought.as_bytes(),
                &rev_bytes,
                &stream_flag,
                &abort_flag,
            ]);
            timeline.push(TimelineItem {
                item_id,
                message_id: msg.id.clone(),
                role: msg.role.clone(),
                turn_id: msg.turn_id.clone(),
                content_hash,
                streaming: msg.streaming,
                aborted,
                updated_at_ms: msg.updated_at_ms,
                kind: TimelineItemKind::Reasoning {
                    text: thought.to_owned(),
                },
            });
        }

        for tool in &msg.tool_calls {
            let item_id = format!("{}:tool:{}", msg.id, tool.id);
            let exit_bytes = tool.exit_code.unwrap_or(i32::MIN).to_le_bytes();
            let content_hash = fnv1a_hash(&[
                b"tool",
                msg.id.as_bytes(),
                tool.id.as_bytes(),
                tool.kind.as_bytes(),
                tool.name.as_bytes(),
                tool.status.as_bytes(),
                tool.command.as_deref().unwrap_or("").as_bytes(),
                tool.output.as_bytes(),
                &exit_bytes,
                &rev_bytes,
                &stream_flag,
            ]);
            timeline.push(TimelineItem {
                item_id,
                message_id: msg.id.clone(),
                role: msg.role.clone(),
                turn_id: msg.turn_id.clone(),
                content_hash,
                streaming: msg.streaming && tool.status.eq_ignore_ascii_case("running"),
                aborted,
                updated_at_ms: msg.updated_at_ms,
                kind: TimelineItemKind::ToolCall { tool: tool.clone() },
            });
        }

        let has_other_parts = msg.thought.as_deref().is_some_and(|t| !t.is_empty())
            || !msg.tool_calls.is_empty();
        if !msg.text.is_empty() || !has_other_parts {
            let item_id = format!("{}:text", msg.id);
            let content_hash = fnv1a_hash(&[
                b"text",
                msg.id.as_bytes(),
                msg.role.as_bytes(),
                msg.text.as_bytes(),
                &rev_bytes,
                &stream_flag,
                &abort_flag,
            ]);
            timeline.push(TimelineItem {
                item_id,
                message_id: msg.id.clone(),
                role: msg.role.clone(),
                turn_id: msg.turn_id.clone(),
                content_hash,
                streaming: msg.streaming,
                aborted,
                updated_at_ms: msg.updated_at_ms,
                kind: TimelineItemKind::Text {
                    text: msg.text.clone(),
                },
            });
        }
    }

    let pending_approval_count = snapshot.pending_approvals.len();
    let active_interaction = snapshot.pending_approvals.first().map(|item| ActiveInteraction {
        item: item.clone(),
        remaining_count: pending_approval_count.saturating_sub(1),
    });

    let phase = snapshot.run_state.phase;
    let is_active = matches!(
        phase,
        RunPhase::Starting | RunPhase::Running | RunPhase::WaitingApproval
    );
    let is_cancelling = phase == RunPhase::Cancelling;
    let has_approval = pending_approval_count > 0;
    let supports_steer = snapshot.canonical_meta.can_steer
        || capabilities.is_some_and(|c| c.supports_steer);
    let supports_queue = capabilities.is_some_and(|c| c.supports_queue);

    let can_steer = supports_steer && is_active && !has_approval;
    let can_queue = supports_queue && is_active && !has_approval;
    let can_cancel = is_active;
    let can_send = !snapshot.canonical_meta.archived
        && !is_cancelling
        && !has_approval
        && (!is_active || can_steer || can_queue);

    let disabled_reason = if snapshot.canonical_meta.archived {
        Some("Session is archived".to_owned())
    } else if is_cancelling {
        Some("Cancelling current turn".to_owned())
    } else if has_approval {
        Some("Resolve pending approval first".to_owned())
    } else if is_active && !can_steer && !can_queue {
        Some("Turn is currently running".to_owned())
    } else {
        None
    };

    let mut banners = Vec::new();
    if snapshot.canonical_meta.archived {
        banners.push(SessionBanner::Archived);
    }
    if snapshot.canonical_meta.compacting {
        banners.push(SessionBanner::Compacting);
    }
    if has_approval {
        banners.push(SessionBanner::PendingApproval {
            count: pending_approval_count,
        });
    }
    if let Some(err) = snapshot
        .run_state
        .error
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        banners.push(SessionBanner::Error {
            message: err.to_owned(),
        });
    }

    SessionScreenView {
        key: snapshot.key.clone(),
        bridge_epoch: snapshot.bridge_epoch,
        revision: snapshot.revision,
        title: snapshot.canonical_meta.title.clone(),
        runtime_id: snapshot.canonical_meta.runtime_id.clone(),
        cwd: snapshot.canonical_meta.cwd.clone(),
        timeline,
        active_interaction,
        status_hud: StatusHud {
            phase,
            active_turn_id: snapshot.run_state.active_turn_id.clone(),
            status_text: snapshot.run_state.status_text.clone(),
            error: snapshot.run_state.error.clone(),
            compacting: snapshot.canonical_meta.compacting,
            plan_mode: snapshot.canonical_meta.plan_mode,
            queued_count: snapshot.canonical_meta.queued_count,
            queued_items: snapshot.canonical_meta.queued_items.clone(),
            queue_details_complete: snapshot.canonical_meta.queue_details_complete,
            pending_approval_count,
        },
        composer_policy: ComposerPolicy {
            can_send,
            can_cancel,
            can_steer,
            can_queue,
            disabled_reason,
        },
        banners,
        context_state: snapshot.context_state.clone(),
        usage: snapshot.usage.clone(),
        config_options: snapshot.config_options.clone(),
        slash_commands: snapshot.slash_commands.clone(),
        plans: snapshot.plans.clone(),
        updated_at_ms: snapshot.updated_at_ms,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::session_runtime::{
        store::SessionStore,
        types::{ProviderId, RunState, SessionDelta},
    };
    use serde_json::json;

    #[test]
    fn screen_view_projects_flat_timeline_policy_interaction_and_banners() {
        let store = SessionStore::new();
        let key = SessionKey::validated("work", ProviderId::Codex, "conv-screen").unwrap();
        store.apply_delta(
            &key,
            SessionDelta::ThoughtAppend {
                message_id: "m1".to_owned(),
                turn_id: Some("t1".to_owned()),
                delta: "Checking tests".to_owned(),
            },
        );
        store.apply_delta(
            &key,
            SessionDelta::ToolRecordUpsert {
                message_id: "m1".to_owned(),
                turn_id: Some("t1".to_owned()),
                tool: ToolRecord {
                    id: "tool-1".to_owned(),
                    kind: "bash".to_owned(),
                    name: "shell".to_owned(),
                    status: "running".to_owned(),
                    command: Some("cargo test".to_owned()),
                    output: "running...".to_owned(),
                    exit_code: None,
                    meta: serde_json::Value::Null,
                },
            },
        );
        store.apply_delta(
            &key,
            SessionDelta::MessageAppend {
                message_id: "m1".to_owned(),
                role: "assistant".to_owned(),
                turn_id: Some("t1".to_owned()),
                delta: "Working on it".to_owned(),
            },
        );
        store.apply_delta(
            &key,
            SessionDelta::RunStateChanged {
                run_state: RunState {
                    phase: RunPhase::Running,
                    active_turn_id: Some("t1".to_owned()),
                    status_text: Some("Running".to_owned()),
                    error: None,
                },
            },
        );
        store.apply_delta(
            &key,
            SessionDelta::NativeExtPatched {
                patch: json!({ "title": "Screen Demo", "compacting": true }),
            },
        );

        let snap = store.snapshot(&key).unwrap();
        let mut caps = ProviderCapabilities::minimal(ProviderId::Codex);
        caps.supports_steer = true;
        caps.supports_queue = true;

        let view = build_screen_view(&snap, Some(&caps));
        assert_eq!(view.title.as_deref(), Some("Screen Demo"));
        assert_eq!(view.timeline.len(), 3);
        assert_eq!(view.timeline[0].item_id, "m1:reasoning");
        assert_eq!(view.timeline[1].item_id, "m1:tool:tool-1");
        assert_eq!(view.timeline[2].item_id, "m1:text");
        assert!(view.composer_policy.can_send);
        assert!(view.composer_policy.can_steer);
        assert!(view.composer_policy.can_cancel);
        assert!(view.banners.contains(&SessionBanner::Compacting));

        // Adding an approval blocks send/steer and surfaces active_interaction.
        store.apply_delta(
            &key,
            SessionDelta::ApprovalAdded {
                approval: ApprovalItem {
                    request_id: "req-1".to_owned(),
                    kind: "command".to_owned(),
                    title: "Run cargo test".to_owned(),
                    preview: Some("cargo test".to_owned()),
                    options: Vec::new(),
                    payload: json!({}),
                },
            },
        );
        let approval_view = build_screen_view(&store.snapshot(&key).unwrap(), Some(&caps));
        assert!(!approval_view.composer_policy.can_send);
        assert!(!approval_view.composer_policy.can_steer);
        assert!(approval_view.composer_policy.disabled_reason.is_some());
        assert_eq!(
            approval_view.active_interaction.as_ref().map(|a| a.item.request_id.as_str()),
            Some("req-1")
        );
        assert!(approval_view
            .banners
            .contains(&SessionBanner::PendingApproval { count: 1 }));

        // Terminal RunStateChanged clears compacting so sessions never wedge in compacting=true.
        store.apply_delta(
            &key,
            SessionDelta::RunStateChanged {
                run_state: RunState {
                    phase: RunPhase::Idle,
                    active_turn_id: None,
                    status_text: None,
                    error: None,
                },
            },
        );
        let idle_view = build_screen_view(&store.snapshot(&key).unwrap(), Some(&caps));
        assert!(!idle_view.status_hud.compacting);
        assert!(!idle_view.banners.contains(&SessionBanner::Compacting));
    }

    #[test]
    fn screen_view_preserves_interleaved_message_blocks_order() {
        let store = SessionStore::new();
        let key = SessionKey::validated("work", ProviderId::Claude, "conv-interleaved").unwrap();
        store.apply_delta(
            &key,
            SessionDelta::MessageAppend {
                message_id: "m1".to_owned(),
                role: "assistant".to_owned(),
                turn_id: Some("t1".to_owned()),
                delta: "First step".to_owned(),
            },
        );
        store.apply_delta(
            &key,
            SessionDelta::ToolRecordUpsert {
                message_id: "m1".to_owned(),
                turn_id: Some("t1".to_owned()),
                tool: ToolRecord {
                    id: "t-1".to_owned(),
                    kind: "bash".to_owned(),
                    name: "shell".to_owned(),
                    status: "completed".to_owned(),
                    command: Some("ls".to_owned()),
                    output: "ok".to_owned(),
                    exit_code: Some(0),
                    meta: serde_json::Value::Null,
                },
            },
        );
        store.apply_delta(
            &key,
            SessionDelta::MessageAppend {
                message_id: "m1".to_owned(),
                role: "assistant".to_owned(),
                turn_id: Some("t1".to_owned()),
                delta: "Final answer".to_owned(),
            },
        );

        let view = build_screen_view(&store.snapshot(&key).unwrap(), None);
        let ids: Vec<&str> = view.timeline.iter().map(|i| i.item_id.as_str()).collect();
        assert_eq!(ids, vec!["m1:text", "m1:tool:t-1", "m1:text:1"]);
    }
}
