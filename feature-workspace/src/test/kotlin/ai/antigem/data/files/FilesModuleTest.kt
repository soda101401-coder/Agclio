package ai.antigem.data.files

import ai.antigem.data.file.FileToolExecutor
import ai.antigem.ui.components.extractFileDetails
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FilesModuleTest {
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
    fun filesModule_exposesCoreFileServices() {
        assertNotNull(FileOpener)
        assertNotNull(FileToolExecutor)
        assertNotNull(AntiGemFileProvider::class.java)
    }
}
