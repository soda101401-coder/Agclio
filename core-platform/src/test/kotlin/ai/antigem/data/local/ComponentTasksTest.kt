package ai.antigem.data.local

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class ComponentTasksTest {
    @Test fun failureIsReportedAndDoesNotStopOtherTasks() = runBlocking {
        val first = "test:component-failure"
        val second = "test:component-independent"
        val fail = CompletableDeferred<Throwable?>()
        val done = CompletableDeferred<Throwable?>()
        assertTrue(ComponentTasks.start(first, onStart = {}, onComplete = { fail.complete(it) }) {
            error("fixture")
        })
        assertTrue(ComponentTasks.start(second, onStart = {}, onComplete = { done.complete(it) }) {})
        assertEquals("fixture", withTimeout(5000) { fail.await() }?.message)
        assertNull(withTimeout(5000) { done.await() })
        val retry = CompletableDeferred<Throwable?>()
        assertTrue(ComponentTasks.start(first, onStart = {}, onComplete = { retry.complete(it) }) {})
        assertNull(withTimeout(5000) { retry.await() })
    }

    @Test fun cancellationReleasesOnlyItsOwnTask() = runBlocking {
        val first = "test:component-cancel"
        val second = "test:component-survivor"
        val gate = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Throwable?>()
        val completed = CompletableDeferred<Throwable?>()
        try {
            assertTrue(ComponentTasks.start(first, onStart = {}, onComplete = { cancelled.complete(it) }) {
                gate.await()
            })
            assertFalse(ComponentTasks.start(first, onStart = {}, onComplete = {}) {})
            assertTrue(ComponentTasks.start(second, onStart = {}, onComplete = { completed.complete(it) }) {
                gate.await()
            })
            assertTrue(ComponentTasks.cancel(first))
            assertTrue(withTimeout(5000) { cancelled.await() } is CancellationException)
            assertFalse(completed.isCompleted)
            gate.complete(Unit)
            assertNull(withTimeout(5000) { completed.await() })
        } finally {
            gate.complete(Unit)
            ComponentTasks.cancel(first)
            ComponentTasks.cancel(second)
        }
    }
}
