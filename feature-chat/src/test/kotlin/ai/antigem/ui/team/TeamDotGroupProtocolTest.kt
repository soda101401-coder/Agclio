package ai.antigem.ui.team

import ai.antigem.domain.model.AgentKind
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TeamDotGroupProtocolTest {
    private val active = GroupMemberConfig("active", AgentKind.CODEX, "model", "Active", "active", activityLevel = MemberActivityLevel.CHATTY)
    private val lurker = GroupMemberConfig("quiet", AgentKind.CODEX, "model", "Quiet", "quiet", activityLevel = MemberActivityLevel.LURKER)
    private val alwaysSpeak = object : Random() {
        override fun nextBits(bitCount: Int): Int = 0
    }

    @Test
    fun implicitChoicesRespectMemberActivityAndNeverInviteTheSameMemberTwice() {
        assertNull(TeamDotGroupProtocol.selectAutonomousOwner("hello", listOf(lurker), null))
        assertEquals(active, TeamDotGroupProtocol.selectAutonomousOwner("hello", listOf(lurker, active), null))
        assertEquals(active, TeamDotGroupProtocol.pickAutonomousFollowUp(0, listOf(lurker, active), emptySet(), null, alwaysSpeak))
        assertNull(TeamDotGroupProtocol.pickAutonomousFollowUp(0, listOf(lurker, active), setOf(active.memberId), null, alwaysSpeak))
        assertNull(TeamDotGroupProtocol.pickAutonomousFollowUp(2, listOf(active), emptySet(), null, alwaysSpeak))
    }

    @Test
    fun streamingKeepsQuoteAndStopMarkersOutOfTheBubble() {
        for (marker in listOf("[reply:#m1]", "[reply:m1]", "[PASS]", "[DONE]", "[SKIP]", "[STOP]")) {
            for (end in 1..marker.length) {
                assertEquals("", TeamDotGroupProtocol.sanitizeStreamingText(marker.take(end)))
            }
        }
        assertEquals("Reply", TeamDotGroupProtocol.sanitizeStreamingText("[reply:#m1] Reply [PASS]"))
    }

    @Test
    fun finalReplyResolvesRealQuotesAndCanChooseSilence() {
        val quoted = TeamDotReplyRef("message", "Soda", "Earlier")
        val refs = mapOf("m1" to quoted)
        val reply = TeamDotGroupProtocol.parseFinalReply("[reply:#m1] Reply [DONE]", true, refs)
        assertEquals("Reply", reply.visibleText)
        assertEquals(quoted, reply.replyTo)
        assertTrue(reply.stopRelay)
        assertFalse(reply.silent)

        val pass = TeamDotGroupProtocol.parseFinalReply("[PASS]", true, refs)
        assertTrue(pass.silent)
        assertEquals("", pass.visibleText)
        assertFalse(pass.stopRelay)
        val stop = TeamDotGroupProtocol.parseFinalReply("[STOP]", true, refs)
        assertTrue(stop.silent)
        assertTrue(stop.stopRelay)
        val last = TeamDotGroupProtocol.parseFinalReply("Final point [STOP]", true, refs)
        assertEquals("Final point", last.visibleText)
        assertTrue(last.stopRelay)
        assertNull(TeamDotGroupProtocol.parseFinalReply("[reply:#unknown] Reply", true, refs).replyTo)
    }

    @Test
    fun quickBroadcastAndPeerSelectionCoverActiveMembersWithoutLurkers() {
        assertTrue(TeamDotGroupProtocol.isQuickBroadcastPrompt("在吗", hasAttachments = false))
        assertTrue(TeamDotGroupProtocol.isQuickBroadcastPrompt("hello!", hasAttachments = false))
        assertFalse(TeamDotGroupProtocol.isQuickBroadcastPrompt("在吗", hasAttachments = true))
        assertFalse(TeamDotGroupProtocol.isQuickBroadcastPrompt("帮我分析一下这个架构方案", hasAttachments = false))

        val moderate = GroupMemberConfig("mod", AgentKind.CLAUDE, "model", "Mod", "mod", activityLevel = MemberActivityLevel.MODERATE)
        val peers = TeamDotGroupProtocol.selectAutonomousPeers(
            members = listOf(lurker, moderate, active),
            excludeIds = emptySet(),
            limit = 4,
        )
        assertEquals(listOf(active, moderate), peers)
        val prioritized = TeamDotGroupProtocol.selectAutonomousPeers(
            members = listOf(lurker, moderate, active),
            excludeIds = setOf(active.memberId),
            prioritized = listOf(lurker),
            limit = 4,
        )
        assertEquals(listOf(lurker, moderate), prioritized)
    }
}
