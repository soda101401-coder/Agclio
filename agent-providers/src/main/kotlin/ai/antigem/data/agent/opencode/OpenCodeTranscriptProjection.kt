package ai.antigem.data.agent.opencode

import ai.antigem.data.agent.SessionUsageAccumulator
import ai.antigem.data.agent.opencode.OpenCodeTranscript.*
import ai.antigem.data.agent.opencode.OpenCodeTranscript.Companion.describeTool
import ai.antigem.data.agent.opencode.OpenCodeTranscript.Companion.formToolId
import ai.antigem.data.agent.opencode.OpenCodeTranscript.Companion.safeId
import ai.antigem.data.agent.opencode.OpenCodeTranscript.Companion.todoChecklist
import ai.antigem.data.agent.opencode.OpenCodeTranscript.Companion.toolTypeFor
import ai.antigem.data.agent.transcriptAttachmentSuffix
import ai.antigem.data.agent.transcriptCompactionMessage
import ai.antigem.domain.chat.ChatErrorPresentation
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ChoiceOption
import ai.antigem.domain.model.ChoiceQuestion
import ai.antigem.domain.model.ChoiceQuestionnaire
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.MetricSource
import ai.antigem.domain.model.MetricValue
import ai.antigem.domain.model.OperationSummaryCount
import ai.antigem.domain.model.PlanStepItem
import ai.antigem.domain.model.SessionUsageSummary
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.domain.model.ToolCall
import ai.antigem.domain.model.ToolSemanticCategory
import ai.antigem.domain.model.ToolType
import ai.antigem.domain.model.TurnUsageStats
import ai.antigem.domain.model.toSemanticCategory
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

// ------------------------------------------------------------------ chat message projection

internal fun OpenCodeTranscript.toChatMessagesImpl(conversationId: String): List<ChatMessage> {
    val out = mutableListOf<ChatMessage>()
    val retained = HashSet<AssistantProjectionKey>()
    val group = mutableListOf<Msg>()
    val formToolKeys = if (pendingForms.isEmpty()) emptySet() else
        pendingForms.values.mapNotNullTo(HashSet()) { form -> form.toolCallId?.let { "tool:$it" } }
    // [trailing]: the replies after the last prompt (only those can be the one streaming now)
    fun flush(trailing: Boolean = false) {
        if (group.isNotEmpty()) {
            // A form can replace a still-running tool in an older turn. The
            // newest reply can also display a form with no matching tool.
            val needsLiveForm = pendingForms.isNotEmpty() && (trailing || group.last().completed == null ||
                (formToolKeys.isNotEmpty() && group.any { step -> step.parts.any { part ->
                    part.kind == Part.Kind.TOOL && part.toolStatus == "RUNNING" && part.key in formToolKeys
                } }))
            val message = if (!(trailing && isTurnActive) && !needsLiveForm) {
                val key = AssistantProjectionKey(conversationId, trailing,
                    group.map { StepVersion(it.id, it.projectionVersion) })
                retained.add(key)
                completedProjections.getOrPut(key) { assistantMessage(conversationId, group, trailing) }
            } else assistantMessage(conversationId, group, trailing)
            out.add(message)
        }
        group.clear()
    }
    for (m in messages.values) {
        when (m.role) {
            "user" -> {
                if (m.id in inboxTracker.shownInQueue && !inboxTracker.isDelivered(m.id)) continue
                flush()
                // files sent by path are listed in the message's hidden text: shown as cards
                val (text, files) = ai.antigem.data.files.AttachedFiles.extract(m.text, m.id)
                out.add(
                    ChatMessage(
                        id = m.id,
                        conversationId = conversationId,
                        role = MessageRole.USER,
                        isSupplement = inboxTracker.isSupplement(m.id),
                        supplementDelivery = if (inboxTracker.isSupplement(m.id) && !inboxTracker.isDelivered(m.id))
                            ai.antigem.domain.model.SupplementDelivery.WAITING_FOR_AGENT else null,
                        content = text + transcriptAttachmentSuffix(m.attachmentNames),
                        attachments = m.images + files,
                        createdAt = m.created
                    )
                )
            }
            "summary" -> {
                flush()
                out.add(transcriptCompactionMessage(conversationId, m.id, m.text, m.created))
            }
            else -> group.add(m)
        }
    }
    flush(trailing = true)
    completedProjections.keys.retainAll(retained)
    // the last assistant block streams while the turn runs (keep live tokenUsage/turnUsage visible!)
    if (isTurnActive) {
        val i = out.indexOfLast { it.role == MessageRole.ASSISTANT }
        if (i >= 0 && i == out.lastIndex) out[i] = out[i].copy(isStreaming = true)
    }
    return out
}

