package com.agclio.data.local

import com.agclio.domain.AppRuntimeStrategy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidCliSleepSchedulerTest {

    @Test
    fun onlyExactNativeOwnerIsEligibleForIdleRetirement() {
        val inventory = org.json.JSONObject("""{
            "codex":{"instances":[
                {"instanceId":"app:linux:a","profile":"work","generation":7,"bound":true,"running":true},
                {"instanceId":"app:linux:b","profile":"work","generation":9,"bound":true,"running":true},
                {"instanceId":"app:linux:a","profile":"other","generation":11,"bound":true,"running":true},
                {"instanceId":"app:linux:a","profile":"work","bound":true,"running":true}
            ]},
            "claude":{"sessions":[{"runtimeId":"app:linux:a","profile":"work","generation":8,"live":true}]},
            "opencode":{"instances":[{"runtimeId":"app:linux:a","profile":"work","generation":"oc-10","phase":"live"}]},
            "agyHub":[{"runtimeId":"app:linux:a","profile":"work","generation":5,"phase":"starting","bound":true}],
            "dsh":{"instances":[{"runtimeId":"app:linux:a","profile":"work","generation":"dsh-1","phase":"live"}]}
        }""")
        val owners = extractLiveLocalOwners(inventory, "work")
        assertEquals(setOf("7", "9", "8", "oc-10", "5", "dsh-1"), owners.map { it.generation }.toSet())
        val codex = owners.single { it.provider == "codex" && it.runtimeId == "app:linux:a" }
        assertFalse(codex.policyKey == codex.copy(generation = "12").policyKey)
        assertFalse(codex.policyKey == codex.copy(runtimeId = "app:linux:b").policyKey)
        assertFalse(codex.policyKey == codex.copy(profile = "other").policyKey)

        val otherRuntime = owners.single { it.generation == "9" }
        val focus = CliSleepProtection("codex", "app:linux:b", mapOf("app:linux:a" to setOf("claude")))
        assertFalse(focus.protects(codex))
        assertTrue(focus.protects(otherRuntime))
        assertTrue(focus.protects(owners.single { it.provider == "claude" }))
        assertFalse(focus.protects(owners.single { it.provider == "opencode" }))
        assertTrue(CliSleepProtection(leasedProviders = mapOf("" to setOf("codex"))).protects(codex))
        assertTrue(CliSleepProtection(leasedProviders = mapOf("" to setOf("codex"))).protects(otherRuntime))

        // After selecting B, the actual A owner remains eligible; it isn't
        // converted into another stop against the focused B generation.
        val plan = CliSleepPolicyEngine().evaluate(CliSleepSnapshot(
            nowMs = 10, strategy = AppRuntimeStrategy.MEMORY, foreground = true,
            backgroundSinceMs = null, pressure = true, startupWindowUntilMs = null,
            focusedProvider = null, protectedProviders = owners.filter(focus::protects).map { it.policyKey }.toSet(),
            hostBusy = false, liveProviders = owners.map { it.policyKey }.toSet()))
        assertTrue(codex.policyKey in plan.dueProviders)
        assertFalse(otherRuntime.policyKey in plan.dueProviders)
    }

    @Test
    fun tierConfigsMatchAgreedThresholds() {
        val mem = cliSleepTierConfig(AppRuntimeStrategy.MEMORY)
        assertEquals(15_000L, mem.foregroundIdleMs)
        assertEquals(60_000L, mem.backgroundIdleMs)
        assertEquals(45_000L, mem.screenOffIdleMs)
        assertEquals(0, mem.warmSpares)

        val bal = cliSleepTierConfig(AppRuntimeStrategy.BALANCED)
        assertEquals(120_000L, bal.foregroundIdleMs)
        assertEquals(300_000L, bal.backgroundIdleMs)
        assertEquals(90_000L, bal.screenOffIdleMs)
        assertEquals(1, bal.warmSpares)

        val fast = cliSleepTierConfig(AppRuntimeStrategy.FAST)
        assertEquals(900_000L, fast.foregroundIdleMs)
        assertEquals(900_000L, fast.backgroundIdleMs)
        assertEquals(180_000L, fast.screenOffIdleMs)
        assertEquals(2, fast.warmSpares)
    }

    @Test
    fun balancedKeepsFocusAndOneWarmSpareAndReapsAfterTwoMinutes() {
        val engine = CliSleepPolicyEngine()
        engine.touch("opencode", 1_000L)
        engine.touch("agy", 2_000L)
        engine.touch("codex", 3_000L)

        // Focus = codex; eligible = [opencode(1000), agy(2000)]; BALANCED keeps 1 warm spare -> opencode overflows immediately.
        val first = engine.evaluate(
            CliSleepSnapshot(
                nowMs = 3_000L,
                strategy = AppRuntimeStrategy.BALANCED,
                foreground = true,
                backgroundSinceMs = null,
                pressure = false,
                startupWindowUntilMs = null,
                focusedProvider = "codex",
                protectedProviders = emptySet(),
                hostBusy = false,
                liveProviders = setOf("codex", "opencode", "agy"),
            ),
        )
        assertEquals(listOf("opencode"), first.dueProviders)
        engine.markStopped("opencode")

        // Remaining eligible: agy (used at 2_000L). At 121_000L it is still within 120s window.
        val before = engine.evaluate(
            CliSleepSnapshot(
                nowMs = 121_000L,
                strategy = AppRuntimeStrategy.BALANCED,
                foreground = true,
                backgroundSinceMs = null,
                pressure = false,
                startupWindowUntilMs = null,
                focusedProvider = "codex",
                protectedProviders = emptySet(),
                hostBusy = false,
                liveProviders = setOf("codex", "agy"),
            ),
        )
        assertTrue(before.dueProviders.isEmpty())
        assertEquals(1_000L, before.nextWakeDelayMs)

        // At 122_000L (2_000 + 120_000), agy becomes due.
        val atDeadline = engine.evaluate(
            CliSleepSnapshot(
                nowMs = 122_000L,
                strategy = AppRuntimeStrategy.BALANCED,
                foreground = true,
                backgroundSinceMs = null,
                pressure = false,
                startupWindowUntilMs = null,
                focusedProvider = "codex",
                protectedProviders = emptySet(),
                hostBusy = false,
                liveProviders = setOf("codex", "agy"),
            ),
        )
        assertEquals(listOf("agy"), atDeadline.dueProviders)
    }

    @Test
    fun fastReapsForegroundAndBackgroundAfterFifteenMinutesAndSweepsOnPressure() {
        val engine = CliSleepPolicyEngine()
        engine.touch("claude", 0L)

        val before15m = engine.evaluate(
            CliSleepSnapshot(
                nowMs = 899_000L,
                strategy = AppRuntimeStrategy.FAST,
                foreground = true,
                backgroundSinceMs = null,
                pressure = false,
                startupWindowUntilMs = null,
                focusedProvider = "codex",
                protectedProviders = emptySet(),
                hostBusy = false,
                liveProviders = setOf("codex", "claude"),
            ),
        )
        assertTrue(before15m.dueProviders.isEmpty())
        assertEquals(1_000L, before15m.nextWakeDelayMs)

        val at15m = engine.evaluate(
            CliSleepSnapshot(
                nowMs = 900_000L,
                strategy = AppRuntimeStrategy.FAST,
                foreground = true,
                backgroundSinceMs = null,
                pressure = false,
                startupWindowUntilMs = null,
                focusedProvider = "codex",
                protectedProviders = emptySet(),
                hostBusy = false,
                liveProviders = setOf("codex", "claude"),
            ),
        )
        assertEquals(listOf("claude"), at15m.dueProviders)

        // Low-memory pressure sweeps non-focused idle CLI immediately even in FAST mode.
        engine.touch("agy", 900_000L)
        val underPressure = engine.evaluate(
            CliSleepSnapshot(
                nowMs = 901_000L,
                strategy = AppRuntimeStrategy.FAST,
                foreground = true,
                backgroundSinceMs = null,
                pressure = true,
                startupWindowUntilMs = null,
                focusedProvider = "codex",
                protectedProviders = emptySet(),
                hostBusy = false,
                liveProviders = setOf("codex", "agy"),
            ),
        )
        assertEquals(listOf("agy"), underPressure.dueProviders)
    }

    @Test
    fun protectedProvidersAndBusyBackoffGuardAgainstReap() {
        val engine = CliSleepPolicyEngine()
        engine.touch("opencode", 0L)

        val protectedPlan = engine.evaluate(
            CliSleepSnapshot(
                nowMs = 60_000L,
                strategy = AppRuntimeStrategy.MEMORY,
                foreground = true,
                backgroundSinceMs = null,
                pressure = false,
                startupWindowUntilMs = null,
                focusedProvider = "codex",
                protectedProviders = setOf("opencode"),
                hostBusy = false,
                liveProviders = setOf("codex", "opencode"),
            ),
        )
        assertTrue(protectedPlan.dueProviders.isEmpty())

        // Once protection is released and busy is reported, 30s backoff applies.
        engine.markBusy("opencode", 75_000L)
        val backedOff = engine.evaluate(
            CliSleepSnapshot(
                nowMs = 90_000L,
                strategy = AppRuntimeStrategy.MEMORY,
                foreground = true,
                backgroundSinceMs = null,
                pressure = false,
                startupWindowUntilMs = null,
                focusedProvider = "codex",
                protectedProviders = emptySet(),
                hostBusy = false,
                liveProviders = setOf("codex", "opencode"),
            ),
        )
        assertTrue(backedOff.dueProviders.isEmpty())
        assertEquals(15_000L, backedOff.nextWakeDelayMs)
    }

    @Test
    fun screenOffReapsIdleCliFasterThanScreenOnBackgroundWithoutExtendingExistingDeadline() {
        val engine = CliSleepPolicyEngine()
        engine.touch("codex", 0L)

        // Screen-on background in BALANCED keeps CLI warm for 5 minutes (300s).
        val screenOnBg = engine.evaluate(
            CliSleepSnapshot(
                nowMs = 120_000L,
                strategy = AppRuntimeStrategy.BALANCED,
                foreground = false,
                backgroundSinceMs = 0L,
                pressure = false,
                startupWindowUntilMs = null,
                focusedProvider = "codex",
                protectedProviders = emptySet(),
                hostBusy = false,
                liveProviders = setOf("codex"),
                screenOff = false,
                screenOffSinceMs = null,
            ),
        )
        assertTrue(screenOnBg.dueProviders.isEmpty())
        assertEquals(180_000L, screenOnBg.nextWakeDelayMs)

        // Locking the screen at 120s shortens the remaining window to 90s (due at 210s).
        val lockedBefore = engine.evaluate(
            CliSleepSnapshot(
                nowMs = 209_000L,
                strategy = AppRuntimeStrategy.BALANCED,
                foreground = false,
                backgroundSinceMs = 0L,
                pressure = false,
                startupWindowUntilMs = null,
                focusedProvider = "codex",
                protectedProviders = emptySet(),
                hostBusy = false,
                liveProviders = setOf("codex"),
                screenOff = true,
                screenOffSinceMs = 120_000L,
            ),
        )
        assertTrue(lockedBefore.dueProviders.isEmpty())
        assertEquals(1_000L, lockedBefore.nextWakeDelayMs)

        val lockedAtDeadline = engine.evaluate(
            CliSleepSnapshot(
                nowMs = 210_000L,
                strategy = AppRuntimeStrategy.BALANCED,
                foreground = false,
                backgroundSinceMs = 0L,
                pressure = false,
                startupWindowUntilMs = null,
                focusedProvider = "codex",
                protectedProviders = emptySet(),
                hostBusy = false,
                liveProviders = setOf("codex"),
                screenOff = true,
                screenOffSinceMs = 120_000L,
            ),
        )
        assertEquals(listOf("codex"), lockedAtDeadline.dueProviders)
    }

    @Test
    fun powerConstrainedStepsDownTierAndDropsWarmSpares() {
        val engine = CliSleepPolicyEngine()
        engine.touch("agy", 1_000L)
        engine.touch("codex", 2_000L)

        // FAST normally keeps 2 warm spares, but under battery saver / thermal throttling
        // warm spares drop to 0 so non-focused idle CLIs retire immediately while focus stays alive.
        val plan = engine.evaluate(
            CliSleepSnapshot(
                nowMs = 2_000L,
                strategy = AppRuntimeStrategy.FAST,
                foreground = true,
                backgroundSinceMs = null,
                pressure = false,
                startupWindowUntilMs = null,
                focusedProvider = "codex",
                protectedProviders = emptySet(),
                hostBusy = false,
                liveProviders = setOf("codex", "agy"),
                powerConstrained = true,
            ),
        )
        assertEquals(listOf("agy"), plan.dueProviders)
    }

}
