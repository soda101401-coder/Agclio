package com.agclio.data.automation

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Event-driven UI settle wait: waits up to [initialWaitMs] for the first UI change, then
 * settles as soon as no further event arrives for [quietMs], bounded overall by [maxMs].
 */
internal suspend fun awaitUiIdle(
    signals: StateFlow<Long>,
    quietMs: Long = 160L,
    initialWaitMs: Long = quietMs.coerceAtMost(300L),
    maxMs: Long = 1_500L,
    nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
    baseline: Long = signals.value,
) {
    if (maxMs <= 0L || quietMs <= 0L) return
    val deadline = nowMs() + maxMs
    if (signals.value == baseline) {
        val firstWait = minOf(initialWaitMs.coerceAtLeast(1L), maxMs)
        val firstChange = withTimeoutOrNull(firstWait) { signals.first { it != baseline } }
        if (firstChange == null) return
    }

    while (true) {
        currentCoroutineContext().ensureActive()
        val remaining = deadline - nowMs()
        if (remaining <= 0L) return
        val seen = signals.value
        val next = withTimeoutOrNull(minOf(quietMs, remaining)) { signals.first { it != seen } }
        if (next == null) return
    }
}

/** Include events delivered during dispatch, without waiting for activity on other displays. */
internal suspend fun AutomationAccessibilityService.awaitMotionIdle(before: Long) {
    val start = System.nanoTime()
    awaitDisplaySettle(mainDisplayChanges, before)
    android.util.Log.d("AndroidPhoneHost", "display=0 motionIdleMs=${(System.nanoTime() - start) / 1_000_000}")
}

internal suspend fun awaitDisplaySettle(changes: StateFlow<Long>, before: Long) =
    awaitUiIdle(changes, quietMs = 80L, initialWaitMs = 120L, maxMs = 450L, baseline = before)

/** See an event as a reason to test again, never as proof that the condition is true. */
internal suspend fun awaitGuiCondition(
    signals: StateFlow<Long>, timeoutMs: Long, checkAccess: () -> Unit, ready: () -> Boolean
): Boolean = withTimeoutOrNull(timeoutMs) {
    var satisfied = false
    while (!satisfied) {
        currentCoroutineContext().ensureActive()
        checkAccess()
        val seen = signals.value
        satisfied = ready()
        if (!satisfied) {
            // Some controls do not emit events. Bound the fallback, not the normal response.
            withTimeoutOrNull(250L) { signals.first { it != seen } }
        }
    }
    checkAccess()
    true
} ?: false

internal data class GuiBatchResult(
    val completed: Int, val stopped: String? = null, val readback: String? = null
)

internal suspend fun runGuiBatch(
    size: Int, checkTarget: () -> Unit, perform: suspend (Int) -> Unit, readback: (() -> String)?
): GuiBatchResult {
    var completed = 0
    return try {
        val success = withTimeoutOrNull(20_000L) {
            currentCoroutineContext().ensureActive()
            checkTarget()
            repeat(size) { index ->
                currentCoroutineContext().ensureActive()
                perform(index)
                completed++
                // This boundary also precedes the next step or readback, with no suspension in between.
                checkTarget()
            }
            currentCoroutineContext().ensureActive()
            val snapshot = readback?.invoke()
            if (readback != null) checkTarget()
            currentCoroutineContext().ensureActive()
            GuiBatchResult(completed, readback = snapshot)
        }
        success ?: GuiBatchResult(completed, "Batch timeout; do not replay.")
    } catch (e: CancellationException) {
        throw e
    } catch (e: GuiBatchStop) {
        GuiBatchResult(completed, e.message)
    } catch (_: Exception) {
        GuiBatchResult(completed, "Could not verify the screen. Do not replay.")
    }
}

internal class GuiBatchStop(message: String) : IllegalStateException(message)
