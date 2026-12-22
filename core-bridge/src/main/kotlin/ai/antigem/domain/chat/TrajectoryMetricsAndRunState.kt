package ai.antigem.domain.chat

import ai.antigem.domain.chat.TrajectoryEngine.UsageInputs
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.ChatTurn
import ai.antigem.domain.model.ContextCompactionRecord
import ai.antigem.domain.model.ContextTokenGroup
import ai.antigem.domain.model.MetricSource
import ai.antigem.domain.model.MetricValue
import ai.antigem.domain.model.ModelRequestUsage
import ai.antigem.domain.model.ModelUsageRecord
import ai.antigem.domain.model.OperationSummaryCount
import ai.antigem.domain.model.SessionUsageSummary
import ai.antigem.domain.model.ToolSemanticCategory
import ai.antigem.domain.model.ToolType
import ai.antigem.domain.model.TurnUsageStats
import ai.antigem.domain.model.toSemanticCategory
import exa.language_server_pb.AgentStateUpdate
import exa.language_server_pb.CascadeRunStatus
import exa.language_server_pb.ConversationCostSummary
import exa.language_server_pb.CortexStepStatus
import exa.language_server_pb.CortexStepType
import exa.language_server_pb.Duration
import exa.language_server_pb.ExecutorTerminationReason
import exa.language_server_pb.HookStatus
import exa.language_server_pb.Step
import exa.language_server_pb.Timestamp
import exa.language_server_pb.TurnCostSummary

internal fun TrajectoryEngine.applyCostSummary(summary: ConversationCostSummary) {
    val sessionCost = summary.total?.cumulative_total?.estimated_cost_usd
        ?.takeIf { it > 0f }?.toDouble()
        ?: summary.total?.turn?.estimated_cost_usd
            ?.takeIf { it > 0f }?.toDouble()
    if (sessionCost != null) {
        latestSessionCostUsd = sessionCost
    }
    for ((key, turnSummary) in summary.turn_costs) {
        val turnCost = extractTurnCostUsd(turnSummary)
        if (turnCost != null) {
            turnCostByKey[key] = turnCost
        }
    }
}

internal fun extractTurnCostUsd(summary: TurnCostSummary): Double? {
    val turnCost = summary.turn?.estimated_cost_usd?.takeIf { it > 0f }?.toDouble()
    val subagentCost = summary.subagent?.estimated_cost_usd?.takeIf { it > 0f }?.toDouble()
    return when {
        turnCost != null && subagentCost != null -> turnCost + subagentCost
        turnCost != null -> turnCost
        subagentCost != null -> subagentCost
        else -> summary.cumulative_total?.estimated_cost_usd?.takeIf { it > 0f }?.toDouble()
    }
}

internal fun TrajectoryEngine.resolveTurnCostUsd(turnId: String, assistantTurnIndex: Int): Double? {
    if (turnCostByKey.isEmpty()) return null
    val startStepKey = turnId.substringAfterLast('_', "")
    return turnCostByKey[turnId]
        ?: turnCostByKey[assistantTurnIndex.toString()]
        ?: startStepKey.takeIf { it.isNotEmpty() }?.let { turnCostByKey[it] }
}

internal fun TrajectoryEngine.applyTurnCosts(turns: List<ChatTurn>): List<ChatTurn> {
    if (turnCostByKey.isEmpty()) return turns
    var assistantIdx = 0
    var changed = false
    val updated = turns.map { turn ->
        if (turn is ChatTurn.Assistant) {
            val idx = assistantIdx++
            val existingUsage = turn.turnUsage
            if (existingUsage != null && existingUsage.costUsd == null) {
                val cost = resolveTurnCostUsd(turn.turnId, idx)
                if (cost != null) {
                    changed = true
                    val enriched = existingUsage.copy(costUsd = cost)
                    turn.copy(
                        turnUsage = enriched,
                        tokenUsage = enriched.toLegacyTokenUsage()
                    )
                } else {
                    turn
                }
            } else {
                turn
            }
        } else {
            turn
        }
    }
    return if (changed) updated else turns
}

/** The model that generated a turn: the last step that names one (the enum name, as in AiModel.id). */
internal fun turnModel(steps: Iterable<Step>): String? {
    var model: String? = null
    for (step in steps) stepModel(step)?.let { model = it }
    return model
}

/**
 * The model that wrote a step (the enum name, as in AiModel.id). Cloud chats (Remote Agents) always report
 * MODEL_GOOGLE_GEMINI_INTERNAL_BYOM; the real model is in `model_info` ("gemini-4-argon-medium"), mapped back to
 * the listed model, else shown as a readable name ("Gemini 4 Argon (Medium)").
 */
internal fun stepModel(step: Step): String? {
    val meta = step.metadata ?: return null
    val gen = meta.generator_model.name.takeUnless { it.contains("UNSPECIFIED") } ?: return null
    if (gen != "MODEL_GOOGLE_GEMINI_INTERNAL_BYOM") return gen
    val cloudName = meta.model_info?.display_name?.takeIf { it.isNotBlank() } ?: meta.model_info?.model_name?.takeIf { it.isNotBlank() }
        ?: return null
    return ai.antigem.data.remote.services.AgyModelService.modelEnumForCloudName(cloudName) ?: readableModelName(cloudName)
}

