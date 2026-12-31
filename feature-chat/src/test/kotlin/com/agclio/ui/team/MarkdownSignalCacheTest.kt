package com.agclio.ui.team

import org.junit.Assert.assertEquals
import org.junit.Test

class MarkdownSignalCacheTest {
    @Test fun streamingAndReplacedTextAlwaysAgreeWithOriginalSignalDetection() {
        val original = Regex("""(?m)(^#{1,6}\s|^[-*+]\s|^\d+\.\s|\x60\x60\x60|\x60|(\*\*|__)[^\s])""")
        val cache = MarkdownSignalCache()
        val texts = listOf(
            "", "hi", "normal", "normal text", "normal text **", "normal text **x",
            "normal text **xyz with more", "normal text **xyz with a completely rewritten ending",
            "normal text without marker", "#", "# ", "# x", "# xyz",
            "####### text", "header\n- bullet", "header\n-bullet",
            "plain", "line\n1. text", "line\n1.text", "`", "`ab", "`abc",
            "`abc" + " long streaming payload".repeat(300), "no marker",
        )
        texts.forEach { text ->
            assertEquals(text.take(50), text.length >= 4 && original.containsMatchIn(text), cache.check(text))
        }
        val paragraphs = "ordinary message without a marker " + "a".repeat(200) + "\n**bold**"
        for (end in paragraphs.indices) {
            val text = paragraphs.take(end + 1)
            assertEquals(text.length >= 4 && original.containsMatchIn(text), cache.check(text))
        }
    }
}
