package ai.antigem.domain.chat

import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.ArtifactSnapshot
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ChatTurn
import ai.antigem.domain.model.ContextCompactionRecord
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.SessionUsageSummary
import ai.antigem.domain.model.TurnUsageStats
import exa.language_server_pb.AgentMessage
import exa.language_server_pb.AgentStateUpdate
import exa.language_server_pb.BackgroundTask
import exa.language_server_pb.CascadeRunStatus
import exa.language_server_pb.CortexErrorDetails
import exa.language_server_pb.HookStatus
import exa.language_server_pb.MessageDeliveryStrategy
import exa.language_server_pb.Step
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Deterministic State Engine for AGY Hub Conversations.
 *
 * Consumes type-safe Square Wire Protobuf models (AgentStateUpdate, Step, etc.)
 * with a two-tier turn cache:
 * 1. Completed historical turns (immutable, zero re-parsing on live updates).
 * 2. Active turn steps (sparse stepIndex map, O(1) cumulative replacement).
 */
class TrajectoryEngine(internal val attachmentContext: android.content.Context? = null) {

    companion object {
        const val CLIENT_MSG_TAG_PREFIX = "client_msg:"
        internal val CHECKLIST_LINE_REGEX = Regex("^\\s*(?:[-*+]|\\d+\\.)\\s*\\[([ xX/~-])\\]\\s+(.+)$")
        internal val HTML_COMMENT_REGEX = Regex("<!--.*?-->")
        internal val TASK_ID_REGEX = Regex("<!--\\s*id:\\s*([^\\s]+)\\s*-->")
    }

    /** Model enum name → display name for the usage pill under a reply (set by the AGY backend from its model list). */
    var modelDisplayName: (String) -> String = { it }

    internal val _turns = MutableStateFlow<List<ChatTurn>>(emptyList())
    val turns: StateFlow<List<ChatTurn>> = _turns.asStateFlow()

    internal val _artifacts = MutableStateFlow<List<ArtifactSnapshot>>(emptyList())
    val artifacts: StateFlow<List<ArtifactSnapshot>> = _artifacts.asStateFlow()

    internal val _runState = MutableStateFlow(AgentRunSnapshot.IDLE)
    val runState: StateFlow<AgentRunSnapshot> = _runState.asStateFlow()

    internal val _contextState = MutableStateFlow(ContextWindowState.EMPTY)
    val contextState: StateFlow<ContextWindowState> = _contextState.asStateFlow()

    internal val _sessionUsage = MutableStateFlow(SessionUsageSummary.EMPTY)
    val sessionUsage: StateFlow<SessionUsageSummary> = _sessionUsage.asStateFlow()

    internal data class UsageInputs(
        val conversationId: String,
        val turns: List<TurnUsageStats>,
        val sessionCost: Double?,
        val compactions: List<ContextCompactionRecord>,
        val modelNames: Map<String, String>,
    )
    internal var lastUsageInputs: UsageInputs? = null

    // Context compaction & run lifecycle tracking
    internal var lastEstimatedAfterCompaction: Boolean = false
    internal var contextTokenStepIndex: Int = -1
    internal val seenCompactedStepIndices = mutableSetOf<Int>()
    internal val compactionRecords = mutableListOf<ContextCompactionRecord>()
    internal var activeTurnStartedAtMs: Long? = null
    internal var hadActiveRunInSession: Boolean = false

    // Daemon cost_summary & background_tasks_update state
    internal var latestSessionCostUsd: Double? = null
    internal val turnCostByKey = LinkedHashMap<String, Double>()
    internal var backgroundTasks: List<BackgroundTask> = emptyList()

    // Live AgentStateUpdate metadata & subtrajectory tracking
    internal val stepHooks = LinkedHashMap<Int, HookStatus>()
    var openElsewhere: Boolean = false
        internal set
    var liveDiffFileCount: Int? = null
        internal set
    var consumedCreditsSummary: String? = null
        internal set
    internal val subtrajectorySteps = LinkedHashMap<String, MutableMap<Int, Step>>()
    internal val subtrajectoryStatuses = LinkedHashMap<String, CascadeRunStatus>()
    internal var latestTaskBoundary: Triple<String?, String?, String?> = Triple(null, null, null)

    // Tier 1: Immutable cache of finished turns (Turns 0 to N-1)
    internal val completedTurns = mutableListOf<ChatTurn>()

