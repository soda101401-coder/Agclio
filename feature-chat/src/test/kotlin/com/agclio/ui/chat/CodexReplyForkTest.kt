package com.agclio.ui.chat

import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.MessageRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CodexReplyForkTest {
    @Test fun usesSelectedNativeTurnWithoutGuessingFromMessageId() {
        val earlier = ChatMessage(id = "message-1", conversationId = "thread", role = MessageRole.ASSISTANT,
            content = "old reply", nativeTurnId = "native-turn-1")
        val later = earlier.copy(id = "message-2", nativeTurnId = "native-turn-2")
        assertEquals("native-turn-1", resolveCodexReplyForkTurnId(listOf(earlier, later), earlier.id))
        assertNull(resolveCodexReplyForkTurnId(listOf(earlier.copy(nativeTurnId = null)), earlier.id))
        assertNull(resolveCodexReplyForkTurnId(listOf(earlier.copy(isStreaming = true)), earlier.id))
        assertNull(resolveCodexReplyForkTurnId(listOf(earlier.copy(role = MessageRole.USER)), earlier.id))
    }
}
