package ai.antigem.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatContentColorsTest {
    @Test
    fun semanticRolesRemainDistinctAcrossThemes() {
        for (dark in listOf(false, true)) {
            val p = ChatContentColors.forTheme(dark)
            assertEquals(7, setOf(p.activity, p.link, p.inlineCode, p.success, p.error, p.warning, p.interaction).size)
            assertEquals(p.link, p.reference(false))
            assertEquals(p.linkMuted, p.reference(true))
            assertEquals(p.inlineCode, p.technical(false))
            assertEquals(p.inlineCodeMuted, p.technical(true))
        }
    }

    @Test
    fun contentColorsMeetTextContrastOnNeutralChatBackgrounds() {
        for (dark in listOf(false, true)) {
            val p = ChatContentColors.forTheme(dark)
            val bg = if (dark) Color(0xFF141414) else Color(0xFFFAFAFA)
            for (color in listOf(p.activity, p.link, p.linkMuted, p.inlineCode, p.inlineCodeMuted,
                p.success, p.error, p.warning, p.interaction)) {
                val a = color.luminance()
                val b = bg.luminance()
                val ratio = (maxOf(a, b) + 0.05f) / (minOf(a, b) + 0.05f)
                assertTrue("dark=$dark color=$color contrast=$ratio", ratio >= 4.5f)
            }
        }
    }
}
