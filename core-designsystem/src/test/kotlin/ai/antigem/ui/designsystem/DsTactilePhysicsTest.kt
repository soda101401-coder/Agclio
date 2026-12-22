package ai.antigem.ui.designsystem

import ai.antigem.theme.AppMotion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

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
            pressProgress = 1f,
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
}
