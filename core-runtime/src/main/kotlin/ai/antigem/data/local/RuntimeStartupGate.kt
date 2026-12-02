package ai.antigem.data.local

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Share one failed startup with its queued callers, not future independent requests.
 * The same mutex still serializes stop/restart with start. No timer or retry loop. */
internal class RuntimeStartupGate {
    val lock = Mutex()
    private class Failure(val error: Exception)
    @Volatile private var lastFailure: Failure? = null

    suspend fun <T> start(restart: Boolean, action: suspend () -> T): T {
        val observed = lastFailure
        return lock.withLock {
            val failed = lastFailure
            if (!restart && failed != null && failed !== observed) throw failed.error
            try {
                action().also { lastFailure = null }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                lastFailure = Failure(failure)
                throw failure
            }
        }
    }
}
