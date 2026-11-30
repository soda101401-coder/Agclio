package ai.antigem.data.memory

import org.junit.Assert.*
import org.junit.Test

class ProjectMemoryIndexTest {
    private val project = "/work/project"
    private fun note(file: String = "fact.md") = MemoryBridgeClient.Memory(
        id = "projects/project-1234/$file", scope = "project", project = project,
        projectDir = "project-1234", file = file, text = "private note body"
    )

    @Test fun publicationPreservesUserTextAndDoesNotCopyNoteBody() {
        val original = "# Instructions\r\nUser instructions\r\n"
        val ref = ProjectMemoryIndex.reference(note(), project)
        val published = ProjectMemoryIndex.render(original, listOf(ref, ref))
        assertTrue(published.startsWith(original))
        assertFalse(published.contains(note().text))
        assertEquals(setOf(ref), ProjectMemoryIndex.references(published))
        assertEquals(published, ProjectMemoryIndex.render(published, listOf(ref)))
        assertNull(ProjectMemoryIndex.managedBlock(ProjectMemoryIndex.render(published, emptyList())))
        assertTrue(ProjectMemoryIndex.render(published, emptyList()).startsWith(original))
    }

    @Test fun dedicatedTargetsAreAdditiveAndDoNotOverlapEachOther() {
        assertEquals(setOf(ProjectMemoryTarget.AGY, ProjectMemoryTarget.CLAUDE),
            ProjectMemoryTarget.SHARED.overlappingTargets().toSet())
        assertEquals(listOf(ProjectMemoryTarget.SHARED), ProjectMemoryTarget.AGY.overlappingTargets())
        assertEquals(listOf(ProjectMemoryTarget.SHARED), ProjectMemoryTarget.CLAUDE.overlappingTargets())
    }

    @Test fun rejectsCrossProjectAndMalformedReferences() {
        assertTrue(runCatching { ProjectMemoryIndex.reference(note(), "/other") }.isFailure)
        assertTrue(runCatching { ProjectMemoryIndex.reference(note("../bad.md"), project) }.isFailure)
        assertTrue(runCatching { ProjectMemoryIndex.render("<!-- agclio:project-memory:start -->\n", emptyList()) }.isFailure)
    }
}