private fun OpenCodeTranscript.assistantMessage(conversationId: String, steps: List<Msg>, trailing: Boolean): ChatMessage {
    val content = mutableListOf<String>()
    val thoughts = mutableListOf<String>()
    val tools = LinkedHashMap<String, ToolCall>()
    val blocks = mutableListOf<StructuredBlock>()
    var inputSum = 0
    var outputSum = 0
    var reasoningSum = 0
    var cacheReadSum = 0
    var cacheWriteSum = 0
    var requestCount = 0
    var cost = 0.0
    var model: String? = null
    // only the reply after the newest prompt streams: right after a new prompt (before its reply has a step) the
    // previous reply is finished and keeps its usage card and actions
    val active = isTurnActive && trailing
    var seq = 0

    // Scan once: text before any later tool is intermediate, without allocating
    // a flattened list or scanning its remaining suffix for each text part.
    var lastTextFlatIdx = -1
    var lastToolFlatIdx = -1
    var flatIdx = 0
    for (step in steps) for (part in step.parts) {
        if (part.kind == Part.Kind.TEXT && part.text.isNotBlank()) lastTextFlatIdx = flatIdx
        if (part.kind == Part.Kind.TOOL) lastToolFlatIdx = flatIdx
        flatIdx++
    }
    val trailingForms = if (trailing && pendingForms.isNotEmpty()) {
        // Only linked form IDs matter; do not index the whole transcript on each live projection.
        val unmatchedToolKeys = pendingForms.values.mapNotNullTo(HashSet()) { it.toolCallId?.let { id -> "tool:$id" } }
        if (unmatchedToolKeys.isNotEmpty()) {
            findMatches@ for (message in messages.values) for (part in message.parts) {
                if (unmatchedToolKeys.remove(part.key) && unmatchedToolKeys.isEmpty()) break@findMatches
            }
        }
        pendingForms.values.filter { form -> form.toolCallId?.let { "tool:$it" in unmatchedToolKeys } ?: true }
    } else emptyList()
    val hasTrailingExtraForms = trailingForms.isNotEmpty()
    flatIdx = 0

    for (step in steps) {
        model = step.model ?: model
        for (p in step.parts) {
            val curIdx = flatIdx++
            when (p.kind) {
                Part.Kind.REASONING -> {
                    val t = p.text.toString().trim()
                    if (t.isNotBlank()) {
                        val isThoughtStreaming = p.streaming && active
                        val tag = if (isThoughtStreaming) ":streaming" else ""
                        content.add("<!-- thought$tag -->\n$t\n<!-- /thought -->")
                        thoughts.add(t)
                        blocks.add(
                            StructuredBlock.Thinking(
                                id = safeId("${step.id}_${p.key}"),
                                sequence = seq++,
                                timestampMs = step.created,
                                status = if (isThoughtStreaming) ExecutionState.RUNNING else ExecutionState.SUCCESS,
                                nativeEventId = p.key,
                                text = t,
                                isStreaming = isThoughtStreaming
                            )
                        )
                    }
                }
                Part.Kind.TEXT -> p.text.toString().trim().takeIf { it.isNotBlank() }?.let { txt ->
                    content.add(txt)
                    val hasFollowingTool = hasTrailingExtraForms || lastToolFlatIdx > curIdx
                    val isFinal = !active && !hasFollowingTool && curIdx == lastTextFlatIdx
                    blocks.add(
                        StructuredBlock.Text(
                            id = safeId("${step.id}_${p.key}"),
                            sequence = seq++,
                            timestampMs = step.created,
                            status = if (p.streaming && active) ExecutionState.RUNNING else ExecutionState.SUCCESS,
                            nativeEventId = p.key,
                            markdown = txt,
                            isIntermediate = hasFollowingTool,
                            isFinal = isFinal,
                            isStreaming = p.streaming && active
                        )
                    )
                }
                Part.Kind.TOOL -> {
                    // a question waiting for its answer: the form's card takes the tool card's place (once the tool
                    // has finished it is answered, even if the form's "replied" event never came)
                    val form = if (p.toolStatus != "RUNNING") null
                        else pendingForms.values.firstOrNull { it.toolCallId != null && "tool:${it.toolCallId}" == p.key }
                    val call = form?.let { formCall(it) } ?: toolCall(p)
                    if (tools.putIfAbsent(call.id, call) == null) {
                        content.add("<!-- tool_call:${call.id} -->")
                        blocks.add(structuredBlockForTool(step, p, call, form, seq++))
                    }
                }
            }
        }
        step.error?.let { e ->
            val title = step.errorTitle?.takeIf { it.isNotBlank() } ?: "OpenCode 执行出错"
            val action = if (step.errorAuth) "opencode_providers" else null
            val looksRaw = e.contains('\n') || e.length > 180 || e.contains("Exception") || e.contains("Traceback")
            val userMsg = if (looksRaw) {
                "OpenCode 运行时遇到错误，可展开详情查看原始报错信息。"
            } else {
                e
            }
            content.add(ChatErrorPresentation(title, userMsg, shortError = e, fullError = e, action = action).marker())
            blocks.add(
                StructuredBlock.ErrorDetail(
                    id = "err_${safeId(step.id)}",
                    sequence = seq++,
                    timestampMs = step.completed ?: step.created,
                    status = ExecutionState.FAILED,
                    nativeEventId = step.id,
                    title = title,
                    userMessage = userMsg,
                    shortError = e,
                    actionHint = action
                )
            )
        }
        inputSum += step.inputTokens.toInt()
        outputSum += step.outputTokens.toInt()
        reasoningSum += step.reasoningTokens.toInt()
        cacheReadSum += step.cacheRead.toInt()
        cacheWriteSum += step.cacheWrite.toInt()
        if (step.inputTokens > 0L || step.outputTokens > 0L || step.reasoningTokens > 0L || step.cacheRead > 0L) {
            requestCount++
        }
        cost += step.cost
    }
    // any other question (form) is shown as a choice card at the end of the newest reply only
    if (trailingForms.isNotEmpty()) {
        for (f in trailingForms) {
            val call = formCall(f) ?: continue
            if (tools.putIfAbsent(call.id, call) != null) continue
            content.add("<!-- tool_call:${call.id} -->")
            blocks.add(
                StructuredBlock.InteractionRequest(
                    id = call.id,
                    sequence = seq++,
                    timestampMs = System.currentTimeMillis(),
                    status = ExecutionState.WAITING_INPUT,
                    nativeEventId = f.id,
                    kind = "question",
                    title = call.questionnaire?.title ?: call.command,
                    description = call.questionnaire?.questions?.firstOrNull()?.prompt ?: call.command,
                    toolCall = call
                )
            )
        }
    }
    val first = steps.first()
    val last = steps.last()
    val started = first.created
    val ended = last.completed
    val total = inputSum + outputSum + reasoningSum + cacheReadSum + cacheWriteSum
    val durationMs = if (ended != null && ended > started) ended - started else 0L
    val turnUsageStats = if (total == 0 && requestCount == 0) null else TurnUsageStats(
        turnId = first.id,
        modelId = model,
        inputTokens = inputSum,
        outputTokens = outputSum,
        reasoningTokens = reasoningSum,
        cacheReadTokens = cacheReadSum,
        cacheWriteTokens = cacheWriteSum,
        requestCount = requestCount,
        durationMs = durationMs,
        costUsd = cost.takeIf { it > 0 },
        source = MetricSource.EXACT,
        updatedAtMs = ended ?: System.currentTimeMillis(),
        isLive = active
    )
    return ChatMessage(
        id = first.id,
        conversationId = conversationId,
        role = MessageRole.ASSISTANT,
        content = content.joinToString("\n\n").trim(),
        thoughtText = thoughts.joinToString("\n\n").trim().takeIf { it.isNotBlank() },
        toolCalls = tools.values.toList(),
        isStreaming = active,
        tokenUsage = turnUsageStats?.toLegacyTokenUsage(),
        createdAt = started,
        modelId = model,
        structuredBlocks = blocks,
        turnUsage = turnUsageStats,
        responseDurationMs = durationMs.takeIf { !active && it > 0L },
        nativeTurnId = first.id,
        nativeEventId = first.id
    )
}

