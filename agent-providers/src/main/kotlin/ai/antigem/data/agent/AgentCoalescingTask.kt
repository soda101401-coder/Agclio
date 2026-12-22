package ai.antigem.data.agent

import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Leading + trailing coalescing task: emits the first event immediately (0ms delay)
 * when outside the cooldown window, then coalesces rapid bursts within [intervalMs]
 * and flushes a trailing update if more events arrived during cooldown.
 */
internal class AgentCoalescingTask(
    private val scope: CoroutineScope,
    private val context: CoroutineContext,
    private val intervalMs: Long,
    private val action: suspend () -> Unit,
) {
    private val lock = Any()
    private var pending: Job? = null
    private var running = false
    private var dirty = false
    @Volatile
    private var lastRunAtNs: Long = 0L

    fun schedule() {
        val jobToStart: Job = synchronized(lock) {
            dirty = true
            if (running && pending?.isCancelled != true && pending?.isCompleted != true) return
            val intervalNs = intervalMs * 1_000_000L
            val elapsedNs = System.nanoTime() - lastRunAtNs
            val initialDelayMs = if (lastRunAtNs == 0L || elapsedNs >= intervalNs) 0L
            else ((intervalNs - elapsedNs) / 1_000_000L).coerceAtLeast(1L)
            running = true
            var created: Job? = null
            val job = scope.launch(context, start = CoroutineStart.LAZY) {
                try {
                    if (initialDelayMs > 0L) delay(initialDelayMs)
                    while (true) {
                        val shouldRun = synchronized(lock) {
                            if (dirty) {
                                dirty = false
                                true
                            } else {
                                if (pending === created) {
                                    running = false
                                    pending = null
                                }
                                false
                            }
                        }
                        if (!shouldRun) break
                        val startedAtNs = System.nanoTime()
                        lastRunAtNs = startedAtNs
                        action()
                        if (intervalMs > 0L) {
                            val elapsedMs = (System.nanoTime() - startedAtNs) / 1_000_000L
                            val remainingMs = (intervalMs - elapsedMs).coerceAtLeast(0L)
                            if (remainingMs > 0L) {
                                delay(remainingMs)
                            }
                        }
                    }
                } finally {
                    synchronized(lock) {
                        if (pending === created) {
                            running = false
                            pending = null
                        }
                    }
                }
            }
            created = job
            pending = job
            job
        }
        if (!jobToStart.start()) {
            synchronized(lock) {
                if (pending === jobToStart && (jobToStart.isCancelled || jobToStart.isCompleted)) {
                    running = false
                    pending = null
                }
            }
        }
    }

    fun cancel() {
        val jobToCancel = synchronized(lock) {
            dirty = false
            running = false
            val current = pending
            pending = null
            current
        }
        jobToCancel?.cancel()
    }
}
