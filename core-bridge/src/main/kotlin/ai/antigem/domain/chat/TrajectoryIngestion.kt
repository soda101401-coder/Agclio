package ai.antigem.domain.chat

import android.util.Log
import ai.antigem.domain.chat.TrajectoryEngine.Companion.CLIENT_MSG_TAG_PREFIX
import ai.antigem.domain.chat.TrajectoryEngine.QueuedEntry
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.ArtifactSnapshot
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ChatTurn
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.SessionUsageSummary
import ai.antigem.domain.model.TurnBlock
import exa.language_server_pb.AgentMessage
import exa.language_server_pb.AgentStateUpdate
import exa.language_server_pb.BackgroundTask
import exa.language_server_pb.BackgroundTasksUpdate
import exa.language_server_pb.CascadeRunStatus
import exa.language_server_pb.CortexErrorDetails
import exa.language_server_pb.CortexStepErrorMessage
import exa.language_server_pb.CortexStepStatus
import exa.language_server_pb.CortexStepType
import exa.language_server_pb.CreditUsageSummary
import exa.language_server_pb.ExecutorTerminationReason
import exa.language_server_pb.PendingAgentMessagesUpdate
import exa.language_server_pb.Step
import exa.language_server_pb.TrajectoryFileDiffsUpdate
import exa.language_server_pb.TrajectoryUpdate
import java.util.Collections
import java.util.WeakHashMap

private val missingPrefixByEngine = Collections.synchronizedMap(WeakHashMap<TrajectoryEngine, Int>())
private val turnEndStepsByEngine = Collections.synchronizedMap(WeakHashMap<TrajectoryEngine, MutableMap<String, Int>>())

private fun TrajectoryEngine.turnEndSteps(): MutableMap<String, Int> = synchronized(turnEndStepsByEngine) {
    turnEndStepsByEngine.getOrPut(this) { mutableMapOf() }
}

/** Non-zero when Chunk 0 started at step index > 0 and earlier trajectory steps should be backfilled. */
fun TrajectoryEngine.missingHistoryPrefixCount(): Int = missingPrefixByEngine[this] ?: 0

/** Inclusive last trajectory step index covered by [turnId] (for per-turn fork and diff). */
fun TrajectoryEngine.endStepIndexForTurn(turnId: String): Int? =
    synchronized(turnEndStepsByEngine) { turnEndStepsByEngine[this]?.get(turnId) }

/** Exact end step index for a projected [ChatMessage], falling back to its tool calls or start step. */
fun TrajectoryEngine.endStepIndexForMessage(message: ChatMessage): Int? {
    val key = message.nativeTurnId?.takeIf { it.isNotBlank() } ?: message.id
    return endStepIndexForTurn(key)
        ?: message.toolCalls.mapNotNull { it.endStepIndex ?: it.stepIndex }.maxOrNull()
        ?: message.stepIndex
}

/** Merges full backfilled trajectory steps [0..N) with any newer live steps already in activeStepsMap. */
fun TrajectoryEngine.ingestBackfilledHistory(fullSteps: List<Step>): List<ChatTurn> {
    if (fullSteps.isEmpty()) return getTurns()
    missingPrefixByEngine.remove(this)
    val merged = LinkedHashMap<Int, Step>(fullSteps.size + activeStepsMap.size)
    fullSteps.forEachIndexed { idx, step -> merged[idx] = step }
    for ((idx, step) in activeStepsMap) {
        if (idx >= fullSteps.size || !merged.containsKey(idx)) merged[idx] = step
    }
    val sorted = merged.toSortedMap()
    ingestInitialFullSync(sorted.keys.toList(), sorted.values.toList(), isRunning || isCanceling)
    val turns = getTurns()
    _turns.value = turns
    return turns
}

private fun isStepWaitingInteraction(step: Step): Boolean {
    val isAskChoice = step.type == CortexStepType.CORTEX_STEP_TYPE_ASK_QUESTION ||
        step.metadata?.tool_call?.name == "ask_question" ||
        step.generic?.args?.any { it.key == "ask_question" } == true ||
        step.ask_question != null ||
        step.requested_interaction?.ask_question != null
    val isTerminal = step.status == CortexStepStatus.CORTEX_STEP_STATUS_DONE ||
        step.status == CortexStepStatus.CORTEX_STEP_STATUS_CANCELED ||
        step.status == CortexStepStatus.CORTEX_STEP_STATUS_ERROR
    return step.status == CortexStepStatus.CORTEX_STEP_STATUS_WAITING ||
        step.requested_interaction != null ||
        (isAskChoice && !isTerminal)
}

