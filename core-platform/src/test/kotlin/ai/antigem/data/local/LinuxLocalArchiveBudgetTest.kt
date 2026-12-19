package ai.antigem.data.local

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LinuxLocalArchiveBudgetTest {
    @Test fun readsExactLimitAndCleanEof() = runBlocking {
        val expected = byteArrayOf(1, 2, 3, 4)
        val bounded = boundedLocalArchive(ByteArrayInputStream(expected), 4)
        assertArrayEquals(expected, bounded.readAllBytes())
        assertEquals(-1, bounded.read())
    }

    @Test fun skippedTarPayloadConsumesTheBudget() = runBlocking {
        val bounded = boundedLocalArchive(ByteArrayInputStream(ByteArray(12)), 10)
        assertEquals(8, bounded.skip(8))
        val result = runCatching { bounded.readAllBytes() }
        assertTrue(result.exceptionOrNull() is IllegalArgumentException)
    }

    @Test fun separateZipEntriesShareTheBudget() = runBlocking {
        val archive = ByteArrayOutputStream().also { bytes ->
            ZipOutputStream(bytes).use { zip ->
                listOf("notice.txt", "rootfs.tar").forEach { name ->
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(ByteArray(4))
                    zip.closeEntry()
                }
            }
        }.toByteArray()
        ZipInputStream(ByteArrayInputStream(archive)).use { zip ->
            val bounded = boundedLocalArchive(zip, 7)
            assertEquals("notice.txt", zip.nextEntry.name)
            assertEquals(4, bounded.readAllBytes().size)
            assertEquals("rootfs.tar", zip.nextEntry.name)
            assertTrue(runCatching { bounded.readAllBytes() }.exceptionOrNull() is IllegalArgumentException)
        }
    }

    @Test fun cancellationStopsBeforeAnotherRead() = runBlocking {
        val job = Job()
        val bounded = withContext(job) {
            boundedLocalArchive(ByteArrayInputStream(ByteArray(4)), 4)
        }
        job.cancel()
        assertTrue(runCatching { bounded.read() }.exceptionOrNull() is CancellationException)
    }
}
