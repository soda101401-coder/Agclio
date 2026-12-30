package com.agclio.ui.chat

import com.agclio.core.resources.R
import com.agclio.data.local.TeamControlAttempt
import com.agclio.data.local.TeamControlMailboxMessage
import com.agclio.data.local.TeamControlMailboxStatus
import com.agclio.data.local.TeamControlNode
import com.agclio.data.local.TeamControlNodeStatus
import com.agclio.data.local.TeamControlSnapshot
import com.agclio.domain.model.ExecutionState
import com.agclio.domain.model.StructuredBlock

/** A view of Rust's committed Team graph and delivery receipts, not a second task manager. */
internal fun projectTeamExecutionRows(
    nodes: List<TeamControlNode>,
    attempts: List<TeamControlAttempt>,
    mailbox: List<TeamControlMailboxMessage>,
    label: (Int) -> String,
    roleDisplayNames: Map<String, String> = emptyMap(),
): List<StructuredBlock.SubagentActivity> {
    val attemptsByChild = attempts.filter { it.childSessionId != null }.associateBy { it.childSessionId }
    val nodeIds = nodes.mapTo(hashSetOf()) { it.sessionId }
    val lastMail = mailbox.filter { it.recipientSessionId in nodeIds && !it.fromSubscription }
        .groupBy { it.recipientSessionId }
        .mapValues { (_, messages) -> messages.maxWith(compareBy({ it.updatedAtMs }, { it.createdAtMs })) }
    val rows = nodes.map { node ->
        val attempt = attemptsByChild[node.sessionId]
        val mail = lastMail[node.sessionId]?.takeIf { it.updatedAtMs > node.updatedAtMs ||
            it.status in setOf(TeamControlMailboxStatus.QUEUED, TeamControlMailboxStatus.HELD,
              TeamControlMailboxStatus.DISPATCHING, TeamControlMailboxStatus.UNCERTAIN) }
        val phase = when (node.status) {
            TeamControlNodeStatus.PENDING -> ExecutionState.QUEUED
            TeamControlNodeStatus.RUNNING, TeamControlNodeStatus.CANCEL_REQUESTED -> ExecutionState.RUNNING
            TeamControlNodeStatus.IDLE -> ExecutionState.UNKNOWN
            TeamControlNodeStatus.WAITING_APPROVAL -> ExecutionState.WAITING_APPROVAL
            TeamControlNodeStatus.WAITING_INPUT -> ExecutionState.WAITING_INPUT
            TeamControlNodeStatus.COMPLETED -> ExecutionState.SUCCESS
            TeamControlNodeStatus.FAILED -> ExecutionState.FAILED
            TeamControlNodeStatus.CANCELLED -> ExecutionState.CANCELED
            TeamControlNodeStatus.INTERRUPTED -> ExecutionState.UNKNOWN
        }
        val state = if (phase == ExecutionState.RUNNING || phase == ExecutionState.WAITING_APPROVAL ||
            phase == ExecutionState.WAITING_INPUT) phase else when (mail?.status) {
            TeamControlMailboxStatus.QUEUED, TeamControlMailboxStatus.HELD,
            TeamControlMailboxStatus.DISPATCHING, TeamControlMailboxStatus.DELIVERED -> ExecutionState.QUEUED
            TeamControlMailboxStatus.UNCERTAIN -> ExecutionState.UNKNOWN
            else -> phase
        }
        val detail = when (mail?.status) {
            TeamControlMailboxStatus.QUEUED -> label(R.string.team_delivery_queued)
            TeamControlMailboxStatus.HELD -> label(R.string.team_delivery_held)
            TeamControlMailboxStatus.DISPATCHING -> label(R.string.team_delivery_dispatching)
            TeamControlMailboxStatus.UNCERTAIN -> label(R.string.team_delivery_unknown)
            TeamControlMailboxStatus.DELIVERED -> label(R.string.team_delivery_accepted)
            else -> when (node.status) {
                TeamControlNodeStatus.PENDING -> label(R.string.team_dispatch_preparing)
                TeamControlNodeStatus.IDLE -> label(R.string.chat_local_team_idle)
                TeamControlNodeStatus.CANCEL_REQUESTED -> label(R.string.chat_local_team_cancel_requested)
                TeamControlNodeStatus.RUNNING -> label(R.string.agclio_execution_state_running)
                TeamControlNodeStatus.WAITING_APPROVAL -> label(R.string.agclio_execution_state_waiting_approval)
                TeamControlNodeStatus.WAITING_INPUT -> label(R.string.agclio_execution_state_waiting_input)
                TeamControlNodeStatus.COMPLETED -> label(R.string.agclio_execution_state_success)
                TeamControlNodeStatus.FAILED -> label(R.string.agclio_execution_state_failed)
                TeamControlNodeStatus.CANCELLED -> label(R.string.agclio_execution_state_canceled)
                TeamControlNodeStatus.INTERRUPTED -> label(R.string.agclio_execution_state_unknown)
            }
        }
        StructuredBlock.SubagentActivity(
            id = attempt?.let { "team-attempt:${it.attemptId}" } ?: "team-node:${node.sessionId}",
            timestampMs = node.updatedAtMs,
            status = state,
            childConversationId = node.nativeOwner?.conversationId,
            role = roleDisplayNames[node.profileId]?.takeIf { it.isNotBlank() }
                ?: node.profileId.takeIf { it.isNotBlank() && !it.equals(node.agentKind, ignoreCase = true) }.orEmpty(),
            agentType = node.agentKind,
            modelId = node.modelId,
            taskPrompt = node.title.ifBlank { node.profileId },
            resultSummary = node.error?.takeIf { it.isNotBlank() } ?: node.lastSummary,
            statusDetail = detail,
            canCancel = node.status in setOf(TeamControlNodeStatus.PENDING, TeamControlNodeStatus.RUNNING,
                TeamControlNodeStatus.IDLE, TeamControlNodeStatus.WAITING_APPROVAL, TeamControlNodeStatus.WAITING_INPUT),
            canRetry = node.status in setOf(TeamControlNodeStatus.FAILED, TeamControlNodeStatus.CANCELLED,
                TeamControlNodeStatus.INTERRUPTED),
        )
    }
    // The Rust reservation exists before native session creation. No fake child ID,
    // no running mark; it becomes the exact same row when the owner is committed.
    val unbound = attempts.filter { it.childSessionId == null && it.status in setOf("reserved", "rejected", "uncertain") }
        .map { attempt ->
            StructuredBlock.SubagentActivity(
                id = "team-attempt:${attempt.attemptId}", timestampMs = attempt.observedAtMs,
                status = when (attempt.status) {
                    "reserved" -> ExecutionState.QUEUED
                    "rejected" -> ExecutionState.REJECTED
                    else -> ExecutionState.UNKNOWN
                },
                role = "", agentType = attempt.agentKind, modelId = attempt.modelId,
                taskPrompt = attempt.title, resultSummary = attempt.workspacePath.orEmpty(), statusDetail = when (attempt.status) {
                    "reserved" -> label(R.string.team_dispatch_preparing)
                    "uncertain" -> label(R.string.team_dispatch_unconfirmed)
                    else -> ""
                },
            )
        }
    return (rows + unbound).sortedWith(compareBy<StructuredBlock.SubagentActivity>(
        { when (it.status) {
            ExecutionState.WAITING_APPROVAL, ExecutionState.WAITING_INPUT -> 0
            ExecutionState.RUNNING -> 1
            ExecutionState.QUEUED -> 2
            ExecutionState.UNKNOWN -> 3
            ExecutionState.FAILED, ExecutionState.REJECTED -> 4
            else -> 5
        } }, { -it.timestampMs }, { it.id }))
}

/** Scope by the exact current native owner and its descendants, not a similarly named room. */
internal fun TeamControlSnapshot.childExecutionNodes(parent: TeamControlNode): List<TeamControlNode> {
    val byParent = nodes.filter { it.rootSessionId == parent.rootSessionId && it.bindingEpoch == parent.bindingEpoch }
        .groupBy { it.parentSessionId }
    val result = mutableListOf<TeamControlNode>()
    val visited = hashSetOf(parent.sessionId)
    fun visit(id: String) {
        byParent[id].orEmpty().forEach { child ->
            if (visited.add(child.sessionId)) { result += child; visit(child.sessionId) }
        }
    }
    visit(parent.sessionId)
    return result
}
