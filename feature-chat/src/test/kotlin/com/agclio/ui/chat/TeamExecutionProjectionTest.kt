package com.agclio.ui.chat

import com.agclio.core.resources.R
import com.agclio.data.agent.team.TeamMemberProfile
import com.agclio.data.local.*
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.ExecutionState
import com.agclio.domain.model.MessageRole
import org.junit.Assert.*
import org.junit.Test

class TeamExecutionProjectionTest {
    private fun node(status: TeamControlNodeStatus, updated: Long = 10) = TeamControlNode(
        sessionId = "graph-child", rootSessionId = "root", parentSessionId = "root", depth = 1,
        profileId = "claude", agentKind = "CLAUDE", modelId = "sonnet", title = "Review",
        status = status, turnCount = 1, readOnly = false, worktreePath = null,
        bindingEpoch = "epoch", lastSummary = "Result", capabilities = TeamControlCapabilities(),
        checkpoints = emptyList(), lastTriggeredBy = null, lastHeartbeatMs = updated,
        createdAtMs = 1, updatedAtMs = updated,
        nativeOwner = TeamControlNativeOwner("profile", "claude", "native-conversation", "runtime"),
    )
    private val reserved = TeamControlAttempt("attempt", "task", "root", "root", "epoch", "Review",
        "CLAUDE", "sonnet", "reserved", 1, null)
    private fun mail(status: TeamControlMailboxStatus, updated: Long = 11) = TeamControlMailboxMessage(
        "mail", "graph-child", "root", TeamControlDeliveryMode.QUEUE, TeamControlDeliveryMode.QUEUE,
        "Follow up", status, false, null, updated, updated,
    )
    private fun label(id: Int) = id.toString()

    @Test fun reservationKeepsStableRowWhenNativeOwnerIsBound() {
        val start = projectTeamExecutionRows(emptyList(), listOf(reserved), emptyList(), ::label).single()
        assertEquals(ExecutionState.QUEUED, start.status)
        assertNull(start.childConversationId)
        assertFalse(start.canCancel)
        val prepared = projectTeamExecutionRows(listOf(node(TeamControlNodeStatus.PENDING)),
            listOf(reserved.copy(status = "prepared", childSessionId = "graph-child")), emptyList(), ::label).single()
        assertEquals(start.id, prepared.id)
        assertEquals("native-conversation", prepared.childConversationId)
        assertEquals(ExecutionState.QUEUED, prepared.status)
    }

    @Test fun deliveryIsNotExecutionAndUnknownDoesNotLookCompleted() {
        val done = node(TeamControlNodeStatus.COMPLETED)
        val accepted = projectTeamExecutionRows(listOf(done), emptyList(), listOf(mail(TeamControlMailboxStatus.DELIVERED)), ::label).single()
        assertEquals(ExecutionState.QUEUED, accepted.status)
        assertEquals(label(R.string.team_delivery_accepted), accepted.statusDetail)
        val unknown = projectTeamExecutionRows(listOf(done), emptyList(), listOf(mail(TeamControlMailboxStatus.UNCERTAIN)), ::label).single()
        assertEquals(ExecutionState.UNKNOWN, unknown.status)
        val observed = projectTeamExecutionRows(listOf(node(TeamControlNodeStatus.RUNNING, 12)),
            emptyList(), listOf(mail(TeamControlMailboxStatus.DELIVERED)), ::label).single()
        assertEquals(ExecutionState.RUNNING, observed.status)
        val completed = projectTeamExecutionRows(listOf(node(TeamControlNodeStatus.COMPLETED, 13)),
            emptyList(), listOf(mail(TeamControlMailboxStatus.DELIVERED)), ::label).single()
        assertEquals(ExecutionState.SUCCESS, completed.status)
    }

    @Test fun unboundUnknownHasNoInventedNativeConversationAndForeignMailIsIgnored() {
        val row = projectTeamExecutionRows(emptyList(), listOf(reserved.copy(status = "uncertain")),
            emptyList(), ::label).single()
        assertEquals(ExecutionState.UNKNOWN, row.status)
        assertNull(row.childConversationId)
        val done = projectTeamExecutionRows(listOf(node(TeamControlNodeStatus.COMPLETED)), emptyList(),
            listOf(mail(TeamControlMailboxStatus.UNCERTAIN).copy(recipientSessionId = "other")), ::label).single()
        assertEquals(ExecutionState.SUCCESS, done.status)
    }

    @Test fun separatesRoleFromEngineModelAndMarksFailedNodesRetryable() {
        val reviewer = node(TeamControlNodeStatus.FAILED).copy(
            profileId = "code_reviewer",
            agentKind = "CODEX",
            modelId = "gpt-5.4",
        )
        val row = projectTeamExecutionRows(
            listOf(reviewer),
            emptyList(),
            emptyList(),
            ::label,
            roleDisplayNames = mapOf("code_reviewer" to "Code Reviewer"),
        ).single()
        assertEquals("Code Reviewer", row.role)
        assertEquals("CODEX", row.agentType)
        assertEquals("gpt-5.4", row.modelId)
        assertTrue(row.canRetry)
        assertFalse(row.canCancel)
    }

    @Test fun buildsMentionTaskTitleHandoffContextAndDelegationPrompt() {
        assertEquals("Inspect race condition", buildMentionTaskTitle("\n  Inspect race condition  \nsecond line"))
        val messages = listOf(
            ChatMessage(conversationId = "c1", role = MessageRole.SYSTEM, content = "ignored"),
            ChatMessage(conversationId = "c1", role = MessageRole.USER, content = "We saw a deadlock in NativeTeamRuntime."),
            ChatMessage(conversationId = "c1", role = MessageRole.ASSISTANT, content = "Let us check the mutex order."),
        )
        val handoff = buildMentionHandoffContext(messages)
        assertNotNull(handoff)
        assertTrue(handoff!!.contains("User: We saw a deadlock in NativeTeamRuntime."))
        assertTrue(handoff.contains("Assistant: Let us check the mutex order."))
        assertFalse(handoff.contains("ignored"))

        val codex = TeamMemberProfile(id = "codex", displayName = "Codex", agentKind = AgentKind.CODEX, modelId = "gpt-5.4")
        val delegated = buildMentionDelegationMessage(listOf(codex), "Review the lock order")
        assertTrue(delegated.startsWith("@Codex Review the lock order"))
        assertTrue(delegated.contains("`codex` (Codex)"))
        assertTrue(delegated.contains("create_child_agent"))
    }
}
