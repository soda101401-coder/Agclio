package ai.antigem.data.automation

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class LocalProjectInspectionTest {
    private val scope = InspectionDraftScope("p", "linux@1", "3:4", "/opt/agclio/projects/demo", LOCAL_REVIEW)

    @Test fun localCheckCanNeverBecomeACliInvocation() {
        val task = inspectionTask(scope, "demo", 0, null, 100)
        assertFalse(task.enabled)
        assertTrue(task.manualPending)
        assertEquals("", task.prompt)
        assertTrue(runCatching { buildAutomationArgv(task.engine, "do anything") }.isFailure)
        assertTrue(task.matchesInspection(scope))
        assertFalse(task.matchesInspection(scope.copy(profileId = "alternate")))
        assertFalse(task.matchesInspection(scope.copy(runtimeIdentity = "linux@2")))
        assertFalse(task.matchesInspection(scope.copy(projectId = "3:5")))
        assertFalse(task.matchesInspection(scope.copy(guestProjectRoot = "/opt/agclio/projects/other")))
        assertFalse(task.matchesInspection(scope.copy(agentId = "codex")))
    }

    @Test fun repeatedManualCheckKeepsOneScheduleAndLedgerRecovers() {
        val scheduled = inspectionTask(scope, "demo", 60, null, 100)
        assertTrue(scheduled.enabled)
        assertFalse(scheduled.manualPending)
        val clicked = inspectionTask(scope, "demo", 0, scheduled, 200)
        assertEquals(scheduled.nextRunAtMs, clicked.nextRunAtMs)
        assertEquals(scheduled.id, clicked.id)
        val ledger = AutomationLedger(listOf(clicked)).claim(clicked, 200, "a")
        assertSame(ledger, ledger.claim(clicked, 200, "b"))
        assertTrue(runCatching { inspectionTask(scope, "demo", 60, ledger.tasks.single(), 201) }.isFailure)
        val state = ledger.recover(202)
        assertEquals(AutomationRunStatus.UNKNOWN, state.runs.single().status)
        assertFalse(state.tasks.single().enabled)
    }

    @Test fun conflictsRequireAllThreeMarkersAndNoContentIsKept() {
        val report = InspectionReport()
        report.inspect("src/simple.kt", "val literal = \"<<<<<<<\"\n<<<<<<< only".toByteArray())
        report.inspect("src/code.kt", "a\r\n<<<<<<< HEAD\r\nsensitive source\r\n=======\r\nb\r\n>>>>>>> theirs".toByteArray())
        assertEquals(2, report.checked)
        assertEquals(1, report.conflicts)
        assertTrue(report.summary(false).contains("src/code.kt:2"))
        assertFalse(report.summary(false).contains("sensitive source"))
        assertTrue(report.needsReview)
    }

    @Test fun binaryAndPartialResultsNeverClaimCleanCoverage() {
        val report = InspectionReport()
        report.inspect("code.py", byteArrayOf(0, 40))
        assertEquals(1, report.skipped)
        assertEquals(0, report.checked)
        assertTrue(report.needsReview)
        repeat(100) { report.inspect("secret\nname.rs", "<<<<<<< a\n=======\n>>>>>>> b".toByteArray()) }
        assertTrue(report.summary(true).length <= 1200)
        assertFalse(report.summary(true).contains("secret\nname"))
    }

    @Test fun runChecksScopeBeforeAndAfterReadingAndDoesNotSwallowStop() = runBlocking {
        val task = inspectionTask(scope, "demo", 60, null, 100)
        var current = scope
        var scanned = false
        val replaced = scope.copy(projectId = "3:5")
        assertEquals(AutomationRunStatus.BLOCKED, runInspection(task, false, { replaced }) {
            scanned = true
            InspectionReport()
        }.status)
        assertFalse(scanned)
        val stale = runInspection(task, false, { current }) {
            current = replaced
            InspectionReport().apply { inspect("private.kt", "<<<<<<< old\n=======\n>>>>>>> new".toByteArray()) }
        }
        assertEquals(AutomationRunStatus.BLOCKED, stale.status)
        assertFalse(stale.summary.contains("private.kt"))
        val stopped = runCatching { runInspection(task, false, { scope }) { throw CancellationException() } }
        assertTrue(stopped.exceptionOrNull() is CancellationException)
    }

    @Test fun reviewAdvancesScheduleWithoutFailureAndRespectsLineBoundary() = runBlocking {
        val task = inspectionTask(scope, "demo", 360, null, 100)
        val now = task.nextRunAtMs + 180_000
        val claimed = AutomationLedger(listOf(task)).claim(task, now, "tick")
        val result = runInspection(claimed.tasks.single(), false, { scope }) {
            InspectionReport().apply {
                inspect("exact.kt", "value\n".repeat(1000).toByteArray())
                assertFalse(needsReview)
                inspect("large.kt", "value\n".repeat(1001).toByteArray())
            }
        }
        assertEquals(AutomationRunStatus.REVIEW, result.status)
        val done = claimed.finish(LocalAutomationRun("tick", task.id, task.name, task.engine,
            now, now+10, 10, result.status, -1, result.summary))
        assertTrue(done.runs.single().summary.contains("large.kt"))
        assertEquals(now + 10 + 360 * 60_000L, done.tasks.single().nextRunAtMs)
        assertEquals(0, done.tasks.single().consecutiveFailures)
    }
}
