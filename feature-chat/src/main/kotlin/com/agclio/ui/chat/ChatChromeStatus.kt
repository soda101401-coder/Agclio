package com.agclio.ui.chat

import com.agclio.domain.model.AgentRunSnapshot
import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.Conversation
import com.agclio.domain.model.ExecutionState
import com.agclio.domain.model.PlanStepItem
import com.agclio.domain.model.StructuredBlock

internal fun hasChatExecutionStatus(
    plan: StructuredBlock.PlanProgress?,
    subagents: List<StructuredBlock.SubagentActivity>,
): Boolean = plan != null || subagents.isNotEmpty()

internal fun chatChromeTaskMessages(
    conversationId: String?,
    messages: List<ChatMessage>,
): List<ChatMessage> {
    if (conversationId.isNullOrBlank()) return emptyList()
    // The stream usually publishes a snapshot owned by one chat. Reuse it without copying history.
    if (messages.all { it.conversationId == conversationId }) return messages
    return messages.filter { it.conversationId == conversationId }
}

private fun Conversation.toSubagentExecutionState(): ExecutionState {
    val raw = runStatus.orEmpty().uppercase()
    return when {
        awaitingApproval && (waitingInteractionType == "ask_question" || waitingInteractionType == "elicitation") -> ExecutionState.WAITING_INPUT
        awaitingApproval || raw.contains("WAITING") -> ExecutionState.WAITING_APPROVAL
        raw == "CASCADE_RUN_STATUS_BUSY" || raw == "CASCADE_RUN_STATUS_CANCELING" -> ExecutionState.RUNNING
        isRunning || notFullyIdle -> ExecutionState.RUNNING
        raw.contains("ERROR") || raw.contains("FAIL") -> ExecutionState.FAILED
        raw.contains("CANCEL") -> ExecutionState.CANCELED
        else -> ExecutionState.SUCCESS
    }
}

internal fun hubSubagentConversations(
    parentId: String?,
    conversations: List<Conversation>,
): List<Conversation> = if (parentId.isNullOrBlank()) emptyList()
    else conversations.filter { conv ->
        !conv.archived &&
            conv.parentConversationId == parentId &&
            (conv.subagentRole != null || conv.subagentTypeName != null)
    }

/**
 * Overlays live AGY Hub child-conversation states onto turn-projected subagent entries and keeps
 * still-running background child conversations visible across follow-up user turns.
 */
internal fun mergeHubSubagentConversations(
    projected: List<StructuredBlock.SubagentActivity>,
    children: List<Conversation>,
): List<StructuredBlock.SubagentActivity> {
    if (children.isEmpty()) return projected
    val childById = children.associateBy { it.id }
    val seenIds = HashSet<String>()
    val merged = projected.map { entry ->
        val childId = entry.childConversationId
        val child = childId?.let { childById[it] } ?: return@map entry
        seenIds += child.id
        entry.copy(
            status = child.toSubagentExecutionState(),
            timestampMs = if (entry.timestampMs > 0L) entry.timestampMs else child.createdAt,
            role = entry.role.ifBlank { child.subagentRole.orEmpty() },
            agentType = entry.agentType.ifBlank { child.subagentTypeName.orEmpty() },
        )
    }.toMutableList()

    children.forEach { child ->
        if (child.id in seenIds) return@forEach
        val state = child.toSubagentExecutionState()
        if (!state.isActive) return@forEach
        merged += StructuredBlock.SubagentActivity(
            id = "hub-child:${child.id}",
            sequence = merged.size,
            timestampMs = child.createdAt,
            status = state,
            nativeEventId = child.id,
            childConversationId = child.id,
            role = child.subagentRole.orEmpty().ifBlank { child.title },
            agentType = child.subagentTypeName.orEmpty(),
            taskPrompt = child.summary.orEmpty().ifBlank { child.title },
        )
    }
    return merged
}

private fun formatRunTaskModeLabel(mode: String?): String? = when (mode?.trim()?.uppercase()) {
    "PLANNING", "AGENT_MODE_PLANNING" -> "规划"
    "EXECUTION", "AGENT_MODE_EXECUTION" -> "执行"
    "VERIFICATION", "AGENT_MODE_VERIFICATION" -> "验证"
    else -> mode?.trim()?.takeIf { it.isNotBlank() }
}

/**
 * Overlays live run-level task boundary metadata (e.g. AGY task_boundary mode/title/status)
 * into the unified workspace execution plan slot rather than emitting persistent status rows in chat.
 */
