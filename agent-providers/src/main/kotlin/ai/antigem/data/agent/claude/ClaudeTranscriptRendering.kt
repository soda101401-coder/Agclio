package ai.antigem.data.agent.claude

import ai.antigem.data.agent.claude.ClaudeTranscript.AssistantTurn
import ai.antigem.data.agent.claude.ClaudeTranscript.Companion.describeTool
import ai.antigem.data.agent.claude.ClaudeTranscript.Companion.questionnaireFrom
import ai.antigem.data.agent.claude.ClaudeTranscript.Companion.todoChecklist
import ai.antigem.data.agent.claude.ClaudeTranscript.Companion.toolTypeFor
import ai.antigem.data.agent.claude.ClaudeTranscript.Part
import ai.antigem.data.agent.claude.ClaudeTranscript.SummaryTurn
import ai.antigem.data.agent.claude.ClaudeTranscript.ToolState
import ai.antigem.data.agent.claude.ClaudeTranscript.UserTurn
import ai.antigem.domain.chat.ChatErrorPresentation
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.MetricSource
import ai.antigem.domain.model.ModelUsageRecord
import ai.antigem.domain.model.PlanStepItem
import ai.antigem.domain.model.SessionUsageSummary
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.domain.model.TokenUsage
import ai.antigem.domain.model.ToolCall
import ai.antigem.domain.model.ToolType
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

private val TASK_ID_REGEX = Regex("(?:\\b(?:taskId|task_id|id)\\b[\"'\\s]*[:=][\"'\\s]*([A-Za-z0-9_-]+)|\\btask\\s*#?(\\d+)\\b)", RegexOption.IGNORE_CASE)

internal fun ClaudeTranscript.buildSessionUsageSummaryImpl(conversationId: String): SessionUsageSummary {
    // Text/reasoning deltas publish the chat but don't change cumulative usage.
    cachedUsageSummary?.takeIf { it.first == conversationId }?.second?.let { cached ->
        return if (cached === SessionUsageSummary.EMPTY) cached else cached.copy(updatedAtMs = System.currentTimeMillis())
    }
    var totalInput = 0L
    var totalOutput = 0L
    var totalCacheRead = 0L
    var totalCacheWrite = 0L
    var totalRequests = 0
    var totalDurationMs = 0L
    var turnCostSum = 0.0
    var hasTurnCost = false
    val byModel = LinkedHashMap<String, ModelUsageRecord>()
    val fallbackModel by lazy(LazyThreadSafetyMode.NONE) {
        sessionModel?.takeIf { it.isNotBlank() }
            ?: (turns.lastOrNull { it is AssistantTurn && !it.model.isNullOrBlank() } as? AssistantTurn)?.model
    }
    for (t in turns) {
        if (t !is AssistantTurn) continue
        val u = t.resultUsage ?: t.lastMessageUsage?.toTokenUsage() ?: continue
        totalInput += u.promptTokens
        totalOutput += u.outputTokens
        totalCacheRead += u.cachedTokens
        totalCacheWrite += u.cacheCreationTokens
        totalRequests += if (u.requestCount > 0) u.requestCount else 1
        totalDurationMs += u.durationMs
        val turnCost = u.costUsd
        if (turnCost != null && turnCost > 0.0) {
            turnCostSum += turnCost
            hasTurnCost = true
        }
        val modelId = t.model?.takeIf { it.isNotBlank() } ?: fallbackModel
        if (modelId != null) {
            val prev = byModel[modelId]
            val previousCost = prev?.costUsd
            byModel[modelId] = ModelUsageRecord(
                modelId = modelId,
                requestCount = (prev?.requestCount ?: 0) + (if (u.requestCount > 0) u.requestCount else 1),
                inputTokens = (prev?.inputTokens ?: 0) + u.promptTokens,
                outputTokens = (prev?.outputTokens ?: 0) + u.outputTokens,
                cacheReadTokens = (prev?.cacheReadTokens ?: 0) + u.cachedTokens,
                cacheWriteTokens = (prev?.cacheWriteTokens ?: 0) + u.cacheCreationTokens,
                costUsd = when {
                    previousCost != null && turnCost != null -> previousCost + turnCost
                    else -> previousCost ?: turnCost
                }
            )
        }
    }
    val finalCost = when {
        sessionCostUsd > 0.0 -> sessionCostUsd
        hasTurnCost -> turnCostSum
        else -> null
    }
    val summary = if (totalRequests == 0 && finalCost == null) SessionUsageSummary.EMPTY else SessionUsageSummary(
        conversationId = conversationId,
        totalInputTokens = totalInput,
        totalOutputTokens = totalOutput,
        totalCacheReadTokens = totalCacheRead,
        totalCacheWriteTokens = totalCacheWrite,
        totalRequests = totalRequests,
        totalDurationMs = totalDurationMs,
        totalCostUsd = finalCost,
        source = MetricSource.EXACT,
        modelRecords = byModel.values.toList(),
        updatedAtMs = System.currentTimeMillis()
    )
    cachedUsageSummary = conversationId to summary
    return summary
}

