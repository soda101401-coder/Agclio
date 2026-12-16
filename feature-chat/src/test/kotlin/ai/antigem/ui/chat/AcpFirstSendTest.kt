package ai.antigem.ui.chat

import org.junit.Assert.*
import org.junit.Test

class AcpFirstSendTest {
    @Test fun aFirstClickIsCancelableUntilTheOneWireAttemptStarts() {
        val send = AcpFirstSend { true }
        assertTrue(send.cancel())
        assertFalse(send.beginWire())
        assertFalse(send.confirmWire())

        val next = AcpFirstSend { true }
        assertTrue(next.beginWire())
        assertFalse(next.beginWire())
        assertFalse(next.cancel())
        assertTrue(next.confirmWire())
        assertFalse(next.confirmWire())
    }

    @Test fun aChangedDestinationCanNeverGetThePendingPrompt() {
        var stillAtOrigin = true
        val send = AcpFirstSend { stillAtOrigin }
        stillAtOrigin = false
        assertFalse(send.beginWire())
        assertFalse(send.confirmWire())
        stillAtOrigin = true
        assertFalse(send.beginWire())
    }

    @Test fun noReceiptWithoutAnActualWireAttempt() {
        val send = AcpFirstSend { true }
        assertFalse(send.confirmWire())
        assertTrue(send.beginWire())
        assertTrue(send.confirmWire())
    }
}
