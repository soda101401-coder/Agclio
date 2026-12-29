package com.agclio.ui.chat

import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.MessageRole
import com.agclio.domain.model.MessageDeliveryFeedback
import com.agclio.domain.model.SupplementDelivery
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

    @Test fun exactClientEchoReplacesPendingUsingCanonicalContentAndActions() {
        val pending = message("submission", 10).copy(renderClientId = "submission")
        val native = message("native-item", 20).copy(renderClientId = "submission")
        assertEquals(listOf(native), mergeLocalDeliveryMessages(listOf(native), listOf(pending)))
    }

    @Test fun matchingDoesNotGuessFromTextOrFromAnotherConversation() {
        val pending = message("submission", 10).copy(renderClientId = "submission")
        val different = message("other", 20).copy(content = pending.content, renderClientId = "other-txn")
        val foreign = different.copy(conversationId = "foreign", renderClientId = "submission")
        assertEquals(listOf(pending, different, foreign),
            mergeLocalDeliveryMessages(listOf(different, foreign), listOf(pending)))
    }

    @Test fun providerRawMessageIdIsAlsoAnExactEchoAndKeepsTheRenderKey() {
        val pending = message("submission", 10).copy(renderClientId = "provider-id")
        val native = message("provider-id", 20)
        assertEquals(listOf(native.copy(renderClientId = "provider-id")),
            mergeLocalDeliveryMessages(listOf(native), listOf(pending)))
    }

    @Test fun observedNativeEchoNeverReappearsAsALocalRowAfterNativeRemoval() {
        val pending = message("submission", 10).copy(
            renderClientId = "submission", deliveryFeedback = MessageDeliveryFeedback.Pending)
        val native = message("native", 11).copy(renderClientId = "submission")
        val observed = mutableListOf<String>()
        assertEquals(listOf(native), mergeLocalDeliveryMessages(listOf(native), listOf(pending), observed::add))
        assertEquals(listOf("submission"), observed)
        assertEquals(emptyList<ChatMessage>(), mergeLocalDeliveryMessages(
            emptyList(), listOf(pending.copy(deliveryFeedback = MessageDeliveryFeedback.Echoed))))
    }

    @Test fun acceptedButUnconfirmedSupplementSettlesOnlyWithLateExactEcho() {
        val pending = message("submission", 10).copy(renderClientId = "submission", isSupplement = true,
            deliveryFeedback = MessageDeliveryFeedback.Accepted, supplementDelivery = SupplementDelivery.UNCONFIRMED)
        val different = message("other", 20).copy(content = pending.content, renderClientId = "other-txn")
        val foreign = different.copy(conversationId = "foreign", renderClientId = "submission")
        val received = mutableListOf<String>()
        assertEquals(listOf(pending, different, foreign),
            mergeLocalDeliveryMessages(listOf(different, foreign), listOf(pending), received::add))
        assertEquals(emptyList<String>(), received)
        val exact = message("native", 30).copy(renderClientId = "submission", isSupplement = true)
        assertEquals(listOf(exact), mergeLocalDeliveryMessages(listOf(exact), listOf(pending), received::add))
        assertEquals(listOf("submission"), received)
        assertEquals(emptyList<ChatMessage>(),
            mergeLocalDeliveryMessages(emptyList(), listOf(pending.copy(deliveryFeedback = MessageDeliveryFeedback.Echoed))))
    }

    @Test fun untouchedFeedKeepsTheSameIdentity() {
        val existing = listOf(message("a", 10))
        assertSame(existing, mergeLocalDeliveryMessages(existing, emptyList()))
    }
}
