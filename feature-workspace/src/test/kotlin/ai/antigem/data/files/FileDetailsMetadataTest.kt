package ai.antigem.data.files

import ai.antigem.ui.components.extractFileDetails
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FileDetailsMetadataTest {
    @Test fun unavailableFileDoesNotLookLikeAnEmptyFile() {
        val dir = Files.createTempDirectory("file-details-").toFile()
        try {
            val missing = extractFileDetails(dir.resolve("missing.md").path)
            assertNull(missing.sizeBytes)
            assertNull(missing.lastModified)
            assertEquals("missing.md", missing.name)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun realEmptyFileKeepsItsZeroByteSize() {
        val file = Files.createTempFile("file-details-", ".txt").toFile()
        try {
            assertEquals(0L, extractFileDetails(file.path).sizeBytes)
        } finally {
            file.delete()
        }
    }
}
