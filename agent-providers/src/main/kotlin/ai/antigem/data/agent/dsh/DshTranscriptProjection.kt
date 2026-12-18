package ai.antigem.data.agent.dsh

import ai.antigem.data.agent.dsh.DshTranscript.*
import ai.antigem.data.agent.dsh.DshTranscript.Companion.ACTION_CARD_OPEN_REGEX
import ai.antigem.data.agent.dsh.DshTranscript.Companion.SUBAGENT_TOOL_NAMES
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.PlanStepItem
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.domain.model.TokenUsage
import ai.antigem.domain.model.ToolCall
import ai.antigem.domain.model.ToolType
import ai.antigem.protocol.dsh.DshActionCard
import ai.antigem.protocol.dsh.DshProtocol
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject

// ChatMessage projection, turn folding, workflow/subagent blocks, attachments, tools, usage, todos, and action cards.

private class DshTurnAccumulator(
    val anchorSeq: Int,
    val turnId: String,
    val createdAt: Long,
    val sequence: Int
) {
    var modelId: String? = null
    val textParts = ArrayList<String>()
    val thoughtParts = ArrayList<String>()
    val toolCalls = ArrayList<ToolCall>()
    val toolCallIds = HashSet<String>()
    val blocks = ArrayList<StructuredBlock>()
    var tokenUsage: TokenUsage? = null

    fun isEmpty(): Boolean =
        textParts.isEmpty() && thoughtParts.isEmpty() && toolCalls.isEmpty() && blocks.isEmpty()

    fun mergeUsage(next: TokenUsage) {
        val prev = tokenUsage
        tokenUsage = if (prev == null) {
            next.copy(requestCount = next.requestCount.coerceAtLeast(1))
        } else {
            TokenUsage(
                promptTokens = prev.promptTokens + next.promptTokens,
                outputTokens = prev.outputTokens + next.outputTokens,
                cachedTokens = prev.cachedTokens + next.cachedTokens,
                cacheCreationTokens = prev.cacheCreationTokens + next.cacheCreationTokens,
                reasoningTokens = prev.reasoningTokens + next.reasoningTokens,
                durationMs = prev.durationMs + next.durationMs,
                totalTokens = prev.totalTokens + next.totalTokens,
                requestCount = prev.requestCount.coerceAtLeast(1) + next.requestCount.coerceAtLeast(1),
                updatedAtMs = maxOf(prev.updatedAtMs, next.updatedAtMs),
                model = next.model ?: prev.model
            )
        }
    }

    fun toSnapshot(): OpenTurnSnapshot = OpenTurnSnapshot(
        anchorSeq = anchorSeq,
        turnId = turnId,
        createdAt = createdAt,
        sequence = sequence,
        modelId = modelId,
        textParts = textParts.toList(),
        thoughtParts = thoughtParts.toList(),
        toolCalls = toolCalls.toList(),
        blocks = blocks.toList(),
        tokenUsage = tokenUsage
    )

    fun toChatMessage(
        conversationId: String,
        isStreaming: Boolean,
        responseDurationMs: Long? = null
    ): ChatMessage = ChatMessage(
        id = turnId,
        conversationId = conversationId,
        role = MessageRole.ASSISTANT,
        content = textParts.joinToString("\n\n"),
        thoughtText = thoughtParts.joinToString("\n\n").takeIf { it.isNotBlank() },
        toolCalls = toolCalls.toList(),
        structuredBlocks = finalizeTurnStructuredBlocks(blocks, isTurnStreaming = isStreaming),
        isStreaming = isStreaming,
        tokenUsage = tokenUsage,
        createdAt = createdAt,
        modelId = modelId,
        responseDurationMs = responseDurationMs,
        nativeTurnId = turnId,
        nativeEventId = turnId,
        sequence = sequence
    )
}

