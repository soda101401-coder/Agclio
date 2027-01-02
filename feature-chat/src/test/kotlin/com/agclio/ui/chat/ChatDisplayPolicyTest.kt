package com.agclio.ui.chat

import com.agclio.domain.model.CanonicalFileDiffEntry
import com.agclio.domain.model.CanonicalTurnFeedSummary
import com.agclio.domain.model.ChatDisplayMode
import com.agclio.domain.model.ChatDisplayPolicy
import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.ExecutionState
import com.agclio.domain.model.MessageRole
import com.agclio.domain.model.StructuredBlock
import com.agclio.domain.model.ToolCall
import com.agclio.domain.model.ToolType
import com.agclio.ui.components.MarkdownBlock
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

class ChatDisplayPolicyTest {
    private fun tool(index: Int, type: ToolType = ToolType.BASH, status: String = "SUCCESS") =
        ChatFeedItem.AssistantBlock(
            messageId = "reply", blockIndex = index,
            block = MarkdownBlock.AgentTool(ToolCall(
                id = "tool-$index", name = if (type == ToolType.SYSTEM_NOTIFICATION) "system_notice" else "tool",
                toolType = type, command = "command-$index", status = status, output = "output-$index"
            )),
            isFirst = index == 0, isLast = false
        )

    private fun display(items: List<ChatFeedItem>, mode: ChatDisplayMode,
                        expanded: Set<String> = emptySet(), policy: ChatDisplayPolicy = ChatDisplayPolicy.forMode(mode)) =
        applyDisplayPolicyAndFolding(items, policy, expanded)

    @Test
    fun currentRustDiffProjectionNeverReparsesEvenWhenEmptyOrMissing() {
        val prompt = ChatFeedItem.User(ChatMessage(id = "prompt", conversationId = "chat", role = MessageRole.USER, content = "go"))
        val item = tool(0, type = ToolType.EDIT_FILE)
        val raw = item.block as MarkdownBlock.AgentTool
        val edit = item.copy(block = raw.copy(toolCall = raw.toolCall.copy(filePaths = listOf("old-raw.kt"))))
        val stale = ChatFeedItem.Structured("reply", StructuredBlock.FileDiff(
            id = "old-diff", entries = listOf(com.agclio.domain.model.FileDiffEntry("old-raw.kt"))
        ))
        val items = listOf(prompt, edit, stale)
        fun paths(rows: List<ChatFeedItem>) = rows.filterIsInstance<ChatFeedItem.Structured>()
            .mapNotNull { it.block as? StructuredBlock.FileDiff }.flatMap { it.entries }.map { it.path }
        val complete = CanonicalTurnFeedSummary("prompt", "reply", "reply", diffProjectionComplete = true)
        assertTrue(paths(mergeTurnFileDiffsInFeed(items, turnSummaries = mapOf(prompt.key to complete))).isEmpty())
        assertTrue(paths(mergeTurnFileDiffsInFeed(items, turnSummaries = mapOf(prompt.key to null))).isEmpty())
        val canonical = complete.copy(mergedFileDiffs = listOf(CanonicalFileDiffEntry("native.kt", "modify")),
            diffStatus = "SUCCESS")
        assertEquals(listOf("native.kt"), paths(mergeTurnFileDiffsInFeed(items, turnSummaries = mapOf(prompt.key to canonical))))
        // Explicitly old remote receipts have no completeness proof; legacy input remains readable.
        assertEquals(listOf("old-raw.kt"), paths(mergeTurnFileDiffsInFeed(items,
            turnSummaries = mapOf(prompt.key to complete.copy(diffProjectionComplete = false)))))
    }

    @Test
    fun nativeToolRowsKeepTheirKeysAcrossProgressAndParallelResults() {
        val prompt = ChatFeedItem.User(ChatMessage(id = "prompt", conversationId = "chat", role = MessageRole.USER, content = "go"))
        val a = tool(0, status = "RUNNING").copy(nativeToolKey = "item_A")
        val b = tool(1, status = "RUNNING").copy(nativeToolKey = "item_B")
        val before = display(listOf(prompt, a, b), ChatDisplayMode.STANDARD)
        val group = before.filterIsInstance<ChatFeedItem.CompletedTools>().single()
        assertTrue(group.isRunning)
        assertEquals(listOf(a, b), group.records)

        val aBlock = a.block as MarkdownBlock.AgentTool
        val finishedA = a.copy(blockIndex = 1, block = aBlock.copy(
            toolCall = aBlock.toolCall.copy(status = "SUCCESS", output = "done")
        ))
        assertEquals(a.key, finishedA.key)
        val expanded = setOf(group.firstBlockKey)
        val partial = display(listOf(prompt, finishedA, b), ChatDisplayMode.STANDARD, expanded)
        val runningGroup = partial.filterIsInstance<ChatFeedItem.CompletedTools>().single()
        assertEquals(group.key, runningGroup.key)
        assertTrue(runningGroup.isRunning)
        assertEquals(listOf(finishedA, b), runningGroup.records)

        val bBlock = b.block as MarkdownBlock.AgentTool
        val failedB = b.copy(block = bBlock.copy(
            toolCall = bBlock.toolCall.copy(status = "FAILED")
        ))
        val complete = display(listOf(prompt, finishedA, failedB), ChatDisplayMode.STANDARD, expanded)
        val after = complete.filterIsInstance<ChatFeedItem.CompletedTools>().single()
        assertEquals(group.key, after.key)
        assertTrue(after.expanded)
        assertEquals(1, after.failureCount)
        assertTrue(failedB in after.records)
        assertFalse(after.isRunning)
    }

    @Test
    fun nativeToolRowsAreScopedToTheOwningConversationTurnAndTrajectory() {
        fun row(conversation: String, message: String, turn: String, trajectory: String): ChatFeedItem {
            val tool = ToolCall(id = "step-5", command = "read", trajectoryId = trajectory)
            val block = StructuredBlock.ToolExecution(id = "tool-5", nativeEventId = "5", toolCallId = tool.id, toolCall = tool)
            return ChatFeedCache.getOrParse(ChatMessage(
                id = message, conversationId = conversation, nativeTurnId = turn, role = MessageRole.ASSISTANT,
                content = "", structuredBlocks = listOf(block), isStreaming = true,
            )).single()
        }
        val key = row("chat", "reply-in-progress", "turn", "trajectory").key
        assertEquals(key, row("chat", "saved-reply", "turn", "trajectory").key)
        assertNotEquals(key, row("chat", "saved-reply", "next-turn", "trajectory").key)
        assertNotEquals(key, row("chat", "saved-reply", "turn", "subagent-trajectory").key)
        assertNotEquals(key, row("different-chat", "saved-reply", "turn", "trajectory").key)
    }