private fun structuredBlockForTool(step: Msg, p: Part, call: ToolCall, form: Form?, sequence: Int): StructuredBlock {
    val ts = p.startedAt ?: step.created
    val execState = ExecutionState.fromLegacyStatus(call.status)
    val lower = p.toolName.lowercase()
    return when {
        form != null || lower == "question" -> StructuredBlock.InteractionRequest(
            id = call.id,
            sequence = sequence,
            timestampMs = ts,
            status = execState,
            nativeEventId = form?.id ?: p.key,
            kind = "question",
            title = call.questionnaire?.title ?: call.command,
            description = call.questionnaire?.questions?.firstOrNull()?.prompt ?: call.command,
            toolCall = call
        )
        lower == "todowrite" -> {
            val planSteps = p.toolInput.a("todos").orEmpty().mapNotNull { it.obj() }.map { todo ->
                PlanStepItem(
                    text = todo.str("content").orEmpty(),
                    status = todo.str("status") ?: "pending"
                )
            }
            StructuredBlock.PlanProgress(
                id = call.id,
                sequence = sequence,
                timestampMs = ts,
                status = execState,
                nativeEventId = p.key,
                title = call.command,
                steps = planSteps,
                markdownSummary = call.output
            )
        }
        lower in setOf("task", "agent", "subagent") -> StructuredBlock.SubagentActivity(
            id = call.id,
            sequence = sequence,
            timestampMs = ts,
            status = execState,
            nativeEventId = p.key,
            childConversationId = p.nativeChildId ?: p.toolInput.str("sessionID") ?: p.toolInput.str("session_id"),
            role = p.toolInput.str("subagent_type") ?: p.toolInput.str("agent") ?: p.toolName,
            agentType = p.toolInput.str("subagent_type") ?: p.toolInput.str("agent") ?: p.toolName,
            taskPrompt = p.toolInput.str("description") ?: p.toolInput.str("prompt").orEmpty(),
            resultSummary = p.toolOutput.take(240),
            durationMs = call.durationMs
        )
        p.fileChanges.isNotEmpty() -> StructuredBlock.FileDiff(
            id = call.id, sequence = sequence, timestampMs = ts, status = execState,
            nativeEventId = p.key, entries = p.fileChanges, summary = call.actionTitle.orEmpty()
        )
        else -> StructuredBlock.ToolExecution(
            id = call.id,
            sequence = sequence,
            timestampMs = ts,
            status = execState,
            nativeEventId = p.key,
            toolCallId = call.id,
            toolCall = call,
            category = call.toolType.toSemanticCategory(call.name, call.command),
            argumentsSummary = call.command,
            argumentsRaw = p.toolInput.toString(),
            targetObject = extractTargetObject(p.toolName, p.toolInput, call.command)
        )
    }
}

