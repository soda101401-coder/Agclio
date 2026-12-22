package ai.antigem.data.agent.opencode

import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.MetricSource
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.domain.model.ToolType
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Replays a real OpenCode 2.2 session (recorded from `opencode serve`): the prompt asks for a shell command, the
 * command needs approval (approved once), then the model answers. The same chat is also loaded from the stored
 * history; both must render the same way.
 */
class OpenCodeTranscriptTest {

    // the recorded session (src/test/resources/opencode/); the tests that replay it are skipped when it is not there
    private fun resource(name: String): JsonArray? =
        javaClass.classLoader?.getResource("opencode/$name")?.readText()?.let { OpenCodeJson.parseToJsonElement(it).jsonArray }

    private val recorded: Pair<JsonArray, JsonArray>? = resource("opencode_events.json")?.let { e -> resource("opencode_history.json")?.let { e to it } }
    private val events by lazy { recorded!!.first.map { it.jsonObject } }
    private val history by lazy { recorded!!.second.map { it.jsonObject } }
    private val sessionId by lazy { events.first { it.obj().o("data").str("sessionID") != null }.o("data").str("sessionID")!! }
    private val promptId by lazy { events.first { it.str("type") == "session.inbox.enqueued" }.o("data").str("inboxID")!! }

    private fun needsRecording() = org.junit.Assume.assumeTrue("recorded OpenCode session not present", recorded != null)

    // a small stored chat: one prompt and its answer
    private val miniHistory = listOf(
        """{"id":"msg_a1","type":"user","text":"first prompt","time":{"created":1000}}""",
        """{"id":"msg_a2","type":"assistant","model":{"id":"m","providerID":"p"},"content":[{"type":"text","text":"answer one"}],"tokens":{"input":5,"output":2},"time":{"created":1001,"completed":1002}}"""
    ).map { OpenCodeJson.parseToJsonElement(it).jsonObject }

    private fun JsonObject.type() = this["type"]!!.jsonPrimitive.content

    @Test
    fun liveEventsBuildTheTurn() {
        needsRecording()
        val t = OpenCodeTranscript(sessionId)
        t.addLocalPrompt(promptId, "Run `echo hello-from-shell` in the shell, then tell me exactly what it printed.", emptyList())
        var sawApproval = false
        for (e in events) {
            val data = e.o("data") ?: JsonObject(emptyMap())
            t.apply(e.type(), data)
            if (e.type() == "permission.asked") {
                sawApproval = true
                assertEquals(1, t.pendingPermissions.size)
                val perm = t.pendingPermissions.values.first()
                assertEquals("shell", perm.action)
                assertTrue(perm.resources.first().contains("echo hello-from-shell"))
                val tool = t.toChatMessages(sessionId).last().toolCalls.single()
                assertEquals("PENDING_APPROVAL", tool.status)
                assertTrue(t.isTurnActive)
            }
            if (e.type() == "permission.replied") assertTrue(t.pendingPermissions.isEmpty())
        }
        assertTrue("the recording has an approval", sawApproval)
        assertFalse(t.isTurnActive)
        // OpenCode names the chat by itself during the turn
        assertFalse(t.lastTitle.isNullOrBlank())

        val msgs = t.toChatMessages(sessionId)
        assertEquals(listOf(MessageRole.USER, MessageRole.ASSISTANT), msgs.map { it.role })
        assertEquals(promptId, msgs[0].id)
        val reply = msgs[1]
        assertFalse(reply.isStreaming)
        val tool = reply.toolCalls.single()
        assertEquals(ToolType.BASH, tool.toolType)
        assertEquals("SUCCESS", tool.status)
        assertTrue(tool.command.contains("echo hello-from-shell"))
        assertTrue("tool output: ${tool.output}", tool.output.contains("hello-from-shell"))
        // the tool card sits inline where the call happened, and the final text follows
        assertTrue(reply.content.contains("<!-- tool_call:${tool.id} -->"))
        assertTrue(reply.content.substringAfter("<!-- tool_call:${tool.id} -->").contains("hello-from-shell"))
        assertNotNull(reply.tokenUsage)
        assertTrue(reply.tokenUsage!!.promptTokens > 0)
        assertEquals("opencode/deepseek-v4.1-flash-free", reply.modelId)
    }

    @Test
    fun historyMatchesLiveRendering() {
        needsRecording()
        val live = OpenCodeTranscript(sessionId)
        live.addLocalPrompt(promptId, "Run `echo hello-from-shell` in the shell, then tell me exactly what it printed.", emptyList())
        for (e in events) live.apply(e.type(), e.o("data") ?: JsonObject(emptyMap()))

        val stored = OpenCodeTranscript(sessionId)
        stored.loadHistory(history, active = false)
        val a = live.toChatMessages(sessionId)
        val b = stored.toChatMessages(sessionId)
        assertEquals(a.map { it.role }, b.map { it.role })
        assertEquals(a.map { it.id }, b.map { it.id })
        assertEquals(a[1].toolCalls.map { it.id to it.status }, b[1].toolCalls.map { it.id to it.status })
        // the stored text is the reference; the live one is built from the same deltas
        assertEquals(a[1].content, b[1].content)
        assertEquals(a[1].tokenUsage?.promptTokens, b[1].tokenUsage?.promptTokens)
    }

