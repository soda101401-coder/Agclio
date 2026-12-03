package ai.antigem.data.agent

import java.util.concurrent.Executors
import kotlinx.coroutines.*
import org.junit.Assert.assertEquals
import org.junit.Test

class AgentCoalescingTaskTest {
    @Test
    fun coalescesChangesAndCanCancelPendingPublication() = runBlocking {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { worker ->
            val scope = CoroutineScope(SupervisorJob() + worker)
            try {
                val publications = mutableListOf<Int>()
                var latest = 0
                val published = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.UNLIMITED)
                val scheduler = AgentCoalescingTask(scope, worker, 40) {
                    publications += latest
                    published.trySend(Unit)
                }
                withContext(worker) {
                    latest = 1
                    scheduler.schedule()
                    latest = 2
                    scheduler.schedule()
                    latest = 3
                    scheduler.schedule()
                }
                withTimeout(3000) { published.receive() }
                withContext(worker) {
                    assertEquals(listOf(3), publications)
                    latest = 4
                    scheduler.schedule()
                    scheduler.cancel()
                    latest = 5
                    scheduler.schedule()
                }
                withTimeout(3000) { published.receive() }
                withContext(worker) { assertEquals(listOf(3, 5), publications) }
            } finally {
                scope.cancel()
            }
        }
    }

    @Test
    fun keepsRefreshCoalescedWhileSuspendedAndAllowsRestartAfterCancellation() = runBlocking {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { worker ->
            val scope = CoroutineScope(SupervisorJob() + worker)
            try {
                val started = kotlinx.coroutines.channels.Channel<Int>(kotlinx.coroutines.channels.Channel.UNLIMITED)
                val cancelled = CompletableDeferred<Unit>()
                var calls = 0
                val scheduler = AgentCoalescingTask(scope, kotlin.coroutines.EmptyCoroutineContext, 0) {
                    val call = ++calls
                    started.send(call)
                    if (call == 1) {
                        try {
                            awaitCancellation()
                        } finally {
                            cancelled.complete(Unit)
                        }
                    }
                }
                withContext(worker) { scheduler.schedule() }
                assertEquals(1, withTimeout(3000) { started.receive() })
                withContext(worker) {
                    scheduler.schedule()
                    scheduler.schedule()
                    assertEquals(1, calls)
                    scheduler.cancel()
                }
                withTimeout(3000) { cancelled.await() }
                withContext(worker) { scheduler.schedule() }
                assertEquals(2, withTimeout(3000) { started.receive() })
                withContext(worker) { assertEquals(2, calls) }
            } finally {
                scope.cancel()
            }
        }
    }
}
