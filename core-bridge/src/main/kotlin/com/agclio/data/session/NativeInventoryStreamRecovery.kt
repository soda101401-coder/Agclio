package com.agclio.data.session

import com.agclio.data.remote.AgyBridgeService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.takeWhile

/** Only transport edges and native inventory invalidations, never inferred inventory content. */
sealed interface NativeInventorySignal<out T> {
    data object Ready : NativeInventorySignal<Nothing>
    data object Stop : NativeInventorySignal<Nothing>
    data class Invalidated<T>(val value: T) : NativeInventorySignal<T>
}

/** Reconnect a visible inventory observer, not the provider or CLI process. */
fun <T> recoverNativeInventoryStream(
    current: () -> Boolean,
    connect: () -> Flow<NativeInventorySignal<T>>,
    resync: () -> T?,
): Flow<T> = recoverNativeInventoryStream(current, connect, resync,
    backoff = { delay(computeFullJitterBackoffMs(it)) })

internal fun <T> recoverNativeInventoryStream(
    current: () -> Boolean,
    connect: () -> Flow<NativeInventorySignal<T>>,
    resync: () -> T?,
    backoff: suspend (Int) -> Unit,
    elapsedMs: () -> Long = { System.nanoTime() / 1_000_000L },
): Flow<T> = flow {
    var attempt = 0
    while (current()) {
        var stopped = false
        var readyAt: Long? = null
        // catch is upstream only: cancellation and errors in a UI inventory read never retry the socket.
        flow { emitAll(connect()) }.catch { failure ->
            if (failure is CancellationException || failure !is Exception) throw failure
            val rejected = failure as? AgyBridgeService.HubUpgradeRejected
            if (rejected?.code in setOf(400, 401, 403, 404, 409, 410)) stopped = true
        }.takeWhile { signal ->
            if (!current() || signal == NativeInventorySignal.Stop) {
                stopped = true
                false
            } else true
        }.collect { signal ->
            when (signal) {
                NativeInventorySignal.Ready -> {
                    if (readyAt == null) {
                        readyAt = elapsedMs()
                        // First attachment closes the page-entry race, reattachment repairs missed events.
                        if (current()) resync()?.let { if (current()) emit(it) }
                    }
                }
                is NativeInventorySignal.Invalidated -> if (current()) emit(signal.value)
                NativeInventorySignal.Stop -> Unit
            }
        }
        if (stopped || !current()) break
        // EOF, abnormal close and upstream failure all reconnect on the same owner.
        // A zero-duration handshake does not reset the backoff and create a tight retry loop.
        if (readyAt?.let { elapsedMs() - it >= 30_000L } == true) attempt = 0
        backoff(attempt)
        attempt = (attempt + 1).coerceAtMost(10)
    }
}

/** Keep one pending invalidation for this visible inventory while its initial read or user action
 * is busy. Only in-scope events enter the queue; consume must validate the owner again before IO.
 * Cancellation of the page cancels the source and idle wait, with no timer or deferred global work. */
suspend fun <T : Any> Flow<T>.collectConflatedInventoryChanges(
    matches: suspend (T) -> Boolean,
    awaitIdle: suspend () -> Unit,
    consume: suspend (T) -> Unit,
) = coroutineScope {
    val pending = Channel<T>(Channel.CONFLATED)
    launch {
        try { collect { if (matches(it)) pending.send(it) } }
        finally { pending.close() }
    }
    for (first in pending) {
        awaitIdle()
        // The event held across the busy window is superseded by the last queued match.
        val latest = pending.tryReceive().getOrNull() ?: first
        consume(latest)
    }
}
