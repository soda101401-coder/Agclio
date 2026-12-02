package ai.antigem.theme

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemeModuleTest {
    @Test
    fun builtInThemes_provideLightAndDarkDefaults() {
        assertTrue(BuiltInThemes.all.isNotEmpty())
        val light = BuiltInThemes.default(dark = false)
        val dark = BuiltInThemes.default(dark = true)
        assertFalse(light.dark)
        assertTrue(dark.dark)
        assertEquals(light.id, ThemeManager.themeFor(dark = false).id)
        assertEquals(dark.id, ThemeManager.themeFor(dark = true).id)
        assertNotNull(ThemeManager.find(light.id))
        assertNotNull(ThemeManager.find(dark.name))
    }

    @Test
    fun designTokens_maintainMonotonicScale() {
        val sp = AppSpacing()
        assertTrue(sp.xxs < sp.xs && sp.xs < sp.sm && sp.sm < sp.md && sp.md < sp.lg && sp.lg < sp.xl && sp.xl < sp.xxl)
        val radii = AppRadii()
        assertTrue(radii.xs < radii.sm && radii.sm < radii.md && radii.md < radii.lg && radii.lg < radii.xl && radii.xl < radii.pill)
        val borders = AppBorders()
        assertTrue(borders.hairline < borders.thin && borders.thin < borders.focus && borders.focus < borders.strong)
        val icons = AppIconSizes()
        assertTrue(icons.xs < icons.sm && icons.sm < icons.md && icons.md < icons.lg && icons.lg < icons.xl)
    }

    @Test
    fun predictiveBackFadeThrough_preservesEarlyPreviewAndIsReversible() {
        val exit = AppMotion.Easings.PredictiveBackExitFade
        val enter = AppMotion.Easings.PredictiveBackEnterFade
        val threshold = AppMotion.PredictiveBackFadeThreshold
        assertEquals(0f, exit.transform(0.12f), 0.0001f)
        assertTrue(exit.transform(0.35f) < 0.6f)
        assertEquals(1f, exit.transform(threshold), 0.0001f)
        assertEquals(0f, enter.transform(threshold), 0.0001f)
        assertEquals(1f, enter.transform(1f), 0.0001f)
        for (easing in listOf(exit, enter, AppMotion.Easings.PredictiveBackScale, AppMotion.Easings.PredictiveBackOverlayFade)) {
            var previous = 0f
            for (sample in 0..100) {
                val current = easing.transform(sample / 100f)
                assertTrue(current + 0.0001f >= previous && current in 0f..1f)
                previous = current
            }
        }
    }

    @Test
    fun motionTokens_respectReducedMotionFallback() {
        assertEquals(AppMotion.Durations.NORMAL, AppMotion.Durations.resolve(AppMotion.Durations.NORMAL, reducedMotion = false))
        assertEquals(AppMotion.Durations.INSTANT, AppMotion.Durations.resolve(AppMotion.Durations.NORMAL, reducedMotion = true))
    }
}
