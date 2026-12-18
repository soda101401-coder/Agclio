package ai.antigem.domain.chat

import android.util.Log
import ai.antigem.domain.chat.TrajectoryEngine.MessageProjection
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ChatTurn
import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.domain.model.ToolCall
import ai.antigem.domain.model.ToolType
import ai.antigem.domain.model.TurnBlock
import ai.antigem.domain.model.toSemanticCategory
import exa.language_server_pb.CortexStepStatus

/**
 * Returns the full conversational feed: Completed Turns (cached) + Active Turn (lightweight).
 */
internal fun TrajectoryEngine.getTurnsImpl(): List<ChatTurn> {
    val baseTurns = if (pendingUserTurn != null && completedTurns.none { it is ChatTurn.User && it.stepIndex == pendingUserTurn!!.stepIndex }) {
        completedTurns + pendingUserTurn!!
    } else {
        completedTurns.toList()
    }

    val nextAssistantStartStep = if (pendingUserTurn != null) activeTurnStartStep + 1 else activeTurnStartStep
    val turnId = "${conversationId}_$nextAssistantStartStep"
    val existingAssistantIdx = baseTurns.indexOfLast { it is ChatTurn.Assistant && it.turnId == turnId }

    if (activeStepsMap.isEmpty()) {
        if ((isRunning || pendingUserTurn != null) && !isWaitingInteraction) {
            if (existingAssistantIdx >= 0) {
                val existingTurn = baseTurns[existingAssistantIdx] as ChatTurn.Assistant
                val updatedTurn = existingTurn.copy(isStreaming = true)
                return applyTurnCosts(baseTurns.toMutableList().apply { set(existingAssistantIdx, updatedTurn) })
            }
            val activeTurn = ChatTurn.Assistant(
                turnId = turnId,
                blocks = emptyList(),
                isStreaming = true
            )
            return applyTurnCosts(baseTurns + activeTurn)
        }
        return applyTurnCosts(baseTurns)
    }

    val activeBlocks = mutableListOf<TurnBlock>()
    var waitingFound = false

    for ((stepIndex, step) in activeStepsMap.toSortedMap()) {
        val isStepRunning = isStepStatusActive(step.status)

        val isAskChoice = step.metadata?.tool_call?.name == "ask_question" ||
                step.generic?.args?.any { it.key == "ask_question" } == true ||
                step.ask_question != null ||
                step.requested_interaction?.ask_question != null
        val isWaiting = step.status == CortexStepStatus.CORTEX_STEP_STATUS_WAITING || step.requested_interaction != null ||
                (isAskChoice && step.status != CortexStepStatus.CORTEX_STEP_STATUS_DONE && step.status != CortexStepStatus.CORTEX_STEP_STATUS_CANCELED && step.status != CortexStepStatus.CORTEX_STEP_STATUS_ERROR)

        if (isWaiting && !userRespondedStepIndices.contains(stepIndex)) {
            waitingFound = true
        }

        extractStepBlocks(step, stepIndex, isStreaming = isStepRunning && isRunning, blocks = activeBlocks)
    }

    isWaitingInteraction = waitingFound

    val finalBlocks = if (existingAssistantIdx >= 0) {
        val existingTurn = baseTurns[existingAssistantIdx] as ChatTurn.Assistant
        (existingTurn.blocks.filterNot { eb -> activeBlocks.any { it.stepIndex == eb.stepIndex } } + activeBlocks)
            .sortedBy { it.stepIndex }
    } else {
        activeBlocks.toList()
    }

    val activeTurnUsage = computeTurnUsageStats(turnId, activeStepsMap.values, isLive = isRunning)
    val rawTurns = if (finalBlocks.isNotEmpty() || (isRunning && !isWaitingInteraction)) {
        val activeTurn = ChatTurn.Assistant(
            turnId = turnId,
            blocks = finalBlocks,
            isStreaming = isRunning && !isWaitingInteraction,
            tokenUsage = activeTurnUsage?.toLegacyTokenUsage(),
            turnUsage = activeTurnUsage,
            modelId = turnModel(activeStepsMap.values)
        )
        if (existingAssistantIdx >= 0) {
            baseTurns.toMutableList().apply {
                set(existingAssistantIdx, activeTurn)
            }
        } else {
            baseTurns + activeTurn
        }
    } else {
        baseTurns
    }
    return applyTurnCosts(rawTurns)
}

