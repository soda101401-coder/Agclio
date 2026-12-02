package ai.antigem.data.agent

import java.util.concurrent.Executors
import kotlinx.coroutines.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class HistoryRefreshQueueTest {
    @Test
    fun coalescesLatestGenerationAndPreservesTrailingInvalidation() = runBlocking {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { worker ->
            val scope = CoroutineScope(SupervisorJob() + worker)
            try {
                val results = mutableListOf<String>()
                val started = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val queue = HistoryRefreshQueue<String>(scope, worker, { it.substringBefore(':') }, { target ->
                    results += target
                    if (target == "A:2") {
                        started.complete(Unit)
                        release.await()
                    }
                }, 30)
                queue.schedule("A:1")
                queue.schedule("A:2")
                queue.schedule("B:1")
                withTimeout(3000) { started.await() }
                queue.schedule("A:3")
                queue.schedule("A:4")
                withTimeout(3000) {
                    while (!withContext(worker) { "B:1" in results }) delay(5)
                }
                assertFalse(withContext(worker) { "A:1" in results })
                release.complete(Unit)
                withTimeout(3000) {
                    while (!withContext(worker) { "A:4" in results }) delay(5)
                }
                assertEquals(listOf("A:2", "A:4"), withContext(worker) { results.filter { it.startsWith("A:") } })
                queue.schedule("C:1")
                queue.cancel()
                queue.schedule("C:2")
                withTimeout(3000) {
                    while (!withContext(worker) { "C:2" in results }) delay(5)
                }
                assertFalse(withContext(worker) { "C:1" in results })
            } finally {
                scope.cancel()
            }
        }
    }
}
