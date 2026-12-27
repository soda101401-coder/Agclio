package ai.antigem.ui.team

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TeamDotGroupProtocolTest {
    @Test
    fun workGroupDoesNotInheritPureChatPersona() {
        val member = GroupMemberConfig("member", ai.antigem.domain.model.AgentKind.CODEX, "model", "Sol", "sol")
        val config = TeamDotConfig()
        val chat = buildDotGroupSystemHeader(config, member, "", GroupRoutingPolicy.ROUND_ROBIN, false)
        val work = buildDotGroupSystemHeader(config.copy(dotWorkProfile = DotWorkProfile.WORK), member, "", GroupRoutingPolicy.ROUND_ROBIN, false)
        assertTrue(chat.contains("isolated from workspace/coding sessions"))
        assertFalse(work.contains("isolated from workspace/coding sessions"))
        assertFalse(work.contains("personal IM companion"))
        assertFalse(work.contains("never mention tools"))
        assertTrue(work.contains("WORK"))
        assertTrue(work.contains("native tools"))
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
}
