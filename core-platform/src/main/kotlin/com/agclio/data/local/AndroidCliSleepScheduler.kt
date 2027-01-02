package com.agclio.data.local

import com.agclio.data.preferences.AppRuntimeStrategyPreferences
import com.agclio.data.preferences.AuthPreferences
import com.agclio.domain.AppRuntimeStrategy
import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Android-owned CLI sleep policy engine, event-driven scheduler, and unified
 * launch circuit-breaker.
 *
 * Android App is the single lifecycle owner of the Linux environment, Rust Bridge,
 * and local CLI processes. Rust never runs an autonomous Android CLI reaper;
 * instead, this scheduler evaluates foreground/background/focus/lease/pressure
 * state locally and asks Rust's busy-checked `POST /api/local/cli/stop-idle`
 * valve to safely retire idle CLIs.
 */
internal data class CliSleepTierConfig(
    val foregroundIdleMs: Long,
    val backgroundIdleMs: Long,
    val screenOffIdleMs: Long,
    val warmSpares: Int,
)

internal fun cliSleepTierConfig(strategy: AppRuntimeStrategy): CliSleepTierConfig = when (strategy) {
    AppRuntimeStrategy.MEMORY -> CliSleepTierConfig(
        foregroundIdleMs = 15_000L,
        backgroundIdleMs = 60_000L,
        screenOffIdleMs = 45_000L,
        warmSpares = 0,
    )
    AppRuntimeStrategy.BALANCED -> CliSleepTierConfig(
        foregroundIdleMs = 120_000L,
        backgroundIdleMs = 300_000L,
        screenOffIdleMs = 90_000L,
        warmSpares = 1,
    )
    AppRuntimeStrategy.FAST -> CliSleepTierConfig(
        foregroundIdleMs = 900_000L,
        backgroundIdleMs = 900_000L,
        screenOffIdleMs = 180_000L,
        warmSpares = 2,
    )
}

internal fun effectiveCliSleepTier(
    strategy: AppRuntimeStrategy,
    powerConstrained: Boolean,
): CliSleepTierConfig {
    if (!powerConstrained) return cliSleepTierConfig(strategy)
    val steppedDown = when (strategy) {
        AppRuntimeStrategy.FAST -> AppRuntimeStrategy.BALANCED
        AppRuntimeStrategy.BALANCED, AppRuntimeStrategy.MEMORY -> AppRuntimeStrategy.MEMORY
    }
    return cliSleepTierConfig(steppedDown).copy(warmSpares = 0)
}

internal data class CliSleepSnapshot(
    val nowMs: Long,
    val strategy: AppRuntimeStrategy,
    val foreground: Boolean,
    val backgroundSinceMs: Long?,
    val pressure: Boolean,
    val startupWindowUntilMs: Long?,
    val focusedProvider: String?,
    val protectedProviders: Set<String>,
    val hostBusy: Boolean,
    val liveProviders: Set<String>,
    val screenOff: Boolean = false,
    val screenOffSinceMs: Long? = null,
    val powerConstrained: Boolean = false,
)

internal data class CliSleepPlan(
    val dueProviders: List<String>,
    val nextWakeDelayMs: Long?,
)

