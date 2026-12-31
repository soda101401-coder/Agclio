package com.agclio.data.session

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.produce
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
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
    if (previous.historyWindow != next.historyWindow) return true
    if (previous.runState.phase != next.runState.phase ||
        previous.runState.activeTurnId != next.runState.activeTurnId) return true
    if (previous.nativeExt !== next.nativeExt && previous.nativeTerminalReceipt() != next.nativeTerminalReceipt()) return true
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

    // Session snapshots include the cumulative transcript. Keep at most one
    // handoff while the UI consumer is busy; the original StateFlow already
    // owns the latest cumulative snapshot (native deltas are not discarded).
    val upstream = produce(capacity = Channel.RENDEZVOUS) {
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
                    // select is biased toward its first ready clause. A
                    // continuous producer must not starve the fixed window.
                    windowTicks.onReceive {
                        windowJob = null
                        if (hasPending) {
                            @Suppress("UNCHECKED_CAST")
                            emitNow(pending as T)
                            startWindow()
                        }
                    }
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
}.buffer(Channel.RENDEZVOUS)

/** Disconnection is a transport fact, not a native completion. The socket
 * rejects all later frames before publishing disconnect; drain its latest
 * accepted full snapshot before the supervised collector is abandoned. */
internal suspend fun SessionStream.collectUntilDisconnect(
    publish: suspend (SessionSnapshot) -> Unit,
): StreamDisconnect = coroutineScope {
    var delivered: SessionSnapshot? = null
    suspend fun publishLatest(value: SessionSnapshot) {
        val previous = delivered
        if (previous?.key == value.key && previous.bridgeEpoch == value.bridgeEpoch &&
            (previous.revision > value.revision || previous.revision == value.revision &&
                (previous.historyWindow?.beforeCount ?: 0) <= (value.historyWindow?.beforeCount ?: 0))) return
        publish(value)
        delivered = value
    }
    val job = launch {
        snapshot.filterNotNull().coalesceSessionSnapshots().collect(::publishLatest)
    }
    val terminal = disconnect.filterNotNull().first()
    job.cancelAndJoin()
    // A gap invalidates an incremental base, so a null snapshot must stay null.
    // No fabricated completion or cross-owner state is emitted.
    snapshot.value?.let { publishLatest(it) }
    terminal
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
