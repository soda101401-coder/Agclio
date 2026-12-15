package ai.antigem.core.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeakableTextFilterTest {

    @Test
    fun `strips fenced code blocks when skipCodeBlocks is true`() {
        val raw = """
            Here is the fix:
            ```kotlin
            fun add(a: Int, b: Int) = a + b
            ```
            Run tests afterwards.
        """.trimIndent()

        val result = SpeakableTextFilter.toSpeakableText(raw, skipCodeBlocks = true)
        assertTrue(result.contains("Here is the fix:"))
        assertTrue(result.contains("Run tests afterwards."))
        assertFalse(result.contains("fun add"))
    }

    @Test
    fun `strips unclosed trailing code fence during streaming`() {
        val raw = "Starting refactor now.\n```rust\nfn main() { println!(\"hi\");"
        val result = SpeakableTextFilter.toSpeakableText(raw, skipCodeBlocks = true)
        assertEquals("Starting refactor now.", result)
    }

    @Test
    fun `preserves code body without backtick delimiters when skipCodeBlocks is false`() {
        val raw = "Example:\n```kotlin\nval x = 1\n```"
        val result = SpeakableTextFilter.toSpeakableText(raw, skipCodeBlocks = false)
        assertTrue(result.contains("val x = 1"))
        assertFalse(result.contains("```"))
    }

    @Test
    fun `strips markdown formatting links images and urls`() {
        val raw = """
            ## Summary
            - Check **important** [documentation](https://example.com/docs)
            - See ![architecture diagram](https://example.com/arch.png)
            - Visit https://status.example.com for updates
            > Call `refresh()` after saving.
        """.trimIndent()

        val result = SpeakableTextFilter.toSpeakableText(raw, skipCodeBlocks = true)
        assertTrue(result.contains("Summary"))
        assertTrue(result.contains("Check important documentation"))
        assertTrue(result.contains("architecture diagram"))
        assertTrue(result.contains("Call refresh() after saving."))
        assertFalse(result.contains("https://"))
        assertFalse(result.contains("**"))
        assertFalse(result.contains("##"))
    }

    @Test
    fun `splits English and CJK sentences while preserving decimals and abbreviations`() {
        val text = "Dr. Smith updated Kotlin 2.4.21 today. Is it fast? Yes! 我们继续下一步。没问题！"
        val sentences = SpeakableTextFilter.splitSentences(text)
        assertEquals(
            listOf(
                "Dr. Smith updated Kotlin 2.4.21 today.",
                "Is it fast?",
                "Yes!",
                "我们继续下一步。",
                "没问题！"
            ),
            sentences
        )
    }
}
