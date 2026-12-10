package ai.antigem.domain.model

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
        WAITING_MODEL -> "等待模型响应"
        THINKING -> "思考中"
        GENERATING -> "生成回复"
        READING -> "读取文件"
        SEARCHING -> "搜索代码"
        EDITING -> "编辑文件"
        RUNNING_COMMAND -> "执行命令"
        CALLING_MCP -> "调用 MCP 工具"
        TESTING_BUILDING -> "测试 / 构建"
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
        WAITING_MODEL -> "等待模型"
        THINKING -> "思考中"
        GENERATING -> "生成中"
        READING -> "读取文件"
        SEARCHING -> "搜索中"
        EDITING -> "编辑文件"
        RUNNING_COMMAND -> "执行命令"
        CALLING_MCP -> "调用MCP"
        TESTING_BUILDING -> "测试构建"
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
    val activeSubagentCountKnown: Boolean? = null,
    val pendingApprovalCount: Int? = null,
    val pendingInputCount: Int? = null,
    val nativeFeedbackAtMs: Long? = null,
) {
    val isActive: Boolean get() = phase.isActive
    val effectiveLabel: String get() = label.ifBlank { phase.defaultLabel() }

    /** Compact semantic operation summary, e.g. "读取 12 个文件 · 修改 3 个文件 · 执行 5 条命令". */
    fun compactOperationsText(): String = operationCounts
        .filter { it.count > 0 }
        .joinToString(" · ") { op ->
            when (op.category) {
                ToolSemanticCategory.READ_FILE -> "读取 ${op.count} 个文件"
                ToolSemanticCategory.SEARCH -> "搜索 ${op.count} 次"
                ToolSemanticCategory.EDIT_FILE -> "修改 ${op.count} 个文件"
                ToolSemanticCategory.RUN_COMMAND -> "执行 ${op.count} 条命令"
                ToolSemanticCategory.TEST_BUILD -> "测试/构建 ${op.count} 次"
                ToolSemanticCategory.MCP -> "调用 MCP ${op.count} 次"
                ToolSemanticCategory.WEB -> "联网检索 ${op.count} 次"
                ToolSemanticCategory.SUBAGENT -> "子任务 ${op.count} 个"
                ToolSemanticCategory.PLAN -> "更新计划 ${op.count} 次"
                ToolSemanticCategory.INTERACTION -> "交互 ${op.count} 次"
                ToolSemanticCategory.IMAGE -> "生成图像 ${op.count} 次"
                ToolSemanticCategory.OTHER -> "工具 ${op.count} 次"
            }
        }

    companion object {
        val IDLE = AgentRunSnapshot()
    }
}
