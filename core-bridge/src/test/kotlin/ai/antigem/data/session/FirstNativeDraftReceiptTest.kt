package ai.antigem.data.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FirstNativeDraftReceiptTest {
    @Test fun explicitUnsentAcknowledgementEnablesOnlyOneScopedRetry() {
        val receipt = FirstNativeDraftReceipt("first")
        assertEquals(FirstNativeDraftReceipt.Claim.IN_FLIGHT, receipt.claim("first", true))
        receipt.settle("first", accepted = false, definitivelyUnsent = true)
        assertEquals(FirstNativeDraftReceipt.Claim.SCOPE_CHANGED, receipt.claim("first", false))
        assertEquals(FirstNativeDraftReceipt.Claim.RETRY, receipt.claim("replacement", true))
        assertEquals(FirstNativeDraftReceipt.Claim.IN_FLIGHT, receipt.claim("replacement", true))
        receipt.settle("first", accepted = true, definitivelyUnsent = false)
        assertTrue(receipt.requiresOnlineResolution("replacement"))
        receipt.settle("replacement", accepted = true, definitivelyUnsent = false)
        assertFalse(receipt.requiresOnlineResolution("replacement"))
        assertEquals(FirstNativeDraftReceipt.Claim.NEXT_TURN, receipt.claim("later", true))
    }

    @Test fun unknownCannotReplayTheSameDurableEditorIntent() {
        val receipt = FirstNativeDraftReceipt("first")
        receipt.settle("first", accepted = false, definitivelyUnsent = false)
        assertEquals(FirstNativeDraftReceipt.Claim.UNCONFIRMED, receipt.claim("first", true))
        assertTrue(receipt.requiresOnlineResolution("first"))
        assertFalse(receipt.requiresOnlineResolution("different"))
        assertEquals(FirstNativeDraftReceipt.Claim.NEXT_TURN, receipt.claim("different", true))
        assertEquals(FirstNativeDraftReceipt.Claim.UNCONFIRMED, receipt.claim("first", true))
    }
}