internal fun TrajectoryEngine.toChatMessagesImpl(convId: String, currentTurns: List<ChatTurn>): List<ChatMessage> {
    val messages = mutableListOf<ChatMessage>()
    val seenMsgIds = mutableSetOf<String>()
    val retainedProjections = HashSet<String>()

    for (turn in currentTurns) {
        when (turn) {
            is ChatTurn.User -> {
                val uId = "user_${convId}_${turn.stepIndex}"
                if (seenMsgIds.contains(uId)) {
                    continue
                }
                seenMsgIds.add(uId)
                retainedProjections.add(uId)
                val saved = messageProjections[uId]
                if (saved != null && saved.message.conversationId == convId &&
                    saved.message.sequence == messages.size &&
                    (saved.turn === turn || saved.turn == turn)) {
                    messages.add(saved.message)
                    continue
                }
                val message = ChatMessage(
                        id = uId,
                        conversationId = convId,
                        role = MessageRole.USER,
                        content = turn.text,
                        attachments = turn.attachments,
                        stepIndex = turn.stepIndex,
                        endStepIndex = turn.stepIndex,
                        createdAt = turn.createdAt ?: System.currentTimeMillis(),
                        rawContent = turn.rawText,
                        viaVoice = turn.viaVoice,
                        voiceLine = turn.voiceLine,
                        checkpointKey = turn.clientMessageId,
                        renderClientId = turn.renderClientId ?: turn.clientMessageId,
                        sequence = messages.size,
                        isSupplement = turn.isSupplement
                    )
                messageProjections[uId] = MessageProjection(turn, null, message)
                messages.add(message)
            }
            is ChatTurn.Assistant -> {
                var aId = turn.turnId.ifBlank { "asst_${convId}_$activeTurnStartStep" }
                var counter = 1
                while (seenMsgIds.contains(aId)) {
                    aId = "${turn.turnId}_$counter"
                    counter++
                }
                seenMsgIds.add(aId)

                val displayModel = turn.modelId?.let { modelDisplayName(it) }
                // Permission cards depend on separately mutable response state.
                // Reuse only non-streaming, permission-free projections.
                val cacheable = !turn.isStreaming && turn.blocks.none { it is TurnBlock.Permission }
                if (cacheable) {
                    retainedProjections.add(aId)
                    val saved = messageProjections[aId]
                    if (saved != null && saved.message.conversationId == convId &&
                        saved.message.sequence == messages.size && saved.displayModel == displayModel &&
                        (saved.turn === turn || saved.turn == turn)) {
                        messages.add(saved.message)
                        continue
                    }
                }

                val thoughts = mutableListOf<String>()
                var maxDuration: Long? = null
                val toolCalls = mutableListOf<ToolCall>()
                val contentParts = mutableListOf<String>()
                val structuredBlocks = mutableListOf<StructuredBlock>()

                val lastToolBlockIdx = turn.blocks.indexOfLast { it is TurnBlock.Tool || it is TurnBlock.Permission }
                val lastTextBlockIdx = turn.blocks.indexOfLast { it is TurnBlock.Text && it.markdown.isNotBlank() }

                for ((blockIdx, block) in turn.blocks.withIndex()) {
                    when (block) {
                        is TurnBlock.Thinking -> {
                            val thoughtText = block.thought.trim()
                            val streamTag = if (block.isStreaming) ":streaming" else ""
                            val durationMs = block.durationMs
                            val durTag = if (durationMs != null && durationMs > 0) ":$durationMs" else ""
                            if (thoughtText.isNotBlank()) {
                                contentParts.add("<!-- thought$streamTag$durTag -->\n$thoughtText\n<!-- /thought -->")
                                thoughts.add(thoughtText)
                                structuredBlocks.add(
                                    StructuredBlock.Thinking(
                                        id = "${aId}_thought_${block.stepIndex}",
                                        sequence = structuredBlocks.size,
                                        status = if (block.isStreaming) ExecutionState.RUNNING else ExecutionState.SUCCESS,
                                        nativeEventId = block.stepIndex.toString(),
                                        text = thoughtText,
                                        durationMs = durationMs,
                                        isStreaming = block.isStreaming
                                    )
                                )
                            }
                            if (durationMs != null && durationMs > 0) {
                                maxDuration = maxOf(maxDuration ?: 0L, durationMs)
                            }
                        }
                        is TurnBlock.Text -> {
                            val text = block.markdown.trim()
                            if (text.isNotBlank()) {
                                contentParts.add(text)
                                val hasToolAfter = lastToolBlockIdx > blockIdx
                                val isIntermediate = hasToolAfter
                                val isFinal = !turn.isStreaming && !hasToolAfter && blockIdx == lastTextBlockIdx
                                structuredBlocks.add(
                                    StructuredBlock.Text(
                                        id = "${aId}_text_${block.stepIndex}",
                                        sequence = structuredBlocks.size,
                                        status = if (block.isStreaming) ExecutionState.RUNNING else ExecutionState.SUCCESS,
                                        nativeEventId = block.stepIndex.toString(),
                                        markdown = text,
                                        isIntermediate = isIntermediate,
                                        isFinal = isFinal,
                                        isStreaming = block.isStreaming
                                    )
                                )
                            }
                        }
                        is TurnBlock.Tool -> {
                            if (toolCalls.none { it.stepIndex == block.stepIndex }) {
                                toolCalls.add(block.toolCall)
                                contentParts.add("<!-- tool_call:${block.toolCall.id} -->")
                                val tc = block.toolCall
                                val subagent = extractHubSubagentActivity(
                                    toolCall = tc,
                                    id = "${aId}_subagent_${block.stepIndex}",
                                    sequence = structuredBlocks.size,
                                    stepIndex = block.stepIndex,
                                )
                                structuredBlocks.add(
                                    subagent ?: StructuredBlock.ToolExecution(
                                        id = "${aId}_tool_${block.stepIndex}",
                                        sequence = structuredBlocks.size,
                                        status = ExecutionState.fromLegacyStatus(tc.status),
                                        nativeEventId = block.stepIndex.toString(),
                                        toolCallId = tc.id,
                                        toolCall = tc,
                                        category = tc.toolType.toSemanticCategory(tc.name, tc.command),
                                        argumentsSummary = tc.command,
                                        targetObject = tc.command.takeIf { it.isNotBlank() }
                                    )
                                )
                                extractHubUpdateStepsPlan(
                                    toolCall = tc,
                                    id = "${aId}_plan_${block.stepIndex}",
                                    sequence = structuredBlocks.size,
                                    stepIndex = block.stepIndex,
                                )?.let { structuredBlocks.add(it) }
                            }
                        }
                        is TurnBlock.Permission -> {
                            if (toolCalls.none { it.stepIndex == block.stepIndex }) {
                                val permCmd = block.interaction.permission?.resource?.target?.takeIf { it.isNotBlank() }
                                    ?: block.interaction.permission?.actionDescription?.takeIf { it.isNotBlank() }
                                    ?: "需要授权"
                                val permTool = ToolCall(
                                    id = block.stepIndex.toString(),
                                    name = block.interaction.permission?.resource?.action ?: "permission",
                                    toolType = ToolType.BASH,
                                    command = permCmd,
                                    status = if (userRespondedStepIndices.contains(block.stepIndex)) "RUNNING" else "PENDING_APPROVAL",
                                    stepIndex = block.stepIndex,
                                    trajectoryId = block.trajectoryId
                                )
                                toolCalls.add(permTool)
                                contentParts.add("<!-- tool_call:${permTool.id} -->")
                                structuredBlocks.add(
                                    StructuredBlock.InteractionRequest(
                                        id = "${aId}_perm_${block.stepIndex}",
                                        sequence = structuredBlocks.size,
                                        status = if (userRespondedStepIndices.contains(block.stepIndex)) ExecutionState.RUNNING else ExecutionState.WAITING_APPROVAL,
                                        nativeEventId = block.stepIndex.toString(),
                                        kind = "permission",
                                        title = block.interaction.permission?.resource?.action ?: "需要授权",
                                        description = permCmd,
                                        toolCall = permTool
                                    )
                                )
                            }
                        }
                        is TurnBlock.ErrorNotice -> {
                            val error = ChatErrorPresentation(
                                title = block.title,
                                userMessage = block.userMessage,
                                shortError = block.shortError,
                                fullError = block.fullError,
                                errorCode = block.errorCode,
                                errorId = block.errorId,
                                rawJson = block.rawJson
                            )
                            contentParts.add(error.marker(block.stepIndex))
                            structuredBlocks.add(
                                StructuredBlock.ErrorDetail(
                                    id = "${aId}_err_${block.stepIndex}",
                                    sequence = structuredBlocks.size,
                                    status = ExecutionState.FAILED,
                                    nativeEventId = block.stepIndex.toString(),
                                    title = block.title,
                                    userMessage = block.userMessage,
                                    shortError = block.shortError,
                                    fullError = block.fullError,
                                    errorCode = block.errorCode,
                                    errorId = block.errorId,
                                    rawJson = block.rawJson
                                )
                            )
                        }
                        is TurnBlock.Compaction -> {
                            structuredBlocks.add(
                                StructuredBlock.CompactionEvent(
                                    id = "${aId}_compact_${block.stepIndex}",
                                    sequence = structuredBlocks.size,
                                    timestampMs = block.timestampMs,
                                    status = ExecutionState.SUCCESS,
                                    nativeEventId = block.stepIndex.toString(),
                                    summary = block.summary
                                )
                            )
                        }
                        is TurnBlock.Plan -> {
                            structuredBlocks.add(
                                StructuredBlock.PlanProgress(
                                    id = "${aId}_plan_${block.stepIndex}",
                                    sequence = structuredBlocks.size,
                                    status = block.status,
                                    nativeEventId = block.stepIndex.toString(),
                                    title = block.title,
                                    steps = block.items.map { it.step }
                                )
                            )
                        }
                        is TurnBlock.SystemNotice -> {
                            if (block.content.isNotBlank()) {
                                val noticeToolId = "notice_${block.stepIndex}"
                                if (toolCalls.none { it.id == noticeToolId || it.stepIndex == block.stepIndex }) {
                                    val noticeTool = ToolCall(
                                        id = noticeToolId,
                                        name = "system_notice",
                                        toolType = ToolType.SYSTEM_NOTIFICATION,
                                        command = block.title.ifBlank { "系统通知" },
                                        status = "SUCCESS",
                                        output = block.content,
                                        exitCode = 0,
                                        stepIndex = block.stepIndex
                                    )
                                    toolCalls.add(noticeTool)
                                    contentParts.add("<!-- tool_call:$noticeToolId -->")
                                    structuredBlocks.add(
                                        StructuredBlock.SystemNotice(
                                            id = "${aId}_notice_${block.stepIndex}",
                                            sequence = structuredBlocks.size,
                                            status = ExecutionState.SUCCESS,
                                            nativeEventId = block.stepIndex.toString(),
                                            title = block.title.ifBlank { "系统通知" },
                                            content = block.content
                                        )
                                    )
                                }
                            }
                        }
                    }
                }

                val combinedContent = contentParts.joinToString("\n\n").trim()
                val combinedThought = thoughts.joinToString("\n\n").trim().takeIf { it.isNotBlank() }
                val message = ChatMessage(
                        id = aId,
                        conversationId = convId,
                        role = MessageRole.ASSISTANT,
                        content = combinedContent,
                        thoughtText = combinedThought,
                        thoughtDurationMs = maxDuration,
                        toolCalls = toolCalls,
                        isStreaming = turn.isStreaming,
                        tokenUsage = turn.tokenUsage?.let { u -> displayModel?.let { u.copy(model = it) } ?: u },
                        modelId = turn.modelId,
                        structuredBlocks = structuredBlocks,
                        turnUsage = turn.turnUsage?.let { u -> displayModel?.let { u.copy(modelId = it) } ?: u },
                        endStepIndex = endStepIndexForTurn(turn.turnId) ?: turn.blocks.maxOfOrNull { it.stepIndex },
                        nativeTurnId = turn.turnId.takeIf { it.isNotBlank() },
                        sequence = messages.size
                )
                if (cacheable) messageProjections[aId] = MessageProjection(turn, displayModel, message)
                messages.add(message)
            }
        }
    }
    messageProjections.keys.retainAll(retainedProjections)
    Log.d("CHAT_OPEN_DEBUG", "📋 [TrajectoryEngine.toChatMessages] convId=$convId produced ${messages.size} messages from ${currentTurns.size} turns")
    return messages
}
