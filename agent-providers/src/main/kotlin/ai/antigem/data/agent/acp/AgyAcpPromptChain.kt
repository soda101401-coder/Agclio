package ai.antigem.data.agent.acp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/**
 * AGY 1.5+ replaces the in-flight prompt with the user's next prompt.
 * Confined to the owning backend coroutine context; no new process or model request
 * is created except in response to the user's explicit send.
 */
internal class AgyAcpPromptChain(
    private val scope: CoroutineScope,
    private val send: suspend (JsonArray, () -> Unit) -> JsonObject,
    private val onReady: (Boolean) -> Unit,
    private val onSuperseded: (Result<JsonObject>) -> Unit,
) {
    private class Pending {
        var dispatched = false
        lateinit var response: Deferred<Result<JsonObject>>
    }

    private var current: Pending? = null
    private var awaiting: Pending? = null
    private var finished = false
    var hasSuccessor = false
        private set

    val canSteer: Boolean
        get() = current?.let { it === awaiting && it.dispatched && !it.response.isCompleted } == true

    /** Admit at most one successor until the superseded request has settled. */
    fun start(content: JsonArray, onSettled: ((JsonObject?) -> Unit)? = null): Boolean {
        if (finished || (current != null && !canSteer)) return false
        val next = Pending()
        next.response = scope.async(start = CoroutineStart.LAZY) {
            var reply: JsonObject? = null
            try {
                Result.success(send(content) {
                    next.dispatched = true
                    onReady(canSteer)
                }.also { reply = it })
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Result.failure(failure)
            } finally {
                onSettled?.invoke(reply)
            }
        }
        if (current != null) hasSuccessor = true
        current = next
        if (awaiting == null) awaiting = next
        onReady(false)
        next.response.start()
        return true
    }

    /** Only the latest admitted native request may finish the logical chat run. */
    suspend fun awaitFinal(): JsonObject {
        var pending = checkNotNull(awaiting)
        while (true) {
            val result = pending.response.await()
            val latest = checkNotNull(current)
            if (latest === pending) {
                finished = true
                current = null
                awaiting = null
                onReady(false)
                return result.getOrThrow()
            }
            onSuperseded(result)
            awaiting = latest
            pending = latest
            onReady(canSteer)
        }
    }
}
