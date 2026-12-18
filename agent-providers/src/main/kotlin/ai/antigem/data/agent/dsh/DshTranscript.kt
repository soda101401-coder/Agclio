package ai.antigem.data.agent.dsh

import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ContextCompactionRecord
import ai.antigem.domain.model.PlanStepItem
import ai.antigem.domain.model.QueuedMessage
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.domain.model.TokenUsage
import ai.antigem.domain.model.ToolCall
import ai.antigem.protocol.dsh.DshActionCard
import ai.antigem.protocol.dsh.DshAgentTeamState
import ai.antigem.protocol.dsh.DshGoalState
import ai.antigem.protocol.dsh.DshTrajectorySnapshot
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.util.TreeMap

/**
 * Folds official `@deepseek-ai/dsh` `session/follow` frames (`snapshot`, `event`,
 * `assistant-stream`) into Agclio's [ChatMessage] list, [QueuedMessage] inbox,
 * session presets, and [AgentRunPhase].
 */
class DshTranscript(
    internal val conversationId: String,
    internal val sessionCwd: String? = null,
    internal val resolveCachedImagePath: (String) -> String? = { null }
) {
    internal var liveFailures: ai.antigem.data.agent.RuntimeFailureJournal? = null
    internal val steering = DshSteeringClaims()
    internal val fileLinks = DshFileLinkOrigins(sessionCwd)
    internal val durableEvents = TreeMap<Int, JsonObject>()
    internal val boundUserRenderClientIds = HashMap<Int, String>()
    internal var cursorSeq: Int = -1
    internal var draftAttemptId: String? = null
    internal val draftParts = ArrayList<DraftPart>()
    internal val draftToolCallsById = HashMap<String, DraftPart.ToolCallDraft>()
    internal val inbox = linkedMapOf(
        "next-step" to mutableListOf<JsonObject>(),
        "next-turn" to mutableListOf<JsonObject>()
    )
    internal var running = false
    internal var title: String? = null
    internal var permissionPreset: String? = null
    internal var agentPreset: String? = null
    internal var agentPresetLock: DshAgentPresetLock? = null
    internal var planModeActive: Boolean = false
    internal var snapshotTodos: List<PlanStepItem> = emptyList()
    internal val actionCardProposals = LinkedHashMap<String, DshActionCard>()
    internal val actionCardDecisions = HashMap<String, String>()
    internal var goalState: DshGoalState? = null
    internal var agentTeamState: DshAgentTeamState? = null
    internal val attemptStartTimes = HashMap<String, Long>()
    internal val attemptFirstTokenTimes = HashMap<String, Long>()
    internal var turnStartedAtMs: Long? = null
    internal var terminalPhase: AgentRunPhase = AgentRunPhase.IDLE
    internal var contextWindowTokens: Int? = null
    internal var contextPressureTokens: Int? = null
    internal var contextProjectedTokens: Int? = null
    internal var autoCompactionThreshold: Int? = null
    internal var compacting: Boolean = false
    internal var compactionCount: Int = 0
    internal var lastCompactionRecord: ContextCompactionRecord? = null

    internal sealed interface DraftPart {
        class Reasoning(val text: StringBuilder = StringBuilder()) : DraftPart
        class Text(val text: StringBuilder = StringBuilder()) : DraftPart
        class ToolCallDraft(
            val callId: String,
            var name: String,
            val args: StringBuilder = StringBuilder()
        ) : DraftPart
    }

    internal data class OpenTurnSnapshot(
        val anchorSeq: Int,
        val turnId: String,
        val createdAt: Long,
        val sequence: Int,
        val modelId: String?,
        val textParts: List<String>,
        val thoughtParts: List<String>,
        val toolCalls: List<ToolCall>,
        val blocks: List<StructuredBlock>,
        val tokenUsage: TokenUsage?
    )

    internal data class DurableProjectionCache(
        val revision: Long,
        val running: Boolean,
        val prefixMessages: List<ChatMessage>,
        val messagesWithoutDraft: List<ChatMessage>,
        val openTurn: OpenTurnSnapshot?,
        val openTurnAnchorSeq: Int?,
        val lastCompletedTurnAssistantId: String?,
        val unresolvedImageIds: List<String>
    )

    internal var durableProjectionRevision: Long = 0L
    internal var durableProjectionCache: DurableProjectionCache? = null
    internal var durableProjectionBuildCount: Int = 0
    internal var lastCompletedTurnAssistantId: String? = null

    internal fun invalidateDurableProjection() {
        durableProjectionRevision += 1L
        durableProjectionCache = null
    }

    internal fun bindUserRenderClientId(seq: Int, clientId: String) {
        val trimmed = clientId.trim()
        if (trimmed.isEmpty() || boundUserRenderClientIds[seq] == trimmed) return
        boundUserRenderClientIds[seq] = trimmed
        invalidateDurableProjection()
    }

    val isRunning: Boolean get() = running

    /** 宿主申报的上下文窗口（来自 `request/context` 或 contextPressure 投影）。 */
    val contextWindow: Int? get() = contextWindowTokens

    /** 下一次请求的上下文占用；`projectedTokens` 已包含上次采样后的增减。 */
    val contextOccupancyTokens: Int? get() = contextProjectedTokens ?: contextPressureTokens
    val autoCompactionThresholdTokens: Int? get() = autoCompactionThreshold
    val isCompacting: Boolean get() = compacting
    val contextCompactionCount: Int get() = compactionCount
    val lastContextCompaction: ContextCompactionRecord? get() = lastCompactionRecord
    val sessionTitle: String? get() = title
    val currentPermissionPreset: String? get() = permissionPreset

    /** Mirrors a confirmed host permission-preset switch until the follow event lands. */
    fun setLocalPermissionPreset(preset: String) {
        val trimmed = preset.trim()
        if (trimmed.isNotEmpty()) permissionPreset = trimmed
    }

    val currentAgentPreset: String? get() = agentPreset
    val isPlanModeActive: Boolean get() = planModeActive
    val currentGoal: DshGoalState? get() = goalState
    val currentAgentTeam: DshAgentTeamState? get() = agentTeamState

    /** Applies one JSON frame emitted by `session/follow`. */
    fun applyFollowFrame(frame: JsonElement) = applyFollowFrameImpl(frame, null, null)

    internal fun applyLocalFollowFrame(frame: JsonElement, runtimeId: String?, client: DshRpcClient) =
        applyFollowFrameImpl(frame, runtimeId, client)

    fun markInterrupted() = markInterruptedImpl()

    fun currentPhase(): AgentRunPhase = runSnapshot(
        hasPendingApproval = false,
        hasPendingQuestion = false
    ).phase

    fun runSnapshot(
        hasPendingApproval: Boolean,
        hasPendingQuestion: Boolean,
        pendingApprovalCount: Int = if (hasPendingApproval) 1 else 0,
        pendingInputCount: Int = if (hasPendingQuestion) 1 else 0,
        isCompactingOverride: Boolean = false
    ): AgentRunSnapshot = runSnapshotImpl(
        hasPendingApproval = hasPendingApproval,
        hasPendingQuestion = hasPendingQuestion,
        pendingApprovalCount = pendingApprovalCount,
        pendingInputCount = pendingInputCount,
        isCompactingOverride = isCompactingOverride
    )

    /** Projects queued/steering inbox items into Agclio's unified [QueuedMessage] list. */
    fun queuedMessages(): List<QueuedMessage> = queuedMessagesImpl()

    /** Projects durable events + active streaming draft into Agclio [ChatMessage]s. */
    fun toChatMessages(): List<ChatMessage> = toChatMessagesImpl()

    /** Lists historical image attachments that have an `attachmentId` without inline base64 or local cache yet. */
    fun missingImageRefs(): List<DshHistoryImage> = missingImageRefsImpl()

    /** Returns unsettled DSH action cards for the current session. */
    fun activeActionCards(): List<DshActionCard> = activeActionCardsImpl()

    /**
     * Projects durable session events + recorded stream timestamps into an official-style
     * execution trajectory and per-turn / per-tool timing & token ledger.
     */
    fun buildTrajectorySnapshot(): DshTrajectorySnapshot = buildTrajectorySnapshotImpl()

    internal fun TreeMap<Int, JsonObject>.lastKeyOrNull(): Int? = if (isEmpty()) null else lastKey()

    internal fun JsonObject.bool(key: String): Boolean? = (get(key) as? JsonPrimitive)?.booleanOrNull
    internal fun JsonObject.int(key: String): Int? = (get(key) as? JsonPrimitive)?.intOrNull
    internal fun JsonObject.long(key: String): Long? = (get(key) as? JsonPrimitive)?.longOrNull

    companion object {
        internal val ACTION_CARD_OPEN_REGEX = Regex("""^ {0,3}(`{3,}|~{3,})\s*action-card(?:\s.*)?$""", RegexOption.IGNORE_CASE)
        internal val SUBAGENT_TOOL_NAMES = setOf("task", "agent", "subagent", "spawn_subagent", "delegate_task")
    }
}
