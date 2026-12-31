package com.agclio.data.session

import com.agclio.data.agent.ChatSessionStore
import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.StructuredBlock
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.CoroutineContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

class SessionTranscriptProjectionTest {
    private fun snapshot(provider: ProviderId, rows: List<SessionMessage>) = SessionSnapshot(
        key = SessionKey("work", provider, "thread"), bridgeEpoch = 2, revision = 1,
        messages = rows, canonicalMeta = SessionCanonicalMeta(runtimeId = "runtime-a")
    )

    private fun toolMessage(i: Int) = SessionMessage(
        id = "m$i", role = "assistant", text = "Completed step $i",
        thought = "Reasoned $i", turnId = "turn-$i",
        toolCalls = listOf(ToolRecord(
            id = "tool-$i", kind = "shell", name = "Bash", status = "completed",
            command = "ls", output = "project-$i",
            meta = buildJsonObject { put("inputRaw", "{\"command\":\"ls\"}"); put("durationMs", 24) }
        )), blocks = listOf(MessageBlock.Reasoning("Reasoned $i"), MessageBlock.ToolCall("tool-$i"), MessageBlock.Text("Completed step $i"))
    )

    @Test fun realReducerSingleRowUpdatesMapOnlyChangedHistoryAndRemainEquivalent() {
        val history = List(1200, ::toolMessage).toMutableList()
        history += SessionMessage("tail", "assistant", "", turnId = "active", streaming = true)
        var base = snapshot(ProviderId.CODEX, history).copy(runState = RunState(RunPhase.RUNNING, "active"))
        val frames = List(48) { i ->
            base = base.applyEnvelope(SessionEventEnvelope(base.key, base.bridgeEpoch, base.revision + 1, 100L + i,
                SessionDelta.MessageAppend("tail", "assistant", "active", "token-$i ")))
            base
        }
        // Actual full projection, measured separately from the reducer and assertions.
        repeat(2) { frames.first().projectChatMessages() }
        var baseline: List<ChatMessage> = emptyList()
        val oldStarted = System.nanoTime()
        frames.drop(1).forEach { baseline = it.projectChatMessages() }
        val baselineNanos = System.nanoTime() - oldStarted
        var maps = 0
        val projector = SessionTranscriptProjection { row, id, approvals, provider, cloud ->
            maps++
            row.toChatMessage(id, approvals, provider, cloud)
        }
        val first = projector.project(frames.first())
        assertEquals(history.size, maps)
        maps = 0
        var projected = first
        val newStarted = System.nanoTime()
        frames.drop(1).forEach { projected = projector.project(it) }
        val newNanos = System.nanoTime() - newStarted
        assertEquals(frames.size - 1, maps)
        assertEquals(baseline, projected)
        assertSame(first.first(), projected.first())
        assertNotSame(first.last(), projected.last())
        println("Actual mapper history=${history.size} updates=${frames.size - 1} fullRows=${history.size * (frames.size - 1)} incrementalRows=$maps fullMs=${baselineNanos / 1_000_000} (47 frames), incrementalMs=${newNanos / 1_000_000} (47 frames)")
    }

    @Test fun approvalPayloadChangesAndToolMetadataRemapTheirOwnRows() {
        val rows = listOf(toolMessage(0), toolMessage(1))
        val base = snapshot(ProviderId.AGY, rows)
        var maps = 0
        val projector = SessionTranscriptProjection { row, id, approvals, provider, cloud ->
            maps++
            row.toChatMessage(id, approvals, provider, cloud)
        }
        val first = projector.project(base)
        val awaiting = base.copy(revision = 2, pendingApprovals = listOf(ApprovalItem("tool-1", "permission", "allow-one")))
        val pending = projector.project(awaiting)
        assertEquals(3, maps)
        assertEquals(awaiting.projectChatMessages(), pending)
        assertSame(first[0], pending[0])
        assertEquals("PENDING_APPROVAL", pending[1].toolCalls.single().status)
        val revised = awaiting.copy(revision = 3, pendingApprovals = listOf(awaiting.pendingApprovals.single().copy(title = "allow-two")))
        assertEquals(revised.projectChatMessages(), projector.project(revised))
        assertEquals(4, maps)
        val updatedTool = rows[0].toolCalls.single().copy(meta = buildJsonObject { put("inputRaw","changed") })
        val changed = revised.copy(revision = 4, messages = listOf(rows[0].copy(toolCalls = listOf(updatedTool)), rows[1]))
        val actual = projector.project(changed)
        assertEquals(changed.projectChatMessages(), actual)
        assertEquals(5, maps)
        assertEquals("changed", actual.first().toolCalls.single().inputRaw)
    }

