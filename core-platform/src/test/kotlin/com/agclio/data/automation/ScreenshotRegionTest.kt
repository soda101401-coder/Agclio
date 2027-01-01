package com.agclio.data.automation

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ScreenshotRegionTest {
    @Test fun croppedPixelsUseTheRegionOffsetAndScale() {
        val guard = AutomationFrameGuard()
        val region = ScreenshotRegion.parse(JSONObject("""{"region":[100,350,600,400]}"""), 1080, 2400)
        val frame = guard.recordScreenshot(7, 300, 200, 1080, 2400, region)
        fun resolve(x: Float, y: Float, img: Boolean = true) =
            guard.resolveCoordinates(frame.frameId, x, y, 7, 1080, 2400, img)
        assertEquals(CoordResolution.Valid(100f, 350f), resolve(0f, 0f))
        assertEquals(CoordResolution.Valid(400f, 550f), resolve(150f, 100f))
        assertEquals(CoordResolution.Valid(150f, 100f), resolve(150f, 100f, false))
        assertTrue(resolve(300f, 0f) is CoordResolution.Refused)
        assertTrue(guard.resolveCoordinates(frame.frameId, 0f, 0f, 8, 1080, 2400, true) is CoordResolution.Refused)
    }

    @Test fun malformedRegionsNeverFallBackToFullCapture() {
        assertNull(ScreenshotRegion.parse(JSONObject(), 100, 200))
        for (raw in listOf("null", "[1,2]", "[-1,0,1,1]", "[0,0,0,2]", "[0,0,1.5,2]",
            "[99,0,2,2]", "[0,199,10,2]", "[2147483647,0,3,2]")) {
            assertTrue(runCatching { ScreenshotRegion.parse(JSONObject("""{"region":$raw}"""), 100, 200) }.isFailure)
        }
    }

    @Test fun rotationDuringCropDoesNotMintAFrame() {
        val jpeg = PhoneJpeg(byteArrayOf(), 10, 20, ScreenshotRegion(0, 0, 10, 20), 100, 200)
        assertTrue(runCatching { jpeg.record(AutomationFrameGuard(), 1, 200, 100) }.isFailure)
    }
}