    @Test
    fun plansAreSeparateFromExecutionRecordsAndOnlyCurrentPlanMovesToComposer() {
        val oldPrompt = ChatFeedItem.User(ChatMessage(id = "old", conversationId = "c", role = MessageRole.USER, content = "old"))
        val prompt = ChatFeedItem.User(ChatMessage(id = "new", conversationId = "c", role = MessageRole.USER, content = "new"))
        val oldPlan = ChatFeedItem.Structured("old-reply", StructuredBlock.PlanProgress(id = "older"))
        val plan = ChatFeedItem.Structured("reply", StructuredBlock.PlanProgress(id = "current", status = ExecutionState.RUNNING))
        val input = listOf(oldPrompt, oldPlan, prompt, plan)
        val rendered = display(input, ChatDisplayMode.STANDARD)
        assertTrue(rendered.contains(plan))
        assertEquals(listOf(oldPrompt, oldPlan, prompt), withoutCurrentTurnPlans(rendered))
    }

    @Test
    fun hidingComposerPlansReusesFeedWhenTheLatestTurnHasNoPlan() {
        val prompt = ChatFeedItem.User(ChatMessage(id = "prompt", conversationId = "c", role = MessageRole.USER, content = "go"))
        val supplement = ChatFeedItem.User(prompt.message.copy(id = "extra", isSupplement = true))
        val oldPlan = ChatFeedItem.Structured("older", StructuredBlock.PlanProgress(id = "older"))
        val previousTurn = listOf(supplement, oldPlan)
        val nextTurn = listOf(prompt, oldPlan, prompt.copy(message = prompt.message.copy(id = "next")), tool(0), supplement)

        assertSame(previousTurn, withoutCurrentTurnPlans(previousTurn))
        assertSame(nextTurn, withoutCurrentTurnPlans(nextTurn))
    }

    @Test
    fun hidingComposerPlansRemovesOnlyPlansAfterTheLatestRealPrompt() {
        val prompt = ChatFeedItem.User(ChatMessage(id = "prompt", conversationId = "c", role = MessageRole.USER, content = "go"))
        val supplement = ChatFeedItem.User(prompt.message.copy(id = "extra", isSupplement = true))
        val oldPlan = ChatFeedItem.Structured("older", StructuredBlock.PlanProgress(id = "older"))
        val first = ChatFeedItem.Structured("reply", StructuredBlock.PlanProgress(id = "first"))
        val last = ChatFeedItem.Structured("reply", StructuredBlock.PlanProgress(id = "last"))
        val nonPlan = tool(0)
        val feed = listOf(oldPlan, prompt, first, supplement, nonPlan, supplement, last)

        assertEquals(listOf(oldPlan, prompt, supplement, nonPlan, supplement), withoutCurrentTurnPlans(feed))
    }

    @Test
    fun standardFoldsWithLegacyZeroThresholdButDetailedKeepsRecordsSeparate() {
        val records = listOf(tool(0), tool(1, status = "FAILED"))
        val standard = ChatDisplayPolicy.forMode(ChatDisplayMode.STANDARD)
        val folded = applyDisplayPolicyAndFolding(records, standard, emptySet(), foldMinimum = 0)
        val group = folded.single() as ChatFeedItem.CompletedTools
        assertFalse(group.expanded)
        assertEquals(records, group.records)
        assertEquals(1, group.failureCount)
        val expanded = applyDisplayPolicyAndFolding(records, standard, setOf(group.firstBlockKey), foldMinimum = 0)
        assertTrue((expanded.single() as ChatFeedItem.CompletedTools).expanded)
        assertEquals(records, applyDisplayPolicyAndFolding(records,
            ChatDisplayPolicy.forMode(ChatDisplayMode.DETAILED), emptySet(), foldMinimum = 0))
        assertEquals(listOf(tool(0)), applyDisplayPolicyAndFolding(listOf(tool(0)),
            standard, emptySet(), foldMinimum = 2))
    }

    @Test
    fun protocolCommentaryStaysInConversationOutsideToolRecords() {
        val notice = tool(1).copy(block = MarkdownBlock.Paragraph("Checking context"), isIntermediate = true)
        val answer = tool(2).copy(block = MarkdownBlock.Paragraph("Final answer"))
        val input = listOf(tool(0), notice, answer)
        val standard = display(input, ChatDisplayMode.STANDARD)
        assertEquals(listOf(tool(0)), (standard.first() as ChatFeedItem.CompletedTools).records)
        assertEquals(notice, standard[1])
        assertEquals(answer, standard.last())
        assertEquals(input, display(input, ChatDisplayMode.DETAILED))
    }

    @Test
    fun capsuleAnchorsAtTopOfTurnEvenAfterAnUpdateAndSupplement() {
        val prompt = ChatFeedItem.User(ChatMessage(id = "prompt", conversationId = "c",
            role = MessageRole.USER, content = "Inspect"))
        val update = tool(0).copy(block = MarkdownBlock.Paragraph("Checking"), isIntermediate = true)
        val extra = ChatFeedItem.User(prompt.message.copy(id = "extra", isSupplement = true))
        val steps = listOf(tool(1), tool(2, status = "RUNNING"))
        val before = listOf(prompt, update, extra)
        val parser = ChatFeedCache.SessionParser()
        val policy = ChatDisplayPolicy.forMode(ChatDisplayMode.STANDARD)
        assertEquals(before, parser.applyDisplayPolicy(before, policy, emptySet(), 1))
        val visible = withoutCurrentTurnPlans(parser.applyDisplayPolicy(before + steps, policy, emptySet(), 1))
        val capsule = visible.filterIsInstance<ChatFeedItem.CompletedTools>().single()
        assertEquals(listOf(prompt, capsule, update, extra), visible)
        assertEquals(prompt.key, capsule.firstBlockKey)
        assertEquals(steps, capsule.records)
        assertTrue(capsule.isRunning)
    }

    @Test
    fun liveAndCompletedProcessKeepSameDisclosureKey() {
        val thought = ChatFeedItem.AssistantThinking("reply", "thinking", 100L, false)
        val running = tool(0, status = "RUNNING")
        val notice = tool(1, ToolType.SYSTEM_NOTIFICATION)
        val live = display(listOf(thought, running, notice), ChatDisplayMode.STANDARD)
        val group = live.single() as ChatFeedItem.CompletedTools
        assertTrue(group.isRunning)
        assertEquals(2, group.count)
        assertEquals(1, group.thinkingCount)
        assertEquals(1, group.noticeCount)
        assertEquals(0, group.categoryCounts.sumOf { it.count })
        val completed = display(listOf(thought, tool(0), notice), ChatDisplayMode.STANDARD)
        val finished = completed.single() as ChatFeedItem.CompletedTools
        assertEquals(group.key, finished.key)
        assertEquals(3, finished.count)
        assertEquals(1, finished.categoryCounts.sumOf { it.count })
        assertFalse(finished.isRunning)
        val expanded = display(listOf(thought, tool(0), notice), ChatDisplayMode.STANDARD, expanded = setOf(group.firstBlockKey))
        assertEquals(listOf(thought, tool(0), notice), (expanded.single() as ChatFeedItem.CompletedTools).records)
    }

    @Test
    fun routineNotificationIsNotAStandaloneSystemCard() {
        val notice = tool(0, ToolType.SYSTEM_NOTIFICATION)
        for (mode in listOf(ChatDisplayMode.CONCISE, ChatDisplayMode.STANDARD)) {
            val result = display(listOf(notice), mode)
            assertTrue(result.single() is ChatFeedItem.CompletedTools)
        }
        assertEquals(listOf(notice), display(listOf(notice), ChatDisplayMode.DETAILED))
        val hidden = ChatDisplayPolicy.forMode(ChatDisplayMode.STANDARD).copy(showToolCalls = false)
        assertTrue(display(listOf(notice), ChatDisplayMode.STANDARD, policy = hidden).isEmpty())
    }