internal class CliSleepPolicyEngine(
    private val busyBackoffMs: Long = DEFAULT_BUSY_BACKOFF_MS,
) {
    private val lastUsedAt = mutableMapOf<String, Long>()
    private val backoffUntil = mutableMapOf<String, Long>()
    private var previousBackgroundSinceMs: Long? = null
    private var previousScreenOffSinceMs: Long? = null

    fun touch(provider: String, nowMs: Long) {
        val key = normalizeProvider(provider) ?: return
        lastUsedAt[key] = nowMs
    }

    fun markBusy(provider: String, nowMs: Long) {
        val key = normalizeProvider(provider) ?: return
        backoffUntil[key] = nowMs + busyBackoffMs
    }

    fun markStopped(provider: String) {
        val key = normalizeProvider(provider) ?: return
        lastUsedAt.remove(key)
        backoffUntil.remove(key)
    }

    fun evaluate(snapshot: CliSleepSnapshot): CliSleepPlan {
        val now = snapshot.nowMs
        val live = snapshot.liveProviders.mapNotNull(::normalizeProvider).toSet()

        // Prune dead providers from tracking tables.
        lastUsedAt.keys.retainAll(live)
        backoffUntil.keys.retainAll(live)

        // Track background and screen-off entry monotonically until returning.
        val backgroundSince = if (snapshot.foreground) {
            previousBackgroundSinceMs = null
            null
        } else {
            val reported = snapshot.backgroundSinceMs ?: now
            val anchored = previousBackgroundSinceMs ?: reported
            previousBackgroundSinceMs = anchored
            anchored
        }
        val screenOffSince = if (!snapshot.screenOff) {
            previousScreenOffSinceMs = null
            null
        } else {
            val reported = snapshot.screenOffSinceMs ?: now
            val anchored = previousScreenOffSinceMs ?: reported
            previousScreenOffSinceMs = anchored
            anchored
        }

        // Seed first-seen live providers and refresh actively protected foreground providers.
        val focused = normalizeProvider(snapshot.focusedProvider)
        val protectedSet = snapshot.protectedProviders.mapNotNull(::normalizeProvider).toSet()
        for (provider in live) {
            if (provider !in lastUsedAt) {
                lastUsedAt[provider] = now
            }
            if (snapshot.foreground && (provider == focused || provider in protectedSet)) {
                lastUsedAt[provider] = now
            }
        }

        if (snapshot.hostBusy || live.isEmpty()) {
            return CliSleepPlan(emptyList(), null)
        }

        val tier = effectiveCliSleepTier(snapshot.strategy, snapshot.powerConstrained)
        val inStartupWindow = snapshot.foreground &&
            !snapshot.pressure &&
            snapshot.startupWindowUntilMs != null &&
            now < snapshot.startupWindowUntilMs

        val eligible = live
            .filter { provider ->
                !(snapshot.foreground && (provider == focused || provider in protectedSet))
            }
            .sortedWith(compareBy<String>({ lastUsedAt[it] ?: now }, { it }))

        if (eligible.isEmpty()) {
            return CliSleepPlan(emptyList(), null)
        }

        val overflowCount = if (snapshot.foreground && !snapshot.pressure) {
            (eligible.size - tier.warmSpares).coerceAtLeast(0)
        } else {
            0
        }
        val overflowProviders = eligible.take(overflowCount).toSet()

        val due = mutableListOf<String>()
        var earliestDeadline: Long? = null

        for (provider in eligible) {
            val usedAt = lastUsedAt[provider] ?: now
            val baseDeadline = when {
                snapshot.pressure -> now
                !snapshot.foreground -> {
                    val bgDeadline = maxOf(usedAt, backgroundSince ?: now) + tier.backgroundIdleMs
                    if (snapshot.screenOff) {
                        val offDeadline = maxOf(usedAt, screenOffSince ?: now) + tier.screenOffIdleMs
                        minOf(bgDeadline, offDeadline)
                    } else {
                        bgDeadline
                    }
                }
                provider in overflowProviders -> {
                    if (inStartupWindow) snapshot.startupWindowUntilMs ?: now else now
                }
                else -> {
                    val idleEnd = usedAt + tier.foregroundIdleMs
                    if (inStartupWindow) maxOf(idleEnd, snapshot.startupWindowUntilMs ?: now) else idleEnd
                }
            }
            val effectiveDeadline = maxOf(baseDeadline, backoffUntil[provider] ?: 0L)
            if (effectiveDeadline <= now) {
                due += provider
            } else {
                earliestDeadline = earliestDeadline?.let { minOf(it, effectiveDeadline) } ?: effectiveDeadline
            }
        }

        val nextDelay = earliestDeadline?.let { (it - now).coerceAtLeast(50L) }
        return CliSleepPlan(dueProviders = due, nextWakeDelayMs = nextDelay)
    }

    companion object {
        const val DEFAULT_BUSY_BACKOFF_MS = 30_000L

        private fun normalizeProvider(raw: String?): String? =
            raw?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
    }
}

