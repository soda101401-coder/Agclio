package com.agclio.data.local

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalCliJobsRestoreTest {
    private val a = LocalCliJobs.JobState(kind = "install", id = "operation-a")
    private val b = LocalCliJobs.JobState(kind = "update", id = "operation-b", running = false,
        exitCode = 0, inventoryRevision = 2, executionVerified = true)

    @Test fun restoreCannotReplaceNewerTaskStartedAndCompletedDuringNativeRead() {
        // Read begins with no APP state or a previous terminal owner.
        assertFalse(canRestoreCliJob(null, b, a.id, false))
        val old = a.copy(running = false, inventoryRevision = 1)
        assertFalse(canRestoreCliJob(old, b, a.id, false))
    }

    @Test fun restoreCannotReplaceChangedSameOwnerProgressOrReviveCompletedTask() {
        val completed = a.copy(running = false, exitCode = 0)
        assertFalse(canRestoreCliJob(a, completed, a.id, false))
        assertFalse(canRestoreCliJob(completed, completed, a.id, true))
        assertFalse(canRestoreCliJob(a, a, a.id, true))
        assertFalse(canRestoreCliJob(b, b, a.id, false))
    }

    @Test fun restoreFillsEmptySlotsAndRefreshesUnchangedTerminalOwner() {
        assertTrue(canRestoreCliJob(null, null, a.id, false))
        assertTrue(canRestoreCliJob(null, null, a.id, true))
        assertTrue(canRestoreCliJob(b, b, b.id, false))
    }
}
