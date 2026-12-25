package ai.antigem.theme

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemeContrastTest {

    @Test
    fun newDefaultAndNeutralThemes_passAllContrastChecks() {
        val ids = listOf(
            BuiltInThemes.NEUTRAL_LIGHT,
            BuiltInThemes.NEUTRAL_DARK,
            "blue_accent_light",
            "blue_accent_dark"
        )
        for (id in ids) {
            val theme = BuiltInThemes.all.first { it.id == id }
            val issues = ThemeTokens.check(theme.colors)
            assertTrue("Theme $id has contrast issues: $issues", issues.isEmpty())
        }
    }

    @Test
    fun neutralThemes_separateCanvasCardAndInkTiers() {
        val light = BuiltInThemes.default(dark = false).colors
        assertEquals("Light reading canvas is Muse off-white", 0xFFFCFCFCL, light["background"])
        assertNotEquals("Light grouped canvas and card must differ", light["surface_container_low"], light["card"])
        assertNotEquals("Light surface_container_low and high must differ", light["surface_container_low"], light["surface_container_high"])
        assertNotEquals("Light secondary and tertiary ink must differ", light["on_surface_variant"], light["text_tertiary"])

        val dark = BuiltInThemes.default(dark = true).colors
        assertEquals("Dark reading canvas is Muse near-black", 0xFF050505L, dark["background"])
        assertNotEquals("Dark canvas and card must not collapse", dark["background"], dark["card"])
        assertNotEquals("Dark secondary and tertiary ink must differ", dark["on_surface_variant"], dark["text_tertiary"])
    }
}