    @Test
    fun approvalsAndFinalTextStayVisibleWhileFailedToolsRemainInSingleExecutionGroup() {
        val approval = tool(1, status = "PENDING_APPROVAL")
        val failure = tool(2, status = "FAILED")
        val image = tool(3, ToolType.GENERATE_IMAGE)
        val text = ChatFeedItem.AssistantBlock("reply", 4, MarkdownBlock.Paragraph("Final answer"), false, true)
        val input = listOf(tool(0), approval, failure, image, text)
        val result = display(input, ChatDisplayMode.CONCISE)
        val group = result.filterIsInstance<ChatFeedItem.CompletedTools>().single()
        assertEquals(group, result.first())
        assertEquals(1, group.failureCount)
        assertEquals(listOf(tool(0), failure), group.records)
        assertEquals(listOf(approval, image, text), result.drop(1))
        val expanded = display(input, ChatDisplayMode.CONCISE, expanded = setOf(group.firstBlockKey))
        assertEquals(listOf(tool(0), failure), (expanded.first() as ChatFeedItem.CompletedTools).records)
    }

    @Test
    fun failedToolRetainsDetailsEvenWhenRoutineToolsAreHidden() {
        val failure = tool(0, status = "FAILED")
        val policy = ChatDisplayPolicy.forMode(ChatDisplayMode.STANDARD).copy(
            showToolCalls = false, showToolResults = false)
        val collapsed = display(listOf(failure), ChatDisplayMode.STANDARD, policy = policy)
        val group = collapsed.single() as ChatFeedItem.CompletedTools
        assertEquals(1, group.failureCount)
        val expanded = display(listOf(failure), ChatDisplayMode.STANDARD,
            expanded = setOf(group.firstBlockKey), policy = policy)
        assertEquals(listOf(failure), (expanded.single() as ChatFeedItem.CompletedTools).records)
    }

    @Test
    fun interruptedAndUnmappedRoutineStepsFoldInNativeOrder() {
        val stopped = listOf("CANCELED", "TERMINATED", "REJECTED", "unknown-legacy-status")
            .mapIndexed { index, status -> tool(index, status = status) }
        val rendered = display(stopped, ChatDisplayMode.STANDARD)
        assertEquals(stopped, (rendered.single() as ChatFeedItem.CompletedTools).records)
    }

    @Test
    fun toolAttachmentsAndPendingRequestsStayInlineWithRoutineToolsHidden() {
        fun output(index: Int, value: String): ChatFeedItem.AssistantBlock {
            val item = tool(index)
            val call = (item.block as MarkdownBlock.AgentTool).toolCall
            return item.copy(block = MarkdownBlock.AgentTool(call.copy(output = value)))
        }
        val items = listOf(
            output(0, "file:///project/report.pdf"),
            output(1, "  file:///project/screenshot.png"),
            tool(2, status = "PENDING_APPROVAL"),
            tool(3, type = ToolType.ASK_CHOICE),
        )
        val policy = ChatDisplayPolicy.forMode(ChatDisplayMode.STANDARD).copy(
            showToolCalls = false, showToolResults = false)
        assertEquals(items, display(items, ChatDisplayMode.STANDARD, policy = policy))
    }

    @Test
    fun singleDiagnosticReplyOwnsOneFooterWithoutReplacingNormalReplyActions() {
        val payload = "thread already has an active writer"
        val error = StructuredBlock.ErrorDetail("error", title = "Codex 未接收消息", userMessage = payload)
        val message = ChatMessage(id = "error-reply", conversationId = "c",
            role = MessageRole.ASSISTANT, content = "", structuredBlocks = listOf(error))
        fun footer(msg: ChatMessage) = ChatFeedCache.getOrParse(msg)
            .filterIsInstance<ChatFeedItem.AssistantFooter>().single()
        assertEquals(payload, footer(message).diagnosticText)
        assertNull(footer(message.copy(structuredBlocks = listOf(error, StructuredBlock.Text("answer",
            sequence = 1, markdown = "Result", isFinal = true)))).diagnosticText)
        assertNull(footer(message.copy(structuredBlocks = listOf(error, error.copy(id = "other", sequence = 1)))).diagnosticText)
        val raw = StructuredBlock.RawEventFallback("raw", provider = "ACP", eventType = "event", rawPayload = payload)
        assertTrue(ChatFeedCache.getOrParse(message.copy(structuredBlocks = listOf(raw))).isEmpty())
        val failedRaw = raw.copy(status = ExecutionState.FAILED)
        val failedRawMessage = message.copy(structuredBlocks = listOf(failedRaw))
        val previousDebug = com.agclio.data.preferences.AppBuildConfig.isDebug
        try {
            com.agclio.data.preferences.AppBuildConfig.isDebug = false
            assertTrue(ChatFeedCache.getOrParse(failedRawMessage.copy(id = "release-raw")).isEmpty())
            com.agclio.data.preferences.AppBuildConfig.isDebug = true
            val failedItems = ChatFeedCache.getOrParse(failedRawMessage)
            assertEquals(failedRaw, failedItems.filterIsInstance<ChatFeedItem.Structured>().single().block)
            // App-owned header is localized; the shared footer copies the original provider/event
            // together with the raw developer diagnostic, not a translated or truncated payload.
            assertEquals("ACP · event\n\n$payload", footer(failedRawMessage).diagnosticText)
            val summarizedRaw = failedRawMessage.copy(structuredBlocks = listOf(failedRaw.copy(summary = "Native summary")))
            assertEquals("ACP · event\n\nNative summary\n\n$payload", footer(summarizedRaw).diagnosticText)
            val repeatedRaw = failedRawMessage.copy(structuredBlocks = listOf(failedRaw.copy(summary = payload)))
            assertEquals("ACP · event\n\n$payload", footer(repeatedRaw).diagnosticText)
            val rawAndAnswer = failedRawMessage.copy(structuredBlocks = listOf(
                failedRaw, StructuredBlock.Text("raw-answer", sequence = 1, markdown = "Result", isFinal = true)
            ))
            assertNull(footer(rawAndAnswer).diagnosticText)
        } finally {
            com.agclio.data.preferences.AppBuildConfig.isDebug = previousDebug
        }
        val legacy = message.copy(content = "<!-- error -->\nCodex 未接收消息\n$payload\n<!-- /error -->", structuredBlocks = emptyList())
        assertEquals(payload, footer(legacy).diagnosticText)
    }

