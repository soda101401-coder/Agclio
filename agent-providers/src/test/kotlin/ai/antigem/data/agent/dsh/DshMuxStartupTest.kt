package ai.antigem.data.agent.dsh

import ai.antigem.protocol.dsh.DshProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class DshMuxStartupTest {
    @Test
    fun initialTimeoutAbortsTheUnownedSocket() = runBlocking {
        val host = TestHost()
        val mux = DshMuxClient(host::open, this)
        try {
            val failure = runCatching { mux.awaitInitialReady(timeoutMs = 25) }.exceptionOrNull()
            assertTrue(failure is TimeoutCancellationException)
            assertEquals(DshMuxClient.ConnectionState.CLOSED, mux.state.value)
            assertTrue(host.socket.aborted)
            mux.reconnectNow()
            assertEquals(1, host.opens)
        } finally {
            mux.close()
        }
    }

    @Test
    fun cancelingInitialHandshakeCancelsItsScheduledRetry() = runBlocking {
        val host = TestHost()
        val mux = DshMuxClient(host::open, this)
        try {
            val ready = async(start = CoroutineStart.UNDISPATCHED) { mux.awaitInitialReady() }
            host.failUpgrade()
            ready.cancelAndJoin()
            // The first automatic retry is scheduled at 500ms.
            delay(700)
            assertEquals(1, host.opens)
            assertEquals(DshMuxClient.ConnectionState.CLOSED, mux.state.value)
        } finally {
            mux.close()
        }
    }

    @Test
    fun successfulHandshakeKeepsTheSameSocketAvailableForStreams() = runBlocking {
        val host = TestHost()
        val mux = DshMuxClient(host::open, this)
        try {
            val ready = async(start = CoroutineStart.UNDISPATCHED) { mux.awaitInitialReady() }
            host.finishHandshake()
            val generation = ready.await()
            mux.reconnectNow()
            assertSame(generation, mux.generation.value)
            assertEquals(1, host.opens)
            assertFalse(host.socket.aborted)
            mux.openStream("session/follow").cancel()
            assertTrue(host.socket.sent.any { it.contains("session/follow") })
        } finally {
            mux.close()
        }
    }

    @Test
    fun stopAbortsCandidateHandshakeBeforeItCanReattach() = runBlocking {
        val transitions = DshConnectionTransitions()
        val beforeStop = transitions.generation
        val host = TestHost()
        val mux = DshMuxClient(host::open, this)
        val cleanup = mux::abortInitialHandshake
        var published = false
        val candidate = async(start = CoroutineStart.UNDISPATCHED) {
            transitions.connect(beforeStop) {
                assertTrue(transitions.track(beforeStop, cleanup))
                runCatching {
                    mux.awaitInitialReady()
                    transitions.transition(beforeStop) { published = true }
                }
            }
        }

        withTimeout(1_000) { transitions.stop {} }
        candidate.await()
        assertTrue(host.socket.aborted)
        assertFalse(published)
        assertNull(transitions.transition(beforeStop) { true })
        assertEquals(DshMuxClient.ConnectionState.CLOSED, mux.state.value)
        mux.reconnectNow()
        assertEquals(1, host.opens)
    }

    @Test
    fun stopAndNewStartDoNotWaitForOldAuthentication() = runBlocking {
        val transitions = DshConnectionTransitions()
        val beforeStop = transitions.generation
        val stalledAuthentication = CompletableDeferred<Unit>()
        val old = async(start = CoroutineStart.UNDISPATCHED) {
            transitions.connect(beforeStop) {
                stalledAuthentication.await()
                transitions.transition(beforeStop) { "old-mux" }
                transitions.isCurrent(beforeStop)
            }
        }
        try {
            withTimeout(1_000) {
                transitions.stop {}
                val fresh = transitions.generation
                assertEquals("new-mux", transitions.connect(fresh) {
                    checkNotNull(transitions.transition(fresh) { "new-mux" })
                })
            }
        } finally {
            stalledAuthentication.complete(Unit)
        }
        assertEquals(false, old.await())
    }

    private class TestHost {
        private lateinit var listener: WebSocketListener
        var opens = 0
            private set
        lateinit var socket: TestSocket
            private set

        fun open(listener: WebSocketListener): WebSocket {
            this.listener = listener
            opens++
            return TestSocket().also { socket = it }
        }

        fun failUpgrade() = listener.onFailure(socket, IOException("test link loss"), null)

        fun finishHandshake() {
            listener.onOpen(socket, Response.Builder().request(socket.request())
                .protocol(Protocol.HTTP_1_1).code(101).message("Switching Protocols").build())
            val eventsId = DshProtocol.json.parseToJsonElement(socket.sent.single()).jsonObject
                .getValue("streamId").jsonPrimitive.content
            listener.onMessage(socket, """{"type":"item","streamId":"$eventsId","value":{"type":"ready","clientId":"test-client","host":{"home":"/root"}}}""")
        }
    }

    private class TestSocket : WebSocket {
        var aborted = false
            private set
        val sent = ArrayList<String>()

        override fun request(): Request = Request.Builder().url("http://127.0.0.1/").build()
        override fun queueSize(): Long = 0
        override fun send(text: String): Boolean = sent.add(text)
        override fun send(bytes: ByteString): Boolean = true
        override fun close(code: Int, reason: String?): Boolean = true
        override fun cancel() { aborted = true }
    }
}
