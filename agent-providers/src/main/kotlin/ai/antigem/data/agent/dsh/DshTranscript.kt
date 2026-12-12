package ai.antigem.data.agent.dsh

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ContextCompactionRecord
import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.PlanStepItem
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.domain.model.QueuedMessage
import ai.antigem.domain.model.QueuedMessageDelivery
import ai.antigem.domain.model.TokenUsage
import ai.antigem.domain.model.ToolCall
import ai.antigem.domain.model.ToolType
import ai.antigem.protocol.dsh.DshActionCard
import ai.antigem.protocol.dsh.DshAgentTeamState
import ai.antigem.protocol.dsh.DshExtensionsProtocol
import ai.antigem.protocol.dsh.DshGoalState
import ai.antigem.protocol.dsh.DshProtocol
import ai.antigem.protocol.dsh.DshToolTimingRow
import ai.antigem.protocol.dsh.DshTrajectoryKind
import ai.antigem.protocol.dsh.DshTrajectoryRecord
import ai.antigem.protocol.dsh.DshTrajectorySnapshot
import ai.antigem.protocol.dsh.DshTurnLedgerRow
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.util.TreeMap

/**
 * Folds official `@deepseek-ai/dsh` `session/follow` frames (`snapshot`, `event`,
 * `assistant-stream`) into Agclio's [ChatMessage] list, [QueuedMessage] inbox,
 * session presets, and [AgentRunPhase].
 */