    @Test fun actualBackendReprojectsPureCodexTurnAndAgyCloudMetadata() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val codexStore = ChatSessionStore()
            val codex = RustAgentChatBackend(ProviderId.CODEX, AgclioSessionClient({"http://127.0.0.1:1"}), codexStore, parentScope = scope)
            val base = snapshot(ProviderId.CODEX, listOf(
                SessionMessage("reply", "assistant", "Done", turnId = "active", streaming = false)
            )).copy(runState = RunState(RunPhase.RUNNING, "active"))
            codex.applySnapshot(base)
            assertTrue(codexStore.messages.value.single().isReplyFragment)
            val turnChanged = base.copy(revision = 2, runState = RunState(RunPhase.RUNNING, "next"))
            assertSame(base.messages, turnChanged.messages)
            codex.applySnapshot(turnChanged)
            assertEquals(turnChanged.projectChatMessages(), codexStore.messages.value)
            assertFalse(codexStore.messages.value.single().isReplyFragment)

            val agyStore = ChatSessionStore()
            val agy = RustAgentChatBackend(ProviderId.AGY, AgclioSessionClient({"http://127.0.0.1:1"}), agyStore, parentScope = scope)
            val files = JsonArray(listOf(buildJsonObject { put("path","/work/file.txt"); put("name","file.txt") }))
            val local = snapshot(ProviderId.AGY, listOf(
                SessionMessage("delivery", "assistant", "", meta = JsonObject(mapOf("presentedFiles" to files)))
            ))
            agy.applySnapshot(local)
            assertFalse((agyStore.messages.value.single().structuredBlocks.single() as StructuredBlock.ArtifactDelivery).agyCloudPresentation)
            val cloud = local.copy(revision = 2, nativeExt = buildJsonObject { put("cloud",true); put("cloudProjectId","project") })
            assertSame(local.messages, cloud.messages)
            agy.applySnapshot(cloud)
            assertEquals(cloud.projectChatMessages(), agyStore.messages.value)
            assertTrue((agyStore.messages.value.single().structuredBlocks.single() as StructuredBlock.ArtifactDelivery).agyCloudPresentation)
        } finally { scope.cancel() }
    }

    @Test fun claudeChildDeltaUpdatesTheExistingFoldedParentWithoutReprojectingItsRawRow() {
        val parent = SessionMessage("parent", "assistant", "", toolCalls = listOf(
            ToolRecord("agent-tu", "subagent", "Agent", "running",
                meta = buildJsonObject { put("subagent_type","Explore"); put("description","Inspect") })
        ), blocks = listOf(MessageBlock.ToolCall("agent-tu")), updatedAtMs = 100)
        val child = SessionMessage("child", "assistant", "Started",
            meta = buildJsonObject { put("parent_tool_use_id","agent-tu") }, updatedAtMs = 150)
        val base = snapshot(ProviderId.CLAUDE, listOf(parent, child))
        var maps = 0
        val projector = SessionTranscriptProjection { row, id, approvals, provider, cloud ->
            maps++
            row.toChatMessage(id, approvals, provider, cloud)
        }
        val first = projector.project(base)
        assertEquals(1, first.size)
        val after = base.copy(revision = 2, messages = listOf(parent, child.copy(text = "Actually finished", updatedAtMs = 200)))
        val projected = projector.project(after)
        assertEquals(3, maps)
        assertEquals(after.projectChatMessages(), projected)
        val card = projected.single().structuredBlocks.filterIsInstance<StructuredBlock.SubagentActivity>().single()
        assertTrue(card.resultSummary.contains("Actually finished"))
    }

    @Test fun exactEpochRuntimeAndConversationScopeClearPriorRows() {
        val base = snapshot(ProviderId.OPENCODE, listOf(toolMessage(0)))
        var maps = 0
        val projector = SessionTranscriptProjection { row, id, approvals, provider, cloud ->
            maps++
            row.toChatMessage(id, approvals, provider, cloud)
        }
        val first = projector.project(base)
        val equal = projector.project(base.copy(revision = 2, messages = base.messages.map { it.copy() }))
        assertSame(first.single(), equal.single())
        assertEquals(1, maps)
        val epoch = projector.project(base.copy(bridgeEpoch = 3, revision = 1))
        assertNotSame(first.single(), epoch.single())
        val moved = projector.project(base.copy(bridgeEpoch = 3, canonicalMeta = base.canonicalMeta.copy(runtimeId = "runtime-b")))
        assertNotSame(epoch.single(), moved.single())
        val other = projector.project(base.copy(bridgeEpoch = 3, key = base.key.copy(conversationId = "other")))
        assertEquals("other", other.single().conversationId)
        assertEquals(4, maps)
        projector.clear()
        assertNotSame(other.single(), projector.project(base.copy(bridgeEpoch = 3, key = base.key.copy(conversationId = "other"))).single())
        assertEquals(5, maps)
    }

    @Test fun backendStoreReusesStableMessagesDuringRealStreamingProjection() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val store = ChatSessionStore()
            val backend = RustAgentChatBackend(ProviderId.CODEX, AgclioSessionClient({"http://127.0.0.1:1"}), store, parentScope = scope)
            val base = snapshot(ProviderId.CODEX, List(12, ::toolMessage) +
                SessionMessage("tail","assistant","Hi",turnId="active",streaming=true)).copy(runState=RunState(RunPhase.RUNNING,"active"))
            backend.applySnapshot(base)
            val first = store.messages.value
            val next = base.applyEnvelope(SessionEventEnvelope(base.key, base.bridgeEpoch,2,42,
                SessionDelta.MessageAppend("tail","assistant","active"," there")))
            backend.applySnapshot(next)
            assertEquals(next.projectChatMessages(), store.messages.value)
            assertSame(first.first(), store.messages.value.first())
            assertEquals("Hi there", store.messages.value.last().content)
        } finally { scope.cancel() }
    }

    /** Holds only the actual pure DTO worker dispatch, not the owning coroutine. */
    private class PausableProjectionDispatcher : CoroutineDispatcher() {
        private val work = ArrayDeque<Runnable>()
        val pending get() = work.size
        override fun dispatch(context: CoroutineContext, block: Runnable) { work.addLast(block) }
        fun completeOne() = work.removeFirst().run()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun focusedHistoryWorkerDoesNotBlockOwnerOrPublishOldFocus() = runTest {
        val worker = PausableProjectionDispatcher()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val store = ChatSessionStore()
            val backend = RustAgentChatBackend(ProviderId.CODEX,
                AgclioSessionClient({"http://127.0.0.1:1"}), store,
                profileProvider = {"work"}, parentScope = scope, projectionDispatcher = worker)
            val base = snapshot(ProviderId.CODEX, List(1200, ::toolMessage))
            val firstA = backend.selectFocus(base.key, backend.currentRoute())
            val first = launch { backend.applyFocusedSnapshot(firstA, base) }
            runCurrent()
            assertEquals(1, worker.pending)
            assertTrue(store.messages.value.isEmpty())
            val b = backend.selectFocus(base.key.copy(conversationId = "B"), backend.currentRoute())
            val newB = base.copy(key = b.key, messages = listOf(SessionMessage("B", "assistant", "B")))
            val second = launch { backend.applyFocusedSnapshot(b, newB) }
            runCurrent()
            assertEquals(2, worker.pending)
            worker.completeOne()
            runCurrent()
            first.join()
            assertTrue(store.messages.value.isEmpty())
            worker.completeOne()
            runCurrent()
            second.join()
            assertEquals("B", store.messages.value.single().conversationId)
            val nextA = backend.selectFocus(base.key, backend.currentRoute())
            assertNotSame(firstA, nextA)
            // Old A computation cannot retarget itself onto the new A.
            backend.applyFocusedSnapshot(firstA, base)
            assertEquals(0, worker.pending)
            assertTrue(store.messages.value.isEmpty())
        } finally { scope.cancel() }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun focusedWorkerNeverReplacesOvertakingRevisionOrEpoch() = runTest {
        val worker = PausableProjectionDispatcher()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val store = ChatSessionStore()
            val backend = RustAgentChatBackend(ProviderId.CODEX,
                AgclioSessionClient({"http://127.0.0.1:1"}), store,
                profileProvider = {"work"}, parentScope = scope, projectionDispatcher = worker)
            val base = snapshot(ProviderId.CODEX, List(20, ::toolMessage))
            val owner = backend.selectFocus(base.key, backend.currentRoute())
            backend.applySnapshot(base)
            val old = base.copy(revision = 2, messages = base.messages + SessionMessage("old", "assistant", "old"))
            val pending = launch { backend.applyFocusedSnapshot(owner, old) }
            runCurrent()
            assertEquals(1, worker.pending)
            val newest = base.copy(revision = 3, messages = base.messages + SessionMessage("new", "assistant", "new"))
            backend.applySnapshot(newest)
            worker.completeOne()
            runCurrent()
            pending.join()
            assertEquals("new", store.messages.value.last().content)
            val previousEpoch = newest.copy(revision = 4, messages = newest.messages + SessionMessage("stale", "assistant", "stale"))
            val stale = launch { backend.applyFocusedSnapshot(owner, previousEpoch) }
            runCurrent()
            assertEquals(1, worker.pending)
            val newEpoch = newest.copy(bridgeEpoch = 3, revision = 1,
                messages = listOf(SessionMessage("replacement", "assistant", "replacement")))
            backend.applySnapshot(newEpoch)
            worker.completeOne()
            runCurrent()
            stale.join()
            assertEquals("replacement", store.messages.value.single().content)
        } finally { scope.cancel() }
    }

}