internal fun ClaudeTranscript.toChatMessagesImpl(): List<ChatMessage> {
    val sessionTasks = linkedMapOf<String, PlanStepItem>()
    val nextTaskId = intArrayOf(1)
    return turns.map { turn ->
        val cached = turn.cached
        if (cached != null && turn.cachedVersion == turn.version) {
            if (turn is AssistantTurn) advanceTaskState(turn, sessionTasks, nextTaskId)
            return@map cached
        }
        val msg = when (turn) {
            is UserTurn -> ChatMessage(
                id = "user_${turn.uuid}",
                conversationId = conversationId,
                role = MessageRole.USER,
                content = turn.text,
                attachments = turn.attachments,
                stepIndex = turn.stepIndex,
                createdAt = turn.createdAt
            )
            is AssistantTurn -> assistantMessage(turn, sessionTasks, nextTaskId)
            is SummaryTurn -> ChatMessage(
                id = turn.id,
                conversationId = conversationId,
                role = if (turn.text.isEmpty()) MessageRole.ASSISTANT else MessageRole.SUMMARY,
                content = turn.text,
                contextSummary = turn.text.takeIf { it.isNotEmpty() },
                structuredBlocks = if (turn.text.isEmpty()) listOf(StructuredBlock.CompactionEvent(
                    id = turn.id, nativeEventId = turn.id
                )) else emptyList()
            )
        }
        turn.cached = msg
        turn.cachedVersion = turn.version
        msg
    }
}

private fun ClaudeTranscript.advanceTaskState(
    turn: AssistantTurn,
    sessionTasks: LinkedHashMap<String, PlanStepItem>,
    nextTaskId: IntArray
) {
    val seen = hashSetOf<String>()
    for (part in turn.parts) {
        if (part !is Part.Tool) continue
        val tool = tools[part.toolUseId] ?: continue
        if (!seen.add(tool.id)) continue
        val status = ExecutionState.fromLegacyStatus(tool.status)
        if (status != ExecutionState.FAILED && status != ExecutionState.WAITING_APPROVAL) {
            updateTaskState(tool, sessionTasks, nextTaskId)
        }
    }
}

