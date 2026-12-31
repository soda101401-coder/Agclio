package com.agclio.core.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoMultiTrackTest {
    @Test
    fun detachedVoiceRetainsRateChangesAndLegacyEndpoints() {
        val voice = AudioTrackClip(
            "voice", PRIMARY_ASSET_ID, AudioTrackRole.DETACHED_VOICE,
            srcStartMs = 4000, srcEndMs = 10000, outStartMs = 3000, outEndMs = 8000,
            speedChanges = listOf(SpeedChange(4000, 2f), SpeedChange(6000, 1f)),
        )
        val segment = requireNotNull(voice.detachedSegment())
        assertEquals(6000L, segment.sourceAtOutput(4000L))
        assertEquals(1f, segment.speedAtSource(6000L), 0f)
        assertEquals(5000L, segment.outputAtSource(7000L))
        val legacy = requireNotNull(voice.copy(speedChanges = emptyList()).detachedSegment())
        assertEquals(7000L, legacy.sourceAtOutput(5500L))
    }


    @Test
    fun clippedSpeedChangesUseAbsoluteSourceTimeAndRestoreRate() {
        val segment = KeptSegment(
            index = 1, srcStartMs = 4000, srcEndMs = 10000, outStartMs = 3000, outEndMs = 8000,
            speed = 2f, speedChanges = listOf(SpeedChange(6000, 1f)),
        )
        assertEquals(2f, segment.speedAtSource(5999), 0f)
        assertEquals(1f, segment.speedAtSource(6000), 0f)
        assertEquals(3500L, segment.outputAtSource(5000))
        assertEquals(7000L, segment.sourceAtOutput(5000))
        assertEquals(8000L, segment.outputAtSource(10000))
        assertEquals(10000L, segment.sourceAtOutput(8000))
    }

    @Test
    fun multiTrackPlanAndClipOpsRoundTripWithRustWireContract() {
        val rustJson = """
            {
              "planId": "vp_mt_1",
              "version": 3,
              "style": "natural",
              "aspectRatio": "9:16",
              "captionPreset": "clean",
              "safeZone": { "top": 0.15, "bottom": 0.34, "left": 0.11, "right": 0.18 },
              "targetLufs": -14.0,
              "probe": {
                "durationMs": 10000,
                "width": 1080,
                "height": 1920,
                "fps": 30.0,
                "hasAudio": true,
                "fileName": "main.mp4",
                "contentUri": "content://media/external/video/media/1"
              },
              "assets": [
                {
                  "assetId": "primary",
                  "kind": "video",
                  "probe": { "durationMs": 10000, "width": 1080, "height": 1920, "hasAudio": true, "fileName": "main.mp4" }
                },
                {
                  "assetId": "broll_1",
                  "kind": "video",
                  "probe": { "durationMs": 4000, "width": 1080, "height": 1920, "hasAudio": false, "fileName": "broll.mp4" },
                  "label": "Product closeup"
                },
                {
                  "assetId": "bgm_1",
                  "kind": "audio",
                  "probe": { "durationMs": 60000, "width": 0, "height": 0, "hasAudio": true, "fileName": "lo_fi.mp3" }
                }
              ],
              "tokens": [],
              "keptSegments": [
                {
                  "index": 0,
                  "srcStartMs": 0,
                  "srcEndMs": 2000,
                  "outStartMs": 0,
                  "outEndMs": 2000,
                  "scale": 1.0,
                  "focusX": 0.5,
                  "focusY": 0.38,
                  "audioFadeMs": 24,
                  "colorGrade": { "preset": "cinematic", "contrast": 0.05 }
                },
                {
                  "index": 1,
                  "assetId": "broll_1",
                  "srcStartMs": 0,
                  "srcEndMs": 3000,
                  "outStartMs": 2000,
                  "outEndMs": 5000,
                  "scale": 1.0,
                  "focusX": 0.5,
                  "focusY": 0.38,
                  "audioFadeMs": 0,
                  "muted": true,
                  "audioDetached": true,
                  "transitionIn": { "kind": "fade_black", "durationMs": 250 }
                }
              ],
              "audioTracks": [
                {
                  "clipId": "detached_0",
                  "assetId": "primary",
                  "role": "detached_voice",
                  "srcStartMs": 2000,
                  "srcEndMs": 5000,
                  "outStartMs": 2000,
                  "outEndMs": 5000,
                  "volume": 1.0,
                  "looping": false,
                  "fadeInMs": 12,
                  "fadeOutMs": 12,
                  "duckUnderSpeech": false
                },
                {
                  "clipId": "bgm_main",
                  "assetId": "bgm_1",
                  "role": "bgm",
                  "srcStartMs": 0,
                  "outStartMs": 0,
                  "outEndMs": 5000,
                  "volume": 0.35,
                  "looping": true,
                  "fadeInMs": 300,
                  "fadeOutMs": 500,
                  "duckUnderSpeech": true
                }
              ],
              "ducking": {
                "enabled": true,
                "attackMs": 20,
                "releaseMs": 250,
                "duckDb": -12.0,
                "speechThresholdDb": -20.0
              },
              "overlays": [
                {
                  "overlayId": "intro_title",
                  "kind": "lower_third",
                  "text": "Agclio Studio",
                  "subtitle": "Multi-track Engine",
                  "outStartMs": 0,
                  "outEndMs": 2500,
                  "position": "bottom_left",
                  "stylePreset": "bold_card"
                }
              ],
              "captions": [],
              "stats": {
                "sourceDurationMs": 10000,
                "outputDurationMs": 5000,
                "savedMs": 5000,
                "savedRatio": 0.5,
                "segmentCount": 2,
                "fillerCuts": 0,
                "retakeCuts": 0,
                "pauseCuts": 0,
                "manualCuts": 0,
                "mergedIslands": 0,
                "assetCount": 3,
                "audioTrackCount": 2,
                "overlayCount": 1
              }
            }
        """.trimIndent()

        val plan = VideoBridgeClient.json.decodeFromString<EditPlan>(rustJson)
        assertEquals(3, plan.assets.size)
        assertEquals(AssetKind.AUDIO, plan.assets[2].kind)
        assertEquals("broll_1", plan.keptSegments[1].assetId)
        assertTrue(plan.keptSegments[1].audioDetached)
        assertEquals(TransitionKind.FADE_BLACK, plan.keptSegments[1].transitionIn?.kind)
        assertEquals(AudioTrackRole.DETACHED_VOICE, plan.audioTracks[0].role)
        assertEquals(AudioTrackRole.BGM, plan.audioTracks[1].role)
        assertTrue(plan.audioTracks[1].looping)
        assertEquals(-12f, plan.ducking.duckDb, 1e-4f)
        assertEquals(OverlayKind.LOWER_THIRD, plan.overlays[0].kind)
        assertEquals(OverlayPosition.BOTTOM_LEFT, plan.overlays[0].position)

        // Verify polymorphic ClipEditOp uses `"op"` discriminator matching Rust serde tag
        val patch = EditPatch(
            addClipOps = listOf(
                ClipEditOp.InsertBroll(assetId = "broll_1", outStartMs = 2000L, outEndMs = 5000L),
                ClipEditOp.SetClipSpeed(segmentIndex = 0, speed = 1.5f),
            ),
        )
        val encoded = VideoBridgeClient.json.encodeToString(EditPatch.serializer(), patch)
        assertTrue(encoded.contains("\"op\":\"insert_broll\""))
        assertTrue(encoded.contains("\"op\":\"set_clip_speed\""))
        val decoded = VideoBridgeClient.json.decodeFromString(EditPatch.serializer(), encoded)
        assertEquals(patch.addClipOps, decoded.addClipOps)
    }

    @Test
    fun exportPolicyDisablesPacketCopyWhenMultiTrackOrEffectsActive() {
        val probe = MediaProbe(10_000L, 1920, 1080)
        val baseSeg = KeptSegment(0, 1000L, 10_000L, 0L, 9000L, audioFadeMs = 0)
        val basePlan = EditPlan(
            planId = "p", version = 1, style = EditStyle.NATURAL,
            aspectRatio = AspectRatio.ORIGINAL, captionPreset = CaptionPreset.OFF,
            safeZone = SafeZone(0.05f, 0.05f, 0.05f, 0.05f),
            probe = probe, keptSegments = listOf(baseSeg),
        )
        assertTrue(VideoExportPolicy.forPlan(basePlan, Media3VideoEngine.ExportResolution.SOURCE).optimizeStartTrim)

        assertFalse(
            VideoExportPolicy.forPlan(
                basePlan.copy(keptSegments = listOf(baseSeg.copy(speed = 1.25f))),
                Media3VideoEngine.ExportResolution.SOURCE,
            ).optimizeStartTrim,
        )
        assertFalse(
            VideoExportPolicy.forPlan(
                basePlan.copy(keptSegments = listOf(baseSeg.copy(colorGrade = ColorGrade(preset = "warm")))),
                Media3VideoEngine.ExportResolution.SOURCE,
            ).optimizeStartTrim,
        )
        assertFalse(
            VideoExportPolicy.forPlan(
                basePlan.copy(keptSegments = listOf(baseSeg.copy(rotationDegrees = 90))),
                Media3VideoEngine.ExportResolution.SOURCE,
            ).optimizeStartTrim,
        )
        assertFalse(
            VideoExportPolicy.forPlan(
                basePlan.copy(audioTracks = listOf(AudioTrackClip("bgm", "bgm_1"))),
                Media3VideoEngine.ExportResolution.SOURCE,
            ).optimizeStartTrim,
        )
        assertFalse(
            VideoExportPolicy.forPlan(
                basePlan.copy(overlays = listOf(OverlayItem("t1", OverlayKind.TITLE, "Hi", null, 0L, 2000L))),
                Media3VideoEngine.ExportResolution.SOURCE,
            ).optimizeStartTrim,
        )
    }

    @Test
    fun speechWindowsMergePrimaryAndDetachedVoiceAndDuckGainMatchesDb() {
        val probe = MediaProbe(10_000L, 1080, 1920, hasAudio = true)
        val plan = EditPlan(
            planId = "p", version = 1, style = EditStyle.NATURAL,
            aspectRatio = AspectRatio.PORTRAIT_9X16, captionPreset = CaptionPreset.OFF,
            safeZone = SafeZone(0.15f, 0.34f, 0.11f, 0.18f),
            probe = probe,
            keptSegments = listOf(
                KeptSegment(0, 0L, 2000L, 0L, 2000L),
                KeptSegment(1, 0L, 3000L, 2000L, 5000L, assetId = "broll_1", muted = true, audioDetached = true),
                KeptSegment(2, 5000L, 7000L, 5000L, 7000L),
            ),
            audioTracks = listOf(
                AudioTrackClip("dv", PRIMARY_ASSET_ID, AudioTrackRole.DETACHED_VOICE, 2000L, 5000L, 2000L, 5000L),
            ),
        )
        val windows = GainAndDuckingAudioProcessor.speechWindowsForPlan(plan)
        assertEquals(1, windows.size)
        assertEquals(0L..6999L, windows[0])
        assertTrue(GainAndDuckingAudioProcessor.isInsideSpeech(3500L, windows))
        assertFalse(GainAndDuckingAudioProcessor.isInsideSpeech(7500L, windows))

        // -12 dB ~= 0.2512 linear gain
        assertEquals(0.2512f, GainAndDuckingAudioProcessor.dbToLinear(-12f), 0.002f)
        assertEquals(0.5f, GainAndDuckingAudioProcessor.computeFadeGain(150L, 5000L, 300, 500), 1e-3f)
        assertEquals(0.5f, GainAndDuckingAudioProcessor.computeFadeGain(4750L, 5000L, 300, 500), 1e-3f)
    }

    @Test
    fun exportQaFailsClosedOnMissingTracksOrSevereDurationDrift() {
        val probe = MediaProbe(10_000L, 1080, 1920, hasAudio = true)
        val plan = EditPlan(
            planId = "p", version = 1, style = EditStyle.NATURAL,
            aspectRatio = AspectRatio.PORTRAIT_9X16, captionPreset = CaptionPreset.OFF,
            safeZone = SafeZone(0.15f, 0.34f, 0.11f, 0.18f),
            probe = probe,
            keptSegments = listOf(KeptSegment(0, 0L, 8000L, 0L, 8000L)),
            stats = PlanStats(sourceDurationMs = 10_000L, outputDurationMs = 8000L),
        )

        assertEquals(270 to 480, sheetCell(1080, 1920))
        assertEquals(270 to 480, sheetCell(720, 1280))
        assertEquals(384 to 216, sheetCell(1920, 1080))
        assertEquals(400 to 400, sheetCell(1080, 1080))
        assertTrue(VideoExportQa.aspectError(plan, 1080, 1920) == null)
        assertTrue(VideoExportQa.aspectError(plan, 1920, 1080) != null)
        val ok = VideoExportQa.evaluate(plan, 2_400_000L, 7950L, hasVideoTrack = true, hasAudioTrack = true)
        assertTrue(ok.passed)
        assertTrue(ok.warnings.isEmpty())

        val warn = VideoExportQa.evaluate(plan, 2_400_000L, 7300L, hasVideoTrack = true, hasAudioTrack = true)
        assertTrue(warn.passed)
        assertEquals(1, warn.warnings.size)

        val missingAudio = VideoExportQa.evaluate(plan, 2_400_000L, 8000L, hasVideoTrack = true, hasAudioTrack = false)
        assertFalse(missingAudio.passed)

        val truncated = VideoExportQa.evaluate(plan, 500_000L, 2000L, hasVideoTrack = true, hasAudioTrack = true)
        assertFalse(truncated.passed)

        val empty = VideoExportQa.evaluate(plan, 0L, 0L, hasVideoTrack = false, hasAudioTrack = false)
        assertFalse(empty.passed)
    }
}
