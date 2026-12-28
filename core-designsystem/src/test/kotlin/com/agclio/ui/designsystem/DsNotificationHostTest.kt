package com.agclio.ui.designsystem

import com.agclio.ui.components.ChatToast
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.union
import androidx.compose.material3.SnackbarHostState
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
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
    fun allWindowsRestAtTheSameSafeAreaOffsetWithoutDoubleCountingStatusBars() {
        for (density in listOf(Density(1f), Density(2.75f), Density(3f))) {
            val shadow = with(density) { DS_POPOVER_SHADOW_INSET.roundToPx() }
            val expectedGap = with(density) { 68.dp.roundToPx() }
            for (safeTop in listOf(0, 24, 48, 144)) {
                val edgeToEdge = dsWindowNoticePopupTopPx(density, safeTop, true)
                val platformFitted = dsWindowNoticePopupTopPx(density, safeTop, false)
                assertEquals(edgeToEdge, platformFitted + safeTop)
                assertTrue(kotlin.math.abs(edgeToEdge + shadow - (safeTop + expectedGap)) <= 1)
                assertTrue(edgeToEdge + shadow > safeTop)
            }
        }
    }

    @Test
    fun tallDisplayCutoutAndStatusBarTakeTheMaximumInsteadOfAddingInsets() {
        val density = Density(1f)
        val safeTop = WindowInsets(0, 24, 0, 0)
            .union(WindowInsets(0, 48, 0, 0)).getTop(density)
        assertEquals(48, safeTop)
        assertEquals(92, dsWindowNoticePopupTopPx(density, safeTop, true))
        assertEquals(44, dsWindowNoticePopupTopPx(density, safeTop, false))
    }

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
