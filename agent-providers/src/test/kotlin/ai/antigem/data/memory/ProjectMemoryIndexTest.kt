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
        assertEquals(setOf(ProjectMemoryTarget.AGY, ProjectMemoryTarget.CLAUDE, ProjectMemoryTarget.OPENCODE),
            ProjectMemoryTarget.SHARED.overlappingTargets().toSet())
        assertEquals(listOf(ProjectMemoryTarget.SHARED), ProjectMemoryTarget.AGY.overlappingTargets())
        assertEquals(listOf(ProjectMemoryTarget.SHARED), ProjectMemoryTarget.CLAUDE.overlappingTargets())
        assertEquals(listOf(ProjectMemoryTarget.SHARED), ProjectMemoryTarget.OPENCODE.overlappingTargets())
    }

    @Test fun openCodeRegistrationPreservesOtherFieldsAndIsIdempotent() {
        val kind = ai.antigem.data.agent.agy.AgyNativeConfigKind.OPENCODE_PROJECT_JSONC
        val original = "{\n  // keep this comment\n  \"model\": \"example\",\n  \"instructions\": [\"existing.md\"],\n}"
        val changed = OpenCodeMemoryRegistration.append(kind, original)
        assertTrue(changed.contains("// keep this comment"))
        assertTrue(changed.contains("\"model\": \"example\""))
        assertEquals(listOf("existing.md", OpenCodeMemoryRegistration.INDEX), OpenCodeMemoryRegistration.entries(kind, changed))
        assertEquals(changed, OpenCodeMemoryRegistration.append(kind, changed))
        assertTrue(runCatching { OpenCodeMemoryRegistration.append(kind, "{\"instructions\": [/* preserve */ \"a.md\"]}") }.isFailure)
    }

    @Test fun unresolvedReferencesAreNotSilentlyDiscarded() {
        val a = "~/.antigem/memory/projects/example/a.md"
        val b = "~/.antigem/memory/projects/example/b.md"
        val published = ProjectMemoryIndex.render("# User rules\n", listOf(a, b))
        assertEquals(setOf(b), ProjectMemoryIndex.unresolved(published, setOf(a)))
        assertEquals(setOf(a, b), ProjectMemoryIndex.references(published))
        assertEquals(emptySet<String>(), ProjectMemoryIndex.unresolved(published, setOf(a, b)))
    }

    @Test fun rejectsCrossProjectAndMalformedReferences() {
        assertTrue(runCatching { ProjectMemoryIndex.reference(note(), "/other") }.isFailure)
        assertTrue(runCatching { ProjectMemoryIndex.reference(note("../bad.md"), project) }.isFailure)
        assertTrue(runCatching { ProjectMemoryIndex.render("<!-- agclio:project-memory:start -->\n", emptyList()) }.isFailure)
    }
}