/** "gemini-3.8-flash-high" → "Gemini 3.8 Flash (High)". */
internal fun readableModelName(slug: String): String {
    val parts = slug.split('-').filter { it.isNotBlank() }
    val levels = setOf("low", "medium", "high", "minimal", "max", "xhigh")
    val level = parts.lastOrNull()?.takeIf { it.lowercase() in levels }
    val words = (if (level != null) parts.dropLast(1) else parts).joinToString(" ") { w -> w.replaceFirstChar { it.uppercaseChar() } }
    return if (level != null) "$words (${level.replaceFirstChar { it.uppercaseChar() }})" else words
}

internal fun parseTimestampToMillis(ts: Timestamp?): Long? {
    if (ts == null) return null
    return (ts.seconds * 1000L) + (ts.nanos / 1_000_000L)
}

internal fun parseDurationToMillis(duration: Duration?): Long? {
    if (duration == null) return null
    return (duration.seconds * 1000L) + (duration.nanos / 1_000_000L)
}

/**
 * Calculates consistent per-turn usage stats across all completed PLANNER_RESPONSE steps
 * in a turn (same scope for input, output, reasoning, cacheRead, cacheWrite).
 */
internal fun computeTurnUsageStats(
    turnId: String,
    steps: Iterable<Step>,
    isLive: Boolean
): TurnUsageStats? {
    val allStepsList = steps.toList()
    val plannerSteps = ArrayList<Step>()
    var earliestStart: Long? = null
    var latestEnd: Long? = null
    for (step in allStepsList) {
        val metadata = step.metadata
        if (step.type == CortexStepType.CORTEX_STEP_TYPE_PLANNER_RESPONSE &&
            step.status == CortexStepStatus.CORTEX_STEP_STATUS_DONE && metadata?.model_usage != null
        ) plannerSteps.add(step)

        val start = parseTimestampToMillis(metadata?.created_at) ?: parseTimestampToMillis(metadata?.started_at)
        val end = parseTimestampToMillis(metadata?.completed_at) ?: parseTimestampToMillis(metadata?.finished_generating_at)
        if (start != null && (earliestStart == null || start < earliestStart)) earliestStart = start
        if (end != null && (latestEnd == null || end > latestEnd)) latestEnd = end
    }
    val durationMs = if (earliestStart != null && latestEnd != null && latestEnd >= earliestStart) {
        latestEnd - earliestStart
    } else 0L

    if (plannerSteps.isEmpty() && durationMs == 0L) return null

    val now = System.currentTimeMillis()
    val requests = plannerSteps.mapIndexedNotNull { idx, step ->
        val usage = step.metadata?.model_usage ?: return@mapIndexedNotNull null
        val reqInput = usage.input_tokens.toInt().coerceAtLeast(0)
        val rawOutput = usage.output_tokens.toInt().coerceAtLeast(0)
        val rawThinking = usage.thinking_output_tokens.toInt().coerceAtLeast(0)
        val rawResponse = usage.response_output_tokens.toInt().coerceAtLeast(0)
        val reqCacheRead = usage.cache_read_tokens.toInt().coerceAtLeast(0)
        val reqCacheWrite = usage.cache_write_tokens.toInt().coerceAtLeast(0)

        val (visibleOutput, reasoningTokens) = when {
            rawResponse > 0 -> rawResponse to rawThinking
            rawThinking > 0 && rawOutput >= rawThinking -> (rawOutput - rawThinking) to rawThinking
            else -> rawOutput to rawThinking
        }

        val reqStart = parseTimestampToMillis(step.metadata?.started_at) ?: parseTimestampToMillis(step.metadata?.created_at)
        val reqEnd = parseTimestampToMillis(step.metadata?.completed_at) ?: parseTimestampToMillis(step.metadata?.finished_generating_at)
        val reqDuration = if (reqStart != null && reqEnd != null && reqEnd >= reqStart) reqEnd - reqStart else 0L
        val reqModel = stepModel(step) ?: usage.model.name.takeUnless { it.contains("UNSPECIFIED") }
        val reqCost = step.metadata?.model_cost?.takeIf { it > 0f }?.toDouble()
        val reqId = usage.response_id.ifBlank { usage.message_id.ifBlank { "${turnId}_req_$idx" } }

        ModelRequestUsage(
            requestId = reqId,
            modelId = reqModel,
            inputTokens = reqInput,
            outputTokens = visibleOutput,
            reasoningTokens = reasoningTokens,
            cacheReadTokens = reqCacheRead,
            cacheWriteTokens = reqCacheWrite,
            contextTokens = reqInput + reqCacheRead + reqCacheWrite,
            durationMs = reqDuration,
            costUsd = reqCost,
            timestampMs = reqEnd ?: reqStart ?: now,
            source = MetricSource.EXACT
        )
    }

    val inputTokens = requests.sumOf { it.inputTokens }
    val outputTokens = requests.sumOf { it.outputTokens }
    val reasoningTokens = requests.sumOf { it.reasoningTokens }
    val cacheReadTokens = requests.sumOf { it.cacheReadTokens }
    val cacheWriteTokens = requests.sumOf { it.cacheWriteTokens }

    if (inputTokens == 0 && outputTokens == 0 && reasoningTokens == 0 &&
        cacheReadTokens == 0 && cacheWriteTokens == 0 && durationMs == 0L
    ) {
        return null
    }

    val totalCost = requests.mapNotNull { it.costUsd }.takeIf { it.isNotEmpty() }?.sum()
    val generatedTokens = outputTokens + reasoningTokens
    val tokensPerSecond = if (durationMs > 0L && generatedTokens > 0) {
        (generatedTokens.toDouble() * 1000.0) / durationMs.toDouble()
    } else null

    return TurnUsageStats(
        turnId = turnId,
        modelId = turnModel(allStepsList),
        inputTokens = inputTokens,
        outputTokens = outputTokens,
        reasoningTokens = reasoningTokens,
        cacheReadTokens = cacheReadTokens,
        cacheWriteTokens = cacheWriteTokens,
        requestCount = requests.size,
        durationMs = durationMs,
        tokensPerSecond = tokensPerSecond,
        costUsd = totalCost,
        source = MetricSource.EXACT,
        updatedAtMs = latestEnd ?: now,
        isLive = isLive,
        requests = requests
    )
}

