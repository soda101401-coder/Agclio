package ai.antigem.ui.components

import ai.antigem.domain.model.ToolCall
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownIncrementalParserTest {

    private fun assertStreamingEquivalence(
        fullText: String,
        toolCalls: List<ToolCall> = emptyList(),
        chunkSizes: List<Int> = listOf(1, 7, 23)
    ): IncrementalMarkdownParser {
        lateinit var lastParser: IncrementalMarkdownParser
        for (chunkSize in chunkSizes) {
            val parser = IncrementalMarkdownParser()
            var end = chunkSize
            while (end < fullText.length) {
                val prefix = fullText.substring(0, end)
                val actual = parser.parse(prefix, toolCalls)
                val expected = parseMarkdownBlocks(prefix, toolCalls)
                assertEquals(
                    "Mismatch at chunkSize=$chunkSize, offset=$end",
                    expected,
                    actual
                )
                end += chunkSize
            }
            val finalActual = parser.parse(fullText, toolCalls)
            val finalExpected = parseMarkdownBlocks(fullText, toolCalls)
            assertEquals("Final mismatch at chunkSize=$chunkSize", finalExpected, finalActual)
            lastParser = parser
        }
        return lastParser
    }

    @Test
    fun longMultiParagraphStreamingReusesStablePrefix() {
        val sb = StringBuilder()
        for (i in 1..40) {
            sb.append("## Section $i\n\n")
            sb.append("Paragraph $i explains how incremental streaming avoids re-parsing the entire message on every token append. ")
            sb.append("It includes **bold**, `inline code`, and a [link](https://example.com/$i).\n\n")
        }
        sb.append("Final streaming tail without trailing blank line")
        val fullText = sb.toString()
        assertTrue("Expected >3000 chars test payload", fullText.length > 3000)

        val parser = IncrementalMarkdownParser()
        var previousCached = 0
        var offset = 37
        while (offset < fullText.length) {
            val prefix = fullText.substring(0, offset)
            val actual = parser.parse(prefix)
            val expected = parseMarkdownBlocks(prefix)
            assertEquals("Mismatch at offset=$offset", expected, actual)
            assertTrue(
                "Cached prefix should advance monotonically (prev=$previousCached, now=${parser.cachedPrefixLength})",
                parser.cachedPrefixLength >= previousCached
            )
            previousCached = parser.cachedPrefixLength
            offset += 37
        }
        assertEquals(parseMarkdownBlocks(fullText), parser.parse(fullText))
        assertTrue(
            "Expected majority of long streaming text to be prefix-cached",
            parser.cachedPrefixLength > fullText.length - 200
        )
        assertTrue("Expected cached blocks > 0", parser.cachedPrefixBlockCount > 40)
    }

    @Test
    fun unclosedAndClosedCodeFencesWithBlankLinesMatchFullParse() {
        val unclosed = "```kotlin\nfun a() = 1\n\nfun b() = 2\n\nval c = 3"
        assertEquals(0, findSafeMarkdownSplitIndex(unclosed))

        val md = """
            Intro paragraph before code.

            ```kotlin
            fun first() {
                println("hello")
            }

            fun second() {
                println("world")
            }
            ```

            ````text
            ```
            <execute_command>example</execute_command>

            still inside 4-backtick fence
            ````

                ```mermaid
                graph TD

                A --> B
                ```

            Closing paragraph after all fences.
        """.trimIndent()

        val parser = assertStreamingEquivalence(md, chunkSizes = listOf(1, 5, 19))
        assertTrue(parser.cachedPrefixLength > 0)
    }

    @Test
    fun tablesAndSetextHeadingsNeverSplitRetroactively() {
        val md = """
            Setext Heading One
            ==================

            Subheading Two
            --------------

            | Left | Center | Right |
            | :--- | :---: | ---: |
            | a\|b | **bold** | 123 |
            | c | d | 456 |

            Paragraph after table.

            ---

            Final paragraph.
        """.trimIndent()

        val parser = assertStreamingEquivalence(md, chunkSizes = listOf(1, 4, 13))
        assertTrue(parser.cachedPrefixLength > 0)
    }

    @Test
    fun tightNestedAndLooseListsPreserveExactNumberingAndIndentation() {
        val md = """
            Intro before lists.

            1. First loose item

               Indented continuation paragraph inside item 1.

            1. Second loose item with restarted marker

               - [x] Nested completed task
               - [ ] Nested pending task
                 - Deep bullet

            Paragraph terminating the list.

            - Tight bullet A
            - Tight bullet B

            2026 is a normal paragraph starting with digits.

            Done.
        """.trimIndent()

        // Inside a loose list with no terminating paragraph yet, do not split across items.
        val looseOnly = "1. First\n\n1. Second"
        assertEquals(0, findSafeMarkdownSplitIndex(looseOnly))

        val parser = assertStreamingEquivalence(md, chunkSizes = listOf(1, 3, 11))
        assertTrue(parser.cachedPrefixLength > 0)
    }

    @Test
    fun indentedCodeBlocksSpanningBlankLinesDoNotSplitPrematurely() {
        val indentedOnly = "    line 1\n\n    line 2"
        assertEquals(0, findSafeMarkdownSplitIndex(indentedOnly))

        val md = """
            Before indented code.

                val a = 1

                val b = 2

            After indented code.
        """.trimIndent()

        assertStreamingEquivalence(md, chunkSizes = listOf(1, 6, 17))
    }

    @Test
    fun detailsAlertsAndBlockquotesWithInternalBlankLines() {
        val unclosedDetails = "<details open>\n<summary>Info</summary>\n\nLine 1\n\nLine 2"
        assertEquals(0, findSafeMarkdownSplitIndex(unclosedDetails))

        val md = """
            Opening line.

            <details open>
            <summary>Expandable section</summary>

            First body paragraph.

            Second body paragraph.
            </details>

            > [!WARNING]
            > Watch out for edge cases.
            >
            > Still inside warning alert.

            > Simple blockquote line 1
            > Simple blockquote line 2

            [!NOTE] Standalone note alert
            ---

            Trailing paragraph.
        """.trimIndent()

        val parser = assertStreamingEquivalence(md, chunkSizes = listOf(1, 5, 17))
        assertTrue(parser.cachedPrefixLength > 0)
    }

    @Test
    fun mathBlocksDollarAndBracketForms() {
        val unclosedMath = "\$\$\nx = 1\n\ny = 2"
        assertEquals(0, findSafeMarkdownSplitIndex(unclosedMath))

        val md = """
            Inline intro.

            $$
            a^2 + b^2 = c^2

            e^{i\pi} + 1 = 0
            $$

            \[
            \int_0^1 x^2 \, dx = \frac{1}{3}

            \sum_{n=1}^{\infty} \frac{1}{n^2} = \frac{\pi^2}{6}
            \]

            $$ E = mc^2 $$

            Outro paragraph.
        """.trimIndent()

        assertStreamingEquivalence(md, chunkSizes = listOf(1, 4, 15))
    }

    @Test
    fun mediaLinksHtmlVideoAudioAndHtmlComments() {
        val md = """
            Check these media items.

            ![Photo](https://example.com/pic.png)

            ![Clip](demo.mp4)

            ![Voice](clip.mp3)

            [![Demo](https://img.youtube.com/vi/dQw4w9WgXcQ/0.jpg)](https://www.youtube.com/watch?v=dQw4w9WgXcQ)

            <video controls title="Preview">
              <source src="https://example.com/preview.mp4" type="video/mp4">
            </video>

            <audio controls title="Memo">
              <source src="https://example.com/memo.m4a" type="audio/mp4">
            </audio>

            <!-- multi-line html comment

            spanning a blank line -->

            After media and comments.
        """.trimIndent()

        assertStreamingEquivalence(md, chunkSizes = listOf(1, 8, 25))
    }

    @Test
    fun agentThoughtsErrorsChatTitleAndInlineOrphanToolCalls() {
        val t1 = ToolCall(id = "tool_exec_1", name = "execute_command", command = "ls -la", status = "SUCCESS", exitCode = 0)
        val t2 = ToolCall(id = "tool_search_2", name = "web_search", command = "kotlin compose", status = "SUCCESS", exitCode = 0)
        val orphan = ToolCall(id = "tool_read_3", name = "read_url", command = "https://example.com", status = "RUNNING")
        val tools = listOf(t1, t2, orphan)

        val md = """
            <chat_title>Streaming Architecture</chat_title>

            <!-- thought:streaming -->
            Step 1: analyze hot path.

            Step 2: verify split boundaries.
            <!-- /thought -->

            <!-- tool_call:tool_exec_1 -->

            Summary after first tool.

            <web_search>kotlin compose</web_search>

            <!-- error -->
            Transient warning

            Details line
            <!-- /error -->

            Final response paragraph.
        """.trimIndent()

        val parser = assertStreamingEquivalence(md, toolCalls = tools, chunkSizes = listOf(1, 6, 19))
        assertTrue(parser.cachedPrefixLength > 0)

        // Updating toolCalls triggers a clean fallback re-parse with updated tool state.
        val updatedOrphan = orphan.copy(status = "SUCCESS", exitCode = 0)
        val updatedTools = listOf(t1, t2, updatedOrphan)
        assertEquals(
            parseMarkdownBlocks(md, updatedTools),
            parser.parse(md, updatedTools)
        )
    }

    @Test
    fun fallsBackCleanlyOnNonAppendEditsAndMessageReplacement() {
        val parser = IncrementalMarkdownParser()
        val first = "Paragraph one.\n\nParagraph two.\n\nParagraph three."
        assertEquals(parseMarkdownBlocks(first), parser.parse(first))

        val appended = "$first More text."
        assertEquals(parseMarkdownBlocks(appended), parser.parse(appended))
        assertTrue(parser.cachedPrefixLength > 0)

        // Mid-string edit: not a clean append -> must reset and match full parse.
        val edited = "Paragraph ONE edited.\n\nParagraph two.\n\nParagraph three. More text."
        assertEquals(parseMarkdownBlocks(edited), parser.parse(edited))
        assertEquals(0, parser.cachedPrefixLength)

        // Shortened / replaced message -> must match full parse.
        val replaced = "## Fresh message\n\nShort body."
        assertEquals(parseMarkdownBlocks(replaced), parser.parse(replaced))
    }
}