    @Test
    fun switchesHideLiveThoughtAndOutputButKeepActiveToolAndFinalText() {
        val thought = ChatFeedItem.AssistantThinking("reply", "thought", null, true)
        val running = tool(0, status = "RUNNING")
        val intermediate = ChatFeedItem.AssistantBlock("reply", 1, MarkdownBlock.Paragraph("Checking"), false, false, true)
        val final = ChatFeedItem.AssistantBlock("reply", 2, MarkdownBlock.Paragraph("Done"), false, true)
        val policy = ChatDisplayPolicy.forMode(ChatDisplayMode.DETAILED).copy(
            showThinking = false, showToolResults = false, showIntermediateText = false)
        val result = display(listOf(thought, running, intermediate, final), ChatDisplayMode.DETAILED, policy = policy)
        assertEquals(2, result.size)
        assertEquals("", ((result.first() as ChatFeedItem.AssistantBlock).block as MarkdownBlock.AgentTool).toolCall.output)
        assertEquals(final, result.last())
    }

    @Test
    fun structuredFailedNoticeDoesNotLoseItsStatus() {
        val message = ChatMessage(id = "reply", conversationId = "conversation", role = MessageRole.ASSISTANT,
            content = "", structuredBlocks = listOf(StructuredBlock.SystemNotice(
                id = "notice", status = ExecutionState.FAILED, content = "CI failed"
            )))
        val items = ChatFeedCache.getOrParse(message)
        val result = display(items, ChatDisplayMode.CONCISE)
        val notice = result.filterIsInstance<ChatFeedItem.AssistantBlock>().single()
        assertEquals("FAILED", (notice.block as MarkdownBlock.AgentTool).toolCall.status)
        assertFalse(result.any { it is ChatFeedItem.CompletedTools })
    }

    @Test
    fun supplementRemainsInlineAndDoesNotIntroduceAReplyFooterOrDayDivider() {
        val prompt = ChatMessage(id = "prompt", conversationId = "c", role = MessageRole.USER,
            content = "Build", createdAt = 1000L)
        val before = ChatMessage(id = "before", conversationId = "c", role = MessageRole.ASSISTANT,
            content = "Checking progress", createdAt = 2000L)
        val supplement = prompt.copy(id = "supplement", content = "Check again", createdAt = 86400000L,
            isSupplement = true)
        val after = before.copy(id = "after", content = "Done", createdAt = 86401000L)
        val feed = ChatFeedCache.buildFeedItems(listOf(prompt, before, supplement, after), "model",
            dividers = true, formatDay = { it.toString() }, modelName = { it })
        assertEquals(listOf("USER", "SUPPLEMENT"), feed.filterIsInstance<ChatFeedItem.User>().map { it.contentType })
        assertEquals(listOf("after"), feed.filterIsInstance<ChatFeedItem.AssistantFooter>().map { it.message.id })
        assertEquals(1, feed.filterIsInstance<ChatFeedItem.Divider>().size)
        for (mode in ChatDisplayMode.entries) {
            assertTrue(display(feed, mode).filterIsInstance<ChatFeedItem.User>().any { it.message.id == supplement.id })
        }
        // A subsequent ordinary prompt is a real new turn.
        val ordinary = supplement.copy(isSupplement = false)
        val normalFeed = ChatFeedCache.buildFeedItems(listOf(prompt, before, ordinary, after), "model",
            dividers = true, formatDay = { it.toString() }, modelName = { it })
        assertEquals(listOf("USER", "USER"), normalFeed.filterIsInstance<ChatFeedItem.User>().map { it.contentType })
        assertEquals(listOf("before", "after"), normalFeed.filterIsInstance<ChatFeedItem.AssistantFooter>().map { it.message.id })
    }

    @Test
    fun displayPrefixPreservesToolGroupsAndInvalidatesOnPolicyChanges() {
        val prompt = ChatMessage(id = "prompt", conversationId = "c", role = MessageRole.USER,
            content = "Run", createdAt = 1000L)
        val reply = ChatMessage(id = "reply", conversationId = "c", role = MessageRole.ASSISTANT,
            content = "Done", createdAt = 2000L,
            toolCalls = listOf(ToolCall(id = "tool", name = "bash", toolType = ToolType.BASH,
                command = "echo test", status = "SUCCESS", output = "test")))
        val second = prompt.copy(id = "second", createdAt = 3000L)
        val live = reply.copy(id = "live", createdAt = 4000L, isStreaming = true,
            content = "Working", toolCalls = emptyList())
        val parser = ChatFeedCache.SessionParser()
        val name: (String) -> String = { it }
        val policy = ChatDisplayPolicy.forMode(ChatDisplayMode.STANDARD)
        for (message in listOf(live, live.copy(content = "Working now"), live.copy(isStreaming = false))) {
            val messages = listOf(prompt, reply, second, message)
            val items = ChatFeedCache.buildFeedItems(messages, "model", true, name, parser)
            val keys = applyDisplayPolicyAndFolding(items, policy, emptySet(), 1)
                .filterIsInstance<ChatFeedItem.CompletedTools>()
                .map { it.firstBlockKey }
                .toSet()
            for (expanded in listOf(emptySet(), keys)) {
                for (p in listOf(policy, policy.copy(showToolResults = false))) {
                    val expected = applyDisplayPolicyAndFolding(items, p, expanded, 1)
                    assertEquals(expected, parser.applyDisplayPolicy(items, p, expanded, 1))
                    assertEquals(expected, parser.applyDisplayPolicy(items, p, expanded, 1))
                }
            }
        }
    }

    @Test
    fun warmingUsesOnlyTheProjectedRevisionAndTrimKeepsTheLiveParser() {
        val parser = ChatFeedCache.SessionParser()
        val done = ChatMessage(id = "code", conversationId = "c", role = MessageRole.ASSISTANT,
            content = "Notes\n\n```kotlin\nval x = 42\n```")
        val recent = listOf(done)
        assertTrue(parser.completedCode(recent).isEmpty())
        val rows = parser.getOrParse(done)
        val code = rows.filterIsInstance<ChatFeedItem.AssistantBlock>()
            .map { it.block }.filterIsInstance<MarkdownBlock.Code>().single()
        assertSame(code, parser.completedCode(recent).single())
        assertTrue(parser.completedCode(listOf(done.copy(content = "changed"))).isEmpty())
        assertTrue(parser.completedCode(listOf(done.copy(conversationId = "other"))).isEmpty())
        assertTrue(parser.completedCode(listOf(done.copy(isStreaming = true))).isEmpty())
        ChatFeedCache.clear()
        assertSame(rows, parser.getOrParse(done))
        assertNotSame(rows, ChatFeedCache.getOrParse(done))
        parser.retain(emptyList())
        assertTrue(parser.completedCode(recent).isEmpty())
    }

    @Test
    fun prewarmWindowIgnoresStreamingRevisionsButIncludesCompletion() {
        val prompt = ChatMessage(id = "prompt", conversationId = "c", role = MessageRole.USER, content = "Run")
        val live = ChatMessage(id = "reply", conversationId = "c", role = MessageRole.ASSISTANT,
            content = "Working", isStreaming = true)
        assertEquals(listOf(prompt), ChatFeedCache.prewarmWindow(listOf(prompt, live)))
        assertEquals(listOf(prompt), ChatFeedCache.prewarmWindow(listOf(prompt, live.copy(content = "More"))))
        val done = live.copy(content = "Done", isStreaming = false)
        assertEquals(listOf(prompt, done), ChatFeedCache.prewarmWindow(listOf(prompt, done)))
        assertEquals(listOf(done), ChatFeedCache.prewarmWindow(listOf(prompt, done), 1))
    }

