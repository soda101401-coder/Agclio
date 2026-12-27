package ai.antigem.ui.video

import ai.antigem.core.video.AspectRatio
import ai.antigem.core.video.CaptionEvent
import ai.antigem.core.video.CaptionPreset
import ai.antigem.core.video.EditPlan
import ai.antigem.core.video.EditStyle
import ai.antigem.core.video.KeptSegment
import ai.antigem.core.video.MediaProbe
import ai.antigem.core.video.SafeZone
import ai.antigem.core.video.Token
import ai.antigem.core.video.TokenKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VideoStudioUiLogicTest {
    private val samplePlan = EditPlan(
        planId = "plan-1",
        version = 1,
        style = EditStyle.NATURAL,
        aspectRatio = AspectRatio.PORTRAIT_9X16,
        captionPreset = CaptionPreset.CLEAN,
        safeZone = SafeZone(top = 0.14f, bottom = 0.22f, left = 0.05f, right = 0.15f),
        probe = MediaProbe(durationMs = 10_000L, width = 1080, height = 1920),
        tokens = listOf(
            Token(id = 0, text = "你好", startMs = 500L, endMs = 1500L, kind = TokenKind.WORD),
            Token(id = 1, text = "嗯", startMs = 2000L, endMs = 2400L, kind = TokenKind.FILLER, deleted = true),
            Token(id = 2, text = "开始吧", startMs = 4000L, endMs = 5500L, kind = TokenKind.WORD),
        ),
        keptSegments = listOf(
            KeptSegment(index = 0, srcStartMs = 500L, srcEndMs = 1800L, outStartMs = 0L, outEndMs = 1300L),
            KeptSegment(index = 1, srcStartMs = 3800L, srcEndMs = 6000L, outStartMs = 1300L, outEndMs = 3500L, scale = 1.08f),
        ),
        captions = listOf(
            CaptionEvent(index = 0, outStartMs = 0L, outEndMs = 1200L, text = "你好", lines = listOf("你好")),
            CaptionEvent(index = 1, outStartMs = 1300L, outEndMs = 3400L, text = "开始吧", lines = listOf("开始吧")),
        ),
    )

    @Test
    fun mapsSourceAndOutputTimecodesConsistently() {
        assertEquals(500L, VideoStudioUiLogic.mapSourceToOutputMs(samplePlan, 1000L))
        // Inside cut gap snaps to next kept segment start on output timeline
        assertEquals(1300L, VideoStudioUiLogic.mapSourceToOutputMs(samplePlan, 2500L))
        assertEquals(2000L, VideoStudioUiLogic.mapSourceToOutputMs(samplePlan, 4500L))

        assertEquals(1000L, VideoStudioUiLogic.mapOutputToSourceMs(samplePlan, 500L))
        assertEquals(4500L, VideoStudioUiLogic.mapOutputToSourceMs(samplePlan, 2000L))
    }

    @Test
    fun resolvesActiveCaptionSegmentAndToken() {
        assertEquals("开始吧", VideoStudioUiLogic.findActiveCaption(samplePlan, 2100L)?.text)
        assertNull(VideoStudioUiLogic.findActiveCaption(samplePlan, 1250L))

        assertEquals(1, VideoStudioUiLogic.findActiveSegment(samplePlan, 4200L)?.index)
        assertNull(VideoStudioUiLogic.findActiveSegment(samplePlan, 2200L))

        assertEquals(0, VideoStudioUiLogic.findActiveTokenId(samplePlan, 1000L))
        // Deleted filler token is ignored as active word
        assertNull(VideoStudioUiLogic.findActiveTokenId(samplePlan, 2200L))
    }

    @Test
    fun formatsTimecodesCleanly() {
        assertEquals("00:00.0", VideoStudioUiLogic.formatTimecode(0L))
        assertEquals("01:05.4", VideoStudioUiLogic.formatTimecode(65_430L))
        assertEquals("12.8s", VideoStudioUiLogic.formatShortDuration(12_840L))
    }
}
