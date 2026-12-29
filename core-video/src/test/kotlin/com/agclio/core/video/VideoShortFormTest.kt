package com.agclio.core.video

import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class VideoShortFormTest {

    @Test
    fun shortFormRustJsonContractRoundTripsCleanly() {
        val rustJson = """
            {
              "planId": "sf_001",
              "version": 3,
              "style": "tight",
              "aspectRatio": "9:16",
              "captionPreset": "bold_card",
              "shortFormPreset": "feed_ad",
              "safeZone": { "top": 0.15, "bottom": 0.34, "left": 0.11, "right": 0.18 },
              "targetLufs": -14.0,
              "probe": { "durationMs": 12000, "width": 1080, "height": 1920, "fps": 30.0, "hasAudio": true },
              "assets": [
                { "assetId": "primary", "kind": "video", "probe": { "durationMs": 12000, "width": 1080, "height": 1920 } },
                { "assetId": "facecam", "kind": "video", "probe": { "durationMs": 6000, "width": 1080, "height": 1920 } },
                { "assetId": "badge", "kind": "image", "probe": { "durationMs": 0, "width": 512, "height": 512, "hasAudio": false } }
              ],
              "keptSegments": [
                {
                  "index": 0,
                  "srcStartMs": 0,
                  "srcEndMs": 6000,
                  "outStartMs": 0,
                  "outEndMs": 6000,
                  "scale": 1.0,
                  "focusX": 0.5,
                  "focusY": 0.38,
                  "audioFadeMs": 24,
                  "cropRect": { "left": 0.0, "top": 0.25, "right": 1.0, "bottom": 0.75 },
                  "cropFitMode": "blur_bg",
                  "mask": { "kind": "rounded_rect", "cornerRadius": 0.15, "feather": 0.03 },
                  "effects": [
                    { "kind": "zoom_punch", "intensity": 0.75, "durationMs": 260 },
                    { "kind": "vignette", "intensity": 0.35 }
                  ],
                  "keyframes": [
                    { "timeMs": 0, "scale": 1.0, "easing": "linear" },
                    { "timeMs": 1200, "scale": 1.15, "translateX": 0.04, "easing": "ease_out" }
                  ],
                  "transitionIn": { "kind": "flash_white", "durationMs": 200 }
                }
              ],
              "overlays": [
                {
                  "overlayId": "st_1",
                  "kind": "sticker",
                  "assetId": "badge",
                  "outStartMs": 500,
                  "outEndMs": 3000,
                  "position": "top_right",
                  "scale": 0.4,
                  "entranceAnim": "pop",
                  "mask": { "kind": "circle" }
                }
              ],
              "pipTracks": [
                {
                  "pipId": "pip_cam",
                  "assetId": "facecam",
                  "srcStartMs": 0,
                  "srcEndMs": 4000,
                  "outStartMs": 1000,
                  "outEndMs": 5000,
                  "x": 0.75,
                  "y": 0.22,
                  "scale": 0.32,
                  "muted": true,
                  "mask": { "kind": "circle" }
                }
              ],
              "stats": {
                "sourceDurationMs": 12000,
                "outputDurationMs": 6000,
                "segmentCount": 1,
                "assetCount": 3,
                "overlayCount": 1,
                "pipTrackCount": 1
              }
            }
        """.trimIndent()

        val plan = VideoBridgeClient.json.decodeFromString<EditPlan>(rustJson)
        assertEquals(ShortFormPreset.FEED_AD, plan.shortFormPreset)
        assertEquals(1, plan.pipTracks.size)
        assertEquals(1, plan.stats.pipTrackCount)
        val seg = plan.keptSegments.single()
        assertNotNull(seg.cropRect)
        assertEquals(0.25f, seg.cropRect!!.top, 1e-4f)
        assertEquals(CropFitMode.BLUR_BG, seg.cropFitMode)
        assertEquals(MaskKind.ROUNDED_RECT, seg.mask?.kind)
        assertEquals(2, seg.effects.size)
        assertEquals(2, seg.keyframes.size)
        assertEquals(TransitionKind.FLASH_WHITE, seg.transitionIn?.kind)
        assertEquals(OverlayKind.STICKER, plan.overlays.single().kind)
        assertEquals(OverlayEntranceAnim.POP, plan.overlays.single().entranceAnim)

        val encoded = VideoBridgeClient.json.encodeToString(plan)
        val reparsed = VideoBridgeClient.json.decodeFromString<EditPlan>(encoded)
        assertEquals(plan, reparsed)
    }

    @Test
    fun keyframeInterpolatorHandlesEasingAndEntranceAnimations() {
        val kfs = listOf(
            TransformKeyframe(timeMs = 0L, scale = 1.0f, translateX = 0f, opacity = 0f, easing = EasingKind.LINEAR),
            TransformKeyframe(timeMs = 1000L, scale = 2.0f, translateX = 0.5f, opacity = 1f, easing = EasingKind.EASE_OUT),
        )
        val mid = KeyframeInterpolator.evaluate(kfs, 500L)
        // ease_out at t=0.5 is 1 - 0.5^3 = 0.875
        assertEquals(1.875f, mid.scale, 1e-3f)
        assertEquals(0.4375f, mid.translateX, 1e-3f)
        assertEquals(0.875f, mid.opacity, 1e-3f)

        val popMid = KeyframeInterpolator.evaluateEntrance(OverlayEntranceAnim.POP, 182L, 260L)
        assertTrue("POP overshoot should exceed 1.0 near 70%", popMid.scale > 1.05f)
        val popDone = KeyframeInterpolator.evaluateEntrance(OverlayEntranceAnim.POP, 300L, 260L)
        assertEquals(1.0f, popDone.scale, 1e-4f)

        val zoomBurst = KeyframeInterpolator.evaluateClipEffects(
            listOf(VisualEffectSpec(VisualEffectKind.ZOOM_PUNCH, intensity = 1.0f, durationMs = 200)),
            timeMs = 0L,
        )
        assertTrue("Zoom punch should start zoomed in", zoomBurst.scale > 1.2f)
    }

    @Test
    fun exportPolicyDisablesStartTrimOptimizationForShortFormEffectsAndPip() {
        val baseProbe = MediaProbe(durationMs = 10_000L, width = 1080, height = 1920)
        val trimmedSeg = KeptSegment(
            index = 0,
            srcStartMs = 1_000L,
            srcEndMs = 10_000L,
            outStartMs = 0L,
            outEndMs = 9_000L,
        )
        val cleanPlan = EditPlan(
            planId = "p",
            version = 1,
            style = EditStyle.NATURAL,
            aspectRatio = AspectRatio.ORIGINAL,
            captionPreset = CaptionPreset.OFF,
            safeZone = SafeZone(0.05f, 0.05f, 0.05f, 0.05f),
            probe = baseProbe,
            keptSegments = listOf(trimmedSeg),
        )
        assertTrue(VideoExportPolicy.forPlan(cleanPlan, Media3VideoEngine.ExportResolution.SOURCE).optimizeStartTrim)

        val croppedPlan = cleanPlan.copy(
            keptSegments = listOf(trimmedSeg.copy(cropRect = CropRect(0f, 0.2f, 1f, 0.8f))),
        )
        assertFalse(VideoExportPolicy.forPlan(croppedPlan, Media3VideoEngine.ExportResolution.SOURCE).optimizeStartTrim)

        val maskedPlan = cleanPlan.copy(
            keptSegments = listOf(trimmedSeg.copy(mask = MaskSpec(kind = MaskKind.CIRCLE))),
        )
        assertFalse(VideoExportPolicy.forPlan(maskedPlan, Media3VideoEngine.ExportResolution.SOURCE).optimizeStartTrim)

        val pipPlan = cleanPlan.copy(
            pipTracks = listOf(PipTrackItem("pip1", "cam", outStartMs = 0L, outEndMs = 2000L)),
        )
        assertFalse(VideoExportPolicy.forPlan(pipPlan, Media3VideoEngine.ExportResolution.SOURCE).optimizeStartTrim)
    }

    @Test
    fun voiceoverSynthesizerSplitsSentencesAndBuildsValidWavHeader() {
        val sentences = VideoVoiceoverSynthesizer.splitScriptSentences(
            "姐妹们看过来！这款防晒真的不搓泥。\n上脸三秒成膜，夏天必备？",
        )
        assertEquals(3, sentences.size)
        assertEquals("姐妹们看过来！", sentences[0])
        assertEquals("这款防晒真的不搓泥。", sentences[1])
        assertEquals("上脸三秒成膜，夏天必备？", sentences[2])

        // 1 second of 24kHz mono 16-bit PCM = 48,000 bytes
        assertEquals(1_000L, VideoVoiceoverSynthesizer.pcmBytesToDurationMs(48_000L))
        val header = VideoVoiceoverSynthesizer.buildWavHeader(48_000)
        assertEquals(44, header.size)
        assertEquals("RIFF", String(header, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(header, 8, 4, Charsets.US_ASCII))
        val bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(48_036, bb.getInt(4))
        assertEquals(24_000, bb.getInt(24))
        assertEquals(48_000, bb.getInt(40))
    }

    @Test
    fun claimedFrameJobValidatesSecondaryAssetSamples() {
        val probe = MediaProbe(durationMs = 10_000L, width = 1080, height = 1920)
        val broll = MediaAsset(
            assetId = "broll_ad",
            kind = AssetKind.VIDEO,
            probe = MediaProbe(durationMs = 5_000L, width = 1080, height = 1920),
        )
        val plan = EditPlan(
            planId = "p1",
            version = 1,
            style = EditStyle.TIGHT,
            aspectRatio = AspectRatio.PORTRAIT_9X16,
            captionPreset = CaptionPreset.CLEAN,
            safeZone = SafeZone(0.15f, 0.34f, 0.11f, 0.18f),
            probe = probe,
            assets = listOf(MediaAsset(PRIMARY_ASSET_ID, AssetKind.VIDEO, probe), broll),
            keptSegments = listOf(KeptSegment(0, 0L, 10_000L, 0L, 10_000L)),
            stats = PlanStats(sourceDurationMs = 10_000L, outputDurationMs = 10_000L),
        )
        val validJob = ClaimedFrameJob(
            jobId = "j1",
            planId = "p1",
            version = 1,
            plan = plan,
            frameTimesMs = listOf(500L, 2500L),
            samples = listOf(
                VisualSample(0, 500L, 500L, 0L, 5_000L, 0L),
                VisualSample(1, 2500L, 2500L, 0L, 5_000L, 0L),
            ),
            sampling = "sync",
            assetId = "broll_ad",
        )
        assertEquals("broll_ad", validJob.validate().targetSecondaryAsset?.assetId)
    }

    @Test
    fun wordAnchorAndShotSheetJsonMatchRustSerdeSchema() {
        val anchor = WordAnchor(
            startTokenId = 3,
            endTokenId = 5,
            phrase = "核心卖点",
            startOffsetMs = -100L,
            endOffsetMs = 150L,
        )
        val sheet = ShotSheet(
            title = "信息流分镜",
            preset = ShortFormPreset.FEED_AD,
            entries = listOf(
                ShotSheetEntry(
                    entryId = "e1",
                    sentenceIndex = 0,
                    narrationText = "3秒看懂",
                    wordAnchor = anchor,
                    outStartMs = 500L,
                    outEndMs = 2500L,
                    assetId = "broll_1",
                    srcStartMs = 0L,
                    srcEndMs = 2000L,
                    shotId = "shot_1",
                    status = ShotEntryStatus.APPROVED,
                ),
            ),
        )
        val encoded = VideoBridgeClient.json.encodeToString(ShotSheet.serializer(), sheet)
        assertTrue(encoded.contains("\"preset\":\"feed_ad\""))
        assertTrue(encoded.contains("\"status\":\"approved\""))
        assertTrue(encoded.contains("\"startTokenId\":3"))
        val decoded = VideoBridgeClient.json.decodeFromString(ShotSheet.serializer(), encoded)
        assertEquals(sheet, decoded)
    }

    @Test
    fun autoReframer16x9To9x16SuppressesMicroJitterAndTracksPan() {
        val samples = listOf(
            SubjectSample(0L, SubjectBox(0.15f, 0.2f, 0.35f, 0.6f, 0.95f)),
            SubjectSample(500L, SubjectBox(0.16f, 0.2f, 0.36f, 0.6f, 0.94f)),
            SubjectSample(1500L, SubjectBox(0.65f, 0.2f, 0.85f, 0.6f, 0.96f)),
            SubjectSample(2500L, SubjectBox(0.68f, 0.2f, 0.88f, 0.6f, 0.96f)),
            SubjectSample(3500L, null),
        )
        val result = VideoAutoReframer.computeAutoReframe(
            srcWidth = 1920,
            srcHeight = 1080,
            targetAspect = AspectRatio.PORTRAIT_9X16,
            samples = samples,
        )
        val cropW = result.cropRect.right - result.cropRect.left
        assertTrue(kotlin.math.abs(cropW - 0.3164f) < 0.01f)
        assertEquals(4, result.detectedSampleCount)
        assertTrue(result.keyframes.size >= 2)
        assertEquals(0L, result.keyframes.first().timeMs)
        assertTrue(result.keyframes.none { it.timeMs == 500L })
    }

    @Test
    fun shotIndexerAdaptiveIntervalsAndSegmentationWorkDeterministically() {
        assertEquals(1_500L, VideoShotIndexer.computeScanIntervalMs(15_000L, ShotSamplingMode.ECO))
        assertEquals(2_200L, VideoShotIndexer.computeScanIntervalMs(90_000L, ShotSamplingMode.ECO))
        assertEquals(3_000L, VideoShotIndexer.computeScanIntervalMs(240_000L, ShotSamplingMode.ECO))

        assertEquals(1_000L, VideoShotIndexer.computeScanIntervalMs(20_000L, ShotSamplingMode.AUTO))
        assertEquals(1_500L, VideoShotIndexer.computeScanIntervalMs(120_000L, ShotSamplingMode.AUTO))
        assertEquals(2_500L, VideoShotIndexer.computeScanIntervalMs(200_000L, ShotSamplingMode.AUTO))

        assertEquals(500L, VideoShotIndexer.computeScanIntervalMs(60_000L, ShotSamplingMode.FINE))
        assertEquals(1_000L, VideoShotIndexer.computeScanIntervalMs(360_000L, ShotSamplingMode.FINE))

        // Hard cut at 2000ms + sharpest frame selection inside each shot
        val dark = FloatArray(16) { 0.1f }
        val bright = FloatArray(16) { 0.85f }
        val samples = listOf(
            VideoShotIndexer.FrameSampleMetrics(0L, dark, sharpnessScore = 0.45f),
            VideoShotIndexer.FrameSampleMetrics(1_000L, dark, sharpnessScore = 0.92f),
            VideoShotIndexer.FrameSampleMetrics(2_000L, bright, sharpnessScore = 0.50f),
            VideoShotIndexer.FrameSampleMetrics(3_000L, bright, sharpnessScore = 0.88f),
        )
        val shots = VideoShotIndexer.segmentShotsFromSamples(samples, durationMs = 4_000L, mode = ShotSamplingMode.AUTO)
        assertEquals(2, shots.size)
        assertEquals(0L, shots[0].startMs)
        assertEquals(2_000L, shots[0].endMs)
        assertEquals(1_000L, shots[0].keyframeMs)
        assertEquals(0.92f, shots[0].sharpnessScore, 1e-4f)
        assertEquals(2_000L, shots[1].startMs)
        assertEquals(4_000L, shots[1].endMs)
        assertEquals(3_000L, shots[1].keyframeMs)

        // Low-information 9s static take folds into 1 STATIC_HOLD cell with full staticSpanMs
        val staticSamples = (0L..8_000L step 1_000L).map { t ->
            VideoShotIndexer.FrameSampleMetrics(t, dark, sharpnessScore = 0.7f, dHash64 = 0x1122334455667788L)
        }
        val folded = VideoShotIndexer.segmentShotsFromSamples(staticSamples, durationMs = 9_000L, mode = ShotSamplingMode.AUTO)
        assertEquals(1, folded.size)
        assertEquals(ShotKind.STATIC_HOLD, folded[0].shotKind)
        assertEquals(9_000L, folded[0].staticSpanMs)
    }

    @Test
    fun actionValleySplittingWasteFilteringDedupAndLosslessNamingWork() {
        val baseSig = FloatArray(16) { 0.4f }
        // Single continuous take (no hard cut) with 2 hand-velocity peaks separated by a pause valley at 2500ms
        val handSamples = listOf(
            VideoShotIndexer.FrameSampleMetrics(0L, baseSig, 0.75f, dHash64 = 0x1010101010101010L, handVelocity = 0.05f),
            VideoShotIndexer.FrameSampleMetrics(500L, baseSig, 0.80f, dHash64 = 0x1010101010101011L, handVelocity = 0.45f),
            VideoShotIndexer.FrameSampleMetrics(1_000L, baseSig, 0.85f, dHash64 = 0x1010101010101012L, handVelocity = 0.85f),
            VideoShotIndexer.FrameSampleMetrics(1_500L, baseSig, 0.82f, dHash64 = 0x1010101010101013L, handVelocity = 0.50f),
            VideoShotIndexer.FrameSampleMetrics(2_000L, baseSig, 0.78f, dHash64 = 0x1010101010101014L, handVelocity = 0.12f),
            VideoShotIndexer.FrameSampleMetrics(2_500L, baseSig, 0.76f, dHash64 = 0x1010101010101015L, handVelocity = 0.04f),
            VideoShotIndexer.FrameSampleMetrics(3_000L, baseSig, 0.80f, dHash64 = 0x1010101010101016L, handVelocity = 0.55f),
            VideoShotIndexer.FrameSampleMetrics(3_500L, baseSig, 0.90f, dHash64 = 0x1010101010101017L, handVelocity = 0.90f),
            VideoShotIndexer.FrameSampleMetrics(4_000L, baseSig, 0.84f, dHash64 = 0x1010101010101018L, handVelocity = 0.40f),
            VideoShotIndexer.FrameSampleMetrics(4_500L, baseSig, 0.79f, dHash64 = 0x1010101010101019L, handVelocity = 0.06f),
        )
        val actions = VideoShotIndexer.segmentShotsFromSamples(handSamples, durationMs = 5_000L, mode = ShotSamplingMode.FINE)
        assertEquals(2, actions.size)
        assertEquals(ShotKind.ACTION, actions[0].shotKind)
        assertEquals(ShotKind.ACTION, actions[1].shotKind)
        assertNotNull(actions[0].peakMs)
        assertNotNull(actions[1].peakMs)
        assertTrue(actions[0].peakMs!! < 2_500L)
        assertTrue(actions[1].peakMs!! >= 2_500L)

        // Waste classification + LosslessClipSlicer filtering & clean filename
        assertEquals("black_frame", VideoShotIndexer.classifyWasteFrame(0.02f, 0.01f, 0.5f))
        assertEquals("blurry", VideoShotIndexer.classifyWasteFrame(0.5f, 0.2f, 0.08f))
        val keepCard = ShotCard(
            shotId = "a01",
            startMs = 1_000L,
            endMs = 3_400L,
            shotKind = ShotKind.ACTION,
            keepForExport = true,
            clipName = "咖啡/倒液 特写",
        )
        val wasteCard = ShotCard(
            shotId = "d01",
            startMs = 0L,
            endMs = 900L,
            shotKind = ShotKind.DISCARD,
            keepForExport = false,
        )
        val selected = LosslessClipSlicer.selectExportableSlices(listOf(wasteCard, keepCard))
        assertEquals(1, selected.size)
        assertEquals("01_咖啡_倒液_特写_2.4s.mp4", LosslessClipSlicer.buildSliceFileName(1, keepCard))
    }

    @Test
    fun audioBeatAnalyzer_detectsPeriodic120BpmPulsesWithoutSpeechSpans() {
        val sampleRate = 16_000
        val totalSamples = sampleRate * 4 // 4 seconds
        val samples = ShortArray(totalSamples)
        // Inject 8 crisp 120 BPM drum bursts (every 500ms, 80ms burst duration)
        for (beat in 0 until 8) {
            val start = beat * (sampleRate / 2) + 800
            val len = (sampleRate * 0.08).toInt()
            for (i in 0 until len) {
                if (start + i < totalSamples) {
                    val env = 1.0 - (i.toDouble() / len)
                    samples[start + i] = (kotlin.math.sin(2.0 * Math.PI * 440.0 * i / sampleRate) * 24_000 * env).toInt().toShort()
                }
            }
        }
        val profile = AudioBeatAnalyzer.analyzeSamples(samples, sampleRate)
        assertTrue("Expected >= 4 beats, got ${profile.beatTimesMs}", profile.beatTimesMs.size >= 4)
        assertNotNull("Expected BPM estimate", profile.bpm)
        assertTrue("Expected BPM near 120, got ${profile.bpm}", profile.bpm!! in 110f..130f)
        assertTrue("Expected non-empty peakTimesMs", profile.peakTimesMs.isNotEmpty())
        assertTrue("Isolated 80ms pulses are shorter than active-span minimum", profile.speechSegments.isEmpty())
        assertTrue("Expected peakDbfs > -10dB, got ${profile.peakDbfs}", (profile.peakDbfs ?: -96f) > -10f)
    }

    @Test
    fun audioBeatAnalyzer_mergesShortPausesAndDropsIsolatedBlips() {
        val sampleRate = 16_000
        val samples = ShortArray(sampleRate * 3)
        fun activeAudio(startMs: Int, endMs: Int) {
            val start = startMs * sampleRate / 1000
            val end = endMs * sampleRate / 1000
            for (i in start until end) {
                samples[i] = (kotlin.math.sin(2.0 * Math.PI * 220.0 * (i - start) / sampleRate) * 12_000).toInt().toShort()
            }
        }

        // A 150ms pause merges; the next 350ms pause splits.
        activeAudio(200, 600)
        activeAudio(750, 1_150)
        activeAudio(1_500, 1_800)
        // An isolated 80ms pulse must not become a speech span.
        activeAudio(2_300, 2_380)

        val profile = AudioBeatAnalyzer.analyzeSamples(samples, sampleRate)
        assertEquals(listOf(listOf(200L, 1_150L), listOf(1_500L, 1_800L)), profile.speechSegments)
    }
}