    @Test
    fun sessionParserReusesLiveItemsButReparsesOnCompletion() {
        val live = ChatMessage(id = "reply", conversationId = "c", role = MessageRole.ASSISTANT,
            content = "Working", isStreaming = true)
        val parser = ChatFeedCache.SessionParser()
        parser.retain(listOf(live))
        val first = parser.getOrParse(live)
        parser.retain(listOf(live.copy()))
        assertSame(first, parser.getOrParse(live.copy()))
        assertFalse(first.any { it is ChatFeedItem.AssistantFooter })
        val done = live.copy(isStreaming = false)
        val completed = parser.getOrParse(done)
        assertTrue(completed.any { it is ChatFeedItem.AssistantFooter })
    }

    @Test
    fun sessionParserMatchesFullFeedAcrossStreamingAndHistoryChanges() {
        val first = ChatMessage(id = "p1", conversationId = "c", role = MessageRole.USER,
            content = "First", createdAt = 1000L)
        val reply = ChatMessage(id = "a1", conversationId = "c", role = MessageRole.ASSISTANT,
            content = "Answer", createdAt = 2000L, modelId = "m1")
        val second = first.copy(id = "p2", content = "Second", createdAt = 86400000L)
        val live = reply.copy(id = "a2", content = "Working", createdAt = 86401000L,
            modelId = "m2", isStreaming = true)
        val parser = ChatFeedCache.SessionParser()
        val name: (String) -> String = { it }
        val snapshots = listOf(
            listOf(first, reply, second, live),
            listOf(first, reply, second, live.copy(content = "Working now")),
            listOf(first, reply, second, live.copy(content = "Done", isStreaming = false)),
            listOf(first, reply, second.copy(isSupplement = true), live),
            listOf(first, reply.copy(content = "Edited history"), second, live),
            listOf(first, reply),
            emptyList()
        )
        snapshots.forEach { messages ->
            val full = ChatFeedCache.buildFeedItems(messages, "m2", true, name)
            val incremental = ChatFeedCache.buildFeedItems(messages, "m2", true, name, parser)
            assertEquals(full, incremental)
            for (mode in ChatDisplayMode.entries) {
                val policy = ChatDisplayPolicy.forMode(mode)
                assertEquals(applyDisplayPolicyAndFolding(full, policy, emptySet(), 1),
                    parser.applyDisplayPolicy(incremental, policy, emptySet(), 1))
            }
        }
    }



    @Test
    fun oneDisclosurePerUserTurnAcrossAssistantFragmentsAndLiveReplacement() {
        val prompt = ChatFeedItem.User(ChatMessage(id = "prompt", conversationId = "c",
            role = MessageRole.USER, content = "Inspect"))
        val thought = ChatFeedItem.AssistantThinking("draft", "thinking", null, true)
        val report = tool(1).copy(block = MarkdownBlock.Paragraph("Checking"), isIntermediate = true)
        val next = tool(2).copy(messageId = "other-message")
        val answer = tool(3).copy(messageId = "answer", block = MarkdownBlock.Paragraph("Done"))
        val live = display(listOf(prompt, thought, tool(0, status = "RUNNING")), ChatDisplayMode.STANDARD)
        val input = listOf(prompt, tool(0), report, next, answer)
        val result = display(input, ChatDisplayMode.STANDARD)
        val group = result.filterIsInstance<ChatFeedItem.CompletedTools>().single()
        assertEquals(live.last().key, group.key)
        assertEquals(listOf(prompt, group, report, answer), result)
        assertEquals(input, display(input, ChatDisplayMode.DETAILED))
        val another = prompt.copy(message = prompt.message.copy(id = "new"))
        val two = display(input + another + tool(4), ChatDisplayMode.STANDARD)
        assertEquals(2, two.filterIsInstance<ChatFeedItem.CompletedTools>().size)
    }

    @Test
    fun historicalCommentaryFlagCannotPutTextIntoExecutionDetails() {
        val report = StructuredBlock.Text("note", markdown = "Progress", isIntermediate = true,
            foldAsProcess = true)
        val message = ChatMessage(id = "historical", conversationId = "c", role = MessageRole.ASSISTANT,
            content = "Progress", structuredBlocks = listOf(report))
        val result = display(ChatFeedCache.getOrParse(message), ChatDisplayMode.STANDARD)
        assertTrue(result.first() is ChatFeedItem.AssistantBlock)
        assertFalse(result.any { it is ChatFeedItem.CompletedTools })
    }

    @Test
    fun completedPureThinkingStaysLightweightInlineAndOmittedInConcise() {
        val prompt = ChatFeedItem.User(ChatMessage(id = "prompt", conversationId = "c",
            role = MessageRole.USER, content = "Explain"))
        val thought = ChatFeedItem.AssistantThinking("a1", "short reasoning", 1200L, false)
        val answer = tool(1).copy(messageId = "a1", block = MarkdownBlock.Paragraph("Direct answer"))
        val standard = display(listOf(prompt, thought, answer), ChatDisplayMode.STANDARD)
        assertFalse(standard.any { it is ChatFeedItem.CompletedTools })
        assertEquals(listOf(prompt, thought.copy(turnAnchorKey = prompt.key), answer), standard)
        val concise = display(listOf(prompt, thought, answer), ChatDisplayMode.CONCISE)
        assertEquals(listOf(prompt, answer), concise)
    }

    @Test
    fun turnFileDiffsMergeAndFoldIntoExecutionCapsule() {
        val prompt = ChatFeedItem.User(ChatMessage(id = "prompt", conversationId = "c",
            role = MessageRole.USER, content = "Edit files"))
        val diff1 = ChatFeedItem.Structured("a1", StructuredBlock.FileDiff(
            id = "d1", sequence = 1, status = ExecutionState.SUCCESS,
            entries = listOf(com.agclio.domain.model.FileDiffEntry(path = "A.kt", changeType = "modify", addedLines = 5, removedLines = 2))
        ))
        val diff2 = ChatFeedItem.Structured("a2", StructuredBlock.FileDiff(
            id = "d2", sequence = 2, status = ExecutionState.SUCCESS,
            entries = listOf(com.agclio.domain.model.FileDiffEntry(path = "B.kt", changeType = "add", addedLines = 9, removedLines = 0))
        ))
        val answer = tool(3).copy(messageId = "a2", block = MarkdownBlock.Paragraph("Done"))
        val footer = ChatFeedItem.AssistantFooter(ChatMessage(id = "a2", conversationId = "c", role = MessageRole.ASSISTANT, content = "Done"))
        val result = display(listOf(prompt, tool(0), diff1, diff2, answer, footer), ChatDisplayMode.STANDARD)
        assertTrue(result.filterIsInstance<ChatFeedItem.Structured>().none { it.block is StructuredBlock.FileDiff })
        val group = result.filterIsInstance<ChatFeedItem.CompletedTools>().single()
        val capsuleDiffs = group.records.filterIsInstance<ChatFeedItem.Structured>()
            .mapNotNull { it.block as? StructuredBlock.FileDiff }
        assertEquals(1, capsuleDiffs.size)
        assertEquals(listOf("A.kt", "B.kt"), capsuleDiffs.single().entries.map { it.path })
        val bottomSummary = result.filterIsInstance<ChatFeedItem.TurnDiffSummary>().single()
        assertEquals(listOf("A.kt", "B.kt"), bottomSummary.block.entries.map { it.path })
        val answerIdx = result.indexOf(answer)
        val summaryIdx = result.indexOf(bottomSummary)
        val footerIdx = result.indexOf(footer)
        assertTrue(answerIdx in 0 until summaryIdx && summaryIdx < footerIdx)
    }

