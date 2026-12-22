package ai.antigem.theme

import androidx.compose.animation.core.SnapSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.SpringSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppMessageEnterMotionTest {
    @Test
    fun regularBubbleAdaptsToMeasuredSizeWithoutReflow() {
        val short = AppMessageEnterMotion.startScale(100f, 44f, false)
        val multiline = AppMessageEnterMotion.startScale(270f, 133f, false)
        val tall = AppMessageEnterMotion.startScale(340f, 500f, false)
        assertTrue(short > multiline)
        assertEquals(0.88f, multiline, 0.001f)
        assertTrue(tall > multiline)
        assertTrue(500f * (1f - tall) <= 44.01f)
    }

    @Test
    fun supplementKeepsLargeCardsWithinBottomAnchoredTravel() {
        for (width in listOf(100f, 240f, 360f, 700f)) {
            for (height in listOf(32f, 48f, 120f, 300f, 600f)) {
                val scale = AppMessageEnterMotion.startScale(width, height, true)
                assertTrue(scale in 0.90f..1f)
                assertTrue(height * (1f - scale) <= 14.01f)
                assertTrue(width * (1f - scale) / 2f <= 18.01f)
            }
        }
    }

    @Test
    fun dualChannelSpecsAndTwoBeatRelayMatchCalibration() {
        val spatial = AppMessageEnterMotion.springSpec(reducedMotion = false) as SpringSpec<Float>
        val status = AppMessageEnterMotion.statusSpringSpec(reducedMotion = false) as SpringSpec<Float>
        val effects = AppMessageEnterMotion.effectsAlphaSpec(reducedMotion = false) as SpringSpec<Float>
        assertEquals(420f, spatial.stiffness, 0.01f)
        assertEquals(0.84f, spatial.dampingRatio, 0.001f)
        assertEquals(380f, status.stiffness, 0.01f)
        assertEquals(0.84f, status.dampingRatio, 0.001f)
        assertEquals(1_600f, effects.stiffness, 0.01f)
        assertEquals(Spring.DampingRatioNoBouncy, effects.dampingRatio, 0.001f)
        assertEquals(260L, AppMessageEnterMotion.STATUS_RELAY_MAX_WAIT_MS)
        assertTrue(AppMessageEnterMotion.effectsAlphaSpec(reducedMotion = true) is SnapSpec<*>)
    }
}