internal fun DshTranscript.toChatMessagesImpl(): List<ChatMessage> {
    val cached = resolveDurableProjectionCache()
    lastCompletedTurnAssistantId = cached.lastCompletedTurnAssistantId

    if (draftParts.isEmpty()) {
        return cached.messagesWithoutDraft
    }

    val openTurn = cached.openTurn
    val anchorSeq = openTurn?.anchorSeq ?: cached.openTurnAnchorSeq ?: (cursorSeq.coerceAtLeast(0) + 1)
    val turnId = openTurn?.turnId ?: "dsh-turn-$anchorSeq"
    val draftTs = turnStartedAtMs ?: System.currentTimeMillis()
    val attemptTag = draftAttemptId ?: "live"

    val textParts = ArrayList<String>(openTurn?.textParts.orEmpty())
    val thoughtParts = ArrayList<String>(openTurn?.thoughtParts.orEmpty())
    val toolCalls = ArrayList<ToolCall>(openTurn?.toolCalls.orEmpty())
    val seenToolIds = toolCalls.mapTo(HashSet()) { it.id }
    val combinedBlocks = ArrayList<StructuredBlock>(openTurn?.blocks.orEmpty())

    for ((draftIdx, part) in draftParts.withIndex()) {
        when (part) {
            is DraftPart.Reasoning -> {
                val text = part.text.toString()
                if (text.isNotBlank()) {
                    thoughtParts += text
                    val blockId = "dsh-draft-thought-$attemptTag-$draftIdx"
                    combinedBlocks += StructuredBlock.Thinking(
                        id = blockId,
                        timestampMs = draftTs,
                        status = ExecutionState.RUNNING,
                        nativeEventId = blockId,
                        text = text,
                        isStreaming = true
                    )
                }
            }
            is DraftPart.Text -> {
                val cleaned = stripActionCardFences(part.text.toString(), "draft", 0).first
                if (cleaned.isNotBlank()) {
                    textParts += cleaned
                    val blockId = "dsh-draft-text-$attemptTag-$draftIdx"
                    combinedBlocks += StructuredBlock.Text(
                        id = blockId,
                        timestampMs = draftTs,
                        status = ExecutionState.RUNNING,
                        nativeEventId = blockId,
                        markdown = cleaned,
                        isStreaming = true
                    )
                }
            }
            is DraftPart.ToolCallDraft -> {
                val argsText = part.args.toString()
                val tool = ToolCall(
                    id = part.callId,
                    name = formatToolName(part.name),
                    toolType = classifyToolType(part.name),
                    command = argsText,
                    status = "RUNNING",
                    output = "",
                    inputRaw = argsText
                )
                if (seenToolIds.add(tool.id)) {
                    toolCalls += tool
                    combinedBlocks += buildToolExecutionBlock(tool, draftTs)
                }
            }
        }
    }

    val result = ArrayList<ChatMessage>(cached.prefixMessages.size + 1)
    result.addAll(cached.prefixMessages)
    if (combinedBlocks.isNotEmpty() || textParts.isNotEmpty() || thoughtParts.isNotEmpty() || toolCalls.isNotEmpty()) {
        result += ChatMessage(
            id = turnId,
            conversationId = conversationId,
            role = MessageRole.ASSISTANT,
            content = textParts.joinToString("\n\n"),
            thoughtText = thoughtParts.joinToString("\n\n").takeIf { it.isNotBlank() },
            toolCalls = toolCalls,
            structuredBlocks = finalizeTurnStructuredBlocks(combinedBlocks, isTurnStreaming = true),
            isStreaming = true,
            tokenUsage = openTurn?.tokenUsage,
            createdAt = openTurn?.createdAt ?: draftTs,
            modelId = openTurn?.modelId,
            nativeTurnId = turnId,
            nativeEventId = turnId,
            sequence = openTurn?.sequence ?: anchorSeq
        )
    }
    return result
}

private fun DshTranscript.resolveDurableProjectionCache(): DurableProjectionCache {
    val existing = durableProjectionCache
    if (existing != null &&
        existing.revision == durableProjectionRevision &&
        existing.running == running &&
        existing.unresolvedImageIds.none { !resolveCachedImagePath(it).isNullOrBlank() }
    ) {
        return existing
    }
    return buildDurableProjectionCache().also { durableProjectionCache = it }
}

