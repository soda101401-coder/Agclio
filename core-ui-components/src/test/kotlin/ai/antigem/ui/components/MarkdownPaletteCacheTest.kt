package ai.antigem.ui.components

import ai.antigem.theme.ChatColorRole
import ai.antigem.theme.ChatContentColors
import ai.antigem.theme.ChatPalettePreset
import ai.antigem.theme.ChatPaletteSettings
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontFamily
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownPaletteCacheTest {

    @After
    fun tearDown() {
        ChatPaletteSettings.reset()
        ChatPaletteSettings.select(ChatPalettePreset.FOCUSED)
    }

    @Test
    fun switchingPresetsPreservesNeutralInlineCodeAndReferenceDestinations() {
        val sample = "Run `echo hi`, check `build.gradle.kts` and [docs](https://example.com)"
        val presets = ChatPalettePreset.entries

        // Make sure the palette really changes while the neutral Markdown contract stays intact.
        assertTrue(presets.map { ChatContentColors.forTheme(false, it).inlineCode }.distinct().size > 1)
        assertTrue(presets.map { ChatContentColors.forTheme(false, it).link }.distinct().size > 1)

        val codeStyles = presets.map { preset ->
            ChatPaletteSettings.select(preset)
            val result = MarkdownTextCache.getOrCompute(sample, isDark = false)
            assertEquals(2, result.inlineContent.size)
            assertInlineReference(result, "build.gradle.kts", InlinePillKind.FILE, "build.gradle.kts")
            assertInlineReference(result, "docs", InlinePillKind.WEB, "https://example.com")
            neutralCodeStyle(result, "echo hi")
        }
        assertEquals(1, codeStyles.distinct().size)
    }

    @Test
    fun customEditingColorDoesNotOverrideNeutralCodeAndThemesStaySeparate() {
        val sample = "Run `echo hi` now"
        val customArgb = 0xFF123456.toInt()

        ChatPaletteSettings.select(ChatPalettePreset.SPECTRUM)
        val before = MarkdownTextCache.getOrCompute(sample, isDark = true)
        val originalStyle = neutralCodeStyle(before, "echo hi")
        assertNotEquals(Color(customArgb), ChatPaletteSettings.colors(true).inlineCode)

        ChatPaletteSettings.enableCustom()
        ChatPaletteSettings.setColor(dark = true, role = ChatColorRole.EDITING, argb = customArgb)
        assertEquals(Color(customArgb), ChatPaletteSettings.colors(true).inlineCode)
        val dark = MarkdownTextCache.getOrCompute(sample, isDark = true)
        val light = MarkdownTextCache.getOrCompute(sample, isDark = false)
        val darkAgain = MarkdownTextCache.getOrCompute(sample, isDark = true)

        assertEquals(originalStyle, neutralCodeStyle(dark, "echo hi"))
        assertNotEquals(originalStyle.background, neutralCodeStyle(light, "echo hi").background)
        assertEquals(originalStyle, neutralCodeStyle(darkAgain, "echo hi"))
    }

    private fun assertInlineReference(
        result: FormattedInlineResult,
        label: String,
        kind: InlinePillKind,
        target: String,
    ) {
        val annotated = result.annotatedString
        val start = annotated.text.indexOf(label)
        assertTrue("Missing reference label: $label", start >= 0)
        val inlineKeys = annotated.getStringAnnotations(start, start + label.length)
            .map { it.item }.filter { it in result.inlineContent }
        val key = inlineKeys.single()
        assertTrue(key.startsWith("ref_pill_${kind}_"))
        assertTrue("Lost the original reference target: $target", key.endsWith("_${target}_$label"))
    }

    private fun neutralCodeStyle(result: FormattedInlineResult, label: String): SpanStyle {
        val annotated = result.annotatedString
        val start = annotated.text.indexOf(label)
        assertTrue("Missing code label: $label", start >= 0)
        val end = start + label.length
        assertTrue(annotated.getStringAnnotations(start, end).none { it.item in result.inlineContent })
        val style = annotated.spanStyles.single {
            it.start <= start && it.end >= end && it.item.fontFamily == FontFamily.Monospace
        }.item
        assertEquals(Color.Unspecified, style.color)
        assertNotEquals(Color.Unspecified, style.background)
        return style
    }
}
