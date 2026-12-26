package ai.antigem.data.local

import android.content.Context
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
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
 * 1. Frontend-originated local wakes execute directly in Android without a
 *    redundant `APP -> Rust /api/v2/providers/prewarm -> HostRequest(prepare) -> APP`
 *    round-trip.
 * 2. Concurrent wake callers share the same in-flight launch instead of racing
 *    to spawn duplicate processes.
 * 3. All providers share [CliLaunchCircuitBreaker] (one 500ms transient retry,
 *    tripping after 3 failures within 60s; explicit user reconnect resets it).
 */
object LocalProviderWakeCoordinator {
    internal data class WakeKey(
        val profile: String,
        val runtimeId: String,
        val provider: String,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlight = ConcurrentHashMap<WakeKey, Deferred<RuntimeBridgeHooks.SessionHostReceipt>>()

    suspend fun ensureReady(
        context: Context,
        provider: String,
        profile: String,
        runtimeId: String,
        cwd: String? = null,
        intent: JSONObject = JSONObject(),
        allowBypassBreaker: Boolean = false,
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
            allowBypassBreaker = allowBypassBreaker,
            stillValid = stillValid,
            launcher = { RuntimeBridgeHooks.executeSessionHostCapability(context.applicationContext, request) },
        )
    }

    internal suspend fun <T> ensureReadyInternal(
        key: WakeKey,
        allowBypassBreaker: Boolean = false,
        stillValid: () -> Boolean = { true },
        transientDelayMs: Long? = null,
        launcher: suspend () -> T,
    ): T {
        if (allowBypassBreaker) {
            CliLaunchCircuitBreaker.recordSuccess(key.provider)
        } else if (CliLaunchCircuitBreaker.isTripped(key.provider)) {
            throw IllegalStateException(
                "Provider ${key.provider} failed repeatedly; retry explicitly after checking login or environment",
            )
        }

        @Suppress("UNCHECKED_CAST")
        val existing = inFlight[key] as? Deferred<T>
        if (existing != null && existing.isActive) {
            return existing.await()
        }

        val created: Deferred<T> = scope.async {
            try {
                try {
                    launcher()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (firstFailure: Exception) {
                    val retryDelay = CliLaunchCircuitBreaker.recordFailure(key.provider)
                    if (retryDelay != null && stillValid()) {
                        delay(transientDelayMs ?: retryDelay)
                        check(stillValid()) { "Local wake scope changed before retry" }
                        try {
                            launcher()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (secondFailure: Exception) {
                            CliLaunchCircuitBreaker.recordFailure(key.provider)
                            throw secondFailure
                        }
                    } else {
                        throw firstFailure
                    }
                }.also {
                    CliLaunchCircuitBreaker.recordSuccess(key.provider)
                }
            } finally {
                inFlight.remove(key)
            }
        }

        @Suppress("UNCHECKED_CAST")
        val raceWinner = inFlight.putIfAbsent(key, created as Deferred<RuntimeBridgeHooks.SessionHostReceipt>)
        if (raceWinner != null) {
            created.cancel()
            @Suppress("UNCHECKED_CAST")
            return (raceWinner as Deferred<T>).await()
        }
        return created.await()
    }

    internal fun resetForTests() {
        inFlight.values.forEach { it.cancel() }
        inFlight.clear()
        CliLaunchCircuitBreaker.resetForTests()
    }
}
