//! Unified cross-platform session contract for Rust SessionRuntime.

use serde::{Deserialize, Serialize};
use serde_json::Value;
pub use super::markdown_blocks::{CanonicalMarkdownBlock, MarkdownBlockPatch};
pub use super::store::feed_projection::CanonicalTurnFeedSummary;
pub use super::subagent_types::SessionSubagent;
use std::fmt;

pub(crate) const CAPABILITY: &str = "session-runtime-v2";

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum ProviderId {
    Codex,
    Claude,
    Opencode,
    Acp,
    Agy,
    Dsh,
}

impl ProviderId {
    pub fn parse(raw: &str) -> Option<Self> {
        match raw.trim().to_ascii_lowercase().as_str() {
            "codex" => Some(Self::Codex),
            "claude" => Some(Self::Claude),
            "opencode" => Some(Self::Opencode),
            "acp" => Some(Self::Acp),
            "agy" => Some(Self::Agy),
            "dsh" => Some(Self::Dsh),
            _ => None,
        }
    }

    pub fn as_str(self) -> &'static str {
        match self {
            Self::Codex => "codex",
            Self::Claude => "claude",
            Self::Opencode => "opencode",
            Self::Acp => "acp",
            Self::Agy => "agy",
            Self::Dsh => "dsh",
        }
    }
}

impl fmt::Display for ProviderId {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.as_str())
    }
}

/// Strict isolation boundary for state, queries, and WebSocket delivery.
#[derive(Debug, Clone, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SessionKey {
    pub profile: String,
    pub provider: ProviderId,
    pub conversation_id: String,
}

impl SessionKey {
    pub fn validated(
        profile: impl Into<String>,
        provider: ProviderId,
        conversation_id: impl Into<String>,
    ) -> Result<Self, String> {
        let profile = profile.into().trim().to_owned();
        let conversation_id = conversation_id.into().trim().to_owned();
        if !valid_profile(&profile) {
            return Err("Invalid profile".to_owned());
        }
        if !valid_conversation_id(&conversation_id) {
            return Err("Invalid conversationId".to_owned());
        }
        Ok(Self {
            profile,
            provider,
            conversation_id,
        })
    }
}

pub fn valid_profile(profile: &str) -> bool {
    !profile.is_empty()
        // Profile names are also directory components, not path aliases.
        && !matches!(profile, "." | "..")
        && profile.len() <= 64
        && profile
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.'))
}

