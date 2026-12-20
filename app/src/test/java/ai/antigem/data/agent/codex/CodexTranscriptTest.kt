package ai.antigem.data.agent.codex

import ai.antigem.data.agent.opencode.obj
import ai.antigem.data.agent.opencode.str
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.domain.model.ToolSemanticCategory
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Replays real Codex app-server traffic (recorded from codex-cli 0.167 on a live account) through [CodexTranscript]:
 * the model of each reply, its token card, the thinking block, a chat reopened from history, and a review.
 */
class CodexTranscriptTest {

    private fun resource(name: String): String =
        requireNotNull(javaClass.classLoader!!.getResource("codex/$name")) {
            "Missing recorded Codex fixture: app/src/test/resources/codex/$name; recover the original sanitized recording before accepting this regression test."
        }.readText()

    private fun replay(t: CodexTranscript, file: String, skipLast: Int = 0) {
        val lines = resource(file).lines().filter { it.isNotBlank() }
        for (line in lines.dropLast(skipLast)) {
            val o = CodexJson.parseToJsonElement(line).obj()!!
            t.apply(o.str("method")!!, o["params"].obj()!!)
        }
    }

    private fun threadOf(file: String): String {
        val first = CodexJson.parseToJsonElement(resource(file).lines().first { it.isNotBlank() }).obj()!!["params"].obj()!!
        return first.str("threadId") ?: first["thread"].obj().str("id")!!
    }

    private fun replies(messages: List<ChatMessage>) = messages.filter { it.role == MessageRole.ASSISTANT }

    @Test
    fun liveTurnsShowTheModelTheyRanOnAfterASwitch() {
        val tid = threadOf("live_model_switch.jsonl")
        val t = CodexTranscript(tid)
        // the chat was on gpt-5.6-luna before (its last turn), then the user switched models per turn
        t.model = "gpt-5.6-luna"
        replay(t, "live_model_switch.jsonl")
        assertFalse("no turn may stay running", t.isTurnActive)
        val replies = replies(t.toChatMessages(tid, emptySet(), null))
        assertEquals(listOf("gpt-6-luna", "gpt-5.6-terra"), replies.map { it.modelId })
        for (r in replies) {
            assertNotNull("each finished reply has its token card", r.tokenUsage)
            val usage = r.tokenUsage!!
            assertEquals(r.modelId, usage.model)
            assertTrue(usage.totalTokens > 0)
            assertTrue(usage.outputTokens > 0)
        }
    }

    @Test
    fun reasoningSummaryBecomesTheThinkingBlock() {
        val tid = threadOf("live_model_switch.jsonl")
        val t = CodexTranscript(tid)
        replay(t, "live_model_switch.jsonl")
        val replies = replies(t.toChatMessages(tid, emptySet(), null))
        assertTrue(replies[0].content.contains("<!-- thought -->"))
        assertTrue(replies[0].thoughtText!!.contains("Calculating flock size"))
        assertTrue(replies[1].thoughtText!!.contains("Calculating final quantities"))
        // the answer itself follows the thinking
        assertTrue(replies[0].content.trim().endsWith("18"))
    }

    @Test
    fun thinkingStreamsWhileTheTurnRuns() {
        val tid = threadOf("live_model_switch.jsonl")
        val t = CodexTranscript(tid)
        val lines = resource("live_model_switch.jsonl").lines().filter { it.isNotBlank() }
        // stop right after the first summary delta: the thought is open and marked streaming
        val cut = lines.indexOfFirst { it.contains("item/reasoning/summaryTextDelta") }
        for (line in lines.take(cut + 1)) {
            val o = CodexJson.parseToJsonElement(line).obj()!!
            t.apply(o.str("method")!!, o["params"].obj()!!)
        }
        assertTrue(t.isTurnActive)
        val last = replies(t.toChatMessages(tid, emptySet(), null)).last()
        assertTrue(last.isStreaming)
        assertTrue(last.content.contains("<!-- thought:streaming -->"))
    }

