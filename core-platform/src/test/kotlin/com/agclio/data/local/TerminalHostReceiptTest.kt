package com.agclio.data.local

import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class TerminalHostReceiptTest {
    private fun record(id: String, phase: RuntimeHostPhase, generation: String = "g") =
        RuntimeHostSession(id, generation, "test", "test", 1, phase)
    private fun snapshot(vararg sessions: RuntimeHostSession, generation: String = "g") =
        RuntimeHostSnapshot(generation, 1, true, false, sessions.size, sessions.toList())

    @Test fun stopAcceptedIsNotCompletionAndOmittedExactIdIsReadOnEvent() = runBlocking {
        val a = record("A", RuntimeHostPhase.STOPPING)
        val b = record("B", RuntimeHostPhase.EXITED)
        val aDone = record("A", RuntimeHostPhase.EXITED)
        var inspections = 0
        val result = awaitTerminalHostReceipt(flowOf(snapshot(a,b), snapshot(b)), "g", "A", 500,
            inspect = { inspections++; aDone }, accepts = { !it.phase.active })
        assertEquals(aDone, result)
        assertEquals(1, inspections)
        assertTrue(result.confirmedTerminalStop())
    }

    @Test fun foreignGenerationOrRequestNeverCompletesA() = runBlocking {
        val b = record("B", RuntimeHostPhase.EXITED)
        val result = awaitTerminalHostReceipt(flowOf(snapshot(b), snapshot(b, generation="new")), "g", "A", 500,
            inspect = { b }, accepts = { !it.phase.active })
        assertNull(result)
        assertFalse(record("A", RuntimeHostPhase.UNKNOWN).confirmedTerminalStop())
        assertFalse(record("A", RuntimeHostPhase.LOST).confirmedTerminalStop())
        assertFalse(record("A", RuntimeHostPhase.STOPPING).confirmedTerminalStop())
    }
}
