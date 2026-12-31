package com.agclio.ui.team

import org.junit.Assert.*
import org.junit.Test

class DotMessageReceiptLedgerTest {
    @Test fun rebootDoesNotNotifyTheSameDismissedOrViewedMessageAgain() {
        var disk = emptyList<String>()
        fun open() = DotMessageReceiptLedger({ disk }, { disk = it; true })
        val roomA = dotMessageNotificationTag("a", "same")
        val roomB = dotMessageNotificationTag("b", "same")
        val firstProcess = open()
        assertTrue(firstProcess.claim(roomA))
        assertFalse(firstProcess.claim(roomA))
        assertTrue(firstProcess.claim(roomB))
        val restarted = open()
        assertFalse(restarted.claim(roomA))
        assertFalse(restarted.claim(roomB))
        assertTrue(restarted.claim(dotMessageNotificationTag("a", "new")))
    }

    @Test fun receiptsAreBoundedAndNoAlertIsClaimedBeforeDurableWrite() {
        var disk = emptyList<String>()
        var canWrite = false
        val ledger = DotMessageReceiptLedger({ disk }, { if (canWrite) { disk = it; true } else false }, capacity = 2)
        assertFalse(ledger.claim("first"))
        assertTrue(disk.isEmpty())
        canWrite = true
        assertTrue(ledger.claim("first"))
        assertTrue(ledger.claim("second"))
        assertTrue(ledger.claim("third"))
        assertEquals(listOf("second", "third"), disk)
    }
    @Test fun historicalRowsAndForegroundReadRowsAreConsumedWithoutAnyLateAlert() {
        var disk = emptyList<String>()
        fun open() = DotMessageReceiptLedger({ disk }, { disk = it; true })
        val ledger = open()
        assertFalse(ledger.claimForDelivery("pre-existing", alreadyPublished = true, viewedAtArrival = false, viewingNow = false))
        assertFalse(ledger.claimForDelivery("read-live", alreadyPublished = false, viewedAtArrival = true, viewingNow = false))
        assertFalse(ledger.claimForDelivery("now-visible", alreadyPublished = false, viewedAtArrival = false, viewingNow = true))
        val restarted = open()
        for (old in listOf("pre-existing", "read-live", "now-visible")) {
            assertFalse(restarted.claimForDelivery(old, false, false, false))
        }
        assertTrue(restarted.claimForDelivery("new-background-message", false, false, false))
    }

}
