package com.agclio.core.video

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Recover only a capture attempt, not an exception from closing its decoder. */
internal suspend fun tryFrameBatch(block: suspend () -> Unit): Exception? = try {
    block()
    null
} catch (timeout: TimeoutCancellationException) {
    // A per-seek timeout is recoverable; a timeout of the owning job is not.
    currentCoroutineContext().ensureActive()
    timeout
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Exception) {
    currentCoroutineContext().ensureActive()
    failure
}

/** The batch callback owns and releases its decoder before a missing timestamp is retried. */
internal suspend fun <T> collectFrameBatch(
    times: List<Long>,
    recycle: (T) -> Unit,
    batch: suspend (LinkedHashMap<Long, T>) -> Unit,
    single: suspend (Long) -> T,
): LinkedHashMap<Long, T> {
    val results = LinkedHashMap<Long, T>(times.size)
    var complete = false
    try {
        if (times.size > 1) batch(results)
        for (time in times) {
            currentCoroutineContext().ensureActive()
            if (!results.containsKey(time)) results[time] = single(time)
        }
        complete = true
        return results
    } finally {
        if (!complete) results.values.forEach(recycle)
    }
}