internal fun TrajectoryEngine.activeBackgroundTasks(): List<BackgroundTask> = backgroundTasks.filter { task ->
    val isDaemon = task.task_snapshot?.is_daemon == true
    val stepStatus = task.step?.status
    val isStepFinished = stepStatus == CortexStepStatus.CORTEX_STEP_STATUS_DONE ||
        stepStatus == CortexStepStatus.CORTEX_STEP_STATUS_ERROR ||
        stepStatus == CortexStepStatus.CORTEX_STEP_STATUS_CANCELED
    !isDaemon && !isStepFinished
}

/** Includes unfinished daemon/watcher background tasks so silent background builds remain visible in UI. */
internal fun TrajectoryEngine.allActiveBackgroundTasks(): List<BackgroundTask> = backgroundTasks.filter { task ->
    val stepStatus = task.step?.status
    val isStepFinished = stepStatus == CortexStepStatus.CORTEX_STEP_STATUS_DONE ||
        stepStatus == CortexStepStatus.CORTEX_STEP_STATUS_ERROR ||
        stepStatus == CortexStepStatus.CORTEX_STEP_STATUS_CANCELED
    !isStepFinished
}

internal fun TrajectoryEngine.projectQueuedMessages(): List<QueuedEntry> = pendingAgentMessages.mapNotNull { m ->
    if (m.id.isBlank() || m.hide_from_user) return@mapNotNull null
    val step = runCatching { Step.ADAPTER.decode(m.step_payload) }.getOrNull()
    val input = step?.user_input ?: return@mapNotNull null
    val text = input.items.mapNotNull { it.text.takeIf { t -> t.isNotBlank() } }.joinToString("\n").ifBlank { input.query }
    // a queued voice-call request: what was said, not the call's prompt
    val shown = VoiceTurn.displayText(text, input.tags)
    QueuedEntry(m.id, shown, if (shown != text) input.media.filterNot { it.mime_type.startsWith("audio/") } else input.media, m.delivery_strategy, input.tags)
}

internal fun TrajectoryEngine.applyPendingMessagesUpdate(u: PendingAgentMessagesUpdate) {
    val len = u.total_length
    val next = arrayOfNulls<AgentMessage>(len)
    pendingAgentMessages.forEachIndexed { i, m -> if (i < len) next[i] = m }
    u.indices.forEachIndexed { k, idx -> if (idx in 0 until len && k < u.pending_agent_messages.size) next[idx] = u.pending_agent_messages[k] }
    val merged = next.map { it ?: AgentMessage() }
    if (merged != pendingAgentMessages) {
        pendingAgentMessages = merged
        queuedEntries = projectQueuedMessages()
    }
}

internal fun TrajectoryEngine.applyBackgroundTasksUpdate(u: BackgroundTasksUpdate) {
    val len = u.total_length
    if (len <= 0) {
        backgroundTasks = emptyList()
        return
    }
    val next = arrayOfNulls<BackgroundTask>(len)
    backgroundTasks.forEachIndexed { i, task -> if (i < len) next[i] = task }
    u.indices.forEachIndexed { k, idx ->
        if (idx in 0 until len && k < u.background_tasks.size) {
            next[idx] = u.background_tasks[k]
        }
    }
    if (u.indices.isEmpty() && u.background_tasks.isNotEmpty()) {
        u.background_tasks.forEachIndexed { i, task -> if (i < len) next[i] = task }
    }
    backgroundTasks = next.mapNotNull { it }
}

internal fun TrajectoryEngine.applyFileDiffsUpdate(u: TrajectoryFileDiffsUpdate) {
    liveDiffFileCount = when {
        u.total_length > 0 -> u.total_length
        u.trajectory_file_diffs.isNotEmpty() -> u.trajectory_file_diffs.count { !it.is_noop }
        else -> 0
    }
}

internal fun TrajectoryEngine.applyCreditUsageSummary(summary: CreditUsageSummary) {
    val totalCredits = summary.consumed_credits
        .asSequence()
        .flatMap { it.credits.asSequence() }
        .filter { it.credit_amount > 0L }
        .sumOf { it.credit_amount }
    consumedCreditsSummary = if (totalCredits > 0L) "$totalCredits 积分" else null
}

