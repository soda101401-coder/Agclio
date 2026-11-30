package ai.antigem.data.local

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption.*

class LinuxPreparationGateTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun nestedPreparationDoesNotReopenPosixLock() {
        val path = File(temporary.root.canonicalFile, "ubuntu.lock")
        assertEquals(23, LinuxPreparationGate.withFile(path) {
            LinuxPreparationGate.withFile(path) { 23 }
        })
        FileChannel.open(path.toPath(), READ, WRITE).use { channel ->
            assertNotNull(channel.tryLock()?.also { it.release() })
        }
    }

    @Test fun competingThreadWaitsForPreparationAndThenAcquires() {
        val path = File(temporary.root.canonicalFile, "shared.lock")
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        val queued = java.util.concurrent.CountDownLatch(1)
        try {
            val second = LinuxPreparationGate.withFile(path) {
                executor.submit<String> {
                    queued.countDown()
                    LinuxPreparationGate.withFile(path, 2000) { "ready" }
                }.also {
                    assertTrue(queued.await(1, java.util.concurrent.TimeUnit.SECONDS))
                    assertFalse(it.isDone)
                }
            }
            assertEquals("ready", second.get(3, java.util.concurrent.TimeUnit.SECONDS))
        } finally { executor.shutdownNow() }
    }

    @Test fun competingThreadCanTimeOutWithoutOpeningLockedInode() {
        val path = File(temporary.root.canonicalFile, "busy.lock")
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            LinuxPreparationGate.withFile(path) {
                val second = executor.submit<Boolean> {
                    runCatching { LinuxPreparationGate.withFile(path, 20) { error("unexpected entry") } }
                        .exceptionOrNull() is java.io.IOException
                }
                assertTrue(second.get(2, java.util.concurrent.TimeUnit.SECONDS))
            }
        } finally { executor.shutdownNow() }
    }

    @Test fun failureReleasesPreparationGate() {
        val path = File(temporary.root.canonicalFile, "debian.lock")
        assertTrue(runCatching { LinuxPreparationGate.withFile(path) { error("fixture") } }.isFailure)
        assertEquals("ready", LinuxPreparationGate.withFile(path) { "ready" })
    }
}