    @Test
    fun streamingTurnIsMarkedAndToolIdsAreSafe() {
        val t = OpenCodeTranscript("ses_x")
        t.apply("session.execution.started", obj("""{"sessionID":"ses_x"}"""))
        t.apply("session.step.started", obj("""{"sessionID":"ses_x","assistantMessageID":"msg_a","model":{"id":"m","providerID":"p"}}"""))
        t.apply("session.reasoning.delta", obj("""{"sessionID":"ses_x","assistantMessageID":"msg_a","ordinal":0,"delta":"thinking"}"""))
        t.apply("session.tool.input.started", obj("""{"sessionID":"ses_x","assistantMessageID":"msg_a","id":"functions.read:0","name":"read"}"""))
        t.apply("session.tool.called", obj("""{"sessionID":"ses_x","assistantMessageID":"msg_a","id":"functions.read:0","input":{"path":"/a/b/c.txt"}}"""))
        val m = t.toChatMessages("ses_x").single()
        assertTrue(m.isStreaming)
        assertNull(m.tokenUsage)
        val tool = m.toolCalls.single()
        assertEquals("functions_read_0", tool.id)
        assertEquals("c.txt", tool.command)
        assertEquals(ToolType.VIEW_FILE, tool.toolType)
        assertTrue(m.content.contains("<!-- thought:streaming -->"))
        assertTrue(Regex("<!--\\s*tool_call:([a-zA-Z0-9_-]+)\\s*-->").containsMatchIn(m.content))

        t.apply("session.execution.failed", obj("""{"sessionID":"ses_x","error":{"type":"provider.rate-limit","message":"slow down"}}"""))
        val done = t.toChatMessages("ses_x").single()
        assertFalse(done.isStreaming)
        assertEquals("TERMINATED", done.toolCalls.single().status)
        assertTrue(done.content.contains("<!-- error -->"))
        assertTrue(done.content.contains("slow down"))
    }

    @Test
    fun generalFormsKeepNativeIdentityWithoutQuestionnaireProjection() {
        val t = OpenCodeTranscript("ses_q")
        t.apply("session.step.started", obj("""{"sessionID":"ses_q","assistantMessageID":"msg_q"}"""))
        t.apply("form.created", obj("""{"form":{"id":"frm_1","sessionID":"ses_q","title":"Pick a stack","fields":[
            {"key":"lang","type":"multiselect","title":"Which language?","maxItems":1,"options":[{"value":"kt","label":"Kotlin"},{"value":"go","label":"Go"}]},
            {"key":"tests","type":"boolean","title":"Add tests?","required":true}]}}"""))
        val call = t.toChatMessages("ses_q").single().toolCalls.single()
        assertEquals(ToolType.ASK_CHOICE, call.toolType)
        assertEquals("AWAITING_CHOICE", call.status)
        assertEquals(OpenCodeTranscript.formToolId("frm_1"), call.id)
        assertNull(call.questionnaire)
        val native = t.pendingForms["frm_1"]!!
        val form = checkNotNull(ai.antigem.data.agent.acp.AcpElicitationForm.fromOpenCode(native.title, native.fields))
        assertEquals(listOf("lang", "tests"), form.fields.map { it.id })
        assertFalse(form.fields[0].required)
        assertTrue(form.fields[1].required)
        assertEquals(listOf("kt", "go"), form.fields[0].choices.map { it.value })
        t.apply("form.replied", obj("""{"formID":"frm_1"}"""))
        assertTrue(t.toChatMessages("ses_q").single().toolCalls.isEmpty())
    }

    /** The question tool's form as OpenCode 2.x sends it: one field per question, single choice = a string field with options. */
    private fun questionForm(toolId: String) = obj("""{"form":{"id":"frm_q","sessionID":"ses_t","title":"Questions",
        "metadata":{"kind":"question","tool":{"messageID":"msg_2","id":"$toolId"}},"fields":[
        {"key":"q0","type":"string","title":"Layout","description":"Which layout should the page use?","custom":true,
         "options":[{"value":"Grid","label":"Grid","description":"cards"},{"value":"List","label":"List"}]},
        {"key":"q1","type":"multiselect","title":"Layout","description":"Which extras?","custom":true,
         "options":[{"value":"Search","label":"Search"},{"value":"Filters","label":"Filters"}]}]}}""")

