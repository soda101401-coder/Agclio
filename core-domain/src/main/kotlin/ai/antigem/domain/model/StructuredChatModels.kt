package ai.antigem.domain.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Unified execution status for structured blocks, tool calls, and subagent tasks.
 */
@Serializable
enum class ExecutionState {
    QUEUED,
    RUNNING,
    WAITING_APPROVAL,
    WAITING_INPUT,
    SUCCESS,
    FAILED,
    REJECTED,
    TERMINATED,
    CANCELED,
    UNKNOWN;

    val isTerminal: Boolean
        get() = this == SUCCESS || this == FAILED || this == REJECTED || this == TERMINATED || this == CANCELED

    val isActive: Boolean
        get() = this == QUEUED || this == RUNNING || this == WAITING_APPROVAL || this == WAITING_INPUT

    companion object {
        fun fromLegacyStatus(raw: String?): ExecutionState = when (raw?.uppercase()) {
            "QUEUED", "PENDING" -> QUEUED
            "RUNNING", "IN_PROGRESS", "INPROGRESS" -> RUNNING
            "PENDING_APPROVAL", "WAITING" -> WAITING_APPROVAL
            "AWAITING_CHOICE", "WAITING_INPUT" -> WAITING_INPUT
            "SUCCESS", "DONE", "COMPLETED" -> SUCCESS
            "FAILED", "ERROR" -> FAILED
            "REJECTED", "DECLINED" -> REJECTED
            "TERMINATED" -> TERMINATED
            "CANCELED", "CANCELLED", "INTERRUPTED" -> CANCELED
            else -> UNKNOWN
        }
    }
}

/**
 * Semantic category for grouping consecutive operations (read, search, edit, command, MCP, etc.).
 */
@Serializable
enum class ToolSemanticCategory {
    READ_FILE,
    SEARCH,
    EDIT_FILE,
    RUN_COMMAND,
    MCP,
    TEST_BUILD,
    WEB,
    SUBAGENT,
    PLAN,
    INTERACTION,
    IMAGE,
    OTHER
}

fun ToolType.toSemanticCategory(toolName: String = "", command: String = ""): ToolSemanticCategory {
    val lowerName = toolName.lowercase()
    val lowerCmd = command.lowercase()
    if (lowerName in setOf("task", "agent", "subagent", "invoke_subagent", "collab_agent", "delegate")) {
        return ToolSemanticCategory.SUBAGENT
    }
    if (lowerName in setOf("update_plan", "todowrite", "todo_write", "plan")) {
        return ToolSemanticCategory.PLAN
    }
    if (this == ToolType.BASH) {
        val isTestOrBuild = lowerCmd.contains("gradle") || lowerCmd.contains("pytest") ||
            lowerCmd.contains("npm test") || lowerCmd.contains("pnpm test") ||
            lowerCmd.contains("cargo test") || lowerCmd.contains("go test") ||
            lowerCmd.contains("jest") || lowerCmd.contains("vitest") ||
            lowerCmd.contains("cargo build") || lowerCmd.contains("tsc")
        if (isTestOrBuild) return ToolSemanticCategory.TEST_BUILD
        return ToolSemanticCategory.RUN_COMMAND
    }
    return when (this) {
        ToolType.VIEW_FILE, ToolType.LIST_DIR -> ToolSemanticCategory.READ_FILE
        ToolType.GREP_SEARCH, ToolType.FIND -> ToolSemanticCategory.SEARCH
        ToolType.EDIT_FILE -> ToolSemanticCategory.EDIT_FILE
        ToolType.MCP -> ToolSemanticCategory.MCP
        ToolType.SEARCH_WEB, ToolType.READ_URL -> ToolSemanticCategory.WEB
        ToolType.ASK_CHOICE -> ToolSemanticCategory.INTERACTION
        ToolType.GENERATE_IMAGE -> ToolSemanticCategory.IMAGE
        ToolType.SYSTEM_NOTIFICATION, ToolType.MATH, ToolType.UNKNOWN -> ToolSemanticCategory.OTHER
        ToolType.BASH -> ToolSemanticCategory.RUN_COMMAND
    }
}

