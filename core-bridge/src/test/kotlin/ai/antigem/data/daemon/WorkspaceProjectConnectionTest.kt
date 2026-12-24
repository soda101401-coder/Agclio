package ai.antigem.data.daemon

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test

class WorkspaceProjectConnectionTest {
    @Test fun initialLoadAndConfirmedReconnectOnly() = runBlocking {
        var loads = 0
        flow {
            emit(null)
            emit(null)
            emit("bridge-a")
            emit("bridge-a")
            emit(null)
            emit("bridge-a")
            emit("bridge-b")
        }.reloadWorkspaceOnConnection { loads++ }
        assertEquals(4, loads)
    }

    @Test fun disconnectCancelsUnfinishedReadBeforeSameOwnerReturns() = runBlocking {
        val firstStarted = CompletableDeferred<Unit>()
        val firstCancelled = CompletableDeferred<Unit>()
        var loads = 0
        withTimeout(3_000) {
            flow {
                emit("bridge-a")
                firstStarted.await()
                emit(null)
                firstCancelled.await()
                emit("bridge-a")
            }.reloadWorkspaceOnConnection {
                if (++loads == 1) {
                    firstStarted.complete(Unit)
                    try {
                        awaitCancellation()
                    } finally {
                        firstCancelled.complete(Unit)
                    }
                }
            }
        }
        assertEquals(2, loads)
    }
}
