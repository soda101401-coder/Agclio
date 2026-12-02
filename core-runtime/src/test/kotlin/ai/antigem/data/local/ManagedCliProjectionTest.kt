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

    @Test fun singleExecutableRepairsSameSizeAndTimestampModification() {
        val source = File(temp.root, "opencode").apply {
            writeText("original")
            assertTrue(setExecutable(true))
        }
        val root = temp.newFolder("guest")
        val target = File(root, "opt/agclio/kernel-cli/opencode/v1/opencode")
        ManagedCliProjection.materialize(root, source, target, fresh = false)
        target.writeText("modified")
        assertTrue(target.setLastModified(source.lastModified()))
        assertEquals(source.length(), target.length())
        ManagedCliProjection.materialize(root, source, target, fresh = false)
        assertEquals("original", target.readText())
    }

    @Test fun privateBundlePreservesRelativeLinksAndReusesVersion() {
        val source = temp.newFolder("release")
        val executable = File(source, "bin/node").apply {
            parentFile!!.mkdirs()
            writeText("original")
            assertTrue(setExecutable(true))
        }
        File(source, ".agclio-source-sha256").writeText("a".repeat(64) + "\n")
        val lib = File(source, "lib").apply { mkdirs() }
        File(lib, "npm.js").writeText("npm")
        Files.createSymbolicLink(File(source, "bin/npm").toPath(), File("../lib/npm.js").toPath())
        val root = temp.newFolder("guest")
        val target = File(root, "opt/agclio/node/v1")
        ManagedCliProjection.materializeRelease(root, source, target, "bin/node")
        assertTrue(File(target, "bin/node").canExecute())
        assertTrue(Files.isSymbolicLink(File(target, "bin/npm").toPath()))
        assertEquals("npm", File(target, "bin/npm").readText())
        assertFalse(Files.isSameFile(executable.toPath(), File(target, "bin/node").toPath()))
        File(target, "bin/node").writeText("private")
        ManagedCliProjection.materializeRelease(root, source, target, "bin/node")
        assertEquals("private", File(target, "bin/node").readText())
        assertEquals("original", executable.readText())
    }

    @Test fun unsafeBundleLinkIsRejectedWithoutPublishingPartialRelease() {
        val source = temp.newFolder("release")
        File(source, ".agclio-source-sha256").writeText("b".repeat(64))
        File(source, "tool").apply { writeText("tool"); assertTrue(setExecutable(true)) }
        Files.createSymbolicLink(File(source, "escape").toPath(), File("../outside").toPath())
        val root = temp.newFolder("guest")
        val target = File(root, "opt/agclio/tool/v1")
        assertTrue(runCatching { ManagedCliProjection.materializeRelease(root, source, target, "tool") }.isFailure)
        assertFalse(target.exists())
        assertTrue(target.parentFile!!.listFiles()!!.isEmpty())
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
