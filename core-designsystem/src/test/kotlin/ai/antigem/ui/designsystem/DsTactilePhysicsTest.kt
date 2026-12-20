package ai.antigem.ui.designsystem

import ai.antigem.theme.AppMotion
import androidx.compose.ui.geometry.Offset

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

class DsTactilePhysicsTest {
    @Test
    fun onlyExplicitJellyEnablesTheStrongerCardProfile() {
        assertEquals(null, tactileCardPreset(ai.antigem.theme.PopupMotionStyle.CRISP))
        assertEquals(DsTactilePreset.CARD, tactileCardPreset(ai.antigem.theme.PopupMotionStyle.BOUNCY))
        val jelly = tactileCardPreset(ai.antigem.theme.PopupMotionStyle.JELLY)!!
        assertEquals(DsTactilePreset.JELLY_CARD, jelly)
        assertEquals(DsTactilePreset.CARD.pressedScale, jelly.pressedScale, 0f)
        assertTrue(jelly.maxTranslationDp > DsTactilePreset.CARD.maxTranslationDp)
        assertTrue(jelly.maxTranslationDp <= 48f)
    }


    @Test
    fun rubberBandIsRadiallyIsotropicAndBounded() {
        val maxTravel = 18f
        val resistance = 120f

        val (hx, hy) = DsTactilePhysics.rubberBand(240f, 0f, resistance, maxTravel)
        assertEquals(0f, hy, 1e-4f)
        assertTrue(hx in 0f..maxTravel)

        val diag = 240f / kotlin.math.sqrt(2f)
        val (dx, dy) = DsTactilePhysics.rubberBand(diag, diag, resistance, maxTravel)
        val diagMag = hypot(dx.toDouble(), dy.toDouble()).toFloat()
        assertEquals(hx, diagMag, 1e-3f)
        assertTrue(diagMag < maxTravel)
    }

    @Test
    fun cardRespondsToSmallPullsWithoutFollowingLongDrags() {
        val card = DsTactilePreset.CARD
        fun pull(distance: Float): Float =
            DsTactilePhysics.rubberBand(distance, 0f, card.dragResistanceDp, card.maxTranslationDp).first

        assertTrue(pull(8f) > 1f)
        assertTrue(pull(16f) > pull(8f))
        assertTrue(pull(60f) < card.maxTranslationDp)
        assertTrue(pull(60f) - pull(48f) < pull(16f) - pull(8f))
    }

    @Test
    fun cardKeepsVelocityContinuousWithTheRenderedDragCurve() {
        val card = DsTactilePreset.CARD
        val displacement = Offset(18f, 7f)
        val inputVelocity = Offset(80f, -120f)
        val interval = 0.001f
        fun pull(point: Offset): Offset {
            val (x, y) = DsTactilePhysics.rubberBand(
                point.x, point.y, card.dragResistanceDp, card.maxTranslationDp,
            )
            return Offset(x, y)
        }
        val expected = (pull(displacement + inputVelocity * interval) -
            pull(displacement - inputVelocity * interval)) / (2f * interval)
        val actual = DsTactilePhysics.cardReleaseVelocity(
            displacement, inputVelocity, card.dragResistanceDp, card.maxTranslationDp,
        )
        assertEquals(expected.x, actual.x, 0.01f)
        assertEquals(expected.y, actual.y, 0.01f)
    }

    @Test
    fun shellDeformsIndependentlyWhileContentRemainsStrictlyIsotropic() {
        val t = DsTactilePhysics.compute(
            preset = DsTactilePreset.BUTTON,
            pressProgress = 1f,
            offsetX = 12f,
            offsetY = 0f,
            maxTravelPx = 16f,
            touchX = 180f,
            touchY = 24f,
            widthPx = 200f,
            heightPx = 48f,
        )
        val baseScale = DsTactilePreset.BUTTON.pressedScale
        // Horizontal pull widens X and gently compresses Y.
        assertTrue(t.shellScaleX > baseScale)
        assertTrue(t.shellScaleY < baseScale)
        // Content stays strictly isotropic (no squashed glyphs) with parallax travel.
        assertEquals(baseScale, t.contentScale, 1e-5f)
        assertEquals(12f * DsTactilePreset.BUTTON.contentParallax, t.contentTranslationX, 1e-4f)
        assertEquals(0f, t.contentTranslationY, 1e-4f)
        // Dragging right shifts pivot opposite (left of center) so the pulled side elongates.
        assertTrue(t.pivotX < 0.5f && t.pivotX >= 0.15f)

        // Diagonal 45-degree pull stretches both axes instead of collapsing to identity.
        val diag = DsTactilePhysics.compute(
            preset = DsTactilePreset.JELLY_CARD,
            pressProgress = 1f,
            offsetX = 20f,
            offsetY = 20f,
            maxTravelPx = 44f,
            touchX = 100f,
            touchY = 50f,
            widthPx = 200f,
            heightPx = 100f,
        )
        assertTrue(diag.shellScaleX > DsTactilePreset.JELLY_CARD.pressedScale)
        assertTrue(diag.shellScaleY > DsTactilePreset.JELLY_CARD.pressedScale)
    }

