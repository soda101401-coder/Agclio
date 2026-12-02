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
    fun predictiveBackFade_staysOpaqueUntilFinalSegment() {
        val fade = AppMotion.Easings.PredictiveBackFade
        for (sample in 0..85) {
            assertEquals(0f, fade.transform(sample / 100f), 0.0001f)
        }
        var previous = 0f
        for (sample in 86..100) {
            val current = fade.transform(sample / 100f)
            assertTrue(current >= previous && current <= 1f)
            previous = current
        }
        assertEquals(1f, previous, 0.0001f)
    }

    @Test
    fun motionTokens_respectReducedMotionFallback() {
        assertEquals(AppMotion.Durations.NORMAL, AppMotion.Durations.resolve(AppMotion.Durations.NORMAL, reducedMotion = false))
        assertEquals(AppMotion.Durations.INSTANT, AppMotion.Durations.resolve(AppMotion.Durations.NORMAL, reducedMotion = true))
    }
}