    @Test
    fun questionToolFormShowsOptionsInPlaceOfItsToolCall() {
        val t = OpenCodeTranscript("ses_t")
        t.apply("session.step.started", obj("""{"sessionID":"ses_t","assistantMessageID":"msg_1"}"""))
        t.apply("session.execution.succeeded", obj("""{"sessionID":"ses_t"}"""))
        t.addLocalPrompt("msg_p2", "second prompt", emptyList())
        t.apply("session.step.started", obj("""{"sessionID":"ses_t","assistantMessageID":"msg_2"}"""))
        t.apply("session.tool.called", obj("""{"sessionID":"ses_t","assistantMessageID":"msg_2","id":"call_q","name":"question",
            "input":{"questions":[{"question":"Which layout should the page use?","header":"Layout","options":[{"label":"Grid"},{"label":"List"}]},
            {"question":"Which extras?","header":"Layout","multiple":true,"options":[{"label":"Search"},{"label":"Filters"}]}]}}"""))
        t.apply("form.created", questionForm("call_q"))

        val replies = t.toChatMessages("ses_t").filter { it.role == ai.antigem.domain.model.MessageRole.ASSISTANT }
        // only the reply that asked shows the question, once
        assertTrue(replies.dropLast(1).all { it.toolCalls.isEmpty() })
        val call = replies.last().toolCalls.single()
        assertEquals(OpenCodeTranscript.formToolId("frm_q"), call.id)
        assertEquals("AWAITING_CHOICE", call.status)
        val q = call.questionnaire!!.questions
        // the question is the prompt, the header its description
        assertEquals(listOf("Which layout should the page use?", "Which extras?"), q.map { it.prompt })
        assertEquals("Layout", q[0].description)
        // single choice keeps its options
        assertFalse(q[0].isMultiSelect)
        assertEquals(listOf("Grid", "List"), q[0].options.map { it.label })
        assertTrue(q[1].isMultiSelect)
        assertTrue(q.all { it.allowEmpty })
        // same header twice: keys still follow the question order
        assertEquals(listOf("q0", "q1"), t.pendingForms["frm_q"]!!.questionKeys)

        // answered: the tool call shows the questions with their answers
        t.apply("form.replied", obj("""{"id":"frm_q","sessionID":"ses_t"}"""))
        t.apply("session.tool.success", obj("""{"sessionID":"ses_t","assistantMessageID":"msg_2","id":"call_q","name":"question",
            "metadata":{"answers":[["Grid"],["Search","Filters"]]}}"""))
        val done = t.toChatMessages("ses_t").last().toolCalls.single()
        assertEquals("SUCCESS", done.status)
        assertEquals("\"Which layout should the page use?\"=\"Grid\", \"Which extras?\"=\"Search, Filters\"", done.output)
        assertEquals(2, done.questionnaire!!.questions.size)
    }

    @Test
    fun appIdsSortLikeOpenCodes() {
        val s1 = OpenCodeChatBackend.newId("ses", descending = true)
        Thread.sleep(3)
        val s2 = OpenCodeChatBackend.newId("ses", descending = true)
        assertTrue(Regex("^ses_[0-9a-f]{12}[0-9A-Za-z]{14}$").matches(s1))
        assertTrue("newer sessions sort first", s2 < s1)
        val m1 = OpenCodeChatBackend.newId("msg", descending = false)
        Thread.sleep(3)
        val m2 = OpenCodeChatBackend.newId("msg", descending = false)
        assertTrue("newer messages sort last", m1 < m2)
    }

    @Test
    fun promptSentWhileHistoryLoadsIsNotLost() {
        // the bug: turn 1 ended, its history reload was in flight, the user sent prompt 2 (already delivered), then the
        // stale snapshot replaced the chat: prompt 2 vanished and its reply was glued to the answer before it
        val sid = "ses_m"
        val t = OpenCodeTranscript(sid)
        t.loadHistory(miniHistory, active = false)
        val before = t.toChatMessages(sid).size
        t.addLocalPrompt("msg_zzzzzzzzzzzz_second", "second prompt", emptyList())
        t.apply("session.inbox.delivered", obj("""{"sessionID":"$sid","inboxID":"msg_zzzzzzzzzzzz_second"}"""))
        t.loadHistory(miniHistory, active = false) // the stale snapshot (it has no prompt 2)
        t.apply("session.step.started", obj("""{"sessionID":"$sid","assistantMessageID":"msg_zzzzzzzzzzzz_reply2"}"""))
        t.apply("session.text.ended", obj("""{"sessionID":"$sid","assistantMessageID":"msg_zzzzzzzzzzzz_reply2","ordinal":0,"text":"answer two"}"""))
        val msgs = t.toChatMessages(sid)
        assertEquals(before + 2, msgs.size)
        assertEquals(MessageRole.USER, msgs[msgs.size - 2].role)
        assertEquals("second prompt", msgs[msgs.size - 2].content)
        assertEquals("answer two", msgs.last().content)
        // once the stored history has it, the local copy gives way to the stored one
        val stored = miniHistory + obj("""{"id":"msg_zzzzzzzzzzzz_second","type":"user","text":"second prompt","time":{"created":9999999999999}}""")
        t.loadHistory(stored, active = false)
        assertEquals(1, t.toChatMessages(sid).count { it.content == "second prompt" })
    }

