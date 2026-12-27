package ai.antigem.data.local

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
 * 1. Frontend-originated local wakes execute directly in Android without a
 *    redundant `APP -> Rust /api/v2/providers/prewarm -> HostRequest(prepare) -> APP`
 *    round-trip.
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
    private val inFlight = ConcurrentHashMap<WakeKey, Deferred<*>>()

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
        while (true) {
            val existing = inFlight[key]
            if (existing != null) {
                if (existing.isCompleted) {
                    inFlight.remove(key, existing)
                    continue
                }
                @Suppress("UNCHECKED_CAST")
                return (existing as Deferred<T>).await()
            }

            // Register the lazy flight before any launcher can complete. The
            // completion callback removes only this exact flight, never its successor.
            val created = scope.async(start = CoroutineStart.LAZY) {
                try {
                    launcher()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    if (!stillValid()) throw failure
                    delay(transientDelayMs ?: 500L)
                    check(stillValid()) { "Local wake scope changed before retry" }
                    launcher()
                }
            }
            val raceWinner = inFlight.putIfAbsent(key, created)
            if (raceWinner == null) {
                created.invokeOnCompletion { inFlight.remove(key, created) }
                return created.await()
            }
            created.cancel()
        }
    }

    internal fun resetForTests() {
        inFlight.values.forEach { it.cancel() }
        inFlight.clear()
    }
}
