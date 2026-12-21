package ai.antigem.data.automation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class LocalAutomationSchedulerTest {

    @Test
    fun computeNextRunAtMs_intervalClampsMinimumFiveMinutes() {
        val now = 1_700_000_000_000L
        val task = LocalAutomationTask(
            name = "Ping",
            prompt = "echo ok",
            scheduleType = AutomationScheduleType.INTERVAL,
            intervalMinutes = 1,
            enabled = true
        )
        assertEquals(now + 5 * 60_000L, computeNextRunAtMs(task, now))
    }

    @Test
    fun computeNextRunAtMs_dailyRollsOverToNextDayWhenPassed() {
        val tz = TimeZone.getTimeZone("UTC")
        val cal = Calendar.getInstance(tz).apply {
            set(2026, Calendar.DECEMBER, 14, 10, 30, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val task = LocalAutomationTask(
            name = "Morning Digest",
            prompt = "summarize git log",
            scheduleType = AutomationScheduleType.DAILY,
            dailyHour = 9,
            dailyMinute = 0,
            enabled = true
        )
        val next = computeNextRunAtMs(task, cal.timeInMillis, tz)
        val expected = Calendar.getInstance(tz).apply {
            set(2026, Calendar.DECEMBER, 15, 9, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        assertEquals(expected, next)
    }

    @Test
    fun computeNextRunAtMs_onceReturnsZeroWhenExpiredOrDisabled() {
        val now = 1_700_000_000_000L
        val expired = LocalAutomationTask(
            name = "One-off",
            prompt = "ls",
            scheduleType = AutomationScheduleType.ONCE,
            onceAtMs = now - 1000L,
            enabled = true
        )
        assertEquals(0L, computeNextRunAtMs(expired, now))

        val disabled = expired.copy(onceAtMs = now + 60_000L, enabled = false)
        assertEquals(0L, computeNextRunAtMs(disabled, now))
    }

    @Test
    fun elapsedDisabledOneTimeTaskNeedsExplicitReschedule() {
        val now = 1_700_000_000_000L
        val expired = LocalAutomationTask(
            name = "One-off", prompt = "check", scheduleType = AutomationScheduleType.ONCE,
            onceAtMs = now, enabled = false
        )
        assertTrue(expired.requiresReschedule(now))
        assertFalse(expired.copy(onceAtMs = now + 1).requiresReschedule(now))
        assertFalse(expired.copy(enabled = true).requiresReschedule(now))
        assertFalse(expired.copy(scheduleType = AutomationScheduleType.DAILY).requiresReschedule(now))
        assertFalse(expired.copy(engine = AutomationEngine.INSPECTION).requiresReschedule(now))

        val next = expired.rescheduleOnce(now, 10)
        assertEquals(expired.copy(enabled = true, intervalMinutes = 10, onceAtMs = now + 600_000L), next)
        assertEquals(now + 600_000L, computeNextRunAtMs(next, now))
        assertTrue(runCatching { expired.rescheduleOnce(now, 0) }.isFailure)
    }

    @Test
    fun applyRunOutcome_tripsCircuitBreakerAfterThreeConsecutiveFailures() {
        val now = 1_700_000_000_000L
        var task = LocalAutomationTask(
            name = "Flaky Check",
            prompt = "check status",
            scheduleType = AutomationScheduleType.INTERVAL,
            intervalMinutes = 30,
            enabled = true
        )

        val (after1, tripped1) = applyRunOutcome(task, AutomationRunStatus.FAILED, now)
        assertFalse(tripped1)
        assertTrue(after1.enabled)
        assertEquals(1, after1.consecutiveFailures)

        val (after2, tripped2) = applyRunOutcome(after1, AutomationRunStatus.TIMEOUT, now + 60_000L)
        assertFalse(tripped2)
        assertTrue(after2.enabled)
        assertEquals(2, after2.consecutiveFailures)

        val (after3, tripped3) = applyRunOutcome(after2, AutomationRunStatus.FAILED, now + 120_000L)
        assertTrue(tripped3)
        assertFalse(after3.enabled)
        assertTrue(after3.pausedByCircuitBreaker)
        assertEquals(0L, after3.nextRunAtMs)
        assertEquals(3, after3.consecutiveFailures)
    }

    @Test
    fun applyRunOutcome_deferredDoesNotCountAsFailureAndRetriesInFifteenMinutes() {
        val now = 1_700_000_000_000L
        val task = LocalAutomationTask(
            name = "Wifi Sync",
            prompt = "sync repo",
            scheduleType = AutomationScheduleType.INTERVAL,
            intervalMinutes = 60,
            requireWifi = true,
            consecutiveFailures = 2,
            enabled = true
        )
        val (deferred, tripped) = applyRunOutcome(task, AutomationRunStatus.DEFERRED, now)
        assertFalse(tripped)
        assertTrue(deferred.enabled)
        assertEquals(2, deferred.consecutiveFailures)
        assertEquals(now + 15 * 60_000L, deferred.nextRunAtMs)
    }

    @Test
    fun buildAutomationArgv_mapsAllSupportedEngines() {
        assertEquals(listOf("codex", "exec", "--skip-git-repo-check", "hi"), buildAutomationArgv(AutomationEngine.CODEX, "hi"))
        assertEquals(listOf("claude", "-p", "hi"), buildAutomationArgv(AutomationEngine.CLAUDE, "hi"))
        assertEquals(listOf("opencode", "run", "hi"), buildAutomationArgv(AutomationEngine.OPENCODE, "hi"))
        assertEquals(listOf("dsh", "-p", "hi"), buildAutomationArgv(AutomationEngine.DSH, "hi"))
    }

    @Test
    fun onlyCurrentEnabledOccurrenceCanBeClaimed() {
        val task = LocalAutomationTask(name = "A", prompt = "check", nextRunAtMs = 100)
        val ledger = AutomationLedger(listOf(task))
        assertEquals(ledger, ledger.claim(task, 99, "early"))
        val claimed = ledger.claim(task, 100, "first")
        assertEquals("first", claimed.tasks.single().activeRun)
        assertEquals(claimed, claimed.claim(task, 100, "duplicate"))
        val edited = ledger.replace(task.copy(revision = 2))
        assertEquals(edited, edited.claim(task, 100, "stale"))
        val paused = ledger.replace(task.copy(enabled = false))
        assertEquals(paused, paused.claim(task, 100, "disabled"))
        assertEquals(AutomationLedger(), AutomationLedger().claim(task, 100, "deleted"))
    }

    @Test
    fun oldWakeCannotReplayFinishedRun() {
        val task = LocalAutomationTask(name = "A", prompt = "check", nextRunAtMs = 100)
        val ledger = AutomationLedger(listOf(task)).claim(task, 100, "first")
        val run = LocalAutomationRun("first", task.id, task.name, task.engine, 100, 105, 5,
            AutomationRunStatus.SUCCESS, 0, "ok")
        val done = ledger.finish(run)
        assertEquals(done, done.finish(run))
        assertEquals(done, done.claim(done.tasks.single(), 110, "old alarm"))
        assertEquals(1, done.runs.size)
    }

    @Test
    fun interruptedRunRequiresExplicitReviewAndDoesNotReplay() {
        val task = LocalAutomationTask(name = "A", prompt = "check", nextRunAtMs = 100)
        val claimed = AutomationLedger(listOf(task)).claim(task, 100, "first")
        val recovered = claimed.recover(130)
        assertFalse(recovered.tasks.single().enabled)
        assertEquals(AutomationRunStatus.UNKNOWN, recovered.runs.single().status)
        assertEquals(recovered, recovered.recover(140))
        assertEquals(recovered, recovered.claim(recovered.tasks.single(), 999, "retry"))
    }

    @Test
    fun oneTimeClaimCannotRepeatAndStopPausesFutureRuns() {
        val task = LocalAutomationTask(name = "Once", prompt = "check",
            scheduleType = AutomationScheduleType.ONCE, onceAtMs = 100, nextRunAtMs = 100)
        val active = AutomationLedger(listOf(task)).claim(task, 100, "once")
        assertEquals(0L, active.tasks.single().nextRunAtMs)
        val saved = active.finish(LocalAutomationRun("once", task.id, task.name, task.engine,
            100, 110, 10, AutomationRunStatus.SUCCESS, 0, "done"))
        assertFalse(saved.tasks.single().enabled)
        assertEquals(saved, saved.claim(saved.tasks.single(), 1010, "late"))
        for (status in listOf(AutomationRunStatus.BLOCKED, AutomationRunStatus.CANCELLED)) {
            val paused = applyRunOutcome(task.copy(scheduleType = AutomationScheduleType.INTERVAL), status, 110).first
            assertFalse(paused.enabled)
            assertEquals(0L, paused.nextRunAtMs)
        }
    }

    @Test
    fun dailyRecalculationUsesLocalClockAfterZoneChange() {
        val task = LocalAutomationTask(name = "Daily", prompt = "check",
            scheduleType = AutomationScheduleType.DAILY, dailyHour = 9)
        val now = 1_735_689_600_000L // 2025-01-01 00:00:00 UTC
        val utc = computeNextRunAtMs(task, now, TimeZone.getTimeZone("UTC"))
        val china = computeNextRunAtMs(task, now, TimeZone.getTimeZone("Asia/Shanghai"))
        assertEquals(8 * 3600000L, utc - china)
    }
}
