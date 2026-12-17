package ai.antigem.data.agent.codex

import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CodexVisibleHistoryTest {
    private val message = ChatMessage(id = "sent", conversationId = "current", role = MessageRole.USER, content = "hello")

    @Test fun refreshingTheCurrentThreadKeepsItsPublishedMessages() {
        assertTrue(canKeepCodexVisibleHistory("current", "current", listOf(message)))
    }

    @Test fun selectingAnotherThreadOrReceivingAnUnrelatedSnapshotDoesNotReuseMessages() {
        assertFalse(canKeepCodexVisibleHistory("current", "other", listOf(message)))
        assertFalse(canKeepCodexVisibleHistory("other", "current", listOf(message)))
        assertFalse(canKeepCodexVisibleHistory("current", "current", listOf(message, message.copy(conversationId = "other"))))
        assertFalse(canKeepCodexVisibleHistory("current", "current", emptyList()))
    }
}
