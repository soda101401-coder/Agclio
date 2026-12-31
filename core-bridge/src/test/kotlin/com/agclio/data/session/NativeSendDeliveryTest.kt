package com.agclio.data.session

import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.Conversation
import com.agclio.domain.model.MessageDeliveryFeedback
import com.agclio.domain.model.SupplementDelivery
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class NativeSendDeliveryTest {
    private val txn = "1798272000000-d390fb74-d69f-4de0-932c-8912cc3105d4"
    private val draft = Conversation(id = "codex-new-draft", agent = AgentKind.CODEX, workspaceUri = "/p")
    private val route = RustAgentChatBackend.Route("soda", "local", "one")

    @Test fun draftToNativeUsesOneIntentAndRespectsTheOwner() {
        var active = route
        val feedback = NativeSendDelivery { it === active }
        feedback.stage(route, draft, txn, "hello", emptyList())
        assertEquals(MessageDeliveryFeedback.Pending, feedback.messages(feedback.rows.value, draft, draft.id).single().deliveryFeedback)
        assertEquals(txn, feedback.bind(txn, draft, "thread"))
        val native = draft.copy(id = "thread")
        assertEquals(txn, feedback.messages(feedback.rows.value, native, native.id).single().renderClientId)
        assertEquals("thread", feedback.messages(feedback.rows.value, native, native.id).single().conversationId)
        assertTrue(feedback.messages(feedback.rows.value, draft.copy(workspaceUri = "/other"), draft.id).isEmpty())
        assertTrue(feedback.messages(feedback.rows.value, native.copy(agent = AgentKind.DSH), native.id).isEmpty())
        active = RustAgentChatBackend.Route("different", "local", "two")
        assertTrue(feedback.messages(feedback.rows.value, native, native.id).isEmpty())
    }

    @Test fun definiteRejectionAndUnknownDoNotTurnIntoSuccessOrCauseRetry() {
        val feedback = NativeSendDelivery { it === route }
        fun status() = feedback.messages(feedback.rows.value, draft, draft.id).single().deliveryFeedback
        feedback.stage(route, draft, txn, "hello", emptyList())
        feedback.finish(txn, MessageDeliveryFeedback.NotSent())
        feedback.finish(txn, MessageDeliveryFeedback.Unconfirmed, ifPending = true)
        assertEquals(MessageDeliveryFeedback.NotSent(), status())
        feedback.stage(route, draft, txn, "hello", emptyList())
        assertEquals(MessageDeliveryFeedback.Pending, status())
        feedback.finish(txn, MessageDeliveryFeedback.Unconfirmed, ifPending = true)
        feedback.finish(txn, MessageDeliveryFeedback.NotSent())
        assertEquals(MessageDeliveryFeedback.Unconfirmed, status())
        feedback.finish(txn, MessageDeliveryFeedback.Accepted)
        feedback.finish(txn, MessageDeliveryFeedback.NotSent())
        assertEquals(MessageDeliveryFeedback.Accepted, status())
        feedback.finish(txn, MessageDeliveryFeedback.Echoed)
        feedback.finish(txn, MessageDeliveryFeedback.Unconfirmed)
        assertEquals(MessageDeliveryFeedback.Echoed, status())
    }

    @Test fun agyAcpSupplementOnlyClearsFromExactNativePromptOutcome() {
        val conversation = draft.copy(agent = AgentKind.AGY, acpProvider = "agy", id = "agy-acp-thread")
        val delivery = NativeSendDelivery { it === route }
        delivery.stage(route, conversation, txn, "steer", emptyList(), isSupplement = true)
        delivery.finish(txn, MessageDeliveryFeedback.Accepted)
        fun row() = delivery.messages(delivery.rows.value, conversation, conversation.id).single()
        fun receipt(transaction: String, reason: String, execution: String = "exec-one", profile: String = "soda") =
            SessionSnapshot(SessionKey(profile, ProviderId.ACP, conversation.id), nativeExt = buildJsonObject {
                put("executionId", "exec-one")
                put("acpSteerReceipts", buildJsonObject { put(transaction, buildJsonObject {
                    put("executionId", execution); put("stopReason", reason)
                }) })
            })
        assertEquals(SupplementDelivery.UNCONFIRMED, row().supplementDelivery)
        delivery.reconcileAgyAcp(receipt("other", "end_turn"), conversation)
        delivery.reconcileAgyAcp(receipt(txn, "end_turn", execution = "exec-two"), conversation)
        delivery.reconcileAgyAcp(receipt(txn, "end_turn", profile = "another"), conversation)
        delivery.reconcileAgyAcp(receipt(txn, "cancelled"), conversation)
        assertEquals(SupplementDelivery.UNCONFIRMED, row().supplementDelivery)
        delivery.reconcileAgyAcp(receipt(txn, "end_turn"), conversation)
        assertNull(row().supplementDelivery)
        // A response does not fabricate a conversation echo.
        assertEquals(MessageDeliveryFeedback.Accepted, row().deliveryFeedback)
    }

    @Test fun nativeIdsUseTheOriginalIntentAndProviderFormat() {
        assertEquals(txn, nativeDeliveryId(ProviderId.CODEX, txn))
        assertEquals("d390fb74-d69f-4de0-932c-8912cc3105d4", nativeDeliveryId(ProviderId.CLAUDE, txn))
        assertTrue(nativeDeliveryId(ProviderId.OPENCODE, txn).matches(Regex("msg_[a-f0-9]{26}")))
    }
}
