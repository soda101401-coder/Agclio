package com.agclio.data.local

import org.junit.Assert.assertEquals
import org.junit.Test

class TerminalCommandStateTest {

    @Test
    fun parsesBelTerminatedRunningAndSuccess() {
        val events = mutableListOf<TerminalCommandState>()
        val parser = Osc133StateParser { events.add(it) }

        parser.feed("\u001B]133;C\u0007hello\n\u001B]133;D;0\u0007".toByteArray())

        assertEquals(
            listOf(
                TerminalCommandState(TerminalCommandPhase.RUNNING),
                TerminalCommandState(TerminalCommandPhase.SUCCEEDED, 0)
            ),
            events
        )
    }

    @Test
    fun parsesStTerminatedFailureAcrossChunkBoundaries() {
        val events = mutableListOf<TerminalCommandState>()
        val parser = Osc133StateParser { events.add(it) }

        val full = "output\u001B]133;C\u001B\\err\u001B]133;D;127\u001B\\prompt".toByteArray()
        for (b in full) {
            parser.feed(byteArrayOf(b))
        }

        assertEquals(
            listOf(
                TerminalCommandState(TerminalCommandPhase.RUNNING),
                TerminalCommandState(TerminalCommandPhase.FAILED, 127)
            ),
            events
        )
    }

    @Test
    fun promptStartClearsStaleRunningState() {
        val events = mutableListOf<TerminalCommandState>()
        val parser = Osc133StateParser { events.add(it) }

        parser.feed("\u001B]133;C\u0007\u001B]133;A\u0007".toByteArray())

        assertEquals(
            listOf(
                TerminalCommandState(TerminalCommandPhase.RUNNING),
                TerminalCommandState(TerminalCommandPhase.IDLE)
            ),
            events
        )
    }
}
