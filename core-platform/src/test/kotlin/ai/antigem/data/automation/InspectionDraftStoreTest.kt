package ai.antigem.data.automation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class InspectionDraftStoreTest {
    @get:Rule val tmp = TemporaryFolder()
    private val key = InspectionDraftScope("default", "app:linux:debian@1:1", "17:22",
        "/opt/agclio/projects/测试项目", "codex")
    private val instruction = InspectionDraft("仅审查已选项目并报告。\n不要修改文件。")

    @Test fun missingThenSaveOverwriteAndReopen() {
        val dir = File(tmp.root, "drafts")
        assertEquals(InspectionDraftLoad.Missing, InspectionDraftStore(dir).load(key))
        assertFalse(dir.exists())
        assertEquals(InspectionDraftSave.SAVED, InspectionDraftStore(dir).save(key, instruction))
        assertEquals(InspectionDraftLoad.Stored(instruction), InspectionDraftStore(dir).load(key))
        val edited = instruction.copy(prompt = "仅审查本项目构建文档。")
        assertEquals(InspectionDraftSave.SAVED, InspectionDraftStore(dir).save(key, edited))
        assertEquals(InspectionDraftLoad.Stored(edited), InspectionDraftStore(dir).load(key))
        assertEquals(1, dir.listFiles()!!.size)
    }

    @Test fun profileRuntimeInstallProjectReplacementPathAndAgentAreIndependent() {
        val drafts = InspectionDraftStore(File(tmp.root, "drafts"))
        assertEquals(InspectionDraftSave.SAVED, drafts.save(key, instruction))
        for (other in listOf(key.copy(profileId = "personal"), key.copy(runtimeIdentity = "app:linux:debian@1:5"),
            key.copy(projectId = "17:23"), key.copy(guestProjectRoot = "/opt/agclio/projects/另一个"), key.copy(agentId = "agy"))) {
            assertEquals(InspectionDraftLoad.Missing, drafts.load(other))
            val different = InspectionDraft("其他范围")
            assertEquals(InspectionDraftSave.SAVED, drafts.save(other, different))
            assertEquals(InspectionDraftLoad.Stored(different), drafts.load(other))
            assertEquals(InspectionDraftLoad.Stored(instruction), drafts.load(key))
        }
    }

    @Test fun unreadableFormatWrongKeyAndTruncationAreNotDefaults() {
        val dir = File(tmp.root, "drafts")
        val drafts = InspectionDraftStore(dir)
        val other = key.copy(profileId = "other")
        assertEquals(InspectionDraftSave.SAVED, drafts.save(key, instruction))
        val original = dir.listFiles()!!.single()
        assertEquals(InspectionDraftSave.SAVED, drafts.save(other, instruction))
        val foreign = dir.listFiles()!!.first { it != original }
        foreign.writeBytes(original.readBytes())
        assertEquals(InspectionDraftLoad.Unavailable, drafts.load(other))
        assertEquals(InspectionDraftSave.UNAVAILABLE, drafts.save(other, instruction))
        original.writeBytes(original.readBytes().dropLast(3).toByteArray())
        assertEquals(InspectionDraftLoad.Unavailable, drafts.load(key))
        assertEquals(InspectionDraftSave.UNAVAILABLE, drafts.save(key, instruction))
    }

    @Test fun refusesSymlinksAndUnsafeInput() {
        val external = tmp.newFolder("external")
        val link = File(tmp.root, "link")
        Files.createSymbolicLink(link.toPath(), external.toPath())
        assertEquals(InspectionDraftLoad.Unavailable, InspectionDraftStore(link).load(key))
        assertEquals(InspectionDraftSave.UNAVAILABLE, InspectionDraftStore(link).save(key, instruction))
        val dir = File(tmp.root, "drafts")
        val local = InspectionDraftStore(dir)
        assertEquals(InspectionDraftSave.SAVED, local.save(key, instruction))
        val entry = dir.listFiles()!!.single()
        val foreign = File(external, "foreign").apply { writeBytes(entry.readBytes()) }
        Files.delete(entry.toPath())
        Files.createSymbolicLink(entry.toPath(), foreign.toPath())
        assertEquals(InspectionDraftLoad.Unavailable, local.load(key))
        assertEquals(InspectionDraftSave.UNAVAILABLE, local.save(key, instruction))
        for (invalid in listOf("/root", "/opt/agclio/projects", "/opt/agclio/projects-other/r",
            "/opt/agclio/projects/a/../b", "/opt/agclio/projects/a//b", "/opt/agclio/projects/a/",
            "/opt/agclio/projects/a\u0000b")) {
            assertThrows(IllegalArgumentException::class.java) { key.copy(guestProjectRoot = invalid) }
        }
        assertThrows(IllegalArgumentException::class.java) { InspectionDraft("a".repeat(4097)) }
    }
}