    @Test
    fun reopenedChatKeepsModelsAndTokenCards() {
        val stored = CodexJson.parseToJsonElement(resource("history_turns.json")) as JsonArray
        val meta = CodexBridgeClient.parseTurnsMeta(CodexJson.parseToJsonElement(resource("history_meta.json")).obj())
        val t = CodexTranscript("thread")
        // history comes newest first
        t.loadHistory(stored.mapNotNull { it.obj() }.asReversed(), active = false)
        t.applyMeta(meta)
        val replies = replies(t.toChatMessages("thread", emptySet(), null))
        assertEquals(listOf("gpt-6-luna", "gpt-5.6-luna", "gpt-6-luna", "gpt-5.6-terra"), replies.map { it.modelId })
        for (r in replies) {
            val usage = r.tokenUsage
            assertNotNull("a reopened chat still shows the token card", usage)
            assertEquals(r.modelId, usage!!.model)
            assertTrue(usage.totalTokens > 0 && usage.durationMs > 0)
        }
        // the numbers are Codex's own record of the turn
        val firstTurn = (stored.last() as JsonObject).str("id")!!
        assertEquals(meta[firstTurn]!!.usage!!.totalTokens, replies[0].tokenUsage!!.totalTokens)
        // and history alone (no record available) still renders, without cards
        val plain = CodexTranscript("thread").apply { loadHistory(stored.mapNotNull { it.obj() }.asReversed(), active = false) }
        assertEquals(4, replies(plain.toChatMessages("thread", emptySet(), null)).size)
    }

    @Test
    fun reviewEndsAlthoughItsInnerTurnNeverReportsCompletion() {
        val tid = threadOf("live_review.jsonl")
        val t = CodexTranscript(tid)
        replay(t, "live_review.jsonl")
        assertFalse(t.isTurnActive)
        val text = t.toChatMessages(tid, emptySet(), null).joinToString("\n") { it.content }
        assertTrue(text.contains("Yes, 2 + 2 = 4."))
    }

    @Test
    fun idleThreadSettlesARunningTurn() {
        val tid = threadOf("live_review.jsonl")
        val t = CodexTranscript(tid)
        // the last event (turn/completed) never came
        replay(t, "live_review.jsonl", skipLast = 1)
        assertTrue(t.buildRunSnapshot(tid).isActive)
        t.settleAll()
        assertFalse(t.isTurnActive)
        val recovered = t.buildRunSnapshot(tid)
        assertEquals(AgentRunPhase.IDLE, recovered.phase)
        assertFalse(recovered.terminalConfirmed)
        val reply = replies(t.toChatMessages(tid, emptySet(), null)).single {
            it.content.contains("Yes, 2 + 2 = 4.")
        }
        assertFalse(reply.isStreaming)

        val terminal = CodexJson.parseToJsonElement(
            resource("live_review.jsonl").lineSequence().last { it.isNotBlank() }
        ).obj()!!
        assertEquals("turn/completed", terminal.str("method"))
        t.apply("turn/completed", terminal["params"].obj()!!)
        val completed = t.buildRunSnapshot(tid)
        assertEquals(AgentRunPhase.COMPLETED, completed.phase)
        assertTrue(completed.terminalConfirmed)
    }

    /**
     * Recorded: a chat whose second reply was streaming when its history was read (Codex had saved only the prompt of
     * that turn). Coming back to the chat must keep what was streamed so far, and end with the whole answer.
     */
    @Test
    fun comingBackMidReplyKeepsWhatWasStreamedSoFar() {
        val rec = CodexJson.parseToJsonElement(resource("midturn.json")).obj()!!
        val tid = rec.str("thread")!!
        val events = (rec["events"] as JsonArray).mapNotNull { it.obj() }
        val upTo = rec["snapshot_after"].toString().toInt()
        val t = CodexTranscript(tid)
        // what the app saw live before the chat's history was read again
        for (e in events.take(upTo)) t.apply(e.str("method")!!, e["params"].obj()!!)
        val streamedSoFar = replies(t.toChatMessages(tid, emptySet(), null)).last().content
        assertTrue("the reply had started", streamedSoFar.isNotBlank())
        // the stored history at that moment: the running turn has only the prompt
        val snapshot = (rec["snapshot"] as JsonArray).mapNotNull { it.obj() }.asReversed()
        val running = snapshot.last()
        assertEquals("inProgress", running.str("status"))
        assertTrue((running["items"] as JsonArray).none { it.obj().str("type") == "agentMessage" })
        t.loadHistory(snapshot, active = true)
        val afterReload = t.toChatMessages(tid, emptySet(), null)
        assertEquals("both prompts are there", 2, afterReload.count { it.role == MessageRole.USER })
        assertEquals("the answer so far is kept", streamedSoFar, replies(afterReload).last().content)
        // the rest of the reply streams in, and the result is the whole answer Codex saved
        for (e in events.drop(upTo)) t.apply(e.str("method")!!, e["params"].obj()!!)
        assertFalse(t.isTurnActive)
        val finalText = (rec["final"] as JsonArray).first().obj()!!["items"].let { items ->
            (items as JsonArray).mapNotNull { it.obj() }.first { it.str("type") == "agentMessage" }.str("text")!!
        }
        assertEquals(finalText.trim(), replies(t.toChatMessages(tid, emptySet(), null)).last().content.trim())
    }

