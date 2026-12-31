package com.agclio.data.session

import com.agclio.data.remote.PromptExpansion
import com.agclio.domain.model.Conversation
import org.junit.Assert.*
import org.junit.Test

class ConversationTitlePresentationTest {
    private fun title(c: Conversation) = c.displayConversationTitle("新建聊天", "聊天")

    @Test fun catalogIdsAndGenericPlaceholdersAreLocalizedWithoutMutatingRawTitle() {
        val id = "ses_d369beef"
        val old = Conversation(id = id, sessionId = id, title = id)
        assertEquals("聊天", title(old))
        assertEquals(id, old.title)
        assertEquals("聊天", title(old.copy(title="Conversation")))
        assertEquals("新建聊天", title(old.copy(title="New Chat")))
        val manuallyNamed = old.copy(title = "OpenCode 调试")
        assertEquals("OpenCode 调试", title(manuallyNamed))
        assertEquals("真正的标题 UUID 6f00", title(old.copy(title="真正的标题 UUID 6f00")))
    }

    @Test fun voiceEnvelopeCannotLeakTranscriptAndPartialEnvelopeFallsBack() {
        val raw = "<realtime_delegation>\n<input>修复历史 &amp; 标题</input>\n<transcript_delta>secret internal</transcript_delta>\n</realtime_delegation>"
        val c = Conversation(id="voice", title=raw)
        assertEquals("修复历史 & 标题", PromptExpansion.cleanTitle(raw))
        assertEquals("修复历史 & 标题", title(c))
        assertEquals("聊天", title(c.copy(title = "<realtime_delegation>")))
        assertEquals("聊天", title(c.copy(title = "<realtime_delegation><input>partial")))
        assertEquals("聊天", title(c.copy(title = "<realtime_delegation><transcript_delta><input>secret</input></transcript_delta>")))
        assertEquals(raw, c.title)
    }
}