pub fn valid_conversation_id(id: &str) -> bool {
    !id.is_empty() && id.len() <= 256 && !id.chars().any(char::is_control)
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub enum RunPhase {
    #[default]
    Idle,
    Starting,
    Running,
    WaitingApproval,
    Cancelling,
    Error,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct RunState {
    pub phase: RunPhase,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub active_turn_id: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub status_text: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ToolRecord {
    pub id: String,
    pub kind: String,
    pub name: String,
    pub status: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub command: Option<String>,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub output: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub exit_code: Option<i32>,
    #[serde(default, skip_serializing_if = "Value::is_null")]
    pub meta: Value,
}

/// Chronologically ordered content block inside a `SessionMessage`, enabling any UI
/// to render interleaved reasoning, tool calls, and text without fragile client-side
/// reconstruction, while referencing `ToolRecord`s by `tool_id` to avoid duplicating
/// large tool outputs on the wire.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "kind", rename_all = "camelCase")]
pub enum MessageBlock {
    Text {
        text: String,
        #[serde(default, rename = "markdownBlocks")]
        markdown_blocks: Vec<CanonicalMarkdownBlock>,
    },
    Reasoning {
        text: String,
    },
    ToolCall {
        #[serde(rename = "toolId")]
        tool_id: String,
    },
}

fn is_zero_u64(v: &u64) -> bool {
    *v == 0
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SessionMessage {
    pub id: String,
    pub role: String,
    pub text: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub thought: Option<String>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub tool_calls: Vec<ToolRecord>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub blocks: Vec<MessageBlock>,
    #[serde(default, skip_serializing_if = "is_zero_u64")]
    pub content_rev: u64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub turn_id: Option<String>,
    #[serde(default)]
    pub streaming: bool,
    #[serde(default, skip_serializing_if = "Value::is_null")]
    pub meta: Value,
    #[serde(default)]
    pub updated_at_ms: i64,
}

fn is_false_bool(v: &bool) -> bool {
    !*v
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct ContextWindowState {
    pub used_tokens: u64,
    pub max_tokens: u64,
    /// Canonical percentage in `0.0..=100.0` across all providers on the shared wire.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub percent: Option<f32>,
    /// Active model ID associated with this context window capacity.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub model_id: Option<String>,
    /// True when `max_tokens` was resolved from model catalog/pricing metadata rather than reported natively.
    #[serde(default, skip_serializing_if = "is_false_bool")]
    pub max_tokens_estimated: bool,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct UsageSummary {
    pub input_tokens: u64,
    pub output_tokens: u64,
    pub cached_input_tokens: u64,
    pub total_tokens: u64,
    #[serde(default, skip_serializing_if = "is_zero_u64")]
    pub cache_write_input_tokens: u64,
    #[serde(default, skip_serializing_if = "is_zero_u64")]
    pub reasoning_tokens: u64,
    #[serde(default, skip_serializing_if = "is_zero_u64")]
    pub total_duration_ms: u64,
    #[serde(default, skip_serializing_if = "is_zero_u32")]
    pub total_requests: u32,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub cost_usd: Option<f64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub cost_currency: Option<String>,
    #[serde(default, skip_serializing_if = "is_false_bool")]
    pub cost_estimated: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub quota_delta_label: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub equivalent_cost_usd: Option<f64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub equivalent_cost_cny: Option<f64>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub model_records: Vec<ModelUsageRecord>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct ModelUsageRecord {
    pub model_id: String,
    #[serde(default)]
    pub request_count: u32,
    #[serde(default)]
    pub input_tokens: u64,
    #[serde(default)]
    pub output_tokens: u64,
    #[serde(default, skip_serializing_if = "is_zero_u64")]
    pub reasoning_tokens: u64,
    #[serde(default, skip_serializing_if = "is_zero_u64")]
    pub cache_read_tokens: u64,
    #[serde(default, skip_serializing_if = "is_zero_u64")]
    pub cache_write_tokens: u64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub cost_usd: Option<f64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub cost_currency: Option<String>,
    #[serde(default, skip_serializing_if = "is_false_bool")]
    pub cost_estimated: bool,
}

/// First-class typed decision option on an `ApprovalItem`, aligned with
/// ACP v2 `PermissionOption` (`allow_once` / `allow_always` / `reject_once` / `reject_always`)
/// and provider-native decision IDs (Codex `availableDecisions`, OpenCode `once`/`always`/`reject`).
#[path = "types_wire.rs"] mod wire;
#[derive(Debug, Clone, PartialEq, Eq, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ApprovalOption {
    pub id: String,
    pub label: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub kind: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ApprovalItem {
    pub request_id: String,
    pub kind: String,
    pub title: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub preview: Option<String>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub options: Vec<ApprovalOption>,
    #[serde(default, skip_serializing_if = "Value::is_null")]
    pub payload: Value,
}

#[derive(Debug, Clone, PartialEq, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ConfigOption {
    pub id: String,
    pub category: String,
    pub label: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub description: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub control_type: Option<String>,
    pub value: Value,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub choices: Vec<Value>,
}

/// Provider's actual control catalog, independent of the shell. Common options
/// use the same ConfigOption shape as snapshots and writes; native_ext preserves
/// provider-specific non-secret capability/variant metadata.
/// Per-model tri-state capability metadata distinguishing "unknown / unprobed"
/// from "explicitly unsupported" (e.g., empty effort list when `efforts_known == Some(true)`).
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ModelControlMeta {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub efforts_known: Option<bool>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub thinking_known: Option<bool>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub default_effort: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ProviderControlCatalog {
    pub provider: ProviderId,
    #[serde(default)] pub config_options: Vec<ConfigOption>,
    #[serde(default, skip_serializing_if = "Value::is_null")] pub native_ext: Value,
    #[serde(default, skip_serializing_if = "std::collections::BTreeMap::is_empty")]
    pub model_bound_controls: std::collections::BTreeMap<String, Vec<ConfigOption>>,
    #[serde(default, skip_serializing_if = "std::collections::BTreeMap::is_empty")]
    pub model_control_meta: std::collections::BTreeMap<String, ModelControlMeta>,
}

/// First-class typed slash command exposed by a provider session.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SlashCommand {
    pub name: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub description: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub argument_hint: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub source: Option<String>,
}

fn default_plan_kind() -> String {
    "items".to_owned()
}

/// Single task entry in a structured execution plan, aligned with ACP v1/v2 `PlanEntry`
/// (`pending` / `in_progress` / `completed` / `cancelled`) and Codex `TurnPlanStep`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PlanEntry {
    pub content: String,
    pub status: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub priority: Option<String>,
}

/// First-class execution plan attached to a session, supporting both structured checklists
/// (`kind = "items"`) and Markdown plan documents (`kind = "markdown"`) per ACP v2 `plan_update`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SessionPlan {
    pub plan_id: String,
    #[serde(default = "default_plan_kind")]
    pub kind: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub explanation: Option<String>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub entries: Vec<PlanEntry>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub markdown: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub path: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SessionSummary {
    pub key: SessionKey,
    pub title: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub cwd: Option<String>,
    #[serde(default)]
    pub updated_at_ms: i64,
    #[serde(default)]
    pub phase: RunPhase,
    #[serde(default, skip_serializing_if = "is_zero_u32")]
    pub pending_approval_count: u32,
    #[serde(default, skip_serializing_if = "SessionCanonicalMeta::is_empty")]
    pub canonical_meta: SessionCanonicalMeta,
    #[serde(default, skip_serializing_if = "Value::is_null")]
    pub native_ext: Value,
}

/// Structured media or file attachment sent with a turn.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct SessionAttachment {
    #[serde(default)]
    pub id: String,
    #[serde(default)]
    pub name: String,
    #[serde(default)]
    pub path: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub mime_type: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub base64: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub url: Option<String>,
    #[serde(default)]
    pub is_image: bool,
    #[serde(default)]
    pub is_audio: bool,
    #[serde(default)]
    pub reference: bool,
}

fn is_zero_u32(v: &u32) -> bool {
    *v == 0
}

/// Native queue readback, not a UI draft or an optimistic dispatch receipt.
#[derive(Debug,Clone,PartialEq,Eq,Serialize,Deserialize)]
#[serde(rename_all="camelCase")]
pub struct SessionQueueEntry {
    pub id:String, pub text:String, pub attachment_count:u32,
    pub can_send_now:bool, pub can_delete:bool, pub interrupts_current_turn:bool,
    pub delivery:String,
}

/// Read-only chrome derived from the provider's native extension, not a
/// second runtime state machine or a source of native completion evidence.
/// An absent enclosing object means an older bridge did not project this.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct SessionProviderPresentation {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub session_notice: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub active_hook_notice: Option<String>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub prompt_suggestions: Vec<String>,
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub quota_exhausted: bool,
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub shell_active: bool,
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub revert_staged: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub last_error_code: Option<i32>,
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub background_activity: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub cloud_project_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub cloud: Option<bool>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub cloud_account: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub acp_provider: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub acp_provider_name: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub session_notice_severity: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub session_notice_detail: Option<String>,
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub session_notice_is_toast: bool,
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub acp_options_preview: bool,
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub acp_owns_session_controls: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub dsh_controls: Option<CanonicalDshControls>,
}

/// Strongly-typed DSH control observation promoted out of `native_ext`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct CanonicalDshControls {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub selected_model: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub reasoning_effort: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub permission_preset: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub plan_active: Option<bool>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub agent_preset: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub agent_preset_selectable: Option<bool>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub owner_kind: Option<String>,
}

/// Strongly-typed cross-platform session metadata promoted out of untyped `native_ext`
/// so any UI shell (Compose, SwiftUI, Web, TUI) can render core chrome and controls
/// without provider-specific JSON probing.
/// Authoritative run-phase and approval/attention projection for cross-platform UI shells.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CanonicalRunProjection {
    pub phase: String,
    pub foreground_active: bool,
    pub all_tasks_idle: bool,
    pub pending_approval_count: u32,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub pending_input_count: Option<u32>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub attention_request_ids: Vec<String>,
}

/// Authoritative MCP tool progress indicator promoted out of `native_ext["mcpToolProgress"]`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CanonicalMcpToolProgress {
    pub item_id: String,
    pub message: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub turn_id: Option<String>,
}