    @Test
    fun finishedHistoryReplacesWhatWasSeenLive() {
        val rec = CodexJson.parseToJsonElement(resource("midturn.json")).obj()!!
        val tid = rec.str("thread")!!
        val events = (rec["events"] as JsonArray).mapNotNull { it.obj() }
        val t = CodexTranscript(tid)
        for (e in events.take(rec["snapshot_after"].toString().toInt())) t.apply(e.str("method")!!, e["params"].obj()!!)
        // the reply ended meanwhile: the stored history is complete and is shown as is
        t.loadHistory((rec["final"] as JsonArray).mapNotNull { it.obj() }.asReversed(), active = false)
        assertFalse(t.isTurnActive)
        assertEquals(2, replies(t.toChatMessages(tid, emptySet(), null)).size)
    }

    @Test
    fun usageRepeatedOnResumeDoesNotOpenATurn() {
        val tid = threadOf("live_model_switch.jsonl")
        val t = CodexTranscript(tid)
        // the first usage event recorded is that of an older turn, repeated when the chat was resumed
        val first = CodexJson.parseToJsonElement(resource("live_model_switch.jsonl").lines().first { it.contains("thread/tokenUsage/updated") }).obj()!!
        t.apply(first.str("method")!!, first["params"].obj()!!)
        assertFalse(t.isTurnActive)
        assertTrue(t.toChatMessages(tid, emptySet(), null).isEmpty())
    }

