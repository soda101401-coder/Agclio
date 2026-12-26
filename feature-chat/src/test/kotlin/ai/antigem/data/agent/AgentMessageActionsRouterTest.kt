package ai.antigem.data.agent

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.MessageRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentMessageActionsRouterTest {
    private class FakeActionsBackend(
        private val supportsRetry: Boolean = true,
        private val editOutcome: MessageEditOutcome = MessageEditOutcome.Unsupported,
    ) : AgentMessageActionsBackend {
        val promoted = mutableListOf<Pair<String, String>>()
        val deleted = mutableListOf<Pair<String, String>>()
        val retried = mutableListOf<Pair<String, String>>()

        override fun sendQueuedNow(conversation: Conversation, queuedMessageId: String) {
            promoted += conversation.id to queuedMessageId
        }

        override fun deleteQueued(conversation: Conversation, queuedMessageId: String) {
            deleted += conversation.id to queuedMessageId
        }

        override fun retryMessage(conversation: Conversation, target: ChatMessage): Boolean {
            if (!supportsRetry) return false
            retried += conversation.id to target.id
            return true
        }

        override fun editUserMessage(
            conversation: Conversation,
            target: ChatMessage,
            onOutcome: (MessageEditOutcome) -> Unit,
        ) {
            onOutcome(editOutcome)
        }
    }

    private fun message(conversationId: String, id: String = "m1") = ChatMessage(
        id = id,
        conversationId = conversationId,
        role = MessageRole.USER,
        content = "hello",
    )

    @Test
    fun routesNativeQueueRetryAndEditWithoutProviderBranches() {
        val codex = FakeActionsBackend(editOutcome = MessageEditOutcome.RestoredInPlace("edited codex"))
        val dsh = FakeActionsBackend(editOutcome = MessageEditOutcome.ForkedToConversation("fork-1", "edited dsh"))
        val claude = FakeActionsBackend(supportsRetry = false, editOutcome = MessageEditOutcome.Unsupported)
        val paseo = FakeActionsBackend(supportsRetry = false)
        val router = AgentMessageActionsRouter(
            nativeBackends = mapOf(
                AgentKind.CODEX to codex,
                AgentKind.DSH to dsh,
                AgentKind.CLAUDE to claude,
            ),
            paseoBackend = paseo,
        )

        val codexConv = Conversation(id = "c-codex", agent = AgentKind.CODEX)
        router.sendQueuedNow(codexConv, "q1")
        router.deleteQueued(codexConv, "q2")
        assertTrue(router.retryMessage(codexConv, message("c-codex", "a1")))
        assertEquals(listOf("c-codex" to "q1"), codex.promoted)
        assertEquals(listOf("c-codex" to "q2"), codex.deleted)
        assertEquals(listOf("c-codex" to "a1"), codex.retried)

        var codexOutcome: MessageEditOutcome? = null
        router.editUserMessage(codexConv, message("c-codex")) { codexOutcome = it }
        assertEquals(MessageEditOutcome.RestoredInPlace("edited codex"), codexOutcome)

        val dshConv = Conversation(id = "c-dsh", agent = AgentKind.DSH)
        var dshOutcome: MessageEditOutcome? = null
        router.editUserMessage(dshConv, message("c-dsh")) { dshOutcome = it }
        assertEquals(MessageEditOutcome.ForkedToConversation("fork-1", "edited dsh"), dshOutcome)

        val claudeConv = Conversation(id = "c-claude", agent = AgentKind.CLAUDE)
        assertFalse(router.retryMessage(claudeConv, message("c-claude", "a2")))
        var claudeOutcome: MessageEditOutcome? = null
        router.editUserMessage(claudeConv, message("c-claude")) { claudeOutcome = it }
        assertEquals(MessageEditOutcome.Unsupported, claudeOutcome)
    }

    @Test
    fun routesPaseoAndAcpByConversationOwner() {
        val codex = FakeActionsBackend()
        val paseo = FakeActionsBackend(supportsRetry = false)
        val router = AgentMessageActionsRouter(
            nativeBackends = mapOf(AgentKind.CODEX to codex),
            paseoBackend = paseo,
        )

        val paseoConv = Conversation(id = "c-paseo", agent = AgentKind.CODEX, paseo = true)
        router.sendQueuedNow(paseoConv, "pq1")
        router.deleteQueued(paseoConv, "pq2")
        assertEquals(listOf("c-paseo" to "pq1"), paseo.promoted)
        assertEquals(listOf("c-paseo" to "pq2"), paseo.deleted)
        assertTrue(codex.promoted.isEmpty())

        val acpConv = Conversation(id = "c-acp", agent = AgentKind.CODEX, acpProvider = "custom-acp")
        assertFalse(router.retryMessage(acpConv, message("c-acp")))
        var acpOutcome: MessageEditOutcome? = null
        router.editUserMessage(acpConv, message("c-acp")) { acpOutcome = it }
        assertEquals(MessageEditOutcome.Unsupported, acpOutcome)
    }
}
