package ai.antigem.data.agent

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Coalesces frequent transcript changes before publishing the latest UI projection.
 * Each provider retains its own projection, worker and publication interval.
 */
internal class ChatProjectionScheduler(
    private val scope: CoroutineScope,
    private val worker: CoroutineDispatcher,
    private val intervalMs: Long,
    private val publish: () -> Unit,
) {
    private var pending: Job? = null

    fun schedule() {
        if (pending?.isActive == true) return
        pending = scope.launch(worker) {
            delay(intervalMs)
            publish()
        }
    }

    fun cancel() {
        pending?.cancel()
        pending = null
    }
}
