package ai.antigem.data.agent.dsh

import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Serializes published connections and Stop, without making Stop wait for authentication. */
internal class DshConnectionTransitions {
    internal class Generation {
        internal val attempts = Mutex()
    }

    private val connectMutex = Mutex()
    private val pendingCleanup = AtomicReference<(() -> Unit)?>(null)

    @Volatile
    var generation = Generation()
        private set

    fun isCurrent(expected: Generation): Boolean = generation === expected

    suspend fun <T : Any> connect(expected: Generation, operation: suspend () -> T): T? =
        expected.attempts.withLock {
            if (transition(expected) { true } == null) return@withLock null
            operation()
        }

    suspend fun <T : Any> transition(expected: Generation, operation: suspend () -> T): T? =
        connectMutex.withLock {
            if (isCurrent(expected)) operation() else null
        }

    suspend fun track(expected: Generation, cleanup: () -> Unit): Boolean =
        transition(expected) { pendingCleanup.set(cleanup) } != null

    fun forget(cleanup: () -> Unit) {
        pendingCleanup.compareAndSet(cleanup, null)
    }

    suspend fun stop(operation: suspend () -> Unit) = connectMutex.withLock {
        generation = Generation()
        pendingCleanup.getAndSet(null)?.invoke()
        operation()
    }
}
