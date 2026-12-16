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

    @Test fun durableReadbackAndStopCannotBecomeExecutionAuthorization() {
        val anchor = BackgroundReadback("a".repeat(64), "b".repeat(64))
        val old = BackgroundTurnReceipt("c".repeat(64), "6802975a-fbec-4bd7-81cd-b6f2fc0de616",
            "d".repeat(64), BackgroundTurnPhase.STOP_REQUESTED, anchor, true)
        assertEquals(old, BackgroundTurnReceipt.decode(old.encode()))
        assertTrue(old.canReadBack())
        val futureGeneration = LiveBackgroundTurn("e".repeat(64), { true }, { true }, readback = anchor)
        assertTrue(old.blocksRetain(futureGeneration))
        val revoked = old.copy(phase = BackgroundTurnPhase.REVOKED)
        assertEquals(revoked, BackgroundTurnReceipt.decode(revoked.encode()))
        assertTrue(revoked.copy(phase = BackgroundTurnPhase.NATIVE_RUNNING).blocksRetain(futureGeneration))
        val terminal = old.copy(phase = BackgroundTurnPhase.COMPLETED)
        assertFalse(terminal.canReadBack())
        assertTrue(terminal.blocksRetain(futureGeneration))
        val explicitNewTurn = LiveBackgroundTurn("f".repeat(64), { true }, { true },
            readback = anchor.copy(turn = "1".repeat(64)))
        assertFalse(terminal.blocksRetain(explicitNewTurn))
    }

    @Test fun anOldOrActiveReceiptCanOnlyReturnUnverifiedAfterProcessLoss() {
        val old = BackgroundTurnReceipt("a".repeat(64), "6802975a-fbec-4bd7-81cd-b6f2fc0de616",
            "c".repeat(64), BackgroundTurnPhase.RETAINING)
        val legacy = old.encode().split(':').take(4).joinToString(":")
        assertEquals(old.copy(phase = BackgroundTurnPhase.CHECK_STATUS), BackgroundTurnReceipt.decode(legacy))
        assertNull(BackgroundTurnReceipt.decode("remote:non-uuid:opaque:RETAINING"))
        assertEquals(BackgroundTurnPhase.CHECK_STATUS,
            BackgroundTurnReceipt.decode(old.copy(phase = BackgroundTurnPhase.NATIVE_RUNNING).encode())?.phase)
    }
}