private fun extractTargetObject(toolName: String, input: JsonObject, fallback: String): String? {
    fun firstNonBlank(vararg keys: String) = keys.firstNotNullOfOrNull { input.str(it)?.takeIf { v -> v.isNotBlank() } }
    return when (toolName.lowercase()) {
        "read", "view", "edit", "write", "patch", "multiedit" ->
            firstNonBlank("path", "filePath", "file_path")?.substringAfterLast('/')
        "shell", "bash" -> firstNonBlank("command", "cmd")?.take(64)
        "grep", "search", "glob", "find" -> firstNonBlank("pattern", "query", "glob")?.take(64)
        "webfetch", "fetch", "web_fetch" -> firstNonBlank("url")?.take(64)
        "websearch", "web_search" -> firstNonBlank("query")?.take(64)
        else -> fallback.take(64).ifBlank { null }
    }
}

// ------------------------------------------------------------------ unified snapshots

internal fun OpenCodeTranscript.buildRunSnapshotImpl(conversationId: String): AgentRunSnapshot {
    val now = System.currentTimeMillis()
    // The reverse view can stop at the newest prompt without copying the history.
    val trailingSteps = buildList {
        for (message in messages.reversed().values) {
            if (message.role == "user") break
            if (message.role == "assistant") add(message)
        }
    }.asReversed()

    val counts = LinkedHashMap<ToolSemanticCategory, Int>()
    var activeSubagents = 0
    var totalSteps: Int? = null
    var completedSteps = 0
    var lastRunningTool: Part? = null
    var lastStreamingPart: Part? = null

    for (step in trailingSteps) {
        for (p in step.parts) {
            if (p.streaming) lastStreamingPart = p
            if (p.kind == Part.Kind.TOOL) {
                val tt = toolTypeFor(p.toolName)
                val cat = tt.toSemanticCategory(p.toolName)
                counts[cat] = (counts[cat] ?: 0) + 1
                if (p.toolStatus == "RUNNING") {
                    lastRunningTool = p
                    if (cat == ToolSemanticCategory.SUBAGENT) activeSubagents++
                }
                if (p.toolName.equals("todowrite", ignoreCase = true)) {
                    val todos = p.toolInput.a("todos").orEmpty().mapNotNull { it.obj() }
                    if (todos.isNotEmpty()) {
                        totalSteps = todos.size
                        completedSteps = todos.count { it.str("status") == "completed" }
                    }
                }
            }
        }
    }

    val opCounts = counts.entries.map { OperationSummaryCount(it.key, it.value) }
    var targetObject: String? = null
    var runLabel = ""
    val hasNativeOutcome = lastTurnOutcome != null && lastTurnOutcome == nativeOutcome
    val phase = when {
        compacting -> AgentRunPhase.COMPACTING
        pendingPermissions.isNotEmpty() -> AgentRunPhase.WAITING_APPROVAL
        pendingForms.isNotEmpty() -> AgentRunPhase.WAITING_INPUT
        isTurnActive -> when {
            isRateLimited && (retryStatusActive || retries > 0 || !retryNotice.isNullOrBlank()) -> AgentRunPhase.RATE_LIMITED
            retryStatusActive || (retries > 0 && !retryNotice.isNullOrBlank()) -> AgentRunPhase.RETRYING
            lastRunningTool != null -> {
                val tool = lastRunningTool!!
                val desc = describeTool(tool.toolName, tool.toolInput)
                targetObject = extractTargetObject(tool.toolName, tool.toolInput, desc)
                if (isOpenCodePassiveWaitTool(tool.toolName)) {
                    runLabel = "后台观察中"
                }
                AgentRunPhase.fromToolCategory(toolTypeFor(tool.toolName).toSemanticCategory(tool.toolName))
            }
            lastStreamingPart?.kind == Part.Kind.REASONING -> AgentRunPhase.THINKING
            lastStreamingPart?.kind == Part.Kind.TEXT -> AgentRunPhase.GENERATING
            else -> AgentRunPhase.WAITING_MODEL
        }
        // A native turn result outranks step errors, which can include interrupted assistant records.
        lastTurnOutcome == "failed" || (!hasNativeOutcome && trailingSteps.any { it.error != null }) -> AgentRunPhase.FAILED
        lastTurnOutcome == "interrupted" -> AgentRunPhase.INTERRUPTED
        lastTurnOutcome == "succeeded" -> AgentRunPhase.COMPLETED
        else -> AgentRunPhase.IDLE
    }

    val noticeText = if (compacting) "正在压缩对话…" else retryNotice
    return AgentRunSnapshot(
        conversationId = conversationId,
        agent = AgentKind.OPENCODE,
        phase = phase,
        label = runLabel,
        targetObject = targetObject,
        startedAtMs = trailingSteps.firstOrNull()?.created,
        updatedAtMs = now,
        completedSteps = completedSteps,
        totalSteps = totalSteps,
        activeSubagentCount = activeSubagents,
        operationCounts = opCounts,
        retryAttempt = retries,
        notice = noticeText,
        turnId = executionTurnId,
        terminalConfirmed = executionTurnId != null && when (phase) {
            AgentRunPhase.COMPLETED -> nativeOutcome == "succeeded"
            AgentRunPhase.FAILED -> nativeOutcome == "failed"
            AgentRunPhase.INTERRUPTED -> nativeOutcome == "interrupted"
            else -> false
        },
    )
}