    @Test
    fun previousReplyKeepsItsCardWhileTheNextPromptWaits() {
        // the bug: right after a new prompt (no reply step yet) the previous reply was marked streaming, so its usage
        // card and copy / retry actions disappeared until the new reply started
        val t = OpenCodeTranscript("ses_m")
        t.loadHistory(miniHistory, active = false)
        assertNotNull(t.toChatMessages("ses_m")[1].tokenUsage)
        t.addLocalPrompt("msg_zzzzzzzzzzzz_second", "hello again", emptyList())
        t.apply("session.execution.started", obj("""{"sessionID":"ses_m"}"""))
        val waiting = t.toChatMessages("ses_m")
        assertFalse(waiting[1].isStreaming)
        assertNotNull(waiting[1].tokenUsage)
        assertEquals(MessageRole.USER, waiting.last().role)
        // the new reply streams; the old one stays finished
        t.apply("session.step.started", obj("""{"sessionID":"ses_m","assistantMessageID":"msg_zzzzzzzzzzzz_reply2"}"""))
        t.apply("session.text.delta", obj("""{"sessionID":"ses_m","assistantMessageID":"msg_zzzzzzzzzzzz_reply2","ordinal":0,"delta":"hi"}"""))
        val streaming = t.toChatMessages("ses_m")
        assertFalse(streaming[1].isStreaming)
        assertNotNull(streaming[1].tokenUsage)
        assertTrue(streaming.last().isStreaming)
    }

    @Test
    fun retriesAreCountedAndAppErrorsSurviveReload() {
        val t = OpenCodeTranscript("ses_r")
        t.addLocalPrompt("msg_p", "hi", emptyList())
        t.apply("session.execution.started", obj("""{"sessionID":"ses_r"}"""))
        for (attempt in 2..5) t.apply("session.retry.scheduled", obj("""{"sessionID":"ses_r","attempt":$attempt,"error":{"type":"provider.rate-limit","message":"overloaded"}}"""))
        assertEquals(4, t.retries)
        assertEquals(4, t.retries)
        assertTrue(t.retryNotice!!.contains("第 4 次重试"))
        assertTrue(t.isWaitingOnModel)
        t.addError("Gave up after 3 retries", "The provider kept failing: overloaded")
        t.apply("session.execution.interrupted", obj("""{"sessionID":"ses_r","reason":"user"}"""))
        t.loadHistory(listOf(obj("""{"id":"msg_p","type":"user","text":"hi","time":{"created":1}}""")), active = false)
        val last = t.toChatMessages("ses_r").last()
        assertTrue(last.content.contains("Gave up after 3 retries"))
        // a new turn starts counting again
        t.apply("session.execution.started", obj("""{"sessionID":"ses_r"}"""))
        assertEquals(0, t.retries)
    }

    @Test
    fun runningCommandIsNotWaitingOnTheModel() {
        val t = OpenCodeTranscript("ses_w")
        t.apply("session.execution.started", obj("""{"sessionID":"ses_w"}"""))
        assertTrue(t.isWaitingOnModel)
        t.apply("session.tool.called", obj("""{"sessionID":"ses_w","assistantMessageID":"msg_a","id":"t1","name":"shell","input":{"command":"sleep 300"}}"""))
        assertFalse(t.isWaitingOnModel)
        t.apply("session.tool.success", obj("""{"sessionID":"ses_w","assistantMessageID":"msg_a","id":"t1","content":[{"type":"text","text":"ok"}]}"""))
        assertTrue(t.isWaitingOnModel)
    }

    @Test
    fun promptBeforeFindsTheQuestionOfAReply() {
        val t = OpenCodeTranscript("ses_m")
        t.loadHistory(miniHistory, active = false)
        val msgs = t.toChatMessages("ses_m")
        assertEquals("msg_a1", t.promptBefore(msgs[1].id)?.id)
    }

