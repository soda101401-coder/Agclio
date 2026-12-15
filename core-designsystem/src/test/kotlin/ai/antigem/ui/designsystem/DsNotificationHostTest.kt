package ai.antigem.ui.designsystem

import ai.antigem.ui.components.ChatToast
import androidx.compose.material3.SnackbarHostState
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.yield
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DsNotificationHostTest {
    @Test
    fun manualDismissKeepsTheLastDragUntilDisposalAndCannotDismissTheNextNotice() = runBlocking {
        val host = SnackbarHostState()
        val old = async(start = CoroutineStart.UNDISPATCHED) { host.showAppToast(ChatToast(message = "same")) }
        val next = async(start = CoroutineStart.UNDISPATCHED) { host.showAppToast(ChatToast(message = "same")) }
        val frame = DsNoticePresentation(checkNotNull(host.currentSnackbarData))
        frame.mounted = true
        frame.dragPx = -32f
        assertTrue(frame.finish(host.currentSnackbarData))
        old.await()
        yield()
        val active = checkNotNull(host.currentSnackbarData)
        assertFalse(frame.finish(active))
        assertFalse(frame.canRelease(active))
        assertEquals(-32f, frame.dragPx, 0f)
        frame.mounted = false
        assertTrue(frame.canRelease(active))
        val fresh = DsNoticePresentation(active)
        assertEquals(0f, fresh.dragPx, 0f)
        assertTrue(fresh.finish(host.currentSnackbarData))
        next.await()
    }

    @Test
    fun actionAndTimeoutAreMutuallyExclusiveEvenBeforeTheQueueAdvances() = runBlocking {
        val host = SnackbarHostState()
        var calls = 0
        val job = async(start = CoroutineStart.UNDISPATCHED) {
            host.showAppToast(ChatToast(message = "notice", actionLabel = "Open", onAction = { calls++ }))
        }
        val frame = DsNoticePresentation(checkNotNull(host.currentSnackbarData))
        assertTrue(frame.finish(frame.data, action = true))
        assertFalse(frame.finish(frame.data))
        assertFalse(frame.finish(frame.data, action = true))
        job.await()
        assertEquals(1, calls)
        assertTrue(frame.canRelease(host.currentSnackbarData))
    }
}
