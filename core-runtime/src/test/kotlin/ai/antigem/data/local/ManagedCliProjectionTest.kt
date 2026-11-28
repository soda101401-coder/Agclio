package ai.antigem.data.local

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ManagedCliProjectionTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun mutableHubCopyNeverChangesSharedRelease() {
        val source = File(temp.root, "shared/agy").apply {
            parentFile!!.mkdirs()
            writeText("verified payload")
            assertTrue(setExecutable(true))
        }
        val root = temp.newFolder("guest")
        val target = File(root, "opt/agclio/managed-hub/agy/v1/agy")
        ManagedCliProjection.materialize(root, source, target, fresh = true)
        assertEquals(source.readText(), target.readText())
        assertFalse(Files.isSameFile(source.toPath(), target.toPath()))
        target.writeText("private patched bytes")
        assertEquals("verified payload", source.readText())
        ManagedCliProjection.materialize(root, source, target, fresh = true)
        assertEquals(source.readText(), target.readText())
    }

    @Test fun refusesRedirectedDestination() {
        val source = File(temp.root, "opencode").apply {
            writeText("verified payload")
            assertTrue(setExecutable(true))
        }
        val root = temp.newFolder("guest")
        val outside = temp.newFolder("outside")
        Files.createSymbolicLink(File(root, "opt").toPath(), outside.toPath())
        assertTrue(runCatching {
            ManagedCliProjection.materialize(root, source, File(root, "opt/opencode"), fresh = false)
        }.isFailure)
        assertFalse(File(outside, "opencode").exists())
    }
}