    @Test
    fun activeTurnHidesBottomDiffSummaryWhileKeepingCapsuleTab() {
        val prompt = ChatFeedItem.User(ChatMessage(id = "prompt", conversationId = "c",
            role = MessageRole.USER, content = "Edit files"))
        val diff = ChatFeedItem.Structured("a1", StructuredBlock.FileDiff(
            id = "d1", sequence = 1, status = ExecutionState.SUCCESS,
            entries = listOf(com.agclio.domain.model.FileDiffEntry(path = "A.kt", changeType = "modify", addedLines = 3, removedLines = 1))
        ))
        val running = ChatFeedItem.AssistantThinking("a1", "working", null, isStreaming = true)
        val result = display(listOf(prompt, diff, running), ChatDisplayMode.STANDARD)
        assertTrue(result.filterIsInstance<ChatFeedItem.TurnDiffSummary>().isEmpty())
        val group = result.filterIsInstance<ChatFeedItem.CompletedTools>().single()
        assertTrue(group.records.any { it is ChatFeedItem.Structured && it.block is StructuredBlock.FileDiff })
    }

    @Test
    fun editFileToolCallsFoldDiffSummaryIntoExecutionCapsuleWithoutSurfacing() {
        val prompt = ChatFeedItem.User(ChatMessage(id = "prompt", conversationId = "c",
            role = MessageRole.USER, content = "Update files"))
        val edit1 = ChatFeedItem.AssistantBlock(
            messageId = "a1",
            blockIndex = 0,
            isFirst = true,
            isLast = false,
            block = MarkdownBlock.AgentTool(
                ToolCall(
                    id = "e1",
                    name = "edit_file",
                    toolType = ToolType.EDIT_FILE,
                    command = "FileA.kt",
                    output = "--- a/FileA.kt\n+++ b/FileA.kt\n+val a = 1\n-val a = 0",
                    status = "SUCCESS",
                    filePaths = listOf("/repo/FileA.kt")
                )
            )
        )
        val edit2 = ChatFeedItem.AssistantBlock(
            messageId = "a1",
            blockIndex = 1,
            isFirst = false,
            isLast = false,
            block = MarkdownBlock.AgentTool(
                ToolCall(
                    id = "e2",
                    name = "write_file",
                    toolType = ToolType.EDIT_FILE,
                    command = "FileB.kt",
                    output = "class FileB",
                    status = "SUCCESS",
                    filePaths = listOf("/repo/FileB.kt")
                )
            )
        )
        val answer = tool(3).copy(messageId = "a1", block = MarkdownBlock.Paragraph("Done"))
        val footer = ChatFeedItem.AssistantFooter(ChatMessage(id = "a1", conversationId = "c", role = MessageRole.ASSISTANT, content = "Done"))
        val result = display(listOf(prompt, edit1, edit2, answer, footer), ChatDisplayMode.STANDARD)
        assertTrue(result.filterIsInstance<ChatFeedItem.Structured>().none { it.block is StructuredBlock.FileDiff })
        val group = result.filterIsInstance<ChatFeedItem.CompletedTools>().single()
        val capsuleDiffs = group.records.filterIsInstance<ChatFeedItem.Structured>()
            .mapNotNull { it.block as? StructuredBlock.FileDiff }
        assertEquals(1, capsuleDiffs.size)
        assertEquals(listOf("/repo/FileA.kt", "/repo/FileB.kt"), capsuleDiffs.single().entries.map { it.path })
        assertEquals(1, capsuleDiffs.single().entries.first().addedLines)
        assertEquals(1, capsuleDiffs.single().entries.first().removedLines)
        val bottomSummary = result.filterIsInstance<ChatFeedItem.TurnDiffSummary>().single()
        assertEquals(listOf("/repo/FileA.kt", "/repo/FileB.kt"), bottomSummary.block.entries.map { it.path })
    }

    @Test
    fun applyPatchToolCallSumsEachFileIntoTheSharedSummary() {
        val patch = """
            *** Begin Patch
            *** Add File: /repo/New.kt
            +first
            +second
            *** Update File: /repo/Main.kt
            @@
            -old
            +new
            *** End Patch
        """.trimIndent()
        val args = buildJsonObject { put("input", patch) }.toString()
        val edit = ChatFeedItem.AssistantBlock(
            messageId = "a1",
            blockIndex = 0,
            isFirst = true,
            isLast = false,
            block = MarkdownBlock.AgentTool(
                ToolCall(
                    id = "p1",
                    name = "apply_patch",
                    toolType = ToolType.EDIT_FILE,
                    command = args,
                    output = "Success. Updated the following files:\nM /repo/Main.kt",
                    status = "SUCCESS",
                    inputRaw = args
                )
            )
        )
        val answer = tool(3).copy(messageId = "a1", block = MarkdownBlock.Paragraph("Done"))
        val footer = ChatFeedItem.AssistantFooter(ChatMessage(id = "a1", conversationId = "c", role = MessageRole.ASSISTANT, content = "Done"))
        val result = display(listOf(ChatFeedItem.User(ChatMessage(id = "prompt", conversationId = "c",
            role = MessageRole.USER, content = "Update files")), edit, answer, footer), ChatDisplayMode.STANDARD)
        val group = result.filterIsInstance<ChatFeedItem.CompletedTools>().single()
        val capsuleDiff = group.records.filterIsInstance<ChatFeedItem.Structured>()
            .mapNotNull { it.block as? StructuredBlock.FileDiff }.single()
        assertEquals(listOf("/repo/New.kt", "/repo/Main.kt"), capsuleDiff.entries.map { it.path })
        val bottomSummary = result.filterIsInstance<ChatFeedItem.TurnDiffSummary>().single()
        assertEquals(listOf("/repo/New.kt", "/repo/Main.kt"), bottomSummary.block.entries.map { it.path })
        assertEquals(3, bottomSummary.block.entries.sumOf { it.addedLines ?: 0 })
        assertEquals(1, bottomSummary.block.entries.sumOf { it.removedLines ?: 0 })
    }

    @Test
    fun systemErrorsAreVisibleButPrivateSystemTextIsNot() {
        val hidden = ChatMessage(id = "system", conversationId = "c", role = MessageRole.SYSTEM, content = "internal")
        assertTrue(ChatFeedCache.getOrParse(hidden).isEmpty())
        val error = hidden.copy(structuredBlocks = listOf(StructuredBlock.ErrorDetail("err", userMessage = "Failed")))
        val item = ChatFeedCache.getOrParse(error).single() as ChatFeedItem.AssistantBlock
        assertTrue(item.block is MarkdownBlock.AgentError)
    }

