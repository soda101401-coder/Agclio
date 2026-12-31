package com.agclio.ui.team

import com.agclio.data.agent.team.DotNativeAssistantMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DotVoiceReplyProjectionTest {
    private fun item(id: String, text: String, publicItem: Boolean = false, answer: Boolean = false,
        streaming: Boolean = false, terminal: Boolean = false, profile: String = "profile",
        session: String = "session", turn: String = "turn", withdrawn: Boolean = false) =
        DotNativeAssistantMessage(session, turn, id, text, streaming, terminal, profile, "codex",
            withdrawn, publicItem, answer)

    private fun projection() = DotVoiceReplyProjection("profile").also { it.bindSession("session") }

    @Test fun confirmedPublicReplyArrivesBeforeTerminalWhileToolsCanStillRun() {
        val projection = projection()
        val progress = item("a", "我正在检查。", publicItem = true)
        assertNull(projection.observe(progress.copy(streaming = true), progress.text))
        assertEquals(progress.text, projection.observe(progress, progress.text))
        assertNull(projection.observe(progress, progress.text)) // native replay
        val final = item("b", "已完成。", terminal = true)
        assertNull(projection.observe(final, final.text)) // not a successful turn receipt yet
        assertEquals("我正在检查。\n已完成。", projection.complete(final.text))
    }

    @Test fun completedFinalAnswerPrecedingReceiptDoesNotPlayTwice() {
        val projection = projection()
        val first = item("answer", "处理完成。", answer = true)
        assertEquals(first.text, projection.observe(first, first.text))
        assertNull(projection.observe(first.copy(terminalReply = true), first.text))
        assertEquals(first.text, projection.complete(first.text))
    }

    @Test fun unknownSpeculativeAndForeignItemsNeverSpeak() {
        val projection = projection()
        val secret = item("internal", "not public")
        assertNull(projection.observe(secret, secret.text))
        assertNull(projection.observe(secret.copy(publicIntermediate = true, withdrawn = true), secret.text))
        assertNull(projection.observe(secret.copy(publicIntermediate = true, streaming = true), secret.text))
        assertNull(projection.observe(secret.copy(publicIntermediate = true, profile = "other"), secret.text))
        assertNull(projection.observe(secret.copy(publicIntermediate = true, sessionId = "other"), secret.text))
        assertEquals("first", projection.observe(item("first", "first", publicItem = true), "first"))
        assertNull(projection.observe(item("other", "foreign", publicItem = true, turn = "different"), "foreign"))
        assertNull(projection.observe(item("blank", "<thought>", publicItem = true), "")) // sanitizer withheld
        assertEquals("first\nfinal", projection.complete("first\n\nfinal"))
    }

    @Test fun keepsLegacyOutcomeUnchangedWithoutAnyConfirmedPublicItem() {
        val projection = projection()
        val final = item("final", "last", terminal = true)
        assertNull(projection.observe(final, final.text))
        assertEquals("first\nlast", projection.complete("first\nlast"))
    }
}
