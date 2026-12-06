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
        val width = 360f
        val margin = 8f
        val maxPreview = AppMotion.predictiveBackPreviewOffset(width, margin)
        assertEquals(10f, maxPreview, 0.0001f)
        assertEquals(0f, AppMotion.predictiveBackPreviewOffset(100f, margin), 0.0001f)
        assertEquals(0f, AppMotion.predictiveBackTranslationX(width, margin, 0f, 0f), 0.0001f)
        assertEquals(maxPreview, AppMotion.predictiveBackTranslationX(width, margin, 1f, 0f), 0.0001f)
        assertEquals(width * 1.12f, AppMotion.predictiveBackTranslationX(width, margin, 0.6f, 1f), 0.0001f)

        // The entire seek range (including 85–100%) stays inside the preview margin.
        var previous = 0f
        for (sample in 0..100) {
            val current = AppMotion.predictiveBackTranslationX(width, margin, sample / 100f, 0f)
            assertTrue(current + 0.0001f >= previous && current in 0f..maxPreview)
            previous = current
        }
        // Reversing an uncommitted gesture restores the same geometric state.
        for (sample in 100 downTo 0) {
            val current = AppMotion.predictiveBackTranslationX(width, margin, sample / 100f, 0f)
            assertTrue(current <= previous + 0.0001f)
            previous = current
        }
        assertEquals(0f, previous, 0.0001f)
    }

    @Test
    fun motionTokens_respectReducedMotionFallback() {
        assertEquals(AppMotion.Durations.NORMAL, AppMotion.Durations.resolve(AppMotion.Durations.NORMAL, reducedMotion = false))
        assertEquals(AppMotion.Durations.INSTANT, AppMotion.Durations.resolve(AppMotion.Durations.NORMAL, reducedMotion = true))
    }
}
