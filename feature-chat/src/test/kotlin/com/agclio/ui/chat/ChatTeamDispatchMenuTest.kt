package com.agclio.ui.chat

import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.Conversation
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatTeamDispatchMenuTest {
    @Test fun plusMenuAndAtMentionRetainTheSameLocalScope() {
        val local = Conversation(id = "thread", agent = AgentKind.CODEX)
        assertTrue(canUseChatTeamMention(local, readOnly = false, remote = false))
        assertFalse(canUseChatTeamMention(null, readOnly = false, remote = false))
        assertFalse(canUseChatTeamMention(local, readOnly = true, remote = false))
        assertFalse(canUseChatTeamMention(local.copy(cloudProjectId = "cloud"), readOnly = false, remote = false))
        assertFalse(canUseChatTeamMention(local, readOnly = false, remote = true))
    }
}