class DshTranscript(
    private val conversationId: String,
    private val sessionCwd: String? = null,
    private val resolveCachedImagePath: (String) -> String? = { null }
) {
    data class RemoteImageRef(
        val attachmentId: String,
        val mediaType: String?,
        val name: String?
    )
    private val durableEvents = TreeMap<Int, JsonObject>()
    private var cursorSeq: Int = -1
    private var draftAttemptId: String? = null
    private val draftText = StringBuilder()
    private val draftReasoning = StringBuilder()
    private val draftToolCalls = LinkedHashMap<String, MutableToolDraft>()
    private val inbox = linkedMapOf(
        "next-step" to mutableListOf<JsonObject>(),
        "next-turn" to mutableListOf<JsonObject>()
    )
    private var running = false
    private var title: String? = null
    private var permissionPreset: String? = null
    private var agentPreset: String? = null
    private var planModeActive: Boolean = false
    private var snapshotTodos: List<PlanStepItem> = emptyList()
    private val actionCardProposals = LinkedHashMap<String, DshActionCard>()
    private val actionCardDecisions = HashMap<String, String>()
    private var goalState: DshGoalState? = null
    private var agentTeamState: DshAgentTeamState? = null
    private val attemptStartTimes = HashMap<String, Long>()
    private val attemptFirstTokenTimes = HashMap<String, Long>()
    private var turnStartedAtMs: Long? = null
    private var terminalPhase: AgentRunPhase = AgentRunPhase.IDLE
    private var contextWindowTokens: Int? = null
    private var contextPressureTokens: Int? = null
    private var contextProjectedTokens: Int? = null
    private var autoCompactionThreshold: Int? = null
    private var compacting: Boolean = false
    private var compactionCount: Int = 0
    private var lastCompactionRecord: ContextCompactionRecord? = null

    private data class MutableToolDraft(
        val callId: String,
        var name: String,
        val args: StringBuilder = StringBuilder()
    )

    internal var lastCompletedTurnAssistantId: String? = null
        private set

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
    fun applyFollowFrame(frame: JsonElement) {
        val obj = frame as? JsonObject ?: return
        when (obj.str("type")) {
            "snapshot" -> applySnapshot(obj)
            "event" -> recordDurableEvent((obj["event"] as? JsonObject) ?: obj)
            "assistant-stream" -> applyAssistantStream(obj)
        }
    }

    private fun applySnapshot(snapshot: JsonObject) {
        durableEvents.clear()
        clearDraft()
        autoCompactionThreshold = null
        compacting = false
        compactionCount = 0
        lastCompactionRecord = null
        cursorSeq = snapshot.int("cursor") ?: -1
        val rawProjections = snapshot["projections"] as? JsonObject
        val values = (rawProjections?.get("values") as? JsonObject) ?: rawProjections
        values?.str("title")?.takeIf { it.isNotBlank() }?.let { title = it }
        values?.str("agentPreset")?.takeIf { it.isNotBlank() }?.let { agentPreset = it }
        permissionPreset = (values?.get("permissions") as? JsonObject)?.str("currentValue")?.takeIf { it.isNotBlank() }
        (values?.get("plan") as? JsonObject)?.let { planObj ->
            val active = planObj.bool("active") == true
            val pending = planObj.bool("pending") == true
            planModeActive = if (pending) !active else active
        }
        snapshotTodos = parseTodoItems(values?.get("todos") as? JsonArray)
        applyActionCardsProjection(values?.get("actionCards") as? JsonObject)
        goalState = DshExtensionsProtocol.decodeGoalState(values?.get("goal"))
        agentTeamState = DshExtensionsProtocol.decodeAgentTeamState(values?.get("agentTeam"))
        applyInboxProjection(values?.get("inbox") as? JsonObject)
        applyContextPressureProjection(values?.get("contextPressure") as? JsonObject)

        val historyRecords = (snapshot["records"] as? JsonArray) ?: (snapshot["events"] as? JsonArray)
        historyRecords?.forEach { el ->
            val recObj = el as? JsonObject ?: return@forEach
            val eventObj = (recObj["event"] as? JsonObject) ?: recObj
            recordDurableEvent(eventObj, fromSnapshot = true)
        }
        val activeAttempt = (snapshot["assistantStream"] as? JsonObject)?.get("activeAttempt") as? JsonObject
        if (activeAttempt != null) {
            running = true
            terminalPhase = AgentRunPhase.IDLE
            draftAttemptId = activeAttempt.str("attemptId")
            (activeAttempt["stream"] as? JsonArray)?.forEach { el ->
                val rec = el as? JsonObject ?: return@forEach
                applyCompactAssistantStreamRecord(rec)
            }
        }
        val runningBool = rawProjections?.bool("running")
            ?: values?.bool("running")
            ?: (snapshot["header"] as? JsonObject)?.bool("running")
        if (runningBool != null) {
            running = runningBool
        }
        if (!running) terminalPhase = AgentRunPhase.IDLE
    }

    private fun applyContextPressureProjection(obj: JsonObject?) {
        if (obj == null) return
        obj.int("contextWindow")?.takeIf { it > 0 }?.let { contextWindowTokens = it }
        obj.int("pressureTokens")?.takeIf { it >= 0 }?.let { contextPressureTokens = it }
        obj.int("projectedTokens")?.takeIf { it >= 0 }?.let { contextProjectedTokens = it }
        val threshold = obj.int("compactionThresholdTokens")
            ?: obj.int("autoCompactionThresholdTokens")
            ?: obj.int("thresholdTokens")
            ?: obj.int("threshold")
        threshold?.takeIf { it > 0 }?.let { autoCompactionThreshold = it }
        (obj.bool("compacting") ?: obj.bool("isCompacting"))?.let { compacting = it }
    }

    private fun applyInboxProjection(inboxObj: JsonObject?) {
        inbox["next-step"] = mutableListOf()
        inbox["next-turn"] = mutableListOf()
        if (inboxObj == null) return
        for (target in listOf("next-step", "next-turn")) {
            val arr = inboxObj[target] as? JsonArray ?: continue
            val list = inbox.getOrPut(target) { mutableListOf() }
            for (item in arr) {
                (item as? JsonObject)?.let(list::add)
            }
        }
    }

    private fun recordDurableEvent(event: JsonObject, fromSnapshot: Boolean = false) {
        val seq = event.int("seq") ?: ((if (durableEvents.isEmpty()) 0 else durableEvents.lastKey()) + 1)
        val isNewEvent = fromSnapshot || seq !in durableEvents
        val fresh = !fromSnapshot && seq > cursorSeq
        durableEvents[seq] = event
        if (fresh) cursorSeq = seq

        val data = (event["data"] as? JsonObject) ?: event
        when (event.str("type")) {
            "request/context" -> {
                data.int("contextWindow")?.takeIf { it > 0 }?.let { contextWindowTokens = it }
            }
            "turn/start" -> {
                running = true
                terminalPhase = AgentRunPhase.IDLE
                turnStartedAtMs = event.long("timestamp") ?: System.currentTimeMillis()
            }
            "context/compacting", "compaction/start", "compaction/started", "session/compacting" -> {
                compacting = true
            }
            "context/compacted", "compaction/applied", "session/compacted" -> {
                compacting = false
                if (isNewEvent) compactionCount += 1
                val beforeTokens = data.int("beforeTokens")
                    ?: data.int("tokensBefore")
                    ?: data.int("previousTokens")
                    ?: contextOccupancyTokens
                val afterTokens = data.int("afterTokens")
                    ?: data.int("tokensAfter")
                    ?: data.int("newTokens")
                    ?: data.int("remainingTokens")
                if (afterTokens != null && afterTokens >= 0) {
                    contextProjectedTokens = afterTokens
                }
                val ts = event.long("timestamp") ?: event.long("time") ?: System.currentTimeMillis()
                lastCompactionRecord = ContextCompactionRecord(
                    timestampMs = ts,
                    beforeTokens = beforeTokens,
                    afterTokens = afterTokens,
                    summary = data.str("summary")?.trim().orEmpty()
                )
            }
            "compaction/failed", "compaction/error", "compaction/cancelled", "compaction/canceled", "context/compaction-failed" -> {
                compacting = false
            }
            "turn/end" -> {
                running = false
                compacting = false
                val status = event.str("status")?.lowercase()
                terminalPhase = when {
                    event["error"] != null || event["failure"] != null || status == "error" || status == "failed" -> AgentRunPhase.FAILED
                    status == "cancelled" || status == "canceled" -> AgentRunPhase.CANCELED
                    status == "interrupted" || status == "aborted" -> AgentRunPhase.INTERRUPTED
                    else -> AgentRunPhase.COMPLETED
                }
                clearDraft()
            }
            "assistant/message" -> clearDraft()
            "session/title" -> (data.str("title") ?: event.str("title"))?.takeIf { it.isNotBlank() }?.let { title = it }
            "agent/inbox/spliced" -> if (fresh) applyInboxSplice(data)
            "permission/preset" -> {
                val preset = data.str("preset") ?: event.str("preset")
                if (!preset.isNullOrBlank()) permissionPreset = preset
            }
            "approval/policy" -> {
                val preset = data.str("preset") ?: data.str("currentValue")
                if (!preset.isNullOrBlank()) permissionPreset = preset
            }
            "plan-mode/entered", "plan/enter" -> planModeActive = true
            "plan-mode/exited", "plan/exit" -> planModeActive = false
            "plan-mode/changed", "plan/state" -> {
                val active = data.bool("active")
                val pending = data.bool("pending") == true
                if (active != null) planModeActive = if (pending) !active else active
            }
            "todo/write" -> {
                val parsed = parseTodoItems(data["todos"] as? JsonArray)
                snapshotTodos = parsed
            }
            "action-cards/decision" -> {
                val cid = data.str("cardId")
                val phase = data.str("phase")
                if (!cid.isNullOrBlank() && !phase.isNullOrBlank()) {
                    actionCardDecisions[cid] = phase
                }
            }
        }
    }

    private fun applyInboxSplice(data: JsonObject) {
        val target = data.str("target") ?: return
        val list = inbox.getOrPut(target) { mutableListOf() }
        val start = (data.int("start") ?: 0).coerceIn(0, list.size)
        val removed = (data.int("removedCount") ?: 0).coerceAtLeast(0)
        val end = (start + removed).coerceIn(start, list.size)
        if (end > start) {
            list.subList(start, end).clear()
        }
        val inserted = (data["inserted"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        if (inserted.isNotEmpty()) {
            list.addAll(start, inserted)
        }
    }

    private fun applyCompactAssistantStreamRecord(record: JsonObject) {
        when (record.str("type")) {
            "text-chunks" -> (record["texts"] as? JsonArray)?.forEach { el ->
                (el as? JsonPrimitive)?.contentOrNull?.let(draftText::append)
            }
            "reasoning-chunks" -> (record["texts"] as? JsonArray)?.forEach { el ->
                (el as? JsonPrimitive)?.contentOrNull?.let(draftReasoning::append)
            }
            "tool-call-chunks" -> {
                val callId = record.str("id") ?: record.str("callId") ?: record.int("index")?.let { "idx-$it" } ?: return
                val name = record.str("name") ?: "tool"
                val entry = draftToolCalls.getOrPut(callId) { MutableToolDraft(callId, name) }
                if (name.isNotBlank() && entry.name == "tool") entry.name = name
                (record["args"] as? JsonArray)?.forEach { el ->
                    (el as? JsonPrimitive)?.contentOrNull?.let(entry.args::append)
                }
            }
            "chunk" -> {
                val chunk = record["chunk"] as? JsonObject ?: return
                applyAssistantChunk(chunk)
            }
        }
    }

    private fun applyAssistantStream(frame: JsonObject) {
        val inner = (frame["frame"] as? JsonObject) ?: frame
        val innerType = inner.str("type")
        val attemptId = inner.str("attemptId") ?: frame.str("attemptId")
        val frameTime = inner.long("time") ?: inner.long("timestamp")
            ?: frame.long("time") ?: frame.long("timestamp") ?: System.currentTimeMillis()
        when (innerType) {
            "start" -> {
                if (!running) {
                    turnStartedAtMs = frameTime
                    terminalPhase = AgentRunPhase.IDLE
                }
                running = true
                clearDraft()
                draftAttemptId = attemptId
                if (attemptId != null) attemptStartTimes.putIfAbsent(attemptId, frameTime)
                return
            }
            "end" -> {
                val outcomeKind = (inner["outcome"] as? JsonObject)?.str("kind")
                if (outcomeKind == "abandoned") {
                    clearDraft()
                }
                return
            }
        }
        if (!running) {
            turnStartedAtMs = frameTime
            terminalPhase = AgentRunPhase.IDLE
        }
        running = true
        if (attemptId != null && attemptId != draftAttemptId) {
            clearDraft()
            draftAttemptId = attemptId
            attemptStartTimes.putIfAbsent(attemptId, frameTime)
        }
        val chunk = (inner["chunk"] as? JsonObject) ?: inner
        if (attemptId != null && attemptId !in attemptFirstTokenTimes) {
            val isVisibleDelta = when (chunk.str("type")) {
                "text-delta", "reasoning-delta" -> !(chunk.str("delta") ?: chunk.str("text")).isNullOrEmpty()
                "tool-call-delta" -> !(chunk.str("argumentsDelta") ?: chunk.str("delta")).isNullOrEmpty() || !chunk.str("name").isNullOrBlank()
                else -> false
            }
            if (isVisibleDelta) attemptFirstTokenTimes[attemptId] = frameTime
        }
        applyAssistantChunk(chunk)
    }

    private fun applyAssistantChunk(chunk: JsonObject) {
        when (chunk.str("type")) {
            "text-delta" -> (chunk.str("delta") ?: chunk.str("text"))?.let(draftText::append)
            "reasoning-delta" -> (chunk.str("delta") ?: chunk.str("text"))?.let(draftReasoning::append)
            "tool-call-delta" -> {
                val callId = chunk.str("callId") ?: chunk.str("id") ?: chunk.int("index")?.let { "idx-$it" } ?: return
                val name = chunk.str("name") ?: "tool"
                val delta = chunk.str("argumentsDelta") ?: chunk.str("delta") ?: ""
                val entry = draftToolCalls.getOrPut(callId) { MutableToolDraft(callId, name) }
                if (name.isNotBlank() && entry.name == "tool") entry.name = name
                entry.args.append(delta)
            }
            "block-start" -> {
                if (chunk.str("blockType") == "tool-call") {
                    val callId = chunk.str("callId") ?: chunk.str("id") ?: chunk.int("index")?.let { "idx-$it" } ?: return
                    val name = chunk.str("name") ?: "tool"
                    draftToolCalls.getOrPut(callId) { MutableToolDraft(callId, name) }
                }
            }
        }
    }

    fun markInterrupted() {
        running = false
        compacting = false
        terminalPhase = AgentRunPhase.INTERRUPTED
        clearDraft()
    }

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
    ): AgentRunSnapshot {
        val activeTool = activeToolName()
        val phase = when {
            hasPendingApproval -> AgentRunPhase.WAITING_APPROVAL
            hasPendingQuestion -> AgentRunPhase.WAITING_INPUT
            compacting || isCompactingOverride -> AgentRunPhase.COMPACTING
            !running -> terminalPhase
            activeTool != null -> when (classifyToolType(activeTool)) {
                ToolType.MCP -> AgentRunPhase.CALLING_MCP
                ToolType.VIEW_FILE, ToolType.LIST_DIR -> AgentRunPhase.READING
                ToolType.GREP_SEARCH, ToolType.FIND -> AgentRunPhase.SEARCHING
                ToolType.EDIT_FILE -> AgentRunPhase.EDITING
                else -> AgentRunPhase.RUNNING_COMMAND
            }
            draftReasoning.isNotEmpty() && draftText.isEmpty() -> AgentRunPhase.THINKING
            draftText.isNotEmpty() -> AgentRunPhase.GENERATING
            else -> AgentRunPhase.WAITING_MODEL
        }
        return AgentRunSnapshot(
            conversationId = conversationId,
            agent = AgentKind.DSH,
            phase = phase,
            targetObject = activeTool.takeIf { phase.isActive && !phase.needsAttention },
            startedAtMs = turnStartedAtMs,
            updatedAtMs = System.currentTimeMillis(),
            pendingApprovalCount = pendingApprovalCount,
            pendingInputCount = pendingInputCount
        )
    }

    private fun activeToolName(): String? {
        draftToolCalls.values.lastOrNull()?.name?.takeIf { it.isNotBlank() }?.let { return it }
        if (!running) return null
        val finishedCallIds = HashSet<String>()
        for (event in durableEvents.values) {
            if (event.str("type") == "tool/result") {
                val data = (event["data"] as? JsonObject) ?: event
                (data.str("callId") ?: data.str("id") ?: event.str("callId"))?.let(finishedCallIds::add)
            }
        }
        for (event in durableEvents.values.reversed()) {
            if (event.str("type") != "assistant/message") continue
            val data = (event["data"] as? JsonObject) ?: event
            val msgObj = (data["message"] as? JsonObject) ?: data
            val parts = (msgObj["content"] as? JsonArray) ?: (event["content"] as? JsonArray) ?: continue
            for (i in parts.lastIndex downTo 0) {
                val obj = parts[i] as? JsonObject ?: continue
                if (obj.str("type") != "tool-call") continue
                val callId = obj.str("callId") ?: obj.str("id") ?: continue
                if (callId !in finishedCallIds) {
                    return obj.str("name")?.takeIf { it.isNotBlank() } ?: "tool"
                }
            }
        }
        return null
    }

    /** Projects queued/steering inbox items into Agclio's unified [QueuedMessage] list. */
    fun queuedMessages(): List<QueuedMessage> {
        val result = ArrayList<QueuedMessage>()
        fun appendTarget(target: String, steering: Boolean) {
            val items = inbox[target] ?: return
            for ((idx, msg) in items.withIndex()) {
                val id = msg.str("id")?.takeIf { it.isNotBlank() } ?: "$target-$idx"
                val parts = msg["content"] as? JsonArray
                val text = extractPartsByType(parts, "text").trim()
                val attCount = countAttachments(parts)
                result += QueuedMessage(
                    id = id,
                    text = text.ifBlank { if (attCount > 0) "[$attCount 个附件]" else "" },
                    attachmentCount = attCount,
                    canSendNow = !steering,
                    canDelete = true,
                    isPending = false,
                    interruptsCurrentTurn = false,
                    delivery = if (steering) QueuedMessageDelivery.NEXT_MODEL_CALL else QueuedMessageDelivery.AFTER_TURN
                )
            }
        }
        appendTarget("next-step", steering = true)
        appendTarget("next-turn", steering = false)
        return result
    }

    /** Projects durable events + active streaming draft into Agclio [ChatMessage]s. */
    fun toChatMessages(): List<ChatMessage> {
        val result = ArrayList<ChatMessage>(durableEvents.size + 1)
        lastCompletedTurnAssistantId = null
        var turnStartIndex: Int? = null
        var turnStartTime: Long? = null
        fun latestAssistantIndex(): Int {
            val start = turnStartIndex ?: 0
            for (index in result.lastIndex downTo start) {
                val message = result[index]
                if (message.role == MessageRole.ASSISTANT) return index
                if (message.role == MessageRole.USER && !message.isSupplement) break
            }
            return -1
        }
        val toolResults = HashMap<String, Pair<String, Boolean>>() // callId -> (output, ok)

        for (event in durableEvents.values) {
            if (event.str("type") == "tool/result") {
                val data = (event["data"] as? JsonObject) ?: event
                val callId = data.str("callId") ?: data.str("id") ?: continue
                val ok = data["failure"] == null
                val parts = data["parts"] as? JsonArray ?: data["content"] as? JsonArray
                val text = extractPartsByType(parts, "text")
                    .ifBlank { (data["failure"] as? JsonObject)?.str("message").orEmpty() }
                toolResults[callId] = text to ok
            }
        }

        for ((seq, event) in durableEvents) {
            val type = event.str("type") ?: continue
            val data = (event["data"] as? JsonObject) ?: event
            val nativeTime = event.long("timestamp") ?: event.long("time")
            val ts = nativeTime ?: System.currentTimeMillis()
            when (type) {
                "turn/start" -> {
                    lastCompletedTurnAssistantId = null
                    turnStartIndex = result.size
                    turnStartTime = nativeTime
                }
                "user/message" -> {
                    val sourceKind = (data["source"] as? JsonObject)?.str("kind")
                    if (sourceKind != null && sourceKind != "user") continue
                    val parts = (data["content"] as? JsonArray) ?: ((data["message"] as? JsonObject)?.get("content") as? JsonArray)
                    val rawText = extractPartsByType(parts, "text")
                    val (text, refAttachments) = ai.antigem.data.files.AttachedFiles.extract(rawText, "dsh-u-$seq")
                    val attachments = extractAttachments(parts, seq) + refAttachments
                    if (text.isBlank() && attachments.isEmpty()) continue
                    result += ChatMessage(
                        id = "dsh-u-$seq",
                        conversationId = conversationId,
                        role = MessageRole.USER,
                        content = text,
                        attachments = attachments,
                        createdAt = ts,
                        sequence = seq
                    )
                }
                "assistant/message" -> {
                    val msgObj = (data["message"] as? JsonObject) ?: data
                    val contentArr = msgObj["content"] as? JsonArray
                    val rawText = extractPartsByType(contentArr, "text")
                    val msgId = msgObj.str("id")?.takeIf { it.isNotBlank() } ?: "dsh-a-$seq"
                    val (text, inlineCard) = stripActionCardFences(rawText, msgId, data.int("turn") ?: 0)
                    if (inlineCard != null && inlineCard.cardId !in actionCardProposals) {
                        actionCardProposals[inlineCard.cardId] = inlineCard
                    }
                    val reasoning = extractPartsByType(contentArr, "reasoning").takeIf { it.isNotBlank() }
                    val calls = extractToolCalls(contentArr, toolResults)
                    val subagentBlocks = extractSubagentBlocks(contentArr, toolResults, seq, ts)
                    val usage = parseUsage(data["usage"] as? JsonObject)
                    result += ChatMessage(
                        id = "dsh-a-$seq",
                        conversationId = conversationId,
                        role = MessageRole.ASSISTANT,
                        content = text,
                        thoughtText = reasoning,
                        toolCalls = calls,
                        structuredBlocks = subagentBlocks,
                        isStreaming = false,
                        tokenUsage = usage,
                        createdAt = ts,
                        modelId = data.str("model") ?: msgObj.str("model"),
                        sequence = seq
                    )
                }
                "turn/end" -> {
                    val startIndex = turnStartIndex
                    val startTime = turnStartTime
                    if (startIndex != null) {
                        val finalIndex = result.indexOfLast {
                            it.role == MessageRole.ASSISTANT && (it.content.isNotBlank() || it.structuredBlocks.isNotEmpty())
                        }
                        if (finalIndex >= startIndex) {
                            lastCompletedTurnAssistantId = result[finalIndex].id
                            if (startTime != null && nativeTime != null && nativeTime > startTime) {
                                result[finalIndex] = result[finalIndex].copy(responseDurationMs = nativeTime - startTime)
                            }
                        }
                    }
                    turnStartIndex = null
                    turnStartTime = null
                    val reason = data["reason"] as? JsonObject
                    val kind = reason?.str("kind")
                    val status = (data.str("status") ?: event.str("status"))?.lowercase()
                    val fallbackErrObj = (reason?.get("error") as? JsonObject)
                        ?: (data["error"] as? JsonObject)
                        ?: (data["failure"] as? JsonObject)
                        ?: (event["error"] as? JsonObject)
                        ?: (event["failure"] as? JsonObject)
                    val isError = kind == "error" ||
                        fallbackErrObj != null ||
                        data["error"] != null ||
                        data["failure"] != null ||
                        event["error"] != null ||
                        event["failure"] != null ||
                        status == "error" ||
                        status == "failed"
                    if (isError) {
                        val code = fallbackErrObj?.str("code")?.takeIf { it.isNotBlank() }
                        val msg = fallbackErrObj?.str("message")?.takeIf { it.isNotBlank() }
                            ?: reason?.str("message")?.takeIf { it.isNotBlank() }
                            ?: data.str("error")?.takeIf { it.isNotBlank() }
                            ?: data.str("failure")?.takeIf { it.isNotBlank() }
                            ?: event.str("error")?.takeIf { it.isNotBlank() }
                            ?: event.str("failure")?.takeIf { it.isNotBlank() }
                            ?: "本轮请求执行失败"
                        val formatted = if (code != null) "**执行失败（$code）：** $msg" else "**执行失败：** $msg"
                        result += ChatMessage(
                            id = "dsh-err-$seq",
                            conversationId = conversationId,
                            role = MessageRole.SYSTEM,
                            content = formatted,
                            structuredBlocks = listOf(StructuredBlock.ErrorDetail("dsh-err-$seq",
                                title = code?.let { "执行失败（$it）" } ?: "执行失败", userMessage = msg)),
                            createdAt = ts,
                            sequence = seq
                        )
                    } else if (kind == "max-tokens") {
                        result += ChatMessage(
                            id = "dsh-max-$seq",
                            conversationId = conversationId,
                            role = MessageRole.SYSTEM,
                            content = "本轮输出已达到最大 Token 上限。",
                            structuredBlocks = listOf(StructuredBlock.ErrorDetail("dsh-max-$seq",
                                title = "输出已中断", userMessage = "本轮输出已达到最大 Token 上限。")),
                            createdAt = ts,
                            sequence = seq
                        )
                    }
                }
                "tool-workflow/run-start", "tool-workflow/agent-start",
                "tool-workflow/agent-end", "tool-workflow/run-end" -> {
                    // Folded below into workflow blocks on assistant messages.
                }
                "deliverables/presented" -> {
                    val files = (data["files"] as? JsonArray).orEmpty().mapIndexedNotNull { idx, el ->
                        val fObj = el as? JsonObject ?: return@mapIndexedNotNull null
                        val rawPath = fObj.str("path")?.trim()?.takeIf { it.isNotBlank() } ?: return@mapIndexedNotNull null
                        val resolvedPath = if (rawPath.startsWith("/") || sessionCwd.isNullOrBlank()) rawPath
                            else "${sessionCwd.trimEnd('/')}/$rawPath"
                        val fileName = resolvedPath.substringAfterLast('/').ifBlank { rawPath }
                        val desc = fObj.str("description")?.trim().orEmpty()
                        StructuredBlock.ArtifactDelivery(
                            id = "dsh-deliv-$seq-$idx",
                            sequence = seq,
                            timestampMs = ts,
                            status = ExecutionState.SUCCESS,
                            nativeEventId = data.str("callId") ?: "dsh-deliv-$seq",
                            name = fileName,
                            uri = resolvedPath,
                            summary = desc,
                            userFacing = true
                        )
                    }
                    if (files.isNotEmpty()) {
                        val lastAssistantIdx = latestAssistantIndex()
                        if (lastAssistantIdx >= 0) {
                            val existing = result[lastAssistantIdx]
                            result[lastAssistantIdx] = existing.copy(
                                structuredBlocks = existing.structuredBlocks + files
                            )
                        } else {
                            result += ChatMessage(
                                id = "dsh-deliv-msg-$seq",
                                conversationId = conversationId,
                                role = MessageRole.ASSISTANT,
                                content = "",
                                structuredBlocks = files,
                                createdAt = ts,
                                sequence = seq
                            )
                        }
                    }
                }
                "todo/write" -> {
                    val steps = parseTodoItems(data["todos"] as? JsonArray)
                    val planBlock = buildPlanProgressBlock(
                        id = "dsh-todo-$seq",
                        seq = seq,
                        ts = ts,
                        steps = steps
                    )
                    val lastAssistantIdx = latestAssistantIndex()
                    if (lastAssistantIdx >= 0) {
                        val existing = result[lastAssistantIdx]
                        result[lastAssistantIdx] = existing.copy(
                            structuredBlocks = existing.structuredBlocks + planBlock
                        )
                    } else if (steps.isNotEmpty()) {
                        result += ChatMessage(
                            id = "dsh-todo-msg-$seq",
                            conversationId = conversationId,
                            role = MessageRole.ASSISTANT,
                            content = "",
                            structuredBlocks = listOf(planBlock),
                            createdAt = ts,
                            sequence = seq
                        )
                    }
                }
                "turn/error", "session/error" -> {
                    val errObj = (data["error"] as? JsonObject) ?: data
                    val msg = errObj.str("message") ?: data.str("reason") ?: "会话发生错误"
                    result += ChatMessage(
                        id = "dsh-err-$seq",
                        conversationId = conversationId,
                        role = MessageRole.SYSTEM,
                        content = "**执行失败：** $msg",
                        structuredBlocks = listOf(StructuredBlock.ErrorDetail("dsh-err-$seq",
                            title = "执行失败", userMessage = msg)),
                        createdAt = ts,
                        sequence = seq
                    )
                }
            }
        }

        // If the session snapshot holds active todos from before the loaded window, attach them so
        // Agclio's existing ExecutionPlanCapsule displays them immediately on open.
        if (snapshotTodos.isNotEmpty() && result.none { msg -> msg.structuredBlocks.any { it is StructuredBlock.PlanProgress } }) {
            val planBlock = buildPlanProgressBlock(
                id = "dsh-todo-snapshot",
                seq = (durableEvents.lastKeyOrNull() ?: 0) + 1,
                ts = System.currentTimeMillis(),
                steps = snapshotTodos
            )
            val lastAssistantIdx = latestAssistantIndex()
            if (lastAssistantIdx >= 0) {
                val existing = result[lastAssistantIdx]
                result[lastAssistantIdx] = existing.copy(
                    structuredBlocks = existing.structuredBlocks + planBlock
                )
            } else {
                result += ChatMessage(id = "dsh-todo-snapshot", conversationId = conversationId,
                    role = MessageRole.ASSISTANT, content = "", structuredBlocks = listOf(planBlock),
                    createdAt = planBlock.timestampMs, sequence = planBlock.sequence)
            }
        }

        if (draftText.isNotEmpty() || draftReasoning.isNotEmpty() || draftToolCalls.isNotEmpty()) {
            val liveTools = draftToolCalls.values.map { td ->
                val argsText = td.args.toString()
                ToolCall(
                    id = td.callId,
                    name = formatToolName(td.name),
                    toolType = classifyToolType(td.name),
                    command = argsText,
                    status = "RUNNING",
                    output = "",
                    inputRaw = argsText
                )
            }
            result += ChatMessage(
                id = "dsh-draft-${draftAttemptId ?: "live"}",
                conversationId = conversationId,
                role = MessageRole.ASSISTANT,
                content = stripActionCardFences(draftText.toString(), "draft", 0).first,
                thoughtText = draftReasoning.toString().takeIf { it.isNotBlank() },
                toolCalls = liveTools,
                isStreaming = true
            )
        }
        val workflowBlocks = buildWorkflowBlocks()
        if (workflowBlocks.isNotEmpty()) {
            val lastAssistantIdx = latestAssistantIndex()
            if (lastAssistantIdx >= 0) {
                val existing = result[lastAssistantIdx]
                result[lastAssistantIdx] = existing.copy(
                    structuredBlocks = existing.structuredBlocks + workflowBlocks
                )
            } else {
                result += ChatMessage(
                    id = "dsh-wf-summary",
                    conversationId = conversationId,
                    role = MessageRole.ASSISTANT,
                    content = "",
                    structuredBlocks = workflowBlocks,
                    createdAt = System.currentTimeMillis(),
                    sequence = cursorSeq.coerceAtLeast(0)
                )
            }
        }
        // The renderer consumes structured blocks exclusively once a plan, artifact
        // or child activity is present. Project the other parts of that same message too.
        for (index in result.indices) {
            val message = result[index]
            if (message.role != MessageRole.ASSISTANT) continue
            val sequence = message.sequence ?: 0
            val time = message.createdAt
            val state = if (message.isStreaming) ExecutionState.RUNNING else ExecutionState.SUCCESS
            val blocks = buildList<StructuredBlock> {
                message.thoughtText?.takeIf { it.isNotBlank() }?.let {
                    add(StructuredBlock.Thinking("${message.id}-thought", sequence, time, state,
                        text = it, isStreaming = message.isStreaming))
                }
                if (message.content.isNotBlank()) {
                    add(StructuredBlock.Text("${message.id}-text", sequence, time, state,
                        markdown = message.content, isIntermediate = message.toolCalls.isNotEmpty(),
                        isStreaming = message.isStreaming))
                }
                for (tool in message.toolCalls) {
                    if (message.structuredBlocks.any { it is StructuredBlock.SubagentActivity && it.id == tool.id }) continue
                    add(StructuredBlock.ToolExecution(tool.id, sequence, time,
                        ExecutionState.fromLegacyStatus(tool.status), toolCallId = tool.id, toolCall = tool))
                }
                addAll(message.structuredBlocks)
            }
            result[index] = message.copy(structuredBlocks = blocks)
        }
        return result
    }

    private fun buildWorkflowBlocks(): List<StructuredBlock.SubagentActivity> {
        data class WfMember(
            val runId: String,
            val runName: String,
            val phase: String?,
            val label: String,
            val childId: String?,
            var status: ExecutionState,
            val seq: Int,
            val ts: Long
        )
        val runNames = HashMap<String, String>()
        val members = LinkedHashMap<String, WfMember>()
        for ((seq, event) in durableEvents) {
            val type = event.str("type") ?: continue
            val data = (event["data"] as? JsonObject) ?: event
            val runId = data.str("runId") ?: continue
            val ts = event.long("timestamp") ?: event.long("ts") ?: 0L
            when (type) {
                "tool-workflow/run-start" -> {
                    runNames[runId] = data.str("name") ?: data.str("workflowName") ?: "Workflow"
                }
                "tool-workflow/agent-start" -> {
                    val childId = data.str("childId") ?: data.str("sessionId")
                    val key = "$runId:${childId ?: seq}"
                    members[key] = WfMember(
                        runId = runId,
                        runName = runNames[runId] ?: "Workflow",
                        phase = data.str("phase"),
                        label = data.str("label") ?: data.str("role") ?: data.str("name") ?: "工作流成员",
                        childId = childId,
                        status = ExecutionState.RUNNING,
                        seq = seq,
                        ts = ts
                    )
                }
                "tool-workflow/agent-end" -> {
                    val childId = data.str("childId") ?: data.str("sessionId")
                    val key = "$runId:${childId ?: seq}"
                    val outcome = data.str("outcome") ?: data.str("status") ?: "completed"
                    val state = when (outcome.lowercase()) {
                        "completed", "ok", "success" -> ExecutionState.SUCCESS
                        "cancelled", "interrupted" -> ExecutionState.CANCELED
                        else -> ExecutionState.FAILED
                    }
                    members[key]?.status = state
                }
                "tool-workflow/run-end" -> {
                    val reason = data.str("stopReason") ?: data.str("status") ?: "completed"
                    val fallback = when (reason.lowercase()) {
                        "completed", "ok", "success" -> ExecutionState.SUCCESS
                        "cancelled", "interrupted" -> ExecutionState.CANCELED
                        else -> ExecutionState.FAILED
                    }
                    members.values.filter { it.runId == runId && it.status == ExecutionState.RUNNING }
                        .forEach { it.status = fallback }
                }
            }
        }
        return members.values.map { m ->
            val phasePrefix = m.phase?.takeIf { it.isNotBlank() }?.let { "[$it] " }.orEmpty()
            StructuredBlock.SubagentActivity(
                id = "dsh-wf-${m.runId}-${m.childId ?: m.seq}",
                sequence = m.seq,
                timestampMs = m.ts,
                status = m.status,
                nativeEventId = m.runId,
                childConversationId = m.childId,
                role = "$phasePrefix${m.label}",
                agentType = "Workflow · ${m.runName}",
                taskPrompt = m.label
            )
        }
    }

    private fun clearDraft() {
        draftAttemptId = null
        draftText.setLength(0)
        draftReasoning.setLength(0)
        draftToolCalls.clear()
    }

    private fun extractPartsByType(parts: JsonArray?, targetType: String): String {
        if (parts == null) return ""
        return buildString {
            for (el in parts) {
                val obj = el as? JsonObject ?: continue
                if (obj.str("type") == targetType) {
                    obj.str("text")?.takeIf { it.isNotEmpty() }?.let(::append)
                }
            }
        }
    }

    private fun countAttachments(parts: JsonArray?): Int {
        if (parts == null) return 0
        var count = 0
        for (el in parts) {
            val type = (el as? JsonObject)?.str("type")
            if (type == "image" || type == "file") count++
        }
        return count
    }

    private fun extractAttachments(parts: JsonArray?, seq: Int): List<ChatAttachment> {
        if (parts == null) return emptyList()
        val list = ArrayList<ChatAttachment>()
        for ((idx, el) in parts.withIndex()) {
            val obj = el as? JsonObject ?: continue
            when (obj.str("type")) {
                "image" -> {
                    val att = (obj["attachment"] as? JsonObject) ?: obj
                    val attId = att.str("attachmentId") ?: obj.str("attachmentId") ?: "dsh-img-$seq-$idx"
                    val name = (att.str("name") ?: obj.str("name"))?.takeIf { it.isNotBlank() } ?: "image.png"
                    val mediaType = att.str("mediaType") ?: obj.str("mediaType") ?: "image/png"
                    val cachedPath = resolveCachedImagePath(attId).orEmpty()
                    list += ChatAttachment(
                        id = attId,
                        name = name,
                        path = cachedPath,
                        isImage = true,
                        localUri = cachedPath.takeIf { it.isNotBlank() }?.let { "file://$it" },
                        size = att.long("bytes") ?: obj.long("bytes") ?: 0L,
                        mimeType = mediaType,
                        base64 = obj.str("data") ?: att.str("data")
                    )
                }
                "file" -> {
                    val att = (obj["attachment"] as? JsonObject) ?: obj
                    val attId = att.str("attachmentId")
                        ?: obj.str("attachmentId")
                        ?: obj.str("receiptId")
                        ?: "dsh-file-$seq-$idx"
                    val name = (att.str("name") ?: obj.str("name"))?.takeIf { it.isNotBlank() } ?: "file"
                    list += ChatAttachment(
                        id = attId,
                        name = name,
                        path = "",
                        isImage = false,
                        size = att.long("bytes") ?: obj.long("bytes") ?: 0L,
                        mimeType = att.str("mediaType") ?: obj.str("mediaType")
                    )
                }
            }
        }
        return list
    }

    private fun extractToolCalls(
        parts: JsonArray?,
        results: Map<String, Pair<String, Boolean>>
    ): List<ToolCall> {
        if (parts == null) return emptyList()
        val list = ArrayList<ToolCall>()
        for (el in parts) {
            val obj = el as? JsonObject ?: continue
            if (obj.str("type") != "tool-call") continue
            val callId = obj.str("callId") ?: obj.str("id") ?: continue
            val name = obj.str("name") ?: "tool"
            val rawArgs = obj.str("arguments") ?: obj["input"]?.toString() ?: ""
            val res = results[callId]
            list += ToolCall(
                id = callId,
                name = formatToolName(name),
                toolType = classifyToolType(name),
                command = rawArgs,
                status = when {
                    res == null -> if (running) "RUNNING" else "SUCCESS"
                    res.second -> "SUCCESS"
                    else -> "FAILED"
                },
                output = res?.first.orEmpty(),
                inputRaw = rawArgs
            )
        }
        return list
    }

    private fun parseUsage(obj: JsonObject?): TokenUsage? {
        if (obj == null) return null
        val prompt = obj.int("inputTokens") ?: obj.int("promptTokens") ?: 0
        val output = obj.int("outputTokens") ?: obj.int("completionTokens") ?: 0
        val cached = obj.int("cacheReadTokens") ?: 0
        val reasoning = obj.int("reasoningTokens") ?: 0
        val cacheWrite = obj.int("cacheWriteTokens") ?: 0
        val duration = obj.long("durationMs")?.takeIf { it > 0L } ?: 0L
        val total = obj.int("totalTokens") ?: (prompt + output)
        if (total == 0 && prompt == 0 && output == 0 && cached == 0 && cacheWrite == 0 && reasoning == 0 && duration == 0L) return null
        return TokenUsage(
            promptTokens = prompt,
            outputTokens = output,
            cachedTokens = cached,
            cacheCreationTokens = cacheWrite,
            reasoningTokens = reasoning,
            durationMs = duration,
            totalTokens = total
        )
    }

    private fun formatToolName(rawName: String): String {
        if (!rawName.startsWith("mcp__")) return rawName
        val parts = rawName.removePrefix("mcp__").split("__", limit = 2)
        return if (parts.size == 2 && parts[0].isNotBlank() && parts[1].isNotBlank()) {
            "${parts[0]} · ${parts[1]}"
        } else {
            rawName
        }
    }

    private fun classifyToolType(name: String): ToolType {
        val lower = name.lowercase()
        return when {
            lower.contains("bash") || lower.contains("shell") || lower.contains("exec") -> ToolType.BASH
            lower.contains("read") || lower.contains("view") -> ToolType.VIEW_FILE
            lower.contains("edit") || lower.contains("patch") || lower.contains("write") -> ToolType.EDIT_FILE
            lower.contains("grep") || lower.contains("search") -> ToolType.GREP_SEARCH
            lower.contains("glob") || lower.contains("find") -> ToolType.FIND
            lower.contains("list") || lower.contains("ls") -> ToolType.LIST_DIR
            lower.startsWith("mcp__") -> ToolType.MCP
            else -> ToolType.UNKNOWN
        }
    }

    /** Lists historical image attachments that have an `attachmentId` without inline base64 or local cache yet. */
    fun missingImageRefs(): List<RemoteImageRef> {
        val refs = ArrayList<RemoteImageRef>()
        val seen = HashSet<String>()
        for (event in durableEvents.values) {
            if (event.str("type") != "user/message") continue
            val data = (event["data"] as? JsonObject) ?: event
            val parts = (data["content"] as? JsonArray)
                ?: ((data["message"] as? JsonObject)?.get("content") as? JsonArray)
                ?: continue
            for (el in parts) {
                val obj = el as? JsonObject ?: continue
                if (obj.str("type") != "image") continue
                val att = (obj["attachment"] as? JsonObject) ?: obj
                val attId = (att.str("attachmentId") ?: obj.str("attachmentId"))?.takeIf { it.isNotBlank() } ?: continue
                if (!(obj.str("data") ?: att.str("data")).isNullOrBlank()) continue
                if (!resolveCachedImagePath(attId).isNullOrBlank()) continue
                if (seen.add(attId)) {
                    refs += RemoteImageRef(
                        attachmentId = attId,
                        mediaType = att.str("mediaType") ?: obj.str("mediaType"),
                        name = att.str("name") ?: obj.str("name")
                    )
                }
            }
        }
        return refs
    }

    private fun extractSubagentBlocks(
        parts: JsonArray?,
        results: Map<String, Pair<String, Boolean>>,
        seq: Int,
        ts: Long
    ): List<StructuredBlock.SubagentActivity> {
        if (parts == null) return emptyList()
        val out = ArrayList<StructuredBlock.SubagentActivity>()
        for (el in parts) {
            val obj = el as? JsonObject ?: continue
            if (obj.str("type") != "tool-call") continue
            val name = obj.str("name") ?: continue
            val lower = name.lowercase()
            if (lower !in SUBAGENT_TOOL_NAMES && !lower.contains("subagent")) continue
            val callId = obj.str("callId") ?: obj.str("id") ?: continue
            val argsObj = (obj["input"] as? JsonObject)
                ?: obj.str("arguments")?.let { runCatching { DshProtocol.json.parseToJsonElement(it) as? JsonObject }.getOrNull() }
            val res = results[callId]
            val state = when {
                res == null -> if (running) ExecutionState.RUNNING else ExecutionState.SUCCESS
                res.second -> ExecutionState.SUCCESS
                else -> ExecutionState.FAILED
            }
            out += StructuredBlock.SubagentActivity(
                id = callId,
                sequence = seq,
                timestampMs = ts,
                status = state,
                nativeEventId = callId,
                childConversationId = argsObj?.str("sessionId") ?: argsObj?.str("agentId"),
                role = argsObj?.str("description") ?: argsObj?.str("role") ?: argsObj?.str("subagent_type") ?: name,
                agentType = argsObj?.str("subagent_type") ?: argsObj?.str("agentPreset") ?: "DSH Subagent",
                taskPrompt = argsObj?.str("prompt") ?: argsObj?.str("task") ?: argsObj?.str("description").orEmpty(),
                resultSummary = res?.first?.take(240).orEmpty()
            )
        }
        return out
    }

    /** Returns unsettled DSH action cards for the current session. */
    fun activeActionCards(): List<DshActionCard> =
        actionCardProposals.values.mapNotNull { card ->
            val phase = actionCardDecisions[card.cardId] ?: card.phase
            val merged = card.copy(phase = phase)
            merged.takeUnless { it.isSettled }
        }

    private fun applyActionCardsProjection(obj: JsonObject?) {
        actionCardProposals.clear()
        actionCardDecisions.clear()
        if (obj == null) return
        (obj["decisions"] as? JsonObject)?.entries?.forEach { (cardId, el) ->
            val phase = (el as? JsonObject)?.str("phase")
            if (!phase.isNullOrBlank()) actionCardDecisions[cardId] = phase
        }
        (obj["proposals"] as? JsonObject)?.entries?.forEach { (cardId, el) ->
            val pObj = el as? JsonObject ?: return@forEach
            val action = pObj.str("action")?.takeIf { it.isNotBlank() } ?: return@forEach
            val title = pObj.str("title")?.trim()?.takeIf { it.isNotBlank() } ?: return@forEach
            val brief = pObj.str("brief")?.trim()?.takeIf { it.isNotBlank() } ?: return@forEach
            actionCardProposals[cardId] = DshActionCard(
                cardId = pObj.str("cardId")?.takeIf { it.isNotBlank() } ?: cardId,
                turn = pObj.int("turn") ?: 0,
                action = action,
                title = title,
                brief = brief,
                details = (pObj["details"] as? JsonObject) ?: buildJsonObject {},
                phase = actionCardDecisions[cardId]
            )
        }
    }

    /**
     * Strips ```` ```action-card ```` / `~~~action-card` fenced blocks from assistant text
     * (mirroring official `ui-action-cards`) and returns the first valid parsed proposal if any.
     */
    private fun stripActionCardFences(text: String, cardId: String, turn: Int): Pair<String, DshActionCard?> {
        if (!text.contains("action-card", ignoreCase = true)) return text to null
        val keptLines = ArrayList<String>()
        var inActionFence = false
        var fenceChar = '`'
        var fenceLen = 3
        val fenceBuf = StringBuilder()
        var parsedCard: DshActionCard? = null

        for (line in text.lines()) {
            if (!inActionFence) {
                val m = ACTION_CARD_OPEN_REGEX.matchEntire(line)
                if (m != null) {
                    inActionFence = true
                    val marker = m.groupValues[1]
                    fenceChar = marker.first()
                    fenceLen = marker.length
                    fenceBuf.setLength(0)
                } else {
                    keptLines += line
                }
            } else {
                val trimmed = line.trimStart()
                val closes = trimmed.length >= fenceLen &&
                    trimmed.takeWhile { it == fenceChar }.length >= fenceLen &&
                    trimmed.dropWhile { it == fenceChar }.isBlank()
                if (closes) {
                    inActionFence = false
                    if (parsedCard == null) {
                        parsedCard = parseActionCardJson(fenceBuf.toString(), cardId, turn)
                    }
                } else {
                    if (fenceBuf.isNotEmpty()) fenceBuf.append('\n')
                    fenceBuf.append(line)
                }
            }
        }
        return keptLines.joinToString("\n").trimEnd() to parsedCard
    }

    private fun parseActionCardJson(raw: String, cardId: String, turn: Int): DshActionCard? {
        val obj = runCatching { DshProtocol.json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return null
        val action = obj.str("action")?.takeIf { it.isNotBlank() } ?: return null
        val title = obj.str("title")?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val brief = obj.str("brief")?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val details = (obj["details"] as? JsonObject) ?: buildJsonObject {}
        return DshActionCard(
            cardId = cardId,
            turn = turn,
            action = action,
            title = title,
            brief = brief,
            details = details,
            phase = actionCardDecisions[cardId]
        )
    }

    private fun parseTodoItems(arr: JsonArray?): List<PlanStepItem> {
        if (arr == null) return emptyList()
        return arr.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val text = obj.str("content")?.trim().orEmpty()
            if (text.isEmpty()) return@mapNotNull null
            PlanStepItem(
                text = text,
                status = obj.str("status") ?: "pending"
            )
        }
    }

    private fun buildPlanProgressBlock(
        id: String,
        seq: Int,
        ts: Long,
        steps: List<PlanStepItem>
    ): StructuredBlock.PlanProgress {
        val status = when {
            steps.isEmpty() -> ExecutionState.SUCCESS
            steps.all { it.executionState == ExecutionState.SUCCESS } -> ExecutionState.SUCCESS
            steps.any { it.executionState == ExecutionState.RUNNING } || running -> ExecutionState.RUNNING
            else -> ExecutionState.QUEUED
        }
        return StructuredBlock.PlanProgress(
            id = id,
            sequence = seq,
            timestampMs = ts,
            status = status,
            nativeEventId = id,
            title = "待办清单",
            steps = steps
        )
    }


    /**
     * Projects durable session events + recorded stream timestamps into an official-style
     * execution trajectory and per-turn / per-tool timing & token ledger.
     */
    fun buildTrajectorySnapshot(): DshTrajectorySnapshot {
        if (durableEvents.isEmpty()) return DshTrajectorySnapshot()

        data class ToolStart(
            val seq: Int,
            val turn: Int,
            val name: String,
            val args: String,
            val startedAtMs: Long?
        )

        val records = ArrayList<DshTrajectoryRecord>(durableEvents.size)
        val toolStarts = LinkedHashMap<String, ToolStart>()
        val toolResultSeen = HashSet<String>()
        var currentTurn = 0
        var lastStepStartMs: Long? = null
        var turnOpenSeen = false

        fun nextIdx(): Int = records.size + 1

        for ((seq, event) in durableEvents) {
            val type = event.str("type") ?: continue
            val data = (event["data"] as? JsonObject) ?: event
            val ts = event.long("time") ?: event.long("timestamp")

            when (type) {
                "turn/start" -> {
                    currentTurn += 1
                    turnOpenSeen = true
                    if (ts != null) lastStepStartMs = ts
                }
                "step/start" -> {
                    if (ts != null) lastStepStartMs = ts
                }
                "user/message" -> {
                    val sourceObj = data["source"] as? JsonObject
                    val sourceKind = sourceObj?.str("kind")
                    val parts = data["content"] as? JsonArray
                    val text = extractPartsByType(parts, "text").trim()
                    val isUserPrompt = sourceKind == null || sourceKind == "user"
                    if (isUserPrompt) {
                        if (!turnOpenSeen || currentTurn == 0) currentTurn += 1
                        turnOpenSeen = false
                        if (ts != null) lastStepStartMs = ts
                        val preview = text.replace('\n', ' ').take(120).ifBlank { "[附件消息]" }
                        records += DshTrajectoryRecord(
                            index = nextIdx(),
                            turn = currentTurn.coerceAtLeast(1),
                            seq = seq,
                            kind = DshTrajectoryKind.USER,
                            title = preview,
                            detail = text,
                            startedAtMs = ts
                        )
                    } else {
                        val producer = when (sourceKind) {
                            "session-reference" -> "引用会话"
                            "agent-instructions" -> "指令注入"
                            "skill-invocation" -> "技能调用"
                            else -> "上下文 · $sourceKind"
                        }
                        records += DshTrajectoryRecord(
                            index = nextIdx(),
                            turn = currentTurn.coerceAtLeast(1),
                            seq = seq,
                            kind = DshTrajectoryKind.CONTEXT,
                            title = producer,
                            detail = text,
                            startedAtMs = ts
                        )
                    }
                }
                "assistant/message" -> {
                    val turn = (data.int("turn") ?: currentTurn).coerceAtLeast(1)
                    val msgObj = (data["message"] as? JsonObject) ?: data
                    val contentArr = msgObj["content"] as? JsonArray
                    val text = extractPartsByType(contentArr, "text").trim()
                    val thinking = extractPartsByType(contentArr, "reasoning").trim().takeIf { it.isNotEmpty() }
                    val usage = parseUsage(data["usage"] as? JsonObject)

                    // Register tool calls embedded in assistant message as fallback start timestamps
                    contentArr?.forEach { blockEl ->
                        val b = blockEl as? JsonObject ?: return@forEach
                        if (b.str("type") == "tool-call") {
                            val cid = b.str("id") ?: b.str("callId") ?: return@forEach
                            val tName = b.str("name") ?: "tool"
                            val args = b.str("arguments") ?: b["arguments"]?.toString().orEmpty()
                            toolStarts.putIfAbsent(cid, ToolStart(seq, turn, tName, args, ts))
                        }
                    }

                    val attemptId = data.str("attemptId")
                    val streamObj = data["stream"] as? JsonObject
                    val startedAt = data.long("startedAt")
                        ?: streamObj?.long("startTime")
                        ?: streamObj?.long("startedAt")
                        ?: attemptId?.let { attemptStartTimes[it] }
                        ?: lastStepStartMs
                    val firstTokenAt = streamObj?.long("firstTokenTime")
                        ?: streamObj?.long("firstTokenAt")
                        ?: attemptId?.let { attemptFirstTokenTimes[it] }
                    val durationMs = usage?.durationMs?.takeIf { it > 0L }
                        ?: if (startedAt != null && ts != null && ts >= startedAt) ts - startedAt else null
                    val ttftMs = if (startedAt != null && firstTokenAt != null && firstTokenAt >= startedAt) {
                        firstTokenAt - startedAt
                    } else null
                    val outTok = usage?.outputTokens?.takeIf { it > 0L }
                    val decodeWindowMs = when {
                        firstTokenAt != null && ts != null && ts > firstTokenAt -> ts - firstTokenAt
                        durationMs != null && ttftMs != null && durationMs > ttftMs -> durationMs - ttftMs
                        else -> durationMs
                    }
                    val decodeTps = if (outTok != null && decodeWindowMs != null && decodeWindowMs >= 50L) {
                        outTok * 1000.0 / decodeWindowMs.toDouble()
                    } else null

                    val toolCount = contentArr?.count { (it as? JsonObject)?.str("type") == "tool-call" } ?: 0
                    val summary = when {
                        text.isNotEmpty() -> text.replace('\n', ' ').take(100)
                        toolCount > 0 -> "调用 $toolCount 个工具"
                        thinking != null -> "思考过程（${thinking.length} 字）"
                        else -> "模型回复"
                    }
                    val hasFailure = data["failure"] != null
                    records += DshTrajectoryRecord(
                        index = nextIdx(),
                        turn = turn,
                        seq = seq,
                        kind = if (hasFailure) DshTrajectoryKind.ERROR else DshTrajectoryKind.ASSISTANT,
                        title = summary,
                        detail = text,
                        thinking = thinking,
                        startedAtMs = startedAt ?: ts,
                        durationMs = durationMs,
                        ttftMs = ttftMs,
                        decodeTokPerSec = decodeTps,
                        inputTokens = usage?.promptTokens?.toLong(),
                        cacheReadTokens = usage?.cachedTokens?.toLong(),
                        cacheWriteTokens = usage?.cacheCreationTokens?.toLong(),
                        outputTokens = usage?.outputTokens?.toLong(),
                        reasoningTokens = usage?.reasoningTokens?.toLong(),
                        isError = hasFailure
                    )
                    if (ts != null) lastStepStartMs = ts
                }
                "tool/call" -> {
                    val cid = data.str("callId") ?: data.str("id") ?: continue
                    val tName = data.str("name") ?: data.str("toolName") ?: "tool"
                    val args = data.str("arguments") ?: data["arguments"]?.toString().orEmpty()
                    toolStarts[cid] = ToolStart(
                        seq = seq,
                        turn = currentTurn.coerceAtLeast(1),
                        name = tName,
                        args = args,
                        startedAtMs = ts
                    )
                }
                "tool/result" -> {
                    val cid = data.str("callId")
                        ?: (data["message"] as? JsonObject)?.str("toolCallId")
                        ?: continue
                    toolResultSeen.add(cid)
                    val start = toolStarts[cid]
                    val tName = start?.name ?: data.str("name") ?: data.str("toolName") ?: "tool"
                    val isErr = data["failure"] != null || data.bool("isError") == true
                    val parts = data["parts"] as? JsonArray ?: data["content"] as? JsonArray
                    val outText = extractPartsByType(parts, "text")
                        .ifBlank { (data["failure"] as? JsonObject)?.str("message").orEmpty() }
                        .trim()
                    val durationMs = data.long("durationMs")
                        ?: if (start?.startedAtMs != null && ts != null && ts >= start.startedAtMs) {
                            ts - start.startedAtMs
                        } else null
                    val detailCombined = buildString {
                        if (!start?.args.isNullOrBlank()) {
                            append("入参：\n").append(start!!.args.take(1500))
                        }
                        if (outText.isNotBlank()) {
                            if (isNotEmpty()) append("\n\n")
                            append(if (isErr) "错误：\n" else "输出：\n").append(outText.take(2500))
                        }
                    }
                    records += DshTrajectoryRecord(
                        index = nextIdx(),
                        turn = (start?.turn ?: currentTurn).coerceAtLeast(1),
                        seq = seq,
                        kind = DshTrajectoryKind.TOOL,
                        title = tName,
                        detail = detailCombined,
                        startedAtMs = start?.startedAtMs ?: ts,
                        durationMs = durationMs,
                        isError = isErr,
                        toolName = tName,
                        callId = cid
                    )
                    if (ts != null) lastStepStartMs = ts
                }
                "context/compacted", "compaction/applied", "session/compacted" -> {
                    val summary = data.str("summary")?.trim().orEmpty()
                    records += DshTrajectoryRecord(
                        index = nextIdx(),
                        turn = currentTurn.coerceAtLeast(1),
                        seq = seq,
                        kind = DshTrajectoryKind.COMPACTED,
                        title = "上下文已压缩",
                        detail = summary,
                        startedAtMs = ts
                    )
                }
            }
        }

        // Include any in-flight tool calls without a result yet
        for ((cid, start) in toolStarts) {
            if (cid in toolResultSeen) continue
            records += DshTrajectoryRecord(
                index = nextIdx(),
                turn = start.turn,
                seq = start.seq,
                kind = DshTrajectoryKind.TOOL,
                title = "${start.name}（执行中…）",
                detail = if (start.args.isNotBlank()) "入参：\n${start.args.take(1500)}" else "",
                startedAtMs = start.startedAtMs,
                toolName = start.name,
                callId = cid
            )
        }

        // Build per-turn timing & token ledger
        val byTurn = records.groupBy { it.turn }.toSortedMap()
        val turnLedger = byTurn.map { (turn, items) ->
            val userPreview = items.firstOrNull { it.kind == DshTrajectoryKind.USER }?.title ?: "第 $turn 轮"
            val modelMs = items.filter { it.kind == DshTrajectoryKind.ASSISTANT || it.kind == DshTrajectoryKind.ERROR }
                .sumOf { it.durationMs ?: 0L }
            val toolMs = items.filter { it.kind == DshTrajectoryKind.TOOL }.sumOf { it.durationMs ?: 0L }
            val minStart = items.mapNotNull { it.startedAtMs }.minOrNull()
            val maxEnd = items.mapNotNull { r -> r.startedAtMs?.let { it + (r.durationMs ?: 0L) } }.maxOrNull()
            val wallMs = if (minStart != null && maxEnd != null && maxEnd >= minStart) {
                (maxEnd - minStart).coerceAtLeast(modelMs + toolMs)
            } else {
                modelMs + toolMs
            }
            DshTurnLedgerRow(
                turn = turn,
                userPromptPreview = userPreview,
                startedAtMs = minStart,
                totalDurationMs = wallMs,
                modelDurationMs = modelMs,
                toolDurationMs = toolMs,
                ttftMs = items.firstOrNull { it.ttftMs != null }?.ttftMs,
                assistantCalls = items.count { it.kind == DshTrajectoryKind.ASSISTANT || it.kind == DshTrajectoryKind.ERROR },
                toolCalls = items.count { it.kind == DshTrajectoryKind.TOOL },
                errorCount = items.count { it.isError },
                inputTokens = items.sumOf { it.inputTokens ?: 0L },
                cacheReadTokens = items.sumOf { it.cacheReadTokens ?: 0L },
                outputTokens = items.sumOf { it.outputTokens ?: 0L },
                reasoningTokens = items.sumOf { it.reasoningTokens ?: 0L }
            )
        }

        // Build per-tool timing breakdown sorted by total duration desc
        val toolLedger = records
            .filter { it.kind == DshTrajectoryKind.TOOL && !it.toolName.isNullOrBlank() }
            .groupBy { it.toolName!! }
            .map { (name, items) ->
                val durs = items.mapNotNull { it.durationMs }
                val total = durs.sum()
                DshToolTimingRow(
                    toolName = name,
                    callCount = items.size,
                    errorCount = items.count { it.isError },
                    totalDurationMs = total,
                    avgDurationMs = if (durs.isNotEmpty()) total / durs.size else 0L,
                    maxDurationMs = durs.maxOrNull() ?: 0L
                )
            }
            .sortedByDescending { it.totalDurationMs }

        val ttfts = records.mapNotNull { it.ttftMs }
        val tpsList = records.mapNotNull { it.decodeTokPerSec }

        return DshTrajectorySnapshot(
            records = records,
            turnLedger = turnLedger,
            toolLedger = toolLedger,
            totalModelDurationMs = turnLedger.sumOf { it.modelDurationMs },
            totalToolDurationMs = turnLedger.sumOf { it.toolDurationMs },
            avgTtftMs = if (ttfts.isNotEmpty()) ttfts.sum() / ttfts.size else null,
            avgDecodeTokPerSec = if (tpsList.isNotEmpty()) tpsList.average() else null,
            totalInputTokens = turnLedger.sumOf { it.inputTokens },
            totalCacheReadTokens = turnLedger.sumOf { it.cacheReadTokens },
            totalOutputTokens = turnLedger.sumOf { it.outputTokens },
            totalReasoningTokens = turnLedger.sumOf { it.reasoningTokens }
        )
    }

    private fun TreeMap<Int, JsonObject>.lastKeyOrNull(): Int? = if (isEmpty()) null else lastKey()

    private fun JsonObject.bool(key: String): Boolean? = (get(key) as? JsonPrimitive)?.booleanOrNull
    private fun JsonObject.int(key: String): Int? = (get(key) as? JsonPrimitive)?.intOrNull
    private fun JsonObject.long(key: String): Long? = (get(key) as? JsonPrimitive)?.longOrNull

    companion object {
        private val ACTION_CARD_OPEN_REGEX = Regex("""^ {0,3}(`{3,}|~{3,})\s*action-card(?:\s.*)?$""", RegexOption.IGNORE_CASE)
        private val SUBAGENT_TOOL_NAMES = setOf("task", "agent", "subagent", "spawn_subagent", "delegate_task")
    }
}