private fun isOpenCodePassiveWaitTool(name: String?): Boolean {
    val n = name?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return false
    return n == "sleep" || n == "wait" || n == "monitor" || n == "watch" ||
        n == "schedulewakeup" || n == "bashoutput" || n == "taskoutput" ||
        n.endsWith("_wait") || n.endsWith("_sleep") || n.endsWith("_monitor") || n.endsWith("_watch")
}

internal fun OpenCodeTranscript.buildContextWindowStateImpl(
    maxContextTokens: Int?,
    autoCompactionThresholdTokens: MetricValue<Int>
): ContextWindowState {
    var lastWithTokens: Msg? = null
    var activeModel: String? = null
    var summaryCount = 0
    val compacted = postCompactionContext
    for (message in messages.reversed().values) {
        when (message.role) {
            "summary" -> summaryCount++
            "assistant" -> {
                if (activeModel == null) activeModel = message.model
                if (lastWithTokens == null &&
                    (compacted == null || message.created >= compacted.endedAtMs) &&
                    (message.inputTokens > 0L || message.cacheRead > 0L || message.cacheWrite > 0L)
                ) {
                    lastWithTokens = message
                }
            }
        }
    }
    val current = if (lastWithTokens != null) {
        val ctxTokens = (lastWithTokens.inputTokens + lastWithTokens.cacheRead + lastWithTokens.cacheWrite).toInt()
        val ts = lastWithTokens.completed ?: lastWithTokens.created
        if (lastWithTokens.completed != null) MetricValue.exact(ctxTokens, ts) else MetricValue.lastKnown(ctxTokens, ts)
    } else {
        compacted?.usage ?: MetricValue.unknown()
    }
    val maxMetric = maxContextTokens?.takeIf { it > 0 }?.let { MetricValue.exact(it) } ?: MetricValue.unknown()
    val thresholdMetric = if (autoCompactionThresholdTokens.isKnown) {
        autoCompactionThresholdTokens
    } else {
        MetricValue.unknown()
    }
    val compCount = maxOf(compactionRecords.size, summaryCount)
    val updated = maxOf(
        lastWithTokens?.completed ?: lastWithTokens?.created ?: 0L,
        compactionRecords.lastOrNull()?.timestampMs ?: 0L
    )
    return ContextWindowState(
        currentTokens = current,
        maxContextTokens = maxMetric,
        autoCompactionThresholdTokens = thresholdMetric,
        isCompacting = compacting,
        compactionCount = compCount,
        lastCompaction = compactionRecords.lastOrNull(),
        modelId = activeModel,
        updatedAtMs = updated
    )
}

