package com.agclio.domain.model

import kotlinx.serialization.Serializable

/**
 * Unified real-time execution phase shared by ChatScreen, sidebar conversation list,
 * ChatCompletionMonitor, and Android Live Updates.
 */
@Serializable
enum class AgentRunPhase {
    IDLE,
    QUEUED,
    WAITING_MODEL,
    THINKING,
    GENERATING,
    READING,
    SEARCHING,
    EDITING,
    RUNNING_COMMAND,
    CALLING_MCP,
    TESTING_BUILDING,
    DELEGATING,
    WAITING_APPROVAL,
    WAITING_INPUT,
    COMPACTING,
    RETRYING,
    RATE_LIMITED,
    RECONNECTING,
    COMPLETED,
    INTERRUPTED,
    FAILED,
    CANCELED;

    val isActive: Boolean
        get() = when (this) {
            QUEUED, WAITING_MODEL, THINKING, GENERATING,
            READING, SEARCHING, EDITING, RUNNING_COMMAND,
            CALLING_MCP, TESTING_BUILDING, DELEGATING,
            WAITING_APPROVAL, WAITING_INPUT, COMPACTING,
            RETRYING, RATE_LIMITED, RECONNECTING -> true
            IDLE, COMPLETED, INTERRUPTED, FAILED, CANCELED -> false
        }

    val needsAttention: Boolean
        get() = this == WAITING_APPROVAL || this == WAITING_INPUT || this == RATE_LIMITED

    val isTerminal: Boolean
        get() = this == COMPLETED || this == INTERRUPTED || this == FAILED || this == CANCELED

    fun defaultLabel(): String = when (this) {
        IDLE -> "空闲"
        QUEUED -> "排队中"
        WAITING_MODEL -> "思考中"
        THINKING -> "思考中"
        GENERATING -> "生成回复"
        READING -> "读取文件"
        SEARCHING -> "搜索代码"
        EDITING -> "编辑文件"
        RUNNING_COMMAND -> "执行命令"
        CALLING_MCP -> "调用 MCP 工具"
        TESTING_BUILDING -> "运行测试"
        DELEGATING -> "子智能体执行中"
        WAITING_APPROVAL -> "等待权限审批"
        WAITING_INPUT -> "等待你的回复"
        COMPACTING -> "正在压缩上下文"
        RETRYING -> "正在重试"
        RATE_LIMITED -> "触发限流，等待重试"
        RECONNECTING -> "正在重连"
        COMPLETED -> "已完成"
        INTERRUPTED -> "已中断"
        FAILED -> "执行失败"
        CANCELED -> "已取消"
    }

    /** Stable presentation labels; preserve the original phase and snapshot for details. */
    fun compactLabel(): String = when (this) {
        IDLE -> "空闲"
        QUEUED -> "排队中"
        WAITING_MODEL -> "思考中"
        THINKING -> "思考中"
        GENERATING -> "生成中"
        READING -> "读取文件"
        SEARCHING -> "搜索中"
        EDITING -> "编辑文件"
        RUNNING_COMMAND -> "执行命令"
        CALLING_MCP -> "调用MCP"
        TESTING_BUILDING -> "运行测试"
        DELEGATING -> "子任务中"
        WAITING_APPROVAL -> "等待审批"
        WAITING_INPUT -> "等待回复"
        COMPACTING -> "压缩中"
        RETRYING -> "重试中"
        RATE_LIMITED -> "限流等待"
        RECONNECTING -> "重连中"
        COMPLETED -> "已完成"
        INTERRUPTED -> "已中断"
        FAILED -> "执行失败"
        CANCELED -> "已取消"
    }

    companion object {
        fun fromToolCategory(category: ToolSemanticCategory): AgentRunPhase = when (category) {
            ToolSemanticCategory.READ_FILE -> READING
            ToolSemanticCategory.SEARCH, ToolSemanticCategory.WEB -> SEARCHING
            ToolSemanticCategory.EDIT_FILE -> EDITING
            ToolSemanticCategory.RUN_COMMAND -> RUNNING_COMMAND
            ToolSemanticCategory.MCP -> CALLING_MCP
            ToolSemanticCategory.TEST_BUILD -> TESTING_BUILDING
            ToolSemanticCategory.SUBAGENT -> DELEGATING
            ToolSemanticCategory.INTERACTION -> WAITING_INPUT
            ToolSemanticCategory.PLAN, ToolSemanticCategory.IMAGE, ToolSemanticCategory.OTHER -> GENERATING
        }
    }
}