internal fun mergeRunSnapshotPlan(
    plan: StructuredBlock.PlanProgress?,
    snapshot: AgentRunSnapshot?,
): StructuredBlock.PlanProgress? {
    if (snapshot == null || !snapshot.isActive) return plan
    val taskName = snapshot.taskName?.trim()?.takeIf { it.isNotBlank() }
    val taskStatus = snapshot.taskStatus?.trim()?.takeIf { it.isNotBlank() }
    if (taskName == null && taskStatus == null) return plan
    val modeLabel = formatRunTaskModeLabel(snapshot.taskMode)
    val liveTitle = when {
        modeLabel != null && taskName != null -> "$modeLabel · $taskName"
        taskName != null -> taskName
        modeLabel != null -> modeLabel
        else -> "当前任务"
    }
    if (plan != null) {
        val useLiveTitle = plan.title.isBlank() || plan.title == "任务计划" || plan.title.equals("Execution Plan", ignoreCase = true)
        return plan.copy(
            title = if (useLiveTitle) liveTitle else plan.title,
            markdownSummary = if (plan.markdownSummary.isBlank() && taskStatus != null) taskStatus else plan.markdownSummary,
        )
    }
    return StructuredBlock.PlanProgress(
        id = "run-task:${snapshot.conversationId}",
        timestampMs = snapshot.updatedAtMs,
        status = ExecutionState.RUNNING,
        title = liveTitle,
        steps = listOfNotNull(taskStatus?.let { PlanStepItem(text = it, status = "in_progress") }),
    )
}

/**
 * Merges canonical Rust `SessionSnapshot.subagents` entries into projected subagent rows,
 * preferring canonical status/summary while preserving turn-projected metadata when omitted.
 */
internal fun mergeCanonicalSubagents(
    projected: List<StructuredBlock.SubagentActivity>,
    canonical: List<StructuredBlock.SubagentActivity>,
): List<StructuredBlock.SubagentActivity> {
    if (canonical.isEmpty()) return projected
    val merged = projected.toMutableList()
    canonical.forEach { entry ->
        val keys = listOfNotNull(
            entry.childConversationId?.trim()?.takeIf { it.isNotEmpty() },
            entry.nativeEventId?.trim()?.takeIf { it.isNotEmpty() },
            entry.parentTaskId?.trim()?.takeIf { it.isNotEmpty() },
        )
        val existingIdx = merged.indexOfFirst { prev ->
            keys.any { k ->
                prev.childConversationId == k ||
                    prev.nativeEventId == k ||
                    prev.parentTaskId == k ||
                    prev.id == k
            }
        }
        if (existingIdx >= 0) {
            val prev = merged[existingIdx]
            val mergedStatus = if (entry.status == ExecutionState.UNKNOWN) prev.status else entry.status
            merged[existingIdx] = prev.copy(
                timestampMs = maxOf(prev.timestampMs, entry.timestampMs),
                status = mergedStatus,
                parentTaskId = entry.parentTaskId?.takeIf { it.isNotBlank() } ?: prev.parentTaskId,
                childConversationId = entry.childConversationId?.takeIf { it.isNotBlank() } ?: prev.childConversationId,
                role = entry.role.ifBlank { prev.role },
                agentType = entry.agentType.ifBlank { prev.agentType },
                taskPrompt = entry.taskPrompt.ifBlank { prev.taskPrompt },
                resultSummary = entry.resultSummary.ifBlank { prev.resultSummary },
            )
        } else {
            val visible = entry.status.isActive ||
                entry.status == ExecutionState.WAITING_APPROVAL ||
                entry.status == ExecutionState.WAITING_INPUT ||
                entry.status == ExecutionState.FAILED
            if (visible) merged += entry.copy(sequence = merged.size)
        }
    }
    return merged
}

/**
 * Overlays live subagent activity text from AgentRunSnapshot onto the unified subagent list
 * consumed by the shared execution status capsule/popover across all models.
 */
internal fun mergeRunSnapshotSubagents(
    subagents: List<StructuredBlock.SubagentActivity>,
    snapshot: AgentRunSnapshot?,
): List<StructuredBlock.SubagentActivity> {
    if (snapshot == null || !snapshot.isActive) return subagents
    val liveActivity = snapshot.liveSubagentActivity?.trim()?.takeIf { it.isNotBlank() } ?: return subagents
    val activeIdx = subagents.indexOfLast { it.status.isActive }
    if (activeIdx >= 0) {
        val current = subagents[activeIdx]
        if (current.taskPrompt == liveActivity) return subagents
        return subagents.toMutableList().apply {
            this[activeIdx] = current.copy(taskPrompt = liveActivity)
        }
    }
    val roleFallback = snapshot.taskName?.trim()?.takeIf { it.isNotBlank() } ?: "子任务"
    return subagents + StructuredBlock.SubagentActivity(
        id = "run-subagent:${snapshot.conversationId}",
        sequence = subagents.size,
        timestampMs = snapshot.updatedAtMs,
        status = ExecutionState.RUNNING,
        role = roleFallback,
        taskPrompt = liveActivity,
    )
}
