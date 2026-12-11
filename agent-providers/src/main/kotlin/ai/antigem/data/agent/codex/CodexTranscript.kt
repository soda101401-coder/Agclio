package ai.antigem.data.agent.codex

import ai.antigem.data.agent.opencode.a
import ai.antigem.data.agent.opencode.bool
import ai.antigem.data.agent.opencode.long
import ai.antigem.data.agent.opencode.o
import ai.antigem.data.agent.opencode.obj
import ai.antigem.data.agent.opencode.str
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.chat.ChatErrorPresentation
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ChoiceOption
import ai.antigem.domain.model.ChoiceQuestion
import ai.antigem.domain.model.ChoiceQuestionnaire
import ai.antigem.domain.model.ContextCompactionRecord
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.FileDiffEntry
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.SupplementDelivery
import ai.antigem.domain.model.MetricSource
import ai.antigem.domain.model.MetricValue
import ai.antigem.data.agent.SessionUsageAccumulator
import ai.antigem.data.agent.transcriptAttachmentSuffix
import ai.antigem.data.agent.transcriptCompactionMessage
import ai.antigem.domain.model.OperationSummaryCount
import ai.antigem.domain.model.PlanStepItem
import ai.antigem.domain.model.SessionUsageSummary
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.domain.model.TokenUsage
import ai.antigem.domain.model.ToolCall
import ai.antigem.domain.model.ToolSemanticCategory
import ai.antigem.domain.model.ToolType
import ai.antigem.domain.model.TurnUsageStats
import ai.antigem.domain.model.toSemanticCategory
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * One Codex chat (thread) as the app shows it. Codex describes a chat as turns, each a list of items (the user's
 * message, the agent's messages and reasoning, commands, file changes, tool calls…). History (`thread/turns/list`)
 * and live events (`item/started`, deltas, `item/completed`, `turn/completed`…) fill the same model here, which is
 * rendered into [ChatMessage]s: every user message is one message, and the items between two user messages become
 * one assistant message (like a Claude turn).
 *
 * Not thread safe: the backend only touches it on its single worker.
 */
class CodexTranscript(var threadId: String = "", private val attachmentContext: android.content.Context? = null) {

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
    private data class LocalPrompt(
        val clientId: String, val text: String, val attachmentNames: List<String>, val created: Long,
        /** Images sent with it, shown as previews until Codex confirms the message. */
        val images: List<ai.antigem.domain.model.ChatAttachment> = emptyList(),
        val supplementDelivery: SupplementDelivery? = null
    )

    /** A question Codex asked (`item/tool/requestUserInput`), answered in the chat's question card. */
    class Question(val key: String, val turnId: String?, val questions: List<JsonObject>, val isBlocking: Boolean = true)

    private data class AssistantProjectionKey(
        val conversationId: String,
        val turnId: String,
        val firstItemId: String?,
        val turnEnd: Boolean,
        val version: Long,
        val model: String?,
    )
    private val completedProjections = HashMap<AssistantProjectionKey, ChatMessage>()
    private val turns = LinkedHashMap<String, Turn>()
    private val localPrompts = LinkedHashMap<String, LocalPrompt>()
    private val errorCards = mutableListOf<Pair<Long, Pair<String, String>>>()
    /** A prompt was sent and its turn has not started yet. */
    private var awaitingStart = false

    /** The model of the chat (Codex does not say per reply). */
    var model: String? = null
        set(value) {
            if (field != value) cachedUsageSummary = null
            field = value
        }

    private var lastContextTokens: Int? = null
    private var lastContextUpdatedAtMs: Long = 0L
    private var modelContextWindow: Int? = null
    private var isCompacting: Boolean = false
    private val compactionRecords = mutableListOf<ContextCompactionRecord>()
    private var sessionTotalUsage: JsonObject? = null
    private var sessionTotalUpdatedAtMs: Long = 0L
    private var safetyBuffering: SafetyBufferingState? = null
    private val activeHooks = LinkedHashMap<String, String>()
    private val activeAutoApprovalReviews = LinkedHashMap<String, String>()
    private var authRecoveryMessage: String? = null

    val isTurnActive: Boolean get() = awaitingStart || turns.values.any { it.status == "inProgress" }

    /** The running turn's id, if any (steer, interrupt). */
    val activeTurnId: String? get() = turns.values.lastOrNull { it.status == "inProgress" }?.id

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

    private fun clearTransientTurnStates() {
        safetyBuffering = null
        activeHooks.clear()
        activeAutoApprovalReviews.clear()
        authRecoveryMessage = null
    }

    // ------------------------------------------------------------------ history

    /** Replaces everything with stored turns (oldest first). [active]: the thread has a turn running. */
    fun loadHistory(stored: List<JsonObject>, active: Boolean) {
        cachedUsageSummary = null
        // usage and model of turns seen live survive a reload (history has neither; [applyMeta] adds Codex's record)
        val previous = LinkedHashMap(turns)
        completedProjections.clear()
        turns.clear()
        for (t in stored) {
            val turn = turnOf(t)
            previous[turn.id]?.let { p ->
                restoreAgentMessagePhases(turn, p)
                turn.usage = p.usage
                turn.turnUsage = p.turnUsage
                turn.requestCount = p.requestCount
                turn.model = p.model
                if (p.reroutes.isNotEmpty()) turn.reroutes.addAll(p.reroutes)
                if (turn.unifiedDiff == null) turn.unifiedDiff = p.unifiedDiff
            }
            turns[turn.id] = turn
        }
        if (active) {
            // Codex saves an item only once it is finished: the running turn's answer so far (streamed while this
            // chat was not on screen) is only in what was seen live. Merge it into the stored turn.
            for ((id, p) in previous) {
                if (p.status != "inProgress") continue
                val turn = turns[id]
                if (turn == null) {
                    turns[id] = p
                    continue
                }
                for ((itemId, live) in p.items) {
                    val stored = turn.items[itemId]
                    if (stored == null) {
                        turn.items[itemId] = live
                    } else {
                        if (stored.text.isEmpty() && live.text.isNotEmpty()) stored.text.append(live.text)
                        if (stored.summary.all { it.isEmpty() } && live.summary.any { it.isNotEmpty() }) {
                            stored.summary.clear(); stored.summary.addAll(live.summary)
                        }
                        if (stored.output.isEmpty() && live.output.isNotEmpty()) stored.output.append(live.output)
                        if (stored.progressMessage == null && live.progressMessage != null) stored.progressMessage = live.progressMessage
                        if (stored.completedAt == null) stored.streaming = live.streaming
                    }
                }
                if (turn.plan == null) { turn.plan = p.plan; turn.planExplanation = p.planExplanation }
            }
        }
        if (!active) {
            for (t in turns.values) if (t.status == "inProgress") t.status = "interrupted"
            awaitingStart = false
        }
        // prompts sent a moment ago stay until their user message shows up
        val seen = turns.values.flatMap { t -> t.items.values.mapNotNull { it.json.str("clientId") } }.toSet()
        localPrompts.keys.removeAll(seen)
        for (t in turns.values) finishStreaming(t, t.status == "inProgress")
    }

    /** Reconcile only the completed turn, keeping all earlier live/history state. */
    fun mergeCompletedTurn(stored: JsonObject): Boolean {
        val id = stored.str("id") ?: return false
        val previous = turns[id] ?: return false
        if (stored.str("status") !in setOf("completed", "failed", "interrupted") ||
            previous.status == "inProgress" || stored.a("items") == null) return false
        val replacement = turnOf(stored)
        if (!replacement.items.keys.containsAll(previous.items.keys)) return false
        restoreAgentMessagePhases(replacement, previous)
        replacement.usage = previous.usage
        replacement.turnUsage = previous.turnUsage
        replacement.requestCount = previous.requestCount
        replacement.model = previous.model
        replacement.plan = previous.plan
        replacement.planExplanation = previous.planExplanation
        replacement.reroutes.addAll(previous.reroutes)
        if (replacement.unifiedDiff == null) replacement.unifiedDiff = previous.unifiedDiff
        replacement.projectionVersion = previous.projectionVersion + 1
        cachedUsageSummary = null
        turns[id] = replacement
        localPrompts.keys.removeAll(replacement.items.values.mapNotNull { it.json.str("clientId") }.toSet())
        return true
    }

    /** A history snapshot can omit phase even when the same native item had it live. */
    private fun restoreAgentMessagePhases(snapshot: Turn, previous: Turn) {
        for ((id, stored) in snapshot.items) {
            if (stored.type != "agentMessage" || stored.json.str("phase") != null) continue
            val live = previous.items[id]?.takeIf { it.type == "agentMessage" } ?: continue
            val phase = live.json.str("phase") ?: continue
            stored.json = JsonObject(stored.json + ("phase" to JsonPrimitive(phase)))
        }
    }

    private fun turnOf(t: JsonObject): Turn {
        val turn = Turn(t.str("id").orEmpty())
        applyTurnFields(turn, t)
        for (it in t.a("items").orEmpty()) {
            val o = it.obj() ?: continue
            val item = itemOf(o)
            turn.items[item.id] = item
        }
        return turn
    }

    private fun applyTurnFields(turn: Turn, t: JsonObject) {
        t.str("status")?.let { turn.status = it }
        t.str("rootTurnId")?.takeIf { it != turn.id }?.let { turn.rootTurnId = it }
        turn.error = t.o("error") ?: turn.error
        t.long("startedAt")?.let { turn.startedAt = it * 1000 }
        t.long("completedAt")?.let { turn.completedAt = it * 1000 }
        t.long("durationMs")?.let {
            if (turn.durationMs != it) cachedUsageSummary = null
            turn.durationMs = it
        }
    }

    private fun itemOf(o: JsonObject): Item {
        val item = Item(o.str("id").orEmpty(), o.str("type").orEmpty(), o)
        fillFromJson(item, o)
        return item
    }

    private fun fillFromJson(item: Item, o: JsonObject) {
        val prevPhase = item.json["phase"]?.takeIf { item.json.str("phase") != null }
        item.json = if (o.str("phase") == null && prevPhase != null) JsonObject(o + ("phase" to prevPhase)) else o
        item.type = o.str("type") ?: item.type
        o.long("startedAtMs")?.let { item.startedAt = it }
        o.long("completedAtMs")?.let { item.completedAt = it }
        when (item.type) {
            "agentMessage", "plan" -> o.str("text")?.takeIf { it.isNotEmpty() || item.text.isEmpty() }?.let { item.text.setLength(0); item.text.append(it) }
            "reasoning" -> {
                val parts = o.a("summary").orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                if (parts.isNotEmpty()) {
                    item.summary.clear()
                    parts.forEach { item.summary.add(StringBuilder(it)) }
                }
                val content = o.a("content").orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.joinToString("\n")
                if (content.isNotEmpty()) { item.reasoning.setLength(0); item.reasoning.append(content) }
            }
            "commandExecution" -> o.str("aggregatedOutput")?.let { item.output.setLength(0); item.output.append(it) }
        }
    }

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
        if (startsTurn) awaitingStart = true
    }

    fun hasLocalSupplement(clientId: String) = localPrompts[clientId]?.supplementDelivery != null

    fun updateLocalSupplement(clientId: String, delivery: SupplementDelivery, text: String? = null,
        attachmentNames: List<String>? = null) {
        val current = localPrompts[clientId]?.takeIf { it.supplementDelivery != null } ?: return
        localPrompts[clientId] = current.copy(
            supplementDelivery = delivery, text = text ?: current.text,
            attachmentNames = attachmentNames ?: current.attachmentNames
        )
    }

    fun removeLocalSupplement(clientId: String) {
        if (hasLocalSupplement(clientId)) localPrompts.remove(clientId)
    }

    fun reconcileRequeuedSupplements(queuedClientIds: Set<String>): Boolean =
        localPrompts.entries.removeAll { (key, value) ->
            key in queuedClientIds && value.supplementDelivery == SupplementDelivery.REQUEUED
        }

    fun removeLocalPrompt(clientId: String) {
        localPrompts.remove(clientId)
        awaitingStart = false
    }

    /** A failure the app found itself (could not send…): an error card at the end. */
    fun addError(title: String, message: String) {
        errorCards.add(System.currentTimeMillis() to (title to message))
        awaitingStart = false
    }

    private fun turn(id: String?): Turn? {
        if (id.isNullOrBlank()) return null
        return turns.getOrPut(id) { Turn(id).also { it.startedAt = System.currentTimeMillis() } }
            .also { it.projectionVersion++ }
    }

    private fun item(turnId: String?, itemId: String?, type: String): Item? {
        if (itemId.isNullOrBlank()) return null
        val t = turn(turnId) ?: turns.values.lastOrNull()?.also { it.projectionVersion++ } ?: return null
        t.items[itemId]?.let { return it }
        // an item of this id in another turn (history loaded mid-turn)
        for (other in turns.values) other.items[itemId]?.let {
            other.projectionVersion++
            return it
        }
        return Item(itemId, type, buildJsonObject { put("id", itemId); put("type", type) }).also { t.items[itemId] = it }
    }

    /** Applies one notification of this thread; true when something visible changed. */
    fun apply(method: String, p: JsonObject): Boolean {
        val turnId = p.str("turnId")
        when (method) {
            "turn/started" -> {
                val t = p.o("turn") ?: return false
                val turn = turn(t.str("id")) ?: return false
                applyTurnFields(turn, t)
                turn.status = "inProgress"
                // the chat's model right now runs this turn (a model switch comes as thread/settings/updated first)
                if (turn.model == null) {
                    turn.model = model
                    cachedUsageSummary = null
                }
                safetyBuffering = null
                awaitingStart = false
            }
            "thread/settings/updated" -> {
                p.o("threadSettings").str("model")?.takeIf { it.isNotBlank() }?.let { model = it }
                return false
            }
            "model/rerouted" -> {
                // Codex moved the turn to another model (e.g. the requested one is busy)
                val t = turns[turnId ?: return false] ?: return false
                t.projectionVersion++
                val toModel = p.str("toModel") ?: return false
                val fromModel = p.str("fromModel") ?: t.model
                val reason = p.str("reason")
                t.model = toModel
                cachedUsageSummary = null
                t.reroutes.add(ModelReroute(fromModel = fromModel, toModel = toModel, reason = reason))
            }
            "model/safetyBuffering/updated" -> {
                val show = p.bool("showBufferingUi") == true
                if (!show) {
                    safetyBuffering = null
                } else {
                    val fasterModel = p.str("fasterModel")?.takeIf { it.isNotBlank() }
                    val reasons = p.a("reasons").orEmpty().mapNotNull {
                        (it as? JsonPrimitive)?.contentOrNull?.takeIf { s -> s.isNotBlank() }
                    }
                    safetyBuffering = SafetyBufferingState(
                        showBufferingUi = true,
                        fasterModel = fasterModel,
                        reasons = reasons
                    )
                }
            }
            "turn/completed" -> {
                val t = p.o("turn") ?: return false
                val turn = turn(t.str("id")) ?: return false
                applyTurnFields(turn, t)
                if (turn.status == "inProgress") turn.status = "completed"
                cachedUsageSummary = null
                turn.turnUsage?.let { tu ->
                    turn.turnUsage = tu.copy(isLive = false, durationMs = turn.durationMs ?: tu.durationMs)
                }
                isCompacting = false
                clearTransientTurnStates()
                finishStreaming(turn, false)
                // a review's inner turn ends with its outer turn (only the outer one reports turn/completed)
                for (other in turns.values) {
                    if (other.rootTurnId == turn.id && other.status == "inProgress") {
                        other.status = turn.status
                        other.turnUsage?.let { tu -> other.turnUsage = tu.copy(isLive = false) }
                        finishStreaming(other, false)
                    }
                }
            }
            "item/started", "item/completed" -> {
                val o = p.o("item") ?: return false
                val t = turn(turnId) ?: return false
                val id = o.str("id") ?: return false
                val existing = t.items[id]
                if (existing == null) t.items[id] = itemOf(o) else fillFromJson(existing, o)
                val it = t.items[id]!!
                it.streaming = method == "item/started"
                if (it.type == "userMessage") {
                    it.json.str("clientId")?.let { cid -> localPrompts.remove(cid) }
                }
                if (it.type == "contextCompaction") {
                    if (method == "item/started") {
                        isCompacting = true
                    } else {
                        isCompacting = false
                        cachedUsageSummary = null
                        compactionRecords.add(
                            ContextCompactionRecord(
                                timestampMs = it.completedAt ?: System.currentTimeMillis(),
                                beforeTokens = lastContextTokens,
                                afterTokens = null,
                                summary = "上下文已压缩"
                            )
                        )
                    }
                }
            }
            "item/agentMessage/delta", "item/plan/delta" -> {
                val it = item(turnId, p.str("itemId"), if (method == "item/plan/delta") "plan" else "agentMessage") ?: return false
                it.text.append(p.str("delta").orEmpty())
                it.streaming = true
            }
            "item/reasoning/summaryPartAdded" -> {
                val it = item(turnId, p.str("itemId"), "reasoning") ?: return false
                val i = p.long("summaryIndex")?.toInt() ?: it.summary.size
                while (it.summary.size <= i) it.summary.add(StringBuilder())
            }
            "item/reasoning/summaryTextDelta" -> {
                val it = item(turnId, p.str("itemId"), "reasoning") ?: return false
                val i = p.long("summaryIndex")?.toInt() ?: 0
                while (it.summary.size <= i) it.summary.add(StringBuilder())
                it.summary[i].append(p.str("delta").orEmpty())
                it.streaming = true
            }
            "item/reasoning/textDelta" -> {
                val it = item(turnId, p.str("itemId"), "reasoning") ?: return false
                it.reasoning.append(p.str("delta").orEmpty())
                it.streaming = true
            }
            "item/commandExecution/outputDelta" -> {
                val it = item(turnId, p.str("itemId"), "commandExecution") ?: return false
                it.output.append(p.str("delta").orEmpty())
                if (it.output.length > MAX_OUTPUT) it.output.delete(0, it.output.length - MAX_OUTPUT)
            }
            "item/fileChange/patchUpdated" -> {
                val it = item(turnId, p.str("itemId"), "fileChange") ?: return false
                val changes = p.a("changes") ?: return false
                it.json = JsonObject(it.json + ("changes" to changes))
            }
            "item/mcpToolCall/progress" -> {
                val it = item(turnId, p.str("itemId"), "mcpToolCall") ?: return false
                val msg = p.str("message")?.takeIf { m -> m.isNotBlank() } ?: return false
                it.progressMessage = msg
                if (it.output.isNotEmpty()) it.output.append('\n')
                it.output.append(msg)
                if (it.output.length > MAX_OUTPUT) it.output.delete(0, it.output.length - MAX_OUTPUT)
                it.streaming = true
            }
            "turn/diff/updated" -> {
                val t = turn(turnId) ?: return false
                val diff = p.str("diff") ?: return false
                t.unifiedDiff = diff
            }
            "hook/started" -> {
                val run = p.o("run") ?: return false
                val hookId = run.str("id") ?: run.str("eventName") ?: "hook"
                val label = run.str("statusMessage")?.takeIf { it.isNotBlank() }
                    ?: run.str("eventName")?.takeIf { it.isNotBlank() }
                    ?: "Hook"
                activeHooks[hookId] = label
            }
            "hook/completed" -> {
                val run = p.o("run")
                val hookId = run.str("id") ?: run.str("eventName")
                if (hookId != null) activeHooks.remove(hookId) else activeHooks.clear()
            }
            "item/autoApprovalReview/started" -> {
                val reviewId = p.str("reviewId") ?: p.str("targetItemId") ?: "review"
                val action = p.o("action")
                val actionDesc = action.str("command")
                    ?: action.str("toolName")
                    ?: action.str("host")
                    ?: action.str("type")
                    ?: "操作"
                activeAutoApprovalReviews[reviewId] = "自动安全审查：$actionDesc"
            }
            "item/autoApprovalReview/completed" -> {
                val reviewId = p.str("reviewId") ?: p.str("targetItemId")
                if (reviewId != null) activeAutoApprovalReviews.remove(reviewId) else activeAutoApprovalReviews.clear()
            }
            "modelProvider/authRecoveryStarted" -> {
                val msg = p.str("message")?.takeIf { it.isNotBlank() }
                val provider = p.str("provider")?.takeIf { it.isNotBlank() }
                authRecoveryMessage = msg ?: provider?.let { "正在恢复 $it 认证…" } ?: "正在恢复认证…"
            }
            "modelProvider/authRecoveryCompleted" -> {
                authRecoveryMessage = null
            }
            "turn/plan/updated" -> {
                val t = turns[turnId ?: return false] ?: return false
                t.projectionVersion++
                t.plan = p.a("plan").orEmpty().mapNotNull { s -> s.obj()?.let { (it.str("step").orEmpty()) to (it.str("status") ?: "pending") } }
                t.planExplanation = p.str("explanation")
                // the plan card sits where the plan first came
                if (t.items[planKey(t.id)] == null) {
                    t.items[planKey(t.id)] = Item(planKey(t.id), PLAN_TYPE, JsonObject(emptyMap()))
                }
            }
            "thread/tokenUsage/updated" -> {
                // only a turn already known: on resume Codex repeats the last usage of an old turn
                val t = turns[turnId ?: return false] ?: return false
                t.projectionVersion++
                val usage = p.o("tokenUsage") ?: return false
                val total = usage.o("total") ?: return false
                val last = usage.o("last")
                val now = System.currentTimeMillis()
                usage.long("modelContextWindow")?.toInt()?.takeIf { it > 0 }?.let { modelContextWindow = it }
                val latestPromptCtx = (last.long("inputTokens") ?: last.long("totalTokens"))?.toInt()?.takeIf { it > 0 }
                if (latestPromptCtx != null) {
                    lastContextTokens = latestPromptCtx
                    lastContextUpdatedAtMs = now
                    if (compactionRecords.isNotEmpty() && compactionRecords.last().afterTokens == null) {
                        val lastRec = compactionRecords.last()
                        compactionRecords[compactionRecords.lastIndex] = lastRec.copy(afterTokens = latestPromptCtx)
                    }
                }
                cachedUsageSummary = null
                sessionTotalUsage = total
                sessionTotalUpdatedAtMs = now
                if (t.usageBase == null) {
                    // the total before this request is the total minus this request
                    t.usageBase = buildJsonObject {
                        for (k in USAGE_KEYS) put(k, (total.long(k) ?: 0) - (last.long(k) ?: 0))
                    }
                }
                val base = t.usageBase!!
                fun d(k: String) = ((total.long(k) ?: 0) - (base.long(k) ?: 0)).coerceAtLeast(0)
                val input = d("inputTokens")
                val cached = d("cachedInputTokens")
                val cacheWrite = d("cacheWriteInputTokens")
                val rawOutput = d("outputTokens")
                val reasoning = d("reasoningOutputTokens")
                val visibleOutput = if (rawOutput >= reasoning && reasoning > 0) rawOutput - reasoning else rawOutput
                val promptUncached = (input - cached).coerceAtLeast(0).toInt()
                t.requestCount += 1
                val turnModel = t.model ?: model
                val stats = TurnUsageStats(
                    turnId = t.id,
                    modelId = turnModel,
                    inputTokens = promptUncached,
                    outputTokens = visibleOutput.toInt(),
                    reasoningTokens = reasoning.toInt(),
                    cacheReadTokens = cached.toInt(),
                    cacheWriteTokens = cacheWrite.toInt(),
                    requestCount = t.requestCount,
                    durationMs = t.durationMs ?: 0L,
                    source = MetricSource.EXACT,
                    updatedAtMs = now,
                    isLive = t.status == "inProgress"
                )
                t.turnUsage = stats
                val reportedTotal = d("totalTokens").toInt()
                t.usage = stats.toLegacyTokenUsage().copy(
                    totalTokens = if (reportedTotal > 0) reportedTotal else stats.totalTokens
                )
                return true
            }
            "error" -> {
                if (p.str("willRetry") == "true") return false
                val t = turns[turnId ?: return false] ?: return false
                t.projectionVersion++
                p.o("error")?.let { t.error = it }
            }
            else -> return false
        }
        return true
    }

    /** Codex's record of each turn (model, token use, duration), which history leaves out. */
    fun applyMeta(meta: Map<String, CodexTurnMeta>) {
        for ((id, m) in meta) {
            val t = turns[id] ?: continue
            cachedUsageSummary = null
            t.projectionVersion++
            m.model?.let { t.model = it }
            m.durationMs?.let { if (t.durationMs == null || t.durationMs == 0L) t.durationMs = it }
            m.usage?.takeIf { it.totalTokens > 0 }?.let { u ->
                val effectiveModel = t.model ?: u.model
                val merged = u.copy(model = effectiveModel, durationMs = t.durationMs ?: u.durationMs)
                t.usage = merged
                if (t.turnUsage == null) {
                    t.turnUsage = TurnUsageStats(
                        turnId = t.id,
                        modelId = effectiveModel,
                        inputTokens = merged.promptTokens,
                        outputTokens = merged.outputTokens,
                        reasoningTokens = merged.reasoningTokens,
                        cacheReadTokens = merged.cachedTokens,
                        cacheWriteTokens = merged.cacheCreationTokens,
                        requestCount = merged.requestCount.coerceAtLeast(1),
                        durationMs = merged.durationMs,
                        costUsd = merged.costUsd,
                        source = merged.source,
                        updatedAtMs = merged.updatedAtMs,
                        isLive = false
                    )
                }
            }
        }
    }

    /** Codex says the thread is idle: nothing can still be running (a lost turn/completed would otherwise spin forever). */
    fun settleAll() {
        awaitingStart = false
        isCompacting = false
        clearTransientTurnStates()
        for (t in turns.values) if (t.status == "inProgress") {
            t.status = "completed"
            t.turnUsage?.let { tu -> t.turnUsage = tu.copy(isLive = false) }
            finishStreaming(t, false)
        }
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

    /** The ids of the turns, oldest first. */
    fun turnIds(): List<String> = turns.keys.toList()

    /** What was asked in each turn, oldest first (as sent: hidden blocks included). */
    fun prompts(): List<String> = turns.values.mapNotNull { promptOf(it) }

    /** The last plan Codex proposed (plan mode), if the newest finished turn has one. */
    val lastPlan: String?
        get() = turns.values.lastOrNull { it.status != "inProgress" }?.items?.values?.lastOrNull { it.type == "plan" }?.text?.toString()?.takeIf { it.isNotBlank() }

    private fun finishStreaming(t: Turn, running: Boolean) {
        t.projectionVersion++
        for (it in t.items.values) {
            if (!running) it.streaming = false
        }
    }

    // ------------------------------------------------------------------ output

    /**
     * The chat as messages. [awaiting]: item ids waiting for an approval; [question]: a question Codex is waiting on
     * (shown as a choice card at the end of its turn).
     */
    fun toChatMessages(conversationId: String, awaiting: Set<String>, question: Question?): List<ChatMessage> {
        val out = mutableListOf<ChatMessage>()
        val retained = HashSet<AssistantProjectionKey>()
        val group = mutableListOf<Item>()
        var groupTurn: Turn? = null
        fun flush(turnEnd: Boolean) {
            val t = groupTurn
            if (t != null && (group.isNotEmpty() || (turnEnd && (t.error != null || t.reroutes.isNotEmpty() || !t.unifiedDiff.isNullOrBlank() || (question != null && question.turnId == t.id))))) {
                // Completed assistant segments can be reused until their native turn changes.
                // Pending approvals/questions are projected live, including those targeting older turns.
                val message = if (t.status != "inProgress" && question?.turnId != t.id &&
                    (awaiting.isEmpty() || group.none { it.id in awaiting })) {
                    val key = AssistantProjectionKey(conversationId, t.id, group.firstOrNull()?.id,
                        turnEnd, t.projectionVersion, t.model ?: model)
                    retained.add(key)
                    completedProjections.getOrPut(key) {
                        assistantMessage(conversationId, t, group, turnEnd, awaiting, question)
                    }
                } else assistantMessage(conversationId, t, group, turnEnd, awaiting, question)
                out.add(message)
            }
            group.clear()
        }
        for (t in turns.values) {
            groupTurn = t
            var seenUserInTurn = false
            for (item in t.items.values) {
                when (item.type) {
                    "userMessage" -> {
                        flush(false)
                        out.add(userMessage(conversationId, item, t).copy(isSupplement = seenUserInTurn))
                        seenUserInTurn = true
                    }
                    "contextCompaction" -> {
                        flush(false)
                        val ts = item.startedAt ?: t.startedAt ?: 0L
                        out.add(transcriptCompactionMessage(
                            conversationId, item.id, "The conversation was compacted.", ts,
                            summary = "上下文已压缩", status = if (item.streaming) ExecutionState.RUNNING else ExecutionState.SUCCESS,
                            nativeTurnId = t.id,
                        ))
                    }
                    else -> group.add(item)
                }
            }
            flush(true)
        }
        completedProjections.keys.retainAll(retained)
        for (lp in localPrompts.values) {
            val (text, files) = ai.antigem.data.files.AttachedFiles.extract(lp.text, "local_" + lp.clientId)
            out.add(ChatMessage(id = "local_" + lp.clientId, conversationId = conversationId, role = MessageRole.USER,
                content = text + transcriptAttachmentSuffix(lp.attachmentNames), attachments = lp.images + files, createdAt = lp.created,
                checkpointKey = lp.clientId, isSupplement = lp.supplementDelivery != null,
                supplementDelivery = lp.supplementDelivery))
        }
        for ((at, e) in errorCards) {
            out.add(ChatMessage(id = "err_$at", conversationId = conversationId, role = MessageRole.ASSISTANT,
                content = errorMarker(e.first, e.second, null), createdAt = at))
        }
        return out
    }

    private fun userMessage(conversationId: String, item: Item, t: Turn): ChatMessage {
        val parts = item.json.a("content").orEmpty().mapNotNull { it.obj() }
        // files sent by path are listed in the message's hidden text: shown as cards
        val text = parts.filter { it.str("type") == "text" }.joinToString("\n") { it.str("text").orEmpty() }
        // images show as previews: a localImage is a file on the bridge machine, an image a data URL
        val images = parts.mapIndexedNotNull { i, p ->
            when (p.str("type")) {
                "localImage" -> p.str("path")?.takeIf { it.isNotBlank() }?.let { path ->
                    ai.antigem.domain.model.ChatAttachment(
                        id = "${item.id}_img_$i", name = path.substringAfterLast('/'), path = path, isImage = true,
                        url = ai.antigem.data.files.FileExplorerApi.rawUrl(path),
                        mimeType = ai.antigem.data.files.AttachedFiles.mimeOf(path)
                    )
                }
                "image" -> p.str("url")?.takeIf { it.startsWith("data:") && it.contains(";base64,") }?.let { url ->
                    ai.antigem.domain.model.ChatAttachment(
                        id = "${item.id}_img_$i", name = "image", path = "", isImage = true,
                        mimeType = url.substringAfter("data:").substringBefore(';'), base64 = url.substringAfter(";base64,")
                    )
                }
                else -> null
            }
        }
        val names = parts.mapNotNull { p ->
            when (p.str("type")) {
                "localAudio" -> p.str("path")?.substringAfterLast('/')
                "image" -> if (p.str("url")?.startsWith("data:") == true) null else "image"
                "mention" -> "@" + p.str("name").orEmpty()
                "skill" -> "$" + p.str("name").orEmpty()
                else -> null
            }
        }
        val (display, attachments) = ai.antigem.data.files.AttachedFiles.restoreMessage(
            attachmentContext, conversationId, "codex", item.json.str("clientId"), text, images, inlineTextInPrompt = true
        )
        val (clean, files) = ai.antigem.data.files.AttachedFiles.extract(display, item.id)
        return ChatMessage(id = item.id, conversationId = conversationId, role = MessageRole.USER,
            content = clean + transcriptAttachmentSuffix(names), attachments = attachments + files, createdAt = item.startedAt ?: t.startedAt ?: 0L,
            checkpointKey = t.id, nativeTurnId = t.id, nativeEventId = item.id)
    }

    /** Some replies repeat the terminal answer verbatim at the end of the preceding item.
     * Remove only that exact overlap in the display projection, never a distinct partial answer. */
    private fun messageTextForDisplay(item: Item, next: Item?, legacyTerminal: Boolean): String {
        val text = item.text.toString().trim()
        if (item.type != "agentMessage" || next == null || next.type != "agentMessage" || next.streaming) return text
        val previousPhase = item.json.str("phase")
        val nextPhase = next.json.str("phase")
        if (previousPhase != null && previousPhase != "commentary") return text
        if (nextPhase != "final_answer" && !(legacyTerminal && nextPhase == null)) return text
        val finalText = next.text.toString().trim()
        if (finalText.isEmpty() || !text.endsWith(finalText)) return text
        val prefix = text.dropLast(finalText.length)
        // For phase-less output, only collapse a full repeated tail embedded in a longer item.
        if (nextPhase == null && (finalText.length < 16 || prefix.isBlank())) return text
        if (prefix.isNotEmpty() && !prefix.last().isWhitespace() && prefix.last() !in ".!?。！？") return text
        return prefix.trimEnd()
    }

    private fun assistantMessage(conversationId: String, t: Turn, items: List<Item>, turnEnd: Boolean, awaiting: Set<String>, question: Question?): ChatMessage {
        val content = mutableListOf<String>()
        val thoughts = mutableListOf<String>()
        val tools = mutableListOf<ToolCall>()
        val blocks = mutableListOf<StructuredBlock>()
        val running = t.status == "inProgress"
        val hasTrailingQuestion = turnEnd && question != null && question.turnId == t.id
        var seq = 0
        if (turnEnd && t.reroutes.isNotEmpty()) {
            for ((rIdx, r) in t.reroutes.withIndex()) {
                blocks.add(
                    StructuredBlock.ModelSwitchEvent(
                        id = "reroute_${safeId(t.id)}_$rIdx",
                        sequence = seq++,
                        timestampMs = r.timestampMs,
                        status = ExecutionState.SUCCESS,
                        nativeEventId = "${t.id}_reroute_$rIdx",
                        fromModel = r.fromModel,
                        toModel = r.toModel,
                        reason = r.reason
                    )
                )
            }
        }

        for ((idx, item) in items.withIndex()) {
            val itemTs = item.startedAt ?: t.startedAt ?: 0L
            when (item.type) {
                "agentMessage", "plan" -> messageTextForDisplay(
                    item, items.getOrNull(idx + 1), !running && turnEnd && idx + 1 == items.lastIndex
                ).takeIf { it.isNotBlank() }?.let { txt ->
                    content.add(txt)
                    val msgPhase = if (item.type == "agentMessage") item.json.str("phase") else null
                    val (isIntermediate, isFinal) = when (msgPhase) {
                        "commentary" -> true to false
                        "final_answer" -> false to true
                        "partial_answer" -> false to false
                        else -> false to false
                    }
                    blocks.add(
                        StructuredBlock.Text(
                            id = safeId(item.id.ifBlank { "txt_$seq" }),
                            sequence = seq++,
                            timestampMs = itemTs,
                            status = if (item.streaming && running) ExecutionState.RUNNING else ExecutionState.SUCCESS,
                            nativeEventId = item.id.ifBlank { null },
                            markdown = txt,
                            isIntermediate = isIntermediate,
                            isFinal = isFinal,
                            isStreaming = item.streaming && running,
                            foldAsProcess = msgPhase == "commentary"
                        )
                    )
                }
                "reasoning" -> {
                    val text = item.summary.joinToString("\n\n") { it.toString().trim() }.trim().ifBlank { item.reasoning.toString().trim() }
                    if (text.isNotBlank()) {
                        val isThoughtStreaming = item.streaming && running
                        val tag = if (isThoughtStreaming) ":streaming" else ""
                        content.add("<!-- thought$tag -->\n$text\n<!-- /thought -->")
                        thoughts.add(text)
                        val dur = item.startedAt?.let { s -> item.completedAt?.let { e -> (e - s).coerceAtLeast(0L) } }
                        blocks.add(
                            StructuredBlock.Thinking(
                                id = safeId(item.id.ifBlank { "think_$seq" }),
                                sequence = seq++,
                                timestampMs = itemTs,
                                status = if (isThoughtStreaming) ExecutionState.RUNNING else ExecutionState.SUCCESS,
                                nativeEventId = item.id.ifBlank { null },
                                text = text,
                                durationMs = dur,
                                isStreaming = isThoughtStreaming
                            )
                        )
                    }
                }
                "enteredReviewMode" -> {
                    val rev = item.json.str("review").orEmpty()
                    content.add("*Reviewing: $rev*")
                    blocks.add(
                        StructuredBlock.SystemNotice(
                            id = safeId(item.id.ifBlank { "rev_$seq" }),
                            sequence = seq++,
                            timestampMs = itemTs,
                            status = ExecutionState.SUCCESS,
                            nativeEventId = item.id.ifBlank { null },
                            title = "代码审查",
                            content = "Reviewing: $rev"
                        )
                    )
                }
                "exitedReviewMode" -> item.json.str("review")?.takeIf { it.isNotBlank() }?.let { rev ->
                    content.add(rev)
                    blocks.add(
                        StructuredBlock.Text(
                            id = safeId(item.id.ifBlank { "rev_end_$seq" }),
                            sequence = seq++,
                            timestampMs = itemTs,
                            status = ExecutionState.SUCCESS,
                            nativeEventId = item.id.ifBlank { null },
                            markdown = rev,
                            isIntermediate = false,
                            isFinal = !running && turnEnd && idx == items.lastIndex,
                            isStreaming = false
                        )
                    )
                }
                "userMessage", "contextCompaction", "hookPrompt", "functionCallOutput", "sleep" -> Unit
                else -> {
                    val call = toolCall(item, t, awaiting, running)
                    if (call != null) {
                        if (tools.none { it.id == call.id }) {
                            tools.add(call)
                            content.add("<!-- tool_call:${call.id} -->")
                            blocks.add(structuredBlockForTool(item, t, call, seq++, itemTs))
                        }
                    } else {
                        blocks.add(
                            StructuredBlock.RawEventFallback(
                                id = safeId(item.id.ifBlank { "raw_$seq" }),
                                sequence = seq++,
                                timestampMs = itemTs,
                                status = if (item.streaming && running) ExecutionState.RUNNING else ExecutionState.UNKNOWN,
                                nativeEventId = item.id.ifBlank { null },
                                provider = "codex",
                                eventType = item.type.ifBlank { "unknown" },
                                summary = item.json.str("message") ?: item.json.str("summary") ?: item.type,
                                rawPayload = item.json.toString()
                            )
                        )
                    }
                }
            }
        }
        if (turnEnd && !t.unifiedDiff.isNullOrBlank() && items.none { it.type == "fileChange" }) {
            val diffText = t.unifiedDiff!!
            val parsedEntries = parseUnifiedDiffEntries(diffText)
            val entries = if (parsedEntries.isNotEmpty()) parsedEntries else {
                val lines = diffText.lines()
                val added = lines.count { it.startsWith("+") && !it.startsWith("+++") }
                val removed = lines.count { it.startsWith("-") && !it.startsWith("---") }
                listOf(
                    FileDiffEntry(
                        path = "变更汇总",
                        changeType = "modify",
                        addedLines = added.takeIf { it > 0 || diffText.isNotEmpty() },
                        removedLines = removed.takeIf { it > 0 || diffText.isNotEmpty() },
                        diffPreview = diffText
                    )
                )
            }
            blocks.add(
                StructuredBlock.FileDiff(
                    id = "diff_${safeId(t.id)}",
                    sequence = seq++,
                    timestampMs = t.completedAt ?: t.startedAt ?: System.currentTimeMillis(),
                    status = if (running) ExecutionState.RUNNING else ExecutionState.SUCCESS,
                    nativeEventId = "${t.id}_diff",
                    entries = entries,
                    summary = if (entries.size > 1) "本轮文件变更汇总（${entries.size} 个文件）" else "本轮文件变更汇总"
                )
            )
        }
        if (hasTrailingQuestion) {
            questionnaireOf(question!!)?.let { q ->
                val id = questionToolId(question.key)
                val qCall = ToolCall(
                    id = id, name = "question", toolType = ToolType.ASK_CHOICE, command = q.title,
                    status = "AWAITING_CHOICE", interactionType = "codex", questionnaire = q
                )
                tools.add(qCall)
                content.add("<!-- tool_call:$id -->")
                blocks.add(
                    StructuredBlock.InteractionRequest(
                        id = id,
                        sequence = seq++,
                        timestampMs = System.currentTimeMillis(),
                        status = ExecutionState.WAITING_INPUT,
                        nativeEventId = question.key,
                        kind = "question",
                        title = q.title,
                        description = q.questions.firstOrNull()?.prompt.orEmpty(),
                        toolCall = qCall
                    )
                )
            }
        }
        if (turnEnd) t.error?.let { e ->
            val title = errorTitle(e)
            val msg = e.str("message").orEmpty()
            val details = e.str("additionalDetails")
            content.add(errorMarker(title, msg, details))
            blocks.add(
                StructuredBlock.ErrorDetail(
                    id = "err_${safeId(t.id)}",
                    sequence = seq++,
                    timestampMs = t.completedAt ?: System.currentTimeMillis(),
                    status = ExecutionState.FAILED,
                    nativeEventId = t.id,
                    title = title,
                    userMessage = msg,
                    shortError = msg,
                    fullError = details.orEmpty(),
                    rawJson = e.toString()
                )
            )
        }
        val streaming = running && turnEnd
        val started = items.firstOrNull()?.startedAt ?: t.startedAt ?: 0L
        val usage = t.usage
        val turnModel = t.model ?: model
        val liveTurnUsage = if (!turnEnd) null else t.turnUsage?.copy(
            durationMs = t.durationMs ?: t.turnUsage!!.durationMs,
            modelId = turnModel ?: t.turnUsage!!.modelId,
            isLive = running
        )
        val legacyUsage = if (!turnEnd || usage == null || usage.totalTokens == 0) null
        else usage.copy(durationMs = t.durationMs ?: usage.durationMs, model = turnModel)
        return ChatMessage(
            id = items.firstOrNull()?.id ?: "turn_${t.id}",
            conversationId = conversationId,
            role = MessageRole.ASSISTANT,
            content = content.joinToString("\n\n").trim(),
            thoughtText = thoughts.joinToString("\n\n").trim().takeIf { it.isNotBlank() },
            toolCalls = tools,
            isStreaming = streaming,
            tokenUsage = legacyUsage,
            createdAt = started,
            modelId = turnModel,
            structuredBlocks = blocks,
            turnUsage = liveTurnUsage,
            responseDurationMs = if (turnEnd && !running) t.durationMs else null,
            nativeTurnId = t.id,
            nativeEventId = items.firstOrNull()?.id
        )
    }

    private fun structuredBlockForTool(item: Item, t: Turn, call: ToolCall, sequence: Int, timestampMs: Long): StructuredBlock {
        val execState = ExecutionState.fromLegacyStatus(call.status)
        return when (item.type) {
            "fileChange" -> {
                val changes = item.json.a("changes").orEmpty().mapNotNull { it.obj() }
                val entries = changes.map { ch ->
                    val diffText = diffOf(ch)
                    val lines = diffText.lines()
                    val added = lines.count { it.startsWith("+") && !it.startsWith("+++") }
                    val removed = lines.count { it.startsWith("-") && !it.startsWith("---") }
                    FileDiffEntry(
                        path = ch.str("path").orEmpty(),
                        changeType = ch.o("kind").str("type") ?: "modify",
                        addedLines = added.takeIf { it > 0 || diffText.isNotEmpty() },
                        removedLines = removed.takeIf { it > 0 || diffText.isNotEmpty() },
                        diffPreview = diffText
                    )
                }
                StructuredBlock.FileDiff(
                    id = call.id,
                    sequence = sequence,
                    timestampMs = timestampMs,
                    status = execState,
                    nativeEventId = item.id.ifBlank { null },
                    entries = entries,
                    summary = call.command
                )
            }
            "subAgentActivity" -> {
                val j = item.json
                StructuredBlock.SubagentActivity(
                    id = call.id,
                    sequence = sequence,
                    timestampMs = timestampMs,
                    status = execState,
                    nativeEventId = item.id.ifBlank { null },
                    childConversationId = j.str("agentThreadId") ?: j.str("threadId") ?: j.str("childThreadId") ?: j.str("subAgentThreadId"),
                    role = j.str("agentPath") ?: j.str("agentNickname") ?: j.str("agentRole") ?: "子智能体",
                    agentType = j.str("kind") ?: j.str("agentRole") ?: "codex",
                    taskPrompt = j.str("prompt").orEmpty(),
                    resultSummary = j.str("result") ?: j.str("summary").orEmpty(),
                    durationMs = call.durationMs
                )
            }
            "collabAgentToolCall" -> {
                val j = item.json
                val receiverId = j.a("receiverThreadIds")?.firstOrNull()?.let { (it as? JsonPrimitive)?.contentOrNull }
                val statesSummary = j.o("agentsStates")?.entries?.mapNotNull { (_, v) ->
                    val stObj = v.obj() ?: return@mapNotNull null
                    val st = stObj.str("status")?.takeIf { it.isNotBlank() }
                    val msg = stObj.str("message")?.takeIf { it.isNotBlank() }
                    listOfNotNull(st, msg).joinToString(": ").takeIf { it.isNotBlank() }
                }?.joinToString("\n")?.takeIf { it.isNotBlank() }
                StructuredBlock.SubagentActivity(
                    id = call.id,
                    sequence = sequence,
                    timestampMs = timestampMs,
                    status = execState,
                    nativeEventId = item.id.ifBlank { null },
                    childConversationId = receiverId ?: j.str("threadId") ?: j.str("childThreadId") ?: j.str("subAgentThreadId"),
                    role = j.str("agentNickname") ?: j.str("agentRole") ?: j.str("agentPath") ?: "子智能体",
                    agentType = j.str("tool") ?: j.str("agentRole") ?: "codex",
                    taskPrompt = j.str("prompt").orEmpty(),
                    resultSummary = statesSummary ?: j.str("result") ?: j.str("summary").orEmpty(),
                    durationMs = call.durationMs
                )
            }
            PLAN_TYPE -> {
                val planSteps = t.plan.orEmpty().map { (stepText, st) ->
                    PlanStepItem(
                        text = stepText,
                        status = if (st == "inProgress") "in_progress" else st
                    )
                }
                StructuredBlock.PlanProgress(
                    id = call.id,
                    sequence = sequence,
                    timestampMs = timestampMs,
                    status = execState,
                    nativeEventId = item.id.ifBlank { null },
                    title = call.command,
                    steps = planSteps,
                    markdownSummary = t.planExplanation.orEmpty()
                )
            }
            else -> StructuredBlock.ToolExecution(
                id = call.id,
                sequence = sequence,
                timestampMs = timestampMs,
                status = execState,
                nativeEventId = item.id.ifBlank { null },
                toolCallId = call.id,
                toolCall = call,
                category = call.toolType.toSemanticCategory(call.name, call.command),
                argumentsSummary = call.command,
                argumentsRaw = when (item.type) {
                    "mcpToolCall", "dynamicToolCall" -> item.json["arguments"]?.toString()?.take(4000)
                    else -> item.json.toString()
                },
                targetObject = extractTargetObject(item, call)
            )
        }
    }

    private fun extractTargetObject(item: Item, call: ToolCall): String? = when (item.type) {
        "commandExecution" -> call.command.take(64).ifBlank { null }
        "fileChange" -> item.json.a("changes").orEmpty().firstOrNull()?.obj().str("path")?.substringAfterLast('/')
        "mcpToolCall" -> item.progressMessage?.takeIf { it.isNotBlank() }?.take(80)
            ?: item.json.str("tool") ?: item.json.str("server")
        "webSearch" -> call.command.take(64).ifBlank { null }
        "imageView" -> item.json.str("path")?.substringAfterLast('/')
        else -> call.command.take(64).ifBlank { null }
    }

    // ------------------------------------------------------------------ unified snapshots

    fun buildRunSnapshot(
        conversationId: String,
        awaiting: Set<String> = emptySet(),
        question: Question? = null,
        notice: String? = null
    ): AgentRunSnapshot {
        val now = System.currentTimeMillis()
        val activeTurn = turns.values.lastOrNull { it.status == "inProgress" }
        val targetTurn = activeTurn ?: turns.values.lastOrNull()
        val counts = LinkedHashMap<ToolSemanticCategory, Int>()
        var activeSubagents = 0
        if (targetTurn != null) {
            val turnRunning = targetTurn.status == "inProgress"
            for (item in targetTurn.items.values) {
                if (item.type in NON_ACTION_TYPES) continue
                val call = toolCall(item, targetTurn, awaiting, turnRunning) ?: continue
                val cat = call.toolType.toSemanticCategory(call.name, call.command)
                counts[cat] = (counts[cat] ?: 0) + 1
                if (turnRunning && (item.type == "collabAgentToolCall" || item.type == "subAgentActivity") &&
                    (item.json.str("status") == "inProgress" || item.streaming)
                ) {
                    activeSubagents++
                }
            }
        }
        val opCounts = counts.entries.map { OperationSummaryCount(it.key, it.value) }
        val planList = targetTurn?.plan
        val totalSteps = planList?.size
        val completedSteps = planList?.count { it.second == "completed" } ?: 0

        var targetObject: String? = null
        var customLabel: String? = null
        val activeHookLabel = activeHooks.values.lastOrNull()
        val activeReviewNotice = activeAutoApprovalReviews.values.lastOrNull()
        val bufferingNotice = safetyBuffering?.takeIf { it.showBufferingUi }?.let { formatSafetyBufferingNotice(it) }
        val effectiveNotice = notice?.takeIf { it.isNotBlank() }
            ?: authRecoveryMessage
            ?: activeReviewNotice
            ?: bufferingNotice

        val phase = when {
            isCompacting -> AgentRunPhase.COMPACTING
            authRecoveryMessage != null -> AgentRunPhase.RECONNECTING
            question?.isBlocking == true && (activeTurn == null || question.turnId == activeTurn.id) -> AgentRunPhase.WAITING_INPUT
            awaiting.isNotEmpty() -> AgentRunPhase.WAITING_APPROVAL
            activeReviewNotice != null -> {
                customLabel = "自动安全审查中"
                AgentRunPhase.WAITING_APPROVAL
            }
            !notice.isNullOrBlank() && notice.startsWith("Reconnecting", ignoreCase = true) -> AgentRunPhase.RECONNECTING
            activeHookLabel != null -> {
                customLabel = "执行 Hook：$activeHookLabel"
                targetObject = activeHookLabel
                AgentRunPhase.RUNNING_COMMAND
            }
            awaitingStart -> AgentRunPhase.WAITING_MODEL
            activeTurn != null -> {
                val lastItem = activeTurn.items.values.lastOrNull { it.type != "userMessage" }
                when (lastItem?.type) {
                    "reasoning" -> AgentRunPhase.THINKING
                    "agentMessage", "plan" -> AgentRunPhase.GENERATING
                    "sleep" -> {
                        if (lastItem.streaming || activeTurn.status == "inProgress") {
                            customLabel = "等待中"
                        }
                        AgentRunPhase.WAITING_MODEL
                    }
                    null -> AgentRunPhase.WAITING_MODEL
                    else -> {
                        val call = toolCall(lastItem, activeTurn, awaiting, true)
                        if (call != null) {
                            targetObject = extractTargetObject(lastItem, call)
                            AgentRunPhase.fromToolCategory(call.toolType.toSemanticCategory(call.name, call.command))
                        } else {
                            AgentRunPhase.WAITING_MODEL
                        }
                    }
                }
            }
            targetTurn == null -> AgentRunPhase.IDLE
            targetTurn.error != null || targetTurn.status == "failed" -> AgentRunPhase.FAILED
            targetTurn.status == "interrupted" -> AgentRunPhase.INTERRUPTED
            targetTurn.status == "completed" -> AgentRunPhase.COMPLETED
            else -> AgentRunPhase.IDLE
        }
        if (customLabel == null && bufferingNotice != null && phase.isActive) {
            customLabel = "安全缓冲检查中"
        }

        return AgentRunSnapshot(
            conversationId = conversationId,
            agent = AgentKind.CODEX,
            phase = phase,
            label = customLabel ?: phase.defaultLabel(),
            targetObject = targetObject,
            startedAtMs = activeTurn?.startedAt ?: targetTurn?.startedAt,
            updatedAtMs = now,
            completedSteps = completedSteps,
            totalSteps = totalSteps,
            activeSubagentCount = activeSubagents,
            operationCounts = opCounts,
            notice = effectiveNotice
        )
    }

    private fun formatSafetyBufferingNotice(sb: SafetyBufferingState): String {
        val parts = mutableListOf("正在进行安全缓冲检查")
        if (sb.reasons.isNotEmpty()) parts.add(sb.reasons.joinToString("、"))
        if (!sb.fasterModel.isNullOrBlank()) parts.add("可切换更快模型：${sb.fasterModel}")
        return parts.joinToString(" · ")
    }

    fun buildContextWindowState(): ContextWindowState {
        val current = lastContextTokens?.let { MetricValue.lastKnown(it, lastContextUpdatedAtMs) } ?: MetricValue.unknown()
        val maxCtx = modelContextWindow?.let { MetricValue.exact(it, lastContextUpdatedAtMs) } ?: MetricValue.unknown()
        val itemCompactions = turns.values.sumOf { t -> t.items.values.count { it.type == "contextCompaction" } }
        val count = maxOf(compactionRecords.size, itemCompactions)
        val activeModel = turns.values.lastOrNull { it.model != null }?.model ?: model
        return ContextWindowState(
            currentTokens = current,
            maxContextTokens = maxCtx,
            isCompacting = isCompacting,
            compactionCount = count,
            lastCompaction = compactionRecords.lastOrNull(),
            modelId = activeModel,
            updatedAtMs = maxOf(lastContextUpdatedAtMs, compactionRecords.lastOrNull()?.timestampMs ?: 0L)
        )
    }

    // Token totals change on native usage/history events, not text deltas.
    private var cachedUsageSummary: SessionUsageSummary? = null

    fun buildSessionUsageSummary(conversationId: String): SessionUsageSummary {
        cachedUsageSummary?.takeIf { it.conversationId == conversationId }?.let { return it }
        val usage = SessionUsageAccumulator(sessionTotalUpdatedAtMs)
        for (t in turns.values) {
            val tu = t.turnUsage
            val legacy = t.usage
            if (tu != null) {
                usage.add(
                    tu.modelId ?: t.model ?: model ?: "unknown",
                    tu.inputTokens.toLong(), tu.outputTokens.toLong(), tu.reasoningTokens.toLong(),
                    tu.cacheReadTokens.toLong(), tu.cacheWriteTokens.toLong(), tu.requestCount.coerceAtLeast(1),
                    t.durationMs ?: tu.durationMs, tu.costUsd, tu.updatedAtMs,
                )
            } else if (legacy != null && legacy.totalTokens > 0) {
                usage.add(
                    legacy.model ?: t.model ?: model ?: "unknown",
                    legacy.promptTokens.toLong(), legacy.outputTokens.toLong(), legacy.reasoningTokens.toLong(),
                    legacy.cachedTokens.toLong(), legacy.cacheCreationTokens.toLong(), legacy.requestCount.coerceAtLeast(1),
                    t.durationMs ?: legacy.durationMs, legacy.costUsd,
                )
            }
        }

        // Codex cumulative thread totals may cover earlier turns without usage metadata.
        sessionTotalUsage?.let { tot ->
            val totInput = tot.long("inputTokens") ?: 0L
            val totCached = tot.long("cachedInputTokens") ?: 0L
            val totCacheWrite = tot.long("cacheWriteInputTokens") ?: 0L
            val totRawOutput = tot.long("outputTokens") ?: 0L
            val totReasoning = tot.long("reasoningOutputTokens") ?: 0L
            val totVisibleOutput = if (totRawOutput >= totReasoning && totReasoning > 0) totRawOutput - totReasoning else totRawOutput
            val totUncached = (totInput - totCached).coerceAtLeast(0L)
            usage.preferLargerTotals(totUncached, totVisibleOutput, totReasoning, totCached, totCacheWrite)
        }
        return usage.summary(conversationId, compactionRecords).also { cachedUsageSummary = it }
    }

    private fun toolCall(item: Item, t: Turn, awaiting: Set<String>, turnRunning: Boolean): ToolCall? {
        val j = item.json
        val pendingApproval = item.id in awaiting
        val duration = j.long("durationMs") ?: item.startedAt?.let { s -> item.completedAt?.let { e -> (e - s).coerceAtLeast(0) } }
        fun status(raw: String?, ok: Boolean = true): String = when {
            pendingApproval -> "PENDING_APPROVAL"
            raw == "inProgress" -> if (turnRunning) "RUNNING" else "TERMINATED"
            raw == "declined" -> "REJECTED"
            raw == "failed" -> "FAILED"
            raw == "completed" -> if (ok) "SUCCESS" else "FAILED"
            else -> if (turnRunning) "RUNNING" else "SUCCESS"
        }
        val id = safeId(item.id)
        return when (item.type) {
            "commandExecution" -> {
                val actions = j.a("commandActions").orEmpty().mapNotNull { it.obj() }
                val single = actions.singleOrNull()
                val type = when (single?.str("type")) {
                    "read" -> ToolType.VIEW_FILE
                    "listFiles" -> ToolType.LIST_DIR
                    "search" -> ToolType.GREP_SEARCH
                    else -> ToolType.BASH
                }
                val command = actions.mapNotNull { it.str("command") }.joinToString(" && ").ifBlank { unwrapShell(j.str("command").orEmpty()) }
                val exit = j.long("exitCode")?.toInt()
                ToolCall(id = id, name = "shell", toolType = type, command = command,
                    status = status(j.str("status"), ok = exit == null || exit == 0),
                    output = item.output.toString(), exitCode = exit, durationMs = duration, interactionType = "codex",
                    inputRaw = j.str("command"), filePaths = actions.filter { it.str("type") == "read" }.mapNotNull { it.str("path")?.takeIf { path -> path.isNotBlank() } })
            }
            "fileChange" -> {
                val changes = j.a("changes").orEmpty().mapNotNull { it.obj() }
                ToolCall(id = id, name = "apply_patch", toolType = ToolType.EDIT_FILE,
                    command = changes.mapNotNull { it.str("path")?.substringAfterLast('/') }.distinct().joinToString(", ").ifBlank { "编辑文件" },
                    status = status(j.str("status")), output = changes.joinToString("\n") { diffOf(it) },
                    durationMs = duration, interactionType = "codex", filePaths = changes.mapNotNull { it.str("path")?.takeIf { path -> path.isNotBlank() } })
            }
            "mcpToolCall" -> {
                val result = j.o("result")
                val err = j.o("error").str("message")
                val text = result.a("content").orEmpty().mapNotNull { c -> c.obj()?.takeIf { it.str("type") == "text" }?.str("text") }.joinToString("\n")
                val progressOut = item.output.toString().ifBlank { null }
                ToolCall(id = id, name = "${j.str("server").orEmpty()}_${j.str("tool").orEmpty()}", toolType = ToolType.MCP,
                    command = "${j.str("server").orEmpty()} · ${j.str("tool").orEmpty()}",
                    status = status(j.str("status"), ok = err == null), output = listOfNotNull(text.ifBlank { progressOut }, err).joinToString("\n"),
                    durationMs = duration, interactionType = "codex", inputRaw = j["arguments"]?.toString())
            }
            "dynamicToolCall" -> {
                val contentText = j.a("contentItems").orEmpty().mapNotNull { el ->
                    val o = el.obj() ?: return@mapNotNull null
                    when (o.str("type")) {
                        "inputText", "text" -> o.str("text")
                        "inputImage" -> o.str("imageUrl")?.let { "[image: $it]" }
                        "inputAudio" -> o.str("audioUrl")?.let { "[audio: $it]" }
                        else -> o.str("text")
                    }
                }.joinToString("\n")
                ToolCall(id = id, name = j.str("tool") ?: "tool", toolType = ToolType.UNKNOWN,
                    command = j.str("tool").orEmpty(), status = status(j.str("status"), ok = j["success"]?.toString() != "false"),
                    output = contentText, durationMs = duration, interactionType = "codex", inputRaw = j["arguments"]?.toString())
            }
            "webSearch" -> ToolCall(id = id, name = "web_search", toolType = ToolType.SEARCH_WEB,
                command = j.str("query")?.ifBlank { null } ?: j.o("action").str("query") ?: j.o("action").str("url") ?: "网页搜索",
                status = if (turnRunning && item.streaming) "RUNNING" else "SUCCESS", interactionType = "codex")
            "imageView" -> ToolCall(id = id, name = "view_image", toolType = ToolType.VIEW_FILE,
                command = j.str("path")?.substringAfterLast('/') ?: "图片", status = "SUCCESS", interactionType = "codex",
                filePaths = listOfNotNull(j.str("path")?.takeIf(String::isNotBlank)))
            "imageGeneration" -> ToolCall(id = id, name = "image_generation", toolType = ToolType.GENERATE_IMAGE,
                command = j.str("revisedPrompt") ?: "生成图片",
                status = if (j.o("failure") != null) "FAILED" else status(j.str("status")),
                output = j.str("savedPath").orEmpty(), interactionType = "codex")
            "subAgentActivity" -> {
                val childId = j.str("agentThreadId")
                val lifecycle = if (childId == null) j.str("kind") else t.items.values.lastOrNull {
                    it.type == "subAgentActivity" && it.json.str("agentThreadId") == childId
                }?.json?.str("kind") ?: j.str("kind")
                val childStatus = when (lifecycle) {
                    "started", "interacted" -> "RUNNING"
                    "completed" -> "SUCCESS"
                    "interrupted" -> "CANCELED"
                    else -> "UNKNOWN"
                }
                ToolCall(id = id, name = "subagent", toolType = ToolType.UNKNOWN,
                    command = j.str("agentPath").orEmpty(), status = childStatus, interactionType = "codex")
            }
            "collabAgentToolCall" -> ToolCall(id = id, name = "subagent", toolType = ToolType.UNKNOWN,
                command = j.str("prompt")?.take(80) ?: j.str("agentPath") ?: "子智能体", status = status(j.str("status")),
                interactionType = "codex")
            PLAN_TYPE -> {
                val plan = t.plan ?: return null
                val done = plan.count { it.second == "completed" }
                ToolCall(id = id, name = "update_plan", toolType = ToolType.UNKNOWN, command = "计划（$done/${plan.size}）",
                    status = if (turnRunning && done < plan.size) "RUNNING" else "SUCCESS",
                    output = plan.joinToString("\n") { (step, st) -> "${when (st) { "completed" -> "☑"; "inProgress" -> "◐"; else -> "☐" }} $step" },
                    interactionType = "codex")
            }
            else -> null
        }
    }

    private fun questionnaireOf(q: Question): ChoiceQuestionnaire? {
        val questions = q.questions.mapNotNull { o ->
            val qid = o.str("id") ?: return@mapNotNull null
            val opts = o.a("options").orEmpty().mapNotNull { it.obj() }
            ChoiceQuestion(
                id = qid,
                prompt = o.str("question") ?: o.str("header") ?: qid,
                description = o.str("header")?.takeIf { it != o.str("question") },
                options = opts.mapNotNull { op -> op.str("label")?.let { ChoiceOption(id = it, label = it, description = op.str("description")) } } +
                    if (opts.isNotEmpty() && o["isOther"]?.toString() == "true" &&
                        opts.none { it.str("label") == "None of the above" })
                        listOf(ChoiceOption(id = "None of the above", label = "None of the above"))
                    else emptyList(),
                allowCustomAnswer = opts.isEmpty(),
                allowEmpty = true,
                isSecret = o["isSecret"]?.toString() == "true",
                allowOptionNotes = true
            )
        }
        if (questions.isEmpty()) return null
        return ChoiceQuestionnaire(title = "Codex 有问题要问", questions = questions, allowCustomNote = false,
            isBlocking = q.isBlocking, description = if (q.isBlocking) null else "非阻塞问答，Codex 可继续执行任务。")
    }

    companion object {
        private const val MAX_OUTPUT = 200_000
        private const val PLAN_TYPE = "__plan"
        private val NON_ACTION_TYPES = setOf(
            "userMessage", "contextCompaction", "hookPrompt", "functionCallOutput", "sleep",
            "agentMessage", "plan", "reasoning", "enteredReviewMode", "exitedReviewMode"
        )
        private val USAGE_KEYS = listOf("totalTokens", "inputTokens", "cachedInputTokens", "cacheWriteInputTokens", "outputTokens", "reasoningOutputTokens")
        /** Ids as the chat renderer's markers accept them. */
        fun safeId(raw: String): String = ai.antigem.data.agent.safeTranscriptId(raw)

        fun questionToolId(key: String) = "codexq_" + safeId(key)

        private fun planKey(turnId: String) = "plan_$turnId"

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
                else -> diff.lines().filterNot { it.startsWith("--- ") || it.startsWith("+++ ") || it.startsWith("diff --git") || it.startsWith("index ") }
                    .joinToString("\n").trimEnd('\n')
            }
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

private fun parseUnifiedDiffEntries(diffText: String): List<FileDiffEntry> {
    val rawLines = diffText.lines()
    val sections = mutableListOf<MutableList<String>>()
    for (line in rawLines) {
        if (line.startsWith("diff --git ")) {
            sections.add(mutableListOf(line))
        } else if (sections.isNotEmpty()) {
            sections.last().add(line)
        } else if (line.startsWith("--- ") && sections.isEmpty()) {
            sections.add(mutableListOf(line))
        }
    }
    if (sections.isEmpty()) return emptyList()
    return sections.mapNotNull { sec ->
        val text = sec.joinToString("\n").trimEnd()
        if (text.isBlank()) return@mapNotNull null
        val gitHeader = sec.firstOrNull { it.startsWith("diff --git ") }
        val plusLine = sec.firstOrNull { it.startsWith("+++ ") }?.removePrefix("+++ ")?.trim()
        val minusLine = sec.firstOrNull { it.startsWith("--- ") }?.removePrefix("--- ")?.trim()
        val rawPath = when {
            !plusLine.isNullOrBlank() && plusLine != "/dev/null" -> plusLine.removePrefix("b/")
            !minusLine.isNullOrBlank() && minusLine != "/dev/null" -> minusLine.removePrefix("a/")
            gitHeader != null -> gitHeader.removePrefix("diff --git ").substringAfter(" b/", "").ifBlank {
                gitHeader.removePrefix("diff --git ").substringAfter(" ", "").removePrefix("b/")
            }
            else -> ""
        }.trim().trim('"')
        if (rawPath.isBlank()) return@mapNotNull null
        val changeType = when {
            sec.any { it.startsWith("new file mode") } || minusLine == "/dev/null" -> "add"
            sec.any { it.startsWith("deleted file mode") } || plusLine == "/dev/null" -> "delete"
            sec.any { it.startsWith("rename from ") || it.startsWith("rename to ") } -> "rename"
            else -> "modify"
        }
        val added = sec.count { it.startsWith("+") && !it.startsWith("+++") }
        val removed = sec.count { it.startsWith("-") && !it.startsWith("---") }
        FileDiffEntry(
            path = rawPath,
            changeType = changeType,
            addedLines = added.takeIf { it > 0 || text.isNotEmpty() },
            removedLines = removed.takeIf { it > 0 || text.isNotEmpty() },
            diffPreview = text
        )
    }
}
