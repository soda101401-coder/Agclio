package ai.antigem.ui.chat

import ai.antigem.domain.model.Conversation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChatConversationBackStackTest {
    @Test
    fun skipsDeletedEntriesAndPreservesCaseInsensitiveHistory() {
        val stack = mutableListOf("older", "PREVIOUS", "deleted")
        val conversations = listOf(Conversation(id = "previous"), Conversation(id = "older"))
        assertEquals(1, conversationBackTargetIndex(stack, conversations))
        assertEquals(listOf("older", "PREVIOUS", "deleted"), stack)
        assertEquals("PREVIOUS", popConversationBackStack(stack, conversations))
        assertEquals(listOf("older"), stack)
        assertEquals("older", popConversationBackStack(stack, conversations))
        assertEquals(emptyList<String>(), stack)
    }

    @Test
    fun emptyConversationListKeepsLoadingFallback() {
        val stack = mutableListOf("older", "latest")
        assertEquals(1, conversationBackTargetIndex(stack, emptyList()))
        assertEquals("latest", popConversationBackStack(stack, emptyList()))
        assertEquals(listOf("older"), stack)
    }

    @Test
    fun exhaustsDeletedEntriesWithoutSelectingAnUnknownConversation() {
        val stack = mutableListOf("removed1", "removed2")
        val conversations = listOf(Conversation(id = "other"))
        assertEquals(-1, conversationBackTargetIndex(stack, conversations))
        assertEquals(listOf("removed1", "removed2"), stack)
        assertNull(popConversationBackStack(stack, conversations))
        assertEquals(emptyList<String>(), stack)
        assertEquals(-1, conversationBackTargetIndex(stack, emptyList()))
        assertNull(popConversationBackStack(stack, emptyList()))
    }
}
