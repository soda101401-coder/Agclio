package ai.antigem.data.local

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import kotlinx.coroutines.runBlocking

class RuntimeHostPtyHistoryTest {
    @Test fun rawBytesAndOffsets() {
        val history = RuntimeHostPtyHistory(16)
        val a = byteArrayOf(27, 91, 0, -1, -30)
        val b = byteArrayOf(-126, -84, 10)
        history.append(a, a.size)
        history.append(b, b.size)
        val first = history.read(0, 5)
        assertArrayEquals(a, first.bytes)
        assertEquals(5L, first.next)
        assertArrayEquals(b, history.read(first.next).bytes)
    }

    @Test fun gapDoesNotPretendToRestoreAnsiState() {
        val history = RuntimeHostPtyHistory(4)
        history.append(byteArrayOf(1, 2, 3, 4, 5, 6), 6)
        val lost = history.read(0)
        assertTrue(lost.gap)
        assertEquals(2L, lost.start)
        assertEquals(6L, lost.next)
        assertArrayEquals(byteArrayOf(), lost.bytes)
        assertArrayEquals(byteArrayOf(3, 4, 5, 6), history.read(2).bytes)
        history.append(byteArrayOf(7, 8), 2)
        assertArrayEquals(byteArrayOf(7, 8), history.read(lost.next).bytes)
    }

    @Test fun exitedSupervisorDrainsTailWithoutWaitingForPipeEof() = runBlocking {
        val bytes = byteArrayOf(27, 91, 49, 109)
        val source = ByteArrayInputStream(bytes)
        val retainedPipe = object : InputStream() {
            override fun available() = source.available()
            override fun read(): Int {
                check(source.available() > 0) { "Reader must not wait for inherited pipe EOF" }
                return source.read()
            }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                check(source.available() > 0)
                return source.read(b, off, len)
            }
        }
        val process = object : Process() {
            override fun getInputStream() = retainedPipe
            override fun getOutputStream() = ByteArrayOutputStream()
            override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
            override fun waitFor() = 23
            override fun exitValue() = 23
            override fun destroy() = Unit
        }
        val history = RuntimeHostPtyHistory(16)
        drainRuntimePtyOutput(process, history)
        assertArrayEquals(bytes, history.read(0).bytes)
    }

    @Test fun boundedInputRejectsOverload() {
        val pty = RuntimeHostPty()
        repeat(32) { pty.write(byteArrayOf(3)) }
        assertTrue(runCatching { pty.write(byteArrayOf(4)) }.isFailure)
        pty.finish()
        assertTrue(runCatching { pty.resize(24, 80) }.isFailure)
    }
}
