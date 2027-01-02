package com.agclio.ui.chat

import com.agclio.domain.model.ChatMessage
import com.agclio.data.session.ProviderId
import com.agclio.data.session.CanonicalChatChrome
import com.agclio.data.session.SessionCanonicalMeta
import com.agclio.data.session.SessionKey
import com.agclio.data.session.SessionQueueEntry
import com.agclio.data.session.SessionSnapshot
import kotlinx.serialization.json.Json
import com.agclio.domain.model.MessageRole
import com.agclio.domain.model.MessageDeliveryFeedback
import com.agclio.domain.model.SupplementDelivery
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class ChatDeliveryFeedbackTest {
    @Test fun acpRetainsExplicitNativeSteeringWithoutInventingQueueSupport() {
        assertEquals("steer", nativeComposerDeliveryMode(true, "steer"))
        assertEquals(null, nativeComposerDeliveryMode(true, "followUp"))
        assertEquals(null, nativeComposerDeliveryMode(true, null))
        assertEquals("steer", nativeComposerDeliveryMode(false, "steer"))
        assertEquals("followUp", nativeComposerDeliveryMode(false, "followUp"))
    }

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
        assertEquals(listOf(native), mergeLocalDeliveryMessages(listOf(native), listOf(pending), onEcho = observed::add))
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
            mergeLocalDeliveryMessages(listOf(different, foreign), listOf(pending), onEcho = received::add))
        assertEquals(emptyList<String>(), received)
        val exact = message("native", 30).copy(renderClientId = "submission", isSupplement = true)
        assertEquals(listOf(exact), mergeLocalDeliveryMessages(listOf(exact), listOf(pending), onEcho = received::add))
        assertEquals(listOf("submission"), received)
        assertEquals(emptyList<ChatMessage>(),
            mergeLocalDeliveryMessages(emptyList(), listOf(pending.copy(deliveryFeedback = MessageDeliveryFeedback.Echoed))))
    }

    private fun queueSnapshot(
        provider: ProviderId,
        queueId: String,
        conversationId: String = "session",
        agyClientIds: List<String>? = if (queueId == "slot") listOf("client") else emptyList(),
    ) =
        SessionSnapshot(
            key = SessionKey("work", provider, conversationId),
            bridgeEpoch = 7,
            canonicalMeta = SessionCanonicalMeta(
                queuedItems = listOf(SessionQueueEntry(queueId, "same content")),
                chatChrome = if (provider == ProviderId.AGY) CanonicalChatChrome(agyQueuedClientIds = agyClientIds) else null,
            ),
        )

    @Test fun exactVisibleNativeQueueKeepsOneCardAndDoesNotSettleIntent() {
        val local = message("txn", 10).copy(isSupplement = true, renderClientId = "client",
            deliveryFeedback = MessageDeliveryFeedback.Accepted, supplementDelivery = SupplementDelivery.WAITING_FOR_AGENT)
        val echoes = mutableListOf<String>()
        val exact = queueSnapshot(ProviderId.DSH, "client").nativeQueuePresentation()
        assertEquals(emptyList<ChatMessage>(), mergeLocalDeliveryMessages(emptyList(), listOf(local), exact, echoes::add))
        assertEquals(emptyList<String>(), echoes)
        assertEquals(listOf(local), mergeLocalDeliveryMessages(emptyList(), listOf(local), queueSnapshot(ProviderId.DSH, "other").nativeQueuePresentation()))
        assertEquals(listOf(local), mergeLocalDeliveryMessages(emptyList(), listOf(local), queueSnapshot(ProviderId.DSH, "client", "other").nativeQueuePresentation()))
        val uncertain = local.copy(deliveryFeedback = MessageDeliveryFeedback.Unconfirmed,
            supplementDelivery = SupplementDelivery.UNCONFIRMED)
        assertEquals(listOf(uncertain), mergeLocalDeliveryMessages(emptyList(), listOf(uncertain), exact))
        val failed = local.copy(deliveryFeedback = MessageDeliveryFeedback.NotSent(),
            supplementDelivery = SupplementDelivery.NOT_SENT)
        assertEquals(listOf(failed), mergeLocalDeliveryMessages(emptyList(), listOf(failed), exact))
        assertEquals(listOf(local), mergeLocalDeliveryMessages(emptyList(), listOf(local))) // after queue disappearance
        val echo = message("actual", 15).copy(isSupplement = true, renderClientId = "client")
        assertEquals(listOf(echo), mergeLocalDeliveryMessages(listOf(echo), listOf(local), exact, echoes::add))
        assertEquals(listOf("txn"), echoes)
    }

    @Test fun agyQueueUsesActualSlotAndExactOwnerReceiptRatherThanSameText() {
        val local = message("txn", 10).copy(isSupplement = true, renderClientId = "client",
            supplementDelivery = SupplementDelivery.QUEUED, deliveryFeedback = MessageDeliveryFeedback.Accepted)
        val snapshot = queueSnapshot(ProviderId.AGY, "slot")
        assertEquals(emptyList<ChatMessage>(), mergeLocalDeliveryMessages(emptyList(), listOf(local), snapshot.nativeQueuePresentation()))
        assertEquals(listOf(local), mergeLocalDeliveryMessages(emptyList(), listOf(local), queueSnapshot(ProviderId.AGY, "other").nativeQueuePresentation()))
        assertEquals(listOf(local), mergeLocalDeliveryMessages(emptyList(), listOf(local), queueSnapshot(ProviderId.AGY, "slot", agyClientIds = null).nativeQueuePresentation()))
        val unconfirmed = local.copy(supplementDelivery = SupplementDelivery.UNCONFIRMED)
        assertEquals(listOf(unconfirmed), mergeLocalDeliveryMessages(emptyList(), listOf(unconfirmed), snapshot.nativeQueuePresentation()))
    }

    @Test fun untouchedFeedKeepsTheSameIdentity() {
        val existing = listOf(message("a", 10))
        assertSame(existing, mergeLocalDeliveryMessages(existing, emptyList()))
    }
}
