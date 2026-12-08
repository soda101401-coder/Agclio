package ai.antigem.data.agent

import java.util.concurrent.Executors
import kotlinx.coroutines.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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

    @Test
    fun historyReadsKeepOwnerCadenceAndOnlyRecordPublishedHistory() = runBlocking {
        var now = 1L
        val tracker = HistoryReadTracker<String>({ it.substringBefore(':') }, { a, b -> a == b }, { now })
        assertTrue(tracker.isDue("A:1", true, now))
        tracker.refresh("A:1", { false }) { error("invalid owner was read") }
        assertTrue(tracker.isDue("A:1", true, now))
        tracker.refresh("A:1", { true }) { /* failed or unpublished native read */ }
        assertTrue(tracker.isDue("A:1", true, now))
        tracker.refresh("A:1", { true }) { tracker.record("A:1", it) }
        assertFalse(tracker.isDue("A:1", true, now))
        assertTrue(tracker.isDue("A:2", false, now))
        assertTrue(tracker.isDue("B:1", false, now))
        now += 60_000_000_000L
        assertTrue(tracker.isDue("A:1", true, now))
        assertFalse(tracker.isDue("A:1", false, now))
        now += 240_000_000_000L
        assertTrue(tracker.isDue("A:1", false, now))
        tracker.clear()
        assertTrue(tracker.isDue("A:1", false, 1L))
    }

    @Test
    fun historyReadsCoalesceRequestsQueuedBeforeSameOwnerRead() = runBlocking {
        var now = 1L
        val tracker = HistoryReadTracker<String>({ it.substringBefore(':') }, { a, b -> a == b }, { now })
        val release = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val blocker = launch(start = CoroutineStart.UNDISPATCHED) {
            tracker.refresh("A:1", { true }) {
                started.complete(Unit)
                release.await()
            }
        }
        started.await()
        now = 2L
        val first = launch(start = CoroutineStart.UNDISPATCHED) {
            tracker.refresh("A:1", { true }) { tracker.record("A:1", it) }
        }
        val second = launch(start = CoroutineStart.UNDISPATCHED) {
            tracker.refresh("A:1", { true }) { error("duplicate read") }
        }
        release.complete(Unit)
        joinAll(blocker, first, second)
    }
}
