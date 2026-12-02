package ai.antigem.data.agent

import java.util.concurrent.Executors
import kotlinx.coroutines.*
import org.junit.Assert.assertEquals
import org.junit.Test

class ChatProjectionSchedulerTest {
    @Test
    fun coalescesChangesAndCanCancelPendingPublication() = runBlocking {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { worker ->
            val scope = CoroutineScope(SupervisorJob() + worker)
            try {
                val publications = mutableListOf<Int>()
                var latest = 0
                val published = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.UNLIMITED)
                val scheduler = ChatProjectionScheduler(scope, worker, 40) {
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

}