@Serializable
data class PlanStepItem(
    val text: String,
    val status: String = "pending" // pending, in_progress, completed, failed
) {
    val executionState: ExecutionState get() = ExecutionState.fromLegacyStatus(status)
}

@Serializable
data class FileDiffEntry(
    val path: String,
    val changeType: String = "modify", // add, modify, delete, rename
    val addedLines: Int? = null,
    val removedLines: Int? = null,
    val diffPreview: String = ""
)

/**
 * Unified structured block within an Assistant turn.
 * Drives direct Compose rendering without round-tripping through HTML comment markers in Markdown.
 * Preserves native IDs, ordering, timestamps, execution state, parent-child task links, and provider extras.
 */
@Serializable
sealed interface StructuredBlock {
    val id: String
    val sequence: Int
    val timestampMs: Long
    val status: ExecutionState
    val nativeEventId: String?
    val parentTaskId: String?

    @Serializable
    @SerialName("thinking")
    data class Thinking(
        override val id: String,
        override val sequence: Int = 0,
        override val timestampMs: Long = 0L,
        override val status: ExecutionState = ExecutionState.SUCCESS,
        override val nativeEventId: String? = null,
        override val parentTaskId: String? = null,
        val text: String,
        val durationMs: Long? = null,
        val isStreaming: Boolean = false
    ) : StructuredBlock

    @Serializable
    @SerialName("text")
    data class Text(
        override val id: String,
        override val sequence: Int = 0,
        override val timestampMs: Long = 0L,
        override val status: ExecutionState = ExecutionState.SUCCESS,
        override val nativeEventId: String? = null,
        override val parentTaskId: String? = null,
        val markdown: String,
        /** True when reliably known to be intermediate narration before tool calls; false when final or uncertain. */
        val isIntermediate: Boolean = false,
        val isFinal: Boolean = false,
        val isStreaming: Boolean = false,
        /** Explicitly identified protocol commentary may be folded into execution records. */
        val foldAsProcess: Boolean = false
    ) : StructuredBlock

    @Serializable
    @SerialName("tool")
    data class ToolExecution(
        override val id: String,
        override val sequence: Int = 0,
        override val timestampMs: Long = 0L,
        override val status: ExecutionState = ExecutionState.RUNNING,
        override val nativeEventId: String? = null,
        override val parentTaskId: String? = null,
        val toolCallId: String,
        val toolCall: ToolCall,
        val category: ToolSemanticCategory = toolCall.toolType.toSemanticCategory(toolCall.name, toolCall.command),
        val argumentsSummary: String = toolCall.command,
        val argumentsRaw: String? = null,
        val targetObject: String? = null,
        val providerExtras: Map<String, String> = emptyMap()
    ) : StructuredBlock

    @Serializable
    @SerialName("plan")
    data class PlanProgress(
        override val id: String,
        override val sequence: Int = 0,
        override val timestampMs: Long = 0L,
        override val status: ExecutionState = ExecutionState.RUNNING,
        override val nativeEventId: String? = null,
        override val parentTaskId: String? = null,
        val title: String = "任务计划",
        val steps: List<PlanStepItem> = emptyList(),
        val markdownSummary: String = ""
    ) : StructuredBlock {
        val completedCount: Int get() = steps.count { it.executionState == ExecutionState.SUCCESS }
    }

    @Serializable
    @SerialName("subagent")
    data class SubagentActivity(
        override val id: String,
        override val sequence: Int = 0,
        override val timestampMs: Long = 0L,
        override val status: ExecutionState = ExecutionState.RUNNING,
        override val nativeEventId: String? = null,
        override val parentTaskId: String? = null,
        val childConversationId: String? = null,
        val role: String = "",
        val agentType: String = "",
        val taskPrompt: String = "",
        val resultSummary: String = "",
        val durationMs: Long? = null
    ) : StructuredBlock

