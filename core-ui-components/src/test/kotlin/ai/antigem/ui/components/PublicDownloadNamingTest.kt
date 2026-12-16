package ai.antigem.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PublicDownloadNamingTest {
    @Test
    fun downloadsUseTheSystemRootWithoutChangingExplicitExports() {
        assertEquals("Download", publicDownloadRelativePath("Download", export = false))
        assertEquals("Download/Agclio/Exports", publicDownloadRelativePath("Download", export = true))
    }

    @Test
    fun stripsPathAndInvisibleOrInvalidFilenameCharacters() {
        assertEquals("例_子__.pdf", safePublicDownloadName("../dir\\例\u202e子\u0000?.pdf"))
        assertEquals("gitignore", safePublicDownloadName(".gitignore"))
        assertEquals("download", safePublicDownloadName("../.."))
    }

    @Test
    fun boundsUtf8BytesWithoutManglingUnicodeOrTheExtension() {
        val result = safePublicDownloadName("例".repeat(100) + "🐈".repeat(100) + ".markdown")
        assertTrue(result.startsWith("例"))
        assertTrue(result.endsWith(".markdown"))
        assertTrue(result.toByteArray().size <= 180)
        assertTrue(!result.contains('�'))
    }
}
