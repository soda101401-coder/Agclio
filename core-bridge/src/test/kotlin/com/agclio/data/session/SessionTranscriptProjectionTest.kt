package com.agclio.data.session

import com.agclio.data.agent.ChatSessionStore
import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.CanonicalTurnFeedSummary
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

    @Test fun currentSubagentReceiptOnlyReplacesNativeRowAndFoldedChildrenAreNotRenderedTwice() {
        val initial = SessionSubagent("native-id", childSessionId = "child", role = "reviewer", status = "completed",
            updatedAtMs = 200)
        val parentTool = ToolRecord("parent-tool", "subagent", "Agent", "SUCCESS", meta = buildJsonObject {
            put("childConversationId", "stale-child")
            put("childActivity", buildJsonObject { put("toolCount", 99) })
        })
        val parent = SessionMessage("parent", "assistant", "", toolCalls = listOf(parentTool),
            blocks = listOf(MessageBlock.ToolCall(parentTool.id)))
        val child = SessionMessage("child-msg", "assistant", "child content")
        val old = snapshot(ProviderId.CLAUDE, listOf(parent, child)).copy(subagents = listOf(initial))
        val current = old.copy(canonicalMeta = old.canonicalMeta.copy(subagentProjectionComplete = true))
        val rawPartial = SessionSubagent("another-id", childSessionId = "child", status = "running", updatedAtMs = 100)
        val ignored = current.applyEnvelope(SessionEventEnvelope(current.key, current.bridgeEpoch, 2, 100,
            SessionDelta.SubagentUpdated(rawPartial)))
        assertEquals(listOf(initial), ignored.subagents)
        val final = initial.copy(childActivity = SubagentChildActivity(2, "Search", "checked", 300), durationMs = 40)
        val received = ignored.applyEnvelope(SessionEventEnvelope(current.key, current.bridgeEpoch, 3, 101,
            SessionDelta.SubagentUpdated(final), subagentResolved = true,
            foldedChildren = listOf(FoldedChildReceipt("child-msg", "parent-tool"))))
        assertEquals(listOf(final), received.subagents)
        assertEquals(listOf("parent"), received.projectChatMessages().map { it.id })
        assertTrue(received.projectChatMessages().single().structuredBlocks.none { it is StructuredBlock.SubagentActivity })
        val displayed = final.copy(status = "running").toSubagentActivity()
        assertEquals("2 次子工具 · 最近: Search · checked", displayed.resultSummary)
        assertEquals(300L, displayed.timestampMs)
        assertEquals(40L, displayed.durationMs)
        val cleared = received.applyEnvelope(SessionEventEnvelope(current.key, current.bridgeEpoch, 4, 102,
            SessionDelta.NativeExtPatched(JsonObject(emptyMap())), resolvedSubagents = emptyList(),
            foldedChildren = listOf(FoldedChildReceipt("child-msg"))))
        assertTrue(cleared.subagents.isEmpty())
        assertEquals(listOf("parent", "child-msg"), cleared.projectChatMessages().map { it.id })
        // Genuine old wire with no receipt still supports old partial updates/tool companion cards.
        assertTrue(old.projectChatMessages().first().structuredBlocks.any { it is StructuredBlock.SubagentActivity })
        val legacy = old.applyEnvelope(SessionEventEnvelope(old.key, old.bridgeEpoch, 2, 100, SessionDelta.SubagentUpdated(rawPartial)))
        assertEquals("completed", legacy.subagents.single().status)
    }

    @Test fun subagentParentToolCallIdMapsToParentTaskIdAndSurvivesLegacyPartialUpdates() {
        val attributed = SessionSubagent(
            subagentId = "sa-child-1",
            childSessionId = "child-1",
            parentToolCallId = "call-agent-7",
            role = "Explore",
            status = "running",
            updatedAtMs = 100,
        )
        assertEquals("call-agent-7", attributed.toSubagentActivity().parentTaskId)
        val partialFollowUp = SessionSubagent(
            subagentId = "sa-child-1",
            status = "completed",
            resultSummary = "Done",
            updatedAtMs = 200,
        )
        val merged = listOf(attributed).upsertLegacySubagent(partialFollowUp).single()
        assertEquals("call-agent-7", merged.parentToolCallId)
        assertEquals("call-agent-7", merged.toSubagentActivity().parentTaskId)
        assertEquals("Done", merged.toSubagentActivity().resultSummary)
    }

    @Test fun currentPlanProjectionReplacesOnlyTypedNativePlansAndNeverParsesToolSteps() {
        val tool = ToolRecord("legacy-plan", "plan", "update_plan", "SUCCESS", meta = buildJsonObject {
            put("steps", JsonArray(listOf(buildJsonObject { put("content", "stale raw text"); put("status", "pending") })))
        })
        val msg = SessionMessage("m", "assistant", "", toolCalls = listOf(tool), blocks = listOf(MessageBlock.ToolCall(tool.id)))
        val old = snapshot(ProviderId.DSH, listOf(msg))
        val projector = SessionTranscriptProjection()
        assertTrue(projector.project(old).single().structuredBlocks.any { it is StructuredBlock.PlanProgress })
        val typed = SessionPlan("dsh-todos", entries = listOf(PlanEntry("actual native plan", "in_progress")))
        val authoritative = old.copy(canonicalMeta = old.canonicalMeta.copy(planProjectionComplete = true),
            plans = listOf(typed), nativeExt = buildJsonObject { put("todos", JsonArray(emptyList())) })
        assertTrue(projector.project(authoritative).single().structuredBlocks.none { it is StructuredBlock.PlanProgress })
        val cleared = authoritative.applyEnvelope(SessionEventEnvelope(authoritative.key, authoritative.bridgeEpoch,
            authoritative.revision + 1, 100, SessionDelta.NativeExtPatched(buildJsonObject { put("dshControlSeq", 9) }),
            resolvedPlans = emptyList()))
        assertTrue(cleared.plans.isEmpty())
        assertTrue(cleared.canonicalMeta.planProjectionComplete)
        assertFalse((cleared.nativeExt as JsonObject).containsKey("todos"))
        assertTrue(projector.project(cleared).single().structuredBlocks.none { it is StructuredBlock.PlanProgress })
        val other = cleared.applyEnvelope(SessionEventEnvelope(cleared.key, cleared.bridgeEpoch, cleared.revision + 1, 101,
            SessionDelta.PlanUpdated(typed)))
        assertEquals(listOf(typed), other.plans)
        assertTrue(other.applyEnvelope(SessionEventEnvelope(other.key, other.bridgeEpoch, other.revision + 1, 102,
            SessionDelta.PlanRemoved(typed.planId))).plans.isEmpty())
    }

    @Test fun currentPerToolReceiptIsTheOnlyCompanionDiffSourceAndLegacyRemainsReadable() {
        val tool = ToolRecord("tool-x", "edit_file", "edit", "SUCCESS", meta = buildJsonObject {
            put("diffs", JsonArray(listOf(buildJsonObject { put("path", "stale.kt"); put("diff", "+stale") })))
        })
        val user = SessionMessage("u", "user", "go")
        val raw = SessionMessage("a", "assistant", "", toolCalls = listOf(tool), blocks = listOf(MessageBlock.ToolCall(tool.id)))
        val typed = com.agclio.domain.model.CanonicalToolFileChange("a", tool.id, "SUCCESS",
            listOf(com.agclio.domain.model.CanonicalToolFilePath("canonical.kt", "modify")))
        val receipt = CanonicalTurnFeedSummary("u", "a", "a", diffProjectionComplete = true, toolFileChanges = listOf(typed))
        val before = snapshot(ProviderId.CODEX, listOf(user, raw))
        val current = before.copy(canonicalMeta = before.canonicalMeta.copy(turnSummaries = listOf(receipt)))
        val projector = SessionTranscriptProjection()
        val first = projector.project(current)
        assertEquals(current.projectChatMessages(), first)
        val linked = current.copy(messages = listOf(user, raw.copy(turnId = "wanted"), raw.copy(id = "other", turnId = "different")))
        assertEquals(listOf("a"), linked.projectChatMessagesForTurn("wanted").map { it.id })
        val row = first.last()
        assertEquals(listOf(typed), row.nativeToolFileChanges)
        val persisted = kotlinx.serialization.json.Json { encodeDefaults = true }.encodeToString(ChatMessage.serializer(), row)
        assertFalse(persisted.contains("nativeToolFileChanges"))
        assertEquals(listOf("canonical.kt"), row.structuredBlocks.filterIsInstance<StructuredBlock.FileDiff>().flatMap { it.entries }.map { it.path })
        assertTrue(row.structuredBlocks.filterIsInstance<StructuredBlock.FileDiff>().single().entries.single().diffPreview.isEmpty())
        val empty = current.copy(canonicalMeta = current.canonicalMeta.copy(turnSummaries = listOf(receipt.copy(toolFileChanges = emptyList()))))
        val cleared = projector.project(empty)
        assertTrue(cleared.last().structuredBlocks.none { it is StructuredBlock.FileDiff })
        assertEquals(empty.projectChatMessages(), cleared)
        val legacy = current.copy(canonicalMeta = current.canonicalMeta.copy(turnSummaries = listOf(receipt.copy(toolFileChanges = null))))
        val oldRow = projector.project(legacy).last()
        assertNull(oldRow.nativeToolFileChanges)
        assertEquals("stale.kt", oldRow.structuredBlocks.filterIsInstance<StructuredBlock.FileDiff>().single().entries.single().path)
    }

    @Test fun multiBlockMarkdownFinalizationConsumesEveryNativePatchAndPreservesLegacyAbsence() {
        val first = com.agclio.domain.model.CanonicalMarkdownBlock.Paragraph("first")
        val second = com.agclio.domain.model.CanonicalMarkdownBlock.Paragraph("second")
        val message = SessionMessage("m", "assistant", "firstsecond", streaming = true,
            blocks = listOf(MessageBlock.Text("first"), MessageBlock.Reasoning("reason"), MessageBlock.Text("second")))
        val before = snapshot(ProviderId.CODEX, listOf(message))
        val receipt = com.agclio.domain.model.MarkdownBlockPatch("m", 2, 0, listOf(second),
            additionalPatches = listOf(com.agclio.domain.model.MarkdownBlockPatch("m", 0, 0, listOf(first))))
        val next = before.applyEnvelope(SessionEventEnvelope(before.key, before.bridgeEpoch, before.revision + 1, 100,
            SessionDelta.MessageFinish("m"), markdownBlockPatch = receipt))
        val blocks = next.messages.single().blocks
        assertEquals(listOf(first), (blocks[0] as MessageBlock.Text).markdownBlocks)
        assertEquals(listOf(second), (blocks[2] as MessageBlock.Text).markdownBlocks)
        val mapped = next.projectChatMessages().single().structuredBlocks.filterIsInstance<StructuredBlock.Text>()
        assertTrue(mapped.all { it.canonicalMarkdownPresent })
        val explicitEmpty = before.applyEnvelope(SessionEventEnvelope(before.key, before.bridgeEpoch, before.revision + 1, 100,
            SessionDelta.MessageFinish("m"), markdownBlockPatch =
            com.agclio.domain.model.MarkdownBlockPatch("m", 0, 0)))
        val partial = explicitEmpty.projectChatMessages().single().structuredBlocks.filterIsInstance<StructuredBlock.Text>()
        assertTrue(partial.first().canonicalMarkdownPresent)
        assertTrue(partial.first().markdownBlocks.isEmpty())
        assertFalse(partial.last().canonicalMarkdownPresent)
        val user = SessionMessage("user", "user", "plain user content", blocks = listOf(MessageBlock.Text("plain user content", emptyList())))
        val userRow = snapshot(ProviderId.CODEX, listOf(user)).projectChatMessages().single()
        assertEquals("plain user content", userRow.content)
        assertFalse(userRow.structuredBlocks.filterIsInstance<StructuredBlock.Text>().single().canonicalMarkdownPresent)
    }

    @Test fun canonicalTurnReceiptsReachTheIncrementalTranscriptAndInvalidateOnlyAnchors() {
        val user = SessionMessage("prompt", "user", "go")
        val first = toolMessage(1)
        val tail = SessionMessage("tail", "assistant", "", turnId = "active", streaming = true)
        val original = CanonicalTurnFeedSummary("prompt", first.id, tail.id, completedStepCount = 1,
            diffProjectionComplete = true)
        var snap = snapshot(ProviderId.CODEX, listOf(user, first, toolMessage(2), tail)).let {
            it.copy(canonicalMeta = it.canonicalMeta.copy(turnSummaries = listOf(original)))
        }
        var mapped = 0
        val projector = SessionTranscriptProjection { row, id, approvals, provider, cloud, changes, plans, subagents ->
            mapped++
            row.toChatMessage(id, approvals, provider, cloud, changes, plans, subagents)
        }
        val initial = projector.project(snap)
        assertEquals(snap.projectChatMessages(), initial)
        assertEquals(original, initial[0].turnFeedSummary)
        assertEquals(original, initial[1].turnFeedSummary)
        assertNull(initial[2].turnFeedSummary)
        assertTrue(initial[2].nativeTurnFeedProjection)
        assertEquals(original, initial[3].turnFeedSummary)
        mapped = 0
        snap = snap.applyEnvelope(SessionEventEnvelope(snap.key, snap.bridgeEpoch, snap.revision + 1, 21,
            SessionDelta.MessageAppend("tail", "assistant", "active", "one")))
        val streamed = projector.project(snap)
        assertEquals(1, mapped)
        assertSame(initial[0], streamed[0])
        assertSame(initial[1], streamed[1])
        assertSame(initial[2], streamed[2])
        assertEquals(snap.projectChatMessages(), streamed)
        mapped = 0
        val next = original.copy(completedStepCount = 2)
        snap = snap.copy(canonicalMeta = snap.canonicalMeta.copy(turnSummaries = listOf(next)))
        val revised = projector.project(snap)
        assertEquals(0, mapped)
        assertEquals(next, revised[0].turnFeedSummary)
        assertEquals(next, revised[1].turnFeedSummary)
        assertSame(streamed[2], revised[2])
        assertEquals(next, revised[3].turnFeedSummary)
        assertEquals(snap.projectChatMessages(), revised)
        val cleared = snap.copy(canonicalMeta = snap.canonicalMeta.copy(turnSummaries = emptyList()))
        val clearedRows = projector.project(cleared)
        assertTrue(clearedRows.all { it.nativeTurnFeedProjection && it.turnFeedSummary == null })
        val oldRemote = cleared.copy(canonicalMeta = cleared.canonicalMeta.copy(turnSummaries = null))
        assertTrue(projector.project(oldRemote).all { !it.nativeTurnFeedProjection && it.turnFeedSummary == null })
    }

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
        val projector = SessionTranscriptProjection { row, id, approvals, provider, cloud, changes, plans, subagents ->
            maps++
            row.toChatMessage(id, approvals, provider, cloud, changes, plans, subagents)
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

    @Test fun exactStreamingProjectionSharesBothImmutableBackingLists() {
        var snap = snapshot(ProviderId.CODEX, List(1000, ::toolMessage) +
            SessionMessage("tail", "assistant", "", turnId = "active", streaming = true))
            .copy(runState = RunState(RunPhase.RUNNING, "active"))
        val projector = SessionTranscriptProjection()
        val rowsField = SessionTranscriptProjection::class.java.getDeclaredField("rows").apply { isAccessible = true }
        val backingField = SingleRowOverlay::class.java.getDeclaredField("base").apply { isAccessible = true }
        val initial = projector.project(snap)
        snap = snap.applyEnvelope(SessionEventEnvelope(snap.key, snap.bridgeEpoch, snap.revision + 1, 21,
            SessionDelta.MessageAppend("tail", "assistant", "active", "one")))
        val first = projector.project(snap)
        val rawBacking = backingField.get(rowsField.get(projector))
        val renderedBacking = backingField.get(first)
        assertFalse(rawBacking is SingleRowOverlay<*>)
        assertFalse(renderedBacking is SingleRowOverlay<*>)
        var beforeFork = first
        repeat(20) {
            snap = snap.applyEnvelope(SessionEventEnvelope(snap.key, snap.bridgeEpoch, snap.revision + 1, 22L + it,
                SessionDelta.MessageAppend("tail", "assistant", "active", "+")))
            val actual = projector.project(snap)
            assertSame(rawBacking, backingField.get(rowsField.get(projector)))
            assertSame(renderedBacking, backingField.get(actual))
            assertSame(initial.first(), actual.first())
            assertEquals(snap.projectChatMessages(), actual)
            beforeFork = actual
        }
        assertEquals("one", first.last().content)
        val fork = projector.fork()
        snap = snap.applyEnvelope(SessionEventEnvelope(snap.key, snap.bridgeEpoch, snap.revision + 1, 100,
            SessionDelta.MessageAppend("tail", "assistant", "active", " final")))
        val forked = fork.project(snap)
        assertEquals("one" + "+".repeat(20) + " final", forked.last().content)
        assertEquals("one" + "+".repeat(20), beforeFork.last().content)
        assertSame(renderedBacking, backingField.get(forked))
    }

    @Test fun renderedProofRequiresExactPriorListAndNativeOwner() {
        var snap = snapshot(ProviderId.CODEX, listOf(toolMessage(0),
            SessionMessage("tail", "assistant", "", turnId = "active", streaming = true)))
            .copy(runState = RunState(RunPhase.RUNNING, "active"))
        val projector = SessionTranscriptProjection()
        val base = projector.project(snap)
        fun append(delta: String) {
            snap = snap.applyEnvelope(SessionEventEnvelope(snap.key, snap.bridgeEpoch,
                snap.revision + 1, 100, SessionDelta.MessageAppend("tail", "assistant", "active", delta)))
        }
        append("one")
        val first = projector.project(snap)
        assertEquals(1, exactTranscriptChangedIndex(first, base))
        assertNull(exactTranscriptChangedIndex(first, base.toMutableList()))
        assertNull(exactTranscriptChangedIndex(first.toList(), base))

        append("+")
        val second = projector.project(snap)
        assertEquals(1, exactTranscriptChangedIndex(second, first))
        assertNull(exactTranscriptChangedIndex(second, base))

        val changedOwner = projector.project(snap.copy(bridgeEpoch = snap.bridgeEpoch + 1))
        assertNull(exactTranscriptChangedIndex(changedOwner, second))
        assertEquals(second, changedOwner)
    }

    @Test fun exactStreamingDeltaSkipsRepeatedWholeTranscriptFinalizationForEveryLiveProvider() {
        val providers = ProviderId.entries.filter { it != ProviderId.PASEO }
        for (provider in providers) {
            // 1,000 historical rows including repeated turns, tool-only
            // messages, and an initially empty active reply.
            val history = List(1000) { i ->
                toolMessage(i).copy(turnId = "finished-${i / 2}", text = if (i % 3 == 0) "" else "text-$i")
            }
            var snap = snapshot(provider, history +
                SessionMessage("tail", "assistant", "", turnId = "active", streaming = true))
                .copy(runState = RunState(RunPhase.RUNNING, "active"))
            var finalizerRows = 0
            val projector = SessionTranscriptProjection(finalizeRows = { current, rows ->
                finalizerRows += rows.size
                current.finalizeChatMessageRows(rows)
            })
            val initial = projector.project(snap)
            assertEquals(snap.projectChatMessages(), initial)
            for (i in 0 until 48) {
                val delta = if (i % 2 == 0) SessionDelta.MessageAppend("tail", "assistant", "active", "字$i")
                    else SessionDelta.ThoughtAppend("tail", "active", "reason$i")
                val previous = snap
                snap = snap.applyEnvelope(SessionEventEnvelope(snap.key, snap.bridgeEpoch, snap.revision + 1, 100L + i, delta))
                val actual = projector.project(snap)
                assertSame(initial.first(), actual.first())
                assertSame(previous.messages.first(), snap.messages.first())
                assertEquals(snap.projectChatMessages(), actual)
            }
            assertEquals(1001, finalizerRows)
            println("$provider exact streaming full-finalization rows: $finalizerRows versus ${49 * 1001}; 48 local updates")
            // Finish and native turn transitions can change previous footers.
            val done = snap.applyEnvelope(SessionEventEnvelope(snap.key, snap.bridgeEpoch, snap.revision + 1, 200,
                SessionDelta.RunStateChanged(RunState(RunPhase.IDLE))))
            assertEquals(done.projectChatMessages(), projector.project(done))
            assertEquals(2 * 1001, finalizerRows)
        }
    }

    @Test fun skippedFramesDuplicateIdsAndHistoryWindowRevertToFullAuthoritativeProjection() {
        val tail = SessionMessage("same", "assistant", "first", turnId = "active", streaming = true)
        val base = snapshot(ProviderId.CODEX, listOf(tail, tail.copy(text = "second")))
            .copy(runState = RunState(RunPhase.RUNNING, "active"))
        var fullRows = 0
        val projector = SessionTranscriptProjection(finalizeRows = { current, rows ->
            fullRows += rows.size
            current.finalizeChatMessageRows(rows)
        })
        projector.project(base)
        fun append(s: SessionSnapshot, text: String) = s.applyEnvelope(SessionEventEnvelope(s.key,
            s.bridgeEpoch, s.revision + 1, 20, SessionDelta.MessageAppend("same", "assistant", "active", text)))
        val first = append(base, "!")
        assertEquals("first!", first.messages[0].text)
        assertEquals("second", first.messages[1].text)
        assertEquals(first.projectChatMessages(), projector.project(first))
        assertEquals(2, fullRows)
        val missed = append(first, "?")
        val latest = append(missed, ".")
        assertEquals(latest.projectChatMessages(), projector.project(latest))
        assertEquals(4, fullRows)
        val windowed = append(latest, "x").copy(historyWindow = HistoryWindow(3, "same"))
        assertEquals(windowed.projectChatMessages(), projector.project(windowed))
        assertEquals(6, fullRows)
        // Foreign and stale input are still rejected in the real reducer.
        assertSame(windowed, windowed.applyEnvelope(SessionEventEnvelope(windowed.key.copy(conversationId = "other"),
            windowed.bridgeEpoch, windowed.revision + 1, 30, SessionDelta.MessageAppend("same", "assistant", "active", "bad"))))
        assertSame(windowed, windowed.applyEnvelope(SessionEventEnvelope(windowed.key,
            windowed.bridgeEpoch, windowed.revision, 30, SessionDelta.MessageAppend("same", "assistant", "active", "bad"))))
        val shifted = append(windowed, "y").copy(bridgeEpoch = 9)
        assertEquals(shifted.projectChatMessages(), projector.project(shifted))
        assertEquals(8, fullRows)
    }

    @Test fun approvalPayloadChangesAndToolMetadataRemapTheirOwnRows() {
        val rows = listOf(toolMessage(0), toolMessage(1))
        val base = snapshot(ProviderId.AGY, rows)
        var maps = 0
        val projector = SessionTranscriptProjection { row, id, approvals, provider, cloud, changes, plans, subagents ->
            maps++
            row.toChatMessage(id, approvals, provider, cloud, changes, plans, subagents)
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
                SessionMessage("reply", "assistant", "Done", turnId = "active", streaming = false,
                    meta = buildJsonObject { put("replyFinal", false) })
            )).copy(runState = RunState(RunPhase.RUNNING, "active"))
            codex.applySnapshot(base)
            assertTrue(codexStore.messages.value.single().isReplyFragment)
            val finalized = base.copy(revision = 2, runState = RunState(RunPhase.RUNNING, "next"),
                messages = listOf(base.messages.single().copy(meta = buildJsonObject { put("replyFinal", true) })))
            codex.applySnapshot(finalized)
            assertEquals(finalized.projectChatMessages(), codexStore.messages.value)
            assertFalse(codexStore.messages.value.single().isReplyFragment)

            val agyStore = ChatSessionStore()
            val agy = RustAgentChatBackend(ProviderId.AGY, AgclioSessionClient({"http://127.0.0.1:1"}), agyStore, parentScope = scope)
            val files = JsonArray(listOf(buildJsonObject { put("path","/work/file.txt"); put("name","file.txt") }))
            val local = snapshot(ProviderId.AGY, listOf(
                SessionMessage("delivery", "assistant", "", meta = JsonObject(mapOf("presentedFiles" to files)))
            ))
            agy.applySnapshot(local)
            assertFalse((agyStore.messages.value.single().structuredBlocks.single() as StructuredBlock.ArtifactDelivery).agyCloudPresentation)
            val cloud = local.copy(
                revision = 2,
                canonicalMeta = local.canonicalMeta.copy(
                    providerPresentation = SessionProviderPresentation(cloudProjectId = "project"),
                ),
            )
            assertSame(local.messages, cloud.messages)
            agy.applySnapshot(cloud)
            assertEquals(cloud.projectChatMessages(), agyStore.messages.value)
            assertTrue((agyStore.messages.value.single().structuredBlocks.single() as StructuredBlock.ArtifactDelivery).agyCloudPresentation)
        } finally { scope.cancel() }
    }

    @Test fun claudeFoldedChildRemainsFilteredWhileParentChildActivityUpdates() {
        fun parentWithSnippet(snippet: String, ts: Long) = SessionMessage("parent", "assistant", "", toolCalls = listOf(
            ToolRecord("agent-tu", "subagent", "Agent", "running",
                meta = buildJsonObject {
                    put("subagent_type", "Explore")
                    put("description", "Inspect")
                    put("childActivity", buildJsonObject {
                        put("toolCount", 1)
                        put("lastTextSnippet", snippet)
                        put("latestTimestampMs", ts)
                    })
                })
        ), blocks = listOf(MessageBlock.ToolCall("agent-tu")), updatedAtMs = 100)
        val child = SessionMessage("child", "assistant", "Started",
            meta = buildJsonObject { put("foldedIntoParentToolId", "agent-tu") }, updatedAtMs = 150)
        val base = snapshot(ProviderId.CLAUDE, listOf(parentWithSnippet("Started", 150), child))
        var maps = 0
        val projector = SessionTranscriptProjection { row, id, approvals, provider, cloud, changes, plans, subagents ->
            maps++
            row.toChatMessage(id, approvals, provider, cloud, changes, plans, subagents)
        }
        val first = projector.project(base)
        assertEquals(1, first.size)
        val after = base.copy(revision = 2, messages = listOf(parentWithSnippet("Actually finished", 200), child))
        val projected = projector.project(after)
        assertEquals(3, maps)
        assertEquals(after.projectChatMessages(), projected)
        val card = projected.single().structuredBlocks.filterIsInstance<StructuredBlock.SubagentActivity>().single()
        assertTrue(card.resultSummary.contains("Actually finished"))
    }

    @Test fun exactEpochRuntimeAndConversationScopeClearPriorRows() {
        val base = snapshot(ProviderId.OPENCODE, listOf(toolMessage(0)))
        var maps = 0
        val projector = SessionTranscriptProjection { row, id, approvals, provider, cloud, changes, plans, subagents ->
            maps++
            row.toChatMessage(id, approvals, provider, cloud, changes, plans, subagents)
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