internal fun OpenCodeTranscript.buildSessionUsageSummaryImpl(conversationId: String): SessionUsageSummary {
    cachedUsageSummary?.takeIf { it.conversationId == conversationId }?.let { return it }
    val usage = SessionUsageAccumulator()
    val fallbackModel = messages.values.lastOrNull { !it.model.isNullOrBlank() }?.model ?: "unknown"
    for (m in messages.values) {
        if (m.role != "assistant") continue
        val stepHasTokens = m.inputTokens > 0L || m.outputTokens > 0L || m.reasoningTokens > 0L || m.cacheRead > 0L || m.cacheWrite > 0L
        if (!stepHasTokens && m.cost <= 0.0) continue
        usage.add(
            m.model?.takeIf { it.isNotBlank() } ?: fallbackModel, m.inputTokens, m.outputTokens, m.reasoningTokens, m.cacheRead, m.cacheWrite,
            if (stepHasTokens) 1 else 0, m.completed?.takeIf { it > m.created }?.let { it - m.created } ?: 0L,
            m.cost.takeIf { it > 0.0 }, m.completed ?: m.created, modelCostUsd = m.cost,
        )
    }
    return usage.summary(conversationId, compactionRecords, costOnlyIsData = true).also { cachedUsageSummary = it }
}