internal fun isStepStatusActive(status: CortexStepStatus): Boolean =
    status == CortexStepStatus.CORTEX_STEP_STATUS_RUNNING ||
        status == CortexStepStatus.CORTEX_STEP_STATUS_PENDING ||
        status == CortexStepStatus.CORTEX_STEP_STATUS_GENERATING ||
        status == CortexStepStatus.CORTEX_STEP_STATUS_QUEUED

internal fun isStepStatusExecuting(status: CortexStepStatus): Boolean =
    status == CortexStepStatus.CORTEX_STEP_STATUS_RUNNING ||
        status == CortexStepStatus.CORTEX_STEP_STATUS_GENERATING

private fun formatHookDisplayName(hook: HookStatus?): String? {
    if (hook == null) return null
    hook.hook_name.takeIf { it.isNotBlank() }?.let { return it }
    return hook.hook_type.name
        .takeUnless { it == "HOOK_TYPE_UNSPECIFIED" }
        ?.removePrefix("HOOK_TYPE_")
        ?.lowercase()
        ?.replace('_', ' ')
}

private val RATE_LIMIT_TOKENS = listOf(
    "429", "rate limit", "rate_limit", "ratelimit",
    "too many requests", "resource_exhausted", "resource exhausted", "quota"
)

private fun isRateLimitError(update: AgentStateUpdate, activeSteps: Collection<Step>): Boolean {
    val lastErr = update.main_trajectory_update?.last_step_error.realError()
        ?: activeSteps.lastOrNull()?.let { it.error_message?.error.realError() ?: it.error.realError() }
    if (lastErr?.error_code == 429) return true
    val execErr = update.main_trajectory_update?.executor_metadatas_update?.executor_metadatas?.lastOrNull()?.execution_error
        ?: update.executor_metadata?.execution_error
    val combined = listOfNotNull(lastErr?.short_error, lastErr?.user_error_message, lastErr?.model_error_message, lastErr?.full_error, execErr)
        .joinToString(" ").lowercase()
    return RATE_LIMIT_TOKENS.any { combined.contains(it) }
}

private fun TrajectoryEngine.summarizeLiveSubagentActivity(): Pair<Int, String?> {
    if (subtrajectorySteps.isEmpty()) return 0 to null
    val activeEntries = subtrajectorySteps.entries.filter { (subId, steps) ->
        when (subtrajectoryStatuses[subId]) {
            CascadeRunStatus.CASCADE_RUN_STATUS_RUNNING,
            CascadeRunStatus.CASCADE_RUN_STATUS_BUSY,
            CascadeRunStatus.CASCADE_RUN_STATUS_CANCELING -> true
            CascadeRunStatus.CASCADE_RUN_STATUS_IDLE -> false
            else -> steps.values.any { isStepStatusActive(it.status) }
        }
    }
    if (activeEntries.isEmpty()) return 0 to null
    val (_, latestSteps) = activeEntries.last()
    val entries = latestSteps.entries
    val targetEntry = entries.asSequence().filter { isStepStatusActive(it.value.status) }.maxByOrNull { it.key }
        ?: entries.maxByOrNull { it.key }
    val summary = targetEntry?.let { (stepIdx, step) ->
        val tb = step.task_boundary
        when {
            tb != null && (tb.task_status.isNotBlank() || tb.task_name.isNotBlank()) ->
                tb.task_status.ifBlank { tb.task_name }
            step.type == CortexStepType.CORTEX_STEP_TYPE_PLANNER_RESPONSE || step.planner_response != null -> when {
                !step.planner_response?.response.isNullOrBlank() -> "子智能体生成回复"
                !step.planner_response?.thinking.isNullOrBlank() -> "子智能体思考中"
                else -> "子智能体等待模型"
            }
            else -> extractToolCallFromStep(step, stepIdx)?.let { tc ->
                val detail = tc.command.takeIf { it.isNotBlank() }
                if (detail != null) "${tc.name}: ${detail.take(48)}" else tc.name
            }
        }
    }?.takeIf { it.isNotBlank() } ?: "子智能体执行中"
    val finalText = if (activeEntries.size > 1) "$summary (+${activeEntries.size - 1})" else summary
    return activeEntries.size to finalText
}

