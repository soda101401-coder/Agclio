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
    fun predictiveBackCard_preservesSolidPreviewAndSeparatesCompletionTravel() {
        assertEquals(1f, AppMotion.predictiveBackScale(0f), 0.0001f)
        assertEquals(0.90f, AppMotion.predictiveBackScale(1f), 0.0001f)
        // Decelerated progress should already pass the linear midpoint (0.95f) at 0.5 gesture progress.
        assertTrue(AppMotion.predictiveBackScale(0.5f) < 0.95f)
        assertEquals(0f, AppMotion.predictiveBackTravel(0f), 0.0001f)
        assertEquals(0.05f, AppMotion.predictiveBackTravel(1f), 0.0001f)
        assertEquals(1.12f, AppMotion.predictiveBackTravel(0.6f, 1f), 0.0001f)
        val travel = AppMotion.Easings.PredictiveBackNavTravel
        assertEquals(0f, travel.transform(0f), 0.0001f)
        assertEquals(1f, travel.transform(1f), 0.0001f)
        var previous = 0f
        for (sample in 0..100) {
            val current = travel.transform(sample / 100f)
            assertTrue(current + 0.0001f >= previous && current in 0f..1f)
            previous = current
        }
    }

    @Test
    fun motionTokens_respectReducedMotionFallback() {
        assertEquals(AppMotion.Durations.NORMAL, AppMotion.Durations.resolve(AppMotion.Durations.NORMAL, reducedMotion = false))
        assertEquals(AppMotion.Durations.INSTANT, AppMotion.Durations.resolve(AppMotion.Durations.NORMAL, reducedMotion = true))
    }
}
