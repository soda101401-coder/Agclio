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
        ChatPaletteSettings.select(ChatPalettePreset.SPECTRUM)
    }

    @Test
    fun switchingPresetsUpdatesInlineCodeAndLinkColors() {
        val sample = "Check `build.gradle.kts` and [docs](https://example.com)"

        ChatPaletteSettings.select(ChatPalettePreset.CLASSIC)
        val classic = MarkdownTextCache.getOrCompute(sample, isDark = false)

        ChatPaletteSettings.select(ChatPalettePreset.SPECTRUM)
        val spectrum = MarkdownTextCache.getOrCompute(sample, isDark = false)

        ChatPaletteSettings.select(ChatPalettePreset.VIVID)
        val vivid = MarkdownTextCache.getOrCompute(sample, isDark = false)

        val classicColors = classic.annotatedString.spanStyles.map { it.item.color }.toSet()
        val spectrumColors = spectrum.annotatedString.spanStyles.map { it.item.color }.toSet()
        val vividColors = vivid.annotatedString.spanStyles.map { it.item.color }.toSet()

        assert(ChatContentColors.forTheme(false, ChatPalettePreset.CLASSIC).inlineCode in classicColors)
        assert(ChatContentColors.forTheme(false, ChatPalettePreset.SPECTRUM).inlineCode in spectrumColors)
        assert(ChatContentColors.forTheme(false, ChatPalettePreset.VIVID).inlineCode in vividColors)
        assertNotEquals(classicColors, spectrumColors)
        assertNotEquals(spectrumColors, vividColors)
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
