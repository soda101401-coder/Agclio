package com.agclio.data.session

import org.junit.Test
import org.junit.Assert.*
import okhttp3.Request
import okhttp3.WebSocket
import okio.ByteString
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield

class HistoryWindowTest {
    private val key = SessionKey("work", ProviderId.CODEX, "room")
    private fun row(id:String) = SessionMessage(id=id,role="user",text=id)
    private val tail = SessionSnapshot(key=key,bridgeEpoch=3,revision=8,
        messages=listOf(row("c"),row("d")),historyWindow=HistoryWindow(2,"c"))
    private val page = HistoryPage(key,3,8,"c",0,listOf(row("a"),row("b")))

    @Test fun exactOlderPageRestoresOrderAndDoesNotChangeNativeRevision() {
        val result=tail.prependHistory(page)!!
        assertEquals(listOf("a","b","c","d"),result.messages.map { it.id })
        assertNull(result.historyWindow)
        assertEquals(8L,result.revision)
        assertNull(result.prependHistory(page))
        assertTrue(isUrgentSessionSnapshotTransition(tail,result))
    }

    @Test fun rejectsDifferentKeyEpochRevisionCursorAndOverlap() {
        assertNull(tail.prependHistory(page.copy(key=key.copy(conversationId="other"))))
        assertNull(tail.prependHistory(page.copy(bridgeEpoch=4)))
        assertNull(tail.prependHistory(page.copy(revision=7)))
        assertNull(tail.prependHistory(page.copy(beforeMessageId="b")))
        assertNull(tail.prependHistory(page.copy(messages=listOf(row("a"),row("d")))))
        assertNull(tail.prependHistory(page.copy(beforeCount=1)))
        assertNull(tail.prependHistory(page.copy(messages=emptyList())))
    }

    @Test fun wirePageAndLegacySnapshotDecodeWithoutChangingCanonicalSnapshotShape() {
        val encoded = SessionRuntimeJson.encodeToString(WsServerFrame.serializer(), WsServerFrame.HistoryPageFrame(page))
        val decoded = SessionRuntimeJson.decodeFromString(WsServerFrame.serializer(), encoded) as WsServerFrame.HistoryPageFrame
        assertEquals(page, decoded.page)
        val legacy = SessionRuntimeJson.decodeFromString(WsServerFrame.serializer(),
            """{"type":"snapshot","snapshot":{"key":{"profile":"work","provider":"codex","conversationId":"room"},"bridgeEpoch":3,"revision":8,"messages":[]}}""") as WsServerFrame.Snapshot
        assertNull(legacy.snapshot.historyWindow)
        assertFalse(SessionDelta.MessageAppend("m","assistant","t","x").isHistoryWindowSafeDelta())
    }

    @Test fun pagingUsesRealSocketCursorAndFullReceiptDoesNotDowngrade() = runBlocking {
        val ws = FakeWebSocket()
        val stream = SessionStream(key)
        stream.attach(ws)
        fun frame(frame: WsServerFrame) = stream.listener.onMessage(ws,
            SessionRuntimeJson.encodeToString(WsServerFrame.serializer(), frame))
        frame(WsServerFrame.Snapshot(tail))
        assertTrue(stream.loadOlderHistory())
        assertFalse(stream.loadOlderHistory())
        assertTrue(ws.sent.single().contains("beforeMessageId") && ws.sent.single().contains("\"c\""))
        frame(WsServerFrame.HistoryPageFrame(page.copy(key=key.copy(conversationId="other"))))
        assertEquals(tail,stream.snapshot.value)
        frame(WsServerFrame.HistoryPageFrame(page.copy(beforeCount=1,messages=listOf(row("b")))))
        assertEquals(HistoryWindow(1,"b"),stream.snapshot.value?.historyWindow)
        val fetching = async { stream.restoreFullHistory() }
        yield()
        assertTrue(ws.sent.last().contains("historyFull"))
        val full = tail.prependHistory(page)!!
        frame(WsServerFrame.Snapshot(full))
        assertTrue(fetching.await())
        frame(WsServerFrame.Snapshot(tail))
        assertEquals(full,stream.snapshot.value)
        stream.close()
    }

    @Test fun stalePageAndUnknownLiveDeltaNeverInventOmittedHistory() {
        val ws=FakeWebSocket()
        val stream=SessionStream(key)
        stream.attach(ws)
        fun frame(frame: WsServerFrame) = stream.listener.onMessage(ws,
            SessionRuntimeJson.encodeToString(WsServerFrame.serializer(),frame))
        frame(WsServerFrame.Snapshot(tail))
        frame(WsServerFrame.Delta(SessionEventEnvelope(key,3,9,9,
            SessionDelta.MessageUpsert(row("a")))))
        assertEquals(tail,stream.snapshot.value)
        assertEquals(listOf(key),stream.resyncRequests.replayCache)
        stream.close()
    }

    private class FakeWebSocket : WebSocket {
        val sent=mutableListOf<String>()
        override fun request()=Request.Builder().url("http://127.0.0.1/ws").build()
        override fun queueSize()=0L
        override fun send(text: String):Boolean {sent+=text;return true}
        override fun send(bytes: ByteString)=true
        override fun close(code:Int,reason:String?)=true
        override fun cancel()=Unit
    }
}