@Serializable
data class OperationSummaryCount(
    val category: ToolSemanticCategory,
    val count: Int
)

/** Identity and outcome of an actual native terminal receipt, not an idle inference. */
@Serializable
data class AgentNativeTerminalReceipt(
    val identity: String,
    val turnId: String,
    val phase: AgentRunPhase,
)

/**
 * Snapshot of an agent conversation's real-time execution state.
 */
@Serializable
data class AgentRunSnapshot(
    val conversationId: String = "",
    val agent: AgentKind = AgentKind.AGY,
    /** Frontend-resolved model or provider display name for Live Updates / status surfaces. */
    val displayName: String = "",
    val phase: AgentRunPhase = AgentRunPhase.IDLE,
    val label: String = "",
    val targetObject: String? = null,
    val startedAtMs: Long? = null,
    val updatedAtMs: Long = 0L,
    val completedSteps: Int = 0,
    val totalSteps: Int? = null,
    val activeSubagentCount: Int = 0,
    val operationCounts: List<OperationSummaryCount> = emptyList(),
    val retryAttempt: Int = 0,
    val maxRetries: Int = 0,
    val notice: String? = null,
    // Native observation dimensions are nullable: missing is not zero/idle.
    val foregroundActive: Boolean? = null,
    val allTasksIdle: Boolean? = null,
    val backgroundTaskCount: Int? = null,
    /** Primary active background task summary (tool_summary or description) for silent observation. */
    val backgroundTaskSummary: String? = null,
    val activeSubagentCountKnown: Boolean? = null,
    val pendingApprovalCount: Int? = null,
    val pendingInputCount: Int? = null,
    val nativeFeedbackAtMs: Long? = null,
    /** Native turn identity, or the identity of the single in-flight native request. */
    val turnId: String? = null,
    /** A terminal result was observed for [turnId], not inferred from idle, disconnect, or transcript history. */
    val terminalConfirmed: Boolean = false,
    /** Scheduled retry epoch ms from ModelRequestStatus.retry_at when retrying/rate-limited. */
    val retryAtEpochMs: Long? = null,
    /** True when the daemon reports CASCADE_RUN_STATUS_CANCELING. */
    val isCanceling: Boolean = false,
    /** Active hook display name from AgentStateUpdate.active_hook or step_hooks. */
    val activeHookName: String? = null,
    /** Current task_boundary mode (PLANNING / EXECUTION / VERIFICATION). */
    val taskMode: String? = null,
    /** Current task_boundary title. */
    val taskName: String? = null,
    /** Current task_boundary status line. */
    val taskStatus: String? = null,
    /** Latest live activity summary from subtrajectory_updates. */
    val liveSubagentActivity: String? = null,
    /** True when AgentStateUpdate.open_elsewhere indicates another client has this conversation open. */
    val openElsewhere: Boolean = false,
    /** Count of modified files reported by live trajectory_file_diffs_update. */
    val liveDiffFileCount: Int? = null,
    /** Compact credit usage summary from AgentStateUpdate.credit_usage_summary. */
    val consumedCreditsSummary: String? = null,
    val nativeTerminalReceipt: AgentNativeTerminalReceipt? = null,
    /** Opaque native request identities for alert deduplication, not approval authority. */
    val attentionRequestIds: List<String> = emptyList(),
) {
    val isActive: Boolean get() = phase.isActive

    /** UI-only interpretation of explicit native waiting labels; never changes phase or dispatch state. */
    val presentationPhase: AgentRunPhase
        get() = if (!isCanceling && (phase == AgentRunPhase.WAITING_APPROVAL || phase == AgentRunPhase.WAITING_INPUT)) {
            when (label) {
                "waitingOnApproval" -> AgentRunPhase.WAITING_APPROVAL
                "waitingOnUserInput" -> AgentRunPhase.WAITING_INPUT
                else -> phase
            }
        } else phase

    val effectiveLabel: String get() = label.ifBlank { phase.defaultLabel() }

    companion object {
        val IDLE = AgentRunSnapshot()
    }
}