    @Serializable
    @SerialName("file_diff")
    data class FileDiff(
        override val id: String,
        override val sequence: Int = 0,
        override val timestampMs: Long = 0L,
        override val status: ExecutionState = ExecutionState.SUCCESS,
        override val nativeEventId: String? = null,
        override val parentTaskId: String? = null,
        val entries: List<FileDiffEntry> = emptyList(),
        val summary: String = ""
    ) : StructuredBlock

    @Serializable
    @SerialName("artifact")
    data class ArtifactDelivery(
        override val id: String,
        override val sequence: Int = 0,
        override val timestampMs: Long = 0L,
        override val status: ExecutionState = ExecutionState.SUCCESS,
        override val nativeEventId: String? = null,
        override val parentTaskId: String? = null,
        val name: String,
        val uri: String = "",
        val summary: String = "",
        val userFacing: Boolean = true
    ) : StructuredBlock

    @Serializable
    @SerialName("interaction")
    data class InteractionRequest(
        override val id: String,
        override val sequence: Int = 0,
        override val timestampMs: Long = 0L,
        override val status: ExecutionState = ExecutionState.WAITING_APPROVAL,
        override val nativeEventId: String? = null,
        override val parentTaskId: String? = null,
        val kind: String = "permission", // permission, question
        val title: String = "",
        val description: String = "",
        val toolCall: ToolCall? = null
    ) : StructuredBlock

    @Serializable
    @SerialName("compaction")
    data class CompactionEvent(
        override val id: String,
        override val sequence: Int = 0,
        override val timestampMs: Long = 0L,
        override val status: ExecutionState = ExecutionState.SUCCESS,
        override val nativeEventId: String? = null,
        override val parentTaskId: String? = null,
        val summary: String = "上下文已压缩",
        val beforeTokens: Int? = null,
        val afterTokens: Int? = null
    ) : StructuredBlock

    @Serializable
    @SerialName("model_switch")
    data class ModelSwitchEvent(
        override val id: String,
        override val sequence: Int = 0,
        override val timestampMs: Long = 0L,
        override val status: ExecutionState = ExecutionState.SUCCESS,
        override val nativeEventId: String? = null,
        override val parentTaskId: String? = null,
        val fromModel: String? = null,
        val toModel: String,
        val reason: String? = null
    ) : StructuredBlock

    @Serializable
    @SerialName("system_notice")
    data class SystemNotice(
        override val id: String,
        override val sequence: Int = 0,
        override val timestampMs: Long = 0L,
        override val status: ExecutionState = ExecutionState.SUCCESS,
        override val nativeEventId: String? = null,
        override val parentTaskId: String? = null,
        val title: String = "",
        val content: String
    ) : StructuredBlock

    @Serializable
    @SerialName("error")
    data class ErrorDetail(
        override val id: String,
        override val sequence: Int = 0,
        override val timestampMs: Long = 0L,
        override val status: ExecutionState = ExecutionState.FAILED,
        override val nativeEventId: String? = null,
        override val parentTaskId: String? = null,
        val title: String = "错误",
        val userMessage: String = "",
        val shortError: String = "",
        val fullError: String = "",
        val errorCode: Int? = null,
        val errorId: String = "",
        val actionHint: String? = null,
        val rawJson: String = ""
    ) : StructuredBlock

    @Serializable
    @SerialName("raw_fallback")
    data class RawEventFallback(
        override val id: String,
        override val sequence: Int = 0,
        override val timestampMs: Long = 0L,
        override val status: ExecutionState = ExecutionState.UNKNOWN,
        override val nativeEventId: String? = null,
        override val parentTaskId: String? = null,
        val provider: String,
        val eventType: String,
        val summary: String = "",
        val rawPayload: String = ""
    ) : StructuredBlock
}