    internal data class MessageProjection(
        val turn: ChatTurn,
        val displayModel: String?,
        val message: ChatMessage,
    )
    internal val messageProjections = HashMap<String, MessageProjection>()

    // Tier 2: Sparse step map for the active turn currently receiving live chunks
    internal val activeStepsMap = LinkedHashMap<Int, Step>()

    val userRespondedStepIndices = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()

    var trajectoryId: String = ""
        internal set
    var conversationId: String = ""
        internal set
    var isRunning: Boolean = false
        internal set
    var isCanceling: Boolean = false
        internal set
    var isWaitingInteraction: Boolean = false
        internal set

    internal var activeTurnStartStep: Int = 0
    internal var pendingUserTurn: ChatTurn.User? = null

    /** Last frame's `fully_idle`: nothing (model, subagents, background work) is running in the conversation. */
    var fullyIdle: Boolean = true
        internal set
    /** The trajectory's step count as the daemon last reported it. */
    var totalStepsLength: Int = 0
        internal set

    // the daemon's message queue (`pending_agent_messages`), merged from indexed deltas like the hub web UI does
    internal var pendingAgentMessages: List<AgentMessage> = emptyList()
    @Volatile internal var queuedEntries: List<QueuedEntry> = emptyList()
    // `client_msg:<id>` tags seen on user-input steps: a sent message has reached the trajectory
    internal val seenClientTags = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** One message waiting in the daemon's queue. */
    data class QueuedEntry(
        val id: String,
        val text: String,
        val media: List<exa.language_server_pb.Media>,
        val deliveryStrategy: MessageDeliveryStrategy,
        val tags: List<String>
    )

    /** The visible messages in the daemon's queue, oldest first. */
    fun queuedMessages(): List<QueuedEntry> = queuedEntries

    /** A message sent with this `client_msg:` tag reached the trajectory (as a user-input step). */
    fun hasSeenClientTag(tag: String): Boolean = seenClientTags.contains(tag)

    /**
     * Resets state when switching conversations.
     */
    fun reset(newConversationId: String = "", force: Boolean = false) =
        resetImpl(newConversationId, force)

    /**
     * Optimistically registers user prompt so UI feed never flickers or drops the user message
     * during the few milliseconds between sending and wire frame receipt.
     */
    fun submitUserPrompt(text: String, attachments: List<ChatAttachment> = emptyList(), convId: String = "", renderClientId: String? = null) =
        submitUserPromptImpl(text, attachments, convId, renderClientId)

    fun cancelRunning() = cancelRunningImpl()

    fun unmarkStepResponded(stepIndex: Int) {
        userRespondedStepIndices.remove(stepIndex)
    }

    /**
     * Ingests typed protobuf updates directly from Square Wire StreamAgentStateUpdates.
     */
    fun ingestAgentStateUpdate(update: AgentStateUpdate): List<ChatTurn> =
        ingestAgentStateUpdateImpl(update)

    /**
     * Directly parses an array of Steps (e.g. for offline export or trajectory inspections)
     * and returns the resulting list of ChatMessages.
     */
    fun ingestStepsDirect(steps: List<Step>, convId: String = ""): List<ChatMessage> =
        ingestStepsDirectImpl(steps, convId)

    /**
     * Returns the full conversational feed: Completed Turns (cached) + Active Turn (lightweight).
     */
    fun getTurns(): List<ChatTurn> = getTurnsImpl()

    /**
     * Converts current turns to [ChatMessage]s for UI consumption.
     */
    fun toChatMessages(convId: String = conversationId): List<ChatMessage> =
        toChatMessages(convId, getTurns())

    fun toChatMessages(convId: String, currentTurns: List<ChatTurn>): List<ChatMessage> =
        toChatMessagesImpl(convId, currentTurns)
}

/**
 * The error, if it says anything. Cloud chats (Antigravity Remote Agents) send an empty `last_step_error` (and may send
 * empty step errors) with every frame; taken as an error, every reply showed "Agent Execution Error" while it ran.
 */
internal fun CortexErrorDetails?.realError(): CortexErrorDetails? = this?.takeIf {
    it.user_error_message.isNotBlank() || it.short_error.isNotBlank() || it.full_error.isNotBlank() ||
        it.model_error_message.isNotBlank() || it.details.isNotBlank() || it.error_code != 0 || it.structured_error_parts.isNotEmpty()
}
