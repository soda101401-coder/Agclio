package com.agclio.data.automation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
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
    fun dailyGapUsesSameOccurrenceWhenScheduledYesterdayOrToday() {
        val zone = TimeZone.getTimeZone("America/New_York")
        val task = LocalAutomationTask(name = "Digest", prompt = "check", scheduleType = AutomationScheduleType.DAILY,
            dailyHour = 2, dailyMinute = 30)
        val occurrence = Instant.parse("2027-03-14T07:30:00Z").toEpochMilli()
        for (now in listOf("2027-03-13T13:00:00Z", "2027-03-14T06:00:00Z")) {
            assertEquals(occurrence, computeNextRunAtMs(task, Instant.parse(now).toEpochMilli(), zone))
        }
        val finishedAt = occurrence + 60_000L
        val (finished, _) = applyRunOutcome(task, AutomationRunStatus.SUCCESS, finishedAt, timeZone = zone)
        assertEquals(Instant.parse("2027-03-15T06:30:00Z").toEpochMilli(), finished.nextRunAtMs)
    }

    @Test
    fun dailyGapRespectsNonHourOffsetChange() {
        val zone = TimeZone.getTimeZone("Australia/Lord_Howe")
        val task = LocalAutomationTask(name = "Digest", prompt = "check", scheduleType = AutomationScheduleType.DAILY,
            dailyHour = 2, dailyMinute = 15)
        assertEquals(Instant.parse("2027-10-02T15:45:00Z").toEpochMilli(),
            computeNextRunAtMs(task, Instant.parse("2027-10-02T00:00:00Z").toEpochMilli(), zone))
        assertEquals(Instant.parse("2027-10-03T15:15:00Z").toEpochMilli(),
            computeNextRunAtMs(task, Instant.parse("2027-10-02T16:00:00Z").toEpochMilli(), zone))
    }

    @Test
    fun dailyOverlapHasOneConsistentOccurrenceAndFinishAdvancesTheDate() {
        val zone = TimeZone.getTimeZone("America/New_York")
        val task = LocalAutomationTask(name = "Digest", prompt = "check", scheduleType = AutomationScheduleType.DAILY,
            dailyHour = 1, dailyMinute = 30)
        val occurrence = Instant.parse("2027-11-07T06:30:00Z").toEpochMilli()
        for (now in listOf("2027-11-06T13:00:00Z", "2027-11-07T05:00:00Z", "2027-11-07T05:45:00Z")) {
            assertEquals(occurrence, computeNextRunAtMs(task, Instant.parse(now).toEpochMilli(), zone))
        }
        val (finished, _) = applyRunOutcome(task, AutomationRunStatus.SUCCESS, occurrence, timeZone = zone)
        assertEquals(Instant.parse("2027-11-08T06:30:00Z").toEpochMilli(), finished.nextRunAtMs)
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
            nextRunAtMs = now, enabled = true
        )
        val (deferred, tripped) = applyRunOutcome(task, AutomationRunStatus.DEFERRED, now)
        assertFalse(tripped)
        assertTrue(deferred.enabled)
        assertEquals(2, deferred.consecutiveFailures)
        assertEquals(now, deferred.nextRunAtMs)
        assertEquals(now + 15 * 60_000L, deferred.deferredUntilMs)
        assertFalse(deferred.dueAt(now+1))
        assertTrue(deferred.dueAt(deferred.deferredUntilMs))
    }

    @Test
    fun allNativeEnginesHaveStableWireIdsAndNestedTargetsAreExplicit() {
        assertEquals(setOf("codex","claude","opencode","agy","dsh","acp"),
            AutomationEngine.entries.filter {it!=AutomationEngine.INSPECTION}.map{it.id}.toSet())
        assertTrue(AutomationEngine.ACP.requiresTarget)
        assertFalse(AutomationEngine.AGY.requiresTarget)
    }

    @Test
    fun unknownAutomationEngineDoesNotBecomeAnActiveDefaultOrDiscardKnownTasks() {
        val dir = kotlin.io.path.createTempDirectory("unknown-automation").toFile()
        try {
            val store = LocalAutomationStore(dir)
            val known = LocalAutomationTask(name = "Known task", prompt = "keep")
            val unknown = LocalAutomationTask(name = "Unknown task", prompt = "do not execute",
                engine = AutomationEngine.DSH, enabled = true, manualPending = true, nextRunAtMs = 10L)
            val run = LocalAutomationRun("old-run", unknown.id, unknown.name, unknown.engine, 1L, 2L, 1L,
                AutomationRunStatus.SUCCESS, 0, "old output", manual = true)
            store.save(AutomationLedger(listOf(known, unknown), listOf(run)))
            val file = java.io.File(dir, "automations.json")
            file.writeText(file.readText().replace("\"engine\":\"dsh\"", "\"engine\":\"unknown-engine\""))
            val loaded = store.load()
            assertEquals(listOf(known.id), loaded.tasks.map { it.id })
            assertTrue(loaded.runs.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun deniedManualWakeOnDisabledTaskRetainsIntentAndDoesNotSpin() {
        val now=100L
        val task=LocalAutomationTask(name="manual",prompt="check",enabled=false,manualPending=true)
        val claimed=AutomationLedger(listOf(task)).claim(task,now,"first")
        val retry=claimed.finish(LocalAutomationRun("first",task.id,task.name,task.engine,now,now,0,
            AutomationRunStatus.DEFERRED,-1,"denied",manual=true)).tasks.single()
        assertFalse(retry.enabled);assertTrue(retry.manualPending)
        assertFalse(retry.dueAt(now+1))
        assertTrue(retry.dueAt(now+15*60_000L))
    }

    @Test
    fun deferredOnceRetainsItsOriginalDueUntilNativeCompletion() {
        val task=LocalAutomationTask(name="once",prompt="check",scheduleType=AutomationScheduleType.ONCE,
            onceAtMs=100,nextRunAtMs=100)
        val first=AutomationLedger(listOf(task)).claim(task,100,"first")
        val postponed=first.finish(LocalAutomationRun("first",task.id,task.name,task.engine,100,110,10,
            AutomationRunStatus.DEFERRED,-1,"denied"))
        val pending=postponed.tasks.single();assertEquals(100L,pending.nextRunAtMs)
        assertFalse(pending.dueAt(111));assertTrue(pending.dueAt(pending.deferredUntilMs))
        val active=postponed.claim(pending,pending.deferredUntilMs,"second")
        val done=active.finish(LocalAutomationRun("second",task.id,task.name,task.engine,
            pending.deferredUntilMs,pending.deferredUntilMs+1,1,AutomationRunStatus.SUCCESS,0,"done"))
        assertFalse(done.tasks.single().enabled)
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
        assertEquals(100L, active.tasks.single().nextRunAtMs)
        assertFalse(active.tasks.single().dueAt(101))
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

    @Test
    fun actualConstraintReasonAndRetryProjectionSurviveLedgerReload() {
        val now = 1_700_000_000_000L
        for ((wifi, charge, expected) in listOf(
            Triple(false, true, AutomationDeferralReason.WIFI),
            Triple(true, false, AutomationDeferralReason.CHARGING)
        )) {
            val task = LocalAutomationTask(name = "check", prompt = "test", requireWifi = true,
                requireCharging = true, nextRunAtMs = now)
            val reason = task.unmetCondition(false, { wifi }, { charge })
            assertEquals(expected, reason)
            val first = AutomationLedger(listOf(task)).claim(task, now, "first")
            val deferred = first.finish(LocalAutomationRun("first", task.id, task.name, task.engine,
                now, now, 0, AutomationRunStatus.DEFERRED, -1, "", deferralReason = reason))
            val dir = java.nio.file.Files.createTempDirectory("automation-defer-test").toFile()
            try {
                val store = LocalAutomationStore(dir)
                store.save(deferred)
                val loaded = store.load()
                assertEquals(deferred, loaded)
                val pending = loaded.tasks.single()
                val retryAt = now + 15 * 60_000L
                assertEquals(now, pending.nextRunAtMs)
                assertEquals(retryAt, pending.effectiveRunAtMs(now + 1))
                assertEquals(expected, pending.deferralReason)
                assertEquals(null, pending.unmetCondition(false, { true }, { true }))
                assertFalse(pending.dueAt(retryAt - 1))
                assertTrue(pending.dueAt(retryAt))
                val claimed = loaded.claim(pending, retryAt, "second")
                assertEquals(null, claimed.tasks.single().effectiveRunAtMs(retryAt))
                assertEquals(null, claimed.tasks.single().deferralReason)
                val done = claimed.finish(LocalAutomationRun("second", task.id, task.name, task.engine,
                    retryAt, retryAt, 0, AutomationRunStatus.SUCCESS, 0, ""))
                assertEquals(retryAt + 60 * 60_000L, done.tasks.single().effectiveRunAtMs(retryAt))
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun effectiveRunAtPreservesImmediateManualAndNormalScheduleSemantics() {
        val task = LocalAutomationTask(name = "check", prompt = "test", nextRunAtMs = 100,
            requireWifi = true, requireCharging = true)
        assertEquals(100L, task.effectiveRunAtMs(99))
        assertFalse(task.dueAt(99))
        assertTrue(task.dueAt(100))
        assertEquals(null, task.copy(enabled = false).effectiveRunAtMs(100))
        val manual = task.copy(enabled = false, manualPending = true)
        assertEquals(99L, manual.effectiveRunAtMs(99))
        assertEquals(null, manual.unmetCondition(true, { error("not checked") }, { error("not checked") }))
        val retry = manual.copy(deferredUntilMs = 120, deferralReason = AutomationDeferralReason.BACKGROUND_EXECUTION)
        assertEquals(120L, retry.effectiveRunAtMs(119))
        assertFalse(retry.dueAt(119))
        assertTrue(retry.dueAt(120))
    }
}
