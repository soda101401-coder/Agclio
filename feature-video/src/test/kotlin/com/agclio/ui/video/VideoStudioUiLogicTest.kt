package com.agclio.ui.video

import com.agclio.core.video.AspectRatio
import com.agclio.core.video.AudioTrackClip
import com.agclio.core.video.CaptionEvent
import com.agclio.core.video.CaptionPreset
import com.agclio.core.video.CaptionWordTiming
import com.agclio.core.video.OverlayItem
import com.agclio.core.video.PipTrackItem
import com.agclio.core.video.ShotSheet
import com.agclio.core.video.ShotSheetEntry
import com.agclio.core.video.WordAnchor
import com.agclio.core.video.EditPlan
import com.agclio.core.video.EditStyle
import com.agclio.core.video.KeptSegment
import com.agclio.core.video.MediaProbe
import com.agclio.core.video.SafeZone
import com.agclio.core.video.Token
import com.agclio.core.video.TokenKind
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
    fun outputSeekKeepsRepeatedSourceTimestampsOnTheirOwnAssets() {
        val plan = samplePlan.copy(keptSegments = listOf(
            KeptSegment(index = 0, srcStartMs = 0, srcEndMs = 4000, outStartMs = 0, outEndMs = 4000),
            KeptSegment(index = 1, assetId = "broll", srcStartMs = 0, srcEndMs = 2000, outStartMs = 4000, outEndMs = 6000),
            KeptSegment(index = 2, srcStartMs = 4000, srcEndMs = 8000, outStartMs = 6000, outEndMs = 8000, speed = 2f),
        ))
        assertEquals(1 to 1000L, VideoStudioUiLogic.resolveOutputPlaylistPosition(plan, 5000L))
        assertEquals(1 to 0L, VideoStudioUiLogic.resolveOutputPlaylistPosition(plan, 4000L))
        assertEquals(2 to 2000L, VideoStudioUiLogic.resolveOutputPlaylistPosition(plan, 7000L))
        assertEquals(2 to 4000L, VideoStudioUiLogic.resolveOutputPlaylistPosition(plan, 8000L))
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

    @Test
    fun resolvesActiveOverlaysPipWordsAndAnchoredTokens() {
        val richPlan = samplePlan.copy(
            overlays = listOf(
                OverlayItem(
                    overlayId = "ov_1",
                    text = "限时直降",
                    outStartMs = 200L,
                    outEndMs = 1200L,
                    wordAnchor = WordAnchor(startTokenId = 0, endTokenId = 0),
                ),
            ),
            pipTracks = listOf(
                PipTrackItem(
                    pipId = "pip_1",
                    assetId = "broll_1",
                    outStartMs = 1000L,
                    outEndMs = 2500L,
                    wordAnchor = WordAnchor(startTokenId = 2, endTokenId = 2),
                ),
            ),
            audioTracks = listOf(
                AudioTrackClip(
                    clipId = "sfx_1",
                    assetId = "sfx_whoosh",
                    outStartMs = 1300L,
                    wordAnchor = WordAnchor(startTokenId = 2),
                ),
            ),
        )
        val sheet = ShotSheet(
            title = "测试分镜",
            entries = listOf(
                ShotSheetEntry(
                    entryId = "e1",
                    outStartMs = 0L,
                    outEndMs = 1300L,
                    wordAnchor = WordAnchor(startTokenId = 0, endTokenId = 1),
                ),
            ),
        )

        assertEquals(listOf("ov_1"), VideoStudioUiLogic.findActiveOverlays(richPlan, 500L).map { it.overlayId })
        assertEquals(emptyList<String>(), VideoStudioUiLogic.findActiveOverlays(richPlan, 1500L).map { it.overlayId })
        assertEquals(listOf("pip_1"), VideoStudioUiLogic.findActivePipTracks(richPlan, 1500L).map { it.pipId })
        assertEquals(setOf(0, 1, 2), VideoStudioUiLogic.anchoredTokenIds(richPlan, sheet))

        val wordCaption = CaptionEvent(
            index = 0,
            outStartMs = 0L,
            outEndMs = 1200L,
            text = "你好世界",
            lines = listOf("你好世界"),
            words = listOf(
                CaptionWordTiming(tokenId = 0, text = "你好", outStartMs = 0L, outEndMs = 500L),
                CaptionWordTiming(tokenId = 1, text = "世界", outStartMs = 500L, outEndMs = 1200L),
            ),
        )
        assertEquals(0, VideoStudioUiLogic.findActiveCaptionWordIndex(wordCaption, 300L))
        assertEquals(1, VideoStudioUiLogic.findActiveCaptionWordIndex(wordCaption, 700L))
        assertNull(VideoStudioUiLogic.findActiveCaptionWordIndex(wordCaption, 1500L))
    }

    @Test
    fun roundTripsCropPresetsDeterministically() {
        for (preset in CropPreset.entries) {
            val rect = VideoStudioUiLogic.cropRectForPreset(preset)
            assertEquals(preset, VideoStudioUiLogic.matchCropPreset(rect))
        }
    }
}
