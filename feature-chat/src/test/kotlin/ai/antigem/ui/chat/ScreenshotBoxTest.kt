package ai.antigem.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ScreenshotBoxTest {
    @Test fun reverseDragIsNormalizedAndClippedToImage() {
        assertEquals(ScreenshotBox(0f, .2f, 1f, .8f), screenshotBox(1.1f, .8f, -.1f, .2f))
    }

    @Test fun accidentalTapAndInvalidCoordinatesAreNotEmitted() {
        assertNull(screenshotBox(.5f, .5f, .501f, .501f))
        assertNull(screenshotBox(Float.NaN, .1f, .8f, .8f))
    }
}