internal fun TrajectoryEngine.applySubtrajectoryUpdates(updates: Map<String, TrajectoryUpdate>) {
    for ((subId, trajUpdate) in updates) {
        if (subId.isBlank()) continue
        val status = trajUpdate.status
        if (trajUpdate.killed || trajUpdate.fully_idle || status == CascadeRunStatus.CASCADE_RUN_STATUS_IDLE) {
            subtrajectoryStatuses[subId] = CascadeRunStatus.CASCADE_RUN_STATUS_IDLE
        } else if (status != CascadeRunStatus.CASCADE_RUN_STATUS_UNSPECIFIED) {
            subtrajectoryStatuses[subId] = status
        }
        val stepsUpdate = trajUpdate.steps_update ?: continue
        val steps = stepsUpdate.steps
        val map = subtrajectorySteps.getOrPut(subId) { LinkedHashMap() }
        if (stepsUpdate.total_length in 1..map.size) {
            map.keys.retainAll { it < stepsUpdate.total_length }
        }
        val indices = stepsUpdate.indices.takeIf { it.isNotEmpty() } ?: steps.indices.toList()
        for (i in steps.indices) {
            val stepIdx = indices.getOrNull(i) ?: i
            map[stepIdx] = steps[i]
        }
    }
}

internal fun TrajectoryEngine.recordTaskBoundary(step: Step) {
    val tb = step.task_boundary ?: return
    val mode = tb.mode.name
        .takeUnless { it == "AGENT_MODE_UNSPECIFIED" }
        ?.removePrefix("AGENT_MODE_")
        ?: latestTaskBoundary.first
    val name = tb.task_name.takeIf { it.isNotBlank() } ?: latestTaskBoundary.second
    val status = tb.task_status.takeIf { it.isNotBlank() } ?: latestTaskBoundary.third
    latestTaskBoundary = Triple(mode, name, status)
}

/**
 * Resets state when switching conversations.
 */
internal fun TrajectoryEngine.resetImpl(newConversationId: String, force: Boolean) {
    messageProjections.clear()
    lastUsageInputs = null
    if (!force && pendingUserTurn != null && (conversationId.isBlank() || conversationId == newConversationId)) {
        if (newConversationId.isNotBlank()) {
            conversationId = newConversationId
        }
        trajectoryId = ""
        isCanceling = false
        stepHooks.clear()
        subtrajectorySteps.clear()
        subtrajectoryStatuses.clear()
        latestTaskBoundary = Triple(null, null, null)
        userRespondedStepIndices.clear()
        activeStepsMap.clear()
        return
    }
    conversationId = newConversationId
    trajectoryId = ""
    isRunning = false
    isCanceling = false
    isWaitingInteraction = false
    fullyIdle = true
    totalStepsLength = 0
    pendingAgentMessages = emptyList()
    queuedEntries = emptyList()
    seenClientTags.clear()
    activeTurnStartStep = 0
    userRespondedStepIndices.clear()
    missingPrefixByEngine.remove(this)
    synchronized(turnEndStepsByEngine) { turnEndStepsByEngine.remove(this) }
    completedTurns.clear()
    activeStepsMap.clear()
    pendingUserTurn = null
    lastEstimatedAfterCompaction = false
    contextTokenStepIndex = -1
    seenCompactedStepIndices.clear()
    compactionRecords.clear()
    activeTurnStartedAtMs = null
    hadActiveRunInSession = false
    latestSessionCostUsd = null
    turnCostByKey.clear()
    backgroundTasks = emptyList()
    stepHooks.clear()
    openElsewhere = false
    liveDiffFileCount = null
    consumedCreditsSummary = null
    subtrajectorySteps.clear()
    subtrajectoryStatuses.clear()
    latestTaskBoundary = Triple(null, null, null)
    _turns.value = emptyList()
    _artifacts.value = emptyList()
    _runState.value = AgentRunSnapshot.IDLE.copy(conversationId = newConversationId)
    _contextState.value = ContextWindowState.EMPTY
    _sessionUsage.value = SessionUsageSummary.EMPTY.copy(conversationId = newConversationId)
}

private val LEADING_SLASH_COMMAND_REGEX = Regex("""^/([A-Za-z][A-Za-z0-9_-]*)(?:\s|$)""")
private const val PENDING_TURN_IDLE_CLEAR_MS = 3_000L