/// Authoritative pending or rejected control transition derived from provider native state.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CanonicalControlTransition {
    pub control_id: String,
    pub target_choice_id: String,
    pub state: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub reason: Option<String>,
}

/// Authoritative AGY Hub runtime/generation binding promoted out of `native_ext["agyHub"]`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct CanonicalAgyHubOwner {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub runtime_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub generation: Option<String>,
}

/// Authoritative AGY post-turn quota refresh receipt promoted out of `native_ext["agyQuotaRefresh"]`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct CanonicalAgyQuotaRefresh {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub runtime_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub generation: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub turn_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub updated_at_ms: Option<i64>,
}

/// Authoritative chat chrome, DSH internal subagent directory IDs, AGY queued client IDs,
/// and cloud account binding derived from provider native state.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct CanonicalChatChrome {
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub can_resume_dsh_queue: bool,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub dsh_internal_subagent_ids: Vec<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub agy_queued_client_ids: Option<Vec<String>>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub cloud_account: Option<String>,
    #[serde(default, skip_serializing_if = "std::collections::BTreeMap::is_empty")]
    pub acp_steer_receipts: std::collections::BTreeMap<String, String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub dsh_direct_owner_generation: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub agy_hub_owner: Option<CanonicalAgyHubOwner>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub agy_quota_refresh: Option<CanonicalAgyQuotaRefresh>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub claude_quota_signal: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub claude_owner_signal: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub dsh_active_permission: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub dsh_reasoning_effort: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub dsh_owner_runtime_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub dsh_owner_generation: Option<String>,
}

