package ai.antigem.data.local

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Serializes the process-wide DSH stop intent with native start/stop admission. */
internal class DshRuntimeStartGate {
    private val mutex = Mutex()

    @Volatile
    var wasExplicitlyStopped = false
        private set

    suspend fun <T> start(
        userInitiated: Boolean,
        stillRequested: () -> Boolean = { true },
        operation: suspend () -> T,
    ): T? = mutex.withLock {
        if (!stillRequested() || (!userInitiated && wasExplicitlyStopped)) return@withLock null
        if (userInitiated) wasExplicitlyStopped = false
        operation()
    }

    suspend fun stop(userInitiated: Boolean, operation: suspend () -> Unit) = mutex.withLock {
        if (userInitiated) wasExplicitlyStopped = true
        operation()
    }
}
