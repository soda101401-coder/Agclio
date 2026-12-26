package ai.antigem.ui.designsystem

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.AlignmentLine
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.unit.IntSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PopupCarryControllerTest {
    internal class Frame(
        private val origin: Offset,
        override val size: IntSize,
        private val xScale: Float = 1f,
        private val yScale: Float = 1f,
    ) : LayoutCoordinates {
        override val isAttached = true
        override val parentCoordinates: LayoutCoordinates? = null
        override val parentLayoutCoordinates: LayoutCoordinates? = null
        override val providedAlignmentLines = emptySet<AlignmentLine>()
        override fun get(alignmentLine: AlignmentLine) = AlignmentLine.Unspecified
        override fun localToScreen(relativeToLocal: Offset) =
            origin + Offset(relativeToLocal.x * xScale, relativeToLocal.y * yScale)
        override fun screenToLocal(relativeToScreen: Offset): Offset {
            val local = relativeToScreen - origin
            return Offset(local.x / xScale, local.y / yScale)
        }
        override fun localToRoot(relativeToLocal: Offset) = localToScreen(relativeToLocal)
        override fun localToWindow(relativeToLocal: Offset) = localToScreen(relativeToLocal)
        override fun windowToLocal(relativeToWindow: Offset) = screenToLocal(relativeToWindow)
        override fun localPositionOf(sourceCoordinates: LayoutCoordinates, relativeToSource: Offset) =
            screenToLocal(sourceCoordinates.localToScreen(relativeToSource))
        override fun localBoundingBoxOf(sourceCoordinates: LayoutCoordinates, clipBounds: Boolean): Rect {
            val size = sourceCoordinates.size
            return Rect(
                localPositionOf(sourceCoordinates, Offset.Zero),
                localPositionOf(sourceCoordinates, Offset(size.width.toFloat(), size.height.toFloat())),
            )
        }
    }

    @Test
    fun livePointerHighlightsThenReleasesOneRowAcrossWindows() {
        val controller = DsPopupSlideController().apply {
            outerCoordinates = Frame(Offset(20f, 80f), IntSize(100, 100))
            pillHostCoordinates = outerCoordinates
        }
        val selected = mutableListOf<String>()
        var ticks = 0
        var dismissals = 0
        controller.register(DsPopupSlideItem("camera", Rect(0f, 0f, 100f, 40f), true, { selected.add("camera") }))
        controller.register(DsPopupSlideItem("gallery", Rect(0f, 40f, 100f, 80f), true, { selected.add("gallery") }))
        val carry = DsPopupCarryState()
        carry.attach(controller, { dismissals++ }, null, { ticks++ })
        carry.begin()
        carry.openedFromLongPress()
        carry.onCarryMove(Offset(50f, 100f))
        carry.onCarryMove(Offset(50f, 140f))
        assertEquals("gallery", controller.hoveredId)
        assertTrue(selected.isEmpty())
        carry.end(sliding = true, cancelled = false)
        assertEquals(listOf("gallery"), selected)
        assertTrue(controller.consumeIfRecentlyCommitted("gallery"))
        assertEquals(2, ticks)
        assertEquals(0, dismissals)
    }

    @Test
    fun scrolledViewportAndTransformedRowsShareScreenHitCoordinates() {
        val controller = DsPopupSlideController().apply {
            outerCoordinates = Frame(Offset(20f, 80f), IntSize(180, 160))
            fluidBodyBounds = Rect(10f, 10f, 150f, 130f)
            viewportCoordinates = Frame(Offset(40f, 100f), IntSize(80, 50), xScale = 1.25f)
            // The content origin is above the viewport after it scrolls.
            pillHostCoordinates = Frame(Offset(40f, 70f), IntSize(80, 160), xScale = 1.25f)
        }
        val selected = mutableListOf<String>()
        var dismissals = 0
        controller.register(DsPopupSlideItem("clipped", Rect(0f, 0f, 80f, 30f), true, { selected.add("clipped") }))
        controller.register(DsPopupSlideItem("visible", Rect(0f, 30f, 80f, 80f), true, { selected.add("visible") }))
        controller.register(DsPopupSlideItem("disabled", Rect(0f, 80f, 80f, 100f), false, { selected.add("disabled") }))
        val carry = DsPopupCarryState()
        carry.attach(controller, { dismissals++ }, null) {}
        carry.begin()
        carry.openedFromLongPress()
        carry.onCarryMove(Offset(80f, 120f))
        assertEquals("visible", controller.hoveredId)
        carry.onCarryMove(Offset(80f, 94f))
        assertEquals(null, controller.hoveredId)
        carry.end(sliding = true, cancelled = false)
        assertTrue(selected.isEmpty())
        assertEquals(1, dismissals)

        carry.begin()
        carry.openedFromLongPress()
        carry.onCarryMove(Offset(80f, 120f))
        carry.end(sliding = true, cancelled = true)
        assertTrue(selected.isEmpty())
        assertEquals(2, dismissals)
    }

    @Test
    fun overshootClearsHoverAndDoesNotTurnStationaryHoldIntoASelection() {
        val controller = DsPopupSlideController().apply {
            outerCoordinates = Frame(Offset(100f, 200f), IntSize(120, 100))
            pillHostCoordinates = outerCoordinates
        }
        val selected = mutableListOf<String>()
        var dismissals = 0
        controller.register(DsPopupSlideItem("file", Rect(0f, 0f, 120f, 100f), true, { selected.add("file") }))
        val carry = DsPopupCarryState()
        carry.attach(controller, { dismissals++ }, null) {}
        carry.begin()
        carry.openedFromLongPress()
        carry.end(sliding = false, cancelled = false)
        assertTrue(selected.isEmpty())
        assertEquals(0, dismissals)

        carry.begin()
        carry.openedFromLongPress()
        carry.onCarryMove(Offset(170f, 250f))
        carry.onCarryMove(Offset(240f, 315f))
        assertEquals(Offset(20f, 15f), controller.overshoot)
        assertEquals(null, controller.hoveredId)
        carry.end(sliding = true, cancelled = false)
        assertTrue(selected.isEmpty())
        assertEquals(1, dismissals)
        assertEquals(Offset.Zero, controller.overshoot)
    }
}