/// Evidence that the store has enriched the cumulative usage receipt against
/// its complete native transcript at a particular owner and revision.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CanonicalUsageProjection {
    pub version: u32,
    pub key: SessionKey,
    pub bridge_epoch: u64,
    pub revision: u64,
    pub observed_at_ms: i64,
    /// True when cumulative tokens were available before pricing enrichment.
    /// Otherwise older receipt-only prices may still need compatibility projection.
    pub prices_complete: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub runtime_id: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct SessionCanonicalMeta {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub runtime_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub title: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub cwd: Option<String>,
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub archived: bool,
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub compacting: bool,
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub plan_mode: bool,
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub can_steer: bool,
    #[serde(default, skip_serializing_if = "is_zero_u32")]
    pub queued_count: u32,
    #[serde(default,skip_serializing_if="Vec::is_empty")]
    pub queued_items: Vec<SessionQueueEntry>,
    #[serde(default,skip_serializing_if="std::ops::Not::not")]
    pub queue_details_complete: bool,
    #[serde(default, skip_serializing_if="Option::is_none")]
    pub provider_presentation: Option<SessionProviderPresentation>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub run_projection: Option<CanonicalRunProjection>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub mcp_tool_progress: Option<Vec<CanonicalMcpToolProgress>>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub non_blocking_interactions: Option<Vec<ApprovalItem>>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub control_transitions: Option<Vec<CanonicalControlTransition>>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub chat_chrome: Option<CanonicalChatChrome>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub usage_projection: Option<CanonicalUsageProjection>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub terminal_receipt: Option<CanonicalTerminalReceipt>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub owner_generation: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub execution_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub acp_unconfirmed_outcome: Option<CanonicalAcpUnconfirmedOutcome>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub linked_voice_operation: Option<CanonicalLinkedVoiceOperation>,
    /// Per-turn execution step summary & merged file-diff projection.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub turn_summaries: Option<Vec<CanonicalTurnFeedSummary>>,
    /// This wire owns the native plans list, including authoritative emptiness.
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub plan_projection_complete: bool,
    /// Native subagent rows and their lifecycle are authoritative on this wire.
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub subagent_projection_complete: bool,
    /// Authoritative session list/summary metadata projected from driver `native_ext`.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub summary_meta: Option<CanonicalSummaryMeta>,
}