internal data class CliSleepOwner(val provider: String, val runtimeId: String, val generation: String, val profile: String) {
    val policyKey = listOf(provider, runtimeId, generation, profile).joinToString("\u0000").lowercase(Locale.ROOT)
}

/** Use only observed native ownership, not provider-level liveness or a guessed current instance. */
internal fun extractLiveLocalOwners(inventory: JSONObject, profile: String): List<CliSleepOwner> = buildList {
    fun rows(array: org.json.JSONArray?, provider: String, runtimeField: String, live: (JSONObject) -> Boolean) {
        if (array == null) return
        for (i in 0 until array.length()) {
            val row = array.optJSONObject(i) ?: continue
            val runtimeId = row.optString(runtimeField).takeIf(String::isNotBlank) ?: continue
            if (!live(row) || row.optString("profile") != profile) continue
            val generation = when (val value = row.opt("generation")) {
                is String -> value.takeIf(String::isNotBlank)
                is Number -> value.toLong().takeIf { it > 0L }?.toString()
                else -> null
            } ?: continue
            add(CliSleepOwner(provider, runtimeId, generation, profile))
        }
    }
    rows(inventory.optJSONObject("codex")?.optJSONArray("instances"), "codex", "instanceId") {
        it.optBoolean("bound") && it.optBoolean("running") && !it.optBoolean("stopping") && !it.optBoolean("reaped")
    }
    rows(inventory.optJSONObject("claude")?.optJSONArray("sessions"), "claude", "runtimeId") {
        it.optBoolean("live") && !it.optBoolean("stopping") && !it.optBoolean("reaped")
    }
    rows(inventory.optJSONObject("opencode")?.optJSONArray("instances"), "opencode", "runtimeId") {
        it.optString("phase") == "live"
    }
    rows(inventory.optJSONObject("dsh")?.optJSONArray("instances"), "dsh", "runtimeId") {
        it.optString("phase") == "live" || it.optString("phase") == "starting"
    }
    rows(inventory.optJSONArray("agyHub"), "agy", "runtimeId") {
        it.optBoolean("bound") && it.optString("phase") == "starting"
    }
}.distinct()

/** UI leases keep their real runtime owner even while a different Linux default is selected. */
internal data class CliSleepProtection(
    val focusedProvider: String? = null,
    val focusedRuntimeId: String? = null,
    val leasedProviders: Map<String, Set<String>> = emptyMap(),
) {
    fun providersForRuntime(runtimeId: String): Set<String> =
        leasedProviders[runtimeId].orEmpty() + leasedProviders[""].orEmpty()

    fun protects(owner: CliSleepOwner): Boolean =
        (focusedProvider == owner.provider && focusedRuntimeId == owner.runtimeId) ||
            owner.provider in providersForRuntime(owner.runtimeId)
}

internal fun captureCliSleepProtection(profile: String): CliSleepProtection {
    val focus = LocalAgentLifecycleSignal.focus.value?.takeIf {
        it.profile == profile && !it.remote && it.runtimeId.isNotBlank() && it.runtimeId.none(Char::isISOControl)
    }
    return CliSleepProtection(
        focus?.agent?.let(ProviderFocusLeaseStore::providerWireId), focus?.runtimeId,
        ProviderFocusLeaseStore.activeLeases.value.values.groupBy { it.runtimeId }
            .mapValues { (_, leases) -> leases.mapTo(mutableSetOf()) { it.provider } },
    )
}

private const val SLEEP_TAG = "AndroidCliSleep"

