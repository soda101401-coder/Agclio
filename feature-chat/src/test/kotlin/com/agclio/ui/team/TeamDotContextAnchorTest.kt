package com.agclio.ui.team

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.TransformOrigin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

class TeamDotContextAnchorTest {
    private val preview = Rect(24f, 330f, 290f, 440f)
    private val menu = Rect(24f, 452f, 240f, 610f)
    private val points = listOf(Offset(42f, 95f), Offset(300f, 732f))

    @Test fun previewAndMenuReturnToActualSourceWithDifferentPivots() {
        for (anchor in points) {
            assertEndpoint(anchor, preview, TransformOrigin(0.85f, 0.5f), 0.94f, 0.94f)
            assertEndpoint(anchor, menu, TransformOrigin(0.15f, 0f), 0.86f, 0.84f)
        }
    }

    @Test fun independentlyAnimatedAxesStayOnPathBetweenSourceAndExpandedCentre() {
        val anchor = points.last()
        val centre = renderedCentre(anchor, menu, TransformOrigin(0.85f, 0f),
            progressX = 0.25f, progressY = 0.65f, scaleX = 0.895f, scaleY = 0.944f)
        assertPoint(Offset(anchor.x + (menu.center.x - anchor.x) * 0.25f,
            anchor.y + (menu.center.y - anchor.y) * 0.65f), centre)
    }

    @Test fun uniformlyLiftedBodyReturnsToRealSourceAndMatchesOnlyActualDimensions() {
        val source = Rect(240f, 100f, 506f, 210f)
        assertTrue(canLiftDotBubble(source, preview))
        assertFalse(canLiftDotBubble(null, preview))
        assertFalse(canLiftDotBubble(source, Rect(24f, 330f, 290f, 430f)))
        val pivot = TransformOrigin(0.85f, 0.5f)
        assertPoint(source.center, renderedCentre(source.center, preview, pivot, 0f, 0f, 1f, 1f))
        assertPoint(preview.center, renderedCentre(source.center, preview, pivot, 1f, 1f, 1.02f, 1.02f))
    }

    private fun assertEndpoint(anchor: Offset, rect: Rect, pivot: TransformOrigin, sx: Float, sy: Float) {
        assertPoint(anchor, renderedCentre(anchor, rect, pivot, 0f, 0f, sx, sy))
        assertPoint(rect.center, renderedCentre(anchor, rect, pivot, 1f, 1f, 1f, 1f))
    }

    private fun renderedCentre(anchor: Offset, rect: Rect, pivot: TransformOrigin,
        progressX: Float, progressY: Float, scaleX: Float, scaleY: Float): Offset {
        val pivotPoint = Offset(rect.left + rect.width * pivot.pivotFractionX,
            rect.top + rect.height * pivot.pivotFractionY)
        val translation = teamDotContextAnchorTranslation(anchor, rect, pivot, progressX, progressY, scaleX, scaleY)
        return pivotPoint + Offset((rect.center.x - pivotPoint.x) * scaleX,
            (rect.center.y - pivotPoint.y) * scaleY) + translation
    }

    private fun assertPoint(expected: Offset, actual: Offset) {
        assertEquals(expected.x, actual.x, 0.001f)
        assertEquals(expected.y, actual.y, 0.001f)
    }
}
