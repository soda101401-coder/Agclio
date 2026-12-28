package com.agclio.core.video

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoCaptionStyleTest {
    @Test
    fun layoutRoundTripsAndPinsTheEditedVersion() {
        val portrait = CaptionLayout.initial(LayoutPreset.PORTRAIT)
        assertEquals(575f, (portrait.caption.y - 0.5f) * 1920, 0.001f)
        assertEquals(0.5f, CaptionLayout.initial(LayoutPreset.SPLIT).caption.y, 0f)
        val wide = CaptionLayout.initial(LayoutPreset.LANDSCAPE).copy(locked = true)
        assertEquals(0.94f, wide.caption.y, 0f)
        assertEquals(0.7f, wide.caption.widthFraction(true), 0f)
        val template = TypographyTemplate(CaptionStyleConfig(layout = wide), null, true, CaptionPreset.CLEAN)
        assertEquals(template, TypographyTemplate.decode(template.encode()))
        val patch = template.patch(4)
        assertEquals(4, patch.expectedVersion)
        assertEquals(AspectRatio.LANDSCAPE_16X9, patch.aspectRatio)
        assertTrue(patch.clearCaptionFontId)
    }


    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Test
    fun captionStyleAndFontFieldsRoundTripInRustWireFormat() {
        val patch = EditPatch(
            captionFontId = "font_0123456789ab",
            applyFontToTitles = true,
            captionStyle = CaptionStyleConfig(
                textColor = "#FFF8EC",
                outline = true,
                outlineColor = "#2B1E16",
                outlineWidth = 0.4f,
                softFadeMs = 120,
                background = CaptionBackground(
                    style = CaptionBackgroundStyle.GRADIENT_FADE,
                    color = "#000000",
                    alpha = 0.68f,
                    roundRadius = 0.25f,
                    padding = 0.35f,
                ),
            ),
        )
        val encoded = json.encodeToString(patch)
        assertTrue(encoded.contains("\"captionFontId\":\"font_0123456789ab\""))
        assertTrue(encoded.contains("\"gradient_fade\""))
        assertTrue(encoded.contains("\"outlineColor\":\"#2B1E16\""))
        assertTrue(encoded.contains("\"outlineWidth\":0.4"))
        assertTrue(encoded.contains("\"softFadeMs\":120"))

        val decoded = json.decodeFromString<EditPatch>(encoded)
        assertEquals("font_0123456789ab", decoded.captionFontId)
        assertEquals(true, decoded.applyFontToTitles)
        assertNotNull(decoded.captionStyle)
        assertEquals("#2B1E16", decoded.captionStyle?.outlineColor)
        assertEquals(0.4f, decoded.captionStyle?.outlineWidth ?: 0f, 1e-4f)
        assertEquals(CaptionBackgroundStyle.GRADIENT_FADE, decoded.captionStyle?.background?.style)
        assertEquals(120, decoded.captionStyle?.softFadeMs)
    }

    @Test
    fun computeSoftFadeAlphaRampsSmoothlyAtCueEdgesAndClampsShortCues() {
        assertEquals(1f, CaptionBitmapOverlay.computeSoftFadeAlpha(500L, 0L, 1000L, 0), 1e-4f)
        assertEquals(0f, CaptionBitmapOverlay.computeSoftFadeAlpha(1000L, 1000L, 2000L, 120), 1e-4f)
        assertEquals(0.5f, CaptionBitmapOverlay.computeSoftFadeAlpha(1060L, 1000L, 2000L, 120), 1e-3f)
        assertEquals(1f, CaptionBitmapOverlay.computeSoftFadeAlpha(1500L, 1000L, 2000L, 120), 1e-4f)
        assertEquals(0.5f, CaptionBitmapOverlay.computeSoftFadeAlpha(1940L, 1000L, 2000L, 120), 1e-3f)
        assertEquals(0f, CaptionBitmapOverlay.computeSoftFadeAlpha(2000L, 1000L, 2000L, 120), 1e-4f)

        // Short 100ms cue with 120ms fade clamps to half-duration (50ms) so peak reaches 1.0
        assertEquals(1f, CaptionBitmapOverlay.computeSoftFadeAlpha(1050L, 1000L, 1100L, 120), 1e-4f)
    }

    @Test
    fun fontLibraryValidatesMagicBytesAndCleansDisplayNames() {
        assertTrue(VideoFontLibrary.isValidFontMagic(byteArrayOf(0x00, 0x01, 0x00, 0x00), 4))
        assertTrue(VideoFontLibrary.isValidFontMagic("OTTO".toByteArray(Charsets.US_ASCII), 4))
        assertTrue(VideoFontLibrary.isValidFontMagic("true".toByteArray(Charsets.US_ASCII), 4))
        assertTrue(VideoFontLibrary.isValidFontMagic("ttcf".toByteArray(Charsets.US_ASCII), 4))
        assertFalse(VideoFontLibrary.isValidFontMagic("PK\u0003\u0004".toByteArray(Charsets.US_ASCII), 4))
        assertFalse(VideoFontLibrary.isValidFontMagic(byteArrayOf(0x00, 0x01), 2))

        assertEquals("ZCOOL QingKe HuangYou", VideoFontLibrary.cleanDisplayName("ZCOOL_QingKe__HuangYou.ttf"))
        assertEquals("自定义字体", VideoFontLibrary.cleanDisplayName(".otf"))
    }
}