private fun TrajectoryEngine.resolveStepPhase(stepIdx: Int, step: Step, activeSlashCommand: String?): Triple<AgentRunPhase, String, String?> = when {
    step.type == CortexStepType.CORTEX_STEP_TYPE_INVOKE_SUBAGENT ||
        step.type == CortexStepType.CORTEX_STEP_TYPE_BROWSER_SUBAGENT ->
        Triple(AgentRunPhase.DELEGATING, "", extractToolCallFromStep(step, stepIdx)?.command?.takeIf { it.isNotBlank() })
    step.type == CortexStepType.CORTEX_STEP_TYPE_PLANNER_RESPONSE || step.planner_response != null -> {
        val pr = step.planner_response
        val p = when {
            !pr?.response.isNullOrBlank() -> AgentRunPhase.GENERATING
            !pr?.thinking.isNullOrBlank() -> AgentRunPhase.THINKING
            else -> AgentRunPhase.WAITING_MODEL
        }
        Triple(p, if (p == AgentRunPhase.WAITING_MODEL && activeSlashCommand != null) "正在执行 /$activeSlashCommand" else "", null)
    }
    else -> extractToolCallFromStep(step, stepIdx)?.let { tc ->
        Triple(AgentRunPhase.fromToolCategory(tc.toolType.toSemanticCategory(tc.name, tc.command)), "", tc.command.takeIf { it.isNotBlank() })
    } ?: Triple(AgentRunPhase.WAITING_MODEL, "", null)
}

internal fun TrajectoryEngine.activeSlashCommand(): String? = parseLeadingSlashCommand(
    pendingUserTurn?.text
        ?: completedTurns.lastOrNull { it is ChatTurn.User && !it.isSupplement }?.let { (it as ChatTurn.User).text }
)

internal fun TrajectoryEngine.currentRunCompacting(slashCommand: String?): Boolean {
    if (!isRunning) return false
    val steps = activeStepsMap.values
    return steps.any {
        it.type == CortexStepType.CORTEX_STEP_TYPE_CHECKPOINT && isStepStatusActive(it.status)
    } || (slashCommand == "compact" && steps.none { step ->
        isStepStatusActive(step.status) &&
            step.type != CortexStepType.CORTEX_STEP_TYPE_CHECKPOINT &&
            step.type != CortexStepType.CORTEX_STEP_TYPE_USER_INPUT &&
            (step.type != CortexStepType.CORTEX_STEP_TYPE_PLANNER_RESPONSE || !step.planner_response?.response.isNullOrBlank())
    })
}

