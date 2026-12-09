package ai.antigem.theme

import androidx.compose.ui.graphics.Color
import ai.antigem.core.resources.AppleChatPalette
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
        val apple = ChatContentColors.forTheme(false, ChatPalettePreset.SPECTRUM)
        assertEquals(classic.reading, classic.searching)
        assertNotEquals(apple.reading, apple.searching)
        assertNotEquals(apple.collaboration, apple.interaction)
    }

    @Test
    fun appleReplacesSpectrumSlotAndSharesNativeSemanticColors() {
        assertEquals(4, ChatPalettePreset.entries.size)
        assertEquals(ChatPalettePreset.SPECTRUM.name, AppleChatPalette.STORED_PRESET)
        for (dark in listOf(false, true)) {
            val native = AppleChatPalette.colors(dark)
            val chat = ChatContentColors.forTheme(dark, ChatPalettePreset.SPECTRUM)
            assertEquals(Color(native.activity), chat.activity)
            assertEquals(Color(native.success), chat.success)
            assertEquals(Color(native.error), chat.error)
            assertEquals(Color(native.warning), chat.warning)
            for (glyph in listOf(chat.activity, chat.success, chat.error, chat.warning)) {
                assertTrue(ChatContentColors.contrast(glyph, Color(native.badgeBackground)) >= 3f)
            }
        }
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
