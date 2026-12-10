package ai.antigem.ui.chat

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test

class QuickModelDragTest {
    private val more = QuickModelEntry("__more__", "All models", isMore = true)
    private val first = QuickModelEntry("first", "First")
    private val second = QuickModelEntry("second", "Second")

    @Test
    fun stationaryLongPressKeepsMenuOpenForNormalBrowsing() {
        val drag = QuickModelDragState()
        drag.begin()
        assertTrue(drag.pointerHeld)
        assertFalse(drag.sliding)
        drag.register(first) { Rect(24f, 500f, 320f, 548f) }
        assertEquals(QuickModelRelease.KeepOpen, drag.release(committed = true))
        assertFalse(drag.pointerHeld)
        assertFalse(drag.sliding)
        assertNull(drag.hovered)
    }

    @Test
    fun slideReleaseSelectsLiveRowAndCancelledGestureCloses() {
        val drag = QuickModelDragState()
        drag.begin()
        drag.register(first) { Rect(24f, 500f, 320f, 548f) }
        drag.move(Offset(150f, 520f))
        assertTrue(drag.sliding)
        assertEquals(QuickModelRelease.Close(first), drag.release(committed = true))
        drag.begin()
        assertEquals(QuickModelRelease.Close(null), drag.release(committed = false))
        drag.begin()
        drag.move(Offset(150f, 520f))
        assertEquals(QuickModelRelease.Close(null), drag.release(committed = true))
    }

    @Test
    fun slideBetweenRowsInScreenCoordinatesAndRelease() {
        val drag = QuickModelDragState()
        drag.register(more) { Rect(24f, 500f, 320f, 548f) }
        drag.register(first) { Rect(24f, 550f, 320f, 598f) }
        drag.register(second) { Rect(24f, 600f, 320f, 648f) }

        drag.move(Offset(150f, 620f))
        assertEquals(second, drag.hovered)
        drag.move(Offset(150f, 560f))
        assertEquals(first, drag.hovered)
        drag.move(Offset(150f, 520f))
        assertEquals(more, drag.pick())
        drag.move(Offset(150f, 620f))
        assertEquals(second, drag.pick())
    }

    @Test
    fun releaseInGapOrOutsideCancelsRatherThanSelectingLastHoveredRow() {
        val drag = QuickModelDragState()
        drag.register(first) { Rect(24f, 500f, 320f, 548f) }
        drag.move(Offset(150f, 520f))
        assertEquals(first, drag.hovered)
        drag.move(Offset(150f, 549f))
        assertNull(drag.pick())
        drag.move(Offset(330f, 520f))
        assertNull(drag.pick())
        drag.clear()
        assertNull(drag.hovered)
        assertNull(drag.pick())
    }

    @Test
    fun rowsClippedByTheScrollViewportCannotBePicked() {
        val drag = QuickModelDragState()
        drag.registerViewport { Rect(24f, 500f, 320f, 580f) }
        var secondBounds = Rect(24f, 570f, 320f, 618f)
        drag.register(second) { secondBounds }

        drag.move(Offset(150f, 600f))
        assertNull(drag.pick())
        drag.move(Offset(150f, 575f))
        assertEquals(second, drag.pick())
        secondBounds = Rect(24f, 510f, 320f, 558f)
        drag.refreshHover()
        assertNull(drag.hovered)
    }

    @Test
    fun releaseRechecksLivePopupGeometryInsteadOfUsingAnOldHighlight() {
        val drag = QuickModelDragState()
        var bounds = Rect(24f, 500f, 320f, 548f)
        drag.register(first) { bounds }
        drag.move(Offset(150f, 520f))
        assertEquals(first, drag.hovered)
        bounds = Rect(24f, 600f, 320f, 648f)
        assertNull(drag.pick())
    }
}
