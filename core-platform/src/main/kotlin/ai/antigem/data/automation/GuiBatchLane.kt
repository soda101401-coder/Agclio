package ai.antigem.data.automation

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** See an event as a reason to test again, never as proof that the condition is true. */
internal suspend fun awaitGuiCondition(
    signals: StateFlow<Long>, timeoutMs: Long, checkAccess: () -> Unit, ready: () -> Boolean
): Boolean = withTimeoutOrNull(timeoutMs) {
    var satisfied = false
    while (!satisfied) {
        currentCoroutineContext().ensureActive()
        checkAccess()
        val seen = signals.value
        satisfied = ready()
        if (!satisfied) {
            // Some controls do not emit events. Bound the fallback, not the normal response.
            withTimeoutOrNull(250L) { signals.first { it != seen } }
        }
    }
    checkAccess()
    true
} ?: false

internal data class GuiBatchResult(
    val completed: Int, val stopped: String? = null, val readback: String? = null
)

internal suspend fun runGuiBatch(
    size: Int, checkTarget: () -> Unit, perform: suspend (Int) -> Unit, readback: (() -> String)?
): GuiBatchResult {
    var completed = 0
    return try {
        val success = withTimeoutOrNull(20_000L) {
            repeat(size) { index ->
                currentCoroutineContext().ensureActive()
                checkTarget()
                perform(index)
                completed++
                checkTarget()
            }
            currentCoroutineContext().ensureActive()
            checkTarget()
            val snapshot = readback?.invoke()
            checkTarget()
            currentCoroutineContext().ensureActive()
            GuiBatchResult(completed, readback = snapshot)
        }
        success ?: GuiBatchResult(completed, "Batch timeout; do not replay.")
    } catch (e: CancellationException) {
        throw e
    } catch (e: GuiBatchStop) {
        GuiBatchResult(completed, e.message)
    } catch (_: Exception) {
        GuiBatchResult(completed, "Could not verify the screen. Do not replay.")
    }
}

internal class GuiBatchStop(message: String) : IllegalStateException(message)
