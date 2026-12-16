package ai.antigem.data.agent

import org.junit.Assert.*
import org.junit.Test

class BackgroundChatTurnTest {
    @Test fun processLossNeverRestoresExecutionAuthority() {
        assertEquals(BackgroundTurnPhase.CHECK_STATUS, BackgroundTurnPhase.RETAINING.afterProcessLoss())
        for (phase in BackgroundTurnPhase.entries) {
            assertNotEquals(BackgroundTurnPhase.RETAINING, phase.afterProcessLoss())
        }
    }

    @Test fun oldOrStoppedReceiptCannotStopAnotherTurn() {
        val selected = BackgroundTurnReceipt("chat", "lease", "agent turn", BackgroundTurnPhase.RETAINING)
        assertTrue(selected.authorizes(selected))
        assertFalse(selected.authorizes(selected.copy(leaseId = "previous")))
        assertFalse(selected.authorizes(selected.copy(chat = "another thread")))
        assertFalse(selected.authorizes(selected.copy(owner = "another model or runtime")))
        assertFalse(selected.copy(phase = BackgroundTurnPhase.STOP_REQUESTED).authorizes(selected))
    }

    @Test fun bindingFingerprintPreservesFieldBoundaries() {
        assertNotEquals(BackgroundChatTurn.fingerprint("one:two", "three"),
            BackgroundChatTurn.fingerprint("one", "two:three"))
        assertNotEquals(BackgroundChatTurn.fingerprint("A", "project", "model"),
            BackgroundChatTurn.fingerprint("B", "project", "model"))
    }
}
