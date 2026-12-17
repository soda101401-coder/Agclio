package ai.antigem.ui.chat

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.PlanStepItem
import ai.antigem.domain.model.StructuredBlock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatChromeStatusTest {
    @Test
    fun sameConversationShowsActualPhaseAcrossAgentOwners() {
        val conversations = AgentKind.entries.map { Conversation(id = it.name, agent = it) } +
            listOf(Conversation(id = "acp", acpProvider = "custom"), Conversation(id = "paseo", paseo = true))
        for (conversation in conversations) {
            val snapshot = AgentRunSnapshot(conversationId = conversation.id, agent = conversation.agent)
            for (phase in listOf(AgentRunPhase.QUEUED, AgentRunPhase.RUNNING_COMMAND,
                AgentRunPhase.WAITING_APPROVAL, AgentRunPhase.WAITING_INPUT)) {
                assertEquals(phase, currentChatCapsuleRunPhase(conversation, snapshot.copy(phase = phase), readOnly = false))
            }
        }
    }

    @Test
    fun doesNotShowOtherConversationAgentOrOldTerminalState() {
        val conversation = Conversation(id = "chat", agent = AgentKind.CODEX)
        val current = AgentRunSnapshot(conversationId = conversation.id, agent = conversation.agent,
            phase = AgentRunPhase.GENERATING)
        assertNull(currentChatCapsuleRunPhase(conversation, current.copy(conversationId = "other"), readOnly = false))
        assertNull(currentChatCapsuleRunPhase(conversation, current.copy(agent = AgentKind.AGY), readOnly = false))
        assertNull(currentChatCapsuleRunPhase(conversation, current, readOnly = true))
        assertNull(currentChatCapsuleRunPhase(null, current, readOnly = false))
        assertNull(currentChatCapsuleRunPhase(conversation, current.copy(phase = AgentRunPhase.FAILED), readOnly = false))
        assertNull(currentChatCapsuleRunPhase(conversation, current.copy(phase = AgentRunPhase.IDLE), readOnly = false))
    }

    @Test
    fun staleOtherChatDoesNotOwnATaskCapsule() {
        val previous = ChatMessage(id = "previous", conversationId = "previous-chat", role = MessageRole.ASSISTANT,
            content = "", structuredBlocks = listOf(StructuredBlock.SubagentActivity("child")))
        val current = ChatMessage(id = "current", conversationId = "current-chat", role = MessageRole.USER, content = "Hello")
        assertEquals(listOf(current), chatChromeTaskMessages("current-chat", listOf(previous, current)))
        assertTrue(chatChromeTaskMessages(null, listOf(current)).isEmpty())
    }

    @Test
    fun topWorkspaceKeepsActualAttachedTasksReachable() {
        val plan = StructuredBlock.PlanProgress("plan", steps = listOf(PlanStepItem("Review", "pending")))
        assertTrue(hasChatAttachedStatus(topWorkspace = true, plan = plan, subagents = emptyList()))
        val child = StructuredBlock.SubagentActivity("child", status = ExecutionState.WAITING_APPROVAL)
        assertTrue(hasChatAttachedStatus(topWorkspace = true, plan = null, subagents = listOf(child)))
    }

    @Test
    fun regularBottomLayoutAndEmptyAlternateLayoutHaveNoAttachedCard() {
        val plan = StructuredBlock.PlanProgress("plan", steps = listOf(PlanStepItem("Review", "pending")))
        assertFalse(hasChatAttachedStatus(topWorkspace = false, plan = plan, subagents = emptyList()))
        assertFalse(hasChatAttachedStatus(topWorkspace = true, plan = null, subagents = emptyList()))
    }
}
