package com.agclio.ui.chat

import com.agclio.domain.model.*
import com.agclio.ui.components.MarkdownBlock
import org.junit.Assert.*
import org.junit.Test

class LinkedCanonicalMarkdownBlocksTest {
    @Test fun linkedReadOnlyUsesNativeBlocksAndPreservesExplicitEmptyAndOldWire() {
        val tool = ToolCall(id = "tool", command = "ls")
        val first = StructuredBlock.Text("first", markdown = "raw-first",
            markdownBlocks = listOf(CanonicalMarkdownBlock.Header(1, "native")), canonicalMarkdownPresent = true)
        val operation = StructuredBlock.ToolExecution("step", toolCallId = tool.id, toolCall = tool)
        val second = StructuredBlock.Text("second", markdown = "raw-second",
            markdownBlocks = listOf(CanonicalMarkdownBlock.Paragraph("native-tail")), canonicalMarkdownPresent = true)
        val message = ChatMessage(id = "m", conversationId = "c", role = MessageRole.ASSISTANT,
            content = "raw-firstraw-second", nativeTurnFeedProjection = true, toolCalls = listOf(tool),
            structuredBlocks = listOf(first, operation, second))
        assertEquals(listOf(MarkdownBlock.Header(1, "native"), MarkdownBlock.AgentTool(tool), MarkdownBlock.Paragraph("native-tail")),
            linkedCanonicalMarkdownBlocks(message))
        assertEquals(emptyList<MarkdownBlock>(), linkedCanonicalMarkdownBlocks(message.copy(toolCalls = emptyList(),
            structuredBlocks = listOf(first.copy(markdownBlocks = emptyList())))))
        assertNull(linkedCanonicalMarkdownBlocks(message.copy(structuredBlocks = listOf(first.copy(markdownBlocks = emptyList(),
            canonicalMarkdownPresent = false)))))
        assertNull(linkedCanonicalMarkdownBlocks(message.copy(sentContent = "different actual visible presentation")))
        assertNull(linkedCanonicalMarkdownBlocks(message.copy(role = MessageRole.USER)))
    }
}
