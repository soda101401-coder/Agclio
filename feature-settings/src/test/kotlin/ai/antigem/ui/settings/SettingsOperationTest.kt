package ai.antigem.ui.settings

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.yield
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsOperationTest {
    @Test
    fun skipsOverlappingOperationAndReleasesBusyOnCompletion() = runBlocking {
        val operation = SettingsOperation()
        val release = CompletableDeferred<Unit>()
        var calls = 0
        val first = launch(start = CoroutineStart.UNDISPATCHED) {
            operation.run { calls++; release.await() }
        }
        assertTrue(operation.busy.value)
        operation.run { calls++ }
        assertEquals(1, calls)
        release.complete(Unit)
        first.join()
        assertFalse(operation.busy.value)
        operation.run { calls++ }
        assertEquals(2, calls)
    }

    @Test
    fun launchReservesImmediatelyAndSharesGateWithSuspendOperation() = runBlocking {
        val operation = SettingsOperation()
        val release = CompletableDeferred<Unit>()
        var starts = 0
        var calls = 0
        coroutineScope {
            operation.launch(this, onStart = { starts++ }) {
                calls++
                release.await()
            }
            assertTrue(operation.busy.value)
            operation.launch(this, onStart = { starts++ }) { calls++ }
            operation.run { calls++ }
            assertEquals(1, starts)
            release.complete(Unit)
        }
        assertEquals(1, calls)
        assertFalse(operation.busy.value)
    }

    @Test
    fun launchReleasesReservationWhenScopeIsAlreadyCancelled() = runBlocking {
        val operation = SettingsOperation()
        val cancelledScope = CoroutineScope(coroutineContext + Job()).also { it.cancel() }
        operation.launch(cancelledScope) { error("cancelled scope must not execute") }
        yield()
        assertFalse(operation.busy.value)
        operation.run { assertTrue(operation.busy.value) }
        assertFalse(operation.busy.value)
    }

    @Test
    fun launchReleasesReservationIfPreparationFails() = runBlocking {
        val operation = SettingsOperation()
        val result = runCatching {
            operation.launch(this, onStart = { error("prepare failure") }) { error("must not execute") }
        }
        assertTrue(result.isFailure)
        assertFalse(operation.busy.value)
    }

    @Test
    fun releasesBusyOnCancellationAndFailure() = runBlocking {
        val operation = SettingsOperation()
        val first = launch(start = CoroutineStart.UNDISPATCHED) {
            operation.run { CompletableDeferred<Unit>().await() }
        }
        first.cancelAndJoin()
        assertFalse(operation.busy.value)
        val result = runCatching { operation.run { error("native failure") } }
        assertTrue(result.isFailure)
        assertFalse(operation.busy.value)
    }
}
