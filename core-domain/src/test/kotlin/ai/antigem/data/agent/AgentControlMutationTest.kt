package ai.antigem.data.agent

import ai.antigem.domain.model.ChatAttachment
import java.util.UUID
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.*
import org.junit.Test

class AgentControlMutationTest {
    private val owner = Any()
    private val binding = AgentControlBinding(owner, AgentControlScope.SESSION, "app", "native", "workspace", "model")
    private fun request(
        id: Long, choice: String, target: AgentControlBinding = binding,
        category: AgentControlCategory = AgentControlCategory.PERMISSION,
    ) = AgentControlRequest(target, "native-permission", choice, category, UUID(0, id))

    @Test fun lateRejectForTheSameChoiceCannotCompleteItsReplacement() {
        val first = request(1, "safe")
        val second = request(2, "safe")
        val initially = AgentControlMutation.begin(first)
        val rejected = initially.complete(first, AgentControlWriteState.Rejected("denied"))
        val replacement = rejected.select(second)
        assertEquals(second, replacement.inFlight)
        assertSame(replacement, replacement.complete(first, AgentControlWriteState.Rejected("late")))
        assertEquals(second, replacement.inFlight)
    }

    @Test fun unconfirmedInFlightWriteKeepsTheNewerIntentEvenWhenItReturnsToTheSameChoice() {
        val first = request(1, "a")
        val reverse = request(3, "a")
        val pending = AgentControlMutation.begin(first).select(request(2, "b")).select(reverse)
        assertEquals(first, pending.inFlight)
        assertEquals("a", pending.target)
        val next = pending.complete(first, AgentControlWriteState.AwaitingNative)
        assertEquals(reverse, next.inFlight)
        assertSame(next, next.complete(first, AgentControlWriteState.Rejected("duplicate callback")))
        val final = next.complete(reverse, AgentControlWriteState.Accepted)
        assertNull(final.inFlight)
        assertNull(final.observe("a"))
    }

    @Test fun writesAndObservationsCannotCrossRealOwnerSessionScopeOrWorkspace() {
        val original = request(1, "a")
        val active = AgentControlMutation.begin(original)
        val rebound = listOf(
            binding.copy(owner = Any()),
            binding.copy(conversationId = "another-chat"),
            binding.copy(sessionId = "replacement-session"),
            binding.copy(workspaceId = "another-project"),
            binding.copy(modelId = "another-model"),
            binding.copy(scope = AgentControlScope.GLOBAL),
        )
        rebound.forEach { newBinding ->
            val foreign = request(2, "b", newBinding)
            assertSame(active, active.select(foreign))
            assertSame(active, active.complete(foreign, AgentControlWriteState.Accepted))
            assertNull(active.observe("a", binding = newBinding))
        }
        assertEquals(AgentControlScope.SESSION, active.securityScope)
        assertNull(AgentControlMutation.begin(request(3, "a", category = AgentControlCategory.MODE)).securityScope)
    }

    @Test fun statusNeverOverwritesTheObservedSelection() {
        val requested = request(1, "next")
        val active = AgentControlMutation.begin(requested)
        assertSame(active, active.observe("next")) // the actual command callback has not arrived
        val accepted = active.complete(requested, AgentControlWriteState.Accepted)
        assertEquals(AgentControlWriteState.Accepted, accepted.transition.state)
        assertSame(accepted, accepted.observe("old"))
        assertNull(accepted.observe("different", authoritativeAfterAcceptance = true))
        assertNull(accepted.observe(null, stillOffered = false))
        assertEquals(request(2, "next"), accepted.select(request(2, "next")).inFlight)
        val options = listOf(AgentControlChoice("old", "Old"), AgentControlChoice("next", "Next"))
        val control = AgentControl("mode", "Mode", "old", options,
            quickChoiceIds = setOf("old"), transition = accepted.transition)
        assertEquals("old", control.selectedId)
        assertEquals(listOf("old", "next"), control.composerChoices().map { it.id })
    }

    @Test fun draftAndNextTurnPreparationAreNotNativeObservation() {
        val draft = binding.copy(conversationId = "", sessionId = null)
        val operation = request(1, "quick", draft)
        val active = AgentControlMutation.begin(operation)
        val prepared = active.complete(operation, AgentControlWriteState.PreparedForNextTurn)
        assertNull(prepared.inFlight)
        assertEquals(AgentControlTransition("quick", AgentControlWriteState.PreparedForNextTurn), prepared.transition)
        assertSame(prepared, prepared.observe(null, authoritativeAfterAcceptance = true))
        assertNull(prepared.observe("quick"))
        assertNull(prepared.observe("quick", binding = binding))
        val rejected = active.complete(operation, AgentControlWriteState.Rejected("unsupported"))
        assertEquals(AgentControlWriteState.Rejected("unsupported"), rejected.transition.state)
        assertSame(rejected, rejected.observe("quick"))
    }

