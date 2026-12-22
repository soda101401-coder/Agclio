package ai.antigem.data.agent.dsh

import ai.antigem.data.agent.dsh.DshTranscript.*
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.ContextCompactionRecord
import ai.antigem.domain.model.QueuedMessage
import ai.antigem.domain.model.QueuedMessageDelivery
import ai.antigem.domain.model.toSemanticCategory
import ai.antigem.protocol.dsh.DshExtensionsProtocol
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

// Follow-frame ingestion, snapshots, durable events, assistant streaming, run state, and inbox projection.

internal fun DshTranscript.applyFollowFrameImpl(frame: JsonElement, runtimeId: String?, client: DshRpcClient?) {
    val obj = frame as? JsonObject ?: return
    when (obj.str("type")) {
        "snapshot" -> applySnapshot(obj)
        "event" -> {
            val event = (obj["event"] as? JsonObject) ?: obj
            event.int("seq")?.takeIf { it > cursorSeq && it !in durableEvents }?.let {
                fileLinks.observe(it, event, runtimeId, client)
            }
            recordDurableEvent(event)
            applyLiveProjectionFields(obj)
        }
        "assistant-stream" -> applyAssistantStream(obj)
        "projection", "projections", "state", "status" -> applyLiveProjectionFields(obj)
        else -> applyLiveProjectionFields(obj)
    }
}

private fun DshTranscript.applyLiveProjectionFields(obj: JsonObject) {
    val rawProjections = (obj["projections"] as? JsonObject) ?: (obj["projection"] as? JsonObject)
    val values = (rawProjections?.get("values") as? JsonObject) ?: rawProjections
    val stateObj = (obj["state"] as? JsonObject) ?: (obj["status"] as? JsonObject)

    val contextPressureObj = (values?.get("contextPressure") as? JsonObject)
        ?: (obj["contextPressure"] as? JsonObject)
        ?: (stateObj?.get("contextPressure") as? JsonObject)
        ?: if (rawProjections?.str("name") == "contextPressure") rawProjections["value"] as? JsonObject else null
    applyContextPressureProjection(contextPressureObj)

    val runningBool = rawProjections?.bool("running")
        ?: values?.bool("running")
        ?: stateObj?.bool("running")
        ?: obj.bool("running")
    if (runningBool != null) {
        val wasRunning = running
        running = runningBool
        if (!runningBool) compacting = false
        if (wasRunning != runningBool) {
            invalidateDurableProjection()
        }
    }
}

private fun DshTranscript.applySnapshot(snapshot: JsonObject) {
    durableEvents.clear()
    trajectoryNeedsPublish = true
    clearDraft()
    autoCompactionThreshold = null
    compacting = false
    nativeTurn = null
    terminalConfirmed = false
    turnStartedAtMs = null
    compactionCount = 0
    lastCompactionRecord = null
    cursorSeq = snapshot.int("cursor") ?: -1
    val rawProjections = snapshot["projections"] as? JsonObject
    val values = (rawProjections?.get("values") as? JsonObject) ?: rawProjections
    values?.str("title")?.takeIf { it.isNotBlank() }?.let { title = it }
    controlProjection.acceptOpening(rawProjections)
    snapshotTodos = parseTodoItems(values?.get("todos") as? JsonArray)
    applyActionCardsProjection(values?.get("actionCards") as? JsonObject)
    goalState = DshExtensionsProtocol.decodeGoalState(values?.get("goal"))
    agentTeamState = DshExtensionsProtocol.decodeAgentTeamState(values?.get("agentTeam"))
    applyInboxProjection(values?.get("inbox") as? JsonObject)

    val historyRecords = (snapshot["records"] as? JsonArray) ?: (snapshot["events"] as? JsonArray)
    historyRecords?.forEach { el ->
        val recObj = el as? JsonObject ?: return@forEach
        val eventObj = (recObj["event"] as? JsonObject) ?: recObj
        recordDurableEvent(eventObj, fromSnapshot = true)
    }
    boundUserRenderClientIds.keys.retainAll(durableEvents.keys)
    val currentDirectory = durableEvents.values.lastOrNull { it.str("type") == "working-directory/change" }
        ?.let { (it["data"] as? JsonObject ?: it).str("cwd") }
        ?.takeIf { it.startsWith("/") }
    fileLinks.snapshot(durableEvents, currentDirectory)
    steering.restore(durableEvents, inbox["next-step"].orEmpty())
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
    applyContextPressureProjection(values?.get("contextPressure") as? JsonObject)
    if (!running) {
        compacting = false
        terminalPhase = AgentRunPhase.IDLE
    }
    invalidateDurableProjection()
}

