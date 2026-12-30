package com.agclio.data.adb

import org.junit.Assert.*
import org.junit.Test

class DisplayOwnerScreenStateTest {
    @Test fun liveOwnerWithActualUnlockedReceiptPasses() {
        var reads = 0
        verifyDisplayOwnerUnlocked({ true }) { reads++; true }
        assertEquals(1, reads)
    }

    @Test fun lockedUnknownAndDeadOwnerNeverAuthorize() {
        for (receipt in listOf(false, null)) {
            assertThrows(IllegalStateException::class.java) {
                verifyDisplayOwnerUnlocked({ true }) { receipt }
            }
        }
        var reads = 0
        assertThrows(IllegalStateException::class.java) {
            verifyDisplayOwnerUnlocked({ false }) { reads++; true }
        }
        assertEquals(0, reads)
    }

    @Test fun ownerLostDuringCallbackNeverAuthorizes() {
        var alive = true
        assertThrows(IllegalStateException::class.java) {
            verifyDisplayOwnerUnlocked({ alive }) { alive = false; true }
        }
    }
}