    @Test
    fun structuredBlocksLiveUsageReasoningSeparationAndSnapshots() {
        val tid = "thr_struct"
        val t = CodexTranscript(tid)
        t.model = "gpt-5.6-codex"
        fun apply(method: String, json: String): Boolean =
            t.apply(method, CodexJson.parseToJsonElement(json).obj()!!)

        apply("turn/started", """{"threadId":"$tid","turn":{"id":"turn_1","status":"inProgress"}}""")
        apply("item/completed", """{"threadId":"$tid","turnId":"turn_1","item":{"id":"r1","type":"reasoning","summary":["Inspecting repository"]}}""")
        apply("item/completed", """{"threadId":"$tid","turnId":"turn_1","item":{"id":"m1","type":"agentMessage","phase":"commentary","text":"Let me check the files first."}}""")
        apply("item/completed", """{"threadId":"$tid","turnId":"turn_1","item":{"id":"cmd1","type":"commandExecution","command":"ls -la","status":"completed","exitCode":0,"aggregatedOutput":"README.md"}}""")
        apply("item/completed", """{"threadId":"$tid","turnId":"turn_1","item":{"id":"fc1","type":"fileChange","status":"completed","changes":[{"path":"/repo/Main.kt","kind":{"type":"modify"},"diff":"@@ -1 +1 @@\n-old\n+new"}]}}""")
        apply("turn/plan/updated", """{"threadId":"$tid","turnId":"turn_1","plan":[{"step":"Inspect","status":"completed"},{"step":"Edit","status":"inProgress"}]}""")
        apply("item/completed", """{"threadId":"$tid","turnId":"turn_1","item":{"id":"sub1","type":"collabAgentToolCall","tool":"spawnAgent","status":"completed","receiverThreadIds":["child"],"agentsStates":{"child":{"status":"running"}},"prompt":"Audit tests","agentRole":"reviewer"}}""")
        apply("item/completed", """{"threadId":"$tid","turnId":"turn_1","item":{"id":"unk1","type":"futureEvent","summary":"custom payload"}}""")

        val usageChanged = apply(
            "thread/tokenUsage/updated",
            """{"threadId":"$tid","turnId":"turn_1","tokenUsage":{"modelContextWindow":200000,"total":{"inputTokens":1200,"cachedInputTokens":200,"cacheWriteInputTokens":50,"outputTokens":40,"reasoningOutputTokens":15,"totalTokens":1290},"last":{"inputTokens":1200,"cachedInputTokens":200,"cacheWriteInputTokens":50,"outputTokens":40,"reasoningOutputTokens":15,"totalTokens":1290}}}"""
        )
        assertTrue("live tokenUsage updates should trigger UI emit", usageChanged)
        assertTrue(t.isTurnActive)

        val liveMsg = replies(t.toChatMessages(tid, emptySet(), null)).single()
        assertTrue(liveMsg.isStreaming)
        assertNotNull("live tokenUsage should be visible during active turn", liveMsg.tokenUsage)
        val liveTurn = liveMsg.turnUsage!!
        assertTrue(liveTurn.isLive)
        assertEquals(1000, liveTurn.inputTokens)
        assertEquals(200, liveTurn.cacheReadTokens)
        assertEquals(50, liveTurn.cacheWriteTokens)
        assertEquals(25, liveTurn.outputTokens)
        assertEquals(15, liveTurn.reasoningTokens)
        assertEquals(1, liveTurn.requestCount)

        val blocks = liveMsg.structuredBlocks
        assertTrue(blocks.any { it is StructuredBlock.Thinking && it.text.contains("Inspecting repository") })
        assertTrue(blocks.any { it is StructuredBlock.Text && it.isIntermediate && !it.isFinal })
        assertTrue(blocks.any { it is StructuredBlock.ToolExecution && it.toolCall.command == "ls -la" })
        assertTrue(blocks.any { it is StructuredBlock.FileDiff && it.entries.single().path == "/repo/Main.kt" })
        assertTrue(blocks.any { it is StructuredBlock.PlanProgress && it.steps.size == 2 && it.completedCount == 1 })
        assertTrue(blocks.any { it is StructuredBlock.SubagentActivity && it.role == "reviewer" })
        assertTrue(blocks.any { it is StructuredBlock.RawEventFallback && it.eventType == "futureEvent" })

        val runSnap = t.buildRunSnapshot(tid)
        assertTrue(runSnap.isActive)
        assertEquals(2, runSnap.totalSteps)
        assertEquals(1, runSnap.completedSteps)
        assertEquals(1, runSnap.activeSubagentCount)
        assertTrue(runSnap.operationCounts.isNotEmpty())

        val ctx = t.buildContextWindowState()
        assertEquals(1200, ctx.currentTokens.value)
        assertEquals(200000, ctx.maxContextTokens.value)
        assertNotNull(ctx.usageFraction)

        val session = t.buildSessionUsageSummary(tid)
        assertEquals(1000L, session.totalInputTokens)
        assertEquals(25L, session.totalOutputTokens)
        assertEquals(15L, session.totalReasoningTokens)
        assertEquals(1, session.totalRequests)
        assertEquals(1, session.modelRecords.size)

        apply("turn/completed", """{"threadId":"$tid","turn":{"id":"turn_1","status":"completed","durationMs":1500}}""")
        val doneMsg = replies(t.toChatMessages(tid, emptySet(), null)).single()
        assertFalse(doneMsg.turnUsage!!.isLive)
        assertEquals(AgentRunPhase.COMPLETED, t.buildRunSnapshot(tid).phase)
    }

