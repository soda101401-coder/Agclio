package ai.antigem.data.local

import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

class LinuxImageRangeTest {
    @Test fun verifiedCacheAndCompletePartialAvoidNetwork() = runBlocking {
        val directory = Files.createTempDirectory("agclio-image-cache").toFile()
        try {
            val bytes = "verified layer".toByteArray()
            val expected = "sha256:" + MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it.toInt() and 255) }
            val file = File(directory, "layer.blob")
            file.writeBytes(bytes)
            var progress = 0
            // Invalid URL makes any accidental network request fail immediately.
            LinuxEnvironmentManager.downloadVerified("not-a-url", null, expected, bytes.size.toLong(), file) { progress = it }
            assertEquals(100, progress)
            assertArrayEquals(bytes, file.readBytes())
            val partial = File(directory, file.name + ".partial")
            assertTrue(file.renameTo(partial))
            LinuxEnvironmentManager.downloadVerified("not-a-url", null, expected, bytes.size.toLong(), file) {}
            assertArrayEquals(bytes, file.readBytes())
            assertFalse(partial.exists())
        } finally { directory.deleteRecursively() }
    }

    @Test fun onlyExactRemainingRangeAccepted() {
        assertTrue(LinuxEnvironmentManager.validRange("bytes 5-9/10", 5, 10))
        assertFalse(LinuxEnvironmentManager.validRange("bytes 0-9/10", 5, 10))
        assertFalse(LinuxEnvironmentManager.validRange("bytes 5-8/10", 5, 10))
        assertFalse(LinuxEnvironmentManager.validRange("bytes 5-9/11", 5, 10))
        assertFalse(LinuxEnvironmentManager.validRange(null, 5, 10))
        assertFalse(LinuxEnvironmentManager.validRange("bytes 0-9/10", 0, 10))
    }
}