    @Test
    fun capsuleAnchorsAtTopOfTurnAcrossProseBeforeAndAfterTools() {
        val prompt = ChatFeedItem.User(ChatMessage(id = "prompt", conversationId = "c",
            role = MessageRole.USER, content = "Check repo"))
        val text1 = ChatFeedItem.AssistantBlock("reply", 0, MarkdownBlock.Paragraph("Let me inspect."), true, false)
        val tool1 = tool(1, status = "RUNNING")
        val text2 = ChatFeedItem.AssistantBlock("reply", 2, MarkdownBlock.Paragraph("Found it."), false, true)
        val tool2 = tool(3, status = "SUCCESS")

        val onlyText = display(listOf(prompt, text1), ChatDisplayMode.STANDARD)
        assertEquals(listOf(prompt, text1), onlyText)

        val withTool1 = display(listOf(prompt, text1, tool1), ChatDisplayMode.STANDARD)
        val capsule1 = withTool1.filterIsInstance<ChatFeedItem.CompletedTools>().single()
        assertEquals(listOf(prompt, capsule1, text1), withTool1)
        assertEquals(prompt.key, capsule1.firstBlockKey)
        assertEquals(listOf(tool1), capsule1.records)

        val withText2 = display(listOf(prompt, text1, tool1, text2), ChatDisplayMode.STANDARD)
        val capsule2 = withText2.filterIsInstance<ChatFeedItem.CompletedTools>().single()
        assertEquals(listOf(prompt, capsule2, text1, text2), withText2)
        assertEquals(capsule1.key, capsule2.key)

        val withTool2 = display(listOf(prompt, text1, tool1, text2, tool2), ChatDisplayMode.STANDARD)
        val capsule3 = withTool2.filterIsInstance<ChatFeedItem.CompletedTools>().single()
        assertEquals(listOf(prompt, capsule3, text1, text2), withTool2)
        assertEquals(capsule1.key, capsule3.key)
        assertEquals(listOf(tool1, tool2), capsule3.records)
    }

    @Test
    fun pureThinkingTransitionToToolKeepsTopOfTurnSlotWithoutTeleportingAcrossProse() {
        val prompt = ChatFeedItem.User(ChatMessage(id = "prompt", conversationId = "c",
            role = MessageRole.USER, content = "Analyze"))
        val liveThought = ChatFeedItem.AssistantThinking("reply", "thinking...", null, isStreaming = true)
        val doneThought = liveThought.copy(durationMs = 500L, isStreaming = false)
        val text1 = ChatFeedItem.AssistantBlock("reply", 0, MarkdownBlock.Paragraph("Initial note"), true, false)
        val tool1 = tool(1, status = "RUNNING")
        val tool2 = tool(2, status = "SUCCESS")

        // STANDARD: the reasoning disclosure stays above prose, using the same
        // timeline slot that a mixed execution group will occupy if a tool arrives.
        val beforeTool = display(listOf(prompt, liveThought, text1), ChatDisplayMode.STANDARD)
        val liveDisclosure = beforeTool.filterIsInstance<ChatFeedItem.AssistantThinking>().single()
        assertEquals(listOf(prompt, liveDisclosure, text1), beforeTool)
        assertEquals(prompt.key, liveDisclosure.turnAnchorKey)
        val proseBeforeThought = display(listOf(prompt, text1, liveThought), ChatDisplayMode.STANDARD)
        assertEquals(beforeTool, proseBeforeThought)
        val settledDisclosure = display(listOf(prompt, doneThought, text1), ChatDisplayMode.STANDARD)
            .filterIsInstance<ChatFeedItem.AssistantThinking>().single()
        assertEquals(liveDisclosure.key, settledDisclosure.key)

        val afterTool1 = display(listOf(prompt, doneThought, text1, tool1), ChatDisplayMode.STANDARD)
        val capsule1 = afterTool1.filterIsInstance<ChatFeedItem.CompletedTools>().single()
        assertEquals(listOf(prompt, capsule1, text1), afterTool1)
        assertEquals(liveDisclosure.key, capsule1.key)
        assertEquals(listOf(doneThought, tool1), capsule1.records)

        val afterTool2 = display(listOf(prompt, doneThought, text1, tool1, tool2), ChatDisplayMode.STANDARD)
        val capsule2 = afterTool2.filterIsInstance<ChatFeedItem.CompletedTools>().single()
        assertEquals(listOf(prompt, capsule2, text1), afterTool2)
        assertEquals(capsule1.key, capsule2.key)

        // CONCISE: live pure thinking already occupies top-of-turn CompletedTools with the same key.
        val conciseLive = display(listOf(prompt, liveThought, text1), ChatDisplayMode.CONCISE)
        val conciseCapsule1 = conciseLive.filterIsInstance<ChatFeedItem.CompletedTools>().single()
        assertEquals(listOf(prompt, conciseCapsule1, text1), conciseLive)
        assertEquals(prompt.key, conciseCapsule1.firstBlockKey)

        val conciseWithTool = display(listOf(prompt, doneThought, text1, tool1), ChatDisplayMode.CONCISE)
        val conciseCapsule2 = conciseWithTool.filterIsInstance<ChatFeedItem.CompletedTools>().single()
        assertEquals(listOf(prompt, conciseCapsule2, text1), conciseWithTool)
        assertEquals(conciseCapsule1.key, conciseCapsule2.key)

        // Even if prose arrived before thinking, once a tool joins the turn the capsule stays fixed at top-of-turn.
        val proseFirst = display(listOf(prompt, text1, doneThought, tool1), ChatDisplayMode.STANDARD)
        val proseFirstCapsule = proseFirst.filterIsInstance<ChatFeedItem.CompletedTools>().single()
        assertEquals(listOf(prompt, proseFirstCapsule, text1), proseFirst)
        assertEquals(prompt.key, proseFirstCapsule.firstBlockKey)
    }

    @Test
    fun midTurnApprovalQuestionErrorAndMediaKeepSingleUnifiedCapsule() {
        val prompt = ChatFeedItem.User(ChatMessage(id = "prompt", conversationId = "c",
            role = MessageRole.USER, content = "Deploy"))
        val tool1 = tool(0, status = "SUCCESS")
        val pending = tool(1, status = "PENDING_APPROVAL")
        val tool2 = tool(2, status = "SUCCESS")

        // While approval is pending, tool1 and tool2 stay in ONE top-of-turn capsule; pending renders in-place.
        val whilePending = display(listOf(prompt, tool1, pending, tool2), ChatDisplayMode.STANDARD)
        val pendingCapsule = whilePending.filterIsInstance<ChatFeedItem.CompletedTools>().single()
        assertEquals(listOf(prompt, pendingCapsule, pending), whilePending)
        assertEquals(prompt.key, pendingCapsule.firstBlockKey)
        assertEquals(listOf(tool1, tool2), pendingCapsule.records)

        // Once approved, the same single capsule absorbs the approved tool with the same key and slot.
        val approved = tool(1, status = "SUCCESS")
        val afterApproval = display(listOf(prompt, tool1, approved, tool2), ChatDisplayMode.STANDARD)
        val approvedCapsule = afterApproval.filterIsInstance<ChatFeedItem.CompletedTools>().single()
        assertEquals(listOf(prompt, approvedCapsule), afterApproval)
        assertEquals(pendingCapsule.key, approvedCapsule.key)
        assertEquals(listOf(tool1, approved, tool2), approvedCapsule.records)

        // Questions and inline media stay in-place; execution-phase errors fold into the single turn capsule.
        val question = tool(3, type = ToolType.ASK_CHOICE, status = "AWAITING_CHOICE")
        val error = ChatFeedItem.AssistantBlock("reply", 4, MarkdownBlock.AgentError(title = "Warn", userMessage = "Retrying"), false, false)
        val image = tool(5, type = ToolType.GENERATE_IMAGE, status = "SUCCESS")
        val mixed = display(listOf(prompt, tool1, question, error, image, tool2), ChatDisplayMode.STANDARD)
        val mixedCapsule = mixed.filterIsInstance<ChatFeedItem.CompletedTools>().single()
        assertEquals(listOf(prompt, mixedCapsule, question, image), mixed)
        assertEquals(prompt.key, mixedCapsule.firstBlockKey)
        assertEquals(listOf(tool1, error, tool2), mixedCapsule.records)
        assertEquals(1, mixedCapsule.failureCount)

        // Standalone blocking turn errors with zero execution steps remain visible in-place.
        val standaloneError = display(listOf(prompt, error), ChatDisplayMode.STANDARD)
        assertEquals(listOf(prompt, error), standaloneError)
    }

