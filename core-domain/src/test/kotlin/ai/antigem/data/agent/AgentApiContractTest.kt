package ai.antigem.data.agent

import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.Conversation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentApiContractTest {
    @Test
    fun chatSessionStore_updatesReactiveSlotsIndependently() {
        val store = ChatSessionStore()
        assertTrue(store.conversations.value.isEmpty())
        assertNull(store.currentConversation.value)

        val conv = Conversation(id = "c-1", title = "Test")
        store.currentConversation.value = conv
        store.attachments.value = listOf(ChatAttachment(id = "a-1", name = "demo.txt", path = "/tmp/demo.txt"))

        assertEquals("c-1", store.currentConversation.value?.id)
        assertEquals(1, store.attachments.value.size)
    }

    @Test
    fun mergeAgentConversations_keepsLocalIdentityAndOrdersByUpdate() {
        val local = Conversation(id = "same", title = "Local", updatedAt = 10L)
        val remote = Conversation(id = "same", title = "Native", updatedAt = 30L)
        val newer = Conversation(id = "newer", title = "Newer", updatedAt = 20L)
        assertEquals(listOf(newer, local), mergeAgentConversations(listOf(local), listOf(remote, newer)))
        assertEquals(listOf(remote), mergeAgentConversations(emptyList(), listOf(remote)))
    }

    @Test
    fun catalogUpdatesPreserveOrderingAndUnchangedRows() {
        val first = Conversation(id = "first", title = "First", updatedAt = 10L)
        val second = Conversation(id = "second", title = "Second", updatedAt = 10L)
        val rows = listOf(first, second)
        assertSame(rows, rows.withUpdatedConversation("missing") { it.copy(title = "Ignored") })
        assertSame(rows, rows.withUpdatedConversation("first") { it.copy(title = "First") })
        val updated = rows.withUpdatedConversation("second") { it.copy(title = "Renamed") }
        assertSame(first, updated[0])
        assertEquals("Renamed", updated[1].title)
        assertEquals(listOf(first, second), mergeAgentConversations(listOf(first), listOf(second, first)))
    }

    @Test
    fun focusedUpdateDoesNotReplaceAnotherConversation() {
        val store = ChatSessionStore()
        val first = Conversation(id = "first", title = "First")
        val second = Conversation(id = "second", title = "Second")
        store.conversations.value = listOf(first, second)
        store.currentConversation.value = second
        store.conversations.updateConversationRow("first") { it.copy(archived = true) }
        store.currentConversation.updateFocusedConversation("first") { it.copy(archived = true) }
        assertTrue(store.conversations.value[0].archived)
        assertSame(second, store.currentConversation.value)
        store.currentConversation.updateFocusedConversation("second") { it.copy(title = "Updated") }
        assertEquals("Updated", store.currentConversation.value?.title)
    }

    @Test
    fun controlPlacementIsIndependentOfNativeScope() {
        val choice = AgentControlChoice("ask", "Ask")
        val global = AgentControl("review", "Review", "ask", listOf(choice), category = "review", scope = AgentControlScope.GLOBAL)
        assertEquals(AgentControlPlacement.SETTINGS, global.placement)
        assertTrue(!global.isChatControl)
        assertTrue(global.copy(placement = AgentControlPlacement.QUICK).isChatControl)
        val unknown = AgentControl("new-option", "Native option", null, listOf(choice))
        assertEquals(AgentControlPlacement.MORE, unknown.placement)
        assertTrue(unknown.isChatControl)
        assertTrue(!unknown.copy(choices = emptyList()).isChatControl)
    }

    @Test
    fun quotaProjectionPrefersFreshNativeBucketsAndKeepsGroupIdentity() {
        val summary = AgentQuotaGroup("fallback", listOf(AgentQuotaWindow("5h", 0.8f, null)))
        val bucket = AgentNativeQuotaBucket("native", "a", "5h", 0.4f, null, null, 30L, false)
        val status = AgentQuotaStatus(groups = listOf(summary), nativeBuckets = listOf(bucket),
            observedAtMs = 1000L)
        assertEquals(listOf(AgentQuotaGroup("native", listOf(AgentQuotaWindow("5h", 0.4f, null)))), status.displayGroups(2000L))
        assertTrue(status.displayGroups(31_000L).isEmpty())
        assertTrue(status.displayGroups(301_001L).isEmpty())
        assertTrue(status.copy(nativeBuckets = emptyList()).displayGroups(2000L).isEmpty())
        assertEquals(listOf(summary), AgentQuotaStatus(groups = listOf(summary)).displayGroups(2000L))
    }

    @Test
    fun agentUiHooks_noOpDoesNotThrow() {
        val hooks = AgentUiHooks.NoOp
        hooks.onChatFocusChanged("c-1")
        hooks.onErrorMessage("ignored")
    }
}
