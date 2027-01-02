package com.agclio.data.session

import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.Conversation
import com.agclio.domain.model.MessageDeliveryFeedback
import com.agclio.domain.model.SupplementDelivery
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlinx.serialization.json.*

class AgySupplementReceiptTest {
    private val key = SessionKey("default", ProviderId.AGY, "cascade")
    private val transaction = "1798272000000-d390fb74-d69f-4de0-932c-8912cc3105d4"
    private val route = RustAgentChatBackend.Route("default", "local", "one")
    private val conversation = Conversation(id = key.conversationId, agent = AgentKind.AGY)

    private fun snapshot(queued: String? = null, terminal: String? = null, complete: Boolean = true,
                         generation: Int = 9, epoch: Long = 1, profile: String = key.profile,
                         queueEpoch: Long = epoch, runtime: String = "app:linux"): SessionSnapshot =
        SessionSnapshot(
            key.copy(profile = profile),
            bridgeEpoch = epoch,
            canonicalMeta = SessionCanonicalMeta(
                runtimeId = runtime,
                ownerGeneration = generation.toString(),
                chatChrome = CanonicalChatChrome(
                    agyHubOwner = CanonicalAgyHubOwner(runtimeId = runtime, generation = generation.toString()),
                    agyQueuedClientIds = if (queueEpoch == epoch) listOfNotNull(queued) else null,
                ),
                terminalReceipt = terminal?.let {
                    CanonicalTerminalReceipt(
                        identity = "${runtime.length}:$runtime|${generation.toString().length}:$generation|0:|${it.length}:$it",
                        turnId = it,
                        phase = "COMPLETED",
                    )
                },
            ),
        )

    private fun accepted(): NativeSendDelivery = NativeSendDelivery { it === route }.also {
        it.stage(route, conversation, transaction, "supplement", emptyList(), isSupplement = true,
            agyOwner = snapshot().agySupplementOwner())
        it.finish(transaction, MessageDeliveryFeedback.Accepted)
    }

    private fun NativeSendDelivery.row() = messages(rows.value, conversation, conversation.id).single()

    @Test fun nativeAckWithoutEchoIsAcceptedButDeliveryRemainsUnconfirmed() {
        val feedback = accepted()
        assertEquals(MessageDeliveryFeedback.Accepted, feedback.row().deliveryFeedback)
        assertEquals(SupplementDelivery.UNCONFIRMED, feedback.row().supplementDelivery)
        feedback.reconcileAgy(snapshot(terminal = "previous"), conversation)
        assertEquals(SupplementDelivery.UNCONFIRMED, feedback.row().supplementDelivery)
        assertEquals(MessageDeliveryFeedback.Accepted, feedback.row().deliveryFeedback)
    }

    @Test fun exactPendingQueueCanAppearAndDisappearWithoutMakingUpATerminal() {
        val feedback = accepted()
        feedback.reconcileAgy(snapshot(queued = transaction, complete = false), conversation)
        assertEquals(SupplementDelivery.QUEUED, feedback.row().supplementDelivery)
        feedback.reconcileAgy(snapshot(terminal = "previous", complete = false), conversation)
        assertEquals(SupplementDelivery.UNCONFIRMED, feedback.row().supplementDelivery)
        feedback.reconcileAgy(snapshot(queued = transaction), conversation)
        assertEquals(SupplementDelivery.QUEUED, feedback.row().supplementDelivery)
        feedback.reconcileAgy(snapshot(), conversation)
        assertEquals(SupplementDelivery.UNCONFIRMED, feedback.row().supplementDelivery)
        assertEquals(MessageDeliveryFeedback.Accepted, feedback.row().deliveryFeedback)
        feedback.finish(transaction, MessageDeliveryFeedback.Echoed)
        feedback.reconcileAgy(snapshot(queued = transaction), conversation)
        assertEquals(MessageDeliveryFeedback.Echoed, feedback.row().deliveryFeedback)
        assertEquals(null, feedback.row().supplementDelivery)
    }

    @Test fun foreignIdentityRuntimeGenerationProfileAndEpochCannotClaimAQueue() {
        val feedback = accepted()
        for (wrong in listOf(snapshot(queued = "different"), snapshot(queued = transaction, generation = 10),
            snapshot(queued = transaction, profile = "different"), snapshot(queued = transaction, runtime = "app:other"), snapshot(queued = transaction, epoch = 2),
            snapshot(queued = transaction, queueEpoch = 0))) {
            feedback.reconcileAgy(wrong, conversation)
            assertEquals(SupplementDelivery.UNCONFIRMED, feedback.row().supplementDelivery)
        }
        feedback.reconcileAgy(snapshot(queued = transaction), conversation)
        assertEquals(SupplementDelivery.QUEUED, feedback.row().supplementDelivery)
        feedback.reconcileAgy(snapshot(queued = transaction, generation = 10), conversation)
        assertEquals(SupplementDelivery.UNCONFIRMED, feedback.row().supplementDelivery)
    }

    @Test fun sharedDeliveryRulesRemainForOtherProvidersAndOrdinaryPrompts() {
        for (kind in listOf(AgentKind.CODEX, AgentKind.CLAUDE, AgentKind.OPENCODE, AgentKind.DSH)) {
            val conv = conversation.copy(agent = kind)
            val feedback = NativeSendDelivery { it === route }
            feedback.stage(route, conv, transaction, "supplement", emptyList(), isSupplement = true)
            feedback.finish(transaction, MessageDeliveryFeedback.Accepted)
            assertEquals(SupplementDelivery.WAITING_FOR_AGENT, feedback.messages(feedback.rows.value, conv, conv.id).single().supplementDelivery)
        }
        val acp = conversation.copy(acpProvider = "fixture-acp")
        val routed = NativeSendDelivery { it === route }
        routed.stage(route, acp, transaction, "supplement", emptyList(), isSupplement = true)
        routed.finish(transaction, MessageDeliveryFeedback.Accepted)
        assertEquals(SupplementDelivery.WAITING_FOR_AGENT, routed.messages(routed.rows.value, acp, acp.id).single().supplementDelivery)

        val ordinary = NativeSendDelivery { it === route }
        ordinary.stage(route, conversation, transaction, "ordinary", emptyList())
        ordinary.finish(transaction, MessageDeliveryFeedback.Accepted)
        assertEquals(null, ordinary.row().supplementDelivery)
    }

    @Test fun canonicalQueueAndOwnerWinEvenWhenLegacyRawFieldsDisagree() {
        val original = snapshot(queued = transaction)
        val owner = original.agySupplementOwner()!!
        fun canonical(ids: List<String>?, hub: CanonicalAgyHubOwner? = CanonicalAgyHubOwner("app:linux", "9")) =
            original.copy(canonicalMeta = SessionCanonicalMeta(chatChrome = CanonicalChatChrome(
                agyQueuedClientIds = ids, agyHubOwner = hub)))
        assertEquals(SupplementDelivery.QUEUED, canonical(listOf(transaction)).agySupplementDelivery(owner, transaction))
        assertEquals(SupplementDelivery.UNCONFIRMED, canonical(emptyList()).agySupplementDelivery(owner, transaction))
        assertEquals(SupplementDelivery.UNCONFIRMED, canonical(null).agySupplementDelivery(owner, transaction))
        assertEquals(null, canonical(listOf(transaction), null).agySupplementOwner())
        assertEquals(SupplementDelivery.UNCONFIRMED,
            canonical(listOf(transaction), CanonicalAgyHubOwner("app:linux", "10")).agySupplementDelivery(owner, transaction))
    }
}