internal fun TrajectoryEngine.updateContextWindowState(update: AgentStateUpdate, isCompacting: Boolean) {
    val now = System.currentTimeMillis()
    val prev = _contextState.value
    val cwu = update.context_window_usage
    val prevTokens = prev.currentTokens.value
    val completedCheckpoints = update.compaction_info?.compacted_at_step_indices.orEmpty() +
        activeStepsMap.entries.asSequence().filter { (_, step) ->
            step.type == CortexStepType.CORTEX_STEP_TYPE_CHECKPOINT &&
                step.status == CortexStepStatus.CORTEX_STEP_STATUS_DONE
        }.map { it.key }.toList()
    val compactedThrough = maxOf(seenCompactedStepIndices.maxOrNull() ?: -1, completedCheckpoints.maxOrNull() ?: -1)
    val estimatedAfter = cwu?.estimated_after_compaction == true && !lastEstimatedAfterCompaction
    val nativeStep = cwu?.let { usage ->
        if (!estimatedAfter) usage.last_step_index
        else maxOf(usage.last_step_index, compactedThrough,
            activeStepsMap.entries.lastOrNull { it.value.type == CortexStepType.CORTEX_STEP_TYPE_CHECKPOINT }?.key ?: -1)
    } ?: -1
    val previousStep = contextTokenStepIndex
    val nativeTokens = cwu?.estimated_tokens_used?.takeIf {
        it > 0 && nativeStep >= maxOf(previousStep, compactedThrough)
    }
    var recordedCompactionThisFrame = false

    // 1. Track explicit compaction step indices from daemon
    update.compaction_info?.compacted_at_step_indices?.forEach { idx ->
        if (seenCompactedStepIndices.add(idx)) {
            compactionRecords.add(
                ContextCompactionRecord(
                    timestampMs = now,
                    beforeTokens = prevTokens,
                    afterTokens = nativeTokens?.takeIf { nativeStep >= idx },
                    summary = "上下文已压缩 (step #$idx)"
                )
            )
            recordedCompactionThisFrame = true
        }
    }

    // 2. Track completed checkpoint steps in activeStepsMap
    for ((stepIdx, step) in activeStepsMap) {
        if (step.type == CortexStepType.CORTEX_STEP_TYPE_CHECKPOINT &&
            step.status == CortexStepStatus.CORTEX_STEP_STATUS_DONE &&
            seenCompactedStepIndices.add(stepIdx)
        ) {
            compactionRecords.add(
                ContextCompactionRecord(
                    timestampMs = parseTimestampToMillis(step.metadata?.completed_at) ?: now,
                    beforeTokens = prevTokens,
                    afterTokens = nativeTokens?.takeIf { nativeStep >= stepIdx },
                    summary = "上下文已压缩"
                )
            )
            recordedCompactionThisFrame = true
        }
    }

    // 3. Track estimated_after_compaction edge transition
    if (cwu != null && nativeStep >= maxOf(previousStep, compactedThrough)) {
        if (cwu.estimated_after_compaction && !lastEstimatedAfterCompaction && !recordedCompactionThisFrame) {
            compactionRecords.add(
                ContextCompactionRecord(
                    timestampMs = now,
                    beforeTokens = prevTokens,
                    afterTokens = nativeTokens,
                    summary = "上下文已压缩"
                )
            )
        }
        lastEstimatedAfterCompaction = cwu.estimated_after_compaction
    }

    val currentModel = turnModel(activeStepsMap.values)
        ?: (completedTurns.lastOrNull { it is ChatTurn.Assistant } as? ChatTurn.Assistant)?.modelId
        ?: prev.modelId

    val planner = if (nativeTokens == null) activeStepsMap.entries.asSequence().filter { (index, step) ->
        index > maxOf(previousStep, compactedThrough) &&
            step.type == CortexStepType.CORTEX_STEP_TYPE_PLANNER_RESPONSE && step.metadata?.model_usage != null
    }.maxByOrNull { it.key } else null
    val plannerTokens = planner?.value?.metadata?.model_usage?.let {
        (it.input_tokens + it.cache_read_tokens + it.cache_write_tokens).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
    }?.takeIf { it > 0 }
    val occupied = when {
        nativeTokens != null -> {
            contextTokenStepIndex = nativeStep
            MetricValue.estimated(nativeTokens, now)
        }
        planner != null && plannerTokens != null -> {
            contextTokenStepIndex = planner.key
            MetricValue.lastKnown(plannerTokens, now)
        }
        compactedThrough > previousStep -> MetricValue.unknown()
        !prev.currentTokens.isKnown && compactedThrough < 0 -> {
            val historyTokens = (completedTurns.lastOrNull { it is ChatTurn.Assistant } as? ChatTurn.Assistant)
                ?.turnUsage?.requests?.lastOrNull()?.contextTokens?.takeIf { it > 0 }
            historyTokens?.let { MetricValue.lastKnown(it, now) } ?: prev.currentTokens
        }
        else -> prev.currentTokens
    }
    val groups = if (cwu != null && nativeTokens != null) cwu.token_groups.filter { it.num_tokens > 0 }.map { group ->
        val category = group.type.name.removePrefix("TOKEN_TYPE_")
        ContextTokenGroup(group.name.ifBlank { category.lowercase() }, group.num_tokens, category)
    } else emptyList()

    _contextState.value = prev.copy(
        currentTokens = occupied,
        maxContextTokens = cwu?.max_context_tokens?.takeIf { it > 0 }?.let { MetricValue.exact(it, now) } ?: prev.maxContextTokens,
        isCompacting = isCompacting,
        compactionCount = compactionRecords.size,
        lastCompaction = compactionRecords.lastOrNull(),
        tokenGroups = when {
            groups.isNotEmpty() -> groups
            compactedThrough > previousStep || estimatedAfter -> emptyList()
            else -> prev.tokenGroups
        },
        modelId = currentModel,
        updatedAtMs = now
    )
}

