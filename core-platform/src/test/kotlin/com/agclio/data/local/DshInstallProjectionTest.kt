package com.agclio.data.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DshInstallProjectionTest {
    private val runtime = "app:linux:debian"
    private val waiting = DshLocalRuntime.InstallProgress(runtime)

    @Test fun acceptedTaskShowsInstallingBeforeDaemonAcquiresLifecycleLock() {
        val old = DshLocalRuntime.Status(runtimeId = runtime, missingExecutable = true, error = "old error")
        val visible = projectDshInstallStatus(old, waiting)
        assertEquals(DshLocalRuntime.Phase.INSTALLING, visible.phase)
        assertEquals(runtime, visible.runtimeId)
        assertFalse(visible.missingExecutable)
        assertNull(visible.error)
    }

    @Test fun daemonObservationCannotReplaceActiveInstallOrItsRuntimeIdentity() {
        val running = DshLocalRuntime.Status(
            runtimeId = runtime, phase = DshLocalRuntime.Phase.RUNNING, installed = true,
            binaryPath = "/root/bin/dsh", baseUrl = "http://127.0.0.1:3080",
        )
        val active = projectDshInstallStatus(running, waiting.copy(stage = DshLocalRuntime.InstallStage.CACHE))
        assertEquals(DshLocalRuntime.Phase.INSTALLING, active.phase)
        assertTrue(active.installed)
        assertEquals(running.binaryPath, active.binaryPath)
        val foreign = running.copy(runtimeId = "app:linux:ubuntu")
        val visible = projectDshInstallStatus(foreign, waiting)
        assertEquals(runtime, visible.runtimeId)
        assertFalse(visible.installed)
        assertNull(visible.binaryPath)
        assertNull(visible.baseUrl)
    }

    @Test fun actualCompletionRestoresObservedDaemonAndDoesNotClaimInstallSuccess() {
        val failure = DshLocalRuntime.Status(runtimeId = runtime, phase = DshLocalRuntime.Phase.ERROR, error = "npm failed")
        assertSame(failure, projectDshInstallStatus(failure, waiting.copy(finished = true, error = "npm failed")))
        val installed = DshLocalRuntime.Status(runtimeId = runtime, installed = true, binaryPath = "/root/bin/dsh")
        assertSame(installed, projectDshInstallStatus(installed, waiting.copy(finished = true)))
        assertSame(installed, projectDshInstallStatus(installed, null))
    }
}
