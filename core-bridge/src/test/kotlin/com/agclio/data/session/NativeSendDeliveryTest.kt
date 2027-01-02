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

    @Test fun nativeDraftBindingCannotBeRedirectedByLateCreationOrRetry() {
        val feedback = NativeSendDelivery { it === route }
        feedback.stage(route, draft, txn, "hello", emptyList())
        assertEquals(txn, feedback.bind(txn, draft, "first-native"))
        val promoted = draft.copy(id = "first-native")
        assertEquals(txn, feedback.bind(txn, promoted, "first-native"))
        assertNull(feedback.bind(txn, draft, "late-native"))
        assertNull(feedback.bind(txn, promoted, "late-native"))
        feedback.finish(txn, MessageDeliveryFeedback.NotSent())
        feedback.stage(route, promoted, txn, "hello", emptyList())
        assertEquals(txn, feedback.bind(txn, promoted, "first-native"))
        assertEquals("first-native", feedback.messages(feedback.rows.value, promoted, promoted.id).single().conversationId)
        assertTrue(feedback.messages(feedback.rows.value, draft.copy(id = "late-native"), "late-native").isEmpty())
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
        fun receipt(transaction: String, reason: String, profile: String = "soda") =
            SessionSnapshot(
                SessionKey(profile, ProviderId.ACP, conversation.id),
                canonicalMeta = SessionCanonicalMeta(
                    chatChrome = CanonicalChatChrome(acpSteerReceipts = mapOf(transaction to reason)),
                ),
            )
        val rawLegacyOnly = SessionSnapshot(
            SessionKey("soda", ProviderId.ACP, conversation.id),
            nativeExt = buildJsonObject {
                put("executionId", "exec-one")
                put("acpSteerReceipts", buildJsonObject {
                    put(txn, buildJsonObject { put("executionId", "exec-one"); put("stopReason", "end_turn") })
                })
            },
        )
        assertEquals(SupplementDelivery.UNCONFIRMED, row().supplementDelivery)
        delivery.reconcileAgyAcp(rawLegacyOnly, conversation)
        delivery.reconcileAgyAcp(receipt("other", "end_turn"), conversation)
        delivery.reconcileAgyAcp(receipt(txn, "end_turn", profile = "another"), conversation)
        delivery.reconcileAgyAcp(receipt(txn, "cancelled"), conversation)
        assertEquals(SupplementDelivery.UNCONFIRMED, row().supplementDelivery)
        delivery.reconcileAgyAcp(receipt(txn, "end_turn"), conversation)
        assertNull(row().supplementDelivery)
        // A response does not fabricate a conversation echo.
        assertEquals(MessageDeliveryFeedback.Accepted, row().deliveryFeedback)
    }

    @Test fun startupStaysThroughReceiptButYieldsToNativeRunAndFailure() {
        for (agent in listOf(AgentKind.AGY, AgentKind.CODEX, AgentKind.CLAUDE, AgentKind.DSH, AgentKind.OPENCODE)) {
            for (acp in if (agent == AgentKind.AGY) listOf(null, "agy") else listOf(null)) {
                val conversation = draft.copy(agent = agent, acpProvider = acp, id = "session")
                val delivery = NativeSendDelivery { it === route }
                val key = SessionKey("soda", conversation.toProviderId(), conversation.id)
                val prior = SessionSnapshot(key)
                delivery.stage(route, conversation, txn, "hello", emptyList())
                fun startup() = delivery.startupMessage(delivery.rows.value, conversation, conversation.id)
                assertEquals(MessageDeliveryFeedback.Pending, startup()?.deliveryFeedback)
                // A receipt-grace expiry cannot end a still-pending cold startup.
                delivery.clearStartup(txn)
                assertEquals(MessageDeliveryFeedback.Pending, startup()?.deliveryFeedback)
                // Native setup can run and return idle before the actual sendTurn.
                delivery.observeStartup(prior.copy(runState = RunState(RunPhase.STARTING)), conversation)
                delivery.observeStartup(prior, conversation)
                assertEquals(MessageDeliveryFeedback.Pending, startup()?.deliveryFeedback)
                delivery.markNativeSend(txn, key, prior)
                delivery.finish(txn, MessageDeliveryFeedback.Accepted)
                assertEquals(MessageDeliveryFeedback.Accepted, startup()?.deliveryFeedback)
                delivery.observeStartup(prior.copy(runState = RunState(RunPhase.RUNNING, activeTurnId = "native")), conversation)
                assertNotNull(startup()) // render handoff remains until real UI run publication
                delivery.observeStartup(prior, conversation)
                assertNull(startup()) // completed or historical idle cannot remount the startup
            }
        }
        val feedback = NativeSendDelivery { it === route }
        feedback.stage(route, draft, txn, "hello", emptyList())
        assertNotNull(feedback.startupMessage(feedback.rows.value, draft, draft.id))
        feedback.finish(txn, MessageDeliveryFeedback.Unconfirmed)
        assertNull(feedback.startupMessage(feedback.rows.value, draft, draft.id))
    }

    @Test fun oldFailureDoesNotSuppressNewStartupAndNewFailureDoes() {
        val conversation = draft.copy(id = "native")
        val feedback = NativeSendDelivery { it === route }
        val prior = SessionSnapshot(SessionKey("soda", ProviderId.CODEX, conversation.id),
            runState = RunState(RunPhase.ERROR, error = "previous"))
        feedback.stage(route, conversation, txn, "new", emptyList())
        feedback.markNativeSend(txn, prior.key, prior)
        feedback.observeStartup(prior, conversation)
        assertNotNull(feedback.startupMessage(feedback.rows.value, conversation, conversation.id))
        feedback.observeStartup(prior.copy(runState = RunState(RunPhase.ERROR, error = "current")), conversation)
        assertNull(feedback.startupMessage(feedback.rows.value, conversation, conversation.id))
    }

    @Test fun startupPromotesExactlyAndDoesNotOutliveReceiptPresentation() {
        val feedback = NativeSendDelivery { it === route }
        feedback.stage(route, draft, txn, "hello", emptyList())
        assertEquals(txn, feedback.bind(txn, draft, "thread"))
        val native = draft.copy(id = "thread")
        feedback.finish(txn, MessageDeliveryFeedback.Echoed)
        assertEquals("thread", feedback.startupMessage(feedback.rows.value, native, native.id)?.conversationId)
        assertNull(feedback.startupMessage(feedback.rows.value, native.copy(agent = AgentKind.DSH), native.id))
        feedback.clearStartup(txn)
        assertNull(feedback.startupMessage(feedback.rows.value, native, native.id))
        feedback.stage(route, draft, "$txn-supplement", "more", emptyList(), isSupplement = true)
        assertNull(feedback.startupMessage(feedback.rows.value, draft, draft.id))
    }

    @Test fun nativeIdsUseTheOriginalIntentAndProviderFormat() {
        assertEquals(txn, nativeDeliveryId(ProviderId.CODEX, txn))
        assertEquals("d390fb74-d69f-4de0-932c-8912cc3105d4", nativeDeliveryId(ProviderId.CLAUDE, txn))
        assertTrue(nativeDeliveryId(ProviderId.OPENCODE, txn).matches(Regex("msg_[a-f0-9]{26}")))
    }

    @Test fun bundledRustOwnsExactTxnEchoAndLegacyOrNonReversibleIdsStayExplicit() {
        val empty = JsonObject(emptyMap())
        for ((provider, field) in listOf(
            ProviderId.AGY to "clientMessageId", ProviderId.CODEX to "clientUserMessageId",
            ProviderId.DSH to "requestId",
        )) {
            assertEquals(txn, nativeDeliveryId(provider, txn))
            assertEquals(empty, empty.withNativeDeliveryId(provider, txn, rustOwnedClientTxnId = txn))
            assertEquals(JsonPrimitive(txn), empty.withNativeDeliveryId(provider, txn)[field])
            assertEquals(JsonPrimitive(txn), empty.withNativeDeliveryId(provider, txn, rustOwnedClientTxnId = "other")[field])
        }
        for ((provider, field) in listOf(ProviderId.CLAUDE to "uuid", ProviderId.OPENCODE to "id")) {
            val native = nativeDeliveryId(provider, txn)
            assertEquals(empty, empty.withNativeDeliveryId(provider, native, rustOwnedClientTxnId = txn))
            assertEquals(JsonPrimitive(native), empty.withNativeDeliveryId(provider, native)[field])
            assertEquals(
                JsonPrimitive(native),
                empty.withNativeDeliveryId(provider, native, rustOwnedClientTxnId = "1798272000001-00000000-0000-4000-8000-000000000000")[field],
            )
        }
    }

    @Test fun restorationUsesOnlyConfirmedEchoForExactCurrentOwner() {
        var active = route
        val feedback = NativeSendDelivery { it === active }
        val source = draft.copy(agent = AgentKind.AGY, acpProvider = "agy", id = "old")
        val current = source.copy(id = "native")
        feedback.stage(route, source, txn, "hello", emptyList())
        feedback.bind(txn, source, current.id)
        assertFalse(feedback.hasConfirmedEcho(txn, current))
        feedback.finish(txn, MessageDeliveryFeedback.Unconfirmed)
        assertFalse(feedback.hasConfirmedEcho(txn, current))
        feedback.finish(txn, MessageDeliveryFeedback.Accepted)
        assertFalse(feedback.hasConfirmedEcho(txn, current))
        feedback.finish(txn, MessageDeliveryFeedback.Echoed)
        assertTrue(feedback.hasConfirmedEcho(txn, current))
        assertFalse(feedback.hasConfirmedEcho("other-txn", current))
        assertFalse(feedback.hasConfirmedEcho(txn, current.copy(id = "other-thread")))
        assertFalse(feedback.hasConfirmedEcho(txn, current.copy(acpProvider = "another-provider")))
        active = RustAgentChatBackend.Route("different", "local", "two")
        assertFalse(feedback.hasConfirmedEcho(txn, current))
        active = route
        assertTrue(feedback.hasConfirmedEcho(txn, current))
    }
}
