package ai.antigem.data.local

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FixedTermuxFirstRunTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun firstLaunchCreatesAnEmptyPrivateHome() {
        val files = temporary.newFolder("files")
        val home = FixedTermuxArchive.prepareTerminalHome(files)
        assertEquals(File(files.canonicalFile, "home"), home)
        assertTrue(Files.isDirectory(home.toPath(), NOFOLLOW_LINKS))
        assertEquals(emptyList<String>(), home.list()!!.toList())
    }

    @Test fun launchPreservesAnExistingHome() {
        val files = temporary.newFolder("files")
        val home = File(files, "home").also { assertTrue(it.mkdir()) }
        File(home, ".bashrc").writeText("# user preferences")
        assertEquals(home.canonicalFile, FixedTermuxArchive.prepareTerminalHome(files))
        assertEquals("# user preferences", File(home, ".bashrc").readText())
    }

    @Test fun aRedirectedHomeIsNotAccepted() {
        val files = temporary.newFolder("files")
        val outside = temporary.newFolder("outside")
        Files.createSymbolicLink(File(files, "home").toPath(), outside.toPath())
        assertThrows(IllegalStateException::class.java) { FixedTermuxArchive.prepareTerminalHome(files) }
        assertEquals(emptyList<String>(), outside.list()!!.toList())
    }

    @Test fun appDirectoryAliasesDoNotMakeAnInstalledPrefixDisappear() {
        val files = temporary.newFolder("files")
        val alias = File(temporary.root, "app-files-alias")
        Files.createSymbolicLink(alias.toPath(), files.toPath())
        val prefix = File(files, "usr")
        val bash = File(prefix, "bin/bash")
        assertTrue(bash.parentFile!!.mkdirs())
        bash.writeText("test executable")
        assertTrue(bash.setExecutable(true))
        File(prefix, ".agclio-termux-pinned").writeText(
            "7e8668d2a3c3490d4feb1d61f6238be4cbe57cfa0cf4e3cc3cf0e0b027266886"
        )
        assertTrue(FixedTermuxArchive.installedIn(files))
        assertTrue(FixedTermuxArchive.installedIn(alias))
    }
}