    @Test
    fun nativeSubagentMetadataLinksNewChildInEventsAndHistory() {
        val sid = "ses_parent"
        val t = OpenCodeTranscript(sid)
        t.addLocalPrompt("msg_u1", "Delegate the task", emptyList())
        t.apply("session.execution.started", obj("""{"sessionID":"$sid"}"""))
        t.apply("session.step.started", obj("""{"sessionID":"$sid","assistantMessageID":"msg_a1","model":{"id":"model","providerID":"provider"}}"""))
        t.apply("session.tool.called", obj("""{"sessionID":"$sid","assistantMessageID":"msg_a1","id":"t_child","name":"subagent","input":{"agent":"explore","prompt":"Inspect"}}"""))
        t.apply("session.tool.progress", obj("""{"sessionID":"$sid","assistantMessageID":"msg_a1","id":"t_child","metadata":{"sessionID":"ses_child","status":"running"}}"""))
        fun child(transcript: OpenCodeTranscript) = transcript.toChatMessages(sid)
            .flatMap { it.structuredBlocks }.filterIsInstance<StructuredBlock.SubagentActivity>().single()
        assertEquals("ses_child", child(t).childConversationId)
        t.apply("session.tool.success", obj("""{"sessionID":"$sid","assistantMessageID":"msg_a1","id":"t_child","content":[{"type":"text","text":"Done"}]}"""))
        assertEquals("ses_child", child(t).childConversationId)

        val history = listOf(
            obj("""{"id":"msg_u1","type":"user","time":{"created":1},"text":"Delegate the task"}"""),
            obj("""{"id":"msg_a1","type":"assistant","time":{"created":2},"content":[{"type":"tool","id":"t_child","name":"subagent","state":{"status":"completed","input":{"agent":"explore"},"content":[{"type":"text","text":"Done"}]}}]}""")
        )
        t.loadHistory(history, active = false)
        assertEquals("ses_child", child(t).childConversationId)
        val stored = OpenCodeTranscript(sid)
        stored.loadHistory(listOf(history[0], obj("""{"id":"msg_a1","type":"assistant","time":{"created":2},"content":[{"type":"tool","id":"t_child","name":"subagent","state":{"status":"completed","input":{"agent":"explore"},"metadata":{"sessionID":"ses_child"},"content":[{"type":"text","text":"Done"}]}}]}""")), active = false)
        assertEquals("ses_child", child(stored).childConversationId)
    }

    @Test
    fun structuredBlocksLiveUsageReasoningSeparationAndSnapshots() {
        val sid = "ses_struct"
        val t = OpenCodeTranscript(sid)
        t.addLocalPrompt("msg_u1", "Analyze project", emptyList())
        t.apply("session.execution.started", obj("""{"sessionID":"$sid"}"""))
        t.apply("session.step.started", obj("""{"sessionID":"$sid","assistantMessageID":"msg_a1","model":{"id":"claude-sonnet-4","providerID":"anthropic"}}"""))
        t.apply("session.reasoning.ended", obj("""{"sessionID":"$sid","assistantMessageID":"msg_a1","ordinal":0,"text":"Planning the steps"}"""))
        t.apply("session.text.ended", obj("""{"sessionID":"$sid","assistantMessageID":"msg_a1","ordinal":0,"text":"Checking files now."}"""))
        t.apply("session.tool.called", obj("""{"sessionID":"$sid","assistantMessageID":"msg_a1","id":"t_todo","name":"todowrite","input":{"todos":[{"content":"Read code","status":"completed"},{"content":"Write fix","status":"in_progress"}]}}"""))
        t.apply("session.tool.success", obj("""{"sessionID":"$sid","assistantMessageID":"msg_a1","id":"t_todo","content":[{"type":"text","text":"ok"}]}"""))
        t.apply("session.tool.called", obj("""{"sessionID":"$sid","assistantMessageID":"msg_a1","id":"t_sub","name":"task","input":{"description":"Inspect tests","subagent_type":"explore"}}"""))
        t.apply("session.tool.success", obj("""{"sessionID":"$sid","assistantMessageID":"msg_a1","id":"t_sub","content":[{"type":"text","text":"done"}]}"""))
        t.apply("session.tool.called", obj("""{"sessionID":"$sid","assistantMessageID":"msg_a1","id":"t_read","name":"read","input":{"path":"/repo/App.kt"}}"""))
        t.apply("session.tool.success", obj("""{"sessionID":"$sid","assistantMessageID":"msg_a1","id":"t_read","content":[{"type":"text","text":"fun main() {}"}]}"""))
        t.apply("session.step.ended", obj("""{"sessionID":"$sid","assistantMessageID":"msg_a1","finish":"tool_calls","tokens":{"input":800,"output":30,"reasoning":20,"cache":{"read":400,"write":100}},"cost":0.012}"""))

        // Turn is still active, but step 1's usage must already be visible and reasoningTokens must stay separate
        assertTrue(t.isTurnActive)
        val liveMsg = t.toChatMessages(sid).last()
        assertTrue(liveMsg.isStreaming)
        assertNotNull("live tokenUsage must be exposed while turn is active", liveMsg.tokenUsage)
        val liveTurn = liveMsg.turnUsage!!
        assertTrue(liveTurn.isLive)
        assertEquals(800, liveTurn.inputTokens)
        assertEquals(30, liveTurn.outputTokens)
        assertEquals(20, liveTurn.reasoningTokens)
        assertEquals(400, liveTurn.cacheReadTokens)
        assertEquals(100, liveTurn.cacheWriteTokens)
        assertEquals(1, liveTurn.requestCount)
        assertEquals(30, liveMsg.tokenUsage!!.outputTokens)
        assertEquals(20, liveMsg.tokenUsage!!.reasoningTokens)

        val blocks = liveMsg.structuredBlocks
        assertTrue(blocks.any { it is StructuredBlock.Thinking && it.text == "Planning the steps" })
        assertTrue(blocks.any { it is StructuredBlock.Text && it.isIntermediate && !it.isFinal })
        assertTrue(blocks.any { it is StructuredBlock.PlanProgress && it.steps.size == 2 && it.completedCount == 1 })
        assertTrue(blocks.any { it is StructuredBlock.SubagentActivity && it.role == "explore" })
        assertTrue(blocks.any { it is StructuredBlock.ToolExecution && it.targetObject == "App.kt" })

        val ctxBefore = t.buildContextWindowState(maxContextTokens = 200_000)
        assertEquals(1300, ctxBefore.currentTokens.value)
        assertEquals(200_000, ctxBefore.maxContextTokens.value)
        assertFalse(ctxBefore.isCompacting)

        t.apply("session.compaction.started", obj("""{"sessionID":"$sid"}"""))
        assertEquals(AgentRunPhase.COMPACTING, t.buildRunSnapshot(sid).phase)
        assertTrue(t.buildContextWindowState(200_000).isCompacting)
        t.apply("session.compaction.ended", obj("""{"sessionID":"$sid"}"""))
        val ctxAfter = t.buildContextWindowState(200_000)
        assertFalse(ctxAfter.isCompacting)
        assertEquals(1, ctxAfter.compactionCount)
        assertEquals(1300, ctxAfter.lastCompaction?.beforeTokens)

        t.apply("session.execution.succeeded", obj("""{"sessionID":"$sid"}"""))
        val doneMsg = t.toChatMessages(sid).last()
        assertFalse(doneMsg.turnUsage!!.isLive)
        assertEquals(AgentRunPhase.COMPLETED, t.buildRunSnapshot(sid).phase)

        val summary = t.buildSessionUsageSummary(sid)
        assertEquals(800L, summary.totalInputTokens)
        assertEquals(30L, summary.totalOutputTokens)
        assertEquals(20L, summary.totalReasoningTokens)
        assertEquals(400L, summary.totalCacheReadTokens)
        assertEquals(100L, summary.totalCacheWriteTokens)
        assertEquals(1, summary.totalRequests)
        assertEquals(1, summary.modelRecords.size)
        assertEquals("anthropic/claude-sonnet-4", summary.modelRecords.single().modelId)
    }