/// Authoritative session list/summary metadata projected by Rust from driver `native_ext`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct CanonicalSummaryMeta {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub created_at_ms: Option<i64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub preview: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub workspace_uri: Option<String>,
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub pinned: bool,
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub has_unread: bool,
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub not_fully_idle: bool,
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub hide_from_conversation_list: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub parent_conversation_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub subagent_role: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub run_status: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub run_summary: Option<String>,
    #[serde(default, skip_serializing_if = "is_zero_u32")]
    pub step_count: u32,
    #[serde(default, skip_serializing_if = "is_zero_u32")]
    pub waiting_step_count: u32,
}

/// Authoritative owner-verified terminal turn receipt projected out of `native_ext["teamTurnReceipt"]`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CanonicalTerminalReceipt {
    pub identity: String,
    pub turn_id: String,
    pub phase: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub summary: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub counter: Option<u64>,
}

/// Authoritative ACP unconfirmed prompt outcome projected out of `lastPromptFailure` / `lastPromptResult`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CanonicalAcpUnconfirmedOutcome {
    pub turn_id: String,
    pub message: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CanonicalLinkedVoiceStep {
    pub id: String,
    pub name: String,
    pub status: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub result: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CanonicalLinkedVoiceArtifact {
    pub message_id: String,
    pub name: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub path: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub resource_id: Option<String>,
}

/// Authoritative linked Codex voice operation projected out of `voiceWorker` + `voiceOperation`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CanonicalLinkedVoiceOperation {
    pub source_key: SessionKey,
    pub source_runtime_id: String,
    pub worker_runtime_id: String,
    pub generation: String,
    pub bridge_epoch: u64,
    pub account_epoch: String,
    pub transaction_id: String,
    pub operation_name: String,
    pub source_epoch: u64,
    pub source_revision: u64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub worker_turn_id: Option<String>,
    pub phase: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub last_step: Option<CanonicalLinkedVoiceStep>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub result: Option<String>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub artifacts: Vec<CanonicalLinkedVoiceArtifact>,
    pub submitted_at_ms: u64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub source_generation: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub source_account_epoch: Option<String>,
}

impl SessionCanonicalMeta {
    pub fn is_empty(&self) -> bool {
        self.runtime_id.is_none()
            && self.title.is_none()
            && self.cwd.is_none()
            && !self.archived
            && !self.compacting
            && !self.plan_mode
            && !self.can_steer
            && self.queued_count == 0
            && self.queued_items.is_empty() && !self.queue_details_complete
            && self.provider_presentation.is_none()
            && self.run_projection.is_none()
            && self.mcp_tool_progress.is_none()
            && self.non_blocking_interactions.is_none()
            && self.control_transitions.is_none()
            && self.chat_chrome.is_none()
            && self.usage_projection.is_none()
            && self.terminal_receipt.is_none()
            && self.owner_generation.is_none()
            && self.execution_id.is_none()
            && self.acp_unconfirmed_outcome.is_none()
            && self.linked_voice_operation.is_none()
            && self.turn_summaries.is_none()
            && !self.plan_projection_complete
            && !self.subagent_projection_complete
            && self.summary_meta.is_none()
    }
}

