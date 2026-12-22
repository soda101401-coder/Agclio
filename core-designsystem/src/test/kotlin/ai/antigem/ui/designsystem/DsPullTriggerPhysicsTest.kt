package ai.antigem.ui.designsystem

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DsPullTriggerPhysicsTest {
    @Test
    fun rubberBandDragTracksOneToOneUpToThresholdAndResistsSmoothlyPastIt() {
        val threshold = 64f
        val limit = 28f
        assertEquals(0f, DsPullTriggerPhysics.rubberBandDrag(-5f, threshold, limit), 0.0001f)
        assertEquals(0f, DsPullTriggerPhysics.rubberBandDrag(0f, threshold, limit), 0.0001f)
        assertEquals(32f, DsPullTriggerPhysics.rubberBandDrag(32f, threshold, limit), 0.0001f)
        assertEquals(64f, DsPullTriggerPhysics.rubberBandDrag(64f, threshold, limit), 0.0001f)

        val slightOver = DsPullTriggerPhysics.rubberBandDrag(80f, threshold, limit)
        val heavyOver = DsPullTriggerPhysics.rubberBandDrag(200f, threshold, limit)
        assertTrue("slight overpull must exceed threshold smoothly", slightOver > threshold && slightOver < threshold + limit)
        assertTrue("rubberBandDrag must be strictly monotonic", heavyOver > slightOver)
        assertTrue("rubberBandDrag must approach threshold + limit asymptotically", heavyOver < threshold + limit)
    }

    @Test
    fun progressAndOverpullFractionStayNormalized() {
        assertEquals(0f, DsPullTriggerPhysics.progress(0f, 64f), 0.0001f)
        assertEquals(0.5f, DsPullTriggerPhysics.progress(32f, 64f), 0.0001f)
        assertEquals(1f, DsPullTriggerPhysics.progress(80f, 64f), 0.0001f)

        assertEquals(0f, DsPullTriggerPhysics.overpullFraction(64f, 64f, 28f), 0.0001f)
        assertEquals(0.5f, DsPullTriggerPhysics.overpullFraction(78f, 64f, 28f), 0.0001f)
        assertEquals(1f, DsPullTriggerPhysics.overpullFraction(120f, 64f, 28f), 0.0001f)
    }

    @Test
    fun elasticStretchElongatesMainAxisAndSquashesCrossAxis() {
        val (midMain, midCross) = DsPullTriggerPhysics.elasticStretch(progress = 0.5f, overpull = 0f)
        assertTrue("mid-pull stretches main axis", midMain > 1.0f)
        assertTrue("mid-pull squashes cross axis to preserve area", midCross < 1.0f)

        val (overMain, overCross) = DsPullTriggerPhysics.elasticStretch(progress = 1.0f, overpull = 0.8f)
        assertTrue("overpull stretches main axis further", overMain > midMain)
        assertTrue("overpull squashes cross axis proportionally", overCross < midCross)
    }

    @Test
    fun badgeScaleGrowsSmoothlyAndAllowsBoundedArmedOvershoot() {
        val start = DsPullTriggerPhysics.badgeScale(0f, 0f)
        val atThreshold = DsPullTriggerPhysics.badgeScale(1f, 0f)
        val armedOvershoot = DsPullTriggerPhysics.badgeScale(1f, 1.25f)
        assertEquals(0.36f, start, 0.001f)
        assertEquals(0.96f, atThreshold, 0.001f)
        assertTrue("armed overshoot pops above 1.0", armedOvershoot > 1.05f && armedOvershoot <= 1.26f)
    }
}
