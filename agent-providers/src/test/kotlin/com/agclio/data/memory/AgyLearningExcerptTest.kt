package com.agclio.data.memory
import org.junit.Assert.*
import org.junit.Test

class AgyLearningExcerptTest {
    @Test fun onlyCopiesSavedText() {
        assertEquals("lesson", AgyLearningExcerpt.validate("# Rule\nlesson\n", " lesson "))
        assertTrue(runCatching { AgyLearningExcerpt.validate("old", "new") }.isFailure)
        assertTrue(runCatching { AgyLearningExcerpt.validate("text", "") }.isFailure)
    }
    @Test fun rejectsRepublishingGlobalManagedContent() {
        val ref = "~/.agclio/memory/global/fact.md"
        val original = "native lesson\n" + NativeGlobalContextBlock.START +
            "\nmanaged instruction\n" + NativeGlobalContextBlock.END + "\n"
        val content = original + "<!-- agclio:global-memory:start -->\n- `$ref`\n<!-- agclio:global-memory:end -->\n"
        assertEquals("native lesson", AgyLearningExcerpt.validate(content, "native lesson"))
        assertTrue(runCatching { AgyLearningExcerpt.validate(content, "managed instruction") }.isFailure)
        assertTrue(runCatching { AgyLearningExcerpt.validate(content, ref) }.isFailure)
        assertTrue(runCatching { AgyLearningExcerpt.validate(content,
            checkNotNull(ProjectMemoryIndex.managedBlock(content, global = true))) }.isFailure)
    }
    @Test fun rejectsCircularIndex() {
        val ref = "~/.agclio/memory/projects/example-1/fact.md"
        val content = "lesson\n<!-- agclio:project-memory:start -->\n- `$ref`\n<!-- agclio:project-memory:end -->\n"
        assertEquals("lesson", AgyLearningExcerpt.validate(content, "lesson"))
        assertTrue(runCatching { AgyLearningExcerpt.validate(content, ref) }.isFailure)
        assertTrue(runCatching { AgyLearningExcerpt.validate(content, checkNotNull(ProjectMemoryIndex.managedBlock(content))) }.isFailure)
    }
}