/** Extracts a leading slash command name (e.g. "/compact" -> "compact"), ignoring file paths like "/opt/foo". */
internal fun parseLeadingSlashCommand(text: String?): String? {
    val firstLine = text?.trimStart()?.lineSequence()?.firstOrNull()?.trim() ?: return null
    val match = LEADING_SLASH_COMMAND_REGEX.find(firstLine) ?: return null
    return match.groupValues[1].lowercase()
}

/**
 * Optimistically registers user prompt so UI feed never flickers or drops the user message
 * during the few milliseconds between sending and wire frame receipt.
 */
internal fun TrajectoryEngine.submitUserPromptImpl(text: String, attachments: List<ChatAttachment>, convId: String, renderClientId: String?) {
    if (convId.isNotBlank()) {
        conversationId = convId
    }
    finalizeActiveTurn()
    val now = System.currentTimeMillis()
    activeTurnStartedAtMs = now
    hadActiveRunInSession = true
    pendingUserTurn = ChatTurn.User(
        stepIndex = activeTurnStartStep,
        text = text,
        attachments = attachments,
        createdAt = now,
        renderClientId = renderClientId
    )
    val slashCmd = parseLeadingSlashCommand(text)
    val initialPhase = if (slashCmd == "compact") AgentRunPhase.COMPACTING else AgentRunPhase.WAITING_MODEL
    val initialLabel = when {
        slashCmd == "compact" -> ""
        slashCmd != null -> "正在执行 /$slashCmd"
        else -> ""
    }
    _runState.value = AgentRunSnapshot(
        conversationId = conversationId,
        agent = AgentKind.AGY,
        phase = initialPhase,
        label = initialLabel,
        startedAtMs = now,
        updatedAtMs = now
    )
    _turns.value = getTurns()
}

internal fun TrajectoryEngine.cancelRunningImpl() {
    isRunning = false
    isCanceling = false
    isWaitingInteraction = false
    pendingUserTurn?.let { pending ->
        val alreadyPresent = completedTurns.any { it is ChatTurn.User && it.stepIndex == pending.stepIndex }
        if (!alreadyPresent) {
            completedTurns.add(pending)
        }
    }
    pendingUserTurn = null
    finalizeActiveTurn()
    activeStepsMap.clear()
    val now = System.currentTimeMillis()
    if (_contextState.value.isCompacting) {
        _contextState.value = _contextState.value.copy(
            isCompacting = false,
            updatedAtMs = now
        )
    }
    if (_runState.value.isActive) {
        _runState.value = _runState.value.copy(
            phase = AgentRunPhase.CANCELED,
            label = "",
            targetObject = null,
            isCanceling = false,
            updatedAtMs = now
        )
    }
    _turns.value = getTurns()
}

/**
 * Ingests typed protobuf updates directly from Square Wire StreamAgentStateUpdates.
 */
