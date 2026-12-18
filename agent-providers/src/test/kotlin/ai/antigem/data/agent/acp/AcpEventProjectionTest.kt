package ai.antigem.data.agent.acp

import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.ToolCall
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AcpEventProjectionTest {
    private fun event(raw: String) = Json.parseToJsonElement(raw).jsonObject
    private fun message() = ChatMessage(conversationId = "session", role = MessageRole.ASSISTANT, content = "", isStreaming = true)

    @Test
    fun removingAPlanAcrossTurnsOnlyClearsMatchingPlanInTheNativeSession() {
        val create = event("""{"sessionUpdate":"plan_update","plan":{"type":"items","planId":"a:plan:b","entries":[{"content":"Review","status":"pending"}]}}""")
        val sibling = event("""{"sessionUpdate":"plan_update","plan":{"type":"items","planId":"b","entries":[{"content":"Ship","status":"pending"}]}}""")
        val remove = event("""{"sessionUpdate":"plan_removed","planId":"a:plan:b"}""")
        val previousSession = message().let { projectAcpBlocks(it, it, create) }
        val previousTurn = message().let { projectAcpBlocks(it, it, create) }.let { projectAcpBlocks(it, it, sibling) }
            // A merged history keeps the local message ID and the replayed block ID.
            .copy(id = "retained-local-message-id")
        val currentTurn = message().copy(content = "Follow-up")
        val messages = listOf(previousSession, previousTurn, currentTurn)

        val removedId = requireNotNull(remove.acpRemovedPlanId())
        val result = removeAcpSessionPlans(messages, setOf(removedId), 1)
        assertSame(previousSession, result.first())
        assertEquals(listOf("Ship"), result[1].structuredBlocks.filterIsInstance<StructuredBlock.PlanProgress>()
            .flatMap { it.steps }.map { it.text })
        assertSame(currentTurn, result.last())
        assertSame(result, removeAcpSessionPlans(result, setOf(removedId), 1))
    }

    @Test
    fun replayedRemovalDoesNotRestoreAnObsoleteCachedPlan() {
        val cachedMessage = message().copy(content = "Answer")
        val create = event("""{"sessionUpdate":"plan_update","plan":{"type":"items","planId":"p","entries":[{"content":"Review","status":"pending"}]}}""")
        val cached = projectAcpBlocks(cachedMessage, cachedMessage, create)
        val replay = listOf(message().copy(content = "Answer"))
        val sanitizedCache = removeAcpSessionPlans(listOf(cached), setOf("p"))

        val restored = reconcileAcpHistory(sanitizedCache, replay).single()
        assertEquals(cached.id, restored.id)
        assertEquals("Answer", restored.content)
        assertEquals(listOf("Answer"), restored.structuredBlocks.filterIsInstance<StructuredBlock.Text>().map { it.markdown })
        assertTrue(restored.structuredBlocks.none { it is StructuredBlock.PlanProgress })
        assertSame(null, create.acpRemovedPlanId())
    }

    @Test
    fun toolMetadataPreservesDescriptionsAndLocationsAcrossPartialUpdates() {
        val base = ToolCall(id = "t", command = "edit")
        val first = projectAcpToolMetadata(base, null, event("""{"title":"Update chat","locations":[{"path":"/src/Chat.kt","line":42},{"path":"/src/Model.kt"}]}"""))
        assertEquals("Update chat", first.actionTitle)
        assertEquals(listOf("/src/Chat.kt", "/src/Model.kt"), first.filePaths)
        assertEquals(mapOf("/src/Chat.kt" to 42L), first.fileLineNumbers)
        val next = projectAcpToolMetadata(base, first, event("""{"status":"completed"}"""))
        assertEquals(first, next)
        val replaced = projectAcpToolMetadata(base, next, event("""{"locations":[{"path":"/src/Chat.kt"}]}"""))
        assertTrue(replaced.fileLineNumbers.isEmpty())
        val cleared = projectAcpToolMetadata(base, next, event("""{"title":"Done","locations":[]}"""))
        assertEquals("Done", cleared.actionTitle)
        assertTrue(cleared.filePaths.isEmpty())
        assertTrue(cleared.fileLineNumbers.isEmpty())
    }

    @Test
    fun agyToolSummaryTakesPrecedenceOverTheShellCommand() {
        val base = ToolCall(id = "t", name = "run_command", command = "printf beta")
        val started = projectAcpToolMetadata(base, null, event("""{"name":"run_command","title":"printf beta","rawInput":{"CommandLine":"printf beta","toolSummary":"Print the sample marker"}}"""), "agy")
        assertEquals("Print the sample marker", started.actionTitle)
        val completed = projectAcpToolMetadata(base, started, event("""{"status":"completed","title":"printf beta"}"""), "agy")
        assertEquals(started.actionTitle, completed.actionTitle)
    }

    @Test
    fun agyCompletedStepSnapshotUpdatesCurrentTurnPlan() {
        val before = message()
        val started = event("""{"sessionUpdate":"tool_call","toolCallId":"t","name":"update_steps","status":"in_progress","rawInput":{"steps":[{"title":"Read","status":"in_progress"},{"title":"Check","status":"pending"}]}}""")
        val running = ToolCall(id = "t", name = "update_steps", command = "Run update_steps")
        val first = projectAcpBlocks(before, before.copy(toolCalls = listOf(running)), started, providerId = "agy")
        assertTrue(first.structuredBlocks.none { it is StructuredBlock.PlanProgress })
        val completed = event("""{"sessionUpdate":"tool_call_update","toolCallId":"t","name":"update_steps","status":"completed","rawInput":{"steps":[{"title":"Read","status":"done"},{"title":"Check","status":"in_progress"}]}}""")
        val tool = running.copy(status = "SUCCESS")
        val second = projectAcpBlocks(first, first.copy(toolCalls = listOf(tool)), completed, providerId = "agy")
        val plan = second.structuredBlocks.filterIsInstance<StructuredBlock.PlanProgress>().single()
        assertEquals(listOf("Read", "Check"), plan.steps.map { it.text })
        assertEquals(listOf("completed", "in_progress"), plan.steps.map { it.status })
        assertEquals(ExecutionState.RUNNING, plan.status)
    }

    @Test
    fun acpNativeReadArgumentsFillMissingLocationLine() {
        val base = ToolCall(id = "t", name = "read_file", command = "File sample.txt")
        val agy = projectAcpToolMetadata(base, null, event("""{"name":"read_file","title":"File sample.txt","locations":[{"path":"/tmp/sample.txt"}],"rawInput":{"Path":"/tmp/sample.txt","StartLine":2,"EndLine":2}}"""), "agy")
        assertEquals(mapOf("/tmp/sample.txt" to 2L), agy.fileLineNumbers)
        val next = projectAcpToolMetadata(base, agy, event("""{"status":"completed","locations":[{"path":"/tmp/sample.txt"}]}"""), "agy")
        assertEquals(agy.fileLineNumbers, next.fileLineNumbers)
        val moved = projectAcpToolMetadata(base, next, event("""{"locations":[{"path":"/tmp/other.txt"}]}"""), "agy")
        assertTrue(moved.fileLineNumbers.isEmpty())
        val exact = projectAcpToolMetadata(base, next, event("""{"locations":[{"path":"/tmp/sample.txt","line":4}]}"""), "agy")
        assertEquals(mapOf("/tmp/sample.txt" to 4L), exact.fileLineNumbers)
        val openCode = projectAcpToolMetadata(base.copy(name = "read"), null,
            event("""{"locations":[{"path":"/tmp/sample.txt","line":7}],"rawInput":{"path":"sample.txt","offset":2,"limit":1}}"""), "opencode")
        assertEquals(mapOf("/tmp/sample.txt" to 7L), openCode.fileLineNumbers)
    }

    @Test
    fun acpSubagentToolPreservesTaskAndLifecycleWithoutInventingSessionIdentity() {
        val before = message()
        val tool = ToolCall(id = "t", name = "subagent", command = "subagent", status = "SUCCESS",
            inputRaw = """{"agent":"general","description":"Confirm sample contents","prompt":"Read line 2"}""")
        val projected = projectAcpBlocks(before, before.copy(toolCalls = listOf(tool)),
            event("""{"sessionUpdate":"tool_call_update","toolCallId":"t","status":"completed"}"""), providerId = "opencode")
        val child = projected.structuredBlocks.filterIsInstance<StructuredBlock.SubagentActivity>().single()
        assertEquals("Confirm sample contents", child.taskPrompt)
        assertEquals("general", child.agentType)
        assertEquals(null, child.childConversationId)
        assertEquals(ExecutionState.SUCCESS, child.status)
    }

    @Test
    fun openCodeBackgroundChildRemainsRunningWhenLaunchReturns() {
        val before = message()
        val tool = ToolCall(id = "t", name = "subagent", command = "subagent", status = "SUCCESS")
        val projected = projectAcpBlocks(before, before.copy(toolCalls = listOf(tool)),
            event("""{"sessionUpdate":"tool_call_update","toolCallId":"t","status":"completed","rawOutput":{"metadata":{"sessionID":"child","status":"running"}}}"""),
            providerId = "opencode")
        val child = projected.structuredBlocks.filterIsInstance<StructuredBlock.SubagentActivity>().single()
        assertEquals(ExecutionState.RUNNING, child.status)
        assertEquals(null, child.childConversationId)
    }

    @Test
    fun acpFullFileSnapshotsProduceAChangedLineHunkAndKeepItOnPartialUpdate() {
        val before = message()
        val tool = ToolCall(id = "t", name = "edit", command = "edit", status = "SUCCESS")
        val edit = event("""{"sessionUpdate":"tool_call_update","toolCallId":"t","status":"completed","content":[{"type":"diff","path":"/tmp/sample.txt","oldText":"alpha\nbeta\ngamma\n","newText":"alpha\ndelta\ngamma\n"}]}""")
        val result = projectAcpBlocks(before, before.copy(toolCalls = listOf(tool)), edit)
        val diff = result.structuredBlocks.filterIsInstance<StructuredBlock.FileDiff>().single()
        assertEquals("@@ -2,1 +2,1 @@\n-beta\n+delta", diff.entries.single().diffPreview)
        val next = projectAcpBlocks(result, result,
            event("""{"sessionUpdate":"tool_call_update","toolCallId":"t","status":"completed"}"""))
        assertEquals(diff, next.structuredBlocks.filterIsInstance<StructuredBlock.FileDiff>().single())
        for (replacement in listOf("[]", """[{"type":"content","content":{"type":"text","text":"No changes"}}]""")) {
            val cleared = projectAcpBlocks(next, next,
                event("""{"sessionUpdate":"tool_call_update","toolCallId":"t","content":$replacement}"""))
            assertTrue(cleared.structuredBlocks.none { it is StructuredBlock.FileDiff })
            assertEquals("t", cleared.structuredBlocks.filterIsInstance<StructuredBlock.ToolExecution>().single().toolCallId)
        }
    }

    @Test
    fun unrelatedEventsAndEmptyChunksRetainMessageIdentity() {
        val before = message().copy(content = "unchanged")
        assertSame(before, projectAcpBlocks(before, before,
            event("""{"sessionUpdate":"usage_update","used":12}""")))
        assertSame(before, projectAcpBlocks(before, before,
            event("""{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":""}}""")))
        val planned = projectAcpBlocks(before, before,
            event("""{"sessionUpdate":"plan","entries":[{"content":"edit","status":"completed"}]}"""))
        assertSame(planned, projectAcpBlocks(planned, planned,
            event("""{"sessionUpdate":"plan","entries":[{"content":"edit","status":"completed"}]}""")))
    }

    @Test
    fun textToolAndFinalTextPreserveNativeOrder() {
        var m = message()
        m = projectAcpBlocks(m, m.copy(content = "checking"), event("""{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"checking"}}"""))
        val tool = ToolCall(id = "t", command = "ls")
        m = projectAcpBlocks(m, m.copy(toolCalls = listOf(tool)), event("""{"sessionUpdate":"tool_call","toolCallId":"t"}"""))
        m = projectAcpBlocks(m, m.copy(content = "checkingdone"), event("""{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"done"}}"""))
        assertEquals(3, m.structuredBlocks.size)
        assertTrue((m.structuredBlocks[0] as StructuredBlock.Text).isIntermediate)
        assertEquals("t", (m.structuredBlocks[1] as StructuredBlock.ToolExecution).toolCallId)
        assertEquals("done", (m.structuredBlocks[2] as StructuredBlock.Text).markdown)
        assertEquals("TERMINATED", finishAcpMessage(m).toolCalls.single().status)
    }

    @Test
    fun setupMetadataCannotBeAttributedUntilNativeSessionIsKnown() {
        val root = event("""{"method":"session/update","params":{"sessionId":"root","update":{"sessionUpdate":"usage_update","used":12}}}""")
        val foreign = event("""{"method":"session/update","params":{"sessionId":"foreign","update":{"sessionUpdate":"usage_update","used":999}}}""")
        val missing = event("""{"method":"session/update","params":{"update":{"sessionUpdate":"usage_update","used":999}}}""")
        val tool = event("""{"method":"session/update","params":{"sessionId":"root","update":{"sessionUpdate":"tool_call","toolCallId":"t"}}}""")
        var pending = stageAcpSetupUpdate(emptyList(), root)
        pending = stageAcpSetupUpdate(pending, foreign)
        pending = stageAcpSetupUpdate(pending, missing)
        pending = stageAcpSetupUpdate(pending, tool)
        assertEquals(listOf(root, foreign), pending)
        assertEquals(listOf(root), pending.filter { acpEnvelopeHasSession(it, "root") })
        assertTrue(pending.none { acpEnvelopeHasSession(it, "") })
        val replacement = event("""{"method":"session/update","params":{"sessionId":"root","update":{"sessionUpdate":"usage_update","used":20}}}""")
        assertEquals(listOf(foreign, replacement), stageAcpSetupUpdate(pending, replacement))
    }

    @Test
    fun nativePromptEndPreservesRunningToolAndLateUpdateFindsOriginalMessage() {
        val tool = ToolCall(id = "daemon", command = "server", status = "RUNNING")
        val initial = message()
        val running = projectAcpBlocks(initial, initial.copy(toolCalls = listOf(tool)),
            event("""{"sessionUpdate":"tool_call","toolCallId":"daemon"}"""))
        val ended = finishAcpMessage(running, terminateUnfinishedWork = false)
        assertEquals(false, ended.isStreaming)
        assertEquals("RUNNING", ended.toolCalls.single().status)
        assertEquals(ExecutionState.RUNNING, (ended.structuredBlocks.single() as StructuredBlock.ToolExecution).status)
        val late = event("""{"sessionUpdate":"tool_call_update","toolCallId":"daemon","status":"completed"}""")
        val messages = listOf(ended, message())
        assertEquals(0, acpToolUpdateOwnerIndex(messages, late, 0))
        assertEquals(-1, acpToolUpdateOwnerIndex(messages, late, 1))
        assertEquals(-1, acpToolUpdateOwnerIndex(messages, event("""{"sessionUpdate":"tool_call_update","toolCallId":"other"}"""), 0))
    }

    @Test
    fun foregroundOwnershipRequiresStreamingAssistantNotPreparingRequestOrBackgroundMessage() {
        val old = message().copy(isStreaming = false)
        val background = message().copy(isStreaming = false)
        val user = ChatMessage(conversationId = "session", role = MessageRole.USER, content = "next")
        assertEquals(false, acpHasForegroundAssistant(emptyList()))
        assertEquals(false, acpHasForegroundAssistant(listOf(old, background)))
        assertEquals(false, acpHasForegroundAssistant(listOf(old, user)))
        assertEquals(true, acpHasForegroundAssistant(listOf(old, background, user, message())))
    }

    @Test
    fun closingBackgroundNarrationPreservesNativeToolState() {
        val initial = message()
        val tool = ToolCall(id = "scheduled", command = "schedule", status = "RUNNING")
        val running = projectAcpBlocks(initial, initial.copy(toolCalls = listOf(tool)),
            event("""{"sessionUpdate":"tool_call","toolCallId":"scheduled"}"""))
        val background = projectAcpBlocks(running, running.copy(content = "wake"),
            event("""{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"wake"}}"""))
            .copy(isStreaming = false)
        val closed = finishAcpMessage(background, terminateUnfinishedWork = false)
        assertEquals(false, closed.structuredBlocks.filterIsInstance<StructuredBlock.Text>().single().isStreaming)
        assertEquals("RUNNING", closed.toolCalls.single().status)
        assertEquals(ExecutionState.RUNNING, closed.structuredBlocks.filterIsInstance<StructuredBlock.ToolExecution>().single().status)
    }

    @Test
    fun terminalToolUpdateWithoutDiffKeepsOriginalDiffAndUpdatesStatus() {
        val initial = message()
        val tool = ToolCall(id = "edit", command = "edit", status = "RUNNING")
        val running = projectAcpBlocks(initial, initial.copy(toolCalls = listOf(tool)),
            event("""{"sessionUpdate":"tool_call","toolCallId":"edit","content":[{"type":"diff","path":"/a","newText":"new"}]}"""))
        val done = projectAcpBlocks(running, running.copy(toolCalls = listOf(tool.copy(status = "SUCCESS"))),
            event("""{"sessionUpdate":"tool_call_update","toolCallId":"edit","status":"completed"}"""))
        val diff = done.structuredBlocks.filterIsInstance<StructuredBlock.FileDiff>().single()
        assertEquals(ExecutionState.SUCCESS, diff.status)
        assertEquals("/a", diff.entries.single().path)
    }

    @Test
    fun confirmedChildCancelOnlyMarksUnfinishedToolsAndAcceptsLaterNativeResult() {
        val initial = message()
        val running = ToolCall(id = "running", command = "run", status = "RUNNING")
        val complete = ToolCall(id = "complete", command = "done", status = "SUCCESS")
        var observed = projectAcpBlocks(initial, initial.copy(toolCalls = listOf(running)),
            event("""{"sessionUpdate":"tool_call","toolCallId":"running"}"""))
        observed = projectAcpBlocks(observed, observed.copy(toolCalls = listOf(running, complete)),
            event("""{"sessionUpdate":"tool_call","toolCallId":"complete"}"""))
        val cancelled = cancelAcpChildMessage(observed)
        assertEquals(listOf("CANCELED", "SUCCESS"), cancelled.toolCalls.map { it.status })
        assertEquals(listOf(ExecutionState.CANCELED, ExecutionState.SUCCESS),
            cancelled.structuredBlocks.filterIsInstance<StructuredBlock.ToolExecution>().map { it.status })
        val late = projectAcpBlocks(cancelled, cancelled.copy(toolCalls = listOf(running.copy(status = "SUCCESS"), complete)),
            event("""{"sessionUpdate":"tool_call_update","toolCallId":"running","status":"completed"}"""))
        assertEquals(ExecutionState.SUCCESS, late.structuredBlocks.filterIsInstance<StructuredBlock.ToolExecution>().first().status)
    }

    @Test
    fun sessionReferencesOnlyLinkKnownChildrenAndDoNotAssertActivity() {
        val initial = message()
        val tool = ToolCall(id = "t", command = "delegate")
        val linked = projectAcpBlocks(initial, initial.copy(toolCalls = listOf(tool)),
            event("""{"sessionUpdate":"tool_call","toolCallId":"t","content":[{"type":"session","sessionId":"child"},{"type":"session","sessionId":"foreign"},{"type":"session","sessionId":"child"}]}"""),
            knownChild = { it == "child" })
        val reference = linked.structuredBlocks.filterIsInstance<StructuredBlock.SubagentActivity>().single()
        assertEquals("child", reference.childConversationId)
        assertEquals(ExecutionState.UNKNOWN, reference.status)
        val preserved = projectAcpBlocks(linked, linked,
            event("""{"sessionUpdate":"tool_call_update","toolCallId":"t","status":"completed"}"""))
        assertEquals(reference, preserved.structuredBlocks.filterIsInstance<StructuredBlock.SubagentActivity>().single())
        val removed = projectAcpBlocks(preserved, preserved,
            event("""{"sessionUpdate":"tool_call_update","toolCallId":"t","content":[]}"""))
        assertTrue(removed.structuredBlocks.none { it is StructuredBlock.SubagentActivity })
    }

    @Test
    fun planUpdatesReplaceSnapshotAndDiffPreservesReportedText() {
        var m = message()
        m = projectAcpBlocks(m, m, event("""{"sessionUpdate":"plan","entries":[{"content":"edit","status":"in_progress","priority":"high"}]}"""))
        m = projectAcpBlocks(m, m, event("""{"sessionUpdate":"plan","entries":[{"content":"edit","status":"completed","priority":"high"}]}"""))
        val plan = m.structuredBlocks.single() as StructuredBlock.PlanProgress
        assertEquals(ExecutionState.SUCCESS, plan.status)
        assertEquals(1, plan.completedCount)
        val tool = ToolCall(id = "edit", command = "edit", status = "SUCCESS")
        m = projectAcpBlocks(m, m.copy(toolCalls = listOf(tool)), event("""{"sessionUpdate":"tool_call_update","toolCallId":"edit","content":[{"type":"diff","path":"/a","oldText":"old","newText":"new"}]}"""))
        val diff = m.structuredBlocks.filterIsInstance<StructuredBlock.FileDiff>().single().entries.single()
        assertEquals("/a", diff.path)
        assertEquals("@@ -1,1 +1,1 @@\n-old\n\\ No newline at end of file\n+new\n\\ No newline at end of file", diff.diffPreview)
    }
    @Test
    fun openCodeNativeRetryAndCompactionMarkersPreserveRootActivity() {
        val retryEvent = event("""{"sessionUpdate":"session_info_update","_meta":{"opencode/retry":{"attempt":1,"error":{"type":"provider.rate-limit","status":429,"message":"Rate limit"}}}}""")
        val (retry, _) = projectOpenCodeAcpActivity(null, null, retryEvent)
        assertEquals(AgentRunPhase.RATE_LIMITED, openCodeAcpActivityPhase(retry, null))
        val (retained, compaction) = projectOpenCodeAcpActivity(retry, null,
            event("""{"sessionUpdate":"session_info_update","_meta":{"opencode/compaction":{"status":"started","messageId":"root"}}}"""))
        assertEquals(retry, retained)
        assertEquals(AgentRunPhase.COMPACTING, openCodeAcpActivityPhase(retained, compaction))
        val child = event("""{"sessionUpdate":"session_info_update","_meta":{"opencode/child-session":{"id":"child"},"opencode/retry":null,"opencode/compaction":{"status":"completed","messageId":"root"}}}""")
        assertEquals(retained to compaction, projectOpenCodeAcpActivity(retained, compaction, child))
        val unrelated = event("""{"sessionUpdate":"session_info_update","_meta":{"opencode/compaction":{"status":"failed","messageId":"other"}}}""")
        assertEquals(retained to compaction, projectOpenCodeAcpActivity(retained, compaction, unrelated))
        val end = event("""{"sessionUpdate":"session_info_update","_meta":{"opencode/retry":null,"opencode/compaction":{"status":"completed","messageId":"root"}}}""")
        val (clearedRetry, clearedCompaction) = projectOpenCodeAcpActivity(retained, compaction, end)
        assertEquals(null, openCodeAcpActivityPhase(clearedRetry, clearedCompaction))
    }

    @Test
    fun openCodeFileResourceUsesNativePathAndEscapesFileNames() {
        val path = "/projects/spec #1 中文.md"
        val block = openCodeAcpFileResource(path, "spec #1 中文.md", "text/markdown")
        assertEquals(event("""{"type":"resource_link","uri":"file:///projects/spec%20%231%20%E4%B8%AD%E6%96%87.md","name":"spec #1 中文.md","mimeType":"text/markdown"}"""), block)
        assertEquals(path, java.net.URI(block.getValue("uri").toString().trim('"')).path)
    }

    @Test
    fun acpAssistantTurnIdsAreDeterministicAndPreservedAcrossReconcile() {
        val convId = "acp-conv-1"
        val user0 = ChatMessage(conversationId = convId, role = MessageRole.USER, content = "hi")
        val turn0Id = acpNextAssistantTurnId(convId, listOf(user0))
        assertEquals("acp-turn-acp-conv-1-0", turn0Id)
        assertEquals(turn0Id, acpDeterministicTurnId(convId, 0))

        val asst0 = ChatMessage(
            conversationId = convId,
            role = MessageRole.ASSISTANT,
            content = "hello",
            nativeTurnId = turn0Id
        )
        val user1 = ChatMessage(conversationId = convId, role = MessageRole.USER, content = "next")
        val turn1Id = acpNextAssistantTurnId(convId, listOf(user0, asst0, user1))
        assertEquals("acp-turn-acp-conv-1-1", turn1Id)

        // Legacy cached message without nativeTurnId gets upgraded from replayed deterministic nativeTurnId.
        val legacyLocal = ChatMessage(conversationId = convId, role = MessageRole.ASSISTANT, content = "hello")
        val replayed = ChatMessage(
            conversationId = convId,
            role = MessageRole.ASSISTANT,
            content = "hello",
            nativeTurnId = turn0Id
        )
        val reconciled = reconcileAcpHistory(listOf(legacyLocal), listOf(replayed)).single()
        assertEquals(legacyLocal.id, reconciled.id)
        assertEquals(turn0Id, reconciled.nativeTurnId)
    }

}
