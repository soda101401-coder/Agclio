package com.agclio.data.local

import org.junit.Assert.*
import org.junit.Test

class TerminalTmuxCloseTest {
    @Test fun noIndexOrNameFallbackAndOneExactTargetOnly() {
        assertEquals("kill-window -t @41\n", terminalTmuxTarget("@41", "%7")!!.closeCommand())
        assertEquals("kill-pane -t %7\n", terminalTmuxTarget(null, "%7")!!.closeCommand())
        assertNull(terminalTmuxTarget(null, null))
        assertNull(terminalTmuxTarget("antigem:2", "%7"))
        assertNull(terminalTmuxTarget("@41; kill-window -t @22", "%7"))
    }

    @Test fun actualSameStreamTargetReceiptDoesNotConsumeOtherWindowOrPane() {
        val close = TerminalTmuxClose()
        val one = close.begin(terminalTmuxTarget("@41", "%7")!!)
        close.complete("%7")
        close.complete("@42")
        assertFalse(one.isCompleted)
        close.complete("@41")
        assertTrue(one.isCompleted)
        close.clear(one)
        val next = close.begin(terminalTmuxTarget("@42", "%8")!!)
        close.complete("@41")
        assertFalse(next.isCompleted)
        close.complete("@42")
        assertTrue(next.isCompleted)
        close.clear(next)
    }

    @Test fun serverRestartIdentityDiffersEvenIfWindowIdReused() {
        assertEquals("123:456", terminalServerIdentity("123", "456"))
        assertNotEquals(terminalServerIdentity("123", "456"), terminalServerIdentity("123", "789"))
        assertNull(terminalServerIdentity("123", null))
        assertNull(terminalServerIdentity("x", "456"))
    }
    @Test fun createReceiptRejectsUnrelatedAndAmbiguousOutput() {
        val row = "2|new|/work|%7|@41|123|456"
        assertEquals(row, terminalCreationReceipt("other|$row\nrequest-A|$row", "request-A"))
        assertNull(terminalCreationReceipt("request-B|$row", "request-A"))
        assertNull(terminalCreationReceipt("request-A|$row\nrequest-A|$row", "request-A"))
    }
}