internal fun TrajectoryEngine.ingestAgentStateUpdateImpl(update: AgentStateUpdate): List<ChatTurn> {
    val convId = update.conversation_id.takeIf { it.isNotBlank() }
    val trajId = update.trajectory_id.takeIf { it.isNotBlank() }
    val status = update.status

    if (!convId.isNullOrBlank()) conversationId = convId
    if (!trajId.isNullOrBlank()) trajectoryId = trajId

    val executorMeta = update.main_trajectory_update?.executor_metadatas_update?.executor_metadatas?.lastOrNull()
    val liveTerminationReason = executorMeta?.termination_reason
    val executionError = executorMeta?.execution_error

    update.pending_agent_messages_update?.let { applyPendingMessagesUpdate(it) }
    update.cost_summary?.let { applyCostSummary(it) }
    update.background_tasks_update?.let { applyBackgroundTasksUpdate(it) }
    update.trajectory_file_diffs_update?.let { applyFileDiffsUpdate(it) }
    update.credit_usage_summary?.let { applyCreditUsageSummary(it) }
    if (update.subtrajectory_updates.isNotEmpty()) {
        applySubtrajectoryUpdates(update.subtrajectory_updates)
    }
    stepHooks.clear()
    stepHooks.putAll(update.step_hooks)
    openElsewhere = update.open_elsewhere

    // RUNNING and BUSY both represent active execution; CANCELING stays active until the daemon
    // reaches IDLE. Never treat the conversation as idle while RUNNING/BUSY/CANCELING or while
    // active background tasks remain.
    val daemonCanceling = status == CascadeRunStatus.CASCADE_RUN_STATUS_CANCELING
    val daemonRunning = status == CascadeRunStatus.CASCADE_RUN_STATUS_RUNNING ||
        status == CascadeRunStatus.CASCADE_RUN_STATUS_BUSY
    val activeBgTasks = activeBackgroundTasks()
    val daemonIdle = status == CascadeRunStatus.CASCADE_RUN_STATUS_IDLE &&
        (update.fully_idle || activeBgTasks.isEmpty())
    fullyIdle = update.fully_idle

    val stepsUpdate = update.main_trajectory_update?.steps_update

    val effectiveSteps = stepsUpdate?.steps ?: emptyList()
    val effectiveIndices = stepsUpdate?.indices?.takeIf { it.isNotEmpty() } ?: effectiveSteps.indices.toList()
    val totalLength = stepsUpdate?.total_length ?: effectiveSteps.size
    if (stepsUpdate != null) totalStepsLength = totalLength
    for (s in effectiveSteps) {
        s.user_input?.tags?.forEach { if (it.startsWith(CLIENT_MSG_TAG_PREFIX)) seenClientTags.add(it) }
    }

    Log.d("CHAT_OPEN_DEBUG", "⚙️ [TrajectoryEngine.ingestAgentStateUpdate] convId=$conversationId, trajId=$trajectoryId, status=$status, termination=$liveTerminationReason, stepsCount=${effectiveSteps.size}")

    if (effectiveSteps.isNotEmpty()) {
        val firstIndex = effectiveIndices.firstOrNull() ?: 0
        val isColdStart = completedTurns.isEmpty() && activeStepsMap.isEmpty()
        val isInitialFullSync = (firstIndex == 0) || isColdStart
        if (firstIndex == 0) {
            missingPrefixByEngine.remove(this)
        } else if (isColdStart && firstIndex > 0) {
            missingPrefixByEngine[this] = firstIndex
        }
        if (isInitialFullSync) {
            ingestInitialFullSync(effectiveIndices, effectiveSteps, daemonRunning || daemonCanceling)
        } else {
            ingestIncrementalDeltas(effectiveIndices, effectiveSteps, totalLength)
        }
    }

    val frameLastStepError = update.main_trajectory_update?.last_step_error.realError()

    val terminationErrorMsg = if (daemonRunning || daemonCanceling) null else when (liveTerminationReason) {
        ExecutorTerminationReason.EXECUTOR_TERMINATION_REASON_ERROR -> {
            executionError?.takeIf { it.isNotBlank() } ?: "执行过程中出错了"
        }
        ExecutorTerminationReason.EXECUTOR_TERMINATION_REASON_USER_CANCELED -> {
            null
        }
        ExecutorTerminationReason.EXECUTOR_TERMINATION_REASON_MAX_INVOCATIONS -> {
            "已达到步数上限（生成器调用次数用尽）"
        }
        ExecutorTerminationReason.EXECUTOR_TERMINATION_REASON_MAX_FORCED_INVOCATIONS -> {
            "已达到强制调用次数上限"
        }
        ExecutorTerminationReason.EXECUTOR_TERMINATION_REASON_MAX_TOKEN_BUDGET_EXCEEDED -> {
            "已超出 token 预算"
        }
        else -> null
    }

    val effectiveError = frameLastStepError ?: terminationErrorMsg?.let { msg ->
        CortexErrorDetails(
            user_error_message = msg,
            short_error = msg,
            full_error = msg
        )
    }

    val targetIdx = executorMeta?.last_step_idx?.takeIf { it >= 0 }
        ?: activeStepsMap.keys.maxOrNull()
        ?: activeTurnStartStep

    val isTargetInActiveTurn = targetIdx >= activeTurnStartStep || activeStepsMap.containsKey(targetIdx)

    if (effectiveError != null && isTargetInActiveTurn) {
        val existingStep = activeStepsMap[targetIdx]
        if (existingStep != null && (existingStep.error_message?.error.realError() != null || existingStep.error.realError() != null)) {
            val curErr = existingStep.error_message?.error ?: existingStep.error
            val baseErr = curErr ?: effectiveError
            val enrichedErr = baseErr.copy(
                full_error = if (curErr?.full_error.isNullOrBlank()) effectiveError.full_error else curErr?.full_error ?: "",
                short_error = if (curErr?.short_error.isNullOrBlank()) effectiveError.short_error else curErr?.short_error ?: "",
                user_error_message = if (curErr?.user_error_message.isNullOrBlank()) effectiveError.user_error_message else curErr?.user_error_message ?: "",
                error_code = curErr?.error_code ?: effectiveError.error_code,
                error_id = if (curErr?.error_id.isNullOrBlank()) effectiveError.error_id else curErr?.error_id ?: ""
            )
            activeStepsMap[targetIdx] = existingStep.copy(
                error_message = CortexStepErrorMessage(error = enrichedErr, should_show_user = true),
                error = enrichedErr
            )
        } else if (activeStepsMap.none { (_, s) -> s.error_message?.error.realError() != null || s.error.realError() != null || s.type == CortexStepType.CORTEX_STEP_TYPE_ERROR_MESSAGE }) {
            val newErrorStep = Step(
                type = CortexStepType.CORTEX_STEP_TYPE_ERROR_MESSAGE,
                status = CortexStepStatus.CORTEX_STEP_STATUS_DONE,
                error_message = CortexStepErrorMessage(error = effectiveError, should_show_user = true),
                error = effectiveError
            )
            activeStepsMap[targetIdx] = newErrorStep
        }
    }

    isRunning = daemonRunning
    isCanceling = daemonCanceling

    if (daemonIdle) {
        val pending = pendingUserTurn
        val createdAt = pending?.createdAt
        if (effectiveSteps.isNotEmpty() ||
            (pending != null && (
                parseLeadingSlashCommand(pending.text) != null ||
                    createdAt == null ||
                    System.currentTimeMillis() - createdAt >= PENDING_TURN_IDLE_CLEAR_MS
            ))
        ) {
            pendingUserTurn = null
        }
    }

    val hasPendingInteraction = activeStepsMap.any { (stepIdx, step) ->
        isStepWaitingInteraction(step) && !userRespondedStepIndices.contains(stepIdx)
    }
    isWaitingInteraction = hasPendingInteraction

    val artifactUpdate = update.artifact_snapshots_update
    if (artifactUpdate != null && artifactUpdate.artifact_snapshots.isNotEmpty()) {
        val mapped = artifactUpdate.artifact_snapshots.map { snap ->
            ArtifactSnapshot(
                name = snap.artifact_name,
                absoluteUri = snap.artifact_absolute_uri,
                lastEdited = snap.last_edited?.let { "${it.seconds}" } ?: "",
                summary = snap.artifact_metadata?.summary ?: "",
                requestFeedback = snap.artifact_metadata?.request_feedback == true,
                userFacing = snap.artifact_metadata?.user_facing == true
            )
        }
        if (mapped.isNotEmpty()) {
            val current = _artifacts.value.toMutableList()
            mapped.forEach { incoming ->
                val idx = current.indexOfFirst {
                    (it.absoluteUri.isNotBlank() && it.absoluteUri == incoming.absoluteUri) ||
                    (it.name.isNotBlank() && it.name == incoming.name)
                }
                if (idx >= 0) {
                    current[idx] = incoming
                } else {
                    current.add(incoming)
                }
            }
            _artifacts.value = current
        }
    }

    val result = getTurns()
    _turns.value = result
    val activeSlashCommand = activeSlashCommand()
    val isCompacting = currentRunCompacting(activeSlashCommand)
    updateContextWindowState(update, isCompacting)
    updateSessionUsageSummary(result)
    // Rehydration can carry earlier executions in the same trajectory. Match the native result
    // to the currently observed turn's step boundary before calling it terminal.
    val currentTermination = executorMeta?.takeIf {
        !daemonRunning && !daemonCanceling && daemonIdle && it.last_step_idx >= activeTurnStartStep
    }?.termination_reason
    updateRunState(update, currentTermination, activeSlashCommand, isCompacting)
    return result
}

