package ai.antigem.ui.chat

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatTailWorkingRowTest {
    private fun message(id: String, role: MessageRole = MessageRole.USER) =
        ChatMessage(id = id, conversationId = "chat", role = role, content = id)

    @Test
    fun nextRunWaitsForItsUserBubbleRatherThanAppearingUnderPreviousReply() {
        val first = message("first")
        val reply = message("reply", MessageRole.ASSISTANT)
        val next = message("next")
        val oldFeed = listOf(ChatFeedItem.User(first), ChatFeedItem.AssistantFooter(reply))
        val messages = listOf(first, reply, next, message("streaming", MessageRole.ASSISTANT))

        assertFalse(isLatestTurnInFeed(messages, oldFeed))
        assertTrue(isLatestTurnInFeed(messages, oldFeed + ChatFeedItem.User(next)))
    }

    @Test
    fun supplementDoesNotInterruptExistingWorkingRow() {
        val first = message("first")
        val supplement = message("supplement").copy(isSupplement = true)

        assertTrue(isLatestTurnInFeed(listOf(first, supplement), listOf(ChatFeedItem.User(first))))
        assertTrue(isLatestTurnInFeed(emptyList(), emptyList()))
    }

    @Test
    fun firstSendWaitsForItsBubble() {
        val first = message("first")

        assertFalse(isLatestTurnInFeed(listOf(first), emptyList()))
        assertTrue(isLatestTurnInFeed(listOf(first), listOf(ChatFeedItem.User(first))))
    }

    @Test
    fun slashCommandFallbackAppliesCompactingAndCommandLabelAcrossAgents() {
        val compactMsg = ChatMessage(id = "u1", conversationId = "chat", role = MessageRole.USER, content = "/compact")
        val waitingAcp = AgentRunSnapshot(conversationId = "chat", agent = AgentKind.DSH, phase = AgentRunPhase.WAITING_MODEL)
        val compacting = applySlashCommandRunStatus(waitingAcp, listOf(compactMsg))
        assertEquals(AgentRunPhase.COMPACTING, compacting.phase)
        assertEquals("正在压缩上下文", compacting.effectiveLabel)

        val planMsg = ChatMessage(id = "u2", conversationId = "chat", role = MessageRole.USER, content = "/plan refactor auth")
        val planRun = applySlashCommandRunStatus(waitingAcp, listOf(planMsg))
        assertEquals("正在执行 /plan", planRun.effectiveLabel)

        val filePathMsg = ChatMessage(id = "u3", conversationId = "chat", role = MessageRole.USER, content = "/opt/agclio/README.md")
        val normalRun = applySlashCommandRunStatus(waitingAcp, listOf(filePathMsg))
        assertEquals("", normalRun.label)
        assertEquals(AgentRunPhase.WAITING_MODEL, normalRun.phase)
    }
}
