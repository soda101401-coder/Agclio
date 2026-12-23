package ai.antigem.domain

import ai.antigem.domain.AppRuntimeStrategy.BALANCED
import ai.antigem.domain.AppRuntimeStrategy.FAST
import ai.antigem.domain.AppRuntimeStrategy.MEMORY
import org.junit.Assert.assertEquals
import org.junit.Test

class AppRuntimeStrategyTest {
    private class VirtualRuntime(var mode: AppRuntimeStrategy = BALANCED) {
        val residency = AgentResidency<String>()
        var now = 0L
        var background: Long? = null
        var pressure = false
        var startupWindowUntilMs: Long? = null

        fun check(vararg entries: AgentResidency.Candidate<String>) =
            residency.recheck(now, mode, background, pressure, entries.toList(), startupWindowUntilMs)

        fun elapse(milliseconds: Long) { now += milliseconds }
    }

    private fun runtime(key: String, focused: Boolean = false, protected: Boolean = false) =
        AgentResidency.Candidate(key, focused, protected)

    private fun plan(vararg due: String, next: Long? = null) = AgentResidency.Plan(due.toList(), next)

    @Test fun coldStartLoadsOnlyCurrentUntilExtrasAreAllowed() {
        AppRuntimeStrategy.entries.forEach { mode ->
            assertEquals(listOf("current"), mode.admission(
                "current", listOf("available", "current"), listOf("available"), emptySet(), false,
            ))
        }
    }

    @Test fun balancedPreloadsOnlyMostRecentlyUsedEligibleSpare() {
        val available = listOf("current", "never-used", "older", "newer")
        assertEquals(listOf("current", "newer"), BALANCED.admission(
            "current", available, listOf("not-available", "current", "newer", "older"), emptySet(), true,
        ))
        assertEquals(listOf("current"), BALANCED.admission("current", available, emptyList(), emptySet(), true))
    }

    @Test fun memoryNeverPreloadsExtraWhileFastPreservesSafeAdmissionOrder() {
        val eligible = listOf("codex", "claude", "codex", "open-code")
        assertEquals(listOf("open-code"), MEMORY.admission("open-code", eligible, eligible, emptySet(), true))
        assertEquals(listOf("open-code", "codex", "claude"), FAST.admission("open-code", eligible, emptyList(), emptySet(), true))
        assertEquals(emptyList<String>(), FAST.admission(null, eligible, emptyList(), emptySet(), true))
    }

    @Test fun explicitStopIsNeverAdmittedEvenForCurrentAndMostRecent() {
        val available = listOf("current", "recent", "other")
        val stopped = setOf("current", "recent")
        assertEquals(emptyList<String>(), MEMORY.admission("current", available, available, stopped, true))
        assertEquals(listOf("other"), BALANCED.admission("current", available, available, stopped, true))
        assertEquals(listOf("other"), FAST.admission("current", available, available, stopped, true))
    }

    @Test fun initialWarmupPreloadsAllEligibleAcrossAllStrategies() {
        val available = listOf("current", "dsh", "codex", "agy")
        val recent = listOf("codex", "dsh")
        val stopped = setOf("agy")
        assertEquals(
            listOf("current", "dsh", "codex"),
            MEMORY.admission("current", available, recent, stopped, allowExtras = true, initialWarmup = true),
        )
        assertEquals(
            listOf("current", "dsh", "codex"),
            BALANCED.admission("current", available, recent, stopped, allowExtras = true, initialWarmup = true),
        )
        assertEquals(
            listOf("current", "dsh", "codex"),
            FAST.admission("current", available, recent, stopped, allowExtras = true, initialWarmup = true),
        )
        assertEquals(
            listOf("current"),
            MEMORY.admission("current", available, recent, stopped, allowExtras = false, initialWarmup = true),
        )
    }

    @Test fun memoryForegroundAllowsFifteenSecondGraceThenReleasesSpare() {
        val clock = VirtualRuntime(MEMORY)
        val spare = runtime("spare")
        assertEquals(plan(next = 15_000L), clock.check(spare))
        clock.elapse(14_999)
        assertEquals(plan(next = 15_000L), clock.check(spare))
        clock.elapse(1)
        assertEquals(plan("spare"), clock.check(spare))
    }

    @Test fun startupSelectionWindowHoldsMemorySparesForSixtySecondsUnlessCommittedEarly() {
        val clock = VirtualRuntime(MEMORY)
        clock.startupWindowUntilMs = 60_000L
        val spare = runtime("spare")
        assertEquals(plan(next = 60_000L), clock.check(spare))
        clock.elapse(20_000)
        assertEquals(plan(next = 60_000L), clock.check(spare))
        // User commits a model choice early -> window closes and spare past 15s grace is due now.
        clock.startupWindowUntilMs = null
        assertEquals(plan("spare"), clock.check(spare))
    }

    @Test fun startupSelectionWindowHoldsBalancedOverflowUntilWindowEndsOrPressureHits() {
        val clock = VirtualRuntime(BALANCED)
        clock.startupWindowUntilMs = 60_000L
        val first = runtime("first")
        val second = runtime("second")
        assertEquals(plan(next = 60_000L), clock.check(first, second))
        clock.elapse(60_000)
        assertEquals(plan("first", next = 180_000L), clock.check(first, second))
    }

