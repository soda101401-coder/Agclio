package ai.antigem.ui.components

import ai.antigem.theme.ChatColorRole
import ai.antigem.theme.ChatContentColors
import ai.antigem.theme.ChatPalettePreset
import ai.antigem.theme.ChatPaletteSettings
import androidx.compose.ui.graphics.Color
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class MarkdownPaletteCacheTest {

    @After
    fun tearDown() {
        ChatPaletteSettings.reset()
        ChatPaletteSettings.select(ChatPalettePreset.FOCUSED)
    }

    @Test
    fun switchingPresetsUpdatesInlineCodeAndLinkColors() {
        val sample = "Run `echo hi`, check `build.gradle.kts` and [docs](https://example.com)"

        ChatPaletteSettings.select(ChatPalettePreset.FOCUSED)
        val focused = MarkdownTextCache.getOrCompute(sample, isDark = false)

        ChatPaletteSettings.select(ChatPalettePreset.CLASSIC)
        val classic = MarkdownTextCache.getOrCompute(sample, isDark = false)

        ChatPaletteSettings.select(ChatPalettePreset.SPECTRUM)
        val spectrum = MarkdownTextCache.getOrCompute(sample, isDark = false)

        ChatPaletteSettings.select(ChatPalettePreset.VIVID)
        val vivid = MarkdownTextCache.getOrCompute(sample, isDark = false)

        fun checkRoles(result: FormattedInlineResult, preset: ChatPalettePreset) {
            val rendered = result.annotatedString
            val palette = ChatContentColors.forTheme(false, preset)
            fun colorOf(token: String): Color {
                val start = rendered.text.indexOf(token)
                check(start >= 0) { "Missing rendered token: $token" }
                return rendered.spanStyles.last {
                    it.start <= start && it.end >= start + token.length && it.item.color != Color.Unspecified
                }.item.color
            }
            assertEquals(palette.inlineCode, colorOf("echo hi"))
            assertEquals(palette.link, colorOf("build.gradle.kts"))
            assertEquals(palette.link, colorOf("docs"))
        }
        checkRoles(focused, ChatPalettePreset.FOCUSED)
        checkRoles(classic, ChatPalettePreset.CLASSIC)
        checkRoles(spectrum, ChatPalettePreset.SPECTRUM)
        checkRoles(vivid, ChatPalettePreset.VIVID)
        assertNotEquals(focused.annotatedString.spanStyles, classic.annotatedString.spanStyles)
        assertNotEquals(classic.annotatedString.spanStyles, spectrum.annotatedString.spanStyles)
        assertNotEquals(spectrum.annotatedString.spanStyles, vivid.annotatedString.spanStyles)
    }

    @Test
    fun customOverrideInvalidatesCachedMarkdownRendering() {
        val sample = "Run `echo hi` now"
        val customArgb = 0xFF123456.toInt()

        ChatPaletteSettings.select(ChatPalettePreset.SPECTRUM)
        val before = MarkdownTextCache.getOrCompute(sample, isDark = true)

        ChatPaletteSettings.enableCustom()
        ChatPaletteSettings.setColor(dark = true, role = ChatColorRole.EDITING, argb = customArgb)
        val after = MarkdownTextCache.getOrCompute(sample, isDark = true)

        val beforeColors = before.annotatedString.spanStyles.map { it.item.color }.toSet()
        val afterColors = after.annotatedString.spanStyles.map { it.item.color }.toSet()

        assert(Color(customArgb) !in beforeColors)
        assert(Color(customArgb) in afterColors)
        assertEquals(Color(customArgb), ChatPaletteSettings.colors(true).inlineCode)
    }
}