    @Test
    fun effectiveContextWindowPrefersInputOverContext() {
        val withBoth = OpenCodeModelLimits(context = 200_000, input = 180_000, output = 16_384)
        assertEquals(180_000, withBoth.effectiveContextTokens)

        val contextOnly = OpenCodeModelLimits(context = 128_000, input = null, output = 8_192)
        assertEquals(128_000, contextOnly.effectiveContextTokens)

        val zeroInput = OpenCodeModelLimits(context = 128_000, input = 0, output = 8_192)
        assertEquals(128_000, zeroInput.effectiveContextTokens)

        val t = OpenCodeTranscript("ses_ctx")
        val ctx = t.buildContextWindowState(withBoth)
        assertEquals(180_000, ctx.maxContextTokens.value)
        assertEquals(MetricSource.EXACT, ctx.maxContextTokens.source)
    }

    @Test
    fun defaultAutoCompactionThresholdMatchesOpenCodeV2() {
        // 200k usable -> 15% = 30k (> 16k min) -> threshold = 170k (ESTIMATED)
        val large = OpenCodeTranscript.computeAutoCompactionThreshold(OpenCodeModelLimits(context = 200_000))
        assertEquals(170_000, large.value)
        assertEquals(MetricSource.ESTIMATED, large.source)

        // 64k usable -> 15% = 9.6k (< 16k min) -> buffer = 16k -> threshold = 48k (ESTIMATED)
        val medium = OpenCodeTranscript.computeAutoCompactionThreshold(OpenCodeModelLimits(context = 64_000))
        assertEquals(48_000, medium.value)
        assertEquals(MetricSource.ESTIMATED, medium.source)

        // Tiny window (8k usable, 4096 output) -> buffer = min(4096, 8000 / 4 = 2000) = 2000 -> threshold = 6000
        val tiny = OpenCodeTranscript.computeAutoCompactionThreshold(OpenCodeModelLimits(context = 8_000, output = 4_096))
        assertEquals(6_000, tiny.value)
        assertEquals(MetricSource.ESTIMATED, tiny.source)

        // Tiny window with smaller output cap (8k usable, 1024 output) -> buffer = min(1024, 2000) = 1024 -> threshold = 6976
        val tinySmallOut = OpenCodeTranscript.computeAutoCompactionThreshold(OpenCodeModelLimits(context = 8_000, output = 1_024))
        assertEquals(6_976, tinySmallOut.value)
        assertEquals(MetricSource.ESTIMATED, tinySmallOut.source)
    }

