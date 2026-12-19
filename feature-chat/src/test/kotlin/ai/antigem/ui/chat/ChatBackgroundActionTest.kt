package ai.antigem.ui.chat

import ai.antigem.data.agent.BackgroundTurnPhase
import ai.antigem.data.agent.BackgroundTurnReceipt
import ai.antigem.data.agent.LiveBackgroundTurn
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ChatBackgroundActionTest {
    private fun turn(id: String) = LiveBackgroundTurn(id, isActive = { true }, requestStop = { true })
    private fun receipt(phase: BackgroundTurnPhase) = BackgroundTurnReceipt("chat", "lease", "original", phase)

    @Test fun ordinarySendNeverAddsInviteAndMenuNeedsNativeEvidence() {
        assertFalse(backgroundReceiptVisible(null, dismissed = false))
        assertFalse(backgroundRetentionOffered(null, receipt = null))
        assertTrue(backgroundRetentionOffered(turn("original"), receipt = null))
        assertFalse(backgroundRetentionOffered(turn("original"), receipt(BackgroundTurnPhase.RETAINING)))
        assertFalse(backgroundRetentionOffered(turn("original"), receipt(BackgroundTurnPhase.WINDOW_ELAPSED)))
        assertTrue(backgroundRetentionOffered(turn("next"), receipt(BackgroundTurnPhase.WINDOW_ELAPSED)))
    }

    @Test fun stopAvailableOnlyForRecordedLeaseAndResultCanDismiss() {
        val running = receipt(BackgroundTurnPhase.RETAINING)
        val ended = receipt(BackgroundTurnPhase.ENDED)
        assertTrue(backgroundReceiptVisible(running, dismissed = false))
        assertTrue(backgroundReceiptCanStop(running))
        assertFalse(backgroundReceiptCanStop(null))
        assertFalse(backgroundReceiptCanStop(ended))
        assertFalse(backgroundReceiptVisible(ended, dismissed = true))
    }

    @Test fun missingReadbackInvalidatesOnlyAnOngoingNativeObservation() {
        for (phase in BackgroundTurnPhase.entries) {
            val expected = when (phase) {
                BackgroundTurnPhase.NATIVE_RUNNING, BackgroundTurnPhase.NATIVE_WAITING -> BackgroundTurnPhase.CHECK_STATUS
                else -> phase
            }
            assertEquals(expected, backgroundReceiptDisplayPhase(phase, readbackUnavailable = true))
            assertEquals(phase, backgroundReceiptDisplayPhase(phase, readbackUnavailable = false))
        }
    }

    @Test fun lateClickNeverClaimsUnknownOrReplacementTurn() = runBlocking {
        val original = turn("original")
        var retained = 0
        suspend fun attempt(fresh: LiveBackgroundTurn?, focused: Boolean = true): Boolean =
            retainOriginalBackgroundTurn(original, { focused }, { fresh }) { retained++; true }
        assertFalse(attempt(null))
        assertFalse(attempt(turn("replacement")))
        assertFalse(attempt(original, focused = false))
        assertEquals(0, retained)
        assertTrue(attempt(original))
        assertEquals(1, retained)
    }
}
