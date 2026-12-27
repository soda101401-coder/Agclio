package ai.antigem.data.session

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.produce
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlin.random.Random

/**
 * Default fixed-window coalescing interval for high-frequency streaming deltas (~25 fps,
 * well inside 60 Hz / 120 Hz Compose frame budgets without perceived typing lag).
 */
internal const val DEFAULT_STREAM_COALESCE_WINDOW_MS = 40L

/**
 * Returns true when transitioning from [previous] to [next] represents a user-visible
 * control/lifecycle change that must bypass streaming coalescing with 0 ms delay.
 */
internal fun isUrgentSessionSnapshotTransition(
    previous: SessionSnapshot?,
    next: SessionSnapshot,
): Boolean {
    if (previous == null) return true
    if (previous.key != next.key || previous.bridgeEpoch != next.bridgeEpoch) return true
    if (previous.runState.phase != next.runState.phase) return true
    if (previous.runState.error != next.runState.error) return true
    if (previous.pendingApprovals != next.pendingApprovals) return true
    if (previous.plans != next.plans) return true
    if (previous.subagents != next.subagents) return true
    if (previous.configOptions != next.configOptions) return true
    if (previous.canonicalMeta != next.canonicalMeta) return true
    return false
}

/**
 * Fixed-window leading-edge + trailing-edge coalescer with immediate urgent bypass.
 *
 * - First frame (and first frame after a quiet window) emits immediately (0 ms delay).
 * - Urgent transitions (phase change, error, approval, plan/config/meta change) emit
 *   immediately and clear any pending coalesced frame.
 * - Non-urgent streaming deltas arriving inside an active [windowMs] window are coalesced
 *   into a single trailing emission when the fixed window expires (never sliding the
 *   deadline like `debounce`).
 * - When upstream completes or fails, any pending trailing frame is flushed immediately
 *   before closing/propagating the exception (never dropping the final frame like `sample`).
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun <T> Flow<T>.coalesceByWindow(
    windowMs: Long = DEFAULT_STREAM_COALESCE_WINDOW_MS,
    isUrgent: (previous: T?, next: T) -> Boolean,
): Flow<T> = channelFlow {
    require(windowMs > 0L) { "windowMs must be positive" }

    val upstream = produce(capacity = Channel.UNLIMITED) {
        this@coalesceByWindow.collect { send(it) }
    }
    val windowTicks = Channel<Unit>(capacity = Channel.CONFLATED)

    var lastEmitted: T? = null
    var pending: T? = null
    var hasPending = false
    var windowJob: kotlinx.coroutines.Job? = null

    fun startWindow() {
        windowJob?.cancel()
        // Drain any stale tick before starting a new fixed window
        windowTicks.tryReceive()
        windowJob = launch {
            delay(windowMs)
            windowTicks.trySend(Unit)
        }
    }

    suspend fun emitNow(value: T) {
        send(value)
        lastEmitted = value
        pending = null
        hasPending = false
    }

    try {
        while (true) {
            if (windowJob == null) {
                val result = upstream.receiveCatching()
                if (result.isClosed) {
                    result.exceptionOrNull()?.let { throw it }
                    break
                }
                emitNow(result.getOrThrow())
                startWindow()
            } else {
                var finished = false
                var upstreamError: Throwable? = null
                select<Unit> {
                    upstream.onReceiveCatching { result ->
                        if (result.isClosed) {
                            upstreamError = result.exceptionOrNull()
                            finished = true
                            return@onReceiveCatching
                        }
                        val next = result.getOrThrow()
                        if (isUrgent(lastEmitted, next)) {
                            emitNow(next)
                            startWindow()
                        } else {
                            pending = next
                            hasPending = true
                        }
                    }
                    windowTicks.onReceive {
                        windowJob = null
                        if (hasPending) {
                            @Suppress("UNCHECKED_CAST")
                            emitNow(pending as T)
                            startWindow()
                        }
                    }
                }
                if (finished) {
                    if (hasPending) {
                        @Suppress("UNCHECKED_CAST")
                        emitNow(pending as T)
                    }
                    upstreamError?.let { throw it }
                    break
                }
            }
        }
    } finally {
        windowJob?.cancel()
        windowTicks.close()
    }
}

internal fun Flow<SessionSnapshot>.coalesceSessionSnapshots(
    windowMs: Long = DEFAULT_STREAM_COALESCE_WINDOW_MS,
): Flow<SessionSnapshot> = coalesceByWindow(
    windowMs = windowMs,
    isUrgent = ::isUrgentSessionSnapshotTransition,
)

/**
 * Full-jitter exponential backoff (`random(0, min(capMs, baseMs * 2^attempt))`) with a
 * minimum floor to prevent 0 ms tight-spin reconnects on instant local drops.
 */
internal fun computeFullJitterBackoffMs(
    attempt: Int,
    baseMs: Long = 1_000L,
    capMs: Long = 30_000L,
    minFloorMs: Long = 100L,
    randomDouble: () -> Double = { Random.nextDouble() },
): Long {
    val clampedAttempt = attempt.coerceIn(0, 10)
    val ceiling = minOf(capMs, baseMs shl clampedAttempt).coerceAtLeast(minFloorMs)
    val sampled = (ceiling * randomDouble().coerceIn(0.0, 1.0)).toLong()
    return sampled.coerceIn(minFloorMs, ceiling)
}
