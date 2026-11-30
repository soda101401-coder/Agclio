package ai.antigem.data.agent.opencode

import ai.antigem.data.local.ExternalPtyEvent
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import okhttp3.WebSocket
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.Assert.*
import org.junit.Test

class OpenCodePtyAttachmentTest {
    private class Socket : WebSocket {
        var cancelled = false
        override fun request() = Request.Builder().url("http://127.0.0.1/").build()
        override fun queueSize() = 0L
        override fun send(text: String) = true
        override fun send(bytes: ByteString) = true
        override fun close(code: Int, reason: String?) = true
        override fun cancel() { cancelled = true }
    }
    private val running = OpenCodePtyInfo("pty_a", "shell", "/work", true, 42, null)

    @Test fun replayCursorUsesUtf16UnitsAndDetectsTruncation() {
        val units = "甲😀乙".length.toLong()
        assertEquals(4L, units)
        assertFalse(OpenCodePtyAttachment.replayTruncated(4, units))
        assertTrue(OpenCodePtyAttachment.replayTruncated(10, units))
        assertTrue(runCatching { OpenCodePtyAttachment.replayTruncated(3, units) }.isFailure)
    }

    @Test fun closeIsNotExitUnlessNativeInventoryConfirmsIt() = runBlocking {
        val socket = Socket()
        var reads = 0
        val events = mutableListOf<ExternalPtyEvent>()
        val transport = OpenCodePtyAttachment(
            inspect = { reads++; running },
            connect = { listener ->
                listener.onMessage(socket, "甲😀乙")
                listener.onMessage(socket, (byteArrayOf(0) + """{"cursor":4}""".toByteArray()).toByteString())
                listener.onClosed(socket, 1000, "")
                socket
            },
            resizeNative = { _, _ -> error("Unexpected resize") }
        )
        assertTrue(runCatching { transport.attach { events += it } }.isFailure)
        assertEquals(2, reads)
        assertEquals(2, events.size)
        assertEquals("甲😀乙", String((events[0] as ExternalPtyEvent.Output).bytes, Charsets.UTF_8))
        assertEquals(ExternalPtyEvent.Ready(false), events[1])
        assertTrue(socket.cancelled)
    }

    @Test fun confirmedExitedInstanceDoesNotOpenSocket() = runBlocking {
        val events = mutableListOf<ExternalPtyEvent>()
        val transport = OpenCodePtyAttachment(
            inspect = { running.copy(running = false, exitCode = 23) },
            connect = { error("Exited PTY must not connect") },
            resizeNative = { _, _ -> error("Unexpected resize") }
        )
        transport.attach { events += it }
        assertEquals(listOf(ExternalPtyEvent.Exited(23)), events)
    }
}
