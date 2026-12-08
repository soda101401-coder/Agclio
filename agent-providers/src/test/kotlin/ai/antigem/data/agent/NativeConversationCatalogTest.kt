package ai.antigem.data.agent

import ai.antigem.domain.model.Conversation
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test

class NativeConversationCatalogTest {
    @Test
    fun optimisticRowsKeepPriorityUntilNativeAcknowledgement() {
        val rows = MutableStateFlow<List<Conversation>>(emptyList())
        val store = ChatSessionStore()
        val running = mutableSetOf("draft", "native")
        val catalog = NativeConversationCatalog(rows, store, running, projectLocalRunning = true)
        val draft = Conversation(id = "draft", title = "local", updatedAt = 2)
        val native = Conversation(id = "native", updatedAt = 1)
        catalog.localRows[draft.id] = draft
        catalog.publish(listOf(draft.copy(title = "server"), native))
        assertEquals(listOf("draft", "native"), rows.value.map { it.id })
        assertEquals("local", rows.value.first().title)
        assertTrue(rows.value.all { it.isRunning })

        catalog.acknowledge(draft.copy(title = "confirmed"))
        assertFalse(catalog.localRows.containsKey("draft"))
        assertEquals("confirmed", rows.value.first().title)
        running.remove("draft")
        catalog.publish()
        assertFalse(rows.value.first().isRunning)
    }

    @Test
    fun preservesNativeOnlyRunningProjectionAndFocusedMetadataRules() {
        val rows = MutableStateFlow<List<Conversation>>(emptyList())
        val store = ChatSessionStore()
        val catalog = NativeConversationCatalog(rows, store, setOf("draft", "native"), projectLocalRunning = false)
        val draft = Conversation(id = "draft", updatedAt = 2)
        val native = Conversation(id = "native", updatedAt = 1)
        catalog.localRows[draft.id] = draft
        store.currentConversation.value = draft
        catalog.publish(listOf(native))
        assertFalse(rows.value.first().isRunning)
        assertTrue(rows.value.last().isRunning)
        assertFalse(catalog.archive("draft", true))
        assertFalse(store.currentConversation.value!!.archived)
        catalog.rename("draft", "renamed")
        assertEquals("renamed", store.currentConversation.value!!.title)
        catalog.update("draft", updateFocus = false) { it.copy(modelId = "new") }
        assertEquals("new", rows.value.first().modelId)
        assertEquals("", store.currentConversation.value!!.modelId)
        assertTrue(catalog.archive("native", true))
        assertTrue(rows.value.last().archived)
        assertFalse(store.currentConversation.value!!.archived)
    }
}
