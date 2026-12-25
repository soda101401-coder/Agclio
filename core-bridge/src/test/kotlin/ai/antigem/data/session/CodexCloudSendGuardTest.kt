package ai.antigem.data.session

import ai.antigem.data.agent.ChatSessionStore
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CodexCloudSendGuardTest {
    @Test
    fun staleCloudDraftRejectsDefaultAndNamedEnvironmentBeforeStartingLocalHost() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val hostStarts = AtomicInteger(0)
        val store = ChatSessionStore()
        val backend = RustAgentChatBackend(
            provider = ProviderId.CODEX,
            client = AgclioSessionClient(baseUrlProvider = { error("Unexpected local network request") }),
            store = store,
            parentScope = scope,
            prepareChatHost = { hostStarts.incrementAndGet(); error("Unexpected local host start") },
        )
        try {
            for (cloudId in listOf("", "saved-environment")) {
                backend.startNewDraft()
                val draft = requireNotNull(store.currentConversation.value).copy(cloudProjectId = cloudId)
                store.currentConversation.value = draft
                for (explicit in listOf(null, draft.id)) {
                    var rejection: String? = null
                    assertFalse(backend.sendMessageWithAttachments("retain this text", emptyList(),
                        conversationId = explicit, onNotSent = { rejection = it },
                        onAccepted = { error("A cloud turn must not be accepted by the local backend") }))
                    assertNotNull(rejection)
                    assertTrue(rejection.orEmpty().contains("Codex Cloud"))
                    assertEquals(draft, store.currentConversation.value)
                    assertTrue(backend.isDraft(draft.id))
                }
                assertEquals(0, hostStarts.get())
                assertTrue(store.messages.value.isEmpty())
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun selectingLocalWorkspaceExplicitlyLeavesStaleCloudDraftWithoutReplacingDraft() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val store = ChatSessionStore()
        val backend = RustAgentChatBackend(
            provider = ProviderId.CODEX,
            client = AgclioSessionClient(baseUrlProvider = { error("Unexpected network request") }),
            store = store, parentScope = scope,
        )
        try {
            backend.startNewDraft()
            val draft = requireNotNull(store.currentConversation.value).copy(cloudProjectId = "old-cloud-id")
            store.currentConversation.value = draft
            assertFalse(backend.selectDraftWorkspace("replaced-draft", "/projects/local"))
            assertEquals("old-cloud-id", store.currentConversation.value?.cloudProjectId)
            assertTrue(backend.selectDraftWorkspace(draft.id, "/projects/local"))
            assertEquals(draft.id, store.currentConversation.value?.id)
            assertEquals("/projects/local", store.currentConversation.value?.workspaceUri)
            assertNull(store.currentConversation.value?.cloudProjectId)
        } finally {
            scope.cancel()
        }
    }
}