/**
 * Directly parses an array of Steps (e.g. for offline export or trajectory inspections)
 * and returns the resulting list of ChatMessages.
 */
internal fun TrajectoryEngine.ingestStepsDirectImpl(steps: List<Step>, convId: String): List<ChatMessage> {
    reset(convId, force = true)
    ingestInitialFullSync(
        indices = steps.indices.toList(),
        steps = steps,
        cascadeRunning = false
    )
    finalizeActiveTurn()
    val turnsSnapshot = getTurns()
    updateSessionUsageSummary(turnsSnapshot)
    return toChatMessages(convId, turnsSnapshot)
}

/**
 * Parses Chunk 0 (the complete historical trajectory) into completed turns.
 */
internal fun TrajectoryEngine.ingestInitialFullSync(indices: List<Int>, steps: List<Step>, cascadeRunning: Boolean) {
    val savedPending = pendingUserTurn
    messageProjections.clear()
    completedTurns.clear()
    activeStepsMap.clear()
    activeTurnStartStep = 0
    pendingUserTurn = null
    latestTaskBoundary = Triple(null, null, null)

    val endSteps = turnEndSteps()
    synchronized(turnEndStepsByEngine) { endSteps.clear() }
    var currentTurnBlocks = mutableListOf<TurnBlock>()
    var currentTurnSteps = mutableListOf<Step>()
    var currentTurnMaxStepIdx = -1
    var lastUserStepArrayIndex = -1
    var hasUserInputStep = false

    for (i in steps.indices) {
        val stepIndex = indices.getOrNull(i) ?: i
        val step = steps[i]
        recordTaskBoundary(step)

        if (step.type == CortexStepType.CORTEX_STEP_TYPE_USER_INPUT || step.user_input != null) {
            hasUserInputStep = true
            if (currentTurnBlocks.isNotEmpty()) {
                val prevUserStepIdx = if (lastUserStepArrayIndex >= 0) (indices.getOrNull(lastUserStepArrayIndex) ?: lastUserStepArrayIndex) else -1
                val turnId = "${conversationId}_${prevUserStepIdx + 1}"
                if (currentTurnMaxStepIdx >= 0) synchronized(turnEndStepsByEngine) { endSteps[turnId] = currentTurnMaxStepIdx }
                val turnUsage = computeTurnUsageStats(turnId, currentTurnSteps, isLive = false)
                completedTurns.add(
                    ChatTurn.Assistant(
                        turnId = turnId,
                        blocks = currentTurnBlocks.toList(),
                        tokenUsage = turnUsage?.toLegacyTokenUsage(),
                        turnUsage = turnUsage,
                        modelId = turnModel(currentTurnSteps)
                    )
                )
                currentTurnBlocks = mutableListOf()
                currentTurnSteps = mutableListOf()
                currentTurnMaxStepIdx = -1
            }

            completedTurns.add(userTurnOf(step, stepIndex))
            lastUserStepArrayIndex = i
            activeTurnStartStep = stepIndex + 1
        } else {
            currentTurnSteps.add(step)
            currentTurnMaxStepIdx = maxOf(currentTurnMaxStepIdx, stepIndex)
            extractStepBlocks(step, stepIndex, isStreaming = false, blocks = currentTurnBlocks)
        }
    }

    if (!hasUserInputStep && savedPending != null) {
        pendingUserTurn = savedPending
    }

    val startIdx = if (lastUserStepArrayIndex >= 0) lastUserStepArrayIndex + 1 else 0
    val hasWaitingStep = (startIdx until steps.size).any { i ->
        val stepIdx = indices.getOrNull(i) ?: i
        isStepWaitingInteraction(steps[i]) && !userRespondedStepIndices.contains(stepIdx)
    }
    val hasActiveWork = cascadeRunning || hasWaitingStep || currentTurnBlocks.any {
        it is TurnBlock.Permission || (it is TurnBlock.Tool && it.toolCall.status == "PENDING_APPROVAL")
    }
    if (hasActiveWork && (currentTurnBlocks.isNotEmpty() || hasWaitingStep)) {
        for (i in startIdx until steps.size) {
            val stepIndex = indices.getOrNull(i) ?: i
            activeStepsMap[stepIndex] = steps[i]
        }
        val activeTurnId = "${conversationId}_$activeTurnStartStep"
        activeStepsMap.keys.maxOrNull()?.let { maxIdx ->
            synchronized(turnEndStepsByEngine) { endSteps[activeTurnId] = maxIdx }
        }
    } else if (currentTurnBlocks.isNotEmpty()) {
        val lastUserStepIdx = if (lastUserStepArrayIndex >= 0) (indices.getOrNull(lastUserStepArrayIndex) ?: lastUserStepArrayIndex) else -1
        val turnId = "${conversationId}_${lastUserStepIdx + 1}"
        if (currentTurnMaxStepIdx >= 0) synchronized(turnEndStepsByEngine) { endSteps[turnId] = currentTurnMaxStepIdx }
        val turnUsage = computeTurnUsageStats(turnId, currentTurnSteps, isLive = false)
        completedTurns.add(
            ChatTurn.Assistant(
                turnId = turnId,
                blocks = currentTurnBlocks.toList(),
                isStreaming = false,
                tokenUsage = turnUsage?.toLegacyTokenUsage(),
                turnUsage = turnUsage,
                modelId = turnModel(currentTurnSteps)
            )
        )
    }
}

