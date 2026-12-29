package com.agclio.data.session

import com.agclio.domain.model.ExecutionState
import com.agclio.domain.model.StructuredBlock
import kotlinx.serialization.Serializable

@Serializable
data class SessionSubagent(
    val subagentId: String,
    val childSessionId: String? = null,
    val role: String? = null,
    val agentType: String? = null,
    val status: String = "running",
    val taskPrompt: String? = null,
    val resultSummary: String? = null,
    val turnId: String? = null,
    val updatedAtMs: Long = 0L,
    val canCancel: Boolean = false,
)

private fun subagentStatusRank(status: String): Int = when (status.trim().lowercase()) {
    "completed", "done", "success", "succeeded", "failed", "error", "canceled", "cancelled" -> 3
    "waiting_approval", "waiting_input" -> 2
    "running", "pending", "in_progress", "active" -> 1
    else -> 0
}

private fun isTerminalSubagentStatus(status: String): Boolean = subagentStatusRank(status) == 3

private fun String?.nonBlankOrNull(): String? = this?.trim()?.takeIf { it.isNotEmpty() }

internal fun List<SessionSubagent>.upsertCanonicalSubagent(incoming: SessionSubagent): List<SessionSubagent> {
    val incomingId = incoming.subagentId.trim()
    if (incomingId.isEmpty()) return this
    val incomingChild = incoming.childSessionId.nonBlankOrNull()
    val next = toMutableList()
    val idx = next.indexOfFirst { item ->
        item.subagentId == incomingId ||
            (incomingChild != null && item.childSessionId.nonBlankOrNull() == incomingChild)
    }
    if (idx >= 0) {
        val prev = next[idx]
        val prevRank = subagentStatusRank(prev.status)
        val nextRank = subagentStatusRank(incoming.status)
        val keepPrevStatus = nextRank == 0 ||
            (prevRank == 3 && nextRank < 3 && incoming.updatedAtMs <= prev.updatedAtMs)
        val mergedStatus = if (keepPrevStatus) prev.status else incoming.status
        next[idx] = prev.copy(
            childSessionId = incoming.childSessionId.nonBlankOrNull() ?: prev.childSessionId,
            role = incoming.role.nonBlankOrNull() ?: prev.role,
            agentType = incoming.agentType.nonBlankOrNull() ?: prev.agentType,
            status = mergedStatus,
            taskPrompt = incoming.taskPrompt.nonBlankOrNull() ?: prev.taskPrompt,
            resultSummary = incoming.resultSummary.nonBlankOrNull() ?: prev.resultSummary,
            turnId = incoming.turnId.nonBlankOrNull() ?: prev.turnId,
            updatedAtMs = maxOf(prev.updatedAtMs, incoming.updatedAtMs),
            canCancel = if (isTerminalSubagentStatus(mergedStatus)) false else (incoming.canCancel || prev.canCancel),
        )
    } else {
        next.add(
            if (isTerminalSubagentStatus(incoming.status)) incoming.copy(canCancel = false)
            else incoming
        )
    }
    return next
}

fun SessionSubagent.toExecutionState(): ExecutionState = when (status.trim().lowercase()) {
    "running", "in_progress", "inprogress", "started", "active", "pending" -> ExecutionState.RUNNING
    "waiting_approval", "awaiting_approval" -> ExecutionState.WAITING_APPROVAL
    "waiting_input", "awaiting_input" -> ExecutionState.WAITING_INPUT
    "completed", "done", "success", "succeeded" -> ExecutionState.SUCCESS
    "failed", "error" -> ExecutionState.FAILED
    "canceled", "cancelled", "aborted", "stopped" -> ExecutionState.CANCELED
    else -> ExecutionState.UNKNOWN
}

fun SessionSubagent.toSubagentActivity(sequence: Int = 0): StructuredBlock.SubagentActivity =
    StructuredBlock.SubagentActivity(
        id = "rust-subagent:$subagentId",
        sequence = sequence,
        timestampMs = updatedAtMs,
        status = toExecutionState(),
        nativeEventId = subagentId,
        childConversationId = childSessionId.nonBlankOrNull() ?: subagentId,
        role = role.orEmpty().ifBlank { agentType.orEmpty() },
        agentType = agentType.orEmpty(),
        taskPrompt = taskPrompt.orEmpty(),
        resultSummary = resultSummary.orEmpty(),
        canCancel = canCancel,
    )
