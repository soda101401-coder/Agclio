//! Unified Rust service synchronization hooks for SessionRuntime.
//!
//! Mirrors authoritative SessionRuntime snapshots and mutations directly into:
//! - `services::conversation_catalog` (sidebar metadata & live running state)
//! - `services::unified_history` (offline transcript mirror & cross-engine handoff)
//! - `services::usage_ledger` (cumulative token ledger)
//! - `services::mcp_memory` (turn-time lexical memory recall)

use super::types::{ProviderId, RunPhase, SessionKey, SessionSnapshot};
use crate::services::{
    conversation_catalog::{self, ConversationCatalogRow, ConversationMutation},
    mcp_memory,
    unified_history::{self, UnifiedMessage},
    usage_ledger,
};
use std::path::PathBuf;

#[derive(Clone)]
pub struct SessionSync {
    home_dir: PathBuf,
}

impl SessionSync {
    pub fn new(home_dir: PathBuf) -> Self {
        Self { home_dir }
    }

    pub fn home_dir(&self) -> &PathBuf {
        &self.home_dir
    }

    pub fn sync_snapshot(&self, snapshot: &SessionSnapshot, replace_empty_messages: bool) {
        let profile = snapshot.key.profile.as_str();
        let id = snapshot.key.conversation_id.clone();
        let primary_agent = snapshot.key.provider.as_str().to_owned();
        let title = extract_title(snapshot);
        let workspace_uri = snapshot
            .native_ext
            .get("cwd")
            .or_else(|| snapshot.native_ext.get("workspaceUri"))
            .and_then(|v| v.as_str())
            .unwrap_or("")
            .to_owned();
        let acp_provider = if snapshot.key.provider == ProviderId::Acp {
            snapshot
                .native_ext
                .get("acpProvider")
                .and_then(|v| v.as_str())
                .map(str::to_owned)
                .or_else(|| Some("acp".to_owned()))
        } else {
            None
        };
        let is_running = matches!(
            snapshot.run_state.phase,
            RunPhase::Starting | RunPhase::Running | RunPhase::WaitingApproval | RunPhase::Cancelling
        );
        let archived = snapshot
            .native_ext
            .get("archived")
            .and_then(|v| v.as_bool())
            .unwrap_or(false);
        let preview = snapshot
            .messages
            .iter()
            .rev()
            .find(|m| !m.text.trim().is_empty())
            .map(|m| m.text.trim().chars().take(160).collect::<String>())
            .unwrap_or_default();

        let row = ConversationCatalogRow {
            id: id.clone(),
            title: title.clone(),
            primary_agent: primary_agent.clone(),
            acp_provider,
            workspace_uri: workspace_uri.clone(),
            created_at_ms: snapshot.updated_at_ms,
            updated_at_ms: snapshot.updated_at_ms,
            is_running,
            archived,
            preview,
            engines: vec![primary_agent.clone()],
            local_optimistic: false,
            revision: snapshot.revision,
            parent_conversation_id: snapshot
                .native_ext
                .get("parentConversationId")
                .and_then(|v| v.as_str())
                .map(str::to_owned),
            subagent_role: snapshot
                .native_ext
                .get("subagentRole")
                .and_then(|v| v.as_str())
                .map(str::to_owned),
            hide_from_conversation_list: snapshot
                .native_ext
                .get("hideFromConversationList")
                .and_then(|v| v.as_bool())
                .unwrap_or(false),
        };
        let _ = conversation_catalog::sync_session_row(&self.home_dir, profile, row);

        if replace_empty_messages || !snapshot.messages.is_empty() {
            let messages: Vec<UnifiedMessage> = snapshot
                .messages
                .iter()
                .map(|m| UnifiedMessage {
                    id: m.id.clone(),
                    role: m.role.clone(),
                    content: m.text.clone(),
                    agent: primary_agent.clone(),
                    model: snapshot
                        .config_options
                        .iter()
                        .find(|c| c.id == "model" || c.category == "model")
                        .and_then(|c| c.value.as_str())
                        .unwrap_or("")
                        .to_owned(),
                    created_at: m.updated_at_ms,
                })
                .collect();
            let _ = unified_history::sync_thread_snapshot(
                &self.home_dir,
                profile,
                id.clone(),
                title,
                primary_agent,
                workspace_uri,
                snapshot.updated_at_ms,
                messages,
                replace_empty_messages,
            );
        }

        if snapshot.usage.total_tokens > 0
            || snapshot.usage.input_tokens > 0
            || snapshot.usage.output_tokens > 0
        {
            let _ = usage_ledger::sync_session_usage(
                &self.home_dir,
                profile,
                id,
                snapshot.usage.input_tokens,
                snapshot.usage.output_tokens,
                snapshot.usage.cached_input_tokens,
                snapshot.updated_at_ms,
            );
        }
    }

    pub fn sync_rename(&self, key: &SessionKey, title: &str) {
        let _ = conversation_catalog::sync_mutate_row(
            &self.home_dir,
            &key.profile,
            key.conversation_id.clone(),
            ConversationMutation::Rename {
                title: title.to_owned(),
            },
        );
    }

    pub fn sync_archive(&self, key: &SessionKey, archived: bool) {
        let _ = conversation_catalog::sync_mutate_row(
            &self.home_dir,
            &key.profile,
            key.conversation_id.clone(),
            ConversationMutation::Archive { archived },
        );
    }

    pub fn sync_delete(&self, key: &SessionKey) {
        let _ = conversation_catalog::sync_mutate_row(
            &self.home_dir,
            &key.profile,
            key.conversation_id.clone(),
            ConversationMutation::Delete,
        );
        let _ = unified_history::delete_thread_by_id(
            &self.home_dir,
            &key.profile,
            &key.conversation_id,
        );
    }

    pub fn recall_memory(&self, project: Option<&str>, message: &str) -> Option<String> {
        if message.trim().is_empty() {
            return None;
        }
        mcp_memory::recall_memory_text(&self.home_dir, project, message)
    }
}

fn extract_title(snapshot: &SessionSnapshot) -> String {
    if let Some(title) = snapshot
        .native_ext
        .get("title")
        .and_then(|v| v.as_str())
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        return title.to_owned();
    }
    if let Some(first_user) = snapshot
        .messages
        .iter()
        .find(|m| m.role.eq_ignore_ascii_case("user") && !m.text.trim().is_empty())
    {
        return first_user.text.trim().chars().take(60).collect();
    }
    snapshot.key.conversation_id.clone()
}
