package com.agclio.data.run

import com.agclio.data.local.RunProcessHost
import com.agclio.data.local.RuntimeHostKind
import com.agclio.data.local.RuntimeHostPhase
import com.agclio.data.local.RuntimeHostSession
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class RunRecordsTest {
    @get:Rule val temp = TemporaryFolder()
    private val ticket = RunProcessHost.Ticket("generation", "attempt", "app:android", "android",
        RuntimeHostKind.ANDROID_PTY, "profile")
    private val row = RunEntry("tab", "Build", "make", "/project", null, RunStatus.UNKNOWN,
        owner = "scope", attemptId = "attempt", hostTicket = ticket)

    private fun receipt(phase: RuntimeHostPhase = RuntimeHostPhase.RUNNING, code: Int? = null) =
        RuntimeHostSession(ticket.requestId, ticket.generation, ticket.environment, "Android", 42,
            phase, executionId = "execution", exitCode = code, kind = ticket.kind, startedAt = 10,
            runOwned = true, runProfile = ticket.profile, finishedAt = if (phase.active) null else 20)

    @Test fun diskRecoveryNeverReplaysRunningOrConfusesConcurrentAttempts() {
        val path = java.io.File(temp.root, "runs.json")
        val store = RunRecords(path)
        val active = row.copy(status = RunStatus.RUNNING, executionId = "execution")
        val another = row.copy(id = "other", attemptId = "other-attempt", owner = "other-profile",
            hostTicket = null, status = RunStatus.SUCCEEDED, exitCode = 0, finishedAt = 30, resultSeen = true)
        store.write(listOf(active, another))
        val restored = RunRecords(path).read()
        assertEquals(listOf(active.copy(status = RunStatus.UNKNOWN), another), restored)
        assertNull(restored[0].session)
        assertEquals(ticket, restored[0].hostTicket)
        assertEquals("other-profile", restored[1].owner)
        assertTrue(restored[1].resultSeen)
        val finished = restored[0].projectReceipt(receipt(RuntimeHostPhase.EXITED, 0), null)
        store.write(listOf(finished, another))
        assertEquals(listOf(finished, another), RunRecords(path).read())
        assertFalse(path.readText().contains("servicePid"))
        assertFalse(path.readText().contains("outputTail"))
    }

    @Test fun onlyExactLiveOwnerRestoresRunning() {
        assertEquals(RunStatus.RUNNING, row.projectReceipt(receipt(), ticket.generation).status)
        assertEquals(RunStatus.UNKNOWN, row.projectReceipt(receipt(), "new generation").status)
        assertEquals(RunStatus.UNKNOWN, row.projectReceipt(receipt().copy(runOwned = false), ticket.generation).status)
        assertEquals(RunStatus.UNKNOWN, row.projectReceipt(receipt().copy(requestId = "other attempt"), ticket.generation).status)
        assertEquals(RunStatus.UNKNOWN, row.projectReceipt(receipt().copy(environment = "termux"), ticket.generation).status)
        assertEquals(RunStatus.UNKNOWN, row.projectReceipt(receipt().copy(runProfile = "another-profile"), ticket.generation).status)
        assertEquals(RunStatus.UNKNOWN, row.copy(executionId = "old execution").projectReceipt(receipt(), ticket.generation).status)
    }

    @Test fun confirmedExitRetainsRealTimeAndCodeWithoutLiveService() {
        val finished = row.projectReceipt(receipt(RuntimeHostPhase.NONZERO, 7), null)
        assertEquals(RunStatus.FAILED, finished.status)
        assertEquals(7, finished.exitCode)
        assertEquals(10L, finished.startedAt)
        assertEquals(20L, finished.finishedAt)
        assertEquals(RunStatus.SUCCEEDED, row.projectReceipt(receipt(RuntimeHostPhase.EXITED, 0), null).status)
        assertEquals(RunStatus.STOPPED, row.projectReceipt(receipt(RuntimeHostPhase.CANCELLED, 143), null).status)
    }

    @Test fun uncertainReceiptNeverInventsExitOrFinishTime() {
        val unknown = row.projectReceipt(receipt(RuntimeHostPhase.LOST, 0), null)
        assertEquals(RunStatus.UNKNOWN, unknown.status)
        assertNull(unknown.exitCode)
        assertNull(unknown.finishedAt)
        assertEquals(RunStatus.UNKNOWN, row.projectReceipt(receipt(RuntimeHostPhase.EXITED), null).status)
        assertEquals(RunStatus.UNKNOWN, row.copy(status = RunStatus.RUNNING).projectReceipt(null, null).status)
    }
}
