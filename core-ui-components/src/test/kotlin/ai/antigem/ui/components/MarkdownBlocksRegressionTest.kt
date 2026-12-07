package ai.antigem.ui.components

import ai.antigem.domain.model.ToolCall
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownBlocksRegressionTest {
    @Test
    fun responseActionsExcludeExecutionAndPreserveMarkdown() {
        val message = ai.antigem.domain.model.ChatMessage(
            id = "reply", conversationId = "session", role = ai.antigem.domain.model.MessageRole.ASSISTANT,
            content = "full transcript", structuredBlocks = listOf(
                ai.antigem.domain.model.StructuredBlock.Text("process", sequence = 0, markdown = "Checking", isIntermediate = true),
                ai.antigem.domain.model.StructuredBlock.Thinking("thought", sequence = 1, text = "reasoning"),
                ai.antigem.domain.model.StructuredBlock.Text("final", sequence = 2, markdown = "## Result", isFinal = true)
            )
        )
        assertEquals("## Result", responseTextForActions(message))
        val legacy = "<!-- thought -->\nreasoning\n<!-- /thought -->\n<!-- tool_call:one -->\n" +
            "```text\n<execute_command>example</execute_command>\n```\nResult"
        assertEquals("```text\n<execute_command>example</execute_command>\n```\nResult",
            responseTextForActions(message.copy(content = legacy, structuredBlocks = emptyList())))
    }

    @Test
    fun diagnosticHeadlinesNeverAppendPayloadAndDetailsRemainComplete() {
        val payload = "thread 01a252a3-3d81-7262-ba98-f23b8593ccb4 already has an active writer"
        val error = MarkdownBlock.AgentError(title = "Codex 未接收消息", userMessage = payload, shortError = payload)
        assertEquals("Codex 未接收消息", shortDiagnosticTitle(error.title))
        assertEquals(payload, error.diagnosticText())
        assertEquals(null, shortDiagnosticTitle(payload))
        assertEquals(null, shortDiagnosticTitle("Error\nstack trace"))
        assertTrue(error.copy(title = payload, userMessage = "", shortError = "").diagnosticText().contains(payload))
    }

    @Test
    fun groupsParagraphsAndParsesBothHeadingStyles() {
        assertEquals(
            listOf(
                MarkdownBlock.Header(1, "Title"),
                MarkdownBlock.Paragraph("One line\nand a [file](src/main.kt)"),
                MarkdownBlock.Header(2, "Next")
            ),
            parseMarkdownBlocks("Title\n=====\n\nOne line\nand a [file](src/main.kt)\n\n## Next ##")
        )
    }

    @Test
    fun parsesNestedOrderedAndTaskLists() {
        assertEquals(
            listOf(
                MarkdownBlock.Numbered("4.", "Parent"),
                MarkdownBlock.Task(true, "Completed", indent = 1),
                MarkdownBlock.Bullet(1, "Child"),
                MarkdownBlock.Numbered("5.", "Next")
            ),
            parseMarkdownBlocks("4. Parent\n   - [x] Completed\n   - Child\n5. Next")
        )
    }

    @Test
    fun retainsGfmTableAlignmentAndEscapedPipes() {
        assertEquals(
            listOf(MarkdownBlock.Table(
                listOf("left", "right"),
                listOf(listOf("a|b", "**c**")),
                listOf(TableAlignment.CENTER, TableAlignment.RIGHT)
            )),
            parseMarkdownBlocks("| left | right |\n| :---: | ---: |\n| a\\|b | **c** |")
        )
    }

    @Test
    fun keepsShorterFencesAndLegacyTagsInsideStreamingCode() {
        val prefix = "````text\n```\n<execute_command>example</execute_command>"
        val expected = MarkdownBlock.Code("text", "```\n<execute_command>example</execute_command>")
        assertEquals(listOf(expected), parseMarkdownBlocks(prefix))
        assertEquals(listOf(expected, MarkdownBlock.Paragraph("After")), parseMarkdownBlocks("$prefix\n````\n\nAfter"))
    }

    @Test
    fun retainsIndentedNativeFencesAndStandaloneAlerts() {
        assertEquals(
            listOf(
                MarkdownBlock.Mermaid("graph TD"),
                MarkdownBlock.Alert(AlertType.NOTE, text = "Follow these steps")
            ),
            parseMarkdownBlocks("    ```mermaid\n    graph TD\n    ```\n\n[!NOTE] Follow these steps\n---")
        )
    }

    @Test
    fun retainsNativeMathAndOnlyUsesReportedToolStatus() {
        val marker = "<execute_command>example</execute_command>"
        val tool = ToolCall(id = "test-tool", command = "example", status = "SUCCESS", exitCode = 0)
        assertEquals(
            listOf(
                MarkdownBlock.Paragraph("Before"),
                MarkdownBlock.Math("x^2"),
                MarkdownBlock.AgentTool(tool),
                MarkdownBlock.Paragraph("⚠️ This is a model-authored warning.")
            ),
            parseMarkdownBlocks("Before\n\n\$\$x^2\$\$\n$marker\n\n⚠️ This is a model-authored warning.", listOf(tool))
        )
        assertTrue(parseMarkdownBlocks(marker).none { it is MarkdownBlock.AgentTool })
    }
}
