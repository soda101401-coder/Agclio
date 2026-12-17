package ai.antigem.data.local

import java.nio.file.Files
import java.nio.file.Path
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DshPackageTest {
    @get:Rule val root = TemporaryFolder()

    @Test fun oldSelectionIsRejectedThroughAliasAndPinnedPathUntilReinstalled() {
        val home = root.newFolder("root")
        val bin = home.resolve(".local/bin").also { it.mkdirs() }
        val alias = bin.resolve("dsh").toPath()
        val retired = "/root/.local/share/agclio/cli/dsh/0.3.0-rc.2-agclio-exdev1/gen/package/bin/dsh"
        val official = retired.replace("0.3.0-rc.2-agclio-exdev1", "0.3.0-rc.2")
        for (guest in listOf(retired, official)) {
            val file = root.root.resolve(guest.removePrefix("/"))
            checkNotNull(file.parentFile).mkdirs()
            file.createNewFile()
        }
        Files.createSymbolicLink(alias, Path.of(retired))
        assertTrue(isRetiredDshPackage(root.root, "/root/.local/bin/dsh"))
        assertTrue(isRetiredDshPackage(root.root, retired))
        Files.delete(alias)
        Files.createSymbolicLink(alias, Path.of(official))
        assertFalse(isRetiredDshPackage(root.root, "/root/.local/bin/dsh"))
        assertTrue(isRetiredDshPackage(root.root, retired))
    }

    @Test fun localVersionIsNotEvidenceOfModificationButMarkerIs() {
        val pkg = root.newFolder("local-a3160e0bec", "gen", "package")
        val binary = pkg.resolve("bin/dsh")
        checkNotNull(binary.parentFile).mkdirs()
        binary.createNewFile()
        assertFalse(isRetiredDshPackage(binary))
        pkg.resolve(".agclio-dsh-exdev-preview").createNewFile()
        assertTrue(isRetiredDshPackage(binary))
    }
}
