package ai.antigem.data.local

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalHostStartupSchedulingTest {
    @Test
    fun overlappingAutomaticStartsKeepTheOriginalJob() = runBlocking {
        isolated {
            val started = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val duplicate = CompletableDeferred<Unit>()
            scheduleLocalOperation(automaticStart = true) {
                started.complete(Unit)
                finish.await()
            }
            val original = checkNotNull(activeJob)
            started.await()
            try {
                scheduleLocalOperation(automaticStart = true) { duplicate.complete(Unit) }
                assertSame(original, activeJob)
                assertTrue(original.isActive)
            } finally {
                finish.complete(Unit)
                original.join()
            }
            assertFalse(duplicate.isCompleted)
            scheduleLocalOperation(automaticStart = true) { duplicate.complete(Unit) }
            activeJob?.join()
            assertTrue(duplicate.isCompleted)
        }
    }

    @Test
    fun recoveryDoesNotQueueBehindCancellingShutdown() = runBlocking {
        isolated {
            val entered = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            scheduleLocalOperation {
                withContext(NonCancellable) {
                    entered.complete(Unit)
                    finish.await()
                }
            }
            val shutdown = checkNotNull(activeJob)
            entered.await()
            try {
                shutdown.cancel()
                assertFalse(shutdown.isCompleted)
                scheduleLocalOperation(automaticStart = true) {}
                assertSame(shutdown, activeJob)
            } finally {
                finish.complete(Unit)
                shutdown.join()
            }
        }
    }

    @Test
    fun pausedHostRejectsAutomaticStartButAllowsExplicitOperation() = runBlocking {
        isolated {
            rustHostPaused = true
            scheduleLocalOperation(automaticStart = true) {}
            assertNull(activeJob)
            val explicit = CompletableDeferred<Unit>()
            scheduleLocalOperation { explicit.complete(Unit) }
            activeJob?.join()
            assertTrue(explicit.isCompleted)
        }
    }

    @Test
    fun explicitOperationStillReplacesAutomaticStart() = runBlocking {
        isolated {
            val started = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val explicit = CompletableDeferred<Unit>()
            scheduleLocalOperation(automaticStart = true) {
                started.complete(Unit)
                finish.await()
            }
            val original = checkNotNull(activeJob)
            started.await()
            scheduleLocalOperation { explicit.complete(Unit) }
            explicit.await()
            assertTrue(original.isCancelled)
        }
    }

    @Test
    fun queuedAutomaticStartRechecksManualPauseBeforeDoingWork() = runBlocking {
        isolated {
            val ran = CompletableDeferred<Unit>()
            operationLock.lock()
            try {
                scheduleLocalOperation(automaticStart = true) { ran.complete(Unit) }
                rustHostPaused = true
            } finally {
                operationLock.unlock()
            }
            activeJob?.join()
            assertFalse(ran.isCompleted)
        }
    }

    private suspend fun isolated(action: suspend LocalServerManager.() -> Unit) {
        val manager = LocalServerManager
        check(manager.activeJob == null)
        val paused = manager.rustHostPaused
        try {
            withTimeout(5_000L) { manager.action() }
        } finally {
            withContext(NonCancellable) {
                manager.activeJob?.cancelAndJoin()
                manager.activeJob = null
                manager.rustHostPaused = paused
            }
        }
    }
}
