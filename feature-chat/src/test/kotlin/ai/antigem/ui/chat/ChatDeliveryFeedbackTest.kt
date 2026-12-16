package ai.antigem.ui.chat

import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class ChatDeliveryFeedbackTest {
    private fun message(id: String, at: Long) =
        ChatMessage(id = id, conversationId = "session", role = MessageRole.USER, content = id, createdAt = at)

    @Test fun rejectedBubbleRetainsItsOrderWithoutDuplicatingNativeEcho() {
        val existing = listOf(message("a", 10), message("c", 30))
        val failed = message("b", 20)
        assertEquals(listOf("a", "b", "c"), mergeLocalDeliveryMessages(existing, listOf(failed)).map { it.id })
        assertEquals(existing, mergeLocalDeliveryMessages(existing, listOf(message("c", 20))))
    }

    @Test fun untouchedFeedKeepsTheSameIdentity() {
        val existing = listOf(message("a", 10))
        assertSame(existing, mergeLocalDeliveryMessages(existing, emptyList()))
    }
}