    @Test
    fun invalidOrZeroInputsFailSafeToIdentity() {
        val (rx, ry) = DsTactilePhysics.rubberBand(Float.NaN, Float.POSITIVE_INFINITY, 0f, -5f)
        assertEquals(0f, rx, 1e-5f)
        assertEquals(0f, ry, 1e-5f)

        val t = DsTactilePhysics.compute(
            preset = DsTactilePreset.CARD,
            pressProgress = Float.NaN,
            offsetX = Float.NaN,
            offsetY = 0f,
            maxTravelPx = 0f,
            touchX = Float.NaN,
            touchY = Float.NaN,
            widthPx = 0f,
            heightPx = 0f,
        )
        assertEquals(1f, t.shellScaleX, 1e-5f)
        assertEquals(1f, t.shellScaleY, 1e-5f)
        assertEquals(1f, t.contentScale, 1e-5f)
        assertEquals(0.5f, t.pivotX, 1e-5f)
        assertEquals(0.5f, t.pivotY, 1e-5f)
    }

    @Test
    fun dampedReleaseVelocityIsBoundedAndSignPreserving() {
        val positive = DsTactilePhysics.dampedReleaseVelocity(4_000f, 120f, 16f)
        val negative = DsTactilePhysics.dampedReleaseVelocity(-4_000f, 120f, 16f)
        assertTrue(positive > 0f && positive <= 16f * 18f)
        assertEquals(-positive, negative, 1e-4f)
        assertEquals(0f, DsTactilePhysics.dampedReleaseVelocity(Float.NaN, 120f, 16f), 1e-5f)
    }

    @Test
    fun globalThreeTierPressTokensEnforceInstantResponseAndNoButtonDimming() {
        assertEquals(0, AppMotion.Durations.PRESS_HIGHLIGHT_IN)
        assertTrue(AppMotion.Durations.PRESS_HIGHLIGHT_OUT in 120..240)
        assertEquals(1.0f, AppMotion.Press.CONTROL_ALPHA, 1e-4f)
        assertTrue(AppMotion.Press.TEXT_ICON_ALPHA in 0.25f..0.45f)
        assertTrue(AppMotion.Press.HIGHLIGHT_ALPHA_DARK in 0.04f..0.14f)
        assertTrue(AppMotion.Press.HIGHLIGHT_ALPHA_LIGHT in 0.03f..0.10f)
    }

    @Test
    fun elasticRubberBandAxisPreservesSignSymmetryAndCapsBelowLimit() {
        val limit = 20f
        val small = DsTactilePhysics.elasticRubberBandAxis(10f, limit)
        val negSmall = DsTactilePhysics.elasticRubberBandAxis(-10f, limit)
        val huge = DsTactilePhysics.elasticRubberBandAxis(10_000f, limit)
        assertTrue(small > 0f && small < limit)
        assertEquals(-small, negSmall, 1e-5f)
        assertTrue(huge > limit * 0.9f && huge < limit)
        assertEquals(0f, DsTactilePhysics.elasticRubberBandAxis(Float.NaN, limit), 0f)
        assertEquals(0f, DsTactilePhysics.elasticRubberBandAxis(10f, 0f), 0f)
    }

    @Test
    fun elasticGrowthOfMatchesFlClashProportionalCap() {
        assertEquals(0.25f, DsTactilePhysics.elasticGrowthOf(44f, 16f), 1e-5f)
        assertEquals(0.20f, DsTactilePhysics.elasticGrowthOf(80f, 16f), 1e-5f)
        assertEquals(0.08f, DsTactilePhysics.elasticGrowthOf(200f, 16f), 1e-5f)
        assertEquals(0f, DsTactilePhysics.elasticGrowthOf(0f, 16f), 0f)
    }

    @Test
    fun computeElasticPressSwellsIsotropicallyAtRestAndStretchesAlongPullAxis() {
        val rest = DsTactilePhysics.computeElasticPress(
            preset = DsTactilePreset.JELLY_CARD,
            lift = 1f,
            pullX = 0f,
            pullY = 0f,
            widthPx = 200f,
            heightPx = 80f,
            maxGrowthPx = 16f,
        )
        assertEquals(1.08f, rest.shellScaleX, 1e-4f)
        assertEquals(1.08f, rest.shellScaleY, 1e-4f)
        assertEquals(0.5f, rest.pivotX, 1e-5f)
        assertEquals(0.5f, rest.pivotY, 1e-5f)

        val pulled = DsTactilePhysics.computeElasticPress(
            preset = DsTactilePreset.JELLY_CARD,
            lift = 1f,
            pullX = 20f,
            pullY = 0f,
            widthPx = 200f,
            heightPx = 80f,
            maxGrowthPx = 16f,
        )
        assertTrue(pulled.shellScaleX > pulled.shellScaleY)
        assertEquals(1.08f, pulled.shellScaleY, 1e-4f)
        assertEquals(20f, pulled.shellTranslationX, 1e-5f)
    }
}