    @Test
    fun customCompactionBufferOverridesThresholdAsExact() {
        val limits = OpenCodeModelLimits(context = 200_000, input = 180_000, output = 8_192)

        // Percentage buffer string: 20% of 180k = 36k -> threshold = 144k (EXACT)
        val pctCfg = OpenCodeTranscript.parseCompactionConfig(obj("""{"buffer":"20%"}"""))
        val pctThreshold = OpenCodeTranscript.computeAutoCompactionThreshold(limits, pctCfg)
        assertEquals(144_000, pctThreshold.value)
        assertEquals(MetricSource.EXACT, pctThreshold.source)

        // Integer token buffer: 25k -> threshold = 155k (EXACT)
        val intCfg = OpenCodeTranscript.parseCompactionConfig(obj("""{"buffer":25000}"""))
        val intThreshold = OpenCodeTranscript.computeAutoCompactionThreshold(limits, intCfg)
        assertEquals(155_000, intThreshold.value)
        assertEquals(MetricSource.EXACT, intThreshold.source)

        // Legacy reserved token count: 20k -> threshold = 160k (EXACT)
        val legacyCfg = OpenCodeTranscript.parseCompactionConfig(obj("""{"reserved":20000}"""))
        val legacyThreshold = OpenCodeTranscript.computeAutoCompactionThreshold(limits, legacyCfg)
        assertEquals(160_000, legacyThreshold.value)
        assertEquals(MetricSource.EXACT, legacyThreshold.source)

        // Wired through buildContextWindowState
        val t = OpenCodeTranscript("ses_buf")
        val state = t.buildContextWindowState(limits, pctCfg)
        assertEquals(180_000, state.maxContextTokens.value)
        assertEquals(144_000, state.autoCompactionThresholdTokens.value)
        assertEquals(MetricSource.EXACT, state.autoCompactionThresholdTokens.source)
    }

    @Test
    fun disabledNativeAutoCompactionDoesNotAdvertiseThreshold() {
        val limits = OpenCodeModelLimits(context = 200_000, input = 180_000)
        val transcript = OpenCodeTranscript("ses_buf")
        for (raw in listOf(
            """{"auto":false}""",
            """{"auto":false,"buffer":"20%"}""",
            """{"auto":false,"reserved":20000}""",
        )) {
            val state = transcript.buildContextWindowState(limits, OpenCodeTranscript.parseCompactionConfig(obj(raw)))
            assertEquals(180_000, state.maxContextTokens.value)
            assertEquals(null, state.autoCompactionThresholdTokens.value)
            assertEquals(MetricSource.UNKNOWN, state.autoCompactionThresholdTokens.source)
        }
        for (raw in listOf("""{"auto":true}""", """{}""", """{"auto":"false"}""")) {
            val state = transcript.buildContextWindowState(limits, OpenCodeTranscript.parseCompactionConfig(obj(raw)))
            assertEquals(153_000, state.autoCompactionThresholdTokens.value)
            assertEquals(MetricSource.ESTIMATED, state.autoCompactionThresholdTokens.source)
        }
    }

    @Test
    fun sessionStatusEventsUpdateTurnAndRetryPhases() {
        val sid = "ses_status"
        val t = OpenCodeTranscript(sid)
        t.addLocalPrompt("msg_u1", "Hello", emptyList())

        // busy -> turn active, retryNotice cleared
        assertTrue(t.apply("session.status", obj("""{"sessionID":"$sid","status":{"type":"busy"}}""")))
        assertTrue(t.isTurnActive)
        assertNull(t.retryNotice)
        assertEquals(AgentRunPhase.WAITING_MODEL, t.buildRunSnapshot(sid).phase)

        // retry (generic) -> RETRYING phase, updates retries & retryNotice
        assertTrue(t.apply("session.status", obj("""{"sessionID":"$sid","status":{"type":"retry","attempt":2,"message":"Temporary upstream timeout"}}""")))
        assertTrue(t.isTurnActive)
        assertEquals(2, t.retries)
        assertEquals("Temporary upstream timeout", t.retryNotice)
        assertEquals(AgentRunPhase.RETRYING, t.buildRunSnapshot(sid).phase)

        // retry (rate limit) -> RATE_LIMITED phase
        assertTrue(t.apply("session.status", obj("""{"sessionID":"$sid","status":{"type":"retry","attempt":3,"message":"429 Rate limit exceeded"}}""")))
        assertEquals(3, t.retries)
        assertEquals("429 Rate limit exceeded", t.retryNotice)
        assertEquals(AgentRunPhase.RATE_LIMITED, t.buildRunSnapshot(sid).phase)

        // busy again -> clears retryNotice and rate-limited state
        assertTrue(t.apply("session.status", obj("""{"sessionID":"$sid","status":{"type":"busy"}}""")))
        assertTrue(t.isTurnActive)
        assertNull(t.retryNotice)
        assertEquals(AgentRunPhase.WAITING_MODEL, t.buildRunSnapshot(sid).phase)

        // idle -> ends turn cleanly
        assertTrue(t.apply("session.status", obj("""{"sessionID":"$sid","status":{"type":"idle"}}""")))
        assertFalse(t.isTurnActive)
        assertNull(t.retryNotice)

        // redundant idle when already inactive -> returns false (no-op)
        assertFalse(t.apply("session.status", obj("""{"sessionID":"$sid","status":{"type":"idle"}}""")))
    }

