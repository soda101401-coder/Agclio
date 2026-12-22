use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::collections::BTreeMap;

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Serialize, Deserialize)]
pub enum CascadeRunStatus {
    #[default]
    #[serde(rename = "CASCADE_RUN_STATUS_UNSPECIFIED")]
    Unspecified,
    #[serde(rename = "CASCADE_RUN_STATUS_IDLE")]
    Idle,
    #[serde(rename = "CASCADE_RUN_STATUS_RUNNING")]
    Running,
    #[serde(rename = "CASCADE_RUN_STATUS_BUSY")]
    Busy,
    #[serde(rename = "CASCADE_RUN_STATUS_CANCELING")]
    Canceling,
    #[serde(other)]
    Unknown,
}

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Serialize, Deserialize)]
pub enum ExecutorTerminationReason {
    #[default]
    #[serde(rename = "EXECUTOR_TERMINATION_REASON_UNSPECIFIED")]
    Unspecified,
    #[serde(rename = "EXECUTOR_TERMINATION_REASON_ERROR")]
    Error,
    #[serde(rename = "EXECUTOR_TERMINATION_REASON_USER_CANCELED")]
    UserCanceled,
    #[serde(rename = "EXECUTOR_TERMINATION_REASON_MAX_INVOCATIONS")]
    MaxInvocations,
    #[serde(rename = "EXECUTOR_TERMINATION_REASON_MAX_FORCED_INVOCATIONS")]
    MaxForcedInvocations,
    #[serde(rename = "EXECUTOR_TERMINATION_REASON_MAX_TOKEN_BUDGET_EXCEEDED")]
    MaxTokenBudgetExceeded,
    #[serde(rename = "EXECUTOR_TERMINATION_REASON_EARLY_CONTINUE")]
    EarlyContinue,
    #[serde(rename = "EXECUTOR_TERMINATION_REASON_CHAINED")]
    Chained,
    #[serde(rename = "EXECUTOR_TERMINATION_REASON_NO_TOOL_CALL")]
    NoToolCall,
    #[serde(rename = "EXECUTOR_TERMINATION_REASON_TERMINAL_STEP_TYPE")]
    TerminalStepType,
    #[serde(rename = "EXECUTOR_TERMINATION_REASON_TERMINAL_CUSTOM_HOOK")]
    TerminalCustomHook,
    #[serde(rename = "EXECUTOR_TERMINATION_REASON_INJECTED_RESPONSE")]
    InjectedResponse,
    #[serde(other)]
    Unknown,
}

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Serialize, Deserialize)]
pub enum CortexStepStatus {
    #[default]
    #[serde(rename = "CORTEX_STEP_STATUS_UNSPECIFIED")]
    Unspecified,
    #[serde(rename = "CORTEX_STEP_STATUS_PENDING")]
    Pending,
    #[serde(rename = "CORTEX_STEP_STATUS_QUEUED")]
    Queued,
    #[serde(rename = "CORTEX_STEP_STATUS_GENERATING")]
    Generating,
    #[serde(rename = "CORTEX_STEP_STATUS_RUNNING")]
    Running,
    #[serde(rename = "CORTEX_STEP_STATUS_WAITING")]
    Waiting,
    #[serde(rename = "CORTEX_STEP_STATUS_DONE")]
    Done,
    #[serde(rename = "CORTEX_STEP_STATUS_ERROR")]
    Error,
    #[serde(
        rename = "CORTEX_STEP_STATUS_CANCELED",
        alias = "CORTEX_STEP_STATUS_CANCELLED"
    )]
    Canceled,
    #[serde(rename = "CORTEX_STEP_STATUS_INTERRUPTED")]
    Interrupted,
    #[serde(other)]
    Unknown,
}

impl CortexStepStatus {
    pub fn is_active(self) -> bool {
        matches!(
            self,
            Self::Running | Self::Pending | Self::Generating | Self::Queued
        )
    }

    pub fn is_executing(self) -> bool {
        matches!(self, Self::Running | Self::Generating)
    }

