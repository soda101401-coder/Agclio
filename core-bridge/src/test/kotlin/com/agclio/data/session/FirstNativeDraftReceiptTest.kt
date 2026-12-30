package com.agclio.data.session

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

    @Test fun genuineActiveNativeTurnLetsAnotherIntentThroughWithoutSettlingFirstReceipt() {
        val receipt = FirstNativeDraftReceipt("first")
        assertEquals(FirstNativeDraftReceipt.Claim.IN_FLIGHT, receipt.claim("other", true))
        assertEquals(FirstNativeDraftReceipt.Claim.IN_FLIGHT, receipt.claim("first", true, true))
        assertEquals(FirstNativeDraftReceipt.Claim.IN_FLIGHT, receipt.claim("other", false, true))
        assertEquals(FirstNativeDraftReceipt.Claim.NEXT_TURN, receipt.claim("other", true, true))
        // The independent submit cannot settle or replay the first receipt.
        receipt.settle("other", accepted = true, definitivelyUnsent = false)
        assertEquals(FirstNativeDraftReceipt.Claim.IN_FLIGHT, receipt.claim("first", true, true))
        receipt.settle("first", accepted = false, definitivelyUnsent = false)
        assertEquals(FirstNativeDraftReceipt.Claim.UNCONFIRMED, receipt.claim("first", true))
        assertEquals(FirstNativeDraftReceipt.Claim.NEXT_TURN, receipt.claim("another", true))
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