    @Test fun returningToTheInFlightChoiceDoesNotDuplicateAnAcknowledgedWrite() {
        val first = AgentControlRequest(binding, "option", "a")
        val last = first.copy(operationId = java.util.UUID.randomUUID())
        val queued = AgentControlMutation.begin(first)
            .select(first.copy(choiceId = "b", operationId = java.util.UUID.randomUUID())).select(last)
        val accepted = queued.complete(first, AgentControlWriteState.Accepted)
        assertEquals(last.operationId, accepted.request.operationId)
        assertNull(accepted.inFlight)
        assertEquals(last, queued.complete(first, AgentControlWriteState.Rejected()).inFlight)
    }

    @Test fun emptyNativeReplyFinishesTheAttemptButDoesNotForbidAnExplicitRetry() {
        val first = AgentControlRequest(binding, "new-option", "target")
        val missing = AgentControlMutation.begin(first).complete(first, AgentControlWriteState.AwaitingNative)
        assertEquals(AgentControlWriteState.Unconfirmed, missing.transition.state)
        assertNull(missing.inFlight)
        assertSame(missing, missing.observe("old"))
        val retry = first.copy(operationId = java.util.UUID.randomUUID())
        assertEquals(retry, missing.select(retry).inFlight)
        assertNull(missing.observe("target"))
    }

    @Test fun routedAdapterAcceptsAdvertisedUnknownControlWithoutAFalseAck() {
        val option = AgentControl("vendor/future-option", "Future", null, listOf(AgentControlChoice("hybrid/2", "Hybrid")))
        var activeOwner = binding
        var routed: List<String>? = null
        val adapter = object : AgentChatControlBackend {
            override fun controls(conversationId: String) = AgentChatControls(conversationId, connection = AgentConnection.READY, modelId = "model", options = listOf(option))
            override fun controlBinding(conversationId: String, option: AgentControl) = activeOwner
            override fun connect(conversationId: String) = error("must not connect to read a binding")
            override fun sendPrompt(conversationId: String, content: String, attachments: List<ChatAttachment>) = false
            override fun selectModel(conversationId: String, modelId: String) = Unit
            override fun selectOption(conversationId: String, optionId: String, choiceId: String) {
                routed = listOf(conversationId, optionId, choiceId)
            }
            override fun answerApproval(conversationId: String, requestId: String, choiceId: String?) = Unit
        }
        val write = AgentControlRequest(binding, option.id, option.choices.single().id)
        adapter.selectOption(write.copy(choiceId = "not-offered")) { assertEquals(AgentControlWriteState.Rejected(), it) }
        assertNull(routed)
        adapter.selectOption(write) { assertEquals(AgentControlWriteState.AwaitingNative, it) }
        assertEquals(listOf("app", "vendor/future-option", "hybrid/2"), routed)
        routed = null
        activeOwner = binding.copy(owner = Any())
        adapter.selectOption(write) { assertEquals(AgentControlWriteState.Rejected(), it) }
        assertNull(routed)
    }

    @Test fun typedNativeAdapterKeepsTheOriginalPairAndChecksOwnerBeforeWriting() {
        var write: List<String?> = emptyList()
        val adapter = object : AgentChatOptionsBackend {
            override fun observeChatOptions(modelId: String) = flowOf(emptyList<AgentControl>())
            override fun confirmedChatOptionsScope() = owner
            override fun selectChatOption(conversationId: String?, modelId: String, optionId: String, choiceId: String) {
                write = listOf(conversationId, modelId, optionId, choiceId)
            }
            override fun selectConfirmedChatOption(
                conversationId: String?, modelId: String, optionId: String, choiceId: String,
                onComplete: (Boolean) -> Unit,
            ) {
                selectChatOption(conversationId, modelId, optionId, choiceId)
                onComplete(true)
            }
        }
        val initial = request(1, "safe")
        adapter.selectConfirmedChatOption(initial.copy(binding = binding.copy(owner = Any()))) {
            assertEquals(AgentControlWriteState.Rejected(), it)
        }
        assertTrue(write.isEmpty())
        adapter.selectConfirmedChatOption(initial) { assertEquals(AgentControlWriteState.Accepted, it) }
        assertEquals(listOf("app", "model", "native-permission", "safe"), write)
    }
}