    @Test
    fun messagePhaseMapsCommentaryPartialFinalAndNullInLiveAndHistory() {
        val tid = "thr_phase"
        val live = CodexTranscript(tid)
        fun apply(method: String, json: String) = live.apply(method, CodexJson.parseToJsonElement(json).obj()!!)

        apply("turn/started", """{"threadId":"$tid","turn":{"id":"t1","status":"inProgress"}}""")
        apply("item/completed", """{"threadId":"$tid","turnId":"t1","item":{"id":"m_comm","type":"agentMessage","phase":"commentary","text":"Checking files"}}""")
        apply("item/completed", """{"threadId":"$tid","turnId":"t1","item":{"id":"m_part","type":"agentMessage","phase":"partial_answer","text":"First part of answer"}}""")
        apply("item/completed", """{"threadId":"$tid","turnId":"t1","item":{"id":"m_null","type":"agentMessage","text":"Legacy model text"}}""")
        apply("item/completed", """{"threadId":"$tid","turnId":"t1","item":{"id":"m_final","type":"agentMessage","phase":"final_answer","text":"Final answer"}}""")
        apply("turn/completed", """{"threadId":"$tid","turn":{"id":"t1","status":"completed"}}""")

        fun assertPhaseBlocks(msg: ChatMessage) {
            val texts = msg.structuredBlocks.filterIsInstance<StructuredBlock.Text>().associateBy { it.id }
            val comm = texts["m_comm"]!!
            assertTrue(comm.isIntermediate)
            assertFalse(comm.isFinal)

            val part = texts["m_part"]!!
            assertFalse(part.isIntermediate)
            assertFalse(part.isFinal)

            val legacy = texts["m_null"]!!
            assertFalse(legacy.isIntermediate)
            assertFalse(legacy.isFinal)

            val fin = texts["m_final"]!!
            assertFalse(fin.isIntermediate)
            assertTrue(fin.isFinal)
        }

        assertPhaseBlocks(replies(live.toChatMessages(tid, emptySet(), null)).single())

        val hist = CodexTranscript(tid)
        val storedTurn = CodexJson.parseToJsonElement(
            """{"id":"t1","status":"completed","items":[
                {"id":"m_comm","type":"agentMessage","phase":"commentary","text":"Checking files"},
                {"id":"m_part","type":"agentMessage","phase":"partial_answer","text":"First part of answer"},
                {"id":"m_null","type":"agentMessage","text":"Legacy model text"},
                {"id":"m_final","type":"agentMessage","phase":"final_answer","text":"Final answer"}
            ]}"""
        ).obj()!!
        hist.loadHistory(listOf(storedTurn), active = false)
        assertPhaseBlocks(replies(hist.toChatMessages(tid, emptySet(), null)).single())
    }

    @Test
    fun modelReroutedEmitsModelSwitchEventAndUpdatesTurnModel() {
        val tid = "thr_reroute"
        val t = CodexTranscript(tid)
        t.model = "gpt-5.6-codex"
        fun apply(method: String, json: String) = t.apply(method, CodexJson.parseToJsonElement(json).obj()!!)

        apply("turn/started", """{"threadId":"$tid","turn":{"id":"t1","status":"inProgress"}}""")
        assertTrue(apply("model/rerouted", """{"threadId":"$tid","turnId":"t1","fromModel":"gpt-5.6-codex","toModel":"gpt-5.6-mini","reason":"highRiskCyberActivity"}"""))
        apply("item/completed", """{"threadId":"$tid","turnId":"t1","item":{"id":"m1","type":"agentMessage","phase":"final_answer","text":"Done"}}""")
        apply("turn/completed", """{"threadId":"$tid","turn":{"id":"t1","status":"completed"}}""")

        val msg = replies(t.toChatMessages(tid, emptySet(), null)).single()
        assertEquals("gpt-5.6-mini", msg.modelId)
        val switchBlock = msg.structuredBlocks.filterIsInstance<StructuredBlock.ModelSwitchEvent>().single()
        assertEquals("gpt-5.6-codex", switchBlock.fromModel)
        assertEquals("gpt-5.6-mini", switchBlock.toModel)
        assertEquals("highRiskCyberActivity", switchBlock.reason)
    }

