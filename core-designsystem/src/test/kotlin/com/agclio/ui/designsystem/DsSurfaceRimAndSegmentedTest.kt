package com.agclio.ui.designsystem

import com.agclio.theme.DefaultAccentSeedPresets
import com.agclio.theme.SlidingSelectorColorStyle
import com.agclio.theme.ThemeTokens
import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DsSurfaceRimAndSegmentedTest {
    @Test
    fun segmentedIndicatorsMatchColorStylesAndRemainOpaque() {
        val sampleAccent = Color(0xFF0064D4)
        for (style in DsSlidingSelectorStyle.entries) {
            for (dark in listOf(false, true)) {
                val neutralFill = dsSegmentIndicatorColor(
                    style = style,
                    dark = dark,
                    colorStyle = SlidingSelectorColorStyle.NEUTRAL,
                    primary = sampleAccent,
                )
                assertEquals(1f, neutralFill.alpha, 0f)
                assertEquals(dark, neutralFill.red < 0.5f)

                val tintFill = dsSegmentIndicatorColor(
                    style = style,
                    dark = dark,
                    colorStyle = SlidingSelectorColorStyle.ACCENT_TINT,
                    primary = sampleAccent,
                )
                assertEquals(neutralFill, tintFill)

                val accentFill = dsSegmentIndicatorColor(
                    style = style,
                    dark = dark,
                    colorStyle = SlidingSelectorColorStyle.ACCENT_FILL,
                    primary = sampleAccent,
                )
                assertEquals(sampleAccent, accentFill)
            }
        }
    }

    @Test
    fun accentTintSelectorTextAlwaysMeetsReadableContrast() {
        for (dark in listOf(false, true)) {
            val pillFill = dsSegmentIndicatorColor(
                style = DsSlidingSelectorStyle.HighContrast,
                dark = dark,
                colorStyle = SlidingSelectorColorStyle.ACCENT_TINT,
            )
            for (seed in DefaultAccentSeedPresets) {
                val resolved = dsSegmentAccentTextColor(
                    accent = Color(seed),
                    pillFill = pillFill,
                    dark = dark,
                )
                assertTrue(
                    "Accent tint text for ${seed.toString(16)} dark=$dark should reach 4.5:1 contrast",
                    ThemeTokens.contrast(pillFill, resolved) >= 4.5f,
                )
            }
        }
    }

    @Test
    fun surfaceRimTiersKeepFloatingFullAndTactileCrisp() {
        val floating = dsSurfaceRimAlphaScale(DsSurfaceRimTier.FLOATING)
        val tactile = dsSurfaceRimAlphaScale(DsSurfaceRimTier.TACTILE)

        assertEquals(1f, floating, 0.0001f)
        assertTrue("TACTILE tier should be strictly lighter than FLOATING", tactile < floating)
        assertTrue("TACTILE tier should stay in a crisp 0.65..0.80 range (got $tactile)", tactile in 0.65f..0.80f)
    }

    @Test
    fun prismHairlineAlphasAreUnifiedAcrossMaterialModes() {
        val lightFloating = dsPrismHairlineAlphas(isDark = false, tier = DsSurfaceRimTier.FLOATING)
        assertEquals(0.07f, lightFloating.side, 0.0001f)
        assertEquals(0.065f, lightFloating.corner, 0.0001f)
        assertEquals(0.06f, lightFloating.flat, 0.0001f)

        val lightTactile = dsPrismHairlineAlphas(isDark = false, tier = DsSurfaceRimTier.TACTILE)
        assertTrue("Light tactile flat hairline should remain crisp on white (> 0.07)", lightTactile.flat > 0.07f)
        assertTrue("Light floating hairline should stay whisper-light without dark side rims", lightFloating.side <= 0.08f)

        val darkFloating = dsPrismHairlineAlphas(isDark = true, tier = DsSurfaceRimTier.FLOATING)
        assertTrue("Dark floating corners should catch specular light", darkFloating.corner > darkFloating.side)
        assertTrue("Dark floating flat edge should remain visible", darkFloating.flat >= 0.09f)
    }

    @Test
    fun grabOffsetOnlyAppliesWhenPressingSelectedIndicator() {
        val offCenterGrab = dsSegmentedGrabOffsetX(
            downX = 132f,
            pillCenterX = 100f,
            pressedIndicator = true,
        )
        assertEquals(32f, offCenterGrab, 0.0001f)

        val unselectedPress = dsSegmentedGrabOffsetX(
            downX = 240f,
            pillCenterX = 100f,
            pressedIndicator = false,
        )
        assertEquals(0f, unselectedPress, 0.0001f)
    }

    @Test
    fun grabDragPreservesFingerOffsetWithoutSnappingToFingerCenter() {
        val startInsetPx = 12f
        val pillCenterX = 100f
        val downPointerX = startInsetPx + 130f // pressed 30px to the right of pill center
        val grabOffsetX = dsSegmentedGrabOffsetX(
            downX = downPointerX - startInsetPx,
            pillCenterX = pillCenterX,
            pressedIndicator = true,
        )

        // At touch-down, pill center remains at 100f (no jump)
        assertEquals(
            100f,
            dsSegmentedGrabDragX(downPointerX, startInsetPx, grabOffsetX),
            0.0001f,
        )
        // Moving pointer +15px moves pill center by exactly +15px to 115f
        assertEquals(
            115f,
            dsSegmentedGrabDragX(downPointerX + 15f, startInsetPx, grabOffsetX),
            0.0001f,
        )
    }

    @Test
    fun flingProjectionProjectsAndClampsVelocity() {
        assertEquals(100f, dsSegmentedFlingProjectedX(100f, 0f), 0.0001f)
        assertEquals(185f, dsSegmentedFlingProjectedX(100f, 1000f), 0.0001f)
        assertEquals(100f + 2400f * 0.085f, dsSegmentedFlingProjectedX(100f, 9999f), 0.0001f)
        assertEquals(100f - 2400f * 0.085f, dsSegmentedFlingProjectedX(100f, -9999f), 0.0001f)
    }
}
