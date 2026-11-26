package ai.antigem.data.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files

class BridgeBinarySyncTest {

    @Test
    fun skipsOverwriteWhenSha256Matches() {
        val dir = Files.createTempDirectory("antigem-bridge-sync").toFile()
        try {
            val target = File(dir, "agy_ide_bridge")
            val payload = "bridge-v2.0.2-authoritative".toByteArray()
            val expectedSha = LocalServerManager.computeSha256(payload.inputStream())

            assertTrue(
                LocalServerManager.syncFileIfDifferent(target, expectedSha, executable = true) {
                    payload.inputStream()
                }
            )
            assertTrue(target.isFile)
            assertTrue(target.canExecute())
            assertEquals("bridge-v2.0.2-authoritative", target.readText())
            val firstMtime = target.lastModified()

            var streamOpened = false
            assertFalse(
                LocalServerManager.syncFileIfDifferent(target, expectedSha, executable = true) {
                    streamOpened = true
                    payload.inputStream()
                }
            )
            assertFalse("Stream must not be opened when SHA-256 already matches", streamOpened)
            assertEquals(firstMtime, target.lastModified())
            assertEquals(listOf("agy_ide_bridge"), dir.list()?.toList())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun replacesStaleBridgeAtomicallyAndPreservesExistingOnFailures() {
        val dir = Files.createTempDirectory("antigem-bridge-replace").toFile()
        try {
            val target = File(dir, "agy_ide_bridge").apply { writeText("old-zip-bridge") }
            val newPayload = "new-apk-bridge-with-antigem-relocate-debs/1".toByteArray()
            val newSha = LocalServerManager.computeSha256(newPayload.inputStream())

            assertTrue(
                LocalServerManager.syncFileIfDifferent(target, newSha, executable = true) {
                    newPayload.inputStream()
                }
            )
            assertTrue(target.canExecute())
            assertEquals("new-apk-bridge-with-antigem-relocate-debs/1", target.readText())
            assertEquals(listOf("agy_ide_bridge"), dir.list()?.toList())

            // Case 1: SHA-256 mismatch aborts without touching existing binary or leaving temp files
            var hashMismatchFailed = false
            try {
                LocalServerManager.atomicReplaceFromStream(
                    targetFile = target,
                    expectedSha256 = "f".repeat(64),
                    executable = true
                ) { "corrupted-stream".byteInputStream() }
            } catch (_: IOException) {
                hashMismatchFailed = true
            }
            assertTrue("Expected SHA-256 mismatch to throw IOException", hashMismatchFailed)
            assertEquals("new-apk-bridge-with-antigem-relocate-debs/1", target.readText())
            assertEquals(listOf("agy_ide_bridge"), dir.list()?.toList())

            // Case 2: Mid-stream IO error aborts without touching existing binary or leaving temp files
            var streamFailed = false
            try {
                LocalServerManager.atomicReplaceFromStream(
                    targetFile = target,
                    expectedSha256 = newSha,
                    executable = true
                ) {
                    object : InputStream() {
                        private var count = 0
                        override fun read(): Int {
                            if (count++ < 4) return 'x'.code
                            throw IOException("simulated read failure")
                        }
                    }
                }
            } catch (_: IOException) {
                streamFailed = true
            }
            assertTrue("Expected stream failure to throw IOException", streamFailed)
            assertEquals("new-apk-bridge-with-antigem-relocate-debs/1", target.readText())
            assertEquals(listOf("agy_ide_bridge"), dir.list()?.toList())
        } finally {
            dir.deleteRecursively()
        }
    }
}
