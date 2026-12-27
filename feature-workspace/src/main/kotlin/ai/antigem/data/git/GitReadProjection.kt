package ai.antigem.data.git

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** Cached presentation identity, never a substitute for a native mutation receipt. */
data class GitProjectionOwner(val scope: String, val runtimeId: String, val path: String)

data class GitReadState<V>(
    val snapshot: V? = null,
    val refreshing: Boolean = false,
    val error: Throwable? = null,
)

/** One bounded, read-only presentation cache; independent of the lifetime of a sheet. */
class GitReadProjection<K, V : Any>(
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val capacity: Int = 16,
) {
    private val lock = Any()
    private val entries = LinkedHashMap<K, GitReadState<V>>(16, 0.75f, true)
    private data class Flight<V>(val generation: Long, val result: Deferred<Result<V>>)
    private val flights = mutableMapOf<K, Flight<V>>()
    private var generation = 0L
    private val mutableStates = MutableStateFlow<Map<K, GitReadState<V>>>(emptyMap())
    val states = mutableStates.asStateFlow()

    fun observe(key: K) = states.map { it[key] }.distinctUntilChanged()

    private fun publish(key: K, state: GitReadState<V>) {
        entries[key] = state
        while (entries.size > capacity.coerceAtLeast(1)) {
            val oldest = entries.keys.firstOrNull { it !in flights } ?: break
            entries.remove(oldest)
        }
        mutableStates.value = entries.toMap()
    }

    suspend fun refresh(key: K, force: Boolean = false, read: suspend () -> Result<V>): Result<V> {
        val request = synchronized(lock) {
            val existing = flights[key]
            if (!force && existing != null) return@synchronized existing.result
            val ticket = ++generation
            val task = scope.async(start = CoroutineStart.LAZY) {
                val result = try {
                    read()
                } catch (cancelled: CancellationException) {
                    synchronized(lock) {
                        if (flights[key]?.generation == ticket) {
                            flights.remove(key)
                            publish(key, GitReadState(entries[key]?.snapshot))
                        }
                    }
                    throw cancelled
                } catch (failure: Throwable) {
                    Result.failure(failure)
                }
                synchronized(lock) {
                    if (flights[key]?.generation == ticket) {
                        flights.remove(key)
                        val previous = entries[key]
                        publish(key, GitReadState(result.getOrNull() ?: previous?.snapshot, error = result.exceptionOrNull()))
                    }
                }
                result
            }
            flights[key] = Flight(ticket, task)
            publish(key, GitReadState(entries[key]?.snapshot, refreshing = true))
            existing?.result?.cancel()
            task.start()
            task
        }
        return request.await()
    }
}