internal fun TrajectoryEngine.updateSessionUsageSummary(currentTurns: List<ChatTurn>) {
    val turnUsages = currentTurns.mapNotNull { (it as? ChatTurn.Assistant)?.turnUsage }

    if (turnUsages.isEmpty() && compactionRecords.isEmpty() && latestSessionCostUsd == null) {
        lastUsageInputs = null
        _sessionUsage.value = SessionUsageSummary.EMPTY.copy(conversationId = conversationId)
        return
    }

    val previous = lastUsageInputs
    if (previous != null && previous.conversationId == conversationId &&
        previous.turns == turnUsages && previous.sessionCost == latestSessionCostUsd &&
        previous.compactions == compactionRecords &&
        previous.modelNames.all { (id, name) -> modelDisplayName(id) == name }) return

    val now = System.currentTimeMillis()

    val totalInput = turnUsages.sumOf { it.inputTokens.toLong() }
    val totalOutput = turnUsages.sumOf { it.outputTokens.toLong() }
    val totalReasoning = turnUsages.sumOf { it.reasoningTokens.toLong() }
    val totalCacheRead = turnUsages.sumOf { it.cacheReadTokens.toLong() }
    val totalCacheWrite = turnUsages.sumOf { it.cacheWriteTokens.toLong() }
    val totalRequests = turnUsages.sumOf { it.requestCount }
    val totalDuration = turnUsages.sumOf { it.durationMs }
    val costs = turnUsages.mapNotNull { it.costUsd }
    val summedTurnCost = if (costs.isNotEmpty()) costs.sum() else null
    val totalCost = latestSessionCostUsd?.takeIf { it > 0.0 } ?: summedTurnCost

    val allRequests = turnUsages.flatMap { it.requests }
    val modelNames = allRequests.mapNotNull { it.modelId?.takeIf(String::isNotBlank) }
        .distinct().associateWith(modelDisplayName)
    val fallbackModelName = turnModel(activeStepsMap.values)?.takeIf(String::isNotBlank)?.let(modelDisplayName)
        ?: modelNames.values.singleOrNull()
        ?: "Unknown"
    val modelRecords = allRequests
        .groupBy { req -> req.modelId?.takeIf(String::isNotBlank)?.let(modelNames::get) ?: fallbackModelName }
        .map { (modelName, reqs) ->
            val modelCosts = reqs.mapNotNull { it.costUsd }
            ModelUsageRecord(
                modelId = modelName,
                requestCount = reqs.size,
                inputTokens = reqs.sumOf { it.inputTokens },
                outputTokens = reqs.sumOf { it.outputTokens },
                reasoningTokens = reqs.sumOf { it.reasoningTokens },
                cacheReadTokens = reqs.sumOf { it.cacheReadTokens },
                cacheWriteTokens = reqs.sumOf { it.cacheWriteTokens },
                costUsd = if (modelCosts.isNotEmpty()) modelCosts.sum() else null
            )
        }

    lastUsageInputs = UsageInputs(conversationId, turnUsages, latestSessionCostUsd,
        compactionRecords.toList(), modelNames)
    _sessionUsage.value = SessionUsageSummary(
        conversationId = conversationId,
        totalInputTokens = totalInput,
        totalOutputTokens = totalOutput,
        totalReasoningTokens = totalReasoning,
        totalCacheReadTokens = totalCacheRead,
        totalCacheWriteTokens = totalCacheWrite,
        totalRequests = totalRequests,
        totalDurationMs = totalDuration,
        totalCostUsd = totalCost,
        source = if (turnUsages.isNotEmpty() || latestSessionCostUsd != null) MetricSource.EXACT else MetricSource.UNKNOWN,
        modelRecords = modelRecords,
        compactionRecords = compactionRecords.toList(),
        updatedAtMs = now
    )
}

