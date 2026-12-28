package com.agclio.core.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoExportPolicyTest {
    private fun probe(w: Int, h: Int) = MediaProbe(20_000, w, h)
    @Test fun sourceResolutionRetainsRealCrop() {
        assertEquals(1214 to 2160, Media3VideoEngine.resolveOutputDimensions(
            probe(3840, 2160), AspectRatio.PORTRAIT_9X16, Media3VideoEngine.ExportResolution.SOURCE))
        assertEquals(2160 to 3840, Media3VideoEngine.resolveOutputDimensions(
            probe(2160, 3840), AspectRatio.PORTRAIT_9X16, Media3VideoEngine.ExportResolution.SOURCE))
        assertEquals(2160 to 2160, Media3VideoEngine.resolveOutputDimensions(
            probe(3840, 2160), AspectRatio.SQUARE_1X1, Media3VideoEngine.ExportResolution.SOURCE))
        assertEquals(2160 to 1214, Media3VideoEngine.resolveOutputDimensions(
            probe(2160, 3840), AspectRatio.LANDSCAPE_16X9, Media3VideoEngine.ExportResolution.SOURCE))
    }
    @Test fun sourceDoesNotUpscaleToAnotherAspect() {
        assertEquals(404 to 720, Media3VideoEngine.resolveOutputDimensions(
            probe(1280, 720), AspectRatio.PORTRAIT_9X16, Media3VideoEngine.ExportResolution.SOURCE))
        assertEquals(1280 to 720, Media3VideoEngine.resolveOutputDimensions(
            probe(1280, 720), AspectRatio.ORIGINAL, Media3VideoEngine.ExportResolution.SOURCE))
    }
    @Test fun outputTimeBoundsDistinguishEndTrimFromFullTail() {
        val p = MediaProbe(10_000, 1920, 1080)
        val seg = KeptSegment(0, 1000, 10_000, 0, 9000, audioFadeMs=0)
        val plan = EditPlan("x", 1, EditStyle.NATURAL, AspectRatio.ORIGINAL, CaptionPreset.OFF,
            SafeZone(.05f,.05f,.05f,.05f), probe=p,keptSegments=listOf(seg))
        val policy=VideoExportPolicy.forPlan(plan, Media3VideoEngine.ExportResolution.SOURCE)
        assertTrue(policy.optimizeStartTrim)
        assertFalse(policy.forceVideoEncoding)
        assertTrue(VideoExportPolicy.forPlan(plan.copy(keptSegments=listOf(seg.copy(srcEndMs=9000))), Media3VideoEngine.ExportResolution.SOURCE).forceVideoEncoding)
        assertFalse(VideoExportPolicy.forPlan(plan.copy(keptSegments=listOf(seg.copy(scale=1.1f))), Media3VideoEngine.ExportResolution.SOURCE).optimizeStartTrim)
        assertFalse(VideoExportPolicy.forPlan(plan.copy(keptSegments=listOf(seg.copy(srcStartMs=0))), Media3VideoEngine.ExportResolution.SOURCE).optimizeStartTrim)
    }
    @Test fun hdrModeDoesNotFalselyInterpretHdrAsSdr() {
        val p = MediaProbe(10_000, 1920,1080,isHdr=true)
        val plan = EditPlan("x", 1, EditStyle.NATURAL, AspectRatio.ORIGINAL, CaptionPreset.OFF,
            SafeZone(.05f,.05f,.05f,.05f), probe=p,keptSegments=listOf(KeptSegment(0,0,10_000,0,10_000)))
        assertEquals(0,VideoExportPolicy.forPlan(plan,Media3VideoEngine.ExportResolution.SOURCE).hdrMode)
        assertEquals(2,VideoExportPolicy.forPlan(plan,Media3VideoEngine.ExportResolution.P1080).hdrMode)
    }
}
