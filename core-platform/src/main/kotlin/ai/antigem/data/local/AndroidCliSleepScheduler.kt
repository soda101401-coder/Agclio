package ai.antigem.data.local

import ai.antigem.data.preferences.AppRuntimeStrategyPreferences
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.AppRuntimeStrategy
import android.content.Context
import android.os.SystemClock
import android.util.Log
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
    val warmSpares: Int,
)

internal fun cliSleepTierConfig(strategy: AppRuntimeStrategy): CliSleepTierConfig = when (strategy) {
    AppRuntimeStrategy.MEMORY -> CliSleepTierConfig(
        foregroundIdleMs = 15_000L,
        backgroundIdleMs = 0L,
        warmSpares = 0,
    )
    AppRuntimeStrategy.BALANCED -> CliSleepTierConfig(
        foregroundIdleMs = 120_000L,
        backgroundIdleMs = 60_000L,
        warmSpares = 1,
    )
    AppRuntimeStrategy.FAST -> CliSleepTierConfig(
        foregroundIdleMs = 900_000L,
        backgroundIdleMs = 900_000L,
        warmSpares = 2,
    )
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

        // Track background entry monotonically until foreground returns.
        val backgroundSince = if (snapshot.foreground) {
            previousBackgroundSinceMs = null
            null
        } else {
            val reported = snapshot.backgroundSinceMs ?: now
            val anchored = previousBackgroundSinceMs ?: reported
            previousBackgroundSinceMs = anchored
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

        val tier = cliSleepTierConfig(snapshot.strategy)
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
                !snapshot.foreground -> maxOf(usedAt, backgroundSince ?: now) + tier.backgroundIdleMs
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

/**
 * Unified per-CLI launch failure circuit-breaker (60s window, 3 failures trip).
 * First transient failure allows one short retry (500ms); repeated failures
 * trip the breaker to prevent background crash-loops.
 */
internal object CliLaunchCircuitBreaker {
    private const val WINDOW_MS = 60_000L
    private const val MAX_FAILURES_IN_WINDOW = 3
    private const val TRANSIENT_RETRY_DELAY_MS = 500L

    private val failuresByProvider = mutableMapOf<String, ArrayDeque<Long>>()

    @Synchronized
    fun isTripped(provider: String, nowMs: Long = SystemClock.elapsedRealtime()): Boolean {
        val key = provider.trim().lowercase(Locale.ROOT)
        val queue = failuresByProvider[key] ?: return false
        prune(queue, nowMs)
        return queue.size >= MAX_FAILURES_IN_WINDOW
    }

    /**
     * Records a launch failure and returns the transient retry delay (500ms) only
     * on the first failure in the window; returns null once further automatic
     * retries should stop.
     */
    @Synchronized
    fun recordFailure(provider: String, nowMs: Long = SystemClock.elapsedRealtime()): Long? {
        val key = provider.trim().lowercase(Locale.ROOT)
        val queue = failuresByProvider.getOrPut(key) { ArrayDeque() }
        prune(queue, nowMs)
        queue.addLast(nowMs)
        return if (queue.size == 1) TRANSIENT_RETRY_DELAY_MS else null
    }

    @Synchronized
    fun recordSuccess(provider: String) {
        failuresByProvider.remove(provider.trim().lowercase(Locale.ROOT))
    }

    @Synchronized
    fun resetForTests() {
        failuresByProvider.clear()
    }

    private fun prune(queue: ArrayDeque<Long>, nowMs: Long) {
        while (queue.isNotEmpty() && nowMs - queue.first() > WINDOW_MS) {
            queue.removeFirst()
        }
    }
}

internal fun extractLiveLocalProviders(inventory: JSONObject): Set<String> {
    val live = mutableSetOf<String>()

    fun hasLiveEntry(entries: List<NativeServiceEntry>): Boolean =
        entries.any { it.phase == NativeServicePhase.LIVE || it.phase == NativeServicePhase.STARTING }

    inventory.optJSONObject("codex")?.let { obj ->
        if (runCatching { hasLiveEntry(NativeServiceInventoryReader.codex(obj)) }.getOrDefault(false)) {
            live += "codex"
        }
    }
    inventory.optJSONObject("claude")?.let { obj ->
        if (runCatching { hasLiveEntry(NativeServiceInventoryReader.claude(obj)) }.getOrDefault(false)) {
            live += "claude"
        }
    }
    inventory.optJSONObject("opencode")?.let { obj ->
        if (runCatching { hasLiveEntry(NativeServiceInventoryReader.openCode(obj)) }.getOrDefault(false)) {
            live += "opencode"
        }
    }
    inventory.optJSONObject("paseo")?.let { obj ->
        if (runCatching { hasLiveEntry(NativeServiceInventoryReader.paseo(obj)) }.getOrDefault(false)) {
            live += "paseo"
        }
    }
    inventory.optJSONObject("dsh")?.optJSONArray("instances")?.let { rows ->
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            val phase = row.optString("phase")
            if (phase == "live" || phase == "starting" || row.optBoolean("running")) {
                live += "dsh"
                break
            }
        }
    }
    inventory.optJSONArray("agyHub")?.let { rows ->
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            if (row.optBoolean("bound") && row.optString("phase") == "starting") {
                live += "agy"
                break
            }
        }
    }
    return live
}

