package ai.antigem.ui.settings

import ai.antigem.data.memory.MemoryBridgeClient.Memory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryRowTitleTest {
    @Test fun titleUsesDescriptionWithoutChangingEditingOrReferenceIdentity() {
        val key = "agy-learn-a12345678901234567890123"
        val note = Memory(id = "global/$key.md", file = "$key.md", description = "  发布签名  ")
        assertEquals("发布签名", note.rowTitle())
        assertEquals("…890123", note.rowSubtitle())
        assertEquals("release", note.copy(file = "release.md").rowSubtitle())
        assertEquals(key, note.name)
        assertEquals("global/$key.md", note.id)
        assertEquals("agy-learn", note.copy(description = "").rowTitle())
        assertEquals("release-2026", Memory(file = "release-2026.md").rowTitle())
    }

    @Test fun matchingLabelsKeepSeparateFileAndProjectIdentity() {
        val a = Memory(id = "projects/a/build.md", file = "build.md", scope = "project",
            project = "/repo/a", description = "构建规则")
        val b = a.copy(id = "projects/b/build.md", project = "/repo/b")
        val c = a.copy(id = "projects/a/debug.md", file = "debug.md")
        val notes = listOf(a, b, c)
        assertEquals(1, notes.map { it.rowTitle() }.distinct().size)
        assertEquals(listOf("a · build", "b · build", "a · debug"), notes.map { it.rowSubtitle() })
        assertEquals(3, notes.associateBy { it.id }.size)
    }

    @Test fun boundedTitleUsesFirstSentenceAndDoesNotSplitSurrogatePairs() {
        val body = "正文".repeat(32)
        assertEquals("版本决定", Memory(description = "版本决定。$body").rowTitle())
        val long = Memory(description = "x".repeat(30) + "😀" + body).rowTitle()
        assertEquals(32, long.codePointCount(0, long.length))
        assertTrue(long.endsWith("😀…"))
    }
}
