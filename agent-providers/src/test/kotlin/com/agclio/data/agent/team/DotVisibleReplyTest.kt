package com.agclio.data.agent.team

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class DotVisibleReplyTest {
    @Test
    fun removesPairedThoughtsFromFinalReplies() {
        val input = "<!-- thought:7155 -->\nNOT_VISIBLE\n<!-- /thought -->\n我是 Dot"
        assertEquals("我是 Dot", dotVisibleReply(input))
        assertEquals("before\nafter", dotVisibleReply("before\n<!-- thought -->hidden<!-- /thought -->\nafter"))
    }

    @Test
    fun noCumulativePrefixShowsInternalThought() {
        for (marker in listOf("thought", "thought:7155", "thought:streaming", "thought:streaming:7155")) {
            val input = "正文\n<!-- $marker -->\nNOT_VISIBLE\n<!-- /thought -->\n结束"
            for (end in 1..input.length) {
                val shown = dotVisibleReply(input.take(end), streaming = true)
                assertFalse("Internal content at prefix $end", "NOT_VISIBLE" in shown)
                assertFalse("Marker at prefix $end", "<!--" in shown)
            }
            assertEquals("正文\n结束", dotVisibleReply(input))
        }
    }

    @Test
    fun preservesOrdinaryCommentsAndFencedExamples() {
        val fenced = "${"`".repeat(3)}html\n<!-- thought:1 -->\nexample\n<!-- /thought -->\n${"`".repeat(3)}"
        val ordinary = "  <b>正文</b>\n<!-- ordinary comment -->"
        assertEquals(fenced, dotVisibleReply(fenced))
        assertEquals(ordinary, dotVisibleReply(ordinary))
    }

    @Test
    fun removesTerminalMarkupButPreservesCodeExamples() {
        val command = "<execute_command>pwd</execute_command>"
        val input = "<thought>internal</thought>\n<!-- tool_call:step_1 -->\n$command\n" +
            "<tool_call name=\"shell\">\noutput\n</tool_call>\n正文"
        assertEquals("正文", dotVisibleReply(input))
        assertEquals("正文\n", dotVisibleReply("正文\n<execute_command>unfinished"))
        val example = "${"`".repeat(3)}xml\n$command\n${"`".repeat(3)}"
        assertEquals(example, dotVisibleReply(example))
    }

    @Test
    fun noCumulativePrefixShowsInternalToolMarkup() {
        val input = "正文\n<!-- tool_call:step_1 -->\n<tool_call name=\"shell\">SECRET</tool_call>\n结束"
        for (end in 1..input.length) {
            val shown = dotVisibleReply(input.take(end), streaming = true)
            assertFalse("Secret at prefix $end", "SECRET" in shown)
            assertFalse("Markup at prefix $end", "tool_call" in shown)
        }
        assertEquals("正文\n结束", dotVisibleReply(input))
    }

    @Test
    fun keepsAnUnfinishedThoughtOutOfSavedReplies() {
        assertEquals("好的\n", dotVisibleReply("好的\n<!-- thought:1 -->\r\nNOT_VISIBLE"))
    }
}
