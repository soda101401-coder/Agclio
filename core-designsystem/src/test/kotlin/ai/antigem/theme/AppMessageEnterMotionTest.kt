package ai.antigem.theme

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
        assertEquals(0.18f, multiline, 0.001f)
        assertTrue(tall > multiline)
        assertTrue(500f * (1f - tall) <= 128.01f)
    }

    @Test
    fun supplementKeepsLargeCardsWithinBottomAnchoredTravel() {
        for (width in listOf(100f, 240f, 360f, 700f)) {
            for (height in listOf(32f, 48f, 120f, 300f, 600f)) {
                val scale = AppMessageEnterMotion.startScale(width, height, true)
                assertTrue(scale in 0.88f..1f)
                assertTrue(height * (1f - scale) <= 14.01f)
                assertTrue(width * (1f - scale) / 2f <= 18.01f)
            }
        }
    }
}
