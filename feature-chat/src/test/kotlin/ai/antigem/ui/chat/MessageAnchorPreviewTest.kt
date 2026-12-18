package ai.antigem.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Test

class MessageAnchorPreviewTest {
    @Test
    fun trimsEdgesAndKeepsNonAsciiWhitespaceInside() {
        assertEquals("", messageAnchorPreview(" \u00a0\t"))
        assertEquals("foo bar\u00a0baz", messageAnchorPreview("\u00a0foo \n\t bar\u00a0baz\u2003"))
    }

    @Test
    fun matchesPreviousUtf16BoundaryAndDoesNotProcessLongTail() {
        val prefix = "x".repeat(179)
        val emoji = "\uD83D\uDD0D"
        assertEquals(prefix + emoji.first(), messageAnchorPreview(prefix + emoji + " tail".repeat(10_000)))
        assertEquals(prefix + " ", messageAnchorPreview(prefix + "\t\n something"))
        assertEquals(prefix, messageAnchorPreview(prefix + "\t\n ".repeat(10_000)))
    }
}
