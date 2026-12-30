package com.agclio.data.session

import com.agclio.data.agent.ChatSessionStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okio.ByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SessionStreamDataFlowTest {
    private val key = SessionKey(profile = "default", provider = ProviderId.CODEX, conversationId = "conv-1")

    private fun snapshot(
        rev: Long,
        epoch: Long = 1L,
        text: String = "msg-$rev",
        phase: RunPhase = RunPhase.RUNNING,
        error: String? = null,
        approvals: List<ApprovalItem> = emptyList(),
    ): SessionSnapshot = SessionSnapshot(
        key = key,
        bridgeEpoch = epoch,
        revision = rev,
        messages = listOf(SessionMessage(id = "m1", role = "assistant", text = text)),
        runState = RunState(phase = phase, error = error),
        pendingApprovals = approvals,
    )

    @Test
    fun coalesceSessionSnapshots_leadingAndTrailingFixedWindow_doesNotSlideLikeDebounce() = runTest {
        val input = Channel<SessionSnapshot>(Channel.UNLIMITED)
        val emitted = mutableListOf<Long>()
        val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            input.consumeAsFlow()
                .coalesceSessionSnapshots(windowMs = 40L)
                .collect { emitted += it.revision }
        }

        // t=0: first frame emits immediately (leading edge)
        input.send(snapshot(rev = 1))
        runCurrent()
        assertEquals(listOf(1L), emitted)

        // t=10, 20, 30: burst inside 40ms window is coalesced without sliding the deadline
        advanceTimeBy(10)
        input.send(snapshot(rev = 2))
        advanceTimeBy(10)
        input.send(snapshot(rev = 3))
        advanceTimeBy(10)
        input.send(snapshot(rev = 4))
        runCurrent()
        assertEquals(listOf(1L), emitted)

        // t=40: fixed window expires -> trailing frame rev=4 flushes immediately
        advanceTimeBy(10)
        runCurrent()
        assertEquals(listOf(1L, 4L), emitted)

        collector.cancel()
        input.close()
    }

    @Test
    fun coalesceSessionSnapshots_urgentTransitionsBypassWindowImmediately() = runTest {
        val input = Channel<SessionSnapshot>(Channel.UNLIMITED)
        val emitted = mutableListOf<Long>()
        val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            input.consumeAsFlow()
                .coalesceSessionSnapshots(windowMs = 40L)
                .collect { emitted += it.revision }
        }

        input.send(snapshot(rev = 1, phase = RunPhase.RUNNING))
        runCurrent()
        assertEquals(listOf(1L), emitted)

        // Non-urgent delta at t=5 is buffered
        advanceTimeBy(5)
        input.send(snapshot(rev = 2, phase = RunPhase.RUNNING))
        runCurrent()
        assertEquals(listOf(1L), emitted)

        // Urgent phase transition (STREAMING -> IDLE) at t=10 bypasses window immediately
        advanceTimeBy(5)
        input.send(snapshot(rev = 3, phase = RunPhase.IDLE))
        runCurrent()
        assertEquals(listOf(1L, 3L), emitted)

        // Urgent error at t=15 bypasses window immediately
        advanceTimeBy(5)
        input.send(snapshot(rev = 4, phase = RunPhase.ERROR, error = "boom"))
        runCurrent()
        assertEquals(listOf(1L, 3L, 4L), emitted)

        collector.cancel()
        input.close()
    }

    @Test
    fun coalesceSessionSnapshots_flushesFinalPendingFrameOnUpstreamClose() = runTest {
        val input = Channel<SessionSnapshot>(Channel.UNLIMITED)
        val emitted = mutableListOf<Long>()
        val collector = launch(UnconfinedTestDispatcher(testScheduler)) {
            input.consumeAsFlow()
                .coalesceSessionSnapshots(windowMs = 40L)
                .toList(mutableListOf())
                .forEach { emitted += it.revision }
        }

        input.send(snapshot(rev = 1))
        advanceTimeBy(5)
        input.send(snapshot(rev = 2))
        input.close()
        runCurrent()
        collector.join()

        assertEquals(listOf(1L, 2L), emitted)
    }

    @Test
    fun sessionStream_deltaWithoutBaseOrWithGapOrEpochChange_requestsResyncInsteadOfCorruptingState() = runTest {
        val stream = SessionStream(key)
        val ws = FakeWebSocket()
        stream.attach(ws)
        val resyncs = mutableListOf<SessionKey>()
        val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            stream.resyncRequests.collect { resyncs += it }
        }

        // 1. Delta before initial snapshot -> must NOT fabricate empty snapshot; must request resync
        val delta1 = WsServerFrame.Delta(
            SessionEventEnvelope(
                key = key,
                bridgeEpoch = 1L,
                revision = 1L,
                tsMs = 1L,
                delta = SessionDelta.MessageAppend(messageId = "m1", role = "assistant", delta = "hello"),
            ),
        )
        stream.listener.onMessage(ws, SessionRuntimeJson.encodeToString(WsServerFrame.serializer(), delta1))
        runCurrent()
        assertNull(stream.snapshot.value)
        assertEquals(1, resyncs.size)

        // 2. Authoritative snapshot rev=2 arrives
        val snap2 = WsServerFrame.Snapshot(snapshot(rev = 2, epoch = 1L, text = "hi"))
        stream.listener.onMessage(ws, SessionRuntimeJson.encodeToString(WsServerFrame.serializer(), snap2))
        runCurrent()
        assertEquals(2L, stream.snapshot.value?.revision)

        // 3. Gapped delta rev=5 arrives -> must NOT apply; must request resync
        val gapDelta = WsServerFrame.Delta(
            SessionEventEnvelope(
                key = key,
                bridgeEpoch = 1L,
                revision = 5L,
                tsMs = 1L,
                delta = SessionDelta.MessageAppend(messageId = "m1", role = "assistant", delta = " gap"),
            ),
        )
        stream.listener.onMessage(ws, SessionRuntimeJson.encodeToString(WsServerFrame.serializer(), gapDelta))
        runCurrent()
        assertEquals(2L, stream.snapshot.value?.revision)
        assertEquals(2, resyncs.size)

        // 4. Epoch change on delta -> invalidates stale base and requests resync
        val epochDelta = WsServerFrame.Delta(
            SessionEventEnvelope(
                key = key,
                bridgeEpoch = 2L,
                revision = 1L,
                tsMs = 1L,
                delta = SessionDelta.MessageAppend(messageId = "m1", role = "assistant", delta = " new"),
            ),
        )
        stream.listener.onMessage(ws, SessionRuntimeJson.encodeToString(WsServerFrame.serializer(), epochDelta))
        runCurrent()
        assertNull(stream.snapshot.value)
        assertEquals(3, resyncs.size)

        collector.cancel()
        stream.close()
    }

    @Test
    fun sessionStream_onClosing1005AnswersWith1000AndIntentionalCloseEmitsNoDisconnect() {
        val stream = SessionStream(key)
        val ws = FakeWebSocket()
        stream.attach(ws)

        stream.listener.onClosing(ws, 1005, "")
        assertEquals(listOf(1000), ws.closedCodes)
        assertNotNull(stream.disconnect.value)
        assertTrue(stream.disconnect.value!!.retryable)

        // Auth-rejected close code 4401 is non-retryable
        val authStream = SessionStream(key)
        val authWs = FakeWebSocket()
        authStream.attach(authWs)
        authStream.listener.onClosed(authWs, 4401, "unauthorized")
        assertNotNull(authStream.disconnect.value)
        assertFalse(authStream.disconnect.value!!.retryable)

        // Intentional client close emits no disconnect event
        val manualStream = SessionStream(key)
        val manualWs = FakeWebSocket()
        manualStream.attach(manualWs)
        manualStream.close()
        assertNull(manualStream.disconnect.value)
    }

    @Test
    fun sameKeyReselectionKeepsOnlyTheSameNativeFocusIdentity() {
        var generation = "epoch-1"
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val backend = RustAgentChatBackend(
            provider = ProviderId.CODEX,
            client = AgclioSessionClient(baseUrlProvider = { "http://127.0.0.1:1" }),
            profileProvider = { key.profile },
            parentScope = scope,
            connectionIdentity = { "host" to generation },
        )
        try {
            val first = backend.selectFocus(key, backend.currentRoute())
            org.junit.Assert.assertSame(first, backend.selectFocus(key, backend.currentRoute()))
            val other = backend.selectFocus(key.copy(conversationId = "other"), backend.currentRoute())
            assertFalse(backend.isCurrentFocus(first))
            val back = backend.selectFocus(key, backend.currentRoute())
            org.junit.Assert.assertNotSame(first, back)
            assertFalse(backend.isCurrentFocus(other))
            generation = "epoch-2"
            val restarted = backend.selectFocus(key, backend.currentRoute())
            org.junit.Assert.assertNotSame(back, restarted)
            assertFalse(backend.isCurrentFocus(back))
            assertTrue(backend.isCurrentFocus(restarted))
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    @Test
    fun computeFullJitterBackoffMs_boundsAndNoOverflow() {
        assertEquals(100L, computeFullJitterBackoffMs(attempt = 0, randomDouble = { 0.0 }))
        assertEquals(1_000L, computeFullJitterBackoffMs(attempt = 0, randomDouble = { 1.0 }))
        assertEquals(4_000L, computeFullJitterBackoffMs(attempt = 2, randomDouble = { 1.0 }))
        assertEquals(30_000L, computeFullJitterBackoffMs(attempt = 50, randomDouble = { 1.0 }))
    }

    @Test
    fun rustAgentChatBackend_applySnapshot_clearsResolvedRunError() {
        val store = ChatSessionStore()
        val client = AgclioSessionClient(baseUrlProvider = { "http://127.0.0.1:1" })
        val backend = RustAgentChatBackend(
            provider = ProviderId.CODEX,
            client = client,
            store = store,
            parentScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        )

        backend.applySnapshot(snapshot(rev = 1, phase = RunPhase.ERROR, error = "upstream timeout"))
        assertEquals("upstream timeout", store.conversationError.value)

        backend.applySnapshot(snapshot(rev = 2, phase = RunPhase.RUNNING, error = null))
        assertNull(store.conversationError.value)
    }

    @Test
    fun backendProjectionUpdatesWhenOnlyApprovalOrCompactionChanges() {
        val store = ChatSessionStore()
        val backend = RustAgentChatBackend(
            provider = ProviderId.AGY,
            client = AgclioSessionClient(baseUrlProvider = { "http://127.0.0.1:1" }),
            store = store,
            parentScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        )
        val base = snapshot(rev = 1).copy(
            key = key.copy(provider = ProviderId.AGY),
            messages = listOf(SessionMessage("m1", "assistant", "", toolCalls = listOf(
                ToolRecord("tool-1", "shell", "Bash", "running")
            ))),
            contextState = ContextWindowState(usedTokens = 20, maxTokens = 100),
        )
        backend.applySnapshot(base)
        val approval = ApprovalItem("tool-1", "permission", "Allow command")
        val waiting = base.copy(revision = 2, pendingApprovals = listOf(approval))
        backend.applySnapshot(waiting)
        assertEquals(1, backend.runState.value.pendingApprovalCount)
        assertEquals("PENDING_APPROVAL", store.messages.value.single().toolCalls.single().status)
        val approved = waiting.copy(revision = 3, pendingApprovals = emptyList())
        backend.applySnapshot(approved)
        assertEquals(0, backend.runState.value.pendingApprovalCount)
        assertEquals("running", store.messages.value.single().toolCalls.single().status)
        val unchangedMessages = store.messages.value
        val compacting = approved.copy(revision = 4, canonicalMeta = approved.canonicalMeta.copy(compacting = true))
        backend.applySnapshot(compacting)
        assertTrue(backend.contextState.value.isCompacting)
        assertEquals(com.agclio.domain.model.AgentRunPhase.COMPACTING, backend.runState.value.phase)
        org.junit.Assert.assertSame(unchangedMessages, store.messages.value)
        backend.applySnapshot(approved.copy(revision = 5))
        assertFalse(backend.contextState.value.isCompacting)
        assertEquals(com.agclio.domain.model.AgentRunPhase.GENERATING, backend.runState.value.phase)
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
