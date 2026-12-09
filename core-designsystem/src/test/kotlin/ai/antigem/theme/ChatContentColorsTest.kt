package ai.antigem.theme

import androidx.compose.ui.graphics.Color
import org.junit.Assert.*
import org.junit.Test

class ChatContentColorsTest {
    @Test
    fun presetsPreserveRolesAndMeetContrast() {
        for (preset in ChatPalettePreset.entries) for (dark in listOf(false, true)) {
            val p = ChatContentColors.forTheme(dark, preset)
            val bg = if (dark) Color(0xFF282828) else Color(0xFFF5F5F5)
            for (role in ChatColorRole.entries) {
                assertTrue("$preset dark=$dark role=$role", ChatContentColors.contrast(p[role], bg) >= 4.5f)
            }
            assertEquals(p.link, p.reference(false))
            assertEquals(p.reading, p.reference(true))
            assertEquals(p.editing, p.technical(false))
            assertEquals(p.execution, p.technical(true))
        }
        val focused = ChatContentColors.forTheme(true, ChatPalettePreset.FOCUSED)
        assertEquals(focused.reading, focused.searching)
        assertEquals(focused.execution, focused.editing)
        assertNotEquals(focused.reading, focused.editing)
        val classic = ChatContentColors.forTheme(false, ChatPalettePreset.CLASSIC)
        val spectrum = ChatContentColors.forTheme(false, ChatPalettePreset.SPECTRUM)
        assertEquals(classic.reading, classic.searching)
        assertNotEquals(spectrum.reading, spectrum.searching)
        assertNotEquals(spectrum.collaboration, spectrum.interaction)
    }

    @Test
    fun customOverridesAreRoleSpecificAndOpaqueHexIsValidated() {
        val base = ChatContentColors.forTheme(false)
        val color = ChatContentColors.parseHex("#123ABC")!!
        val custom = base.withOverrides(mapOf(ChatColorRole.EXECUTION to color))
        assertEquals("#123ABC", ChatContentColors.hex(custom.execution))
        assertEquals(base.editing, custom.editing)
        assertEquals(base.link, custom.link)
        assertNull(ChatContentColors.parseHex("#1234"))
        assertNull(ChatContentColors.parseHex("#GGGGGG"))
        assertNull(ChatContentColors.parseHex("#00123456"))
    }
}
