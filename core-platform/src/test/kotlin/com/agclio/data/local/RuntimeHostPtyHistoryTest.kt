package com.agclio.data.local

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

    @Test fun growthPreservesOffsetsAndWraparound() {
        val history = RuntimeHostPtyHistory(16 * 1024)
        assertArrayEquals(byteArrayOf(), history.read(0).bytes)
        val first = ByteArray(3000) { (it % 127).toByte() }
        val second = ByteArray(5000) { ((it + 3) % 127).toByte() }
        val third = ByteArray(12000) { ((it + 7) % 127).toByte() }
        history.append(first, first.size)
        history.append(second, second.size)
        assertArrayEquals(first + second, history.read(0).bytes)
        history.append(third, third.size)
        val all = first + second + third
        val offset = all.size - 16 * 1024
        assertTrue(history.read(0).gap)
        assertArrayEquals(all.copyOfRange(offset, all.size), history.read(offset.toLong()).bytes)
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
        assertTrue(drainRuntimePtyOutput(process, history))
        assertArrayEquals(bytes, history.read(0).bytes)
    }

    @Test fun postExitDrainCannotBeKeptAliveByInheritedWriter() = runBlocking {
        val source = object : InputStream() {
            override fun available() = 8192
            override fun read() = 65
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                b.fill(65, off, off + len)
                return len
            }
        }
        val process = object : Process() {
            override fun getInputStream() = source
            override fun getOutputStream() = ByteArrayOutputStream()
            override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
            override fun waitFor() = 0
            override fun exitValue() = 0
            override fun destroy() = Unit
        }
        val history = RuntimeHostPtyHistory(8192)
        assertFalse(drainRuntimePtyOutput(process, history, RuntimePostExitDrain(maxBytes = 8192)))
        assertEquals(8192L, history.read(0).end)
    }

    private fun closedOutputProcess(alive: Boolean, failInRead: Boolean, message: String = "Stream closed"): Process {
        val input = object : InputStream() {
            override fun available(): Int = if (failInRead) 1 else throw java.io.IOException(message)
            override fun read(): Int = throw java.io.IOException(message)
        }
        return object : Process() {
            override fun getInputStream() = input
            override fun getOutputStream() = ByteArrayOutputStream()
            override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
            override fun waitFor() = 139
            override fun exitValue() = if (alive) throw IllegalThreadStateException() else 139
            override fun destroy() = Unit
            override fun isAlive() = alive
        }
    }

    @Test fun exitedClosedPipeReportsIncompleteOutputInsteadOfThrowing() = runBlocking {
        for (failInRead in listOf(false, true)) {
            val process = closedOutputProcess(false, failInRead)
            assertFalse(drainRuntimePtyOutput(process, RuntimeHostPtyHistory()))
            assertEquals(139, process.exitValue())
        }
    }

    @Test fun activeClosedPipeAndOtherIoErrorsStillFail() = runBlocking {
        for (process in listOf(closedOutputProcess(true, false), closedOutputProcess(true, true),
            closedOutputProcess(false, false, "permission denied"))) {
            assertTrue(runCatching { drainRuntimePtyOutput(process, RuntimeHostPtyHistory()) }.exceptionOrNull() is java.io.IOException)
        }
    }

    @Test fun handshakeTimerCannotCloseAfterSuccess() {
        val success = RuntimeHandshakeDeadline()
        assertTrue(success.complete()); assertFalse(success.expire()); assertFalse(success.timedOut())
        val timeout = RuntimeHandshakeDeadline()
        assertTrue(timeout.expire()); assertFalse(timeout.complete()); assertTrue(timeout.timedOut())
        repeat(100) {
            val deadline = RuntimeHandshakeDeadline()
            val gate = java.util.concurrent.CountDownLatch(1)
            val expired = java.util.concurrent.atomic.AtomicBoolean()
            val timer = Thread { gate.await(); expired.set(deadline.expire()) }
            timer.start(); gate.countDown()
            val completed = deadline.complete()
            timer.join()
            assertNotEquals(completed, expired.get())
            assertEquals(expired.get(), deadline.timedOut())
        }
    }

    @Test fun boundedInputRejectsOverload() {
        val pty = RuntimeHostPty()
        repeat(32) { pty.write(byteArrayOf(3)) }
        assertTrue(runCatching { pty.write(byteArrayOf(4)) }.isFailure)
        pty.finish()
        assertTrue(runCatching { pty.resize(24, 80) }.isFailure)
    }
}
