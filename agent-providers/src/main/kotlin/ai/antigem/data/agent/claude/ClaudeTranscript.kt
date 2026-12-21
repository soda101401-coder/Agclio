package ai.antigem.data.agent.claude

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ChoiceOption
import ai.antigem.domain.model.ChoiceQuestion
import ai.antigem.domain.model.ChoiceQuestionnaire
import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.SessionUsageSummary
import ai.antigem.domain.model.TokenUsage
import ai.antigem.domain.model.ToolType
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Builds the chat feed of one Claude conversation from stream-json events (live) and transcript entries (history),
 * producing the same [ChatMessage] / [ToolCall] shapes the Antigravity engine produces so the chat UI renders both.
 * Also tracks what the chat controls need: permission mode, model, prompt-cache timing, plan limits.
 *
 * Not thread-safe: the owner serializes access.
 */
class ClaudeTranscript(internal val attachmentContext: android.content.Context? = null) {

    /** Replaying a subagent's transcript, where every entry is a sidechain (they are skipped in a normal chat). */
    internal var acceptSidechain = false

    /** A permission prompt (`can_use_tool`) waiting for the user. */
    data class PendingPermission(
        val requestId: String,
        val toolUseId: String,
        val toolName: String,
        val input: JsonObject,
        val suggestions: JsonArray?,
        val reason: String?,
        val blockedPath: String?
    )

    /** Prompt-cache state for the "cache warm, N min left" indicator. */
    data class CacheInfo(
        val anchorMs: Long,
        val ttlMs: Long,
        val recacheTokens: Long,
        val compacted: Boolean = false
    )

    internal sealed class Turn {
        var version = 0
        var cached: ChatMessage? = null
        var cachedVersion = -1
    }

    internal class UserTurn(
        val uuid: String,
        val text: String,
        val attachments: List<ChatAttachment>,
        val createdAt: Long,
        val stepIndex: Int,
        /** Transcript message right before this prompt; rewinding to it drops this prompt and everything after. */
        val parentUuid: String?
    ) : Turn()

    internal class SummaryTurn(val id: String, var text: String) : Turn()

    internal class AssistantTurn(val id: String) : Turn() {
        val parts = mutableListOf<Part>()
        val partByKey = HashMap<String, Part>()
        val blockCounts = HashMap<String, Int>()
        var isStreaming = false
        var lastMessageUsage: ClaudeUsage? = null
        /** The model that wrote this reply, as the API reported it (`assistant.message.model`). */
        var model: String? = null
        var resultUsage: TokenUsage? = null
        var responseDurationMs: Long? = null
    }

    internal sealed class Part {
        class Thinking(val text: StringBuilder = StringBuilder(), var streaming: Boolean = false) : Part()
        class Text(val text: StringBuilder = StringBuilder()) : Part()
        class Tool(val toolUseId: String) : Part()
        class Error(val title: String, val message: String) : Part()
    }

    internal class ToolState(
        val id: String,
        var name: String,
        var input: JsonObject?,
        val stepIndex: Int,
        val turn: AssistantTurn
    ) {
        var status = "RUNNING"
        var output = ""
        var progress: String? = null
        var taskDescription: String? = null
        var taskType: String? = null
        var taskRunId: String? = null
        var taskStatus: ExecutionState? = null
        var startedAt = System.currentTimeMillis()
        var durationMs: Long? = null
    }

    var conversationId: String = ""
        private set
    var sessionModel: String? = null
        internal set
    var permissionMode: String? = null
        internal set
    var cacheInfo: CacheInfo? = null
        internal set
    /** Live plan-limit windows from `rate_limit_event` (key → utilization 0..1, resetsAt seconds). */
    var rateLimits: Map<String, ClaudeUnifiedWindow> = emptyMap()
        internal set
    /** Cumulative session cost reported by the last `result`. */
    var sessionCostUsd: Double = 0.0
        internal set
    internal var cachedUsageSummary: Pair<String, SessionUsageSummary>? = null
    var compactionCount: Int = 0
        private set
    /** True while the chat runs on a custom provider's model: its errors are the provider's, not a Claude sign-in problem. */
    var isCustomProvider: () -> Boolean = { false }

