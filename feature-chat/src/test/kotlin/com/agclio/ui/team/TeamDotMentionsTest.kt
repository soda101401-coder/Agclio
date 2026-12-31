package com.agclio.ui.team

import com.agclio.domain.model.AgentKind
import org.junit.Assert.*
import org.junit.Test

class TeamDotMentionsTest {
    @Test
    fun savedVideoReviewerRemainsMentionableAlongsideDirector() {
        val members = buildVideoTeamPresetMembers(listOf(
            TeamDotModelOption(AgentKind.CODEX, "director", "Director"),
            TeamDotModelOption(AgentKind.AGY, "gemini-neon", "Gemini Neon (High)"),
        ))
        val reviewer = members.last()
        assertTrue(reviewer.isLurker)
        assertEquals(members, filterMentionMembers(members, ""))
        assertEquals(listOf(reviewer), filterMentionMembers(members, "外援"))
        assertEquals(listOf(reviewer), filterMentionMembers(members, "gemini-neon"))
        assertEquals("请@外援 ", applyMentionSelection("请@外", reviewer.mentionHandle))
        assertEquals("外", activeMentionQuery("请@外"))
        assertTrue(isMentionedInDraft("请@外援审阅", reviewer.mentionHandle))
    }

    @Test
    fun mentionTriggerRejectsEmailAndEscapedIdentifiersAndKeepsPunctuation() {
        assertNull(activeMentionQuery("mail@example"))
        assertNull(activeMentionQuery("@@外"))
        assertFalse(isMentionedInDraft("mail@example", "example"))
        assertFalse(isMentionedInDraft("请@director2", "director"))
        assertTrue(isMentionedInDraft("请@director，", "director"))
        assertEquals("@外援 ", applyMentionSelection("@", "外援"))
    }
}
