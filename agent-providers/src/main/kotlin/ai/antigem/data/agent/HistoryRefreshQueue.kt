package ai.antigem.data.agent

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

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