// ------------------------------------------------------------------ tool & form rendering

private fun toolCall(p: Part): ToolCall {
    val status = when {
        p.awaitingPermission && p.toolStatus == "RUNNING" -> "PENDING_APPROVAL"
        else -> p.toolStatus
    }
    if (p.toolName == "question") questionToolCall(p, status)?.let { return it }
    val output = buildString {
        append(p.toolOutput)
        p.toolError?.takeIf { it.isNotBlank() && !p.toolOutput.contains(it) }?.let { if (isNotEmpty()) append("\n"); append(it) }
        if (isEmpty() && p.toolName.equals("todowrite", true)) append(todoChecklist(p.toolInput))
    }
    val type = toolTypeFor(p.toolName)
    val path = if (type == ToolType.VIEW_FILE || type == ToolType.EDIT_FILE) {
        listOf("filePath", "file_path", "path").firstNotNullOfOrNull { p.toolInput.str(it)?.takeIf(String::isNotBlank) }
    } else null
    val line = if (p.toolName == "read") (p.toolInput["offset"] as? JsonPrimitive)
        ?.takeUnless { it.isString }?.longOrNull?.takeIf { it > 0 } else null
    return ToolCall(
        id = safeId(p.key.removePrefix("tool:")),
        name = p.toolName.ifBlank { "tool" },
        toolType = toolTypeFor(p.toolName),
        command = describeTool(p.toolName, p.toolInput),
        status = status,
        output = output,
        exitCode = p.exitCode,
        durationMs = p.startedAt?.let { s -> p.endedAt?.let { e -> (e - s).coerceAtLeast(0) } },
        interactionType = "opencode",
        inputRaw = p.toolInput.toString(),
        filePaths = listOfNotNull(path),
        fileLineNumbers = if (path != null && line != null) mapOf(path to line) else emptyMap(),
        actionTitle = p.toolTitle?.takeUnless { it == p.toolName }
            ?: p.toolInput.str("description")?.takeIf(String::isNotBlank)
    )
}

/** The choice card of a pending form. */
private fun formCall(f: Form): ToolCall? {
    val q = if (f.isQuestion) questionnaireOf(f) ?: return null else null
    return ToolCall(id = formToolId(f.id), name = "question", toolType = ToolType.ASK_CHOICE, command = f.title.ifBlank { "Question" },
        status = "AWAITING_CHOICE", interactionType = "opencode", questionnaire = q)
}