private const val SLEEP_TAG = "AndroidCliSleep"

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
        signal.startupWindowUntilMs,
        signal.trimMemoryEvents,
        signal.uiOperations,
        ProviderFocusLeaseStore.activeLeases,
        strategyFlow,
        RuntimeBindingInventory.activeAgentWork,
        RuntimeBindingInventory.pendingApprovalsActive,
        LocalCliJobs.busy,
        ComponentTasks.busy,
        terminalChanges,
    )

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
            val focus = signal.focus.value?.takeIf {
                headless == null && it.profile == profile && !it.remote
            }
            val protectedProviders = if (headless == null) {
                ProviderFocusLeaseStore.protectedProviders(activeRuntimeId).toSet()
            } else {
                emptySet()
            }

            val liveProviders = withContext(Dispatchers.IO) {
                runCatching { extractLiveLocalProviders(session.serviceInventory()) }
                    .getOrElse { emptySet() }
            }

            val now = SystemClock.elapsedRealtime()
            val plan = engine.evaluate(
                CliSleepSnapshot(
                    nowMs = now,
                    strategy = strategyFlow.value,
                    foreground = window.foreground,
                    backgroundSinceMs = window.backgroundSince,
                    pressure = window.pressure,
                    startupWindowUntilMs = signal.startupWindowUntilMs.value,
                    focusedProvider = focus?.agent?.name?.lowercase(Locale.ROOT),
                    protectedProviders = protectedProviders,
                    hostBusy = platformHostHasActiveWork(),
                    liveProviders = liveProviders,
                ),
            )

            var anyBusy = false
            for (provider in plan.dueProviders) {
                if (!session.isAlive || !isCurrentRustHost(session)) break
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        session.stopIdleCli(
                            provider = provider,
                            runtimeId = activeRuntimeId,
                            profile = profile,
                            idleAfterMs = 0L,
                        )
                    }.getOrNull()
                }
                if (result == null) {
                    engine.markBusy(provider, SystemClock.elapsedRealtime())
                    anyBusy = true
                } else if (result.stopped > 0) {
                    engine.markStopped(provider)
                    Log.i(SLEEP_TAG, "Idle-stopped $provider (stopped=${result.stopped})")
                } else if (result.busy) {
                    engine.markBusy(provider, SystemClock.elapsedRealtime())
                    anyBusy = true
                } else {
                    engine.markStopped(provider)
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
        collector.cancel()
        wakeChannel.close()
    }
}