    /** The last turn failed because the CLI is not signed in. */
    var needsLogin: Boolean = false
        internal set

    internal val turns = mutableListOf<Turn>()
    internal val seenUuids = HashSet<String>()
    internal val tools = LinkedHashMap<String, ToolState>()
    internal val pending = LinkedHashMap<String, PendingPermission>()
    internal val taskToTool = HashMap<String, String>()
    internal var activeTurn: AssistantTurn? = null
    internal var currentStreamMessageId: String? = null
    internal var stepCounter = 0
    internal var pendingCompaction: SummaryTurn? = null
    internal var lastEventUuid: String? = null
    internal var lastResultCost = 0.0
    internal var terminalPhase = AgentRunPhase.IDLE
    internal var nativeResultTurnId: String? = null

    fun reset(convId: String) {
        conversationId = convId
        // a subagent's own transcript: every entry is a sidechain
        acceptSidechain = isSubagentId(convId)
        turns.clear()
        seenUuids.clear()
        tools.clear()
        pending.clear()
        taskToTool.clear()
        activeTurn = null
        currentStreamMessageId = null
        stepCounter = 0
        pendingCompaction = null
        lastEventUuid = null
        lastResultCost = 0.0
        terminalPhase = AgentRunPhase.IDLE
        nativeResultTurnId = null
        sessionModel = null
        permissionMode = null
        cacheInfo = null
        rateLimits = emptyMap()
        sessionCostUsd = 0.0
        cachedUsageSummary = null
        compactionCount = 0
        needsLogin = false
    }

    val isTurnActive: Boolean get() = activeTurn?.isStreaming == true

    fun runSnapshot(compacting: Boolean): AgentRunSnapshot {
        val turn = activeTurn
        val tool = turn?.let { owner ->
            tools.reversed().values.firstOrNull { it.turn === owner && it.status == "RUNNING" }
        }
        val phase = when {
            pending.values.any { it.toolName != "AskUserQuestion" } -> AgentRunPhase.WAITING_APPROVAL
            hasPending() -> AgentRunPhase.WAITING_INPUT
            compacting -> AgentRunPhase.COMPACTING
            !isTurnActive -> terminalPhase
            tool != null -> when {
                tool.name.startsWith("mcp__") -> AgentRunPhase.CALLING_MCP
                else -> when (tool.name) {
                    "Read" -> AgentRunPhase.READING
                    "Grep", "Glob", "WebSearch", "WebFetch" -> AgentRunPhase.SEARCHING
                    "Write", "Edit", "MultiEdit" -> AgentRunPhase.EDITING
                    "Bash", "BashOutput", "TaskOutput", "Monitor", "ScheduleWakeup", "Sleep" -> AgentRunPhase.RUNNING_COMMAND
                    "Task", "Agent" -> AgentRunPhase.DELEGATING
                    else -> AgentRunPhase.GENERATING
                }
            }
            (turn?.parts?.lastOrNull() as? Part.Thinking)?.streaming == true -> AgentRunPhase.THINKING
            turn?.parts.isNullOrEmpty() -> AgentRunPhase.WAITING_MODEL
            else -> AgentRunPhase.GENERATING
        }
        val observeLabel = if (tool?.name in setOf("BashOutput", "TaskOutput", "Monitor", "ScheduleWakeup", "Sleep")) {
            "后台观察中"
        } else ""
        return AgentRunSnapshot(
            conversationId = conversationId,
            agent = AgentKind.CLAUDE,
            phase = phase,
            label = observeLabel,
            targetObject = tool?.name.takeIf { phase.isActive && !phase.needsAttention },
            turnId = turn?.id ?: nativeResultTurnId,
            terminalConfirmed = phase.isTerminal && turn == null && nativeResultTurnId != null,

        )
    }

    fun pendingFor(toolUseId: String): PendingPermission? = pending[toolUseId]

    fun pendingList(): List<PendingPermission> = pending.values.toList()