/** The question tool's card once asked: its questions, and the answers when there are some. */
private fun questionToolCall(p: Part, status: String): ToolCall? {
    val qs = p.toolInput.a("questions").orEmpty().mapNotNull { it.obj() }
    if (qs.isEmpty()) return null
    val questions = qs.mapIndexed { i, q ->
        ChoiceQuestion(
            id = "q$i",
            prompt = q.str("question")?.takeIf { it.isNotBlank() } ?: q.str("header").orEmpty(),
            description = q.str("header")?.takeIf { it.isNotBlank() && it != q.str("question") },
            isMultiSelect = q.bool("multiple") == true,
            options = q.a("options").orEmpty().mapNotNull { o ->
                val oo = o.obj() ?: return@mapNotNull null
                val label = oo.str("label") ?: return@mapNotNull null
                ChoiceOption(id = label, label = label, description = oo.str("description"))
            },
            allowCustomAnswer = q.bool("custom") != false
        )
    }
    // the answers as OpenCode writes them ("Q"="A"): the card pairs each question with its own answer, also when a
    // question has a ":" in it
    val answers = p.toolAnswers
    fun q(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    val output = if (answers != null) questions.mapIndexed { i, qq ->
        q(qq.prompt) + "=" + q(answers.getOrNull(i)?.takeIf { it.isNotEmpty() }?.joinToString(", ") ?: "Skipped")
    }.joinToString(", ") else listOfNotNull(p.toolOutput.takeIf { it.isNotBlank() }, p.toolError).joinToString("\n")
    return ToolCall(
        id = safeId(p.key.removePrefix("tool:")),
        name = "question",
        toolType = ToolType.ASK_CHOICE,
        command = questions.first().prompt,
        status = status,
        output = output,
        durationMs = p.startedAt?.let { s -> p.endedAt?.let { e -> (e - s).coerceAtLeast(0) } },
        interactionType = "opencode",
        questionnaire = ChoiceQuestionnaire(title = "问题", questions = questions, allowCustomNote = false)
    )
}

private fun optionsOf(field: JsonObject): List<ChoiceOption> = field.a("options").orEmpty().mapNotNull { o ->
    val oo = o.obj() ?: return@mapNotNull null
    val value = oo.str("value") ?: return@mapNotNull null
    ChoiceOption(id = value, label = oo.str("label") ?: value, description = oo.str("description"))
}

private fun questionnaireOf(f: Form): ChoiceQuestionnaire? {
    val keys = mutableListOf<String>()
    val questions = f.fields.mapNotNull { field ->
        if (field.bool("hidden") == true) return@mapNotNull null
        val key = field.str("key") ?: return@mapNotNull null
        val title = field.str("title")?.takeIf { it.isNotBlank() }
        val about = field.str("description")?.takeIf { it.isNotBlank() }
        // a question form: the field's description is the question, its title the short header (like Claude's and Codex's)
        val prompt = (if (f.isQuestion) about ?: title else title ?: about) ?: key
        val description = (if (f.isQuestion) title else about)?.takeIf { it != prompt }
        val q = when (field.str("type")) {
            "multiselect" -> {
                val max = field.long("maxItems")
                ChoiceQuestion(
                    id = key, prompt = prompt, description = description,
                    isMultiSelect = max == null || max > 1,
                    options = optionsOf(field),
                    allowCustomAnswer = field.bool("custom") == true
                )
            }
            "boolean" -> ChoiceQuestion(
                id = key, prompt = prompt, description = description,
                options = listOf(ChoiceOption(id = "true", label = "是"), ChoiceOption(id = "false", label = "否")),
                allowCustomAnswer = false
            )
            "string" -> {
                // a single-choice question is a string field with options
                val options = optionsOf(field)
                ChoiceQuestion(
                    id = key, prompt = prompt, description = description ?: field.str("placeholder").takeIf { options.isEmpty() },
                    options = options, allowCustomAnswer = options.isEmpty() || field.bool("custom") == true
                )
            }
            "number", "integer" -> ChoiceQuestion(
                id = key, prompt = prompt, description = description ?: field.str("placeholder"),
                options = emptyList(), allowCustomAnswer = true
            )
            else -> null
        } ?: return@mapNotNull null
        f.keyByPrompt[prompt] = key
        keys += key
        // Both question and general forms may omit fields that are not required.
        q.copy(allowEmpty = field.bool("required") != true)
    }
    f.questionKeys = keys
    if (questions.isEmpty()) return null
    return ChoiceQuestionnaire(title = f.title.ifBlank { "OpenCode has a question" }, questions = questions, allowCustomNote = false)
}
