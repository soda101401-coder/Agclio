package ai.antigem.ui.designsystem

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PopupCarryGestureTest {
    @Test
    fun stationaryHoldAndNonGestureClickLeaveTheMenuAvailable() {
        assertFalse(popupCarryStartsSlide(0f, 8f, immediateOpen = false))
        assertFalse(popupCarryStartsSlide(8f, 8f, immediateOpen = false))
        assertEquals(PopupCarryRelease.KeepOpen, popupCarryRelease(true, false, false, true))
        assertEquals(PopupCarryRelease.KeepOpen, popupCarryRelease(false, false, false, false))
    }

    @Test
    fun carrySlidesOnlyPastSlopAndConfirmsOnlyTheLiveReleaseTarget() {
        assertTrue(popupCarryStartsSlide(8.1f, 8f, immediateOpen = false))
        assertFalse(popupCarryStartsSlide(6f, 8f, immediateOpen = true))
        assertTrue(popupCarryStartsSlide(6.1f, 8f, immediateOpen = true))
        assertEquals(PopupCarryRelease.Select, popupCarryRelease(true, true, false, true))
        assertEquals(PopupCarryRelease.Dismiss, popupCarryRelease(true, true, false, false))
    }

    @Test
    fun cancelledPointerOrDismissedTargetCannotSelectAFormerHover() {
        assertEquals(PopupCarryRelease.Dismiss, popupCarryRelease(true, true, true, true))
        assertEquals(PopupCarryRelease.Dismiss, popupCarryRelease(true, false, true, false))
        // Already dismissed by Back -> its controller has no active target.
        assertEquals(PopupCarryRelease.Dismiss, popupCarryRelease(true, true, false, false))
        // Do not add cancellation dismissal to the existing settings choice-row mode.
        assertEquals(PopupCarryRelease.KeepOpen, popupCarryRelease(false, true, true, true))
    }

    @Test
    fun longListsKeepTheirScrollButOutsidePullStaysWithThePopup() {
        assertTrue(popupBodyStartsScroll(true, false, false, dx = 2f, dy = 15f, slop = 8f))
        assertTrue(popupBodyStartsScroll(true, false, false, dx = 2f, dy = -15f, slop = 8f))
        assertFalse(popupBodyStartsScroll(true, false, false, dx = 15f, dy = 2f, slop = 8f))
        assertFalse(popupBodyStartsScroll(true, true, false, dx = 2f, dy = 15f, slop = 8f))
        assertFalse(popupBodyStartsScroll(true, false, true, dx = 2f, dy = 15f, slop = 8f))
        assertFalse(popupBodyStartsScroll(false, false, false, dx = 2f, dy = 15f, slop = 8f))
    }
}
