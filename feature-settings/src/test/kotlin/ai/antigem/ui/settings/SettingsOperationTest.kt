package ai.antigem.ui.settings

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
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
