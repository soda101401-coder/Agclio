package com.agclio.theme

import com.agclio.ui.designsystem.DsFocusOverlayLifecycle
import com.agclio.ui.designsystem.DsRadialWaveTracker
import org.junit.Assert.*
import org.junit.Test

class FocusOverlayLifecycleTest {
    @Test fun oneEntranceAndOneDismissalPerMountedOwner() {
        val lifecycle = DsFocusOverlayLifecycle()
        assertTrue(lifecycle.beginEnter())
        assertFalse(lifecycle.beginEnter())
        assertTrue(lifecycle.beginDismiss())
        assertFalse(lifecycle.beginDismiss())
        assertTrue(lifecycle.completeDismiss())
        assertFalse(lifecycle.completeDismiss())
        assertFalse(lifecycle.beginEnter())
        assertTrue(DsFocusOverlayLifecycle().beginEnter())
    }

    @Test fun oldOwnerCannotDeliverAfterDisposalAndEarlyDismissCannotReplay() {
        val lifecycle = DsFocusOverlayLifecycle()
        assertTrue(lifecycle.beginDismiss())
        assertFalse(lifecycle.beginEnter())
        lifecycle.dispose()
        assertFalse(lifecycle.completeDismiss())
        assertFalse(lifecycle.beginDismiss())
    }

    @Test fun categoryAndCellAdmissionCannotReplayAndNewOwnerStartsFresh() {
        var now = 0L
        val tracker = DsRadialWaveTracker { now }
        assertFalse(tracker.hasViewed("noto"))
        tracker.markViewed("noto")
        assertTrue(tracker.hasViewed("noto"))
        assertTrue(tracker.canAdmitCell("noto", 0))
        tracker.markCellViewed("noto", 0)
        assertFalse(tracker.canAdmitCell("noto", 0))
        now = 441_000_000L
        assertFalse(tracker.canAdmitCell("noto", 1))
        assertFalse(tracker.hasViewed("stickers"))
        assertTrue(tracker.canAdmitCell("stickers", 0))
        assertFalse(DsRadialWaveTracker { now }.hasViewed("noto"))
    }
}