/**
 * Ingests live incremental deltas (Chunks 1..N).
 * Only touches activeStepsMap. Completed past turns are NEVER re-parsed.
 */
internal fun TrajectoryEngine.ingestIncrementalDeltas(indices: List<Int>, steps: List<Step>, totalLength: Int) {
    if (totalLength in 1..activeStepsMap.size) {
        activeStepsMap.keys.retainAll { it < totalLength }
    }

    for (i in steps.indices) {
        val stepIndex = indices.getOrNull(i) ?: (activeTurnStartStep + i)
        val step = steps[i]
        recordTaskBoundary(step)

        if (step.type == CortexStepType.CORTEX_STEP_TYPE_USER_INPUT || step.user_input != null) {
            finalizeActiveTurn()
            pendingUserTurn = null

            val userTurn = userTurnOf(step, stepIndex)
            val existingIdx = completedTurns.indexOfFirst { it is ChatTurn.User && it.stepIndex == stepIndex }
            if (existingIdx >= 0) {
                completedTurns[existingIdx] = userTurn
            } else {
                completedTurns.add(userTurn)
            }

            activeTurnStartStep = stepIndex + 1
            activeStepsMap.clear()
        } else {
            activeStepsMap[stepIndex] = step
            val activeTurnId = "${conversationId}_$activeTurnStartStep"
            synchronized(turnEndStepsByEngine) {
                val map = turnEndSteps()
                map[activeTurnId] = maxOf(map[activeTurnId] ?: stepIndex, stepIndex)
            }
        }
    }
}

