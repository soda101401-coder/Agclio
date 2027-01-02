package com.agclio.data.local

import android.content.Context
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import org.json.JSONObject

/**
 * SingleFlight coordinator for all Android-local CLI wake/launch requests.
 *
 * Unifies boot staggered startup, model-switch / typing prewarm, settings-page
 * focus wakes, explicit user reconnect, and Rust-triggered `prepare` fallbacks
 * into one deduplicated `(profile, runtimeId, provider)` flight so:
 * 1. Frontend-originated local wakes execute directly in Android, without
 *    sending a round-trip prepare request through the bridge.
 * 2. Concurrent wake callers share the same in-flight launch instead of racing
 *    to spawn duplicate processes.
 * 3. A failed launch permits one short, scope-valid transient retry; a later
 *    request always executes the actual launcher instead of a global failure gate.
 */
object LocalProviderWakeCoordinator {
    internal data class WakeKey(
        val profile: String,
        val runtimeId: String,
        val provider: String,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private class RetryInterest {
        private val waiters = mutableMapOf<Any, () -> Boolean>()
        private var accepting = true
        @Synchronized fun add(waiter: Any, valid: () -> Boolean): Boolean {
            if (!accepting) return false
            waiters[waiter] = valid
            return true
        }
        @Synchronized fun remove(waiter: Any) { waiters.remove(waiter) }
        @Synchronized fun hasCurrentWaiter(): Boolean {
            if (!accepting) return false
            if (waiters.values.any { runCatching(it).getOrDefault(false) }) return true
            // A late real prepare must join a fresh flight after this one settles,
            // not inherit a speculative retry decision that has already closed.
            accepting = false
            return false
        }
    }
    private class WakeFlight<T>(val result: Deferred<T>, val interest: RetryInterest)
    private val inFlight = ConcurrentHashMap<WakeKey, WakeFlight<*>>()

    suspend fun ensureReady(
        context: Context,
        provider: String,
        profile: String,
        runtimeId: String,
        cwd: String? = null,
        intent: JSONObject = JSONObject(),
        stillValid: () -> Boolean = { true },
    ): RuntimeBridgeHooks.SessionHostReceipt {
        val normalizedProvider = provider.trim().lowercase(Locale.ROOT)
        require(normalizedProvider.isNotEmpty()) { "Provider must not be blank" }
        val request = JSONObject()
            .put("kind", "prepare")
            .put("provider", normalizedProvider)
            .put("profile", profile)
            .put("intent", intent)
        if (runtimeId.isNotBlank()) request.put("runtimeId", runtimeId)
        cwd?.takeIf(String::isNotBlank)?.let { request.put("cwd", it) }

        return ensureReadyInternal(
            key = WakeKey(profile = profile, runtimeId = runtimeId, provider = normalizedProvider),
            stillValid = stillValid,
            launcher = { RuntimeBridgeHooks.executeSessionHostCapability(context.applicationContext, request) },
        )
    }

    internal suspend fun <T> ensureReadyInternal(
        key: WakeKey,
        stillValid: () -> Boolean = { true },
        transientDelayMs: Long? = null,
        launcher: suspend () -> T,
    ): T {
        val waiter = Any()
        while (true) {
            val existing = inFlight[key]
            if (existing != null) {
                if (existing.result.isCompleted) {
                    inFlight.remove(key, existing)
                    continue
                }
                if (!existing.interest.add(waiter, stillValid)) {
                    existing.result.join()
                    inFlight.remove(key, existing)
                    continue
                }
                try {
                    @Suppress("UNCHECKED_CAST")
                    return (existing.result as Deferred<T>).await()
                } finally {
                    existing.interest.remove(waiter)
                }
            }

            // Every concurrent owner retains its own retry interest. A UI focus
            // may disappear while a real host prepare is waiting on this flight.
            val interest = RetryInterest().apply { add(waiter, stillValid) }
            // Register the lazy flight before any launcher can complete. The
            // completion callback removes only this exact flight, never its successor.
            val created = scope.async(start = CoroutineStart.LAZY) {
                try {
                    launcher()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    if (!interest.hasCurrentWaiter()) throw failure
                    delay(transientDelayMs ?: 500L)
                    check(interest.hasCurrentWaiter()) { "Local wake scope changed before retry" }
                    launcher()
                }
            }
            val flight = WakeFlight(created, interest)
            val raceWinner = inFlight.putIfAbsent(key, flight)
            if (raceWinner == null) {
                created.invokeOnCompletion { inFlight.remove(key, flight) }
                try {
                    return created.await()
                } finally {
                    interest.remove(waiter)
                }
            }
            created.cancel()
        }
    }

    internal fun resetForTests() {
        inFlight.values.forEach { it.result.cancel() }
        inFlight.clear()
    }
}
