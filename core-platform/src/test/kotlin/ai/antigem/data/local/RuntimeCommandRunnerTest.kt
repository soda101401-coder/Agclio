package ai.antigem.data.local

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RuntimeCommandRunnerTest {
    private class Fixture(val data: String = "one\ntwo") {
        val registry = RuntimeExecutionRegistry()
        var code: Int? = null
        var onAvailable: (Int) -> Unit = {}
        var afterPoll: () -> Unit = {}
        var onRead: () -> Unit = {}
        var onWrite: () -> Unit = {}
        val lines = mutableListOf<String>()
        private val pipe = object : InputStream() {
            val input = ByteArrayInputStream(data.toByteArray())
            var polls = 0
            var closed = false
            override fun available(): Int {
                onAvailable(++polls)
                if (closed) throw IOException("Stream closed")
                return input.available().also { afterPoll() }
            }
            override fun read(): Int = error("unexpected single-byte read")
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                onRead()
                if (closed) throw IOException("Stream closed")
                return input.read(b, off, len)
            }
            override fun close() { closed = true }
        }
        private val sink = object : OutputStream() {
            override fun write(b: Int) {
                onWrite()
                if (pipe.closed) throw IOException("Stream closed")
            }
        }
        val handle = registry.start(null, "linux:test") {
            object : RuntimeStdioProcess {
                override val process = object : Process() {
                    override fun getInputStream(): InputStream = pipe
                    override fun getOutputStream(): OutputStream = sink
                    override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
                    override fun waitFor() = exitValue()
                    override fun exitValue() = code ?: throw IllegalThreadStateException()
                    override fun destroy() {
                        pipe.close()
                        code = 0 // A racing transport exit must not turn interrupted collection into success.
                    }
                }
                override fun terminateTree() = process.destroy()
            }
        }
        fun stop() = registry.cancelRuntime("linux:test") { _, e -> throw e }
        suspend fun run(stdin: ByteArray? = null, reply: ((String) -> ByteArray?)? = null,
                        receive: (String) -> Unit = { lines.add(it) }) =
            collectRuntimeCommand(handle, System.nanoTime(), 1, true, stdin, replyToLine = reply) { receive(it) }
    }

    @Test fun stopDuringAvailablePreservesPartialLine() = runBlocking {
        val f = Fixture()
        f.onAvailable = { if (it == 2) f.stop() }
        val result = f.run()
        assertEquals(143, result.exitCode)
        assertEquals("one\ntwo", result.output)
        assertEquals(listOf("one", "two"), f.lines)
    }

    @Test fun stopBeforeFinalPollDoesNotEscape() = runBlocking {
        val finalPoll = Fixture("")
        finalPoll.afterPoll = { finalPoll.stop() }
        assertEquals(143, finalPoll.run().exitCode)
    }

    @Test fun stopBetweenPollAndReadDoesNotEscape() = runBlocking {
        val read = Fixture()
        read.onRead = { read.stop() }
        assertEquals(143, read.run().exitCode)
    }

    @Test fun interruptedStdinIsNotSuccess() = runBlocking {
        val initial = Fixture()
        initial.onWrite = { initial.stop() }
        assertEquals(143, initial.run(stdin = byteArrayOf(1)).exitCode)
    }

    @Test fun interruptedRepliesPreserveTheRestOfTheChunk() = runBlocking {
        val f = Fixture("first\nsecond\nthird")
        f.onWrite = { f.stop() }
        var replies = 0
        val result = f.run(reply = { replies++; byteArrayOf(1) })
        assertEquals(143, result.exitCode)
        assertEquals(f.data, result.output)
        assertEquals(listOf("first", "second", "third"), f.lines)
        assertEquals(1, replies)
    }

    @Test fun unrelatedFailuresStillPropagate() = runBlocking {
        val closed = IOException("Stream closed")
        val f = Fixture()
        f.onAvailable = { throw closed }
        assertSame(closed, runCatching { f.run() }.exceptionOrNull())
        val other = IOException("unrelated")
        val g = Fixture()
        g.onRead = { g.stop(); throw other }
        assertSame(other, runCatching { g.run() }.exceptionOrNull())
        val h = Fixture()
        assertSame(closed, runCatching { h.run { h.stop(); throw closed } }.exceptionOrNull())
    }

    @Test fun cancellationWinsOverStop() {
        val f = Fixture()
        val failure = runCatching {
            runBlocking {
                f.onAvailable = { cancel(); f.stop() }
                f.run()
            }
        }.exceptionOrNull()
        assertTrue(failure is CancellationException)
    }

    @Test fun normalCompletionStillDrainsOutput() = runBlocking {
        val f = Fixture()
        f.code = 7
        val result = f.run()
        assertEquals(7, result.exitCode)
        assertEquals(f.data, result.output)
    }
}