    pub fn is_terminal(self) -> bool {
        matches!(
            self,
            Self::Done | Self::Error | Self::Canceled | Self::Interrupted
        )
    }
}

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Serialize, Deserialize)]
pub enum FileChangeType {
    #[default]
    #[serde(rename = "FILE_CHANGE_TYPE_UNSPECIFIED")]
    Unspecified,
    #[serde(rename = "FILE_CHANGE_TYPE_CREATE")]
    Create,
    #[serde(rename = "FILE_CHANGE_TYPE_MODIFY")]
    Modify,
    #[serde(rename = "FILE_CHANGE_TYPE_DELETE")]
    Delete,
    #[serde(other)]
    Unknown,
}

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Serialize, Deserialize)]
pub enum UnifiedDiffLineType {
    #[default]
    #[serde(rename = "UNIFIED_DIFF_LINE_TYPE_UNSPECIFIED")]
    Unspecified,
    #[serde(rename = "UNIFIED_DIFF_LINE_TYPE_INSERT")]
    Insert,
    #[serde(rename = "UNIFIED_DIFF_LINE_TYPE_DELETE")]
    Delete,
    #[serde(rename = "UNIFIED_DIFF_LINE_TYPE_UNCHANGED")]
    Unchanged,
    #[serde(other)]
    Unknown,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RawAgentStateUpdate {
    #[serde(default, alias = "conversation_id")]
    pub conversation_id: String,
    #[serde(default, alias = "trajectory_id")]
    pub trajectory_id: String,
    #[serde(default)]
    pub status: CascadeRunStatus,
    #[serde(default, alias = "fully_idle")]
    pub fully_idle: bool,
    #[serde(default, alias = "open_elsewhere")]
    pub open_elsewhere: bool,
    #[serde(default, alias = "main_trajectory_update")]
    pub main_trajectory_update: Option<RawMainTrajectoryUpdate>,
    #[serde(default, alias = "subtrajectory_updates")]
    pub subtrajectory_updates: BTreeMap<String, RawTrajectoryUpdate>,
    #[serde(default, alias = "context_window_usage")]
    pub context_window_usage: Option<RawContextWindowUsage>,
    #[serde(default, alias = "compaction_info")]
    pub compaction_info: Option<RawCompactionInfo>,
    #[serde(default, alias = "step_hooks")]
    pub step_hooks: BTreeMap<i32, Value>,
    #[serde(default, alias = "turn_cost_by_key")]
    pub turn_cost_by_key: BTreeMap<String, f64>,
    #[serde(default, alias = "session_cost_usd")]
    pub session_cost_usd: Option<f64>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RawMainTrajectoryUpdate {
    #[serde(default, alias = "steps_update")]
    pub steps_update: Option<RawStepsUpdate>,
    #[serde(default, alias = "executor_metadatas_update")]
    pub executor_metadatas_update: Option<RawExecutorMetadatasUpdate>,
    #[serde(default, alias = "last_step_error")]
    pub last_step_error: Option<CortexErrorDetails>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RawTrajectoryUpdate {
    #[serde(default)]
    pub status: CascadeRunStatus,
    #[serde(default)]
    pub killed: bool,
    #[serde(default, alias = "fully_idle")]
    pub fully_idle: bool,
    #[serde(default, alias = "steps_update")]
    pub steps_update: Option<RawStepsUpdate>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RawStepsUpdate {
    #[serde(default)]
    pub indices: Vec<i32>,
    #[serde(default)]
    pub steps: Vec<RawStep>,
    #[serde(default, alias = "total_length")]
    pub total_length: i32,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RawExecutorMetadatasUpdate {
    #[serde(default, alias = "executor_metadatas")]
    pub executor_metadatas: Vec<RawExecutorMetadata>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RawExecutorMetadata {
    #[serde(default, alias = "termination_reason")]
    pub termination_reason: ExecutorTerminationReason,
    #[serde(default, alias = "execution_error")]
    pub execution_error: Option<String>,
    #[serde(default, alias = "last_step_idx")]
    pub last_step_idx: Option<i32>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RawContextWindowUsage {
    #[serde(default, alias = "last_step_index")]
    pub last_step_index: i32,
    #[serde(default, alias = "estimated_tokens_used")]
    pub estimated_tokens_used: i64,
    #[serde(default, alias = "max_context_tokens")]
    pub max_context_tokens: Option<i64>,
    #[serde(default, alias = "estimated_after_compaction")]
    pub estimated_after_compaction: bool,
    #[serde(default, alias = "token_groups")]
    pub token_groups: BTreeMap<String, i64>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RawCompactionInfo {
    #[serde(default, alias = "compacted_at_step_indices")]
    pub compacted_at_step_indices: Vec<i32>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RawModelUsage {
    #[serde(default, alias = "input_tokens")]
    pub input_tokens: i64,
    #[serde(default, alias = "output_tokens")]
    pub output_tokens: i64,
    #[serde(default, alias = "response_output_tokens")]
    pub response_output_tokens: i64,
    #[serde(default, alias = "thinking_output_tokens")]
    pub thinking_output_tokens: i64,
    #[serde(default, alias = "cache_read_tokens")]
    pub cache_read_tokens: i64,
    #[serde(default, alias = "cache_write_tokens")]
    pub cache_write_tokens: i64,
    #[serde(default, alias = "model_name")]
    pub model_name: Option<String>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RawStepMetadata {
    #[serde(default, alias = "tool_call")]
    pub tool_call: Option<RawChatToolCall>,
    #[serde(default, alias = "tool_summary")]
    pub tool_summary: String,
    #[serde(default, alias = "tool_action")]
    pub tool_action: String,
    #[serde(default, alias = "generator_model")]
    pub generator_model: Option<String>,
    #[serde(default, alias = "model_usage")]
    pub model_usage: Option<RawModelUsage>,
    #[serde(default, alias = "created_at_ms", alias = "created_at")]
    pub created_at_ms: Option<i64>,
    #[serde(default, alias = "started_at_ms", alias = "started_at")]
    pub started_at_ms: Option<i64>,
    #[serde(default, alias = "completed_at_ms", alias = "completed_at")]
    pub completed_at_ms: Option<i64>,
    #[serde(default, alias = "finished_generating_at_ms", alias = "finished_generating_at")]
    pub finished_generating_at_ms: Option<i64>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RawChatToolCall {
    #[serde(default)]
    pub id: String,
    #[serde(default)]
    pub name: String,
    #[serde(default, alias = "arguments_json")]
    pub arguments_json: Option<String>,
    #[serde(default)]
    pub args: Option<Value>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RawPlannerResponse {
    #[serde(default)]
    pub thinking: String,
    #[serde(default)]
    pub response: String,
    #[serde(default, alias = "thinking_duration_ms")]
    pub thinking_duration_ms: Option<i64>,
    #[serde(default)]
    pub error: Option<CortexErrorDetails>,
    #[serde(default, alias = "tool_calls")]
    pub tool_calls: Vec<RawChatToolCall>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RawErrorMessage {
    #[serde(default)]
    pub error: Option<CortexErrorDetails>,
    #[serde(default, alias = "should_show_user")]
    pub should_show_user: bool,
    #[serde(default)]
    pub message: Option<String>,
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CortexErrorDetails {
    #[serde(default, alias = "user_error_message")]
    pub user_error_message: String,
    #[serde(default, alias = "short_error")]
    pub short_error: String,
    #[serde(default, alias = "full_error")]
    pub full_error: String,
    #[serde(default, alias = "model_error_message")]
    pub model_error_message: String,
    #[serde(default)]
    pub details: String,
    #[serde(default, alias = "error_code", alias = "code")]
    pub error_code: i32,
    #[serde(default, alias = "error_id")]
    pub error_id: String,
    #[serde(default, alias = "structured_error_parts")]
    pub structured_error_parts: Vec<Value>,
    #[serde(default)]
    pub message: String,
}

impl CortexErrorDetails {
    pub fn real_error(&self) -> Option<&Self> {
        let has_content = !self.user_error_message.trim().is_empty()
            || !self.short_error.trim().is_empty()
            || !self.full_error.trim().is_empty()
            || !self.model_error_message.trim().is_empty()
            || !self.details.trim().is_empty()
            || !self.message.trim().is_empty()
            || self.error_code != 0
            || !self.structured_error_parts.is_empty();
        has_content.then_some(self)
    }

    pub fn display_summary(&self) -> String {
        for candidate in [
            &self.user_error_message,
            &self.short_error,
            &self.message,
            &self.model_error_message,
            &self.full_error,
            &self.details,
        ] {
            let trimmed = candidate.trim();
            if !trimmed.is_empty() {
                return trimmed.to_string();
            }
        }
        if self.error_code != 0 {
            format!("Error code {}", self.error_code)
        } else {
            "Unknown error".to_string()
        }
    }
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RawUnifiedDiffLine {
    #[serde(rename = "type", default)]
    pub line_type: UnifiedDiffLineType,
    #[serde(default)]
    pub text: String,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RawUnifiedDiff {
    #[serde(default)]
    pub lines: Vec<RawUnifiedDiffLine>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RawDiff {
    #[serde(default, alias = "unified_diff")]
    pub unified_diff: Option<RawUnifiedDiff>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RawReplacementChunk {
    #[serde(default, alias = "target_content")]
    pub target_content: String,
    #[serde(default, alias = "replacement_content")]
    pub replacement_content: String,
    #[serde(default, alias = "start_line")]
    pub start_line: i32,
    #[serde(default, alias = "end_line")]
    pub end_line: i32,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RawReplacementChunkInfo {
    #[serde(default, alias = "original_chunk")]
    pub original_chunk: Option<RawReplacementChunk>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RawDiffStats {
    #[serde(default)]
    pub additions: i32,
    #[serde(default)]
    pub deletions: i32,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RawCodeAction {
    #[serde(default, alias = "action_spec")]
    pub action_spec: Option<Value>,
    #[serde(default, alias = "action_result")]
    pub action_result: Option<Value>,
    #[serde(default, alias = "replacement_infos")]
    pub replacement_infos: Vec<RawReplacementChunkInfo>,
    #[serde(default, alias = "diff_stats")]
    pub diff_stats: Option<RawDiffStats>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RawWriteToFile {
    #[serde(default, alias = "target_file_uri")]
    pub target_file_uri: String,
    #[serde(default, alias = "code_content")]
    pub code_content: Vec<String>,
    #[serde(default, alias = "file_created")]
    pub file_created: bool,
    #[serde(default)]
    pub diff: Option<RawDiff>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RawFileChange {
    #[serde(default, alias = "absolute_path_uri")]
    pub absolute_path_uri: String,
    #[serde(default, alias = "file_change_type")]
    pub file_change_type: FileChangeType,
    #[serde(default)]
    pub diff: Option<RawDiff>,
    #[serde(default, alias = "replacement_chunks")]
    pub replacement_chunks: Vec<RawReplacementChunk>,
    #[serde(default)]
    pub instruction: String,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RawStep {
    #[serde(rename = "type", default)]
    pub step_type: String,
    #[serde(default)]
    pub status: CortexStepStatus,
    #[serde(default, alias = "step_index")]
    pub step_index: Option<i32>,
    #[serde(default, alias = "trajectory_id")]
    pub trajectory_id: Option<String>,
    #[serde(default)]
    pub metadata: Option<RawStepMetadata>,
    #[serde(default, alias = "user_input")]
    pub user_input: Option<Value>,
    #[serde(default, alias = "planner_response")]
    pub planner_response: Option<RawPlannerResponse>,
    #[serde(default, alias = "system_message")]
    pub system_message: Option<Value>,
    #[serde(default, alias = "brain_update")]
    pub brain_update: Option<Value>,
    #[serde(default, alias = "task_boundary")]
    pub task_boundary: Option<Value>,
    #[serde(default, alias = "notify_user")]
    pub notify_user: Option<Value>,
    #[serde(default, alias = "error_message")]
    pub error_message: Option<RawErrorMessage>,
    #[serde(default)]
    pub error: Option<CortexErrorDetails>,
    #[serde(default, alias = "requested_interaction")]
    pub requested_interaction: Option<Value>,
    #[serde(default, alias = "completed_interactions")]
    pub completed_interactions: Vec<Value>,
    #[serde(default)]
    pub generic: Option<Value>,
    #[serde(default, alias = "run_command")]
    pub run_command: Option<Value>,
    #[serde(default, alias = "view_file")]
    pub view_file: Option<Value>,
    #[serde(default, alias = "code_action")]
    pub code_action: Option<RawCodeAction>,
    #[serde(default, alias = "write_to_file")]
    pub write_to_file: Option<RawWriteToFile>,
    #[serde(default, alias = "file_change", alias = "modifyFile")]
    pub file_change: Option<RawFileChange>,
    #[serde(default, alias = "list_directory")]
    pub list_directory: Option<Value>,
    #[serde(default, alias = "grep_search")]
    pub grep_search: Option<Value>,
    #[serde(default)]
    pub find: Option<Value>,
    #[serde(default, alias = "search_web")]
    pub search_web: Option<Value>,
    #[serde(default, alias = "read_url_content")]
    pub read_url_content: Option<Value>,
    #[serde(default, alias = "mcp_tool", alias = "callMcpTool")]
    pub mcp_tool: Option<Value>,
    #[serde(default, alias = "ask_question")]
    pub ask_question: Option<Value>,
    #[serde(default, alias = "invoke_subagent")]
    pub invoke_subagent: Option<Value>,
    #[serde(default, alias = "browser_subagent")]
    pub browser_subagent: Option<Value>,
    #[serde(flatten)]
    pub extra: BTreeMap<String, Value>,
}

// ---------- Normalized Domain Outputs ----------

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ExtractedFileDiff {
    pub path: String,
    pub change_type: String,
    pub additions: i32,
    pub deletions: i32,
    pub unified_diff: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PlanStepItem {
    pub id: String,
    pub content: String,
    pub status: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ProjectedToolCall {
    pub id: String,
    pub step_index: i32,
    pub name: String,
    pub tool_type: String,
    pub status: String,
    pub command: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub action_title: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub output: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub file_diff: Option<ExtractedFileDiff>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "kind", rename_all = "camelCase")]
pub enum ProjectedBlock {
    Thinking {
        id: String,
        step_index: i32,
        text: String,
        status: String,
        #[serde(skip_serializing_if = "Option::is_none")]
        duration_ms: Option<i64>,
    },
    Text {
        id: String,
        step_index: i32,
        markdown: String,
        is_intermediate: bool,
        is_final: bool,
    },
    ToolExecution {
        id: String,
        step_index: i32,
        tool_call: ProjectedToolCall,
    },
    FileDiff {
        id: String,
        step_index: i32,
        summary: String,
        diff: ExtractedFileDiff,
    },
    SubagentActivity {
        id: String,
        step_index: i32,
        tool_name: String,
        #[serde(skip_serializing_if = "Option::is_none")]
        child_conversation_id: Option<String>,
        #[serde(skip_serializing_if = "Option::is_none")]
        role: Option<String>,
        #[serde(skip_serializing_if = "Option::is_none")]
        result_summary: Option<String>,
        status: String,
    },
    PlanProgress {
        id: String,
        step_index: i32,
        status: String,
        steps: Vec<PlanStepItem>,
    },
    InteractionRequest {
        id: String,
        step_index: i32,
        interaction_kind: String,
        status: String,
        command: String,
    },
    ErrorDetail {
        id: String,
        step_index: i32,
        status: String,
        message: String,
        error_code: i32,
    },
    CompactionEvent {
        id: String,
        step_index: i32,
        status: String,
    },
    SystemNotice {
        id: String,
        step_index: i32,
        text: String,
    },
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ProjectedAttachment {
    pub id: String,
    pub name: String,
    pub path: String,
    pub is_image: bool,
    pub is_audio: bool,
    pub duration_seconds: i32,
    pub mime_type: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub base64: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ProjectedMessage {
    pub id: String,
    pub role: String,
    pub step_index: i32,
    pub end_step_index: i32,
    pub content: String,
    pub is_streaming: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub model_id: Option<String>,
    pub blocks: Vec<ProjectedBlock>,
    pub tool_calls: Vec<ProjectedToolCall>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub turn_usage: Option<TurnUsageStats>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub attachments: Vec<ProjectedAttachment>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub client_message_id: Option<String>,
}

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum AgentRunPhase {
    #[default]
    Idle,
    Queued,
    WaitingModel,
    Thinking,
    Streaming,
    RunningCommand,
    Delegating,
    Compacting,
    WaitingApproval,
    WaitingInput,
    Retrying,
    RateLimited,
    Completed,
    Failed,
    Canceled,
}

impl AgentRunPhase {
    pub fn is_active(self) -> bool {
        !matches!(self, Self::Idle | Self::Completed | Self::Failed | Self::Canceled)
    }
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AgentRunSnapshot {
    pub phase: AgentRunPhase,
    pub label: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub target_object: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub turn_id: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub started_at_ms: Option<i64>,
    pub is_waiting_interaction: bool,
    pub is_compacting: bool,
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MetricValue {
    #[serde(skip_serializing_if = "Option::is_none")]
    pub value: Option<i64>,
    pub source: String, // "unknown" | "exact" | "estimated" | "last_known"
    pub updated_at_ms: i64,
}

impl MetricValue {
    pub fn unknown() -> Self {
        Self {
            value: None,
            source: "unknown".to_string(),
            updated_at_ms: 0,
        }
    }

    pub fn estimated(value: i64, now_ms: i64) -> Self {
        Self {
            value: Some(value),
            source: "estimated".to_string(),
            updated_at_ms: now_ms,
        }
    }

    pub fn last_known(value: i64, now_ms: i64) -> Self {
        Self {
            value: Some(value),
            source: "last_known".to_string(),
            updated_at_ms: now_ms,
        }
    }

    pub fn is_known(&self) -> bool {
        self.value.is_some()
    }
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CompactionRecord {
    pub step_index: i32,
    pub timestamp_ms: i64,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub tokens_before: Option<i64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub tokens_after: Option<i64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub summary: Option<String>,
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ContextWindowState {
    pub current_tokens: MetricValue,
    pub max_context_tokens: MetricValue,
    pub is_compacting: bool,
    pub context_token_step_index: i32,
    pub token_groups: BTreeMap<String, i64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub last_compaction: Option<CompactionRecord>,
    pub compaction_records: Vec<CompactionRecord>,
}

#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TurnUsageStats {
    pub turn_id: String,
    pub input_tokens: i64,
    pub output_tokens: i64,
    pub reasoning_tokens: i64,
    pub cache_read_tokens: i64,
    pub cache_write_tokens: i64,
    pub request_count: u32,
    pub duration_ms: i64,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub tokens_per_second: Option<f64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub cost_usd: Option<f64>,
}

#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SessionUsageSnapshot {
    pub conversation_id: String,
    pub total_input_tokens: i64,
    pub total_output_tokens: i64,
    pub total_reasoning_tokens: i64,
    pub total_cache_read_tokens: i64,
    pub total_cache_write_tokens: i64,
    pub total_requests: u32,
    pub total_duration_ms: i64,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub total_cost_usd: Option<f64>,
    pub source: String,
    pub updated_at_ms: i64,
}