    @Test
    fun safetyBufferingAndAuthRecoverySurfaceInRunSnapshot() {
        val tid = "thr_transient"
        val t = CodexTranscript(tid)
        fun apply(method: String, json: String) = t.apply(method, CodexJson.parseToJsonElement(json).obj()!!)

        apply("turn/started", """{"threadId":"$tid","turn":{"id":"t1","status":"inProgress"}}""")
        assertTrue(apply(
            "model/safetyBuffering/updated",
            """{"threadId":"$tid","turnId":"t1","model":"gpt-6","useCases":["code"],"reasons":["safety_check"],"showBufferingUi":true,"fasterModel":"gpt-5.6-mini"}"""
        ))
        val bufSnap = t.buildRunSnapshot(tid)
        assertEquals("安全缓冲检查中", bufSnap.label)
        assertTrue(bufSnap.notice!!.contains("safety_check"))
        assertTrue(bufSnap.notice!!.contains("gpt-5.6-mini"))

        assertTrue(apply(
            "model/safetyBuffering/updated",
            """{"threadId":"$tid","turnId":"t1","model":"gpt-6","useCases":[],"reasons":[],"showBufferingUi":false,"fasterModel":null}"""
        ))
        assertEquals(null, t.buildRunSnapshot(tid).notice)

        assertTrue(apply(
            "modelProvider/authRecoveryStarted",
            """{"threadId":"$tid","turnId":"t1","provider":"openai","message":"Refreshing OAuth token"}"""
        ))
        val authSnap = t.buildRunSnapshot(tid)
        assertEquals(AgentRunPhase.RECONNECTING, authSnap.phase)
        assertEquals("Refreshing OAuth token", authSnap.notice)

        assertTrue(apply(
            "modelProvider/authRecoveryCompleted",
            """{"threadId":"$tid","turnId":"t1","provider":"openai","message":"Token refreshed"}"""
        ))
        val afterAuth = t.buildRunSnapshot(tid)
        assertEquals(AgentRunPhase.WAITING_MODEL, afterAuth.phase)
        assertEquals(null, afterAuth.notice)

        apply("turn/completed", """{"threadId":"$tid","turn":{"id":"t1","status":"completed"}}""")
        assertEquals(AgentRunPhase.COMPLETED, t.buildRunSnapshot(tid).phase)
    }

    @Test
    fun mcpProgressAndRichSubAgentDynamicToolFields() {
        val tid = "thr_rich"
        val t = CodexTranscript(tid)
        fun apply(method: String, json: String) = t.apply(method, CodexJson.parseToJsonElement(json).obj()!!)

        apply("turn/started", """{"threadId":"$tid","turn":{"id":"t1","status":"inProgress"}}""")
        apply("item/started", """{"threadId":"$tid","turnId":"t1","item":{"id":"mcp1","type":"mcpToolCall","server":"github","tool":"search_code","status":"inProgress","arguments":{"query":"CodexTranscript"}}}""")
        assertTrue(apply("item/mcpToolCall/progress", """{"threadId":"$tid","turnId":"t1","itemId":"mcp1","message":"Scanning 42 repositories..."}"""))

        val liveSnap = t.buildRunSnapshot(tid)
        assertEquals(AgentRunPhase.CALLING_MCP, liveSnap.phase)
        assertEquals("Scanning 42 repositories...", liveSnap.targetObject)

        apply("item/completed", """{"threadId":"$tid","turnId":"t1","item":{"id":"sub_act","type":"subAgentActivity","kind":"spawn","agentThreadId":"thr_child_99","agentPath":"worker/audit","model":"gpt-5.6-codex","reasoningEffort":"high"}}""")
        apply("item/completed", """{"threadId":"$tid","turnId":"t1","item":{"id":"collab_1","type":"collabAgentToolCall","tool":"spawnAgent","status":"completed","senderThreadId":"$tid","receiverThreadIds":["thr_recv_7"],"prompt":"Check docs","agentsStates":{"thr_recv_7":{"status":"completed","message":"All docs valid"}}}}""")
        apply("item/completed", """{"threadId":"$tid","turnId":"t1","item":{"id":"dyn1","type":"dynamicToolCall","tool":"fetch_schema","status":"completed","arguments":{"id":1},"contentItems":[{"type":"inputText","text":"schema_ok"}],"success":true}}""")
        apply("turn/completed", """{"threadId":"$tid","turn":{"id":"t1","status":"completed"}}""")

        val msg = replies(t.toChatMessages(tid, emptySet(), null)).single()
        val mcpBlock = msg.structuredBlocks.filterIsInstance<StructuredBlock.ToolExecution>().first { it.id == "mcp1" }
        assertTrue(mcpBlock.argumentsRaw!!.contains("CodexTranscript"))
        assertTrue(mcpBlock.toolCall.output.contains("Scanning 42 repositories..."))

        val subAct = msg.structuredBlocks.filterIsInstance<StructuredBlock.SubagentActivity>().first { it.id == "sub_act" }
        assertEquals("thr_child_99", subAct.childConversationId)
        assertEquals("spawn", subAct.agentType)
        assertEquals("worker/audit", subAct.role)
        assertEquals("gpt-5.6-codex · high", subAct.taskPrompt)

        val collab = msg.structuredBlocks.filterIsInstance<StructuredBlock.SubagentActivity>().first { it.id == "collab_1" }
        assertEquals("thr_recv_7", collab.childConversationId)
        assertEquals("spawnAgent", collab.agentType)
        assertTrue(collab.resultSummary.contains("All docs valid"))

        val dynBlock = msg.structuredBlocks.filterIsInstance<StructuredBlock.ToolExecution>().first { it.id == "dyn1" }
        assertEquals("schema_ok", dynBlock.toolCall.output)
        assertTrue(dynBlock.argumentsRaw!!.contains("\"id\":1"))
    }

