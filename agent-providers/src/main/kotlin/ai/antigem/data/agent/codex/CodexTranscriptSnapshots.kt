package ai.antigem.data.agent.codex

import ai.antigem.data.agent.SessionUsageAccumulator
import ai.antigem.data.agent.codex.CodexTranscript.Companion.NON_ACTION_TYPES
import ai.antigem.data.agent.codex.CodexTranscript.Companion.PLAN_TYPE
import ai.antigem.data.agent.codex.CodexTranscript.Companion.diffOf
import ai.antigem.data.agent.codex.CodexTranscript.Companion.safeId
import ai.antigem.data.agent.codex.CodexTranscript.Companion.unwrapShell
import ai.antigem.data.agent.codex.CodexTranscript.Item
import ai.antigem.data.agent.codex.CodexTranscript.Question
import ai.antigem.data.agent.codex.CodexTranscript.SafetyBufferingState
import ai.antigem.data.agent.codex.CodexTranscript.Turn
import ai.antigem.data.agent.opencode.a
import ai.antigem.data.agent.opencode.long
import ai.antigem.data.agent.opencode.o
import ai.antigem.data.agent.opencode.obj
import ai.antigem.data.agent.opencode.str
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.FileDiffEntry
import ai.antigem.domain.model.MetricValue
import ai.antigem.domain.model.OperationSummaryCount
import ai.antigem.domain.model.PlanStepItem
import ai.antigem.domain.model.SessionUsageSummary
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.domain.model.ToolCall
import ai.antigem.domain.model.ToolSemanticCategory
import ai.antigem.domain.model.ToolType
import ai.antigem.domain.model.toSemanticCategory
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

// ------------------------------------------------------------------ unified snapshots

internal fun CodexTranscript.buildRunSnapshotImpl(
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

internal fun CodexTranscript.buildContextWindowStateImpl(): ContextWindowState {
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

internal fun CodexTranscript.buildSessionUsageSummaryImpl(conversationId: String): SessionUsageSummary {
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

// ------------------------------------------------------------------ tool & structured block mapping

/**
 * Deduplicates [StructuredBlock.SubagentActivity] blocks emitted for the same child agent
 * by both `subAgentActivity` and `collabAgentToolCall` within a single turn.
 */
internal fun deduplicateSubagentBlocks(
    blocks: List<StructuredBlock>,
    nativeActivityEventIds: Set<String>,
): List<StructuredBlock> {
    if (blocks.count { it is StructuredBlock.SubagentActivity } <= 1) return blocks
    val result = ArrayList<StructuredBlock>(blocks.size)
    val indexByKey = LinkedHashMap<String, Int>()
    for (block in blocks) {
        if (block !is StructuredBlock.SubagentActivity) {
            result.add(block)
            continue
        }
        val childKey = block.childConversationId?.trim()?.takeIf { it.isNotEmpty() }?.let { "child:$it" }
        val nativeKey = block.nativeEventId?.trim()?.takeIf { it.isNotEmpty() }?.let { "event:$it" }
        val key = childKey ?: nativeKey ?: "id:${block.id}"
        val existingIdx = indexByKey[key]
        if (existingIdx == null) {
            indexByKey[key] = result.size
            result.add(block)
        } else {
            val prev = result[existingIdx] as StructuredBlock.SubagentActivity
            val mergedRole = when {
                prev.role.isNotBlank() && prev.role != "子智能体" -> prev.role
                block.role.isNotBlank() && block.role != "子智能体" -> block.role
                else -> prev.role.ifBlank { block.role }
            }
            val prevNative = prev.nativeEventId in nativeActivityEventIds
            val blockNative = block.nativeEventId in nativeActivityEventIds
            val mergedStatus = when {
                prevNative != blockNative -> if (blockNative) block.status else prev.status
                block.status == ExecutionState.UNKNOWN -> prev.status
                else -> block.status
            }
            result[existingIdx] = prev.copy(
                timestampMs = maxOf(prev.timestampMs, block.timestampMs),
                status = mergedStatus,
                nativeEventId = if (blockNative) block.nativeEventId else prev.nativeEventId,
                childConversationId = prev.childConversationId?.takeIf { it.isNotBlank() } ?: block.childConversationId,
                role = mergedRole,
                agentType = prev.agentType.takeIf { it.isNotBlank() && it != "codex" } ?: block.agentType.ifBlank { prev.agentType },
                taskPrompt = prev.taskPrompt.ifBlank { block.taskPrompt },
                resultSummary = block.resultSummary.ifBlank { prev.resultSummary },
                durationMs = listOfNotNull(prev.durationMs, block.durationMs).maxOrNull()
            )
        }
    }
    return result
}

internal fun CodexTranscript.structuredBlockForTool(item: Item, t: Turn, call: ToolCall, sequence: Int, timestampMs: Long): StructuredBlock {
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

internal fun CodexTranscript.extractTargetObject(item: Item, call: ToolCall): String? = when (item.type) {
    "commandExecution" -> call.command.take(64).ifBlank { null }
    "fileChange" -> item.json.a("changes").orEmpty().firstOrNull()?.obj().str("path")?.substringAfterLast('/')
    "mcpToolCall" -> item.progressMessage?.takeIf { it.isNotBlank() }?.take(80)
        ?: item.json.str("tool") ?: item.json.str("server")
    "webSearch" -> call.command.take(64).ifBlank { null }
    "imageView" -> item.json.str("path")?.substringAfterLast('/')
    else -> call.command.take(64).ifBlank { null }
}

internal fun CodexTranscript.toolCall(item: Item, t: Turn, awaiting: Set<String>, turnRunning: Boolean): ToolCall? {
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
