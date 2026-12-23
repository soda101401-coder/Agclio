package ai.antigem.data.files

import ai.antigem.ui.components.extractFileDetails
import java.net.URI
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FilesModuleTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun extractFileDetails_parsesMarkdownAndCodePaths() {
        val md = extractFileDetails("file:///tmp/nonexistent/README.md#L10")
        assertEquals("README.md", md.name)
        assertEquals("/tmp/nonexistent/README.md", md.fullPath)
        assertEquals("md", md.extension)
        assertTrue(md.isMarkdown)
        assertFalse(md.exists)

        val kt = extractFileDetails("/tmp/nonexistent/Main.kt")
        assertEquals("Main.kt", kt.name)
        assertEquals("kt", kt.extension)
        assertFalse(kt.isMarkdown)
    }

    @Test
    fun fileUriFragmentDoesNotChangeTheFileOnDisk() {
        val file = temp.newFile("heading#literal%23.md")
        val fromUri = extractFileDetails(file.toURI().toASCIIString() + "#L10")
        val fromPath = extractFileDetails(file.absolutePath)
        assertEquals(file.name, fromUri.name)
        assertEquals(file.absolutePath, fromUri.fullPath)
        assertEquals(fromPath, fromUri)
        assertTrue(fromUri.exists)
        val nonLocal = URI("file", "remote.invalid", file.absolutePath, null, "L10").toASCIIString()
        val remote = extractFileDetails(nonLocal)
        assertEquals(nonLocal, remote.fullPath)
        assertFalse(remote.exists)
    }

    @Test
    fun filesModule_exposesCoreFileServices() {
        assertNotNull(FileOpener)
        assertNotNull(AgclioFileProvider::class.java)
    }
}