    @Test
    fun collaborationCallsUpdateKnownChildrenWithoutCreatingAnonymousAgents() {
        val tid = "parent"
        val turn = CodexTranscript(tid)
        fun apply(method: String, json: String) =
            turn.apply(method, CodexJson.parseToJsonElement(json).obj()!!)
        val storedItems = mutableListOf<JsonObject>()
        fun item(json: String) {
            storedItems += CodexJson.parseToJsonElement(json).obj()!!
            apply("item/completed", """{"threadId":"$tid","turnId":"t1","item":$json}""")
        }
        fun blocks(transcript: CodexTranscript) =
            replies(transcript.toChatMessages(tid, emptySet(), null)).flatMap { it.structuredBlocks }
        fun verify(transcript: CodexTranscript) {
            val children = blocks(transcript).filterIsInstance<StructuredBlock.SubagentActivity>()
            assertEquals(listOf("first", "second"), children.map { it.childConversationId })
            assertEquals(listOf("/root/first", "/root/second"), children.map { it.role })
            assertEquals(listOf(ExecutionState.SUCCESS, ExecutionState.RUNNING), children.map { it.status })
            assertEquals("Finished first", children.first().resultSummary)
            val operations = blocks(transcript).filterIsInstance<StructuredBlock.ToolExecution>()
            assertEquals(
                listOf("codex.wait", "codex.listAgents", "codex.wait", "codex.spawnAgent"),
                operations.map { it.toolCall.name },
            )
        }

        apply("turn/started", """{"threadId":"$tid","turn":{"id":"t1","status":"inProgress"}}""")
        item("""{"id":"native","type":"subAgentActivity","kind":"started","agentThreadId":"first","agentPath":"/root/first"}""")
        item("""{"id":"spawn1","type":"collabAgentToolCall","tool":"spawnAgent","status":"completed","receiverThreadIds":["first"]}""")
        item("""{"id":"spawn2","type":"collabAgentToolCall","tool":"spawnAgent","status":"completed","receiverAgents":[{"threadId":"second","agentNickname":"/root/second"}],"agentsStates":{"second":{"status":"running"}}}""")
        item("""{"id":"wait1","type":"collabAgentToolCall","tool":"wait","status":"completed","receiverThreadIds":[],"agentsStates":{}}""")
        item("""{"id":"list","type":"collabAgentToolCall","tool":"listAgents","status":"completed","receiverThreadIds":[]}""")
        item("""{"id":"wait2","type":"collabAgentToolCall","tool":"wait","status":"completed","receiverThreadIds":[],"agentsStates":{"first":{"status":"completed","message":"Finished first"},"second":{"status":"running"},"unrelated":{"status":"completed"}}}""")
        item("""{"id":"failed","type":"collabAgentToolCall","tool":"spawnAgent","status":"failed","receiverThreadIds":[]}""")
        verify(turn)
        val snapshot = turn.buildRunSnapshot(tid)
        assertEquals(1, snapshot.activeSubagentCount)
        assertEquals(2, snapshot.operationCounts.single { it.category == ToolSemanticCategory.SUBAGENT }.count)
        apply("turn/completed", """{"threadId":"$tid","turn":{"id":"t1","status":"completed"}}""")

        val history = CodexTranscript(tid)
        history.loadHistory(listOf(JsonObject(mapOf(
            "id" to JsonPrimitive("t1"),
            "status" to JsonPrimitive("completed"),
            "items" to JsonArray(storedItems),
        ))), active = false)
        verify(history)
    }