/// Complete renderable state for a single conversation.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SessionSnapshot {
    pub key: SessionKey,
    #[serde(default)]
    pub bridge_epoch: u64,
    pub revision: u64,
    pub messages: Vec<SessionMessage>,
    /// Present only in explicitly negotiated transport views, never store snapshots.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub history_window: Option<super::history_window::HistoryWindow>,
    pub run_state: RunState,
    pub context_state: ContextWindowState,
    pub usage: UsageSummary,
    pub pending_approvals: Vec<ApprovalItem>,
    pub config_options: Vec<ConfigOption>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub slash_commands: Vec<SlashCommand>,
    #[serde(default)]
    pub plans: Vec<SessionPlan>,
    #[serde(default)]
    pub subagents: Vec<SessionSubagent>,
    #[serde(default, skip_serializing_if = "SessionCanonicalMeta::is_empty")]
    pub canonical_meta: SessionCanonicalMeta,
    #[serde(default, skip_serializing_if = "Value::is_null")]
    pub native_ext: Value,
    pub updated_at_ms: i64,
}

impl SessionSnapshot {
    pub fn empty(key: SessionKey) -> Self {
        Self {
            key,
            bridge_epoch: 0,
            revision: 0,
            messages: Vec::new(),
            history_window: None,
            run_state: RunState::default(),
            context_state: ContextWindowState::default(),
            usage: UsageSummary::default(),
            pending_approvals: Vec::new(),
            config_options: Vec::new(),
            slash_commands: Vec::new(),
            plans: Vec::new(),
            subagents: Vec::new(),
            canonical_meta: SessionCanonicalMeta { plan_projection_complete: true, ..Default::default() },
            native_ext: Value::Null,
            updated_at_ms: now_ms(),
        }
    }
}

/// Incremental mutations applied to a SessionSnapshot and broadcast to subscribers.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(tag = "kind", rename_all = "camelCase")]
pub enum SessionDelta {
    MessageUpsert {
        message: SessionMessage,
    },
    MessageAppend {
        message_id: String,
        role: String,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        turn_id: Option<String>,
        delta: String,
    },
    MessageFinish {
        message_id: String,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        final_text: Option<String>,
    },
    ThoughtAppend {
        message_id: String,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        turn_id: Option<String>,
        delta: String,
    },
    ToolRecordUpsert {
        message_id: String,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        turn_id: Option<String>,
        tool: ToolRecord,
    },
    ToolOutputAppend {
        message_id: String,
        tool_id: String,
        delta: String,
    },
    RunStateChanged {
        run_state: RunState,
    },
    ApprovalAdded {
        approval: ApprovalItem,
    },
    ApprovalResolved {
        request_id: String,
    },
    ContextUpdated {
        context_state: ContextWindowState,
    },
    UsageUpdated { usage: UsageSummary },
    ConfigUpdated { config_options: Vec<ConfigOption> },
    SlashCommandsUpdated { slash_commands: Vec<SlashCommand> },
    PlanUpdated { plan: SessionPlan },
    PlanRemoved { plan_id: String },
    SubagentUpdated { subagent: SessionSubagent },
    SubagentRemoved { subagent_id: String },
    CanonicalMetaUpdated { canonical_meta: SessionCanonicalMeta },
    NativeExtPatched { patch: Value },
    SnapshotReplaced { snapshot: Box<SessionSnapshot> },
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SessionEventEnvelope {
    pub key: SessionKey,
    #[serde(default)]
    pub bridge_epoch: u64,
    pub revision: u64,
    pub ts_ms: i64,
    pub delta: SessionDelta,
    // Projection changes share the same revision as the underlying event.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub canonical_meta: Option<SessionCanonicalMeta>,
    /// Incremental Block Diff patch for streaming assistant Markdown text blocks.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub markdown_block_patch: Option<MarkdownBlockPatch>,
    /// Atomic plan replacement owned by an accepted native control event.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub resolved_plans: Option<Vec<SessionPlan>>,
    /// The SubagentUpdated payload is the final row after native identity/state merge.
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub subagent_resolved: bool,
    /// Bulk replacement only on owner invalidation or canonical child digest changes.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub resolved_subagents: Option<Vec<SessionSubagent>>,
    /// Exact native child folding changes, never repeated full transcript rows.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub folded_children: Vec<FoldedChildReceipt>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FoldedChildReceipt {
    pub message_id: String,
    #[serde(default)] pub parent_tool_id: Option<String>,
}

/// Delivery semantics when submitting a user turn while a turn may already be active.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub enum DeliveryMode {
    #[default]
    FollowUp,
    Steer,
}