    @Test
    fun sessionParserUsesIncrementalMarkdownForStreamingStructuredAndLegacyReplies() {
        val parser = ChatFeedCache.SessionParser()
        val p1 = "First finalized paragraph."
        val p2 = "Second finalized paragraph."

        // 1. StructuredBlock.Text streaming path
        val s1 = ChatMessage(
            id = "stream-struct",
            conversationId = "c",
            role = MessageRole.ASSISTANT,
            content = "",
            isStreaming = true,
            structuredBlocks = listOf(
                StructuredBlock.Text(id = "t1", sequence = 0, markdown = "$p1\n\n$p2\n\nTail a")
            )
        )
        val s2 = s1.copy(
            structuredBlocks = listOf(
                StructuredBlock.Text(id = "t1", sequence = 0, markdown = "$p1\n\n$p2\n\nTail ab")
            )
        )
        val s3 = s1.copy(
            structuredBlocks = listOf(
                StructuredBlock.Text(id = "t1", sequence = 0, markdown = "$p1\n\n$p2\n\nTail abc")
            )
        )
        parser.getOrParse(s1)
        val r2 = parser.getOrParse(s2).filterIsInstance<ChatFeedItem.AssistantBlock>()
        val r3 = parser.getOrParse(s3).filterIsInstance<ChatFeedItem.AssistantBlock>()
        assertEquals(1, parser.activeStreamingParserCount())
        assertEquals(3, r3.size)
        // Finalized prefix blocks are reused by reference across streaming appends.
        assertSame(r2[0].block, r3[0].block)
        assertSame(r2[1].block, r3[1].block)
        // Finalizing evicts the streaming incremental parser.
        val sDone = s3.copy(isStreaming = false)
        parser.getOrParse(sDone)
        assertEquals(0, parser.activeStreamingParserCount())

        // 2. Legacy markdown streaming path
        val l1 = ChatMessage(
            id = "stream-legacy",
            conversationId = "c",
            role = MessageRole.ASSISTANT,
            isStreaming = true,
            content = "$p1\n\n$p2\n\nLegacy a"
        )
        val l2 = l1.copy(content = "$p1\n\n$p2\n\nLegacy ab")
        val l3 = l1.copy(content = "$p1\n\n$p2\n\nLegacy abc")
        parser.getOrParse(l1)
        val lr2 = parser.getOrParse(l2).filterIsInstance<ChatFeedItem.AssistantBlock>()
        val lr3 = parser.getOrParse(l3).filterIsInstance<ChatFeedItem.AssistantBlock>()
        assertEquals(1, parser.activeStreamingParserCount())
        assertSame(lr2[0].block, lr3[0].block)
        assertSame(lr2[1].block, lr3[1].block)
        // Evicting from retained list also frees incremental parsers.
        parser.retain(emptyList())
        assertEquals(0, parser.activeStreamingParserCount())
    }

    @Test
    fun multiplePureThinkingStepsFoldIntoSingleCompletedToolsGroup() {
        val prompt = ChatFeedItem.User(ChatMessage(id = "prompt", conversationId = "c",
            role = MessageRole.USER, content = "Open DeepSeek"))
        val thoughts = (1..5).map { idx ->
            ChatFeedItem.AssistantThinking("reply", "step $idx", 200L, isStreaming = false, blockId = "t$idx")
        }
        val answer = ChatFeedItem.AssistantBlock("reply", 0, MarkdownBlock.Paragraph("Opened."), true, true)

        val standard = display(listOf(prompt) + thoughts + answer, ChatDisplayMode.STANDARD)
        val group = standard.filterIsInstance<ChatFeedItem.CompletedTools>().single()
        assertEquals(prompt.key, group.firstBlockKey)
        assertEquals(5, group.thinkingCount)
        assertEquals(5, group.records.size)
        assertEquals(listOf(prompt, group, answer), standard)

        // Single thought remains a standalone collapsible row; CONCISE still omits completed pure thinking.
        val singleStandard = display(listOf(prompt, thoughts.first(), answer), ChatDisplayMode.STANDARD)
        assertEquals(1, singleStandard.filterIsInstance<ChatFeedItem.AssistantThinking>().size)
        assertTrue(singleStandard.none { it is ChatFeedItem.CompletedTools })
        val concise = display(listOf(prompt) + thoughts + answer, ChatDisplayMode.CONCISE)
        assertEquals(listOf(prompt, answer), concise)
    }

    @Test
    fun consecutiveAssistantMessagesInSameTurnEmitOnlyOneFooter() {
        val prompt = ChatMessage(id = "u1", conversationId = "c", role = MessageRole.USER, content = "Can you open browser?")
        val preface = ChatMessage(id = "a1", conversationId = "c", role = MessageRole.ASSISTANT,
            content = "Let me check available browser tools first.")
        val finalAnswer = ChatMessage(id = "a2", conversationId = "c", role = MessageRole.ASSISTANT,
            content = "Yes, I can open the built-in browser.", responseDurationMs = 3100L)
        val feed = ChatFeedCache.buildFeedItems(listOf(prompt, preface, finalAnswer), "model")
        assertEquals(listOf("a2"), feed.filterIsInstance<ChatFeedItem.AssistantFooter>().map { it.message.id })

        // If the trailing assistant message is execution-only with no footer, keep the preceding answer's footer.
        val execOnly = ChatMessage(
            id = "a3", conversationId = "c", role = MessageRole.ASSISTANT, content = "",
            structuredBlocks = listOf(StructuredBlock.Thinking(id = "t1", text = "done", isStreaming = false))
        )
        val trailingExecFeed = ChatFeedCache.buildFeedItems(listOf(prompt, preface, execOnly), "model")
        assertEquals(listOf("a1"), trailingExecFeed.filterIsInstance<ChatFeedItem.AssistantFooter>().map { it.message.id })
    }
}
