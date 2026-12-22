package ai.antigem.ui.designsystem

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.pow

class LiquidLensFlexTest {
    @Test
    fun specInterpolatesBetweenSmallLoupeAndLargeLoupe() {
        val small = LiquidLensFlexSpec.forSize(37f, 37f)
        assertEquals(10f, small.movementScalePoints, 0.001f)
        assertEquals(0.9f, small.movementMinScale, 0.001f)
        assertEquals(1.1f, small.movementMaxScale, 0.001f)
        assertEquals(2000f, small.movementNormalizationFactor, 0.001f)
        assertEquals(0.444f, small.response, 0.001f)
        assertEquals(0.56f, small.dampingRatio, 0.001f)

        val large = LiquidLensFlexSpec.forSize(96f, 70f)
        assertEquals(100f, large.movementScalePoints, 0.001f)
        assertEquals(0.75f, large.movementMinScale, 0.001f)
        assertEquals(1.15f, large.movementMaxScale, 0.001f)
        assertEquals(2500f, large.movementNormalizationFactor, 0.001f)
        assertEquals(0.5f, large.response, 0.001f)
        assertEquals(1.0f, large.dampingRatio, 0.001f)
        assertEquals(0.9f, large.trackingDampingRatio, 0.001f)

        val mid = LiquidLensFlexSpec.forSize(100f, 53.5f)
        assertEquals(55f, mid.movementScalePoints, 0.05f)
        assertEquals(0.78f, mid.dampingRatio, 0.01f)
    }

    @Test
    fun softClampIsIdentityInsideBoundsAndAsymptoticOutside() {
        assertEquals(1.05f, liquidLensSoftClamp(1.05f, 0.9f, 1.1f), 0.0001f)
        val high = liquidLensSoftClamp(1.3f, 0.9f, 1.1f)
        assertTrue("softClamp must exceed upper bound smoothly", high > 1.1f)
        assertTrue("softClamp must stay strictly below upper + reach", high < 1.1f + (0.2f / 3f))

        val low = liquidLensSoftClamp(0.1f, 0.9f, 1.1f)
        assertTrue("softClamp must drop smoothly below lower bound", low < 0.9f)
        assertTrue("softClamp must stay strictly above lower - reach", low > 0.9f - (0.2f / 3f))
    }

    @Test
    fun accelerationProducesStretchCrossSquashAndLeadingEdgeDrift() {
        val spec = LiquidLensFlexSpec.forSize(72f, 40f)
        val target = LiquidLensFlexTarget.compute(
            velocityX = 600f,
            velocityY = 0f,
            accelerationX = 1800f,
            accelerationY = 0f,
            widthDp = 72f,
            heightDp = 40f,
            spec = spec,
        )
        assertTrue("positive acceleration stretches X", target.scaleX > 1.0f)
        assertTrue("positive X acceleration cross-squashes Y", target.scaleY < 1.0f)
        assertTrue("positive velocity + stretch anchors leading edge with negative driftX", target.driftX < 0f)
    }

    @Test
    fun secondSampleAlreadyMeasuresSpeedingUpFromRest() {
        for (hz in listOf(60f, 90f, 120f)) {
            val dt = 1f / hz
            val weight = 1f - 0.7f.pow(120f * dt)
            val motion = LiquidLensMotion()
            motion.add(0f, 0f, 0f)
            assertEquals(0f, motion.accelerationX, 0f)
            motion.add(6f, -3f, dt)
            assertEquals(weight * 6f / dt, motion.velocityX, 0.001f)
            assertEquals(weight * 6f / (dt * dt), motion.accelerationX, 0.05f)
            assertEquals(weight * 3f / (dt * dt), motion.accelerationY, 0.05f)
        }
    }

    @Test
    fun resamplingMirrorsFlickAndFastDirectionReversal() {
        for (hz in listOf(60f, 90f, 120f)) {
            val positive = LiquidLensMotion()
            val negative = LiquidLensMotion()
            val dt = 1f / hz
            val spec = LiquidLensFlexSpec.forSize(92f, 52f)
            repeat(30) { frame ->
                val t = frame * dt
                val x = 100f * kotlin.math.sin(t * 18f)
                positive.add(x, 0f, dt)
                negative.add(-x, 0f, dt)
                val right = LiquidLensFlexTarget.compute(positive.velocityX, 0f, positive.accelerationX, 0f, 92f, 52f, spec)
                val left = LiquidLensFlexTarget.compute(negative.velocityX, 0f, negative.accelerationX, 0f, 92f, 52f, spec)
                assertEquals(right.scaleX, left.scaleX, 0.0001f)
                assertEquals(right.scaleY, left.scaleY, 0.0001f)
                assertEquals(right.driftX, -left.driftX, 0.001f)
            }
        }
    }

    @Test
    fun animatorSubStepsAt480HzAndSettlesBackToIdentity() {
        val spec = LiquidLensFlexSpec.forSize(72f, 40f)
        val motion = LiquidLensMotion()
        val animator = LiquidLensFlexAnimator()

        // Simulate a fast flick across 10 frames at 60 Hz
        var x = 0f
        repeat(10) { i ->
            x += (i + 1) * 4f
            motion.add(x, 0f, 1f / 60f)
            val target = LiquidLensFlexTarget.compute(
                velocityX = motion.velocityX,
                velocityY = 0f,
                accelerationX = motion.accelerationX,
                accelerationY = 0f,
                widthDp = 72f,
                heightDp = 40f,
                spec = spec,
            )
            animator.step(target, spec, isTracking = true, deltaTimeSec = 1f / 60f)
        }
        assertFalse("animator should be displaced after flick", animator.isSettled)
        assertTrue("animator scaleX should stretch during acceleration", animator.scaleX > 1.005f)

        // Release and step to rest
        repeat(180) {
            animator.step(LiquidLensFlexTarget.Identity, spec, isTracking = false, deltaTimeSec = 1f / 60f)
        }
        assertTrue("animator must settle cleanly back to identity", animator.isSettled)
        assertEquals(1f, animator.scaleX, 0.001f)
        assertEquals(1f, animator.scaleY, 0.001f)
        assertTrue(abs(animator.driftX) < 0.01f)
    }
}
