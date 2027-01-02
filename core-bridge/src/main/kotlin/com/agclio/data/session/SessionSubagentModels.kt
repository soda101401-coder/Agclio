package com.agclio.data.session

import com.agclio.domain.model.ExecutionState
import com.agclio.domain.model.StructuredBlock
import kotlinx.serialization.Serializable

@Serializable
data class SessionSubagent(
    val subagentId: String,
    val childSessionId: String? = null,
    val parentToolCallId: String? = null,
    val role: String? = null,
    val agentType: String? = null,
    val status: String = "running",
    val taskPrompt: String? = null,
    val resultSummary: String? = null,
    val turnId: String? = null,
    val updatedAtMs: Long = 0L,
    val canCancel: Boolean = false,
    val acpActivity: AcpSubagentActivity? = null,
    val durationMs: Long? = null,
    val childActivity: SubagentChildActivity? = null,
)

@Serializable
data class SubagentChildActivity(
    val toolCount: Long = 0,
    val lastToolName: String? = null,
    val lastTextSnippet: String? = null,
    val latestTimestampMs: Long = 0,
)

@Serializable
data class AcpSubagentActivity(
    val executionId: String? = null,
    val state: String? = null,
    val canCancel: Boolean? = null,
)

private fun subagentStatusRank(status: String): Int = when (status.trim().lowercase()) {
    "completed", "done", "success", "succeeded", "failed", "error", "canceled", "cancelled" -> 3
    "waiting_approval", "waiting_input" -> 2
    "running", "pending", "in_progress", "active" -> 1
    else -> 0
}

private fun isTerminalSubagentStatus(status: String): Boolean = subagentStatusRank(status) == 3

private fun String?.nonBlankOrNull(): String? = this?.trim()?.takeIf { it.isNotEmpty() }

/** Partial updates exist only on older remote wires. */
internal fun List<SessionSubagent>.upsertLegacySubagent(incoming: SessionSubagent): List<SessionSubagent> {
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
        val ownedPrior = prev.acpActivity?.executionId != null
        val native = incoming.acpActivity?.takeIf { !ownedPrior || it.executionId != null }
        val sameConnection = native != null && prev.acpActivity?.executionId == native.executionId && prev.acpActivity != null
        val mergedNative = if (native != null && sameConnection) native.copy(
            state = native.state ?: prev.acpActivity?.state,
            canCancel = native.canCancel ?: prev.acpActivity?.canCancel,
        ) else native ?: prev.acpActivity
        val mergedStatus = when {
            native != null -> if (native.state != null || !sameConnection) incoming.status else prev.status
            ownedPrior || keepPrevStatus -> prev.status
            else -> incoming.status
        }
        val mergedCanCancel = when {
            native != null -> mergedNative?.canCancel == true && subagentStatusRank(mergedStatus) in 1..2
            ownedPrior -> prev.canCancel
            isTerminalSubagentStatus(mergedStatus) -> false
            else -> incoming.canCancel || prev.canCancel
        }
        next[idx] = prev.copy(
            childSessionId = incoming.childSessionId.nonBlankOrNull() ?: prev.childSessionId,
            parentToolCallId = incoming.parentToolCallId.nonBlankOrNull() ?: prev.parentToolCallId,
            role = incoming.role.nonBlankOrNull() ?: prev.role,
            agentType = incoming.agentType.nonBlankOrNull() ?: prev.agentType,
            status = mergedStatus,
            taskPrompt = incoming.taskPrompt.nonBlankOrNull() ?: prev.taskPrompt,
            resultSummary = if (native != null && (native.state != null || !sameConnection))
                incoming.resultSummary else incoming.resultSummary.nonBlankOrNull() ?: prev.resultSummary,
            turnId = incoming.turnId.nonBlankOrNull() ?: prev.turnId,
            updatedAtMs = maxOf(prev.updatedAtMs, incoming.updatedAtMs),
            canCancel = mergedCanCancel,
            acpActivity = mergedNative,
        )
    } else {
        next.add(when {
            incoming.acpActivity != null -> incoming.copy(
                canCancel = incoming.acpActivity.canCancel == true && subagentStatusRank(incoming.status) in 1..2)
            isTerminalSubagentStatus(incoming.status) -> incoming.copy(canCancel = false)
            else -> incoming
        })
    }
    return next
}

internal fun List<SessionSubagent>.invalidateLegacyAcpChildReceipts(execution: String?): List<SessionSubagent> = map { child ->
    if (execution != null && child.acpActivity?.executionId == execution) child
    else child.copy(status = if (subagentStatusRank(child.status) in 1..2) "unknown" else child.status,
        canCancel = false, acpActivity = null)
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

/** The native reducer has already resolved identity/status/owner. No merging. */
internal fun List<SessionSubagent>.replaceResolvedSubagent(row: SessionSubagent): List<SessionSubagent> {
    if (row.subagentId.isBlank()) return this
    val idx = indexOfFirst { it.subagentId == row.subagentId }
    if (idx < 0) return this + row
    if (this[idx] == row) return this
    return toMutableList().apply { set(idx, row) }
}

fun SessionSubagent.toSubagentActivity(sequence: Int = 0): StructuredBlock.SubagentActivity {
    val state = toExecutionState()
    val summary = childActivity?.let { activity ->
        buildList {
            if (activity.toolCount > 0) {
                val name = activity.lastToolName.nonBlankOrNull()
                add(if (name == null) "${activity.toolCount} 次子工具" else "${activity.toolCount} 次子工具 · 最近: $name")
            }
            activity.lastTextSnippet.nonBlankOrNull()?.let(::add)
        }.joinToString(" · ")
    }.orEmpty()
    val result = if (summary.isNotBlank() && (resultSummary.isNullOrBlank() || state == ExecutionState.RUNNING))
        summary else resultSummary.orEmpty()
    return StructuredBlock.SubagentActivity(
        id = "rust-subagent:$subagentId",
        sequence = sequence,
        timestampMs = maxOf(updatedAtMs, childActivity?.latestTimestampMs ?: 0),
        status = state,
        parentTaskId = parentToolCallId.nonBlankOrNull(),
        nativeEventId = subagentId,
        childConversationId = childSessionId.nonBlankOrNull() ?: subagentId,
        role = role.orEmpty().ifBlank { agentType.orEmpty() },
        agentType = agentType.orEmpty(),
        taskPrompt = taskPrompt.orEmpty(),
        resultSummary = result,
        durationMs = durationMs,
        canCancel = canCancel,
    )
}