    fun hasPending(): Boolean = pending.isNotEmpty()

    /** The prompt text of the user message with [userUuid]. */
    fun userText(userUuid: String): String? =
        turns.filterIsInstance<UserTurn>().firstOrNull { it.uuid == userUuid }?.text

    fun userAttachments(userUuid: String): List<ChatAttachment> =
        turns.filterIsInstance<UserTurn>().firstOrNull { it.uuid == userUuid }?.attachments.orEmpty()

    /** The last user prompt before the assistant message [assistantMessageId]. */
    fun userBefore(assistantMessageId: String): String? {
        val idx = turns.indexOfFirst { it is AssistantTurn && it.id == assistantMessageId }
        if (idx < 0) return null
        return (turns.subList(0, idx).lastOrNull { it is UserTurn } as? UserTurn)?.uuid
    }

    // ------------------------------------------------------------------ local actions

    /** Shows the user's message immediately; the CLI's replay with the same uuid is ignored later. */
    fun addLocalUserMessage(uuid: String, text: String, attachments: List<ChatAttachment>) {
        addUserTurn(uuid, text, attachments, System.currentTimeMillis(), lastEventUuid)
        beginAssistantTurn()
        needsLogin = false
    }

    fun markPermissionAnswered(toolUseId: String, newStatus: String, output: String? = null) {
        pending.remove(toolUseId)
        tools[toolUseId]?.let { tool ->
            tool.status = newStatus
            if (output != null) tool.output = output
            touch(tool.turn)
        }
    }

    fun addError(title: String, message: String) {
        val turn = activeTurn ?: beginAssistantTurn()
        terminalPhase = AgentRunPhase.FAILED
        turn.parts.add(Part.Error(title, message))
        turn.isStreaming = false
        touch(turn)
    }

    /** The turn is over without a `result` (process exited, interrupted while disconnected…). */
    fun endTurn() {
        if (isTurnActive) terminalPhase = AgentRunPhase.INTERRUPTED
        activeTurn?.let {
            it.isStreaming = false
            touch(it)
        }
        pending.clear()
    }

    // ------------------------------------------------------------------ incoming events

    /** Applies one stream-json line (live). Returns the event type for the caller's bookkeeping. */
    fun applyLive(data: JsonObject): String = applyLiveImpl(data)

    /** Applies one transcript entry from `/history`. */
    fun applyHistory(entry: JsonObject) = applyHistoryImpl(entry)

    /** History is complete: nothing is streaming. */
    fun finishHistory() = finishHistoryImpl()

    // ------------------------------------------------------------------ turn helpers

    internal fun beginAssistantTurn(): AssistantTurn {
        terminalPhase = AgentRunPhase.IDLE
        nativeResultTurnId = null
        val lastUser = turns.lastOrNull { it is UserTurn } as? UserTurn
        val base = "claude_asst_${lastUser?.uuid ?: "start"}"
        var id = base
        var n = 1
        while (turns.any { it is AssistantTurn && it.id == id }) id = "${base}_${n++}"
        val turn = AssistantTurn(id).also { it.isStreaming = true }
        turns.add(turn)
        activeTurn = turn
        return turn
    }

    internal fun addUserTurn(uuid: String, text: String, attachments: List<ChatAttachment>, createdAt: Long, parentUuid: String?) {
        seenUuids.add(uuid)
        turns.add(UserTurn(uuid, text, attachments, createdAt, stepCounter++, parentUuid))
    }

    internal fun touch(turn: Turn) {
        turn.version++
    }

    // ------------------------------------------------------------------ output

    fun buildSessionUsageSummary(conversationId: String): SessionUsageSummary =
        buildSessionUsageSummaryImpl(conversationId)

    fun toChatMessages(): List<ChatMessage> = toChatMessagesImpl()