private fun updateTaskState(
    tool: ToolState,
    sessionTasks: LinkedHashMap<String, PlanStepItem>,
    nextTaskId: IntArray
): Boolean {
    val input = tool.input ?: return false
    return when (tool.name) {
        "TodoWrite" -> {
            val arr = input["todos"] as? JsonArray ?: return false
            val parsed = arr.mapNotNull { entry ->
                val todo = entry as? JsonObject ?: return@mapNotNull null
                val text = (todo["content"] as? JsonPrimitive)?.contentOrNull?.trim()
                    ?.takeIf { it.isNotBlank() }
                    ?: (todo["subject"] as? JsonPrimitive)?.contentOrNull?.trim()
                        ?.takeIf { it.isNotBlank() }
                    ?: return@mapNotNull null
                val st = (todo["status"] as? JsonPrimitive)?.contentOrNull?.trim()
                    ?.takeIf { it.isNotBlank() } ?: "pending"
                PlanStepItem(text, st)
            }
            sessionTasks.clear()
            parsed.forEachIndexed { idx, item -> sessionTasks["todo_$idx"] = item }
            true
        }
        "TaskCreate" -> {
            val subject = (input["subject"] as? JsonPrimitive)?.contentOrNull?.trim()
                ?.takeIf { it.isNotBlank() }
                ?: (input["activeForm"] as? JsonPrimitive)?.contentOrNull?.trim()
                    ?.takeIf { it.isNotBlank() }
                ?: (input["description"] as? JsonPrimitive)?.contentOrNull?.trim()
                    ?.takeIf { it.isNotBlank() }
                ?: return false
            val extractedId = extractTaskIdFromOutput(tool.output)
            val taskId = if (extractedId != null) {
                extractedId.toIntOrNull()?.let { num ->
                    if (num >= nextTaskId[0]) nextTaskId[0] = num + 1
                }
                extractedId
            } else {
                (nextTaskId[0]++).toString()
            }
            val st = (input["status"] as? JsonPrimitive)?.contentOrNull?.trim()
                ?.takeIf { it.isNotBlank() } ?: "pending"
            sessionTasks[taskId] = PlanStepItem(subject, st)
            true
        }
        "TaskUpdate" -> {
            val taskId = (input["taskId"] as? JsonPrimitive)?.contentOrNull?.trim()
                ?.takeIf { it.isNotBlank() }
                ?: (input["id"] as? JsonPrimitive)?.contentOrNull?.trim()
                    ?.takeIf { it.isNotBlank() }
                ?: return false
            val st = (input["status"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()
            if (st == "deleted") {
                sessionTasks.remove(taskId)
                return true
            }
            val existing = sessionTasks[taskId]
            val subject = (input["subject"] as? JsonPrimitive)?.contentOrNull?.trim()
                ?.takeIf { it.isNotBlank() }
                ?: existing?.text
                ?: "Task #$taskId"
            val nextStatus = st?.takeIf { it.isNotBlank() } ?: existing?.status ?: "pending"
            sessionTasks[taskId] = PlanStepItem(subject, nextStatus)
            true
        }
        else -> false
    }
}

private fun extractTaskIdFromOutput(output: String): String? {
    val trimmed = output.trim()
    if (trimmed.isEmpty()) return null
    val match = TASK_ID_REGEX.find(trimmed) ?: return null
    return match.groupValues.getOrNull(1)?.takeIf { it.isNotBlank() }
        ?: match.groupValues.getOrNull(2)?.takeIf { it.isNotBlank() }
}

private fun ClaudeTranscript.assistantMessage(
    turn: AssistantTurn,
    sessionTasks: LinkedHashMap<String, PlanStepItem>,
    nextTaskId: IntArray
): ChatMessage {
    val contentParts = mutableListOf<String>()
    val thoughts = mutableListOf<String>()
    val toolCalls = mutableListOf<ToolCall>()
    var seenToolIds: HashSet<String>? = null
    val blocks = mutableListOf<StructuredBlock>()
    val lastToolIndex = turn.parts.indexOfLast { it is Part.Tool }
    val lastTextIndex = if (turn.isStreaming) -1 else turn.parts.indexOfLast { it is Part.Text }
    for ((index, part) in turn.parts.withIndex()) {
        val blockId = "${turn.id}:part:$index"
        when (part) {
            is Part.Thinking -> {
                val t = part.text.toString().trim()
                if (t.isNotBlank()) {
                    val tag = if (part.streaming && turn.isStreaming) ":streaming" else ""
                    contentParts.add("<!-- thought$tag -->\n$t\n<!-- /thought -->")
                    thoughts.add(t)
                    val streaming = part.streaming && turn.isStreaming
                    blocks += StructuredBlock.Thinking(blockId, sequence = index,
                        status = if (streaming) ExecutionState.RUNNING else ExecutionState.SUCCESS,
                        text = t, isStreaming = streaming)
                }
            }
            is Part.Text -> part.text.toString().trim().takeIf { it.isNotBlank() }?.let { text ->
                contentParts.add(text)
                val intermediate = index < lastToolIndex
                val streaming = turn.isStreaming && index == turn.parts.lastIndex
                blocks += StructuredBlock.Text(blockId, sequence = index,
                    status = if (streaming) ExecutionState.RUNNING else ExecutionState.SUCCESS,
                    markdown = text, isStreaming = streaming, isIntermediate = intermediate,
                    isFinal = !turn.isStreaming && !intermediate && index == lastTextIndex)
            }
            is Part.Tool -> {
                val tool = tools[part.toolUseId] ?: continue
                val seen = seenToolIds ?: hashSetOf<String>().also { seenToolIds = it }
                if (seen.add(tool.id)) {
                    val call = tool.toToolCall()
                    toolCalls.add(call)
                    contentParts.add("<!-- tool_call:${tool.id} -->")
                    val status = ExecutionState.fromLegacyStatus(call.status)
                    val taskSteps = if (status != ExecutionState.FAILED && status != ExecutionState.WAITING_APPROVAL &&
                        updateTaskState(tool, sessionTasks, nextTaskId)) {
                        sessionTasks.values.toList()
                    } else null
                    blocks += if (taskSteps != null) {
                        StructuredBlock.PlanProgress(blockId, sequence = index,
                            nativeEventId = tool.id, timestampMs = tool.startedAt,
                            status = status, steps = taskSteps, title = "任务计划")
                    } else if (tool.name in setOf("Agent", "Task") && status != ExecutionState.WAITING_APPROVAL) {
                        val taskDescription = tool.taskDescription
                            ?: (tool.input?.get("description") as? JsonPrimitive)?.contentOrNull
                            ?: (tool.input?.get("prompt") as? JsonPrimitive)?.contentOrNull
                        val type = tool.taskType
                            ?: (tool.input?.get("subagent_type") as? JsonPrimitive)?.contentOrNull
                        StructuredBlock.SubagentActivity(blockId, sequence = index, nativeEventId = tool.id,
                            timestampMs = tool.startedAt, status = tool.taskStatus ?: status,
                            agentType = type.orEmpty(), taskPrompt = taskDescription.orEmpty(),
                            resultSummary = tool.progress ?: tool.output.take(240), durationMs = tool.durationMs)
                    } else {
                        StructuredBlock.ToolExecution(blockId, sequence = index,
                            nativeEventId = tool.id, timestampMs = tool.startedAt,
                            status = status, toolCallId = call.id, toolCall = call,
                            argumentsRaw = call.inputRaw)
                    }
                }
            }
            is Part.Error -> {
                val error = ChatErrorPresentation(part.title, part.message)
                contentParts.add(error.marker())
                blocks += StructuredBlock.ErrorDetail(blockId, sequence = index,
                    title = part.title, userMessage = part.message, shortError = part.message,
                    rawJson = error.json)
            }
        }
    }
    val usage = (turn.resultUsage ?: turn.lastMessageUsage?.toTokenUsage())?.copy(model = turn.model)
    return ChatMessage(
        id = turn.id,
        conversationId = conversationId,
        role = MessageRole.ASSISTANT,
        content = contentParts.joinToString("\n\n").trim(),
        thoughtText = thoughts.joinToString("\n\n").trim().takeIf { it.isNotBlank() },
        toolCalls = toolCalls,
        isStreaming = turn.isStreaming,
        tokenUsage = if (turn.isStreaming) null else usage,
        responseDurationMs = turn.responseDurationMs.takeUnless { turn.isStreaming },
        modelId = turn.model,
        structuredBlocks = blocks,
        nativeTurnId = turn.id
    )
}

private fun ToolState.toToolCall(): ToolCall {
    val obj = input ?: JsonObject(emptyMap())
    val shownOutput = when {
        output.isNotBlank() -> output
        name == "TodoWrite" -> todoChecklist(obj)
        name == "ExitPlanMode" -> (obj["plan"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        else -> progress.orEmpty()
    }
    val type = toolTypeFor(name)
    val path = if (type == ToolType.VIEW_FILE || type == ToolType.EDIT_FILE)
        (obj["file_path"] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) else null
    val line = if (name == "Read") (obj["offset"] as? JsonPrimitive)
        ?.takeUnless { it.isString }?.longOrNull?.takeIf { it > 0 } else null
    return ToolCall(
        id = id,
        name = name,
        toolType = type,
        command = describeTool(name, obj),
        status = status,
        output = shownOutput,
        durationMs = durationMs,
        stepIndex = stepIndex,
        interactionType = "claude",
        questionnaire = if (name == "AskUserQuestion") questionnaireFrom(obj) else null,
        inputRaw = input?.toString(),
        filePaths = listOfNotNull(path),
        fileLineNumbers = if (path != null && line != null) mapOf(path to line) else emptyMap(),
        actionTitle = (obj["description"] as? JsonPrimitive)?.takeIf { it.isString }
            ?.contentOrNull?.takeIf(String::isNotBlank) ?: taskDescription
    )
}

/** Claude reports cache reads separately; the token pill shows prompt (uncached) + cached + output. */
internal fun ClaudeUsage.toTokenUsage(durationMs: Long = 0, costUsd: Double? = null): TokenUsage? {
    val prompt = input_tokens + cache_creation_input_tokens
    if (prompt + cache_read_input_tokens + output_tokens == 0) return null
    return TokenUsage(
        promptTokens = prompt,
        outputTokens = output_tokens,
        cachedTokens = cache_read_input_tokens,
        cacheCreationTokens = cache_creation_input_tokens,
        totalTokens = prompt + cache_read_input_tokens + output_tokens,
        durationMs = durationMs,
        costUsd = costUsd
    )
}