internal fun TrajectoryEngine.updateRunState(
    update: AgentStateUpdate,
    liveTerminationReason: ExecutorTerminationReason?,
    activeSlashCommand: String?,
    isCompacting: Boolean,
) {
    val now = System.currentTimeMillis()
    val sortedActiveSteps = activeStepsMap.toSortedMap()
    val turnId = trajectoryId.takeIf { it.isNotBlank() }?.let { "$it:$activeTurnStartStep" }

    val activeBgTasks = allActiveBackgroundTasks()
    val activeBgCount = activeBgTasks.size
    val primaryBgSummary = activeBgTasks.lastOrNull()?.task_snapshot?.let { snap ->
        snap.tool_summary.takeIf { it.isNotBlank() } ?: snap.description.takeIf { it.isNotBlank() }
    }

    if (isRunning || isCanceling || isWaitingInteraction || activeBgCount > 0) {
        hadActiveRunInSession = true
        if (activeTurnStartedAtMs == null) {
            activeTurnStartedAtMs = sortedActiveSteps.values
                .mapNotNull { parseTimestampToMillis(it.metadata?.created_at) ?: parseTimestampToMillis(it.metadata?.started_at) }
                .minOrNull()
                ?: activeBgTasks.mapNotNull { parseTimestampToMillis(it.task_snapshot?.start_time) }.minOrNull()
                ?: now
        }
    }

    val completedSteps = sortedActiveSteps.values.count { it.status == CortexStepStatus.CORTEX_STEP_STATUS_DONE }
    val stepActiveSubagentCount = sortedActiveSteps.values.count {
        (it.type == CortexStepType.CORTEX_STEP_TYPE_INVOKE_SUBAGENT ||
            it.type == CortexStepType.CORTEX_STEP_TYPE_BROWSER_SUBAGENT) &&
            isStepStatusActive(it.status)
    }
    val bgSubagentCount = activeBgTasks.count { task ->
        task.step?.type == CortexStepType.CORTEX_STEP_TYPE_INVOKE_SUBAGENT ||
            task.step?.type == CortexStepType.CORTEX_STEP_TYPE_BROWSER_SUBAGENT ||
            task.task_snapshot?.tool_name?.contains("subagent", ignoreCase = true) == true
    }
    val (liveSubagentCount, liveSubagentActivity) = summarizeLiveSubagentActivity()
    val activeSubagentCount = maxOf(stepActiveSubagentCount, bgSubagentCount, liveSubagentCount)
    val bgNotice = if (activeBgCount > 0) "后台任务运行中 ($activeBgCount)" else null

    val categoryCounts = LinkedHashMap<ToolSemanticCategory, Int>()
    for ((stepIdx, step) in sortedActiveSteps) {
        if (step.type == CortexStepType.CORTEX_STEP_TYPE_PLANNER_RESPONSE ||
            step.type == CortexStepType.CORTEX_STEP_TYPE_USER_INPUT ||
            step.type == CortexStepType.CORTEX_STEP_TYPE_SYSTEM_MESSAGE ||
            step.type == CortexStepType.CORTEX_STEP_TYPE_ERROR_MESSAGE ||
            step.type == CortexStepType.CORTEX_STEP_TYPE_CHECKPOINT ||
            step.type == CortexStepType.CORTEX_STEP_TYPE_TASK_BOUNDARY ||
            step.type == CortexStepType.CORTEX_STEP_TYPE_BRAIN_UPDATE
        ) {
            continue
        }
        val tc = extractToolCallFromStep(step, stepIdx) ?: continue
        val cat = tc.toolType.toSemanticCategory(tc.name, tc.command)
        categoryCounts[cat] = (categoryCounts[cat] ?: 0) + 1
    }
    val operationCounts = categoryCounts.entries.map { (cat, count) ->
        OperationSummaryCount(category = cat, count = count)
    }

    val modelReq = update.execution_status?.model_request
    val initLabel = update.execution_status?.initialization?.takeIf { it.isNotBlank() }
    val effectiveHook = update.active_hook ?: stepHooks.entries.maxByOrNull { it.key }?.value
    val activeHookName = formatHookDisplayName(effectiveHook)

    var phase = AgentRunPhase.IDLE
    var label = ""
    var targetObject: String? = null
    var retryAttempt = 0
    var maxRetries = 0
    var retryAtEpochMs: Long? = null

    when {
        isCanceling -> {
            phase = _runState.value.phase.takeIf { it.isActive } ?: AgentRunPhase.WAITING_MODEL
            label = "正在取消..."
        }
        isCompacting -> {
            phase = AgentRunPhase.COMPACTING
        }
        isWaitingInteraction -> {
            val waitingEntry = sortedActiveSteps.entries.lastOrNull { (stepIdx, step) ->
                val isAskChoice = step.metadata?.tool_call?.name == "ask_question" ||
                    step.generic?.args?.any { it.key == "ask_question" } == true ||
                    step.ask_question != null ||
                    step.requested_interaction?.ask_question != null
                val isWaiting = step.status == CortexStepStatus.CORTEX_STEP_STATUS_WAITING ||
                    step.requested_interaction != null ||
                    (isAskChoice && step.status != CortexStepStatus.CORTEX_STEP_STATUS_DONE &&
                        step.status != CortexStepStatus.CORTEX_STEP_STATUS_CANCELED &&
                        step.status != CortexStepStatus.CORTEX_STEP_STATUS_ERROR)
                isWaiting && !userRespondedStepIndices.contains(stepIdx)
            }
            val waitingTool = waitingEntry?.let { extractToolCallFromStep(it.value, it.key) }
            phase = if (waitingTool?.toolType == ToolType.ASK_CHOICE) {
                AgentRunPhase.WAITING_INPUT
            } else {
                AgentRunPhase.WAITING_APPROVAL
            }
            targetObject = waitingTool?.command?.takeIf { it.isNotBlank() }
        }
        isRunning -> {
            val retryAt = parseTimestampToMillis(modelReq?.retry_at)?.takeIf { it > 0L }
            if (modelReq != null && (modelReq.attempt > 1 || retryAt != null)) {
                retryAtEpochMs = retryAt
                retryAttempt = modelReq.attempt
                maxRetries = modelReq.max_attempts
                val isRateLimited = isRateLimitError(update, sortedActiveSteps.values)
                phase = if (isRateLimited) AgentRunPhase.RATE_LIMITED else AgentRunPhase.RETRYING
                val remainingSec = retryAt?.let { ((it - now + 999L) / 1000L).toInt() }?.takeIf { it > 0 }
                val attemptPart = when {
                    retryAttempt > 0 && maxRetries > 0 -> "第 $retryAttempt/$maxRetries 次"
                    retryAttempt > 1 -> "第 $retryAttempt 次"
                    else -> null
                }
                val baseText = if (isRateLimited) "触发限流，等待重试" else "正在重试"
                label = buildString {
                    append(baseText)
                    if (remainingSec != null) append(" (${remainingSec}s)")
                    if (attemptPart != null) append(" · ").append(attemptPart)
                }
            } else {
                val executingEntry = sortedActiveSteps.entries.lastOrNull { (_, s) -> isStepStatusExecuting(s.status) }
                val pendingEntry = if (executingEntry == null) {
                    sortedActiveSteps.entries.lastOrNull { (_, s) -> isStepStatusActive(s.status) }
                } else null
                val isPlannerIdleShell = executingEntry?.value?.let { s ->
                    (s.type == CortexStepType.CORTEX_STEP_TYPE_PLANNER_RESPONSE || s.planner_response != null) &&
                        s.planner_response?.response.isNullOrBlank() &&
                        s.planner_response?.thinking.isNullOrBlank()
                } == true
                when {
                    executingEntry != null && !(effectiveHook != null && isPlannerIdleShell) -> {
                        val (p, l, t) = resolveStepPhase(executingEntry.key, executingEntry.value, activeSlashCommand)
                        phase = p; label = l; targetObject = t
                    }
                    effectiveHook != null -> {
                        phase = AgentRunPhase.RUNNING_COMMAND
                        label = "正在执行钩子"
                    }
                    initLabel != null && executingEntry == null -> {
                        phase = AgentRunPhase.QUEUED; label = initLabel
                    }
                    executingEntry != null || pendingEntry != null -> {
                        val entry = executingEntry ?: pendingEntry!!
                        val (p, l, t) = resolveStepPhase(entry.key, entry.value, activeSlashCommand)
                        phase = p; label = l; targetObject = t
                    }
                    else -> {
                        phase = AgentRunPhase.WAITING_MODEL
                        if (activeSlashCommand != null) {
                            label = "正在执行指令"
                        }
                    }
                }
            }
            if (phase == AgentRunPhase.WAITING_MODEL && label.isBlank()) {
                label = if (operationCounts.isNotEmpty() || completedSteps > 0) "分析结果中" else "思考中"
            }
        }
        activeBgCount > 0 -> {
            val primaryTask = activeBgTasks.last()
            val snap = primaryTask.task_snapshot
            val isDaemonWatcher = snap?.is_daemon == true
            val isSubagentTask = primaryTask.step?.type == CortexStepType.CORTEX_STEP_TYPE_INVOKE_SUBAGENT ||
                primaryTask.step?.type == CortexStepType.CORTEX_STEP_TYPE_BROWSER_SUBAGENT ||
                snap?.tool_name?.contains("subagent", ignoreCase = true) == true
            phase = if (isSubagentTask) AgentRunPhase.DELEGATING else AgentRunPhase.RUNNING_COMMAND
            label = if (activeBgCount > 1) "后台观察中 ($activeBgCount)" else "后台观察中"
            targetObject = snap?.description?.takeIf { it.isNotBlank() && it != label }
                ?: snap?.tool_name?.takeIf { it.isNotBlank() }
        }
        else -> {
            val previousResult = _runState.value.takeIf { it.turnId == turnId && it.terminalConfirmed }?.phase
            phase = if (!hadActiveRunInSession) AgentRunPhase.IDLE else when (liveTerminationReason) {
                ExecutorTerminationReason.EXECUTOR_TERMINATION_REASON_EARLY_CONTINUE,
                ExecutorTerminationReason.EXECUTOR_TERMINATION_REASON_CHAINED -> {
                    label = "继续执行中"
                    AgentRunPhase.WAITING_MODEL
                }
                ExecutorTerminationReason.EXECUTOR_TERMINATION_REASON_USER_CANCELED -> AgentRunPhase.CANCELED
                ExecutorTerminationReason.EXECUTOR_TERMINATION_REASON_ERROR,
                ExecutorTerminationReason.EXECUTOR_TERMINATION_REASON_MAX_INVOCATIONS,
                ExecutorTerminationReason.EXECUTOR_TERMINATION_REASON_MAX_FORCED_INVOCATIONS,
                ExecutorTerminationReason.EXECUTOR_TERMINATION_REASON_MAX_TOKEN_BUDGET_EXCEEDED -> AgentRunPhase.FAILED
                ExecutorTerminationReason.EXECUTOR_TERMINATION_REASON_NO_TOOL_CALL,
                ExecutorTerminationReason.EXECUTOR_TERMINATION_REASON_TERMINAL_STEP_TYPE,
                ExecutorTerminationReason.EXECUTOR_TERMINATION_REASON_TERMINAL_CUSTOM_HOOK,
                ExecutorTerminationReason.EXECUTOR_TERMINATION_REASON_INJECTED_RESPONSE -> AgentRunPhase.COMPLETED
                else -> previousResult ?: AgentRunPhase.IDLE
            }
        }
    }

    _runState.value = AgentRunSnapshot(
        conversationId = conversationId,
        agent = AgentKind.AGY,
        phase = phase,
        label = label,
        targetObject = targetObject,
        startedAtMs = activeTurnStartedAtMs ?: _runState.value.startedAtMs.takeIf { _runState.value.turnId == turnId },
        updatedAtMs = now,
        completedSteps = completedSteps,
        activeSubagentCount = activeSubagentCount,
        operationCounts = operationCounts,
        retryAttempt = retryAttempt,
        maxRetries = maxRetries,
        notice = bgNotice,
        backgroundTaskCount = activeBgCount.takeIf { it > 0 },
        backgroundTaskSummary = primaryBgSummary,
        turnId = turnId,
        terminalConfirmed = phase.isTerminal && turnId != null,
        retryAtEpochMs = retryAtEpochMs,
        isCanceling = isCanceling,
        activeHookName = activeHookName,
        taskMode = latestTaskBoundary.first,
        taskName = latestTaskBoundary.second,
        taskStatus = latestTaskBoundary.third,
        liveSubagentActivity = liveSubagentActivity,
        openElsewhere = openElsewhere,
        liveDiffFileCount = liveDiffFileCount,
        consumedCreditsSummary = consumedCreditsSummary,
    )

    if (!phase.isActive) {
        activeTurnStartedAtMs = null
    }
}
