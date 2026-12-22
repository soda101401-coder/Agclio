package ai.antigem.data.agent.codex

import ai.antigem.data.agent.codex.CodexTranscript.Companion.MAX_OUTPUT
import ai.antigem.data.agent.codex.CodexTranscript.Companion.PLAN_TYPE
import ai.antigem.data.agent.codex.CodexTranscript.Companion.USAGE_KEYS
import ai.antigem.data.agent.codex.CodexTranscript.Companion.planKey
import ai.antigem.data.agent.codex.CodexTranscript.Item
import ai.antigem.data.agent.codex.CodexTranscript.ModelReroute
import ai.antigem.data.agent.codex.CodexTranscript.SafetyBufferingState
import ai.antigem.data.agent.codex.CodexTranscript.Turn
import ai.antigem.data.agent.opencode.a
import ai.antigem.data.agent.opencode.bool
import ai.antigem.data.agent.opencode.long
import ai.antigem.data.agent.opencode.o
import ai.antigem.data.agent.opencode.obj
import ai.antigem.data.agent.opencode.str
import ai.antigem.domain.model.ContextCompactionRecord
import ai.antigem.domain.model.MetricSource
import ai.antigem.domain.model.TurnUsageStats
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

// ------------------------------------------------------------------ history

/** Replaces everything with stored turns (oldest first). [active]: the thread has a turn running. */
internal fun CodexTranscript.loadHistoryImpl(stored: List<JsonObject>, active: Boolean) {
    cachedUsageSummary = null
    // usage and model of turns seen live survive a reload (history has neither; [applyMeta] adds Codex's record)
    val previous = LinkedHashMap(turns)
    completedProjections.clear()
    turns.clear()
    for (t in stored) {
        val turn = turnOf(t)
        previous[turn.id]?.let { p ->
            restoreAgentMessagePhases(turn, p)
            restoreObservedHookRuns(turn, p)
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
        isCompacting = false
        clearTransientTurnStates()
    }
    // prompts sent a moment ago stay until their user message shows up
    if (localPrompts.isNotEmpty()) {
        for (turn in turns.reversed().values) {
            removeEchoedLocalPrompts(turn)
            if (localPrompts.isEmpty()) break
        }
    }
    for (t in turns.values) finishStreaming(t, t.status == "inProgress")
}

/** Reconcile only the completed turn, keeping all earlier live/history state. */
internal fun CodexTranscript.mergeCompletedTurnImpl(stored: JsonObject): Boolean {
    val id = stored.str("id") ?: return false
    val previous = turns[id] ?: return false
    if (stored.str("status") !in setOf("completed", "failed", "interrupted") ||
        previous.status == "inProgress" || stored.a("items") == null) return false
    val replacement = turnOf(stored)
    if (previous.items.values.any { it.type != HOOK_RUN_ITEM && it.id !in replacement.items }) return false
    restoreObservedHookRuns(replacement, previous)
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
    removeEchoedLocalPrompts(replacement)
    return true
}

private fun CodexTranscript.removeEchoedLocalPrompts(turn: Turn) {
    if (localPrompts.isEmpty()) return
    for (item in turn.items.values) {
        val clientId = item.json.str("clientId") ?: continue
        if (localPrompts.remove(clientId) != null && localPrompts.isEmpty()) return
    }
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

private fun CodexTranscript.turnOf(t: JsonObject): Turn {
    val turn = Turn(t.str("id").orEmpty())
    applyTurnFields(turn, t)
    for (it in t.a("items").orEmpty()) {
        val o = it.obj() ?: continue
        val item = itemOf(o)
        turn.items[item.id] = item
    }
    return turn
}

private fun CodexTranscript.applyTurnFields(turn: Turn, t: JsonObject) {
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

private fun CodexTranscript.turn(id: String?): Turn? {
    if (id.isNullOrBlank()) return null
    return turns.getOrPut(id) {
        historyLifecycleRevision++
        Turn(id).also { it.startedAt = System.currentTimeMillis() }
    }
        .also { it.projectionVersion++ }
}

private fun CodexTranscript.item(turnId: String?, itemId: String?, type: String): Item? {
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
internal fun CodexTranscript.applyImpl(method: String, p: JsonObject): Boolean {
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
                if (other.rootTurnId == turn.id &&
                    (other.status == "inProgress" || other.status == UNCONFIRMED_TURN_STATUS)
                ) {
                    other.status = turn.status
                    other.turnUsage?.let { tu -> other.turnUsage = tu.copy(isLive = false) }
                    finishStreaming(other, false)
                }
            }
        }
        "thread/compacted" -> {
            val changed = isCompacting || awaitingStart
            isCompacting = false
            awaitingStart = false
            cachedUsageSummary = null
            return changed
        }
        "item/started", "item/completed" -> {
            val o = p.o("item") ?: return false
            val compactionCompleted = method == "item/completed" && o.str("type") == "contextCompaction"
            if (compactionCompleted) {
                isCompacting = false
                cachedUsageSummary = null
            }
            val t = turn(turnId) ?: return compactionCompleted
            val id = o.str("id") ?: return compactionCompleted
            val existing = t.items[id]
            if (existing == null) t.items[id] = itemOf(o) else fillFromJson(existing, o)
            val it = t.items[id]!!
            it.streaming = method == "item/started"
            if (it.type == "userMessage") {
                it.json.str("clientId")?.let { cid -> localPrompts.remove(cid) }
            }
            if (it.type == "contextCompaction") {
                if (method == "item/started") {
                    if (existing == null) it.contextBeforeCompaction = lastContextTokens
                    isCompacting = true
                } else {
                    isCompacting = false
                    cachedUsageSummary = null
                    compactionRecords.add(
                        ContextCompactionRecord(
                            timestampMs = it.completedAt ?: System.currentTimeMillis(),
                            beforeTokens = if (existing == null) lastContextTokens else it.contextBeforeCompaction,
                            afterTokens = it.contextAfterCompaction,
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
        "hook/started", "hook/completed" -> return applyHookRun(p, started = method == "hook/started")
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
            val usage = p.o("tokenUsage") ?: return false
            val total = usage.o("total") ?: return false
            val last = usage.o("last")
            val now = System.currentTimeMillis()
            usage.long("modelContextWindow")?.toInt()?.takeIf { it > 0 }?.let { modelContextWindow = it }
            t.projectionVersion++
            // Codex's local context estimate has only last.totalTokens; it is not another model request.
            val contextEstimate = last.long("totalTokens")?.takeIf { it in 1..Int.MAX_VALUE }?.toInt()
            if (contextEstimate != null && last.long("inputTokens") == 0L &&
                USAGE_KEYS.all { it == "totalTokens" || (last.long(it) ?: 0L) == 0L }
            ) {
                lastContextTokens = contextEstimate
                lastContextUpdatedAtMs = now
                t.items.values.lastOrNull { it.type == "contextCompaction" && it.streaming }
                    ?.contextAfterCompaction = contextEstimate
                return true
            }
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
            val hadTransient = isCompacting || awaitingStart
            isCompacting = false
            awaitingStart = false
            clearTransientTurnStates()
            val t = turnId?.let { turns[it] } ?: turns.values.lastOrNull { it.status == "inProgress" }
            if (t == null) return hadTransient
            t.projectionVersion++
            p.o("error")?.let { t.error = it }
            if (t.status == "inProgress") {
                t.status = "failed"
                t.turnUsage?.let { tu -> t.turnUsage = tu.copy(isLive = false) }
                finishStreaming(t, false)
            }
        }
        else -> return false
    }
    return true
}

/** Codex's record of each turn (model, token use, duration), which history leaves out. */
internal fun CodexTranscript.applyMetaImpl(meta: Map<String, CodexTurnMeta>) {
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

private const val UNCONFIRMED_TURN_STATUS = "unconfirmed"

/** Thread inactivity settles the display, not the outcome of any turn. */
internal fun CodexTranscript.settleAllImpl() {
    awaitingStart = false
    isCompacting = false
    clearTransientTurnStates()
    for (t in turns.values) if (t.status == "inProgress") {
        t.status = UNCONFIRMED_TURN_STATUS
        t.turnUsage?.let { tu -> t.turnUsage = tu.copy(isLive = false) }
        finishStreaming(t, false)
    }
    dropPendingSupplements()
}

private fun finishStreaming(t: Turn, running: Boolean) {
    t.projectionVersion++
    for (it in t.items.values) {
        if (!running) it.streaming = false
    }
}
