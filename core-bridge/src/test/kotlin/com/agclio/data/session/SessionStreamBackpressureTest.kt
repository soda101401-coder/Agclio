package com.agclio.data.session

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.Request
import okhttp3.WebSocket
import okio.ByteString
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SessionStreamBackpressureTest {
    private val key = SessionKey("work", ProviderId.CODEX, "slow-consumer")
    private fun snapshot(revision: Long, phase: RunPhase) = SessionSnapshot(
        key = key, bridgeEpoch = 1L, revision = revision,
        runState = RunState(phase = phase),
        messages = listOf(SessionMessage(id = "reply", role = "assistant",
            text = "x".repeat(1024) + " cumulative $revision")),
    )

    @Test fun slowProjectionCannotRetainUnlimitedCompleteSnapshotsAndUrgentFramesSurvive() = runTest {
        val releaseProjection = CompletableDeferred<Unit>()
        var produced = 0
        val seen = mutableListOf<SessionSnapshot>()
        val incoming = flow {
            for (rev in 1..512L) {
                produced++
                // Every item is a real phase transition. Unlike streaming text,
                // these must not be silently dropped to achieve boundedness.
                emit(snapshot(rev, if (rev % 2L == 0L) RunPhase.IDLE else RunPhase.RUNNING))
            }
        }
        val collector = launch {
            incoming.coalesceSessionSnapshots().collect {
                seen += it
                if (seen.size == 1) releaseProjection.await()
            }
        }
        runCurrent()
        assertEquals(1, seen.size)
        assertTrue("upstream buffered $produced full snapshots while UI was blocked", produced <= 4)
        releaseProjection.complete(Unit)
        collector.join()
        assertEquals((1L..512L).toList(), seen.map { it.revision })
        assertEquals(RunPhase.IDLE, seen.last().runState.phase)
        assertTrue(seen.last().messages.single().text.endsWith("cumulative 512"))
    }

    @Test fun acceptedTerminalSnapshotIsPublishedEvenWhenDisconnectWinsSchedulingRace() = runTest {
        val stream = SessionStream(key)
        val ws = FakeWebSocket()
        stream.attach(ws)
        val seen = mutableListOf<SessionSnapshot>()
        val collector = launch { stream.collectUntilDisconnect { seen += it } }
        runCurrent()
        fun receive(snap: SessionSnapshot) = stream.listener.onMessage(ws,
            SessionRuntimeJson.encodeToString(WsServerFrame.serializer(), WsServerFrame.Snapshot(snap)))
        receive(snapshot(1L, RunPhase.RUNNING))
        runCurrent()
        receive(snapshot(2L, RunPhase.RUNNING))
        // No scheduler yield: a nonretryable disconnect follows the last
        // valid terminal frame, just as the native peer can close its socket.
        receive(snapshot(3L, RunPhase.IDLE))
        stream.listener.onClosed(ws, 4401, "auth changed")
        // A late frame from this closed socket cannot override the receipt.
        receive(snapshot(4L, RunPhase.RUNNING))
        runCurrent()
        collector.join()
        assertEquals(3L, seen.last().revision)
        assertEquals(RunPhase.IDLE, seen.last().runState.phase)
        assertFalse(stream.disconnect.value!!.retryable)
        assertEquals(1, seen.count { it.revision == 3L })
    }

    private class FakeWebSocket : WebSocket {
        override fun request(): Request = Request.Builder().url("http://127.0.0.1/ws").build()
        override fun queueSize() = 0L
        override fun send(text: String) = true
        override fun send(bytes: ByteString) = true
        override fun close(code: Int, reason: String?) = true
        override fun cancel() = Unit
    }
}
