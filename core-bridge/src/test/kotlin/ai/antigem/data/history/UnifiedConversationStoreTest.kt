package ai.antigem.data.history

import ai.antigem.data.remote.PromptExpansion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UnifiedConversationStoreTest {
    @Test
    fun hiddenHandoffBlockWrapsContextAndCollapsesInChatDisplay() {
        val handoff = UnifiedConversationStore.HandoffContext(
            threadId = "chat-42",
            title = "Cross-engine architecture",
            sourceAgent = "claude",
            context = "[Agclio cross-engine conversation handoff from claude to codex]",
        )
        val hidden = UnifiedConversationStore.formatHiddenHandoffBlock(handoff)
        assertNotNull(hidden)
        assertTrue(hidden!!.contains("cross-engine conversation handoff"))
        // Chat display collapses hidden blocks so the user sees only their own message.
        val combined = "$hidden\n\nContinue implementing the unit tests."
        assertEquals("Continue implementing the unit tests.", PromptExpansion.collapse(combined).trim())
    }

    @Test
    fun blankHandoffContextReturnsNull() {
        val empty = UnifiedConversationStore.HandoffContext(
            threadId = "chat-42",
            title = "Empty",
            sourceAgent = "claude",
            context = "   ",
        )
        assertNull(UnifiedConversationStore.formatHiddenHandoffBlock(empty))
    }
}
