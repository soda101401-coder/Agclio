package com.agclio.core.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoPlanSerializationTest {

    @Test
    fun editPlanMatchesRustCamelCaseContract() {
        val rustJson = """
            {
              "planId": "vp_1735280000000",
              "version": 2,
              "style": "tight",
              "aspectRatio": "9:16",
              "captionPreset": "bold_card",
              "safeZone": { "top": 0.15, "bottom": 0.22, "left": 0.06, "right": 0.17 },
              "targetLufs": -14.0,
              "probe": {
                "durationMs": 10000,
                "width": 1080,
                "height": 1920,
                "fps": 30.0,
                "hasAudio": true,
                "isHdr": true,
                "rotationDegrees": 90,
                "fileName": "clip.mp4",
                "contentUri": "content://media/external/video/media/1"
              },
              "tokens": [
                { "id": 0, "text": "大家好", "startMs": 0, "endMs": 600, "kind": "word", "deleted": false }
              ],
              "keptSegments": [
                {
                  "index": 0,
                  "srcStartMs": 0,
                  "srcEndMs": 600,
                  "outStartMs": 0,
                  "outEndMs": 600,
                  "scale": 1.15,
                  "focusX": 0.5,
                  "focusY": 0.38,
                  "audioFadeMs": 8
                }
              ],
              "captions": [
                {
                  "index": 1,
                  "outStartMs": 0,
                  "outEndMs": 600,
                  "text": "大家好",
                  "lines": ["大家好"],
                  "tokenIds": [0]
                }
              ],
              "stats": {
                "sourceDurationMs": 10000,
                "outputDurationMs": 600,
                "savedMs": 9400,
                "savedRatio": 0.94,
                "segmentCount": 1,
                "fillerCuts": 0,
                "retakeCuts": 0,
                "pauseCuts": 0,
                "manualCuts": 0,
                "mergedIslands": 0,
                "warnings": ["High removal ratio (94%)"]
              }
            }
        """.trimIndent()

        val plan = VideoBridgeClient.json.decodeFromString<EditPlan>(rustJson)
        assertEquals("vp_1735280000000", plan.planId)
        assertEquals(EditStyle.TIGHT, plan.style)
        assertEquals(AspectRatio.PORTRAIT_9X16, plan.aspectRatio)
        assertEquals(CaptionPreset.BOLD_CARD, plan.captionPreset)
        assertEquals(0.22f, plan.safeZone.bottom, 1e-4f)
        assertTrue(plan.probe.isHdr)
        assertEquals(8, plan.keptSegments[0].audioFadeMs)
        assertEquals(0.38f, plan.keptSegments[0].focusY, 1e-4f)
        assertEquals(1, plan.stats.warnings.size)
    }

    @Test
    fun cloudAsrParsesVerboseWordTimestamps() {
        val raw = """
            {
              "language": "zh",
              "words": [
                { "word": "今天", "start": 0.12, "end": 0.48 },
                { "word": "讲剪辑", "start": 0.50, "end": 1.05 }
              ]
            }
        """.trimIndent()

        val transcript = CloudAsrClient.parseVerboseJson(raw)
        assertEquals("zh", transcript.language)
        assertEquals(2, transcript.tokens.size)
        assertEquals(120L, transcript.tokens[0].startMs)
        assertEquals(1050L, transcript.tokens[1].endMs)
    }

    @Test
    fun peakDbfsDetectsSilenceBelowMinus60() {
        assertTrue(AudioTrackExtractor.computePeakDbfs(0) < -60.0)
        assertTrue(AudioTrackExtractor.computePeakDbfs(10) < -60.0)
        assertTrue(AudioTrackExtractor.computePeakDbfs(16_384) > -10.0)
    }

    @Test
    fun previewJumpHelperSkipsDeletedGapsCleanly() {
        val plan = EditPlan(
            planId = "p",
            version = 1,
            style = EditStyle.NATURAL,
            aspectRatio = AspectRatio.PORTRAIT_9X16,
            captionPreset = CaptionPreset.CLEAN,
            safeZone = SafeZone(0.15f, 0.22f, 0.06f, 0.17f),
            probe = MediaProbe(durationMs = 5000, width = 1080, height = 1920),
            keptSegments = listOf(
                KeptSegment(0, 500, 1500, 0, 1000),
                KeptSegment(1, 2500, 4000, 1000, 2500),
            ),
        )
        assertEquals(500L, Media3VideoEngine.nextPreviewJumpTargetMs(plan, 100L))
        assertNull(Media3VideoEngine.nextPreviewJumpTargetMs(plan, 1000L))
        assertEquals(2500L, Media3VideoEngine.nextPreviewJumpTargetMs(plan, 1800L))
        assertEquals(-1L, Media3VideoEngine.nextPreviewJumpTargetMs(plan, 4500L))
    }
}
