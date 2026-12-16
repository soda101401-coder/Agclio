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

    @Test fun aReplacementTransportCannotInheritTheFirstSendAfterUploads() {
        var connectionRevision = 9
        val capturedRevision = connectionRevision
        var uploadsFinished = false
        val send = AcpFirstSend { uploadsFinished && connectionRevision == capturedRevision }

        // Upload completion may arrive after a disconnect/reconnect. The old
        // send is cancelled rather than passed to the replacement transport.
        connectionRevision++
        uploadsFinished = true
        assertFalse(send.beginWire())
        assertFalse(send.confirmWire())
    }

    @Test fun noReceiptWithoutAnActualWireAttempt() {
        val send = AcpFirstSend { true }
        assertFalse(send.confirmWire())
        assertTrue(send.beginWire())
        assertTrue(send.confirmWire())
    }
}
