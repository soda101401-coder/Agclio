package ai.antigem.data.agent.opencode

import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.MetricValue
import ai.antigem.domain.model.StructuredBlock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class OpenCodeProjectionCacheTest {
    private fun obj(text: String) = Json.parseToJsonElement(text).jsonObject
    private fun replies(transcript: OpenCodeTranscript) =
        transcript.toChatMessages("chat").filter { it.role == MessageRole.ASSISTANT }

    @Test
    fun nativeEditMetadataSuppliesPatchAndCounts() {
        val transcript = OpenCodeTranscript("chat")
        transcript.loadHistory(listOf(obj("""{"id":"a","type":"assistant","time":{"created":1,"completed":2},"content":[
            {"type":"tool","id":"w","name":"edit","state":{"status":"completed","input":{"path":"/tmp/sample.txt"},"metadata":{"metadata":{"files":[{"file":"sample.txt","patch":"@@ -2,1 +2,1 @@\n-beta\n+delta","status":"modified","additions":1,"deletions":1}]}}}}
        ]}""")), false)
        val entry = replies(transcript).single().structuredBlocks.filterIsInstance<StructuredBlock.FileDiff>().single().entries.single()
        assertEquals("/tmp/sample.txt", entry.path)
        assertEquals(1, entry.addedLines)
        assertEquals(1, entry.removedLines)
        assertEquals("@@ -2,1 +2,1 @@\n-beta\n+delta", entry.diffPreview)
    }

    @Test
    fun nativeReadOffsetAndToolTitleAreProjectedFromStructuredFields() {
        val transcript = OpenCodeTranscript("chat")
        transcript.loadHistory(listOf(obj("""{"id":"a","type":"assistant","time":{"created":1,"completed":2},"content":[
            {"type":"tool","id":"r","name":"read","state":{"status":"completed","title":"Inspect fixture header","input":{"path":"/tmp/sample.txt","offset":2,"limit":1}}}
        ]}""")), false)
        val tool = replies(transcript).single().toolCalls.single()
        assertEquals("Inspect fixture header", tool.actionTitle)
        assertEquals(mapOf("/tmp/sample.txt" to 2L), tool.fileLineNumbers)
    }

    @Test
    fun completedRepliesReusedDuringLiveDeltaAndLateEventsInvalidateThem() {
        val transcript = OpenCodeTranscript("chat")
        transcript.loadHistory(listOf(
            obj("""{"id":"p1","type":"user","time":{"created":1},"text":"First"}"""),
            obj("""{"id":"a1","type":"assistant","time":{"created":2,"completed":3},"content":[{"type":"text","text":"Old"}]}"""),
            obj("""{"id":"p2","type":"user","time":{"created":4},"text":"Next"}"""),
            obj("""{"id":"a2","type":"assistant","time":{"created":5},"content":[{"type":"text","text":"Live"}]}""")
        ), true)
        val first = replies(transcript)
        transcript.apply("session.text.delta", obj("""{"assistantMessageID":"a2","delta":" delta"}"""))
        val second = replies(transcript)
        assertSame(first[0], second[0])
        assertEquals("Live delta", second[1].content)
        transcript.apply("session.text.ended", obj("""{"assistantMessageID":"a1","text":"Edited"}"""))
        val third = replies(transcript)
        assertNotSame(first[0], third[0])
        assertEquals("Edited", third[0].content)
    }

    @Test
    fun pendingQuestionReprojectsOnlyTheAffectedReplies() {
        val transcript = OpenCodeTranscript("chat")
        transcript.loadHistory(listOf(
            obj("""{"id":"p1","type":"user","time":{"created":1},"text":"First"}"""),
            obj("""{"id":"a1","type":"assistant","time":{"created":2,"completed":3},"content":[{"type":"text","text":"Old"}]}"""),
            obj("""{"id":"p2","type":"user","time":{"created":4},"text":"Second"}"""),
            obj("""{"id":"a2","type":"assistant","time":{"created":5,"completed":6},"content":[{"type":"tool","id":"asking","name":"question","state":{"status":"running"}}]}"""),
            obj("""{"id":"p3","type":"user","time":{"created":7},"text":"Now"}"""),
            obj("""{"id":"a3","type":"assistant","time":{"created":8},"content":[{"type":"text","text":"Live"}]}"""),
        ), true)
        val before = replies(transcript)
        val linked = OpenCodeTranscript.Form("linked", "chat", "Earlier question",
            listOf(obj("""{"key":"answer","type":"string","title":"Continue?"}""")),
            obj("""{"kind":"question","tool":{"id":"asking"}}"""))
        val unlinked = OpenCodeTranscript.Form("unlinked", "chat", "Current question",
            listOf(obj("""{"key":"answer","type":"string","title":"Specify"}""")),
            obj("""{"kind":"question"}"""))
        transcript.addForm(linked)
        transcript.addForm(unlinked)

        val pending = replies(transcript)
        assertSame(before[0], pending[0])
        assertEquals(listOf("linked"), pending[1].structuredBlocks.filterIsInstance<StructuredBlock.InteractionRequest>().map { it.nativeEventId })
        assertEquals(listOf("unlinked"), pending[2].structuredBlocks.filterIsInstance<StructuredBlock.InteractionRequest>().map { it.nativeEventId })
        assertEquals(listOf("answer"), linked.questionKeys)
        assertEquals(listOf("answer"), unlinked.questionKeys)
        assertTrue(pending[2].structuredBlocks.filterIsInstance<StructuredBlock.Text>().single().isIntermediate)

        transcript.apply("session.text.delta", obj("""{"assistantMessageID":"a3","delta":" delta"}"""))
        val streaming = replies(transcript)
        assertSame(before[0], streaming[0])
        assertTrue(streaming[2].content.contains("Live delta"))
        transcript.removeForm("linked")
        transcript.removeForm("unlinked")
        val dismissed = replies(transcript)
        assertSame(before[0], dismissed[0])
        assertEquals(listOf("tool:asking"), dismissed[1].structuredBlocks.filterIsInstance<StructuredBlock.InteractionRequest>().map { it.nativeEventId })
        assertTrue(dismissed[2].structuredBlocks.none { it is StructuredBlock.InteractionRequest })
    }

    @Test
    fun permissionAndEndTurnInvalidateCachedToolState() {
        val transcript = OpenCodeTranscript("chat")
        transcript.loadHistory(listOf(
            obj("""{"id":"a1","type":"assistant","time":{"created":1},"content":[{"type":"tool","id":"tool","name":"bash","state":{"status":"running"}}]}"""),
            obj("""{"id":"p2","type":"user","time":{"created":2},"text":"Next"}""")
        ), true)
        val first = replies(transcript).single()
        assertEquals("RUNNING", first.toolCalls.single().status)
        transcript.apply("permission.asked", obj("""{"id":"perm","source":{"id":"tool","messageID":"a1"}}"""))
        val approval = replies(transcript).single()
        assertEquals("PENDING_APPROVAL", approval.toolCalls.single().status)
        transcript.removePermission("perm", false)
        assertEquals("RUNNING", replies(transcript).single().toolCalls.single().status)
        transcript.apply("session.execution.interrupted", obj("{}"))
        assertEquals("TERMINATED", replies(transcript).single().toolCalls.single().status)
    }

    @Test
    fun nativeTurnOutcomeSurvivesStepErrorAndStoredHistoryReload() {
        val outcomes = mapOf(
            "interrupted" to AgentRunPhase.INTERRUPTED,
            "succeeded" to AgentRunPhase.COMPLETED,
            "failed" to AgentRunPhase.FAILED
        )
        val prompt = obj("""{"id":"p1","type":"user","time":{"created":1},"text":"Start"}""")
        for ((outcome, expected) in outcomes) {
            val transcript = OpenCodeTranscript("chat")
            transcript.loadHistory(listOf(prompt), false)
            transcript.executionTurnId = "native-turn"
            transcript.apply("session.execution.started", obj("""{"sessionID":"chat"}"""))
            transcript.apply("session.step.started", obj("""{"assistantMessageID":"a1","started":2}"""))
            val error = if (outcome == "interrupted") {
                """{"type":"aborted","message":"Step interrupted"}"""
            } else {
                """{"type":"unknown","message":"Provider step failed"}"""
            }
            transcript.apply("session.step.failed", obj("""{"assistantMessageID":"a1","error":$error}"""))
            val active = transcript.buildRunSnapshot("chat")
            assertTrue(active.isActive)
            assertFalse(active.terminalConfirmed)
            val data = when (outcome) {
                "interrupted" -> obj("""{"sessionID":"chat","reason":"user"}""")
                "failed" -> obj("""{"sessionID":"chat","error":$error}""")
                else -> obj("""{"sessionID":"chat"}""")
            }
            transcript.apply("session.execution.$outcome", data)
            val stored = obj("""{"id":"a1","type":"assistant","time":{"created":2,"completed":3},"error":$error}""")
            repeat(2) { pass ->
                if (pass == 1) assertTrue(transcript.mergeRecentHistory(listOf(prompt, stored)))
                val result = transcript.buildRunSnapshot("chat")
                assertEquals(outcome, expected, result.phase)
                assertEquals("native-turn", result.turnId)
                assertTrue(result.terminalConfirmed)
                assertTrue(replies(transcript).single().structuredBlocks.any { it is StructuredBlock.ErrorDetail })
            }
            transcript.executionTurnId = "next-native-turn"
            transcript.apply("session.execution.started", obj("""{"sessionID":"chat"}"""))
            assertEquals(AgentRunPhase.WAITING_MODEL, transcript.buildRunSnapshot("chat").phase)
            assertFalse(transcript.buildRunSnapshot("chat").terminalConfirmed)
        }
    }

    @Test
    fun historyOnlyStepErrorDoesNotConfirmNativeTurnFailure() {
        val transcript = OpenCodeTranscript("chat")
        transcript.loadHistory(listOf(obj("""{"id":"a1","type":"assistant","time":{"created":2,"completed":3},
            "error":{"type":"unknown","message":"Provider step failed"}}""")), false)
        val result = transcript.buildRunSnapshot("chat")
        assertEquals(AgentRunPhase.FAILED, result.phase)
        assertFalse(result.terminalConfirmed)
    }

    @Test
    fun inferredStopRemainsUnconfirmedUntilNativeResultArrives() {
        val transcript = OpenCodeTranscript("chat")
        transcript.executionTurnId = "native-turn"
        transcript.apply("session.execution.started", obj("""{"sessionID":"chat"}"""))
        transcript.apply("session.step.started", obj("""{"assistantMessageID":"a1","started":2}"""))
        transcript.apply("session.step.failed", obj("""{"assistantMessageID":"a1","error":
            {"type":"aborted","message":"Step interrupted"}}"""))
        transcript.endInterruptedTurn(nativeConfirmed = false)
        assertFalse(transcript.isTurnActive)
        val inferred = transcript.buildRunSnapshot("chat")
        assertEquals(AgentRunPhase.FAILED, inferred.phase)
        assertEquals("native-turn", inferred.turnId)
        assertFalse(inferred.terminalConfirmed)
        transcript.apply("session.execution.interrupted", obj("""{"sessionID":"chat","reason":"user"}"""))
        val native = transcript.buildRunSnapshot("chat")
        assertEquals(inferred.copy(
            phase = AgentRunPhase.INTERRUPTED,
            updatedAtMs = native.updatedAtMs,
            terminalConfirmed = true,
        ), native)

        val noStepError = OpenCodeTranscript("chat")
        noStepError.executionTurnId = "other-turn"
        noStepError.apply("session.execution.started", obj("""{"sessionID":"chat"}"""))
        noStepError.endInterruptedTurn(nativeConfirmed = false)
        assertEquals(AgentRunPhase.INTERRUPTED, noStepError.buildRunSnapshot("chat").phase)
        assertFalse(noStepError.buildRunSnapshot("chat").terminalConfirmed)
    }

    @Test
    fun rejectedPromptEndsLocalTurnWithoutWaitingForNativeEvent() {
        val transcript = OpenCodeTranscript("chat")
        transcript.addLocalPrompt("p1", "First", emptyList())
        assertTrue(transcript.isTurnActive)
        assertEquals(AgentRunPhase.WAITING_MODEL, transcript.buildRunSnapshot("chat").phase)

        transcript.failLocalPrompt("p1", "OpenCode did not receive the message", "Location not found")
        assertFalse(transcript.isTurnActive)
        assertFalse(transcript.isWaitingOnModel)
        assertNull(transcript.userMessage("p1"))
        assertEquals(AgentRunPhase.FAILED, transcript.buildRunSnapshot("chat").phase)
        assertTrue(replies(transcript).none { it.isStreaming })

        // A second send after the failure must start a new turn, not enter the native inbox.
        transcript.addLocalPrompt("p2", "Try again", emptyList())
        assertTrue(transcript.isTurnActive)
        assertEquals(AgentRunPhase.WAITING_MODEL, transcript.buildRunSnapshot("chat").phase)
        transcript.failLocalPrompt("p2", "OpenCode did not receive the message", "Location not found")
        assertFalse(transcript.isTurnActive)
        assertEquals(AgentRunPhase.FAILED, transcript.buildRunSnapshot("chat").phase)
    }

    @Test
    fun runSnapshotUsesLatestPromptTailInEncounterOrder() {
        val transcript = OpenCodeTranscript("chat")
        transcript.loadHistory(listOf(
            obj("""{"id":"old","type":"assistant","time":{"created":1},"content":[
                {"type":"tool","id":"old-tool","name":"read","state":{"status":"running"}}
            ]}"""),
            obj("""{"id":"prompt","type":"user","time":{"created":2},"text":"Next"}"""),
            obj("""{"id":"first","type":"assistant","time":{"created":3},"content":[
                {"type":"tool","id":"shell","name":"bash","state":{"status":"running","input":{"command":"echo first"}}}
            ]}"""),
            obj("""{"id":"latest","type":"assistant","time":{"created":4},"content":[
                {"type":"tool","id":"file","name":"read","state":{"status":"running","input":{"filePath":"/tmp/latest.txt"}}}
            ]}""")
        ), true)
        val snapshot = transcript.buildRunSnapshot("chat")
        assertEquals(3L, snapshot.startedAtMs)
        assertEquals("latest.txt", snapshot.targetObject)
        assertEquals(listOf(1, 1), snapshot.operationCounts.map { it.count })

        transcript.addLocalPrompt("next", "Waiting for the next reply", emptyList())
        val next = transcript.buildRunSnapshot("chat")
        assertNull(next.startedAtMs)
        assertTrue(next.operationCounts.isEmpty())
    }

    @Test
    fun runSnapshotWithoutPromptKeepsLoadedAssistantTail() {
        val transcript = OpenCodeTranscript("chat")
        transcript.loadHistory(listOf(
            obj("""{"id":"a","type":"assistant","time":{"created":12},"content":[]}"""),
            obj("""{"id":"summary","type":"summary","time":{"created":13}}"""),
            obj("""{"id":"b","type":"assistant","time":{"created":14},"content":[]}""")
        ), false)
        assertEquals(12L, transcript.buildRunSnapshot("chat").startedAtMs)
    }

    @Test
    fun textBeforeToolIsIntermediateAndLastTextIsFinal() {
        val transcript = OpenCodeTranscript("chat")
        transcript.loadHistory(listOf(obj("""{"id":"a","type":"assistant","time":{"created":1,"completed":2},"content":[
            {"type":"text","text":"Before"},{"type":"tool","id":"t","name":"bash","state":{"status":"completed"}},
            {"type":"text","text":"After"}
        ]}""")), false)
        val blocks = replies(transcript).single().structuredBlocks.filterIsInstance<StructuredBlock.Text>()
        assertEquals(listOf(true, false), blocks.map { it.isIntermediate })
        assertEquals(listOf(false, true), blocks.map { it.isFinal })
    }

    @Test
    fun completedCompactionDoesNotReusePreCompactionAssistantTokens() {
        val t = OpenCodeTranscript("chat")
        val old = obj("""{"id":"old","type":"assistant","time":{"created":10,"completed":12},"tokens":{"input":1000}}""")
        val summary = obj("""{"id":"compact","type":"compaction","status":"completed","time":{"created":15},"text":"summary"}""")
        t.loadHistory(listOf(old), false)
        assertEquals(1000, t.buildContextWindowState().currentTokens.value)
        t.apply("session.compaction.started", obj("{}"), 15)
        t.apply("session.compaction.ended", obj("""{"tokens":{"input":5000}}"""), 20)
        assertNull(t.buildContextWindowState().currentTokens.value)
        val epoch = checkNotNull(t.postCompactionContext)
        t.postCompactionContext = epoch.copy(usage = MetricValue.estimated(80))
        assertEquals(80, t.buildContextWindowState().currentTokens.value)
        t.loadHistory(listOf(old, summary), false)
        assertEquals(80, t.buildContextWindowState().currentTokens.value)
        t.apply("session.step.ended", obj("""{"assistantMessageID":"old","tokens":{"input":1000}}"""))
        assertEquals(80, t.buildContextWindowState().currentTokens.value)
        t.apply("session.step.started", obj("""{"assistantMessageID":"next","started":20}"""))
        t.apply("session.step.ended", obj("""{"assistantMessageID":"next","tokens":{"input":90}}"""))
        assertNull(t.postCompactionContext)
        assertEquals(90, t.buildContextWindowState().currentTokens.value)
        t.reset("other")
        assertNull(t.postCompactionContext)
    }

    @Test
    fun reconnectMergesNativeListsWithoutRevertingRealtimeInteractions() {
        val t = OpenCodeTranscript("chat")
        val read = OpenCodeTranscript.InteractionRead().also { t.interactionRead = it }
        val stored = permission("earlier")
        val completed = permission("done")
        val live = obj("""{"id":"new","sessionID":"chat","action":"shell"}""")
        t.apply("permission.asked", live)
        t.apply("permission.replied", obj("""{"requestID":"done","sessionID":"chat","reply":"once"}"""))
        t.apply("form.created", obj("""{"form":{"id":"new","sessionID":"chat","title":"new"}}"""))
        t.apply("form.cancelled", obj("""{"formID":"done","sessionID":"chat"}"""))

        t.loadHistory(emptyList(), active = false, preserveInteractions = true)
        assertTrue(t.restoreInteractions(read, listOf(stored, completed), listOf(
            OpenCodeTranscript.Form("earlier", "chat", "earlier", emptyList()),
            OpenCodeTranscript.Form("done", "chat", "done", emptyList()),
        )))
        assertEquals(setOf("earlier", "new"), t.pendingPermissions.keys)
        assertEquals(setOf("earlier", "new"), t.pendingForms.keys)

        val invalidated = OpenCodeTranscript.InteractionRead().also { t.interactionRead = it }
        t.reset("another-chat")
        assertFalse(t.restoreInteractions(invalidated, listOf(stored), emptyList()))
        assertTrue(t.pendingPermissions.isEmpty())
    }

    @Test
    fun idleFailedRecoveryDoesNotKeepUntouchedOldCards() {
        val t = OpenCodeTranscript("chat")
        t.addPermission(permission("old"))
        t.addForm(OpenCodeTranscript.Form("old", "chat", "old", emptyList()))
        val read = OpenCodeTranscript.InteractionRead().also { t.interactionRead = it }
        t.addPermission(permission("live"))
        t.addForm(OpenCodeTranscript.Form("live", "chat", "live", emptyList()))
        t.loadHistory(emptyList(), active = false, preserveInteractions = true)
        assertTrue(t.restoreInteractions(read, null, null, active = false))
        assertEquals(setOf("live"), t.pendingPermissions.keys)
        assertEquals(setOf("live"), t.pendingForms.keys)
        t.loadHistory(emptyList(), active = false)
        assertTrue(t.pendingPermissions.isEmpty())
        assertTrue(t.pendingForms.isEmpty())
    }

    private fun permission(id: String) = OpenCodeTranscript.Permission(
        id, "chat", "shell", emptyList(), emptyList(), null, null, obj("{}"),
    )
}
