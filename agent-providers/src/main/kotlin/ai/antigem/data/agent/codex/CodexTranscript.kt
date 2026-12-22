package ai.antigem.data.agent.codex

import ai.antigem.data.agent.opencode.a
import ai.antigem.data.agent.opencode.o
import ai.antigem.data.agent.opencode.obj
import ai.antigem.data.agent.opencode.str
import ai.antigem.domain.chat.ChatErrorPresentation
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ContextCompactionRecord
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.SessionUsageSummary
import ai.antigem.domain.model.SupplementDelivery
import ai.antigem.domain.model.TokenUsage
import ai.antigem.domain.model.TurnUsageStats
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * One Codex chat (thread) as the app shows it. Codex describes a chat as turns, each a list of items (the user's
 * message, the agent's messages and reasoning, commands, file changes, tool calls…). History (`thread/turns/list`)
 * and live events (`item/started`, deltas, `item/completed`, `turn/completed`…) fill the same model here, which is
 * rendered into [ChatMessage]s: every user message is one message, and the items between two user messages become
 * one assistant message (like a Claude turn).
 *
 * Not thread safe: the backend only touches it on its single worker.
 */
class CodexTranscript(var threadId: String = "", internal val attachmentContext: android.content.Context? = null) {

    class Item(val id: String, var type: String, var json: JsonObject) {
        /** agentMessage / plan text (deltas while it streams). */
        val text = StringBuilder()
        /** reasoning summary parts. */
        val summary = mutableListOf<StringBuilder>()
        /** raw reasoning text (only some models send it). */
        val reasoning = StringBuilder()
        /** command output while it runs. */
        val output = StringBuilder()
        /** latest live progress message (e.g. MCP tool call progress). */
        var progressMessage: String? = null
        var streaming = false
        var startedAt: Long? = null
        var completedAt: Long? = null
        internal var contextBeforeCompaction: Int? = null
        internal var contextAfterCompaction: Int? = null
    }

    data class ModelReroute(
        val fromModel: String?,
        val toModel: String,
        val reason: String?,
        val timestampMs: Long = System.currentTimeMillis()
    )

    data class SafetyBufferingState(
        val showBufferingUi: Boolean,
        val fasterModel: String? = null,
        val reasons: List<String> = emptyList()
    )

    class Turn(val id: String) {
        internal var projectionVersion = 0L
        val items = LinkedHashMap<String, Item>()
        private var compactionCountVersion = -1L
        private var cachedCompactionCount = 0

        internal fun contextCompactionItemCount(): Int {
            // Live item mutations already bump the turn's projection version.
            if (compactionCountVersion != projectionVersion) {
                cachedCompactionCount = items.values.count { it.type == "contextCompaction" }
                compactionCountVersion = projectionVersion
            }
            return cachedCompactionCount
        }

        /** The turn this one belongs to (a review runs as an inner turn of the review/start turn). */
        var rootTurnId: String? = null
        /** The model that ran this turn (live: the chat's model when it started; history: Codex's record). */
        var model: String? = null
        var status = "inProgress"
        var error: JsonObject? = null
        var startedAt: Long? = null
        var completedAt: Long? = null
        var durationMs: Long? = null
        /** Codex's todo list for this turn (`turn/plan/updated`). */
        var plan: List<Pair<String, String>>? = null
        var planExplanation: String? = null
        /** Model reroute events (`model/rerouted`) recorded during this turn. */
        val reroutes = mutableListOf<ModelReroute>()
        /** Latest aggregated unified diff for this turn (`turn/diff/updated`). */
        var unifiedDiff: String? = null
        /** Token use of this turn (live turns only: history has none). */
        var usage: TokenUsage? = null
        /** Detailed per-turn usage stats (live and finished turns). */
        var turnUsage: TurnUsageStats? = null
        /** Number of model requests observed in this turn. */
        var requestCount: Int = 0
        /** Thread total before this turn's first model request. */
        var usageBase: JsonObject? = null
    }

    /** A prompt sent from the app that Codex has not shown as a user message yet. */
    internal data class LocalPrompt(
        val clientId: String, val text: String, val attachmentNames: List<String>, val created: Long,
        /** Images sent with it, shown as previews until Codex confirms the message. */
        val images: List<ai.antigem.domain.model.ChatAttachment> = emptyList(),
        val supplementDelivery: SupplementDelivery? = null
    )

    /** A question Codex asked (`item/tool/requestUserInput`), answered in the chat's question card. */
    class Question(val key: String, val turnId: String?, val questions: List<JsonObject>, val isBlocking: Boolean = true)

    internal data class AssistantProjectionKey(
        val conversationId: String,
        val turnId: String,
        val firstItemId: String?,
        val turnEnd: Boolean,
        val version: Long,
        val model: String?,
    )
    internal val completedProjections = HashMap<AssistantProjectionKey, ChatMessage>()
    internal val turns = LinkedHashMap<String, Turn>()
    internal val localPrompts = LinkedHashMap<String, LocalPrompt>()
    internal val errorCards = mutableListOf<Pair<Long, Pair<String, String>>>()
    /** A prompt was sent and its turn has not started yet. */
    internal var awaitingStart = false
    /** Native starts/terminal events and locally observed lifecycle changes supersede a suspended history read. */
    internal var historyLifecycleRevision = 0L

    /** The model of the chat (Codex does not say per reply). */
    var model: String? = null
        set(value) {
            if (field != value) cachedUsageSummary = null
            field = value
        }

    internal var lastContextTokens: Int? = null
    internal var lastContextUpdatedAtMs: Long = 0L
    internal var modelContextWindow: Int? = null
    internal var isCompacting: Boolean = false
    internal val compactionRecords = mutableListOf<ContextCompactionRecord>()
    internal var sessionTotalUsage: JsonObject? = null
    internal var sessionTotalUpdatedAtMs: Long = 0L
    internal var safetyBuffering: SafetyBufferingState? = null
    internal val activeHooks = LinkedHashMap<String, String>()
    internal val activeAutoApprovalReviews = LinkedHashMap<String, String>()
    internal var authRecoveryMessage: String? = null
    // Token totals change on native usage/history events, not text deltas.
    internal var cachedUsageSummary: SessionUsageSummary? = null

    val isTurnActive: Boolean get() = awaitingStart || findActiveTurn() != null

    /** The running turn's id, if any (steer, interrupt). */
    val activeTurnId: String? get() = findActiveTurn()?.id

    internal fun findActiveTurn(): Turn? = turns.reversed().values.firstOrNull { it.status == "inProgress" }

    val isEmpty get() = turns.isEmpty() && localPrompts.isEmpty()
    val hasPendingSupplements get() = localPrompts.values.any { it.supplementDelivery != null }

    fun reset(id: String) {
        cachedUsageSummary = null
        threadId = id
        completedProjections.clear()
        turns.clear()
        localPrompts.clear()
        errorCards.clear()
        awaitingStart = false
        model = null
        lastContextTokens = null
        lastContextUpdatedAtMs = 0L
        modelContextWindow = null
        isCompacting = false
        compactionRecords.clear()
        sessionTotalUsage = null
        sessionTotalUpdatedAtMs = 0L
        clearTransientTurnStates()
    }

    internal fun clearTransientTurnStates() {
        safetyBuffering = null
        activeHooks.clear()
        activeAutoApprovalReviews.clear()
        authRecoveryMessage = null
    }

    // ------------------------------------------------------------------ history

    /** Replaces everything with stored turns (oldest first). [active]: the thread has a turn running. */
    fun loadHistory(stored: List<JsonObject>, active: Boolean) = loadHistoryImpl(stored, active)

    /** Reconcile only the completed turn, keeping all earlier live/history state. */
    fun mergeCompletedTurn(stored: JsonObject): Boolean = mergeCompletedTurnImpl(stored)

    // ------------------------------------------------------------------ live events

    /** The prompt was sent from the app: shown at once (its user message replaces it, matched by [clientId]). */
    fun addLocalPrompt(
        clientId: String, text: String, attachmentNames: List<String>, startsTurn: Boolean,
        images: List<ai.antigem.domain.model.ChatAttachment> = emptyList()
    ) {
        localPrompts[clientId] = LocalPrompt(
            clientId, text, attachmentNames, System.currentTimeMillis(), images,
            if (startsTurn) null else SupplementDelivery.SENDING
        )
        if (startsTurn) {
            awaitingStart = true
            historyLifecycleRevision++
        }
    }

    fun hasLocalSupplement(clientId: String) = localPrompts[clientId]?.supplementDelivery != null

    fun updateLocalSupplement(clientId: String, delivery: SupplementDelivery, text: String? = null,
        attachmentNames: List<String>? = null, images: List<ai.antigem.domain.model.ChatAttachment>? = null) {
        val current = localPrompts[clientId]?.takeIf { it.supplementDelivery != null } ?: return
        localPrompts[clientId] = current.copy(
            supplementDelivery = delivery, text = text ?: current.text,
            attachmentNames = attachmentNames ?: current.attachmentNames,
            images = images ?: current.images
        )
    }

    fun removeLocalSupplement(clientId: String) {
        if (hasLocalSupplement(clientId)) localPrompts.remove(clientId)
    }

    /** A stop/rewind settles local-only supplements that never received a native user message. */
    fun dropPendingSupplements(): Boolean =
        localPrompts.entries.removeAll { it.value.supplementDelivery != null }

    fun reconcileRequeuedSupplements(queuedClientIds: Set<String>): Boolean =
        localPrompts.entries.removeAll { (key, value) ->
            key in queuedClientIds && value.supplementDelivery == SupplementDelivery.REQUEUED
        }

    fun removeLocalPrompt(clientId: String) {
        localPrompts.remove(clientId)
        if (awaitingStart) historyLifecycleRevision++
        awaitingStart = false
    }

    /** A failure the app found itself (could not send…): an error card at the end. */
    fun addError(title: String, message: String) {
        errorCards.add(System.currentTimeMillis() to (title to message))
        if (awaitingStart) historyLifecycleRevision++
        awaitingStart = false
    }

    /** Applies one notification of this thread; true when something visible changed. */
    fun apply(method: String, p: JsonObject): Boolean = applyImpl(method, p).also { changed ->
        if (changed && (method == "turn/started" || method == "turn/completed" ||
                method == "thread/compacted" || method == "error")) historyLifecycleRevision++
    }

    /** Codex's record of each turn (model, token use, duration), which history leaves out. */
    fun applyMeta(meta: Map<String, CodexTurnMeta>) = applyMetaImpl(meta)

    /** Codex says the thread is idle: nothing can still be running (a lost turn/completed would otherwise spin forever). */
    fun settleAll() {
        historyLifecycleRevision++
        settleAllImpl()
    }

    /** The turn holding item [itemId] (a chat message id: a user message, or the first item of a reply). */
    fun turnOfItem(itemId: String): Turn? {
        val raw = itemId.removePrefix("turn_")
        turns[raw]?.let { return it }
        return turns.values.firstOrNull { t -> t.items.containsKey(itemId) }
    }

    /** The text of the first user message of [turn] (what was asked). */
    fun promptOf(turn: Turn): String? = turn.items.values.firstOrNull { it.type == "userMessage" }?.let { item ->
        item.json.a("content").orEmpty().mapNotNull { it.obj() }.filter { it.str("type") == "text" }.joinToString("\n") { it.str("text").orEmpty() }
    }

    /** Replay the original native UserInput parts, not the text-only UI projection. */
    fun replayPrompt(turn: Turn): Pair<kotlinx.serialization.json.JsonArray, ChatMessage>? {
        // A native revert removes the whole turn. There is no exact replay of the
        // timing of later turn/steer inputs, so never return only the first prompt.
        val item = turn.items.values.singleOrNull { it.type == "userMessage" } ?: return null
        val input = item.json.a("content")?.takeIf { it.isNotEmpty() } ?: return null
        return input to userMessage(threadId, item, turn)
    }

    /** What was asked in each turn, oldest first (as sent: hidden blocks included). */
    fun prompts(): List<String> = turns.values.mapNotNull { promptOf(it) }

    /** The last plan Codex proposed (plan mode), if the newest finished turn has one. */
    val lastPlan: String?
        get() = turns.values.lastOrNull { it.status != "inProgress" }?.items?.values?.lastOrNull { it.type == "plan" }?.text?.toString()?.takeIf { it.isNotBlank() }

    // ------------------------------------------------------------------ output

    /**
     * The chat as messages. [awaiting]: item ids waiting for an approval; [question]: a question Codex is waiting on
     * (shown as a choice card at the end of its turn).
     */
    fun toChatMessages(conversationId: String, awaiting: Set<String>, question: Question?): List<ChatMessage> =
        toChatMessagesImpl(conversationId, awaiting, question)

    // ------------------------------------------------------------------ unified snapshots

    fun buildRunSnapshot(
        conversationId: String,
        awaiting: Set<String> = emptySet(),
        question: Question? = null,
        notice: String? = null
    ): AgentRunSnapshot = buildRunSnapshotImpl(conversationId, awaiting, question, notice)

    fun buildContextWindowState(): ContextWindowState = buildContextWindowStateImpl()

    fun buildSessionUsageSummary(conversationId: String): SessionUsageSummary = buildSessionUsageSummaryImpl(conversationId)

    companion object {
        internal const val MAX_OUTPUT = 200_000
        internal const val PLAN_TYPE = "__plan"
        internal val NON_ACTION_TYPES = setOf(
            "userMessage", "contextCompaction", "hookPrompt", "functionCallOutput", "sleep",
            "agentMessage", "plan", "reasoning", "enteredReviewMode", "exitedReviewMode"
        )
        internal val USAGE_KEYS = listOf("totalTokens", "inputTokens", "cachedInputTokens", "cacheWriteInputTokens", "outputTokens", "reasoningOutputTokens")
        /** Ids as the chat renderer's markers accept them. */
        fun safeId(raw: String): String = ai.antigem.data.agent.safeTranscriptId(raw)

        fun questionToolId(key: String) = "codexq_" + safeId(key)

        internal fun planKey(turnId: String) = "plan_$turnId"

        /** `/bin/bash -lc "cmd"` → `cmd`. */
        fun unwrapShell(command: String): String {
            val m = Regex("^\\S*(?:ba|z)?sh\\s+-l?c\\s+(['\"])(.*)\\1\\s*$", RegexOption.DOT_MATCHES_ALL).find(command.trim())
            return m?.groupValues?.get(2) ?: command
        }

        /** One file change as the edit card shows it: added lines "+", removed "-", hunks "@@ … @@". */
        fun diffOf(change: JsonObject): String {
            val diff = change.str("diff").orEmpty()
            return when (change.o("kind").str("type")) {
                "add" -> diff.trimEnd('\n').lines().joinToString("\n") { "+$it" }
                "delete" -> diff.trimEnd('\n').lines().joinToString("\n") { "-$it" }
                else -> normalizedCodexUpdateDiff(diff)
            }
        }

        private fun String.hasCodexDiffHeaderAt(start: Int): Boolean =
            startsWith("--- ", start) || startsWith("+++ ", start) ||
                startsWith("diff --git", start) || startsWith("index ", start)

        private fun normalizedCodexUpdateDiff(diff: String): String {
            // Native unified diffs normally use LF. Preserve legacy CR/CRLF parsing.
            if ('\r' in diff) return diff.lines().filterNot { it.hasCodexDiffHeaderAt(0) }
                .joinToString("\n").trimEnd('\n')
            var line = 0
            var keptStart = 0
            var filtered: StringBuilder? = null
            while (line < diff.length) {
                val newline = diff.indexOf('\n', line)
                val next = if (newline < 0) diff.length else newline + 1
                if (diff.hasCodexDiffHeaderAt(line)) {
                    if (keptStart < line) {
                        val out = filtered ?: StringBuilder(diff.length).also { filtered = it }
                        out.append(diff, keptStart, line)
                    }
                    keptStart = next
                }
                line = next
            }
            val end = (diff.indexOfLast { it != '\n' } + 1).coerceAtLeast(keptStart)
            val out = filtered ?: return diff.substring(keptStart, end)
            out.append(diff, keptStart, end)
            while (out.isNotEmpty() && out.last() == '\n') out.setLength(out.length - 1)
            return out.toString()
        }

        fun errorTitle(e: JsonObject): String {
            val info = e["codexErrorInfo"]
            val kind = (info as? JsonPrimitive)?.contentOrNull ?: (info as? JsonObject)?.keys?.firstOrNull().orEmpty()
            return when (kind) {
                "usageLimitExceeded" -> "用量额度用完了"
                "unauthorized" -> "没有登录 Codex"
                "contextWindowExceeded" -> "对话太长了"
                "rateLimitExceeded", "serverOverloaded" -> "Codex 忙不过来"
                "modelNotFound" -> "模型不可用"
                "sandboxError" -> "沙盒出错"
                "httpConnectionFailed", "responseStreamConnectionFailed", "responseStreamDisconnected" -> "连接有问题"
                else -> "Codex 出错"
            }
        }

        fun errorMarker(title: String, message: String, details: String?): String =
            ChatErrorPresentation(title, message, fullError = details.orEmpty()).marker()
    }
}
