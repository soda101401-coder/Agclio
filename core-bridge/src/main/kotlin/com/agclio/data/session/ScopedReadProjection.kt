package com.agclio.data.session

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

data class ScopedReadState<V>(
    val snapshot: V? = null,
    val refreshing: Boolean = false,
    val error: Throwable? = null,
)

/** One bounded, read-only presentation cache; independent of the lifetime of a sheet. */
class ScopedReadProjection<K, V : Any>(
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val capacity: Int = 16,
) {
    private val lock = Any()
    private val entries = LinkedHashMap<K, ScopedReadState<V>>(16, 0.75f, true)
    private data class Flight<V>(val generation: Long, val result: Deferred<Result<V>>)
    private val flights = mutableMapOf<K, Flight<V>>()
    private var generation = 0L
    private val mutableStates = MutableStateFlow<Map<K, ScopedReadState<V>>>(emptyMap())
    val states = mutableStates.asStateFlow()

    fun observe(key: K) = states.map { it[key] }.distinctUntilChanged()

    private fun publish(key: K, state: ScopedReadState<V>) {
        entries[key] = state
        while (entries.size > capacity.coerceAtLeast(1)) {
            val oldest = entries.keys.firstOrNull { it !in flights } ?: break
            entries.remove(oldest)
        }
        mutableStates.value = entries.toMap()
    }

    suspend fun refresh(key: K, force: Boolean = false, read: suspend () -> Result<V>): Result<V> =
        refresh(key, force, reuse = null, read = read)

    /** A caller with an authoritative revision can atomically reuse its confirmed snapshot. */
    suspend fun refresh(
        key: K, force: Boolean = false, reuse: ((V) -> Boolean)?,
        read: suspend () -> Result<V>,
    ): Result<V> {
        val request = synchronized(lock) {
            val existing = flights[key]
            if (!force && existing != null) return@synchronized existing.result
            if (!force && reuse != null) {
                entries[key]?.snapshot?.takeIf(reuse)?.let { return Result.success(it) }
            }
            val ticket = ++generation
            val task = scope.async(start = CoroutineStart.LAZY) {
                val result = try {
                    read()
                } catch (cancelled: CancellationException) {
                    synchronized(lock) {
                        if (flights[key]?.generation == ticket) {
                            flights.remove(key)
                            publish(key, ScopedReadState(entries[key]?.snapshot))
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
                        publish(key, ScopedReadState(result.getOrNull() ?: previous?.snapshot, error = result.exceptionOrNull()))
                    }
                }
                result
            }
            flights[key] = Flight(ticket, task)
            publish(key, ScopedReadState(entries[key]?.snapshot, refreshing = true))
            existing?.result?.cancel()
            task.start()
            task
        }
        return request.await()
    }
}
