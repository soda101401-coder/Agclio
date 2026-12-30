package com.agclio.data.session

import okhttp3.Request
import okhttp3.WebSocket
import okio.ByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import okhttp3.Protocol
import okhttp3.Response
import org.junit.Test

class SessionStreamIntegrityTest {
    private val key = SessionKey(profile = "default", provider = ProviderId.CODEX, conversationId = "conv-1")
    private fun snapshot(rev: Long, text: String) = SessionSnapshot(
        key = key, bridgeEpoch = 1L, revision = rev,
        messages = listOf(SessionMessage(id = "m1", role = "assistant", text = text)),
    )

    @Test
    fun seededReconnectReplaysAdjacentFramesAndKeepsNewUserInput() {
        val base = snapshot(rev = 3, text = "answer")
        val stream = SessionStream(key, base)
        val ws = FakeWebSocket()
        stream.attach(ws)
        fun event(revision: Long, delta: SessionDelta) = stream.listener.onMessage(ws,
            SessionRuntimeJson.encodeToString(WsServerFrame.serializer(), WsServerFrame.Delta(
                SessionEventEnvelope(key = key, bridgeEpoch = 1L, revision = revision, tsMs = revision, delta = delta))))
        event(4, SessionDelta.ThoughtAppend(messageId = "m1", delta = "first"))
        event(5, SessionDelta.ThoughtAppend(messageId = "m1", delta = " second"))
        event(6, SessionDelta.MessageUpsert(SessionMessage(id = "u2", role = "user", text = "my input")))
        assertEquals(6L, stream.snapshot.value?.revision)
        assertEquals("first second", stream.snapshot.value?.messages?.first()?.thought)
        assertEquals("my input", stream.snapshot.value?.messages?.last()?.text)
        stream.close()
    }

    @Test
    fun replayGapBeforeSubscriberIsNotLostAndReconnectRetainsKnownTranscript() {
        val stream = SessionStream(key, snapshot(rev = 3, text = "known"))
        val ws = FakeWebSocket()
        stream.attach(ws)
        stream.listener.onMessage(ws, SessionRuntimeJson.encodeToString(WsServerFrame.serializer(), WsServerFrame.Delta(
            SessionEventEnvelope(key = key, bridgeEpoch = 1, revision = 5, tsMs = 5,
                delta = SessionDelta.MessageAppend(messageId = "m1", role = "assistant", delta = "gap")))))
        assertEquals(listOf(key), stream.resyncRequests.replayCache)
        stream.reconnectForResync()
        assertTrue(stream.disconnect.value?.retryable == true)
        assertTrue(stream.disconnect.value?.requiresFullSnapshot == true)
        assertEquals("known", stream.snapshot.value?.messages?.first()?.text)
    }

    @Test
    fun emptyReplayRequiresExactSynchronizationReceiptNotSocketOpenOrBarePong() {
        val base = snapshot(rev = 3, text = "known")
        val stream = SessionStream(key, base)
        val ws = FakeWebSocket()
        stream.attach(ws)
        stream.listener.onOpen(ws, Response.Builder().request(ws.request()).protocol(Protocol.HTTP_1_1)
            .code(101).message("Switching Protocols").build())
        fun frame(value: WsServerFrame) = stream.listener.onMessage(ws,
            SessionRuntimeJson.encodeToString(WsServerFrame.serializer(), value))
        assertTrue(stream.connected.value)
        assertFalse(stream.observationLive.value)
        frame(WsServerFrame.Pong(1))
        assertFalse(stream.observationLive.value)
        frame(WsServerFrame.Pong(2, SessionSyncReceipt(key.copy(conversationId = "other"), 1, 3)))
        assertFalse(stream.observationLive.value)
        frame(WsServerFrame.Pong(3, SessionSyncReceipt(key, 1, 3)))
        assertTrue(stream.observationLive.value)
        stream.listener.onClosed(ws, 1001, "closed")
        assertFalse(stream.observationLive.value)
        assertEquals(base, stream.snapshot.value)
    }

    @Test
    fun staleReplayReceiptCannotMakePreviousRevisionLive() {
        val stream = SessionStream(key, snapshot(rev = 3, text = "known"))
        val ws = FakeWebSocket()
        stream.attach(ws)
        stream.listener.onMessage(ws, SessionRuntimeJson.encodeToString(WsServerFrame.serializer(),
            WsServerFrame.Pong(1, SessionSyncReceipt(key, 2, 3))))
        assertFalse(stream.observationLive.value)
        assertEquals(listOf(key), stream.resyncRequests.replayCache)
        stream.close()
    }

    private class FakeWebSocket : WebSocket {
        val closedCodes = mutableListOf<Int>()
        override fun request(): Request = Request.Builder().url("http://127.0.0.1/ws").build()
        override fun queueSize(): Long = 0L
        override fun send(text: String): Boolean = true
        override fun send(bytes: ByteString): Boolean = true
        override fun close(code: Int, reason: String?): Boolean {
            closedCodes += code
            return true
        }
        override fun cancel() = Unit
    }
}
