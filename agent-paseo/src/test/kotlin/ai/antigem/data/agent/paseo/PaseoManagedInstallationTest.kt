package ai.antigem.data.agent.paseo

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PaseoManagedInstallationTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun onlyVerifiedVersionedReleaseIsResolved() {
        val root = temp.newFolder()
        val release = File(root, "runtimes/0.17.0-beta.1").apply { mkdirs() }
        val cli = File(release, "node_modules/@getpaseo/cli/bin/paseo").apply {
            parentFile!!.mkdirs()
            writeText("fixture")
        }
        val current = File(root, "current")
        assertFalse(PaseoManagedInstallation.hasSelection(root))
        Files.createSymbolicLink(current.toPath(), release.toPath())
        assertTrue(PaseoManagedInstallation.hasSelection(root))
        assertNull(PaseoManagedInstallation.resolve(root))
        File(release, ".verified-install").createNewFile()
        assertEquals(cli.canonicalFile, PaseoManagedInstallation.resolve(root)?.cli?.canonicalFile)
        assertEquals("0.17.0-beta.1", PaseoManagedInstallation.resolve(root)?.version)
        val marker = File(release, ".verified-install")
        marker.delete()
        val outside = temp.newFile()
        Files.createSymbolicLink(marker.toPath(), outside.toPath())
        assertNull(PaseoManagedInstallation.resolve(root))
        Files.delete(current.toPath())
        Files.createSymbolicLink(current.toPath(), temp.newFolder().toPath())
        assertNull(PaseoManagedInstallation.resolve(root))
    }
}