    private fun obj(json: String) = OpenCodeJson.parseToJsonElement(json).jsonObject

    @Test fun retryReportsHttpFailureInsteadOfGenericProviderBusy() {
        val t = OpenCodeTranscript("ses_network")
        t.apply("session.execution.started", obj("""{"sessionID":"ses_network"}"""))
        t.apply("session.retry.scheduled", obj("""{"sessionID":"ses_network","attempt":2,"error":{"type":"provider.http","status":503,"message":"Service unavailable"}}"""))
        assertTrue(t.retryNotice.orEmpty().contains("HTTP 503"))
        assertTrue(t.retryNotice.orEmpty().contains("Service unavailable"))
        assertEquals(AgentRunPhase.RETRYING, t.buildRunSnapshot("ses_network").phase)
        t.apply("session.retry.scheduled", obj("""{"sessionID":"ses_network","attempt":3,"error":{"type":"provider.network","message":"DNSResolutionFailed"}}"""))
        assertTrue(t.retryNotice.orEmpty().contains("DNSResolutionFailed"))
        assertFalse(t.retryNotice.orEmpty().contains("提供商繁忙"))
    }

    @Test
    fun legacyIdleDoesNotOverwriteNativeInterruptedOutcome() {
        val sid = "ses_interrupt"
        val t = OpenCodeTranscript(sid)
        val event = obj("""{"sessionID":"ses_interrupt"}""")
        t.apply("session.execution.started", event)
        t.apply("session.execution.interrupted", event)
        assertEquals(AgentRunPhase.INTERRUPTED, t.buildRunSnapshot(sid).phase)
        t.apply("session.idle", event)
        assertEquals(AgentRunPhase.INTERRUPTED, t.buildRunSnapshot(sid).phase)
        t.apply("session.execution.started", event)
        assertEquals(AgentRunPhase.WAITING_MODEL, t.buildRunSnapshot(sid).phase)
    }


    @Test
    fun recentHistoryKeepsEarlierMessagesAndRejectsUnanchoredPage() {
        val t = OpenCodeTranscript("tail")
        t.loadHistory(miniHistory, false)
        val recent = listOf(
            """{"id":"msg_a2","type":"assistant","content":[{"type":"text","text":"stored answer"}],"time":{"created":1001,"completed":1002}}""",
            """{"id":"msg_a3","type":"user","text":"next prompt","time":{"created":1003}}"""
        ).map { OpenCodeJson.parseToJsonElement(it).jsonObject }
        assertTrue(t.mergeRecentHistory(recent))
        val messages = t.toChatMessages("tail")
        assertEquals(3, messages.size)
        assertTrue(messages[0].content.contains("first prompt"))
        assertTrue(messages[1].content.contains("stored answer"))
        assertFalse(t.mergeRecentHistory(listOf(OpenCodeJson.parseToJsonElement(
            """{"id":"unrelated","type":"user","text":"other","time":{"created":2000}}"""
        ).jsonObject)))
        assertEquals(3, t.toChatMessages("tail").size)
    }


    @Test
    fun usageSummaryIsReusedAcrossTextDeltasAndUpdatedOnNativeUsage() {
        val t = OpenCodeTranscript("usage")
        t.apply("session.step.started", obj("""{"assistantMessageID":"a1","model":{"id":"m","providerID":"p"}}"""))
        val initial = t.buildSessionUsageSummary("usage")
        t.apply("session.text.delta", obj("""{"assistantMessageID":"a1","ordinal":0,"delta":"hello"}"""))
        org.junit.Assert.assertSame(initial, t.buildSessionUsageSummary("usage"))
        t.apply("session.step.ended", obj("""{"assistantMessageID":"a1","tokens":{"input":10,"output":3},"cost":0.01}"""))
        val measured = t.buildSessionUsageSummary("usage")
        assertEquals(10L, measured.totalInputTokens)
        t.apply("session.text.delta", obj("""{"assistantMessageID":"a1","ordinal":0,"delta":" world"}"""))
        org.junit.Assert.assertSame(measured, t.buildSessionUsageSummary("usage"))
        t.loadHistory(miniHistory, false)
        assertEquals(5L, t.buildSessionUsageSummary("usage").totalInputTokens)
        t.reset("usage")
        assertEquals(0L, t.buildSessionUsageSummary("usage").totalInputTokens)
    }

}
