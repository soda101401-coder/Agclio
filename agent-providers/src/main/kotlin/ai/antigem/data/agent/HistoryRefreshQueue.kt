package ai.antigem.data.agent

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Coalesce catalog invalidations per environment, keeping the latest instance.
 * All queue state is confined to the backend's serialized worker.
 */
internal class HistoryRefreshQueue<T>(
    private val scope: CoroutineScope,
    private val worker: CoroutineDispatcher,
    private val keyOf: (T) -> String,
    private val refresh: suspend (T) -> Unit,
    private val debounceMs: Long = 700,
) {
    private class Request<T>(val target: T)
    private val pending = mutableMapOf<String, Request<T>>()
    private val jobs = mutableMapOf<String, Job>()

    fun schedule(target: T) {
        scope.launch(worker) {
            val key = keyOf(target)
            pending[key] = Request(target)
            if (jobs[key]?.isActive == true) return@launch
            val job = scope.launch(worker, start = CoroutineStart.LAZY) {
                try {
                    while (true) {
                        delay(debounceMs)
                        val request = pending.remove(key) ?: break
                        refresh(request.target)
                        if (key !in pending) break
                    }
                } finally {
                    if (jobs[key] === currentCoroutineContext()[Job]) {
                        jobs.remove(key)
                        pending.remove(key)
                    }
                }
            }
            jobs[key] = job
            job.start()
        }
    }

    fun cancel() {
        scope.launch(worker) {
            val old = jobs.values.toList()
            jobs.clear()
            pending.clear()
            old.forEach { it.cancel() }
        }
    }
}

/** Shared read cadence and per-owner serialization; adapters still validate and publish native history. */
internal class HistoryReadTracker<T>(
    private val keyOf: (T) -> String,
    private val sameOwner: (T, T) -> Boolean,
    private val clock: () -> Long = android.os.SystemClock::elapsedRealtimeNanos,
) {
    private val locks = ConcurrentHashMap<String, Mutex>()
    private val lastRead = ConcurrentHashMap<String, Pair<T, Long>>()

    fun isDue(target: T, active: Boolean, now: Long): Boolean {
        val previous = lastRead[keyOf(target)]
        val interval = if (active) 60_000_000_000L else 300_000_000_000L
        return previous == null || !sameOwner(previous.first, target) || now - previous.second >= interval
    }

    suspend fun refreshAll(targets: Iterable<T>, refresh: suspend (T) -> Unit, active: ((T) -> Boolean)? = null) = coroutineScope {
        val now = clock()
        targets.forEach { if (active == null || isDue(it, active(it), now)) launch { refresh(it) } }
        Unit
    }

    suspend fun refresh(target: T, valid: suspend () -> Boolean, read: suspend (Long) -> Unit) {
        val requestedAt = clock()
        val key = keyOf(target)
        locks.computeIfAbsent(key) { Mutex() }.withLock {
            if (!valid()) return@withLock
            val previous = lastRead[key]
            if (previous != null && sameOwner(previous.first, target) && previous.second >= requestedAt) return@withLock
            read(clock())
        }
    }

    fun record(target: T, startedAt: Long) { lastRead[keyOf(target)] = target to startedAt }
    fun clear() = lastRead.clear()
}
