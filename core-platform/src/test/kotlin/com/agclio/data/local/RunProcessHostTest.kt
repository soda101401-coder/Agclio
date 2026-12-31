package com.agclio.data.local

import org.junit.Assert.*
import org.junit.Test

class RunProcessHostTest {
    private val record = RuntimeHostSession("request", "generation", "android", "Android", 42,
        RuntimeHostPhase.LOST, executionId = "same-native", kind = RuntimeHostKind.ANDROID_PTY,
        runOwned = true, runProfile = "profile")
    private val terminal = PersistedRuntimeExecution("same-native", RuntimeExecutionPhase.EXITED,
        revision = 3, exitCode = 7, transport = "pty-v1", cleanupConfirmed = true, leaseInactive = true)

    @Test fun exactNativeTerminalReceiptCanSettleLostService() {
        val recovered = RunProcessHost.settleLost(record, terminal)
        assertEquals(RuntimeHostPhase.NONZERO, recovered.phase)
        assertEquals(7, recovered.exitCode)
        assertNull(recovered.finishedAt)
        assertEquals(record.requestId, recovered.requestId)
        assertEquals(record.runProfile, recovered.runProfile)
        assertEquals(RuntimeHostPhase.CANCELLED, RunProcessHost.settleLost(record,
            terminal.copy(phase = RuntimeExecutionPhase.CANCELLED, exitCode = 143)).phase)
    }

    @Test fun incompleteOrOtherNativeOwnerNeverSettlesLostService() {
        assertEquals(record, RunProcessHost.settleLost(record, terminal.copy(id = "different-native")))
        assertEquals(record, RunProcessHost.settleLost(record, terminal.copy(leaseInactive = false)))
        assertEquals(record, RunProcessHost.settleLost(record, terminal.copy(cleanupConfirmed = false)))
        assertEquals(record, RunProcessHost.settleLost(record, terminal.copy(phase = RuntimeExecutionPhase.RUNNING)))
        assertEquals(record, RunProcessHost.settleLost(record, null))
    }
}