    @Test fun fastSwitchBackClearsOldDeadlineAndStartsFreshGraceOnSubsequentDeparture() {
        val clock = VirtualRuntime()
        val codex = runtime("codex")
        val acp = runtime("acp")
        assertEquals(plan(next = 180_000L), clock.check(codex, acp.copy(focused = true)))
        clock.elapse(179_999)
        assertEquals(plan(next = 359_999L), clock.check(acp, codex.copy(focused = true)))
        clock.elapse(1)
        assertEquals(plan(next = 360_000L), clock.check(codex, acp.copy(focused = true)))
    }

    @Test fun balancedOverflowEvictsLeastRecentlyUsedButDoesNotCountActiveTask() {
        val clock = VirtualRuntime()
        val current = runtime("current", focused = true)
        val older = runtime("older")
        val recent = runtime("recent")
        val busy = runtime("team", protected = true)
        clock.check(older.copy(focused = true), busy)
        clock.check(older, recent.copy(focused = true), busy)
        assertEquals(plan("older", next = 180_000L), clock.check(older, recent, current, busy))
    }

    @Test fun busyAgentSurvivesOriginalDeadlineAndGetsFullGraceAfterCompletion() {
        val clock = VirtualRuntime()
        val request = runtime("request")
        assertEquals(plan(next = 180_000L), clock.check(request))
        clock.elapse(180_000)
        assertEquals(plan(), clock.check(request.copy(protected = true)))
        clock.elapse(10_000)
        assertEquals(plan(next = 370_000L), clock.check(request))
        clock.elapse(180_000)
        assertEquals(plan("request"), clock.check(request))
    }

    @Test fun changingStrategyNeverEvictsProtectedWorkEvenUnderPressure() {
        val clock = VirtualRuntime(FAST)
        val protected = listOf("approval", "pty", "startup", "unacknowledged-send", "team", "background-task")
            .map { runtime(it, protected = true) }.toTypedArray()
        clock.check(*protected)
        clock.mode = MEMORY
        clock.background = clock.now
        clock.pressure = true
        assertEquals(plan("idle"), clock.check(*protected, runtime("idle")))
    }

    @Test fun eachBackgroundModeUsesItsConfiguredDeadline() {
        for ((mode, deadline) in listOf(MEMORY to 0L, BALANCED to 60_000L, FAST to 900_000L)) {
            val clock = VirtualRuntime(mode)
            val current = runtime("current", focused = true)
            assertEquals(plan(), clock.check(current))
            clock.background = clock.now
            if (deadline != 0L) {
                assertEquals(plan(next = deadline), clock.check(current))
                clock.elapse(deadline - 1)
                assertEquals(plan(next = deadline), clock.check(current))
                clock.elapse(1)
            }
            assertEquals(plan("current"), clock.check(current))
        }
    }

    @Test fun frozenTimeExpiresUnfocusedSpareButResumeKeepsCurrent() {
        val clock = VirtualRuntime(FAST)
        val current = runtime("current", focused = true)
        val spare = runtime("spare")
        clock.check(current, spare)
        clock.background = clock.now
        clock.check(current, spare)
        clock.elapse(900_001)
        clock.background = null
        assertEquals(plan("spare"), clock.check(current, spare))
    }

    @Test fun fastHasNoForegroundIdleDeadlineButPressureCanReleaseAnIdleSpare() {
        val clock = VirtualRuntime(FAST)
        val current = runtime("current", focused = true)
        val spare = runtime("spare")
        clock.elapse(1_000_000)
        assertEquals(plan(), clock.check(current, spare))
        clock.pressure = true
        assertEquals(plan("spare"), clock.check(current, spare))
    }

    @Test fun newInstanceGenerationDoesNotInheritExpiredDeadlineOrVetoFromOldHandle() {
        val clock = VirtualRuntime(MEMORY)
        val old = runtime("codex/profile-a/project-1/env-1#1")
        val replacement = runtime("codex/profile-a/project-1/env-1#2")
        clock.check(old)
        clock.elapse(15_000)
        assertEquals(plan(old.key), clock.check(old))
        assertEquals(plan(next = 30_000L), clock.check(replacement))
        clock.residency.deferred(old.key, clock.now)
        clock.elapse(15_000)
        assertEquals(plan(replacement.key), clock.check(replacement))
    }

    @Test fun vetoBacksOffForThirtySecondsUnlessInstanceBecomesProtected() {
        val clock = VirtualRuntime(MEMORY)
        val runtime = runtime("idle")
        clock.check(runtime)
        clock.elapse(15_000)
        clock.residency.deferred(runtime.key, clock.now)
        assertEquals(plan(next = 45_000L), clock.check(runtime))
        clock.elapse(29_999)
        assertEquals(plan(next = 45_000L), clock.check(runtime))
        clock.elapse(1)
        assertEquals(plan(runtime.key), clock.check(runtime))
        assertEquals(plan(), clock.check(runtime.copy(protected = true)))
        assertEquals(plan(next = 60_000L), clock.check(runtime))
    }
}
