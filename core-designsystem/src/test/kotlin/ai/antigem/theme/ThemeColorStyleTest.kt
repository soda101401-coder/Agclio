package ai.antigem.theme

import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class ThemeColorStyleTest {

    @Test
    fun defaultVividWithoutSeedOrPureBlack_returnsBaseSchemeUnchanged() {
        val lightBase = lightColorScheme()
        val darkBase = darkColorScheme()

        val lightDerived = derivePrismColorScheme(
            baseScheme = lightBase,
            seedArgb = null,
            isDark = false,
            style = ThemeColorStyle.VIVID,
            pureBlack = false
        )
        val darkDerived = derivePrismColorScheme(
            baseScheme = darkBase,
            seedArgb = null,
            isDark = true,
            style = ThemeColorStyle.VIVID,
            pureBlack = false
        )

        val lightPureBlackIgnored = derivePrismColorScheme(
            baseScheme = lightBase,
            seedArgb = null,
            isDark = false,
            style = ThemeColorStyle.VIVID,
            pureBlack = true
        )

        assertSame(lightBase, lightDerived)
        assertSame(darkBase, darkDerived)
        assertSame(lightBase, lightPureBlackIgnored)
    }

    @Test
    fun pureBlackDark_setsPureBlackBackgroundSurfaceAndSteppedContainers() {
        val darkBase = darkColorScheme()
        val pureDark = derivePrismColorScheme(
            baseScheme = darkBase,
            seedArgb = null,
            isDark = true,
            style = ThemeColorStyle.VIVID,
            pureBlack = true
        )

        assertEquals(Color.Black, pureDark.background)
        assertEquals(Color.Black, pureDark.surface)
        assertEquals(Color(0xFF000000), pureDark.surfaceContainerLowest)
        assertEquals(Color(0xFF0B0B0F), pureDark.surfaceContainerLow)
        assertEquals(Color(0xFF131318), pureDark.surfaceContainer)
        assertEquals(Color(0xFF1B1B22), pureDark.surfaceContainerHigh)
        assertEquals(Color(0xFF24242D), pureDark.surfaceContainerHighest)

        // Tinted + pureBlack keeps background/surface pure black while subtly tinting elevated containers.
        val tintedPureDark = derivePrismColorScheme(
            baseScheme = darkBase,
            seedArgb = 0xFF4F7CFFL,
            isDark = true,
            style = ThemeColorStyle.TINTED,
            pureBlack = true
        )
        assertEquals(Color.Black, tintedPureDark.background)
        assertEquals(Color.Black, tintedPureDark.surface)
        assertEquals(Color(0xFF000000), tintedPureDark.surfaceContainerLowest)
        assertNotEquals(Color(0xFF131318), tintedPureDark.surfaceContainer)
    }

    @Test
    fun allFourStyles_behaveDistinctlyAcrossLightAndDark() {
        val seed = 0xFF4F7CFFL // Cobalt Blue
        for (isDark in listOf(false, true)) {
            val base = if (isDark) darkColorScheme() else lightColorScheme()
            val vivid = derivePrismColorScheme(base, seed, isDark, ThemeColorStyle.VIVID, pureBlack = false)
            val tinted = derivePrismColorScheme(base, seed, isDark, ThemeColorStyle.TINTED, pureBlack = false)
            val soft = derivePrismColorScheme(base, seed, isDark, ThemeColorStyle.SOFT, pureBlack = false)
            val mono = derivePrismColorScheme(base, seed, isDark, ThemeColorStyle.MONOCHROME, pureBlack = false)

            // Monochrome primary and background are strictly achromatic (R == G == B).
            assertTrue("MONOCHROME primary should be achromatic", isAchromatic(mono.primary))
            assertTrue("MONOCHROME surface should be achromatic", isAchromatic(mono.surface))

            // Soft primary is less saturated than Vivid primary.
            assertTrue(
                "SOFT primary saturation (${chroma(soft.primary)}) should be lower than VIVID (${chroma(vivid.primary)})",
                chroma(soft.primary) < chroma(vivid.primary)
            )

            // Tinted surface carries more chroma than Vivid surface.
            assertTrue(
                "TINTED surface chroma (${chroma(tinted.surfaceContainer)}) should exceed VIVID (${chroma(vivid.surfaceContainer)})",
                chroma(tinted.surfaceContainer) > chroma(vivid.surfaceContainer)
            )
        }
    }

    @Test
    fun allPresetsAndStyles_passWcagContrastChecks() {
        assertEquals(8, DefaultAccentSeedPresets.size)
        assertEquals(DefaultAccentSeedPresets.size, DefaultAccentSeedPresets.distinct().size)

        val modes = listOf(
            Pair(false, false),
            Pair(true, false),
            Pair(true, true)
        )
        for ((isDark, pureBlack) in modes) {
            val base = if (isDark) darkColorScheme() else lightColorScheme()
            for (style in ThemeColorStyle.entries) {
                for (seed in DefaultAccentSeedPresets) {
                    val scheme = derivePrismColorScheme(base, seed, isDark, style, pureBlack)
                    val label = "dark=$isDark pureBlack=$pureBlack style=$style seed=0x${seed.toString(16)}"

                    val primaryRatio = ThemeTokens.contrast(scheme.onPrimary, scheme.primary)
                    assertTrue("onPrimary contrast $primaryRatio < 4.5 ($label)", primaryRatio >= 4.5f)

                    val containerRatio = ThemeTokens.contrast(scheme.onPrimaryContainer, scheme.primaryContainer)
                    assertTrue("onPrimaryContainer contrast $containerRatio < 4.5 ($label)", containerRatio >= 4.5f)

                    val surfaceRatio = ThemeTokens.contrast(scheme.onSurface, scheme.surface)
                    assertTrue("onSurface contrast $surfaceRatio < 4.5 ($label)", surfaceRatio >= 4.5f)

                    val bgRatio = ThemeTokens.contrast(scheme.onBackground, scheme.background)
                    assertTrue("onBackground contrast $bgRatio < 4.5 ($label)", bgRatio >= 4.5f)
                }
            }
        }
    }

    @Test
    fun deriveSettingsGlyphPalette_mapsAllTonesAndMaintainsContrast() {
        for (isDark in listOf(false, true)) {
            val base = if (isDark) darkColorScheme() else lightColorScheme()
            for (style in ThemeColorStyle.entries) {
                val scheme = derivePrismColorScheme(base, 0xFF4F7CFFL, isDark, style, pureBlack = false)
                val palette = deriveSettingsGlyphPalette(scheme, isDark, style)

                assertEquals(palette.connection, palette.of(SettingsGlyphTone.CONNECTION))
                assertEquals(palette.data, palette.of(SettingsGlyphTone.DATA))
                assertEquals(palette.settings, palette.of(SettingsGlyphTone.SETTINGS))
                assertEquals(palette.system, palette.of(SettingsGlyphTone.SYSTEM))
                assertEquals(palette.neutral, palette.of(SettingsGlyphTone.NEUTRAL))

                for (tone in SettingsGlyphTone.entries) {
                    val fill = palette.of(tone)
                    val ratio = ThemeTokens.contrast(fill.content, fill.container)
                    assertTrue(
                        "Glyph contrast $ratio < 4.5 for dark=$isDark style=$style tone=$tone",
                        ratio >= 4.5f
                    )
                    if (style == ThemeColorStyle.MONOCHROME) {
                        assertTrue(
                            "MONOCHROME glyph should be achromatic for tone=$tone",
                            isAchromatic(fill.container) && isAchromatic(fill.content)
                        )
                    }
                }
            }
        }
    }

    @Test
    fun deepSaturatedAccents_lockPureWhiteForegroundAcrossLightAndDark() {
        val whiteTextSeeds = listOf(0xFFF44847L, META_BLUE_ACCENT_SEED, 0xFFCB30E0L, 0xFFFF2D55L)
        for (isDark in listOf(false, true)) {
            val base = if (isDark) darkColorScheme() else lightColorScheme()
            for (style in listOf(ThemeColorStyle.VIVID, ThemeColorStyle.TINTED, ThemeColorStyle.SOFT)) {
                for (seed in whiteTextSeeds) {
                    val scheme = derivePrismColorScheme(base, seed, isDark, style, pureBlack = false)
                    assertEquals(
                        "Expected PureWhite onPrimary for seed=0x${seed.toString(16)} dark=$isDark style=$style",
                        Color.White,
                        scheme.onPrimary
                    )
                    assertTrue(ThemeTokens.contrast(scheme.primary, scheme.onPrimary) >= 4.5f)
                }
            }
        }
    }

    @Test
    fun surfaceLevels_remainDistinctAcrossAllFourTiers() {
        for (isDark in listOf(false, true)) {
            val base = if (isDark) darkColorScheme() else lightColorScheme()
            val scheme = derivePrismColorScheme(base, META_BLUE_ACCENT_SEED, isDark, ThemeColorStyle.VIVID, pureBlack = false)
            val colors = DsSurfaceLevel.entries.map { it.colorOf(scheme, isDark) }
            assertEquals("Expected 4 distinct surface tiers for isDark=$isDark", 4, colors.distinct().size)
        }
    }

    private fun chroma(c: Color): Float = max(c.red, max(c.green, c.blue)) - min(c.red, min(c.green, c.blue))

    private fun isAchromatic(c: Color): Boolean =
        abs(c.red - c.green) < 0.01f && abs(c.green - c.blue) < 0.01f
}
