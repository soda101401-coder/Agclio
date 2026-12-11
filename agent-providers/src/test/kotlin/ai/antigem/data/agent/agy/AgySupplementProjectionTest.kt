package ai.antigem.data.agent.agy

import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.SupplementDelivery
import org.junit.Assert.assertEquals
import org.junit.Test

class AgySupplementProjectionTest {
    private val message = ChatMessage(conversationId = "chat", role = MessageRole.USER, content = "same text")
    private val pending = message.copy(
        id = "local-a", checkpointKey = "request-a",
        isSupplement = true, supplementDelivery = SupplementDelivery.SENDING
    )
    private val echo = pending.copy(id = "server-a", supplementDelivery = null)

    @Test
    fun rendersImmediatelyWithoutTreatingEqualTextAsTheNativeEcho() {
        assertEquals(listOf(message, pending), withPendingAgySupplements(listOf(message), listOf(pending)))
    }

    @Test
    fun replacesTheProjectionOnlyWhenMatchingUserMessageIsInTheFeed() {
        assertEquals(listOf(message, echo), withPendingAgySupplements(listOf(message, echo), listOf(pending)))
    }

    @Test
    fun doesNotDropAnotherPendingInstructionWithIdenticalText() {
        val another = pending.copy(id = "local-b", checkpointKey = "request-b")
        assertEquals(listOf(echo, another), withPendingAgySupplements(listOf(echo), listOf(pending, another)))
    }

    @Test
    fun noAcknowledgementFromAnotherConversationOrNonUserEvent() {
        val wrongConversation = echo.copy(conversationId = "other")
        val nonUser = echo.copy(role = MessageRole.TOOL)
        assertEquals(listOf(wrongConversation, nonUser, pending),
            withPendingAgySupplements(listOf(wrongConversation, nonUser), listOf(pending)))
    }
}