private fun DshTranscript.applyContextPressureProjection(obj: JsonObject?) {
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

private fun DshTranscript.applyInboxProjection(inboxObj: JsonObject?) {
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

private fun DshTranscript.recordDurableEvent(event: JsonObject, fromSnapshot: Boolean = false) {
    val seq = event.int("seq") ?: ((if (durableEvents.isEmpty()) 0 else durableEvents.lastKey()) + 1)
    val isNewEvent = fromSnapshot || seq !in durableEvents
    val fresh = !fromSnapshot && isNewEvent && seq > cursorSeq
    durableEvents[seq] = event
    trajectoryNeedsPublish = true
    if (fresh) {
        cursorSeq = seq
        steering.observe(seq, event)
    }

    val data = (event["data"] as? JsonObject) ?: event
    when (event.str("type").orEmpty()) {
        "request/context" -> {
            compacting = false
            data.int("contextWindow")?.takeIf { it > 0 }?.let { contextWindowTokens = it }
        }
        "turn/start" -> {
            if (!fresh && !fromSnapshot) return
            nativeTurn = data.int("turn")
            terminalConfirmed = false
            if (fresh) liveFailures?.beginTurn(conversationId)
            running = true
            compacting = false
            terminalPhase = AgentRunPhase.IDLE
            turnStartedAtMs = event.long("timestamp") ?: event.long("time") ?: System.currentTimeMillis()
        }
        "context/compacting", "compaction/start", "compaction/started", "session/compacting" -> {
            compacting = true
        }
        in DSH_COMPACTION_COMPLETED_EVENTS -> {
            compacting = false
            if (isNewEvent) compactionCount += 1
            val beforeTokens = data.dshCompactionBeforeTokens() ?: contextOccupancyTokens
            val afterTokens = data.dshCompactionAfterTokens()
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
        in DSH_COMPACTION_INTERRUPTED_EVENTS -> {
            compacting = false
        }
        "turn/end" -> {
            val endedTurn = data.int("turn")
            if ((!fresh && !fromSnapshot) || (endedTurn != null && nativeTurn != null && endedTurn != nativeTurn)) return
            running = false
            compacting = false
            val status = (data.str("status") ?: event.str("status"))?.lowercase()
            val failure = event.dshFailure()
            if (fresh && failure != null) {
                liveFailures?.recordDshFailure(conversationId, failure.message, "turn/end", seq, failure.code)
            }
            val reason = data["reason"] as? JsonObject
            terminalPhase = when {
                failure != null -> AgentRunPhase.FAILED
                reason?.str("kind") == "completed" || status == "completed" -> AgentRunPhase.COMPLETED
                status == "cancelled" || status == "canceled" ||
                    (reason?.str("kind") == "aborted" && (reason["reason"] as? JsonObject)?.str("kind") == "user") ->
                    AgentRunPhase.CANCELED
                reason?.str("kind") in setOf("aborted", "blocked", "interrupted", "max-tokens") ||
                    status == "interrupted" || status == "aborted" -> AgentRunPhase.INTERRUPTED
                else -> AgentRunPhase.IDLE
            }
            terminalConfirmed = fresh && nativeTurn != null && endedTurn == nativeTurn && terminalPhase.isTerminal
            clearDraft()
        }
        "turn/error", "session/error" -> {
            val failedTurn = data.int("turn")
            if ((!fresh && !fromSnapshot) || (failedTurn != null && nativeTurn != null && failedTurn != nativeTurn)) return
            terminalConfirmed = fresh && nativeTurn != null && failedTurn == nativeTurn
            running = false
            compacting = false
            terminalPhase = AgentRunPhase.FAILED
            clearDraft()
            if (fresh) {
                event.dshFailure()?.let { failure ->
                    liveFailures?.recordDshFailure(conversationId, failure.message, event.str("type").orEmpty(), seq, failure.code)
                }
            }
        }
        "assistant/message" -> {
            compacting = false
            clearDraft()
        }
        "session/title" -> (data.str("title") ?: event.str("title"))?.takeIf { it.isNotBlank() }?.let { title = it }
        "agent/inbox/spliced" -> if (fresh) applyInboxSplice(data)
        "permission/preset", "approval/policy", "plan/mode", "plan-mode/entered", "plan/enter",
        "plan-mode/exited", "plan/exit", "plan-mode/changed", "plan/state" ->
            controlProjection.acceptLegacyEvent(event.str("type"), data, fromSnapshot)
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
    if (!fromSnapshot) {
        invalidateDurableProjection()
    }
}

private fun DshTranscript.applyInboxSplice(data: JsonObject) {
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

private fun DshTranscript.appendDraftText(delta: String) {
    if (delta.isEmpty()) return
    val last = draftParts.lastOrNull()
    if (last is DraftPart.Text) {
        last.text.append(delta)
    } else {
        draftParts += DraftPart.Text(StringBuilder(delta))
    }
}

private fun DshTranscript.appendDraftReasoning(delta: String) {
    if (delta.isEmpty()) return
    val last = draftParts.lastOrNull()
    if (last is DraftPart.Reasoning) {
        last.text.append(delta)
    } else {
        draftParts += DraftPart.Reasoning(StringBuilder(delta))
    }
}

private fun DshTranscript.getOrCreateDraftTool(callId: String, name: String): DraftPart.ToolCallDraft {
    val existing = draftToolCallsById[callId]
    if (existing != null) {
        if (name.isNotBlank() && existing.name == "tool") existing.name = name
        return existing
    }
    val created = DraftPart.ToolCallDraft(callId, name)
    draftToolCallsById[callId] = created
    draftParts += created
    return created
}

private fun DshTranscript.applyCompactAssistantStreamRecord(record: JsonObject) {
    when (record.str("type")) {
        "text-chunks" -> (record["texts"] as? JsonArray)?.forEach { el ->
            (el as? JsonPrimitive)?.contentOrNull?.let(::appendDraftText)
        }
        "reasoning-chunks" -> (record["texts"] as? JsonArray)?.forEach { el ->
            (el as? JsonPrimitive)?.contentOrNull?.let(::appendDraftReasoning)
        }
        "tool-call-chunks" -> {
            val callId = record.str("id") ?: record.str("callId") ?: record.int("index")?.let { "idx-$it" } ?: return
            val name = record.str("name") ?: "tool"
            val entry = getOrCreateDraftTool(callId, name)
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

private fun DshTranscript.applyAssistantStream(frame: JsonObject) {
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
                running = true
                invalidateDurableProjection()
            }
            clearDraft()
            draftAttemptId = attemptId
            if (attemptId != null && attemptStartTimes.putIfAbsent(attemptId, frameTime) == null) {
                trajectoryNeedsPublish = true
            }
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
        running = true
        invalidateDurableProjection()
    }
    if (attemptId != null && attemptId != draftAttemptId) {
        clearDraft()
        draftAttemptId = attemptId
        if (attemptStartTimes.putIfAbsent(attemptId, frameTime) == null) trajectoryNeedsPublish = true
    }
    val chunk = (inner["chunk"] as? JsonObject) ?: inner
    val isVisibleDelta = when (chunk.str("type")) {
        "text-delta", "reasoning-delta" -> !(chunk.str("delta") ?: chunk.str("text")).isNullOrEmpty()
        "tool-call-delta" -> !(chunk.str("argumentsDelta") ?: chunk.str("delta")).isNullOrEmpty() || !chunk.str("name").isNullOrBlank()
        else -> false
    }
    if (isVisibleDelta) {
        compacting = false
        if (attemptId != null && attemptId !in attemptFirstTokenTimes) {
            attemptFirstTokenTimes[attemptId] = frameTime
            trajectoryNeedsPublish = true
        }
    }
    applyAssistantChunk(chunk)
}

private fun DshTranscript.applyAssistantChunk(chunk: JsonObject) {
    when (chunk.str("type")) {
        "text-delta" -> (chunk.str("delta") ?: chunk.str("text"))?.let(::appendDraftText)
        "reasoning-delta" -> (chunk.str("delta") ?: chunk.str("text"))?.let(::appendDraftReasoning)
        "tool-call-delta" -> {
            val callId = chunk.str("callId") ?: chunk.str("id") ?: chunk.int("index")?.let { "idx-$it" } ?: return
            val name = chunk.str("name") ?: "tool"
            val delta = chunk.str("argumentsDelta") ?: chunk.str("delta") ?: ""
            val entry = getOrCreateDraftTool(callId, name)
            entry.args.append(delta)
        }
        "block-start" -> {
            if (chunk.str("blockType") == "tool-call") {
                val callId = chunk.str("callId") ?: chunk.str("id") ?: chunk.int("index")?.let { "idx-$it" } ?: return
                val name = chunk.str("name") ?: "tool"
                getOrCreateDraftTool(callId, name)
            }
        }
    }
}

internal fun DshTranscript.markInterruptedImpl() {
    val wasRunning = running
    running = false
    compacting = false
    terminalPhase = AgentRunPhase.INTERRUPTED
    terminalConfirmed = false
    clearDraft()
    if (wasRunning) {
        invalidateDurableProjection()
    }
}

internal fun DshTranscript.runSnapshotImpl(
    hasPendingApproval: Boolean,
    hasPendingQuestion: Boolean,
    pendingApprovalCount: Int = if (hasPendingApproval) 1 else 0,
    pendingInputCount: Int = if (hasPendingQuestion) 1 else 0,
    isCompactingOverride: Boolean = false
): AgentRunSnapshot {
    val activeTool = activeToolName()
    val lastDraftPart = draftParts.lastOrNull()
    val phase = when {
        hasPendingApproval -> AgentRunPhase.WAITING_APPROVAL
        hasPendingQuestion -> AgentRunPhase.WAITING_INPUT
        isCompactingOverride || compacting -> AgentRunPhase.COMPACTING
        !running -> terminalPhase
        activeTool != null -> AgentRunPhase.fromToolCategory(classifyToolType(activeTool).toSemanticCategory(activeTool))
        lastDraftPart is DraftPart.Reasoning -> AgentRunPhase.THINKING
        lastDraftPart is DraftPart.Text -> AgentRunPhase.GENERATING
        else -> AgentRunPhase.WAITING_MODEL
    }
    val label = if (running && phase.isActive && !phase.needsAttention && isDshPassiveWaitTool(activeTool)) {
        "后台观察中"
    } else ""
    return AgentRunSnapshot(
        conversationId = conversationId,
        agent = AgentKind.DSH,
        phase = phase,
        label = label,
        targetObject = activeTool.takeIf { phase.isActive && !phase.needsAttention },
        startedAtMs = turnStartedAtMs,
        updatedAtMs = System.currentTimeMillis(),
        pendingApprovalCount = pendingApprovalCount,
        pendingInputCount = pendingInputCount,
        turnId = nativeTurn?.toString(),
        terminalConfirmed = phase.isTerminal && terminalConfirmed,
    )
}

private fun isDshPassiveWaitTool(name: String?): Boolean {
    val n = name?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return false
    return n == "sleep" || n == "wait" || n == "monitor" || n == "watch" ||
        n == "schedulewakeup" || n == "bashoutput" || n == "taskoutput" ||
        n.endsWith("_wait") || n.endsWith("_sleep") || n.endsWith("_monitor") || n.endsWith("_watch")
}

private fun DshTranscript.activeToolName(): String? {
    draftParts.asReversed().firstNotNullOfOrNull {
        (it as? DraftPart.ToolCallDraft)?.name?.takeIf(String::isNotBlank)
    }?.let { return it }
    if (!running) return null
    val finishedCallIds = HashSet<String>()
    for (event in durableEvents.values) {
        if (event.str("type") == "tool/result") {
            val data = (event["data"] as? JsonObject) ?: event
            (data.dshToolReceiptCallId() ?: event.str("callId"))?.let(finishedCallIds::add)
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

internal fun DshTranscript.queuedMessagesImpl(): List<QueuedMessage> {
    val result = ArrayList<QueuedMessage>()
    fun appendTarget(target: String, steering: Boolean) {
        val items = inbox[target] ?: return
        for ((idx, msg) in items.withIndex()) {
            val id = msg.str("id")?.takeIf { it.isNotBlank() }
            val parts = msg["content"] as? JsonArray
            val text = extractPartsByType(parts, "text").trim()
            val attCount = countAttachments(parts)
            result += QueuedMessage(
                id = id ?: "$target-$idx",
                text = text.ifBlank { if (attCount > 0) "[$attCount 个附件]" else "" },
                attachmentCount = attCount,
                canSendNow = id != null && !steering,
                canDelete = id != null,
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

private fun DshTranscript.clearDraft() {
    draftAttemptId = null
    draftParts.clear()
    draftToolCallsById.clear()
}
