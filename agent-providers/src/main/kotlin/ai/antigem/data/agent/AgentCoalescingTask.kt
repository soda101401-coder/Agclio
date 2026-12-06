package ai.antigem.data.agent

import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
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
    private var pending: Job? = null
    private val dirty = AtomicBoolean(false)
    @Volatile
    private var lastRunAtNs: Long = 0L

    fun schedule() {
        dirty.set(true)
        if (pending?.isActive == true) return
        val intervalNs = intervalMs * 1_000_000L
        val elapsedNs = System.nanoTime() - lastRunAtNs
        val initialDelayMs = if (lastRunAtNs == 0L || elapsedNs >= intervalNs) 0L
        else ((intervalNs - elapsedNs) / 1_000_000L).coerceAtLeast(1L)
        pending = scope.launch(context) {
            if (initialDelayMs > 0L) delay(initialDelayMs)
            while (dirty.getAndSet(false)) {
                lastRunAtNs = System.nanoTime()
                action()
                if (intervalMs > 0L) {
                    delay(intervalMs)
                }
            }
        }
    }

    fun cancel() {
        dirty.set(false)
        pending?.cancel()
        pending = null
    }
}
