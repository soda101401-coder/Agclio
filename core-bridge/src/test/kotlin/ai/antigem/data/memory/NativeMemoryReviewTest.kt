package ai.antigem.data.memory

import org.junit.Assert.*
import org.junit.Test

class NativeMemoryReviewTest {
    private val old = NativeMemoryOrigin.capture("agy", "rule", "/project/rule.md", "lesson\nold", "lesson")
    private fun note(text: String, project: String = "/project", source: String = old.encoded) =
        MemoryBridgeClient.Memory(id = "projects/project/note.md", file = "note.md", scope = "project", project = project,
            text = text, source = source)

    @Test fun comparesSourceAndPublicEditsSeparately() {
        val next = NativeMemoryOrigin.capture("agy", "rule", "/project/rule.md", "lesson\nnew", "")
        val unchanged = next.review(listOf(note("lesson")), "/project", "lesson\nnew").single()
        assertTrue(unchanged.sourceChanged)
        assertFalse(unchanged.publicEdited)
        assertEquals(true, unchanged.originalExcerptPresent)
        val edited = next.review(listOf(note("user edit")), "/project", "lesson\nnew").single()
        assertTrue(edited.publicEdited)
        assertNull(edited.originalExcerptPresent)
        assertTrue(next.review(listOf(note("lesson", "/other")), "/project", "lesson\nnew").isEmpty())
        assertTrue(runCatching { next.review(listOf(note("lesson")), "/project", "other") }.isFailure)
    }

    @Test fun originalExcerptIsNotDuplicatedAfterPublicEdit() {
        val next = NativeMemoryOrigin.capture("agy", "rule", "/project/rule.md", "lesson\nnew", "lesson")
        assertTrue(next.alreadyImported(listOf(note("user edit")), "/project"))
        assertFalse(next.alreadyImported(listOf(note("user edit", "/other")), "/project"))
        val different = NativeMemoryOrigin.capture("agy", "rule", "/project/rule.md", "lesson\nnew", "new")
        assertFalse(different.alreadyImported(listOf(note("user edit")), "/project"))
    }
}
