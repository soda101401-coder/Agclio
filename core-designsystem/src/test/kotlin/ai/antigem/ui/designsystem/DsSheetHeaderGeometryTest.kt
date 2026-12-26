package ai.antigem.ui.designsystem

import ai.antigem.theme.AppComponentSizes
import ai.antigem.theme.AppSpacing
import org.junit.Assert.assertEquals
import org.junit.Test

class DsSheetHeaderGeometryTest {
    private val sizes = AppComponentSizes()

    @Test fun compactHandleMovesTheExistingHeaderForwardWithoutChangingTouchTargets() {
        // Current Material3 1.5 layout: 22dp above + 4dp bar + 22dp below.
        val oldStrip = 48f
        val headerPadding = AppSpacing().xxs.value
        assertEquals(28f, sizes.sheetDragHandleWidth.value, 0f)
        assertEquals(34f, sizes.sheetDragHandleStripHeight.value + sizes.sheetHeaderMinHeight.value / 2f, 0f)
        assertEquals(4f, sizes.sheetDragHandleHeight.value, 0f)
        assertEquals(6f, sizes.sheetDragHandleTopInset.value, 0f)
        assertEquals(2f, sizes.sheetDragHandleBottomInset.value, 0f)
        assertEquals(12f, sizes.sheetDragHandleStripHeight.value, 0f)
        assertEquals(14f, sizes.sheetDragHandleStripHeight.value + headerPadding, 0f)
        assertEquals(36f, oldStrip - sizes.sheetDragHandleStripHeight.value, 0f)
        assertEquals(48f, sizes.touchTarget.value, 0f)
        assertEquals(44f, sizes.topBarCircleButton.value, 0f)
    }

    @Test fun naturalHeightChangesButSharedFirstAndMaxDetentsStayUnderExistingPolicy() {
        val viewport = 800f
        val oldStrip = 48f
        val compactStrip = sizes.sheetDragHandleStripHeight.value
        fun stops(body: Float, strip: Float, ime: Float = 0f) =
            DsSnapSheetMath.computeStopsPx(body + strip, viewport, imePx = ime)
        // The existing 56.25% first detent remains fixed even for a short sheet.
        assertEquals(listOf(450f), stops(180f, oldStrip))
        assertEquals(stops(180f, oldStrip), stops(180f, compactStrip))
        // Fit-content secondary detent saves exactly the eliminated chrome height.
        assertEquals(listOf(450f, 548f), stops(500f, oldStrip))
        assertEquals(listOf(450f, 512f), stops(500f, compactStrip))
        // Long content still reaches the same medium and 90% maximum detents.
        assertEquals(listOf(450f, 720f), stops(900f, compactStrip))
        assertEquals(stops(900f, oldStrip), stops(900f, compactStrip))
        // IME policy remains exactly the original shared math.
        assertEquals(stops(180f, oldStrip, 80f), stops(180f, compactStrip, 80f))
    }
}