/** Only global Linux environment mutations / component installs pause all CLI idle stops;
 * per-provider busy checks happen in Rust's stop-idle valve and focused/leased protection. */
private fun sleepHostEnvironmentBusy(): Boolean =
    ComponentTasks.busy.value ||
        LocalCliJobs.hasActiveOperations() ||
        LinuxEnvironmentManager.states.value.values.any { it.phase.busy } ||
        RuntimeSharedBridgeScope.selected.value?.clientOsWork == true

@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun LocalServerManager.runAndroidCliSleepScheduler(
    context: Context,
    session: RustLocalBridge.Session,
) = supervisorScope {
    if ("cli-stop-idle-v1" !in session.capabilities) return@supervisorScope

    val engine = CliSleepPolicyEngine()
    val wakeChannel = Channel<Unit>(Channel.CONFLATED)
    wakeChannel.trySend(Unit)

    val signal = LocalAgentLifecycleSignal
    val strategyFlow = AppRuntimeStrategyPreferences.strategy(context)
    val terminalChanges = LocalTerminalManager.sessions.flatMapLatest { list ->
        if (list.isEmpty()) flowOf(false) else combine(list.map { it.isExited }) { it.any { exited -> !exited } }
    }

    val triggers = listOf<Flow<*>>(
        signal.window,
        signal.focus,
        signal.revision,
        signal.admission,
        signal.startupWindowUntilMs,
        signal.trimMemoryEvents,
        RuntimeSharedBridgeScope.selected,
        signal.uiOperations,
        ProviderFocusLeaseStore.activeLeases,
        strategyFlow,
        RuntimeBindingInventory.activeAgentWork,
        RuntimeBindingInventory.pendingApprovalsActive,
        LocalCliJobs.busy,
        ComponentTasks.busy,
        terminalChanges,
    )

    val appContext = context.applicationContext
    val powerManager = appContext.getSystemService(PowerManager::class.java)
    val activityManager = appContext.getSystemService(ActivityManager::class.java)
    val screenOffSinceMs = java.util.concurrent.atomic.AtomicReference<Long?>(
        if (powerManager?.isInteractive == false) SystemClock.elapsedRealtime() else null,
    )

    val powerReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    screenOffSinceMs.compareAndSet(null, SystemClock.elapsedRealtime())
                    wakeChannel.trySend(Unit)
                }
                Intent.ACTION_SCREEN_ON -> {
                    screenOffSinceMs.set(null)
                    wakeChannel.trySend(Unit)
                }
                PowerManager.ACTION_POWER_SAVE_MODE_CHANGED -> {
                    wakeChannel.trySend(Unit)
                }
            }
        }
    }
    val receiverRegistered = runCatching {
        ContextCompat.registerReceiver(
            appContext,
            powerReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        true
    }.getOrDefault(false)

    val thermalListener: PowerManager.OnThermalStatusChangedListener? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && powerManager != null) {
            PowerManager.OnThermalStatusChangedListener { wakeChannel.trySend(Unit) }.also { listener ->
                runCatching { powerManager.addThermalStatusListener(listener) }
            }
        } else {
            null
        }

    val collector = launch {
        triggers.map { f -> f.map { Unit } }.merge().conflate().collect {
            wakeChannel.trySend(Unit)
        }
    }

    try {
        var nextDelayMs: Long? = null
        while (session.isAlive && isCurrentRustHost(session)) {
            if (nextDelayMs != null) {
                select<Unit> {
                    wakeChannel.onReceive { }
                    onTimeout(nextDelayMs) { }
                }
            } else {
                wakeChannel.receive()
            }

            if (!session.isAlive || !isCurrentRustHost(session) || AuthPreferences.isRemoteEndpoint()) {
                nextDelayMs = null
                continue
            }

            val profile = AgentPersistentStorage.configuredProfile(context)
            val activeRuntimeId = RuntimeEnvironments.current(context).id
            val headless = RuntimeSharedBridgeScope.selected.value
            val window = headless?.let {
                LocalAgentLifecycleSignal.Window(it.foreground, it.backgroundSince, it.pressure)
            } ?: signal.window.value
            val protection = headless?.protection ?: captureCliSleepProtection(profile)

            // The same native host retains work in previously selected Linux
            // environments. Scope each idle decision to observed owner identity.
            val owners = withContext(Dispatchers.IO) {
                try { extractLiveLocalOwners(session.serviceInventory(), profile) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { emptyList() }
            }.associateBy(CliSleepOwner::policyKey)
            val protectedKeys = owners.values.filter(protection::protects)
                .mapTo(mutableSetOf(), CliSleepOwner::policyKey)

            val now = SystemClock.elapsedRealtime()
            val isScreenOff = powerManager?.isInteractive == false
            if (isScreenOff) {
                screenOffSinceMs.compareAndSet(null, now)
            } else {
                screenOffSinceMs.set(null)
            }
            val powerConstrained = (powerManager?.isPowerSaveMode == true) ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                    runCatching { powerManager?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE }
                        .getOrDefault(PowerManager.THERMAL_STATUS_NONE) >= PowerManager.THERMAL_STATUS_MODERATE) ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                    runCatching { activityManager?.isBackgroundRestricted == true }.getOrDefault(false))
            val plan = engine.evaluate(
                CliSleepSnapshot(
                    nowMs = now,
                    strategy = strategyFlow.value,
                    foreground = window.foreground,
                    backgroundSinceMs = window.backgroundSince,
                    pressure = window.pressure,
                    startupWindowUntilMs = signal.startupWindowUntilMs.value,
                    focusedProvider = null,
                    protectedProviders = protectedKeys,
                    hostBusy = sleepHostEnvironmentBusy(),
                    liveProviders = owners.keys,
                    screenOff = isScreenOff,
                    screenOffSinceMs = screenOffSinceMs.get(),
                    powerConstrained = powerConstrained,
                ),
            )

            var anyBusy = false
            for (key in plan.dueProviders) {
                if (!session.isAlive || !isCurrentRustHost(session) ||
                    AgentPersistentStorage.configuredProfile(context) != profile || RuntimeEnvironments.current(context).id != activeRuntimeId ||
                    RuntimeSharedBridgeScope.selected.value != headless) break
                val owner = owners[key] ?: continue
                if (sleepHostEnvironmentBusy()) break
                if (headless == null && signal.window.value.foreground &&
                    captureCliSleepProtection(profile).protects(owner)) continue
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        session.stopIdleCli(
                            provider = owner.provider,
                            runtimeId = owner.runtimeId,
                            generation = owner.generation,
                            profile = owner.profile,
                            idleAfterMs = 0L,
                        )
                    }.getOrNull()
                }
                if (result == null) {
                    engine.markBusy(key, SystemClock.elapsedRealtime())
                    anyBusy = true
                } else if (result.stopped > 0) {
                    engine.markStopped(key)
                    Log.d(SLEEP_TAG, "Idle-stopped ${owner.provider} (stopped=${result.stopped})")
                } else if (result.busy) {
                    engine.markBusy(key, SystemClock.elapsedRealtime())
                    anyBusy = true
                } else {
                    engine.markStopped(key)
                }
            }

            nextDelayMs = when {
                anyBusy -> minOf(plan.nextWakeDelayMs ?: CliSleepPolicyEngine.DEFAULT_BUSY_BACKOFF_MS, CliSleepPolicyEngine.DEFAULT_BUSY_BACKOFF_MS)
                else -> plan.nextWakeDelayMs
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } finally {
        if (receiverRegistered) runCatching { appContext.unregisterReceiver(powerReceiver) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && thermalListener != null) {
            runCatching { powerManager?.removeThermalStatusListener(thermalListener) }
        }
        collector.cancel()
        wakeChannel.close()
    }
}
