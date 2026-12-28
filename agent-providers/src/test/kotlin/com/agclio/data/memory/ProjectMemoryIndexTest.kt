package com.agclio.data.memory

import org.junit.Assert.*
import org.junit.Test

class ProjectMemoryIndexTest {
    private val project = "/work/project"
    private fun note(file: String = "fact.md") = MemoryBridgeClient.Memory(
        id = "projects/project-1234/$file", scope = "project", project = project,
        projectDir = "project-1234", file = file, text = "private note body"
    )

    @Test fun previewReadsOnlyTheProjectManagedReferences() {
        val ref = ProjectMemoryIndex.reference(note(), project)
        val block = "<!-- agclio:project-memory:start -->\n- `$ref`\n<!-- agclio:project-memory:end -->"
        val published = "# Instructions\n$block\nOther user rules\n"
        assertEquals(block, ProjectMemoryIndex.managedBlock(published))
        assertEquals(setOf(ref), ProjectMemoryIndex.references(published))
        assertNull(ProjectMemoryIndex.managedBlock("Unmanaged"))
    }

    @Test fun dedicatedTargetsAreAdditiveAndDoNotOverlapEachOther() {
        assertEquals(listOf(ProjectMemoryTarget.SHARED), ProjectMemoryTarget.forScope(project))
        assertTrue(ProjectMemoryTarget.SHARED.overlappingTargets().isEmpty())
    }

    @Test fun openCodeRegistrationPreservesOtherFieldsAndIsIdempotent() {
        val kind = com.agclio.data.agent.agy.AgyNativeConfigKind.OPENCODE_PROJECT_JSONC
        val original = "{\n  // keep this comment\n  \"model\": \"example\",\n  \"instructions\": [\"existing.md\"],\n}"
        val changed = OpenCodeMemoryRegistration.append(kind, original)
        assertTrue(changed.contains("// keep this comment"))
        assertTrue(changed.contains("\"model\": \"example\""))
        assertEquals(listOf("existing.md", OpenCodeMemoryRegistration.INDEX), OpenCodeMemoryRegistration.entries(kind, changed))
        assertEquals(changed, OpenCodeMemoryRegistration.append(kind, changed))
        assertTrue(runCatching { OpenCodeMemoryRegistration.append(kind, "{\"instructions\": [/* preserve */ \"a.md\"]}") }.isFailure)
    }

    @Test fun previewExtractsAllManagedReferences() {
        val a = "~/.agclio/memory/projects/example/a.md"
        val b = "~/.agclio/memory/projects/example/b.md"
        val published = "# User rules\n<!-- agclio:project-memory:start -->\n- `$a`\n- `$b`\n<!-- agclio:project-memory:end -->"
        assertEquals(setOf(a, b), ProjectMemoryIndex.references(published))
    }

    @Test fun globalIndexPreservesNativeInstructionsAndRejectsProjectNotes() {
        val globalNote = MemoryBridgeClient.Memory(id = "global/lesson.md", file = "lesson.md", text = "private body")
        val original = NativeGlobalContextBlock.START + "\nUser instructions\n" + NativeGlobalContextBlock.END + "\n"
        val ref = ProjectMemoryIndex.reference(globalNote, "")
        assertEquals("~/.agclio/memory/global/lesson.md", ref)
        val published = original + "<!-- agclio:global-memory:start -->\n- `$ref`\n<!-- agclio:global-memory:end -->\n"
        assertTrue(published.startsWith(original))
        assertFalse(published.contains(globalNote.text))
        assertEquals(setOf(ref), ProjectMemoryIndex.references(published, global = true))
        assertTrue(ProjectMemoryIndex.references(published).isEmpty())
        assertEquals(NativeGlobalContextBlock.block(original), NativeGlobalContextBlock.block(published))
        assertTrue(runCatching { ProjectMemoryIndex.reference(note(), "") }.isFailure)
        assertTrue(runCatching { ProjectMemoryIndex.reference(globalNote, project) }.isFailure)
        assertEquals(setOf(ProjectMemoryTarget.CODEX, ProjectMemoryTarget.AGY, ProjectMemoryTarget.CLAUDE,
            ProjectMemoryTarget.OPENCODE, ProjectMemoryTarget.DSH), ProjectMemoryTarget.forScope("").toSet())
        assertFalse(ProjectMemoryTarget.CODEX in ProjectMemoryTarget.forScope(project))
        assertFalse(ProjectMemoryTarget.DSH in ProjectMemoryTarget.forScope(project))
    }

    @Test fun rejectsCrossProjectAndMalformedReferences() {
        assertTrue(runCatching { ProjectMemoryIndex.reference(note(), "/other") }.isFailure)
        assertTrue(runCatching { ProjectMemoryIndex.reference(note("../bad.md"), project) }.isFailure)
        assertTrue(runCatching { ProjectMemoryIndex.managedBlock("<!-- agclio:project-memory:start -->\n") }.isFailure)
    }
}
