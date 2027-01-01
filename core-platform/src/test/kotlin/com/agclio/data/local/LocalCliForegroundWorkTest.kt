package com.agclio.data.local

import org.junit.Assert.*
import org.junit.Test

class LocalCliForegroundWorkTest {
    @Test fun finishedActivationDoesNotHoldForegroundWhileRealWorkDoes() {
        val pending = LocalCliJobs.JobState(kind = "update", running = false, exitCode = 0,
            activationPending = true, id = "verified-update")
        assertFalse(hasRunningCliOperations(listOf(pending)))
        assertTrue(pending.activationPending)
        assertTrue(hasRunningCliOperations(listOf(pending, pending.copy(running = true, kind = "install"))))
        assertFalse(hasRunningCliOperations(emptyList()))
    }
}
