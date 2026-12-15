package ai.antigem.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatClipboardFormatterTest {

    @Test
    fun `stripInlineMarkdownForReading removes syntax markers and replacement chars`() {
        val raw = "这是 **加粗** 和 `code` 以及 [链接](https://example.com)\uFFFD"
        val clean = stripInlineMarkdownForReading(raw)
        assertEquals("这是 加粗 和 code 以及 链接", clean)
        assertFalse(clean.contains("\uFFFD"))
        assertFalse(clean.contains("**"))
    }

    @Test
    fun `formatTableForClipboard produces TSV plain text and semantic HTML table`() {
        val table = MarkdownBlock.Table(
            headers = listOf("页面", "**状态**"),
            rows = listOf(
                listOf("Mermaid", "`已修复`\uFFFD"),
                listOf("CodeBlock", "胶囊合并")
            ),
            alignments = listOf(TableAlignment.LEFT, TableAlignment.LEFT)
        )
        val payload = formatTableForClipboard(table)
        assertEquals(
            "页面\t状态\nMermaid\t已修复\nCodeBlock\t胶囊合并",
            payload.plainText
        )
        assertTrue(payload.htmlText.contains("<table>"))
        assertTrue(payload.htmlText.contains("<th><strong>状态</strong></th>"))
        assertTrue(payload.htmlText.contains("<td><code>已修复</code></td>"))
        assertFalse(payload.htmlText.contains("\uFFFD"))
    }

    @Test
    fun `formatMarkdownForReadingClipboard cleans prose while preserving code`() {
        val md = """
            ### 结论
            请检查 **DsTopBarLayout** 的宽度。

            ```kotlin
            val x = 1
            ```
        """.trimIndent()
        val payload = formatMarkdownForReadingClipboard(md)
        assertFalse(payload.plainText.contains("###"))
        assertFalse(payload.plainText.contains("**"))
        assertTrue(payload.plainText.contains("val x = 1"))
        assertTrue(payload.htmlText.contains("<h3>结论</h3>"))
        assertTrue(payload.htmlText.contains("<strong>DsTopBarLayout</strong>"))
        assertTrue(payload.htmlText.contains("<pre><code>val x = 1</code></pre>"))
    }

    @Test
    fun onlyHttpLinksAreActiveAndTheTargetIsNeverFormatted() {
        for (target in listOf("javascript:alert", "data:text/html,test", "file:///etc", "intent://app", "//foo", "https:opaque")) {
            assertEquals("label", inlineMarkdownToHtml("[label]($target)"))
        }
        assertEquals(
            "<a href=\"HTTPS://example.com/a__b__?a=1&amp;b=2\">&lt;link&gt;</a>",
            inlineMarkdownToHtml("[<link>](HTTPS://example.com/a__b__?a=1&b=2)")
        )
        assertEquals("<a href=\"http://example.com\">x</a>", inlineMarkdownToHtml("[x](http://example.com)"))
    }

    @Test
    fun regularTextFencesStayCodeAndKeepWhitespace() {
        val source = "  a\t  b\u200B\uFFFD  \n    **raw**"
        for (lang in listOf("text", "txt", "plain", "kotlin", "")) {
            val md = "```$lang\n$source\n```"
            assertEquals(MarkdownBlock.Code(lang, source), parseMarkdownBlocks(md).single())
            assertEquals(source, formatMarkdownForReadingClipboard(md).plainText)
        }
    }

    @Test
    fun explicitDraftFencesStillProduceCards() {
        for (lang in listOf("copy", "draft", "prose")) {
            val md = "```$lang 标题\n正文\n```"
            assertEquals(MarkdownBlock.CopyCard("标题", "正文"), parseMarkdownBlocks(md).single())
        }
    }
}
