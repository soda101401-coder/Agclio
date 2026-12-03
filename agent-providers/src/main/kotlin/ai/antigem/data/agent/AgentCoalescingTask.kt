package ai.antigem.data.agent

import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Runs one delayed application-layer task at a time, using the caller's coroutine context. */
internal class AgentCoalescingTask(
    private val scope: CoroutineScope,
    private val context: CoroutineContext,
    private val intervalMs: Long,
    private val action: suspend () -> Unit,
) {
    private var pending: Job? = null

    fun schedule() {
        if (pending?.isActive == true) return
        pending = scope.launch(context) {
            delay(intervalMs)
            action()
        }
    }

    fun cancel() {
        pending?.cancel()
        pending = null
    }
}