    @Test
    fun extraUserItemInSameNativeTurnIsSupplementNotNewPrompt() {
        val tid = "thread_steer"
        val t = CodexTranscript(tid)
        fun apply(method: String, json: String) {
            t.apply(method, CodexJson.parseToJsonElement(json).obj()!!)
        }
        apply("turn/started", """{"threadId":"$tid","turn":{"id":"t1","status":"inProgress"}}""")
        apply("item/completed", """{"threadId":"$tid","turnId":"t1","item":{"id":"u1","type":"userMessage","content":[{"type":"text","text":"Build"}]}}""")
        apply("item/completed", """{"threadId":"$tid","turnId":"t1","item":{"id":"u2","type":"userMessage","content":[{"type":"text","text":"Check progress"}]}}""")
        apply("turn/completed", """{"threadId":"$tid","turn":{"id":"t1","status":"completed"}}""")
        apply("turn/started", """{"threadId":"$tid","turn":{"id":"t2","status":"inProgress"}}""")
        apply("item/completed", """{"threadId":"$tid","turnId":"t2","item":{"id":"u3","type":"userMessage","content":[{"type":"text","text":"Next task"}]}}""")
        val prompts = t.toChatMessages(tid, emptySet(), null).filter { it.role == MessageRole.USER }
        assertEquals(listOf("u1", "u2", "u3"), prompts.map { it.id })
        assertEquals(listOf(false, true, false), prompts.map { it.isSupplement })
        assertEquals(listOf("t1", "t1", "t2"), prompts.map { it.nativeTurnId })
        // The first turn contains a supplement; replay must never silently drop it.
        assertEquals(null, t.replayPrompt(requireNotNull(t.turnOfItem("u1"))))
        val replay = requireNotNull(t.replayPrompt(requireNotNull(t.turnOfItem("u3"))))
        assertEquals("Next task", replay.first.single().obj().str("text"))
    }


    @Test
    fun completedTurnMergePreservesEarlierHistory() {
        val t = CodexTranscript("tail")
        fun turn(id: String, text: String): JsonObject = CodexJson.parseToJsonElement(
            """{"id":"$id","status":"completed","items":[{"id":"a_$id","type":"agentMessage","text":"$text"}]}"""
        ).obj()!!
        t.loadHistory(listOf(turn("one", "old reply"), turn("two", "live reply")), false)
        assertTrue(t.mergeCompletedTurn(turn("two", "stored reply")))
        val messages = replies(t.toChatMessages("tail", emptySet(), null))
        assertEquals(2, messages.size)
        assertTrue(messages[0].content.contains("old reply"))
        assertTrue(messages[1].content.contains("stored reply"))
        assertFalse(t.mergeCompletedTurn(turn("unknown", "unrelated")))
    }


    @Test
    fun usageSummaryIsReusedAcrossTextDeltasAndUpdatedOnNativeUsage() {
        val t = CodexTranscript("usage")
        fun apply(method: String, payload: String) =
            t.apply(method, CodexJson.parseToJsonElement(payload).obj()!!)
        apply("turn/started", """{"turn":{"id":"t1","status":"inProgress"}}""")
        val initial = t.buildSessionUsageSummary("usage")
        apply("item/agentMessage/delta", """{"turnId":"t1","itemId":"a1","delta":"hello"}""")
        org.junit.Assert.assertSame(initial, t.buildSessionUsageSummary("usage"))
        apply("thread/tokenUsage/updated", """{"turnId":"t1","tokenUsage":{"total":{"inputTokens":10,"outputTokens":3},"last":{"inputTokens":10,"outputTokens":3}}}""")
        val measured = t.buildSessionUsageSummary("usage")
        assertEquals(10L, measured.totalInputTokens)
        apply("item/agentMessage/delta", """{"turnId":"t1","itemId":"a1","delta":" world"}""")
        org.junit.Assert.assertSame(measured, t.buildSessionUsageSummary("usage"))
        apply("turn/completed", """{"turn":{"id":"t1","status":"completed","durationMs":1500}}""")
        assertEquals(1500L, t.buildSessionUsageSummary("usage").totalDurationMs)
        t.reset("usage")
        assertEquals(0L, t.buildSessionUsageSummary("usage").totalInputTokens)
    }

}
