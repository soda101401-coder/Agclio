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

    @Test fun failureReleasesPreparationGate() {
        val path = File(temporary.root.canonicalFile, "debian.lock")
        assertTrue(runCatching { LinuxPreparationGate.withFile(path) { error("fixture") } }.isFailure)
        assertEquals("ready", LinuxPreparationGate.withFile(path) { "ready" })
    }
}
