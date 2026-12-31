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

    @Test
    fun bubbleMentionRejectsRemovedOrReusedIdentityAndUsesCurrentHandle() {
        val member = GroupMemberConfig("CODEX:x", AgentKind.CODEX, "x", "New name", "actual-handle", membershipId = "new-membership")
        val old = TeamDotThreadItem.DotBubble("old", "hello", 10L, groupMemberId = member.memberId, senderAgent = AgentKind.CODEX)
        assertNull(resolveDotBubbleMention(old, member))
        assertNull(resolveDotBubbleMention(old.copy(timestampMs = 99L, senderMembershipId = "previous-membership"), member))
        val current = old.copy(id = "new", timestampMs = 21L, senderMembershipId = "new-membership", senderName = "arbitrary")
        assertEquals("actual-handle", resolveDotBubbleMention(current, member))
        assertNull(resolveDotBubbleMention(current, null))
        assertNull(resolveDotBubbleMention(current.copy(senderAgent = AgentKind.AGY), member))
        assertNull(resolveDotBubbleMention(current.copy(groupMemberId = "some-other"), member))
    }
}
