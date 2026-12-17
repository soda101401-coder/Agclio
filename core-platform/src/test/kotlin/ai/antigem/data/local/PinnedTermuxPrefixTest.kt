package ai.antigem.data.local

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PinnedTermuxPrefixTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun retainsJavaNamesAndOnlyChangesDataPathsAtTheSameSize() {
        val file = fixture(
            "file",
            "com.termux.api /data/data/com.termux/files/usr /data/user/0/ai.antigem/files/home"
        )
        val size = file.length()
        PinnedTermuxPrefix.relocate(file)
        assertEquals(size, file.length())
        assertEquals(
            "com.termux.api /data/data/ai.antigcn/files/usr /data/user/0/ai.antigcn/files/home",
            file.readText()
        )
    }

    @Test
    fun detectsPathsCrossingTheReadBoundary() {
        val pad = "a".repeat(256 * 1024 - 7)
        val file = fixture("file", "$pad/com.termux/files/usr")
        PinnedTermuxPrefix.relocate(file)
        assertEquals("$pad/ai.antigcn/files/usr", file.readText())
    }

    @Test
    fun leavesPackedFilesAndOtherNamesUnchanged() {
        val original = "/data/data/com.termux/files/usr /com.termux.extension/foo token com.termux"
        val archive = fixture("payload.zip", original)
        PinnedTermuxPrefix.relocate(archive)
        assertEquals(original, archive.readText())
        val ordinary = fixture("payload", "/com.termux.extension/foo token com.termux")
        PinnedTermuxPrefix.relocate(ordinary)
        assertEquals("/com.termux.extension/foo token com.termux", ordinary.readText())
    }

    @Test
    fun handlesAnExactFitAndLeavesShortFilesUnchanged() {
        val shortest = fixture("exact-fit", "/com.termux/")
        PinnedTermuxPrefix.relocate(shortest)
        assertEquals("/ai.antigcn/", shortest.readText())

        val missingSlash = fixture("under-minimum", "/ai.antigem")
        PinnedTermuxPrefix.relocate(missingSlash)
        assertEquals("/ai.antigem", missingSlash.readText())
    }

    private fun fixture(name: String, content: String): File =
        temp.newFile(name).also { it.writeText(content) }
}
