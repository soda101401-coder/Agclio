package ai.antigem.data.memory
import org.junit.Assert.*
import org.junit.Test

class AgyLearningExcerptTest {
    @Test fun onlyCopiesSavedText() {
        assertEquals("lesson", AgyLearningExcerpt.validate("# Rule\nlesson\n", " lesson "))
        assertTrue(runCatching { AgyLearningExcerpt.validate("old", "new") }.isFailure)
        assertTrue(runCatching { AgyLearningExcerpt.validate("text", "") }.isFailure)
    }
    @Test fun rejectsCircularIndexAndKeepsStableIdentity() {
        val ref = "~/.antigem/memory/projects/example-1/fact.md"
        val content = ProjectMemoryIndex.render("lesson\n", listOf(ref))
        assertEquals("lesson", AgyLearningExcerpt.validate(content, "lesson"))
        assertTrue(runCatching { AgyLearningExcerpt.validate(content, ref) }.isFailure)
        assertTrue(runCatching { AgyLearningExcerpt.validate(content, checkNotNull(ProjectMemoryIndex.managedBlock(content))) }.isFailure)
        assertEquals(AgyLearningExcerpt.fileName("/a", "x"), AgyLearningExcerpt.fileName("/a", "x"))
        assertNotEquals(AgyLearningExcerpt.fileName("/a", "x"), AgyLearningExcerpt.fileName("/b", "x"))
    }
}