private fun DshTranscript.buildDurableProjectionCache(): DurableProjectionCache {
    durableProjectionBuildCount += 1
    val prefixMessages = ArrayList<ChatMessage>(durableEvents.size + 1)
    var completedTurnAssistantId: String? = null
    var activeTurnStartSeq: Int? = null
    var turnStartTime: Long? = null
    var lastUserSeq: Int? = null
    var activeTurn: DshTurnAccumulator? = null
    val unresolvedImageIds = ArrayList<String>()
    val toolResults = HashMap<String, Pair<String, Boolean>>() // callId -> (output, ok)
    val workflowRunNames = HashMap<String, String>()
    val workflowBlockOwners = HashMap<String, Pair<DshTurnAccumulator, String>>() // key -> (turn, blockId)
    val workflowRunKeys = HashMap<String, MutableList<String>>() // runId -> keys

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

    fun ensureActiveTurn(fallbackSeq: Int, fallbackTs: Long): DshTurnAccumulator {
        activeTurn?.let { return it }
        val anchorSeq = activeTurnStartSeq ?: lastUserSeq ?: fallbackSeq
        return DshTurnAccumulator(
            anchorSeq = anchorSeq,
            turnId = "dsh-turn-$anchorSeq",
            createdAt = fallbackTs,
            sequence = fallbackSeq
        ).also { activeTurn = it }
    }

    fun flushActiveTurn(
        isTurnStreaming: Boolean,
        durationMs: Long? = null,
        markCompleted: Boolean = false
    ) {
        val turn = activeTurn ?: return
        activeTurn = null
        if (turn.isEmpty()) return
        val msg = turn.toChatMessage(
            conversationId = conversationId,
            isStreaming = isTurnStreaming,
            responseDurationMs = durationMs
        )
        if (markCompleted && (msg.content.isNotBlank() || msg.structuredBlocks.isNotEmpty())) {
            completedTurnAssistantId = msg.id
        }
        prefixMessages += msg
    }

    fun updateWorkflowBlockStatus(key: String, newState: ExecutionState, onlyIfRunning: Boolean = false) {
        val (ownerTurn, blockId) = workflowBlockOwners[key] ?: return
        if (ownerTurn === activeTurn) {
            val idx = ownerTurn.blocks.indexOfFirst { it.id == blockId }
            val existing = ownerTurn.blocks.getOrNull(idx) as? StructuredBlock.SubagentActivity ?: return
            if (onlyIfRunning && existing.status != ExecutionState.RUNNING) return
            ownerTurn.blocks[idx] = existing.copy(status = newState)
            return
        }
        val msgIdx = prefixMessages.indexOfLast { it.id == ownerTurn.turnId }
        if (msgIdx < 0) return
        val existingMsg = prefixMessages[msgIdx]
        val blkIdx = existingMsg.structuredBlocks.indexOfFirst { it.id == blockId }
        val existingBlk = existingMsg.structuredBlocks.getOrNull(blkIdx) as? StructuredBlock.SubagentActivity ?: return
        if (onlyIfRunning && existingBlk.status != ExecutionState.RUNNING) return
        val updatedBlocks = existingMsg.structuredBlocks.toMutableList()
        updatedBlocks[blkIdx] = existingBlk.copy(status = newState)
        prefixMessages[msgIdx] = existingMsg.copy(structuredBlocks = updatedBlocks)
    }

    for ((seq, event) in durableEvents) {
        val type = event.str("type") ?: continue
        val data = (event["data"] as? JsonObject) ?: event
        val nativeTime = event.long("timestamp") ?: event.long("time")
        val ts = nativeTime ?: System.currentTimeMillis()
        when (type) {
            "turn/start" -> {
                flushActiveTurn(isTurnStreaming = false)
                completedTurnAssistantId = null
                activeTurnStartSeq = seq
                turnStartTime = nativeTime
            }
            "user/message" -> {
                val sourceObj = data["source"] as? JsonObject
                val sourceKind = sourceObj?.str("kind")
                if (sourceKind != null && sourceKind != "user") continue
                val parts = (data["content"] as? JsonArray) ?: ((data["message"] as? JsonObject)?.get("content") as? JsonArray)
                val rawText = extractPartsByType(parts, "text")
                val (text, refAttachments) = ai.antigem.data.files.AttachedFiles.extract(rawText, "dsh-u-$seq")
                val attachments = extractAttachments(parts, seq) + refAttachments
                if (text.isBlank() && attachments.isEmpty()) continue
                if (activeTurn != null && !activeTurn!!.isEmpty()) {
                    flushActiveTurn(isTurnStreaming = false)
                    activeTurnStartSeq = null
                }
                for (att in attachments) {
                    if (att.isImage && att.localUri.isNullOrBlank()) {
                        unresolvedImageIds += att.id
                    }
                }
                val renderClientId = (
                    data.str("clientId")
                        ?: sourceObj?.str("clientId")
                        ?: sourceObj?.str("rpcId")
                    )?.takeIf { it.isNotBlank() }
                    ?: boundUserRenderClientIds[seq]
                prefixMessages += ChatMessage(
                    id = "dsh-u-$seq",
                    conversationId = conversationId,
                    role = MessageRole.USER,
                    isSupplement = steering.matches(seq, data),
                    content = text,
                    attachments = attachments,
                    createdAt = ts,
                    sequence = seq,
                    renderClientId = renderClientId
                )
                lastUserSeq = seq
            }
            "assistant/message" -> {
                val turn = ensureActiveTurn(seq, ts)
                val msgObj = (data["message"] as? JsonObject) ?: data
                val contentArr = msgObj["content"] as? JsonArray
                val msgId = msgObj.str("id")?.takeIf { it.isNotBlank() } ?: "dsh-a-$seq"
                val turnNum = data.int("turn") ?: 0
                (data.str("model") ?: msgObj.str("model"))?.takeIf { it.isNotBlank() }?.let {
                    turn.modelId = it
                }
                if (contentArr != null) {
                    for ((partIdx, el) in contentArr.withIndex()) {
                        val obj = el as? JsonObject ?: continue
                        when (obj.str("type")) {
                            "reasoning" -> {
                                val reasoningText = obj.str("text")
                                if (!reasoningText.isNullOrBlank()) {
                                    turn.thoughtParts += reasoningText
                                    val blockId = "dsh-thought-$seq-$partIdx"
                                    turn.blocks += StructuredBlock.Thinking(
                                        id = blockId,
                                        timestampMs = ts,
                                        status = ExecutionState.SUCCESS,
                                        nativeEventId = blockId,
                                        text = reasoningText,
                                        isStreaming = false
                                    )
                                }
                            }
                            "text" -> {
                                val rawText = obj.str("text").orEmpty()
                                val (cleaned, inlineCard) = stripActionCardFences(rawText, msgId, turnNum)
                                if (inlineCard != null && inlineCard.cardId !in actionCardProposals) {
                                    actionCardProposals[inlineCard.cardId] = inlineCard
                                }
                                if (cleaned.isNotBlank()) {
                                    turn.textParts += cleaned
                                    val blockId = "dsh-text-$seq-$partIdx"
                                    turn.blocks += StructuredBlock.Text(
                                        id = blockId,
                                        timestampMs = ts,
                                        status = ExecutionState.SUCCESS,
                                        nativeEventId = blockId,
                                        markdown = cleaned,
                                        isStreaming = false
                                    )
                                }
                            }
                            "tool-call" -> {
                                val callId = obj.str("callId") ?: obj.str("id") ?: continue
                                val name = obj.str("name") ?: "tool"
                                val rawArgs = obj.str("arguments") ?: obj["input"]?.toString() ?: ""
                                val res = toolResults[callId]
                                val tool = ToolCall(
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
                                if (turn.toolCallIds.add(callId)) {
                                    turn.toolCalls += tool
                                    val lower = name.lowercase()
                                    if (lower in SUBAGENT_TOOL_NAMES || lower.contains("subagent")) {
                                        turn.blocks += buildSubagentBlock(obj, callId, name, res, seq, ts)
                                    } else {
                                        turn.blocks += buildToolExecutionBlock(tool, ts)
                                    }
                                }
                            }
                        }
                    }
                }
                val rawUsage = data["usage"] as? JsonObject
                val usage = parseUsage(rawUsage)?.let { parsed ->
                    // Only native DSH counters are disjoint. Never price a restored message at refresh time.
                    if (nativeTime != null && rawUsage?.int("inputTokens") != null &&
                        rawUsage.int("outputTokens") != null
                    ) parsed.copy(updatedAtMs = nativeTime) else parsed
                }
                if (usage != null) {
                    turn.mergeUsage(usage)
                }
            }
            "turn/end" -> {
                val startTime = turnStartTime
                val durationMs = if (startTime != null && nativeTime != null && nativeTime > startTime) {
                    nativeTime - startTime
                } else null
                flushActiveTurn(isTurnStreaming = false, durationMs = durationMs, markCompleted = true)
                activeTurnStartSeq = null
                turnStartTime = null
                val reason = data["reason"] as? JsonObject
                val kind = reason?.str("kind")
                val failure = event.dshFailure()
                if (failure != null) {
                    val code = failure.code
                    val msg = failure.message
                    val detail = dshSaveFailure("dsh-err-$seq", msg, code)?.safeSaveCard()
                        ?: StructuredBlock.ErrorDetail("dsh-err-$seq", title = code?.let { "执行失败（$it）" } ?: "执行失败", userMessage = msg)
                    prefixMessages += ChatMessage(
                        id = "dsh-err-$seq",
                        conversationId = conversationId,
                        role = MessageRole.SYSTEM,
                        content = "**${detail.title}：** ${detail.userMessage}",
                        structuredBlocks = listOf(detail),
                        createdAt = ts,
                        sequence = seq
                    )
                } else if (kind == "max-tokens") {
                    prefixMessages += ChatMessage(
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
            "tool-workflow/run-start" -> {
                val runId = data.str("runId") ?: continue
                workflowRunNames[runId] = data.str("name") ?: data.str("workflowName") ?: "Workflow"
            }
            "tool-workflow/agent-start" -> {
                val runId = data.str("runId") ?: continue
                val childId = data.str("childId") ?: data.str("sessionId")
                val key = "$runId:${childId ?: seq}"
                val blockId = "dsh-wf-$runId-${childId ?: seq}"
                val runName = workflowRunNames[runId] ?: "Workflow"
                val phasePrefix = data.str("phase")?.takeIf { it.isNotBlank() }?.let { "[$it] " }.orEmpty()
                val label = data.str("label") ?: data.str("role") ?: data.str("name") ?: "工作流成员"
                val turn = ensureActiveTurn(seq, ts)
                val wfBlock = StructuredBlock.SubagentActivity(
                    id = blockId,
                    sequence = seq,
                    timestampMs = event.long("timestamp") ?: event.long("ts") ?: ts,
                    status = ExecutionState.RUNNING,
                    nativeEventId = runId,
                    childConversationId = childId,
                    role = "$phasePrefix$label",
                    agentType = "Workflow · $runName",
                    taskPrompt = label
                )
                val existingIdx = turn.blocks.indexOfFirst { it.id == blockId }
                if (existingIdx >= 0) turn.blocks[existingIdx] = wfBlock else turn.blocks += wfBlock
                workflowBlockOwners[key] = turn to blockId
                workflowRunKeys.getOrPut(runId) { mutableListOf() }.add(key)
            }
            "tool-workflow/agent-end" -> {
                val runId = data.str("runId") ?: continue
                val childId = data.str("childId") ?: data.str("sessionId")
                val key = "$runId:${childId ?: seq}"
                val outcome = data.str("outcome") ?: data.str("status") ?: "completed"
                val state = when (outcome.lowercase()) {
                    "completed", "ok", "success" -> ExecutionState.SUCCESS
                    "cancelled", "interrupted" -> ExecutionState.CANCELED
                    else -> ExecutionState.FAILED
                }
                updateWorkflowBlockStatus(key, state, onlyIfRunning = false)
            }
            "tool-workflow/run-end" -> {
                val runId = data.str("runId") ?: continue
                val reason = data.str("stopReason") ?: data.str("status") ?: "completed"
                val fallback = when (reason.lowercase()) {
                    "completed", "ok", "success" -> ExecutionState.SUCCESS
                    "cancelled", "interrupted" -> ExecutionState.CANCELED
                    else -> ExecutionState.FAILED
                }
                workflowRunKeys[runId].orEmpty().forEach { key ->
                    updateWorkflowBlockStatus(key, fallback, onlyIfRunning = true)
                }
            }
            "deliverables/presented" -> {
                val files = (data["files"] as? JsonArray).orEmpty().mapIndexedNotNull { idx, el ->
                    val fObj = el as? JsonObject ?: return@mapIndexedNotNull null
                    val rawPath = fObj.str("path")?.trim()?.takeIf { it.isNotBlank() } ?: return@mapIndexedNotNull null
                    // Leave absolute file URIs and home references for the chat's scoped resolver.
                    val resolvedPath = when {
                        sessionCwd.isNullOrBlank() || rawPath.startsWith("/") -> rawPath
                        rawPath.startsWith("file:///", ignoreCase = true) || rawPath == "~" || rawPath.startsWith("~/") -> rawPath
                        else -> "${sessionCwd.trimEnd('/')}/$rawPath"
                    }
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
                    val turn = ensureActiveTurn(seq, ts)
                    turn.blocks.addAll(files)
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
                if (activeTurn != null || steps.isNotEmpty()) {
                    val turn = ensureActiveTurn(seq, ts)
                    turn.blocks += planBlock
                }
            }
            "turn/error", "session/error" -> {
                flushActiveTurn(isTurnStreaming = false)
                val failure = requireNotNull(event.dshFailure())
                val msg = failure.message
                val detail = dshSaveFailure("dsh-err-$seq", msg, failure.code)?.safeSaveCard()
                    ?: StructuredBlock.ErrorDetail("dsh-err-$seq", title = "执行失败", userMessage = msg)
                prefixMessages += ChatMessage(
                    id = "dsh-err-$seq",
                    conversationId = conversationId,
                    role = MessageRole.SYSTEM,
                    content = "**${detail.title}：** ${detail.userMessage}",
                    structuredBlocks = listOf(detail),
                    createdAt = ts,
                    sequence = seq
                )
            }
        }
    }

    // If the session snapshot holds active todos from before the loaded window, attach them so
    // Agclio's existing ExecutionPlanCapsule displays them immediately on open.
    val hasPlanProgress = prefixMessages.any { msg -> msg.structuredBlocks.any { it is StructuredBlock.PlanProgress } } ||
        activeTurn?.blocks?.any { it is StructuredBlock.PlanProgress } == true
    if (snapshotTodos.isNotEmpty() && !hasPlanProgress) {
        val planSeq = (durableEvents.lastKeyOrNull() ?: 0) + 1
        val planBlock = buildPlanProgressBlock(
            id = "dsh-todo-snapshot",
            seq = planSeq,
            ts = System.currentTimeMillis(),
            steps = snapshotTodos
        )
        val currentTurn = activeTurn
        if (currentTurn != null) {
            currentTurn.blocks += planBlock
        } else {
            val lastAssistantIdx = prefixMessages.indexOfLast { it.role == MessageRole.ASSISTANT }
            if (lastAssistantIdx >= 0) {
                val existing = prefixMessages[lastAssistantIdx]
                prefixMessages[lastAssistantIdx] = existing.copy(
                    structuredBlocks = finalizeTurnStructuredBlocks(
                        existing.structuredBlocks + planBlock,
                        isTurnStreaming = existing.isStreaming
                    )
                )
            } else {
                val turnId = "dsh-turn-$planSeq"
                prefixMessages += ChatMessage(
                    id = "dsh-todo-snapshot",
                    conversationId = conversationId,
                    role = MessageRole.ASSISTANT,
                    content = "",
                    structuredBlocks = finalizeTurnStructuredBlocks(listOf(planBlock), isTurnStreaming = false),
                    createdAt = planBlock.timestampMs,
                    nativeTurnId = turnId,
                    nativeEventId = "dsh-todo-snapshot",
                    sequence = planBlock.sequence
                )
            }
        }
    }

    val openTurnSnapshot: OpenTurnSnapshot?
    val messagesWithoutDraft: List<ChatMessage>
    val trailingTurn = activeTurn?.takeUnless { it.isEmpty() }
    if (trailingTurn != null) {
        if (running) {
            openTurnSnapshot = trailingTurn.toSnapshot()
            val openMsg = trailingTurn.toChatMessage(conversationId = conversationId, isStreaming = true)
            messagesWithoutDraft = ArrayList<ChatMessage>(prefixMessages.size + 1).apply {
                addAll(prefixMessages)
                add(openMsg)
            }
        } else {
            prefixMessages += trailingTurn.toChatMessage(conversationId = conversationId, isStreaming = false)
            openTurnSnapshot = null
            messagesWithoutDraft = prefixMessages
        }
    } else {
        openTurnSnapshot = null
        messagesWithoutDraft = prefixMessages
    }

    return DurableProjectionCache(
        revision = durableProjectionRevision,
        running = running,
        prefixMessages = prefixMessages,
        messagesWithoutDraft = messagesWithoutDraft,
        openTurn = openTurnSnapshot,
        openTurnAnchorSeq = activeTurnStartSeq ?: lastUserSeq,
        lastCompletedTurnAssistantId = completedTurnAssistantId,
        unresolvedImageIds = unresolvedImageIds
    )
}

private fun DshTranscript.buildSubagentBlock(
    obj: JsonObject,
    callId: String,
    name: String,
    res: Pair<String, Boolean>?,
    seq: Int,
    ts: Long
): StructuredBlock.SubagentActivity {
    val argsObj = (obj["input"] as? JsonObject)
        ?: obj.str("arguments")?.let { runCatching { DshProtocol.json.parseToJsonElement(it) as? JsonObject }.getOrNull() }
    val state = when {
        res == null -> if (running) ExecutionState.RUNNING else ExecutionState.SUCCESS
        res.second -> ExecutionState.SUCCESS
        else -> ExecutionState.FAILED
    }
    return StructuredBlock.SubagentActivity(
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

internal fun DshTranscript.extractPartsByType(parts: JsonArray?, targetType: String): String {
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

internal fun DshTranscript.countAttachments(parts: JsonArray?): Int {
    if (parts == null) return 0
    var count = 0
    for (el in parts) {
        val type = (el as? JsonObject)?.str("type")
        if (type == "image" || type == "file") count++
    }
    return count
}

private fun DshTranscript.extractAttachments(parts: JsonArray?, seq: Int): List<ChatAttachment> {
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

internal fun DshTranscript.parseUsage(obj: JsonObject?): TokenUsage? {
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

private fun DshTranscript.formatToolName(rawName: String): String {
    if (!rawName.startsWith("mcp__")) return rawName
    val parts = rawName.removePrefix("mcp__").split("__", limit = 2)
    return if (parts.size == 2 && parts[0].isNotBlank() && parts[1].isNotBlank()) {
        "${parts[0]} · ${parts[1]}"
    } else {
        rawName
    }
}

internal fun DshTranscript.classifyToolType(name: String): ToolType {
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

internal fun DshTranscript.missingImageRefsImpl(): List<DshHistoryImage> {
    val refs = ArrayList<DshHistoryImage>()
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
                refs += DshHistoryImage(
                    attachmentId = attId,
                    mediaType = att.str("mediaType") ?: obj.str("mediaType"),
                    name = att.str("name") ?: obj.str("name"),
                    bytes = att.long("bytes"),
                    width = att.int("width"),
                    height = att.int("height")
                )
            }
        }
    }
    return refs
}

internal fun DshTranscript.activeActionCardsImpl(): List<DshActionCard> =
    actionCardProposals.values.mapNotNull { card ->
        val phase = actionCardDecisions[card.cardId] ?: card.phase
        val merged = card.copy(phase = phase)
        merged.takeUnless { it.isSettled }
    }

internal fun DshTranscript.applyActionCardsProjection(obj: JsonObject?) {
    actionCardProposals.clear()
    actionCardDecisions.clear()
    invalidateDurableProjection()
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
private fun DshTranscript.stripActionCardFences(text: String, cardId: String, turn: Int): Pair<String, DshActionCard?> {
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

private fun DshTranscript.parseActionCardJson(raw: String, cardId: String, turn: Int): DshActionCard? {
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

internal fun DshTranscript.parseTodoItems(arr: JsonArray?): List<PlanStepItem> {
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

private fun DshTranscript.buildPlanProgressBlock(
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
