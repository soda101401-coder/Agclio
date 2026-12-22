package ai.antigem.ui.designsystem

import ai.antigem.theme.AppMotion
import androidx.compose.ui.geometry.Offset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot
import kotlin.math.sqrt

class DsTactilePhysicsTest {
    @Test
    fun onlyExplicitJellyEnablesTheStrongerCardProfile() {
        assertEquals(null, tactileCardPreset(ai.antigem.theme.PopupMotionStyle.CRISP))
        assertEquals(DsTactilePreset.CARD, tactileCardPreset(ai.antigem.theme.PopupMotionStyle.BOUNCY))
        val jelly = tactileCardPreset(ai.antigem.theme.PopupMotionStyle.JELLY)!!
        assertEquals(DsTactilePreset.JELLY_CARD, jelly)
        assertTrue(jelly.maxTranslationDp > DsTactilePreset.CARD.maxTranslationDp)
        assertTrue(jelly.maxTranslationDp <= 48f)
    }

    @Test
    fun elasticPullLimitCapsConsistentlyAcrossPresets() {
        val wideLimit = DsTactilePhysics.elasticPullLimit(widthPx = 400f, heightPx = 200f, maxPullPx = 16f)
        assertEquals(200f * AppMotion.ElasticPress.PULL_LIMIT_FRACTION, wideLimit, 1e-4f)

        val compactLimit = DsTactilePhysics.elasticPullLimit(widthPx = 64f, heightPx = 48f, maxPullPx = 32f)
        assertEquals(48f * AppMotion.ElasticPress.PULL_LIMIT_FRACTION, compactLimit, 1e-4f)

        assertEquals(16f, DsTactilePhysics.elasticPullLimit(widthPx = 0f, heightPx = 0f, maxPullPx = 16f), 1e-4f)
        assertEquals(0f, DsTactilePhysics.elasticPullLimit(widthPx = 100f, heightPx = 100f, maxPullPx = 0f), 1e-4f)
    }

    @Test
    fun elasticRubberBandAxisIsSymmetricAndAsymptoticallyBounded() {
        val limit = 16f
        val small = DsTactilePhysics.elasticRubberBandAxis(12f, limit)
        val medium = DsTactilePhysics.elasticRubberBandAxis(48f, limit)
        val large = DsTactilePhysics.elasticRubberBandAxis(400f, limit)
        assertTrue(small > 0f)
        assertTrue(medium > small)
        assertTrue(large > medium)
        assertTrue("Rubber band must never reach limit (got $large)", large < limit)
        assertEquals(-medium, DsTactilePhysics.elasticRubberBandAxis(-48f, limit), 1e-4f)
        assertEquals(0f, DsTactilePhysics.elasticRubberBandAxis(Float.NaN, limit), 1e-4f)
    }

    @Test
    fun elasticPressComputesFlClashGrowthAndPullStretch() {
        val growth = DsTactilePhysics.elasticGrowthOf(longestSidePx = 200f, maxGrowthPx = 16f)
        assertEquals(0.08f, growth, 1e-4f)

        val transform = DsTactilePhysics.computeElasticPress(
            preset = DsTactilePreset.CAPSULE,
            lift = 1f,
            pullX = 8f,
            pullY = 0f,
            widthPx = 200f,
            heightPx = 56f,
            maxGrowthPx = 16f,
        )
        assertTrue(transform.shellScaleX > transform.shellScaleY)
        assertEquals(transform.shellScaleY, transform.contentScale, 1e-4f)
        assertEquals(8f, transform.shellTranslationX, 1e-4f)
        assertEquals(8f * DsTactilePreset.CAPSULE.contentParallax, transform.contentTranslationX, 1e-4f)
    }

    @Test
    fun rubberBand2DIsRadiallyIsotropicAcrossAngles() {
        val limit = 20f
        val cardinal = DsTactilePhysics.rubberBand2D(40f, 0f, limit)
        val diagCoord = 40f / sqrt(2f)
        val diagonal = DsTactilePhysics.rubberBand2D(diagCoord, diagCoord, limit)
        val cardinalDist = hypot(cardinal.x.toDouble(), cardinal.y.toDouble()).toFloat()
        val diagDist = hypot(diagonal.x.toDouble(), diagonal.y.toDouble()).toFloat()
        assertEquals(cardinalDist, diagDist, 1e-4f)
        assertTrue(diagDist < limit)
        assertEquals(Offset.Zero, DsTactilePhysics.rubberBand2D(Float.NaN, 10f, limit))
    }

    @Test
    fun continuousStretchAnchorsOppositeEdgeAndPreservesVolume() {
        // Pulling straight down pins top (pivotY < 0.5), elongates Y, and narrows X.
        val down = DsTactilePhysics.computeContinuousStretch(
            lift = 0f,
            pullX = 0f,
            pullY = 16f,
            limitPx = 20f,
            widthPx = 200f,
            heightPx = 240f,
            maxGrowthPx = 12f,
            maxStretchFraction = 0.14f,
            poissonRatio = 0.34f,
        )
        assertEquals(0.5f, down.pivotX, 1e-4f)
        assertTrue(down.pivotY < 0.2f)
        assertTrue(down.shellScaleY > 1.05f)
        assertTrue(down.shellScaleX < 1.0f)

        // Pulling diagonally down-left pins top-right corner and stretches both axes smoothly.
        val diag = DsTactilePhysics.computeContinuousStretch(
            lift = 0f,
            pullX = -12f,
            pullY = 12f,
            limitPx = 20f,
            widthPx = 200f,
            heightPx = 240f,
            maxGrowthPx = 12f,
            maxStretchFraction = 0.14f,
            poissonRatio = 0.34f,
        )
        assertTrue(diag.pivotX > 0.7f)
        assertTrue(diag.pivotY < 0.3f)
        assertTrue(diag.shellScaleX > 1.0f)
        assertTrue(diag.shellScaleY > 1.0f)
        assertTrue(diag.shellTranslationX < 0f)
        assertTrue(diag.shellTranslationY > 0f)
    }

    @Test
    fun popupOvershootVectorTracksContinuousOutsideDistance() {
        assertEquals(Offset.Zero, popupOvershootVector(Offset(50f, 80f), 200f, 240f))
        assertEquals(Offset(-25f, 0f), popupOvershootVector(Offset(-25f, 80f), 200f, 240f))
        assertEquals(Offset(0f, 35f), popupOvershootVector(Offset(50f, 275f), 200f, 240f))
        assertEquals(Offset(-18f, 42f), popupOvershootVector(Offset(-18f, 282f), 200f, 240f))
    }
}
