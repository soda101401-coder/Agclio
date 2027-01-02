package com.agclio.core.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoPreviewTopologyTest {

    private fun baseSafeZone(): SafeZone = SafeZone(
        top = 0.10f,
        bottom = 0.16f,
        left = 0.08f,
        right = 0.08f,
    )

    private fun basePlan(): EditPlan = EditPlan(
        planId = "plan_1",
        version = 1,
        style = EditStyle.NATURAL,
        aspectRatio = AspectRatio.PORTRAIT_9X16,
        captionPreset = CaptionPreset.CLEAN,
        safeZone = baseSafeZone(),
        probe = MediaProbe(
            durationMs = 10_000L,
            width = 1080,
            height = 1920,
            fps = 30f,
            hasAudio = true,
        ),
        keptSegments = listOf(
            KeptSegment(
                index = 0,
                srcStartMs = 0L,
                srcEndMs = 5_000L,
                outStartMs = 0L,
                outEndMs = 5_000L,
            ),
        ),
        captions = listOf(
            CaptionEvent(index = 0, outStartMs = 0L, outEndMs = 2_000L, text = "Hello"),
        ),
        stats = PlanStats(sourceDurationMs = 10_000L, outputDurationMs = 5_000L),
    )

    @Test
    fun nonRenderMetadataEditsKeepTopologyAndLiveKeysStable() {
        val base = basePlan()
        val mutated = base.copy(
            version = 42,
            style = EditStyle.TIGHT,
            stats = base.stats.copy(fillerCuts = 7, warnings = listOf("minor")),
            shortFormPreset = ShortFormPreset.TALKING_HEAD,
            showBilingualCaptions = false,
            referenceAudio = true,
        )

        assertEquals(base.previewTopologyKey(), mutated.previewTopologyKey())
        assertEquals(base.previewLiveUpdateKey(), mutated.previewLiveUpdateKey())
    }

    @Test
    fun proColorAndBeautyEditsSkipTopologyRebuildAndTriggerLiveUpdate() {
        val base = basePlan()
        val beautified = base.copy(
            version = 2,
            keptSegments = listOf(
                base.keptSegments.first().copy(
                    colorGrade = ColorGrade(
                        temperature = 0.25f,
                        highlights = -0.1f,
                        shadows = 0.15f,
                        sharpen = 0.3f,
                        skinSmooth = 0.5f,
                        skinWhiten = 0.2f,
                        skinRosy = 0.1f,
                    ),
                ),
            ),
        )

        assertEquals(base.previewTopologyKey(), beautified.previewTopologyKey())
        assertNotEquals(base.previewLiveUpdateKey(), beautified.previewLiveUpdateKey())
    }

    @Test
    fun brightnessContrastSaturationPresetAndLutInvalidateTopologyKey() {
        val base = basePlan()
        val withBrightness = base.copy(
            keptSegments = listOf(base.keptSegments.first().copy(colorGrade = ColorGrade(brightness = 0.2f))),
        )
        val withPreset = base.copy(
            keptSegments = listOf(base.keptSegments.first().copy(colorGrade = ColorGrade(preset = "cinematic"))),
        )
        val withLut = base.copy(
            keptSegments = listOf(
                base.keptSegments.first().copy(colorGrade = ColorGrade(lutPath = "/tmp/film.cube", lutIntensity = 0.8f)),
            ),
        )

        assertNotEquals(base.previewTopologyKey(), withBrightness.previewTopologyKey())
        assertNotEquals(base.previewTopologyKey(), withPreset.previewTopologyKey())
        assertNotEquals(base.previewTopologyKey(), withLut.previewTopologyKey())
    }

    @Test
    fun captionEditsSkipTopologyRebuildWhenNoTextOverlaysExist() {
        val base = basePlan()
        val updatedCaptions = base.copy(
            version = 3,
            captionPreset = CaptionPreset.BOLD_CARD,
            safeZone = baseSafeZone().copy(bottom = 0.25f),
            captionFontId = "font_abc",
            captionStyle = CaptionStyleConfig(textColor = "#FFD166", outline = false),
            captions = listOf(
                CaptionEvent(index = 0, outStartMs = 0L, outEndMs = 2_000L, text = "Updated subtitle"),
            ),
        )

        assertEquals(base.previewTopologyKey(), updatedCaptions.previewTopologyKey())
        assertNotEquals(base.previewLiveUpdateKey(), updatedCaptions.previewLiveUpdateKey())
    }

    @Test
    fun titleAffectingFieldsInvalidateTopologyWhenTextOverlayExists() {
        val withTitle = basePlan().copy(
            overlays = listOf(
                OverlayItem(
                    overlayId = "title_1",
                    kind = OverlayKind.TITLE,
                    text = "Episode 1",
                    outStartMs = 0L,
                    outEndMs = 2_000L,
                ),
            ),
        )

        val changedSafeZone = withTitle.copy(safeZone = baseSafeZone().copy(bottom = 0.30f))
        val changedTitleFont = withTitle.copy(captionFontId = "font_xyz", applyFontToTitles = true)
        val changedCaptionOnlyText = withTitle.copy(
            captions = listOf(CaptionEvent(index = 0, outStartMs = 0L, outEndMs = 2_000L, text = "New spoken line")),
        )

        assertNotEquals(withTitle.previewTopologyKey(), changedSafeZone.previewTopologyKey())
        assertNotEquals(withTitle.previewTopologyKey(), changedTitleFont.previewTopologyKey())
        assertEquals(withTitle.previewTopologyKey(), changedCaptionOnlyText.previewTopologyKey())
    }

    @Test
    fun structuralTimelineEditsInvalidateTopologyKey() {
        val base = basePlan()
        val trimmed = base.copy(
            keptSegments = listOf(base.keptSegments.first().copy(srcEndMs = 4_000L, outEndMs = 4_000L)),
            stats = base.stats.copy(outputDurationMs = 4_000L),
        )
        val spedUp = base.copy(
            keptSegments = listOf(base.keptSegments.first().copy(speed = 1.5f)),
        )
        val aspectChanged = base.copy(aspectRatio = AspectRatio.LANDSCAPE_16X9)
        val lufsChanged = base.copy(targetLufs = -16f)

        assertNotEquals(base.previewTopologyKey(), trimmed.previewTopologyKey())
        assertNotEquals(base.previewTopologyKey(), spedUp.previewTopologyKey())
        assertNotEquals(base.previewTopologyKey(), aspectChanged.previewTopologyKey())
        assertNotEquals(base.previewTopologyKey(), lufsChanged.previewTopologyKey())
    }

    @Test
    fun assetSourceKeyCachesAcrossNonAssetEditsAndInvalidatesOnAssetChange() {
        val base = basePlan().copy(
            assets = listOf(
                MediaAsset(
                    assetId = "bgm_1",
                    kind = AssetKind.AUDIO,
                    probe = MediaProbe(
                        durationMs = 30_000L,
                        width = 0,
                        height = 0,
                        hasAudio = true,
                        contentUri = "content://bgm/1",
                    ),
                    label = "BGM",
                ),
            ),
            audioTracks = listOf(
                AudioTrackClip(
                    clipId = "a1",
                    assetId = "bgm_1",
                    outStartMs = 0L,
                    outEndMs = 5_000L,
                ),
            ),
        )

        val trimmedSameAssets = base.copy(
            keptSegments = listOf(base.keptSegments.first().copy(srcEndMs = 3_000L, outEndMs = 3_000L)),
            captions = emptyList(),
        )
        val changedSource = base.previewAssetSourceKey("content://video/other")
        val changedBgmUri = base.copy(
            assets = listOf(
                base.assets.first().copy(
                    probe = base.assets.first().probe.copy(contentUri = "content://bgm/2"),
                ),
            ),
        )

        assertEquals(
            base.previewAssetSourceKey("content://video/main"),
            trimmedSameAssets.previewAssetSourceKey("content://video/main"),
        )
        assertNotEquals(base.previewAssetSourceKey("content://video/main"), changedSource)
        assertNotEquals(
            base.previewAssetSourceKey("content://video/main"),
            changedBgmUri.previewAssetSourceKey("content://video/main"),
        )
    }

    @Test
    fun beautyEffectUpdateParamsClampsAndDetectsChanges() {
        val effect = BeautyAndColorGlEffect(BeautyAndColorGlEffect.Params.IDENTITY)
        assertFalse(effect.updateParams(BeautyAndColorGlEffect.Params.IDENTITY))
        assertTrue(effect.updateParams(BeautyAndColorGlEffect.Params(temperature = 2.5f, skinSmooth = 1.4f)))
        assertEquals(1f, effect.currentParams().temperature, 1e-5f)
        assertEquals(1f, effect.currentParams().skinSmooth, 1e-5f)
        assertFalse(effect.updateParams(BeautyAndColorGlEffect.Params(temperature = 1f, skinSmooth = 1f)))
    }
}