/// Unified command contract for POST /api/v2/sessions/command.
#[derive(Debug, Clone, Deserialize)]
#[serde(tag = "command", rename_all = "camelCase")]
pub enum SessionCommand {
    Create {
        provider: ProviderId,
        #[serde(default)]
        params: Value,
    },
    Resume {
        provider: ProviderId,
        #[serde(rename = "conversationId")]
        conversation_id: String,
        #[serde(default)]
        params: Value,
    },
    Send {
        provider: ProviderId,
        #[serde(rename = "conversationId")]
        conversation_id: String,
        #[serde(default)]
        input: Value,
        #[serde(default)]
        attachments: Vec<SessionAttachment>,
        #[serde(default)]
        params: Value,
        #[serde(rename = "timeoutMs", default)]
        timeout_ms: Option<u64>,
        #[serde(rename = "clientTxnId", alias = "clientMessageId", default)]
        client_txn_id: Option<String>,
        #[serde(rename = "deliveryMode", default)]
        delivery_mode: Option<DeliveryMode>,
    },
    Cancel {
        provider: ProviderId,
        #[serde(rename = "conversationId")]
        conversation_id: String,
    },
    Approve {
        provider: ProviderId,
        #[serde(rename = "conversationId")]
        conversation_id: String,
        #[serde(rename = "requestId")]
        request_id: String,
        #[serde(default)]
        result: Option<Value>,
        #[serde(default)]
        error: Option<Value>,
    },
    SetConfig {
        provider: ProviderId,
        #[serde(rename = "conversationId")]
        conversation_id: String,
        #[serde(default)]
        patch: Value,
        #[serde(default, rename = "persistDefault")]
        persist_default: bool,
    },
    Delete {
        provider: ProviderId,
        #[serde(rename = "conversationId")]
        conversation_id: String,
    },
    Rename {
        provider: ProviderId,
        #[serde(rename = "conversationId")]
        conversation_id: String,
        title: String,
    },
    Archive {
        provider: ProviderId,
        #[serde(rename = "conversationId")]
        conversation_id: String,
        archived: bool,
    },
    Fork {
        provider: ProviderId,
        #[serde(rename = "conversationId")]
        conversation_id: String,
        #[serde(default)]
        params: Value,
    },
    Compact {
        provider: ProviderId,
        #[serde(rename = "conversationId")]
        conversation_id: String,
        #[serde(default)]
        params: Value,
    },
    Revert {
        provider: ProviderId,
        #[serde(rename = "conversationId")]
        conversation_id: String,
        #[serde(default)]
        params: Value,
    },
    Action {
        provider: ProviderId,
        #[serde(rename = "conversationId")]
        conversation_id: String,
        action: String,
        #[serde(default)]
        params: Value,
    },
}

impl SessionCommand {
    pub(super) fn session_target(&self) -> Option<(ProviderId, &str)> {
        match self {
            Self::Create { .. } => None,
            Self::Resume { provider, conversation_id, .. }
            | Self::Send { provider, conversation_id, .. }
            | Self::Cancel { provider, conversation_id }
            | Self::Approve { provider, conversation_id, .. }
            | Self::SetConfig { provider, conversation_id, .. }
            | Self::Delete { provider, conversation_id }
            | Self::Rename { provider, conversation_id, .. }
            | Self::Archive { provider, conversation_id, .. }
            | Self::Fork { provider, conversation_id, .. }
            | Self::Compact { provider, conversation_id, .. }
            | Self::Revert { provider, conversation_id, .. }
            | Self::Action { provider, conversation_id, .. } => Some((*provider, conversation_id)),
        }
    }
}