/**
 * Moves the active turn into the completed turns cache when the turn finishes.
 */
internal fun TrajectoryEngine.finalizeActiveTurn() {
    if (activeStepsMap.isEmpty()) return

    val blocks = mutableListOf<TurnBlock>()
    for ((stepIndex, step) in activeStepsMap.toSortedMap()) {
        extractStepBlocks(step, stepIndex, isStreaming = false, blocks = blocks)
    }

    if (blocks.isNotEmpty()) {
        val turnId = "${conversationId}_$activeTurnStartStep"
        activeStepsMap.keys.maxOrNull()?.let { maxIdx ->
            synchronized(turnEndStepsByEngine) {
                val map = turnEndSteps()
                map[turnId] = maxOf(map[turnId] ?: maxIdx, maxIdx)
            }
        }
        val turnUsage = computeTurnUsageStats(turnId, activeStepsMap.values, isLive = false)
        val tokenUsage = turnUsage?.toLegacyTokenUsage()
        val existingIndex = completedTurns.indexOfLast { it is ChatTurn.Assistant && it.turnId == turnId }
        if (existingIndex >= 0) {
            val existingTurn = completedTurns[existingIndex] as ChatTurn.Assistant
            val mergedBlocks = (existingTurn.blocks.filterNot { eb -> blocks.any { it.stepIndex == eb.stepIndex } } + blocks)
                .sortedBy { it.stepIndex }
            completedTurns[existingIndex] = existingTurn.copy(
                blocks = mergedBlocks,
                isStreaming = false,
                tokenUsage = tokenUsage ?: existingTurn.tokenUsage,
                turnUsage = turnUsage ?: existingTurn.turnUsage,
                modelId = turnModel(activeStepsMap.values) ?: existingTurn.modelId
            )
        } else {
            completedTurns.add(
                ChatTurn.Assistant(
                    turnId = turnId,
                    blocks = blocks.toList(),
                    isStreaming = false,
                    tokenUsage = tokenUsage,
                    turnUsage = turnUsage,
                    modelId = turnModel(activeStepsMap.values)
                )
            )
        }
    }

    activeStepsMap.clear()
    isWaitingInteraction = false
}