    companion object {
        /** A Claude Code subagent's transcript id ("agent-<agentId>", listed by the bridge): read-only. */
        fun isSubagentId(id: String?): Boolean = id?.startsWith("agent-") == true

        fun toolTypeFor(name: String): ToolType = when {
            name == "Bash" || name == "BashOutput" || name == "KillShell" -> ToolType.BASH
            name == "Read" -> ToolType.VIEW_FILE
            name == "Write" || name == "Edit" || name == "MultiEdit" || name == "NotebookEdit" -> ToolType.EDIT_FILE
            name == "Glob" -> ToolType.FIND
            name == "Grep" -> ToolType.GREP_SEARCH
            name == "LS" -> ToolType.LIST_DIR
            name == "WebSearch" -> ToolType.SEARCH_WEB
            name == "WebFetch" -> ToolType.READ_URL
            name == "AskUserQuestion" -> ToolType.ASK_CHOICE
            name.startsWith("mcp__") -> ToolType.MCP
            else -> ToolType.UNKNOWN
        }

        fun describeTool(name: String, input: JsonObject): String {
            fun str(key: String) = (input[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
            fun file(key: String) = str(key).substringAfterLast('/').ifBlank { str(key) }
            return when (name) {
                "Bash" -> str("command")
                "Read" -> file("file_path")
                "Write", "Edit", "MultiEdit" -> file("file_path")
                "NotebookEdit" -> file("notebook_path")
                "Glob" -> str("pattern")
                "Grep" -> str("pattern") + str("path").takeIf { it.isNotBlank() }?.let { " in $it" }.orEmpty()
                "WebSearch" -> str("query")
                "WebFetch" -> str("url")
                "Agent", "Task" -> str("description").ifBlank { "Subagent" }
                "TodoWrite" -> {
                    val todos = (input["todos"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
                    val done = todos.count { (it["status"] as? JsonPrimitive)?.contentOrNull == "completed" }
                    "Todo list ($done/${todos.size} done)"
                }
                "ExitPlanMode" -> "Plan ready for review"
                "AskUserQuestion" -> (input["questions"] as? JsonArray)?.firstOrNull()?.jsonObject
                    ?.get("question")?.jsonPrimitive?.contentOrNull ?: "Question"
                else -> if (name.startsWith("mcp__")) name.removePrefix("mcp__").replace("__", " · ") else name
            }.ifBlank { name }
        }

        fun todoChecklist(input: JsonObject): String = ai.antigem.data.agent.renderTodoChecklist(input)

        fun questionnaireFrom(input: JsonObject): ChoiceQuestionnaire {
            val questions = (input["questions"] as? JsonArray).orEmpty().mapIndexedNotNull { i, el ->
                val q = el as? JsonObject ?: return@mapIndexedNotNull null
                ChoiceQuestion(
                    id = (i + 1).toString(),
                    prompt = q["question"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    description = q["header"]?.jsonPrimitive?.contentOrNull,
                    isMultiSelect = q["multiSelect"]?.jsonPrimitive?.contentOrNull == "true",
                    allowEmpty = true,
                    allowOptionNotes = true,
                    options = (q["options"] as? JsonArray).orEmpty().mapIndexedNotNull { j, o ->
                        val opt = o as? JsonObject ?: return@mapIndexedNotNull null
                        ChoiceOption(
                            id = (j + 1).toString(),
                            label = opt["label"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                            description = opt["description"]?.jsonPrimitive?.contentOrNull
                        )
                    }
                )
            }
            val header = (input["questions"] as? JsonArray)?.firstOrNull()?.jsonObject?.get("header")?.jsonPrimitive?.contentOrNull
            return ChoiceQuestionnaire(title = header ?: "Claude has a question", questions = questions)
        }

        fun contentText(content: JsonElement?): String = when (content) {
            null -> ""
            is JsonPrimitive -> content.contentOrNull.orEmpty()
            is JsonArray -> content.mapNotNull { el ->
                val o = el as? JsonObject ?: return@mapNotNull null
                when (o["type"]?.jsonPrimitive?.contentOrNull) {
                    "text" -> o["text"]?.jsonPrimitive?.contentOrNull
                    "image" -> "[image]"
                    else -> null
                }
            }.joinToString("\n")
            else -> content.toString()
        }
    }
}
