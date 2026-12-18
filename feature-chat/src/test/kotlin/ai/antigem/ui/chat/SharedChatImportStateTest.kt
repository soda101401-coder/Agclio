package ai.antigem.ui.chat

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SharedChatImportStateTest {
    @Test fun startingSecondImportReplacesReadyPreviewAndOldCloseCannotAffectIt() {
        val imports = SharedChatImportSlot<String>()
        val first = imports.begin()
        assertTrue(imports.show(first, "first"))
        val previousPreview = checkNotNull(imports.state.value)

        val second = imports.begin()
        assertSame(second, imports.state.value)
        assertFalse(imports.clear(previousPreview))
        assertTrue(imports.show(second, "second"))
        assertEquals("second", (imports.state.value as SharedChatImport.Ready).data)
    }

    @Test fun lateResultAndFinallyFromCancelledWorkerDoNotClearNewLoading() = runBlocking {
        val imports = SharedChatImportSlot<String>()
        val retired = imports.begin()
        val releaseRetired = CompletableDeferred<Unit>()
        val worker = launch {
            releaseRetired.await()
            assertFalse(imports.show(retired, "stale result"))
            assertFalse(imports.clear(retired))
        }

        val current = imports.begin()
        releaseRetired.complete(Unit)
        worker.join()
        assertSame(current, imports.state.value)
        assertTrue(imports.show(current, "latest"))
        assertFalse(imports.clear(current)) // its own finally must leave its preview in place
        assertEquals("latest", (imports.state.value as SharedChatImport.Ready).data)
    }

    @Test fun cancellingCurrentLoadPreventsAnyLatePreview() {
        val imports = SharedChatImportSlot<String>()
        val current = imports.begin()
        assertTrue(imports.clear(current))
        assertFalse(imports.show(current, "late preview"))
        assertNull(imports.state.value)
    }
}