/// Server-to-client WebSocket frames for GET /api/v2/sessions/ws.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(tag = "type", rename_all = "camelCase")]
pub enum WsServerFrame {
    Snapshot {
        snapshot: SessionSnapshot,
    },
    Delta {
        event: SessionEventEnvelope,
    },
    Resync {
        key: SessionKey,
        reason: String,
        snapshot: SessionSnapshot,
    },
    HistoryPage { page: super::history_window::HistoryPage },
    HistoryPageStale { key: SessionKey },
    Error {
        message: String,
    },
    Pong {
        ts_ms: i64,
        /// An initial replay (including an empty replay) has been delivered.
        #[serde(default, skip_serializing_if = "Option::is_none")]
        synchronized: Option<SessionSyncReceipt>,
    },
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SessionSyncReceipt {
    pub key: SessionKey,
    pub bridge_epoch: u64,
    pub revision: u64,
}

/// Client-to-server WebSocket control frames for GET /api/v2/sessions/ws.
#[derive(Debug, Clone, Deserialize)]
#[serde(tag = "type", rename_all = "camelCase")]
pub enum WsClientFrame {
    Switch {
        #[serde(default)]
        profile: Option<String>,
        provider: ProviderId,
        #[serde(rename = "conversationId")]
        conversation_id: String,
        #[serde(rename = "sinceRevision", default)]
        since_revision: Option<u64>,
        #[serde(rename = "sinceEpoch", default)]
        since_epoch: Option<u64>,
    },
    HistoryBefore {
        key: SessionKey,
        #[serde(rename = "bridgeEpoch")]
        bridge_epoch: u64,
        revision: u64,
        #[serde(rename = "beforeMessageId")]
        before_message_id: String,
        #[serde(rename = "beforeCount")]
        before_count: usize,
    },
    HistoryFull { key: SessionKey },
    Ping,
}

/// Strongly-typed runtime capability descriptor advertised by each registered `ProviderDriver`.
/// Follows the Zed/ACP v2 + HAPI capability-matrix pattern: the common core exposes
/// lifecycle and interaction capabilities uniformly while each native provider advertises
/// its exact permission/sandbox model and supported `native_action` names without flattening.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ProviderCapabilities {
    pub provider: ProviderId,
    pub protocol: String,
    pub permission_model: String,
    pub supports_delete: bool,
    pub supports_rename: bool,
    pub supports_archive: bool,
    pub supports_fork: bool,
    pub supports_compact: bool,
    pub supports_revert: bool,
    pub supports_steer: bool,
    pub supports_queue: bool,
    pub supports_slash_commands: bool,
    pub supports_mcp: bool,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub native_actions: Vec<String>,
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub native_actions_complete: bool,
    #[serde(default, skip_serializing_if = "ProviderSettingsCapabilities::is_empty")]
    pub settings: ProviderSettingsCapabilities,
}

/// Settings-surface capability flags allowing a single unified provider detail screen
/// to render shared sections and provider-unique extension slots without hardcoding `AgentKind`.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ProviderSettingsCapabilities {
    #[serde(default)]
    pub supports_hooks: bool,
    #[serde(default)]
    pub supports_rules: bool,
    #[serde(default)]
    pub supports_schedules: bool,
    #[serde(default)]
    pub supports_web_console: bool,
    #[serde(default)]
    pub supports_pty: bool,
    #[serde(default)]
    pub supports_custom_providers: bool,
    #[serde(default)]
    pub supports_instructions: bool,
    #[serde(default)]
    pub supports_memory: bool,
}

impl ProviderSettingsCapabilities {
    pub fn is_empty(&self) -> bool {
        !(self.supports_hooks
            || self.supports_rules
            || self.supports_schedules
            || self.supports_web_console
            || self.supports_pty
            || self.supports_custom_providers
            || self.supports_instructions
            || self.supports_memory)
    }
}

impl ProviderCapabilities {
    pub fn minimal(provider: ProviderId) -> Self {
        Self {
            provider,
            protocol: "unknown".to_owned(),
            permission_model: "default".to_owned(),
            supports_delete: false,
            supports_rename: false,
            supports_archive: false,
            supports_fork: false,
            supports_compact: false,
            supports_revert: false,
            supports_steer: false,
            supports_queue: false,
            supports_slash_commands: false,
            supports_mcp: false,
            native_actions: Vec::new(),
            native_actions_complete: false,
            settings: ProviderSettingsCapabilities::default(),
        }
    }
}

pub fn now_ms() -> i64 {
    chrono::Utc::now().timestamp_millis()
}
