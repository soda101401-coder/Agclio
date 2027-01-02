package com.agclio.ui.chat

import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.AgentRunPhase
import com.agclio.domain.model.AgentRunSnapshot
import com.agclio.domain.model.ChatDisplayMode
import com.agclio.domain.model.ChatDisplayPolicy
import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.MessageRole
import com.agclio.domain.model.StructuredBlock
import com.agclio.domain.model.ToolCall
import com.agclio.domain.model.ToolType
import com.agclio.ui.components.MarkdownBlock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatTailWorkingRowTest {
    private fun message(id: String, role: MessageRole = MessageRole.USER) =
        ChatMessage(id = id, conversationId = "chat", role = role, content = id)

    @Test
    fun nextRunWaitsForItsUserBubbleRatherThanAppearingUnderPreviousReply() {
        val first = message("first")
        val reply = message("reply", MessageRole.ASSISTANT)
        val next = message("next")
        val oldFeed = listOf(ChatFeedItem.User(first), ChatFeedItem.AssistantFooter(reply))
        val messages = listOf(first, reply, next, message("streaming", MessageRole.ASSISTANT))

        assertFalse(isLatestTurnInFeed(messages, oldFeed))
        assertTrue(isLatestTurnInFeed(messages, oldFeed + ChatFeedItem.User(next)))
    }

    @Test
    fun supplementDoesNotInterruptExistingWorkingRow() {
        val first = message("first")
        val supplement = message("supplement").copy(isSupplement = true)

        assertTrue(isLatestTurnInFeed(listOf(first, supplement), listOf(ChatFeedItem.User(first))))
        assertTrue(isLatestTurnInFeed(emptyList(), emptyList()))
    }

    @Test
    fun firstSendWaitsForItsBubble() {
        val first = message("first")

        assertFalse(isLatestTurnInFeed(listOf(first), emptyList()))
        assertTrue(isLatestTurnInFeed(listOf(first), listOf(ChatFeedItem.User(first))))
    }

    @Test
    fun slashCommandFallbackAppliesCompactingAndCommandLabelAcrossAgents() {
        val compactMsg = ChatMessage(id = "u1", conversationId = "chat", role = MessageRole.USER, content = "/compact")
        val waitingAcp = AgentRunSnapshot(conversationId = "chat", agent = AgentKind.DSH, phase = AgentRunPhase.WAITING_MODEL)
        val compacting = applySlashCommandRunStatus(waitingAcp, listOf(compactMsg))
        assertEquals(AgentRunPhase.COMPACTING, compacting.phase)
        assertEquals("正在压缩上下文", compacting.effectiveLabel)

        val planMsg = ChatMessage(id = "u2", conversationId = "chat", role = MessageRole.USER, content = "/plan refactor auth")
        val planRun = applySlashCommandRunStatus(waitingAcp, listOf(planMsg))
        assertEquals("正在执行 /plan", planRun.effectiveLabel)

        val filePathMsg = ChatMessage(id = "u3", conversationId = "chat", role = MessageRole.USER, content = "/opt/agclio/README.md")
        val normalRun = applySlashCommandRunStatus(waitingAcp, listOf(filePathMsg))
        assertEquals("", normalRun.label)
        assertEquals(AgentRunPhase.WAITING_MODEL, normalRun.phase)
    }

    @Test fun agentStatusStaysBelowTheSameBubbleWhenTheNativeIdArrives() {
        val local = message("pending").copy(renderClientId = "client-turn")
        val echoed = local.copy(id = "native")
        val feed = withExactUserRenderIdentity(listOf(ChatFeedItem.User(local)))
        assertTrue(isLatestTurnInFeed(listOf(echoed), feed))
    }

    @Test fun ambiguousClientIdentityOrDifferentConversationCannotBorrowPreviousBubble() {
        val local = message("pending").copy(renderClientId = "client-turn")
        val echoed = local.copy(id = "native")
        val feed = withExactUserRenderIdentity(listOf(ChatFeedItem.User(local)))
        assertFalse(isLatestTurnInFeed(listOf(echoed, echoed.copy(id = "second")), feed))
        assertFalse(isLatestTurnInFeed(listOf(echoed.copy(conversationId = "other")), feed))
    }

    @Test fun coldEditorSubmissionUsesSameWorkingRowUntilNativeActivity() {
        val user = message("local").copy(renderClientId = "intent", deliveryFeedback = com.agclio.domain.model.MessageDeliveryFeedback.Pending)
        val feed = withExactUserRenderIdentity(listOf(ChatFeedItem.User(user)))
        for (agent in listOf(AgentKind.AGY, AgentKind.CODEX, AgentKind.CLAUDE, AgentKind.DSH, AgentKind.OPENCODE)) {
            val idle = AgentRunSnapshot(conversationId = "chat", agent = agent, phase = AgentRunPhase.IDLE)
            fun display(run: AgentRunSnapshot, startup: ChatMessage? = user, msgs: List<ChatMessage> = listOf(user), pending: Boolean = false) =
                chatTailWorkingSnapshot(msgs, run, run.isActive, feed, pending, localStartup = startup, startupAgent = agent)
            assertEquals("正在启动", display(idle)?.label)
            assertEquals(agent, display(idle)?.agent)
            assertEquals("正在启动", display(idle.copy(phase = AgentRunPhase.COMPLETED))?.label) // old turn
            val accepted = user.copy(deliveryFeedback = com.agclio.domain.model.MessageDeliveryFeedback.Accepted)
            val echoed = user.copy(id = "native", deliveryFeedback = null)
            assertEquals("正在启动", display(idle, accepted)?.label)
            assertEquals("正在启动", display(idle, accepted, listOf(echoed))?.label)
            val running = idle.copy(phase = AgentRunPhase.RUNNING_COMMAND)
            assertEquals(running, display(running))
            assertEquals(null, display(idle, null)) // receipt no longer owns startup
            assertEquals(null, display(idle, user.copy(conversationId = "other")))
            assertEquals(null, display(idle, pending = true))
        }
    }

    @Test fun startupFollowsExactDraftPromotionDuringFeedHandoff() {
        val local = message("intent").copy(conversationId = "draft", renderClientId = "client")
        val promoted = local.copy(conversationId = "chat")
        val handoff = com.agclio.domain.model.FirstPromptHandoff("draft", "chat", "client")
        val feed = withExactUserRenderIdentity(listOf(ChatFeedItem.User(promoted)))
        assertEquals("chat", chatTailWorkingSnapshot(listOf(local), AgentRunSnapshot.IDLE, false,
            feed, false, handoff, localStartup = promoted)?.conversationId)
        assertEquals(null, chatTailWorkingSnapshot(listOf(local), AgentRunSnapshot.IDLE, false,
            feed, false, handoff, localStartup = promoted.copy(renderClientId = "other")))
    }

    @Test fun workingRowFollowsRealPhaseAndDoesNotReappearAfterCompletion() {
        val user = message("u1")
        val reply = message("reply", MessageRole.ASSISTANT).copy(isStreaming = true)
        val messages = listOf(user, reply)
        val feed = listOf(ChatFeedItem.User(user))
        val running = AgentRunSnapshot(conversationId = "chat", phase = AgentRunPhase.READING, label = "Reading")
        assertEquals(running, chatTailWorkingSnapshot(messages, running, true, feed, false))
        assertEquals(null, chatTailWorkingSnapshot(messages, running.copy(phase = AgentRunPhase.COMPLETED), true, feed, false))
        assertEquals(null, chatTailWorkingSnapshot(messages, running.copy(phase = AgentRunPhase.WAITING_APPROVAL), true, feed, false))
        assertEquals(null, chatTailWorkingSnapshot(messages, running, true, feed, true))
        assertEquals(null, chatTailWorkingSnapshot(messages, running, true, emptyList(), false))
    }

    @Test fun workingRowYieldsWhenEarlierAssistantMessageInActiveTurnHasPendingInteraction() {
        val user = message("u1")
        val pendingTool = ToolCall(id = "t1", toolType = ToolType.BASH, command = "rm -rf /tmp/x", status = "PENDING_APPROVAL")
        val earlierReply = message("a1", MessageRole.ASSISTANT).copy(toolCalls = listOf(pendingTool))
        val trailingReply = message("a2", MessageRole.ASSISTANT).copy(isStreaming = true)
        val messages = listOf(user, earlierReply, trailingReply)
        val feed = listOf(ChatFeedItem.User(user))
        val running = AgentRunSnapshot(conversationId = "chat", phase = AgentRunPhase.GENERATING, label = "Running")
        assertEquals(null, chatTailWorkingSnapshot(messages, running, true, feed, false))
    }

    @Test fun liveToolRecordsKeepTheSameTailStatusUntilTheRunEnds() {
        val user = message("user")
        val run = AgentRunSnapshot(conversationId = "chat", phase = AgentRunPhase.RUNNING_COMMAND)
        val first = ToolCall(id = "A", toolType = ToolType.BASH, command = "", status = "RUNNING")
        val second = first.copy(id = "B")
        val tools = listOf(first, second).map { tool ->
            StructuredBlock.ToolExecution(
                id = tool.id, toolCallId = tool.id, nativeEventId = tool.id, toolCall = tool
            )
        }
        val userRow = ChatFeedItem.User(user)
        val policy = ChatDisplayPolicy.forMode(ChatDisplayMode.STANDARD)
        for (count in 1..2) {
            val reply = message("reply", MessageRole.ASSISTANT).copy(
                content = "", isStreaming = true, structuredBlocks = tools.take(count)
            )
            val feed = applyDisplayPolicyAndFolding(listOf(userRow) + ChatFeedCache.getOrParse(reply), policy, expandedKeys = emptySet())
            assertEquals(count, feed.filterIsInstance<ChatFeedItem.CompletedTools>().single().records.size)
            assertEquals(run, chatTailWorkingSnapshot(listOf(user, reply), run, true, feed, false))
            val reconnecting = run.copy(phase = AgentRunPhase.RECONNECTING)
            assertEquals(reconnecting, chatTailWorkingSnapshot(listOf(user, reply), reconnecting, true, feed, false))
            val completed = run.copy(phase = AgentRunPhase.COMPLETED)
            assertEquals(null, chatTailWorkingSnapshot(listOf(user, reply), completed, true, feed, false))
        }
    }

    @Test fun workingRowAlwaysShowsLiveThinkingAndCapsuleDefersLiveStepsFromCounts() {
        val user = message("u1")
        val reply = message("reply", MessageRole.ASSISTANT).copy(isStreaming = true)
        val liveThought = ChatFeedItem.AssistantThinking("reply", "reasoning...", null, isStreaming = true)
        val feed = listOf(ChatFeedItem.User(user), liveThought)
        val thinking = AgentRunSnapshot(conversationId = "chat", phase = AgentRunPhase.THINKING)
        val waiting = AgentRunSnapshot(conversationId = "chat", phase = AgentRunPhase.WAITING_MODEL)
        val reading = AgentRunSnapshot(conversationId = "chat", phase = AgentRunPhase.READING, label = "Reading")
        assertEquals(thinking, chatTailWorkingSnapshot(listOf(user, reply), thinking, true, feed, false))
        assertEquals(waiting, chatTailWorkingSnapshot(listOf(user, reply), waiting, true, feed, false))
        assertEquals(reading, chatTailWorkingSnapshot(listOf(user, reply), reading, true, feed, false))

        // Concise mode keeps the disclosure slot stable while reporting 0 completed steps until thinking finishes.
        val conciseLiveOnly = applyDisplayPolicyAndFolding(
            listOf(ChatFeedItem.User(user), liveThought),
            ChatDisplayPolicy.forMode(ChatDisplayMode.CONCISE),
            expandedKeys = emptySet()
        )
        val liveCapsule = conciseLiveOnly.filterIsInstance<ChatFeedItem.CompletedTools>().single()
        assertEquals(0, liveCapsule.count)
        assertEquals(0, liveCapsule.thinkingCount)
        assertTrue(liveCapsule.isRunning)

        // Once thinking finishes and a tool starts running, the capsule counts ONLY the completed thought.
        val doneThought = liveThought.copy(durationMs = 1200L, isStreaming = false)
        val runningEdit = StructuredBlock.ToolExecution(
            id = "e1", toolCallId = "e1", nativeEventId = "e1",
            toolCall = ToolCall(id = "e1", toolType = ToolType.EDIT_FILE, command = "", status = "RUNNING")
        )
        val mixedFeed = applyDisplayPolicyAndFolding(
            listOf(ChatFeedItem.User(user), doneThought) + ChatFeedCache.getOrParse(
                reply.copy(structuredBlocks = listOf(runningEdit))
            ),
            ChatDisplayPolicy.forMode(ChatDisplayMode.STANDARD),
            expandedKeys = emptySet()
        )
        val capsule = mixedFeed.filterIsInstance<ChatFeedItem.CompletedTools>().single()
        assertEquals(1, capsule.thinkingCount)
        assertEquals(0, capsule.categoryCounts.sumOf { it.count })
        assertTrue(capsule.isRunning)
    }

    @Test fun singleStateTraceFoldsInPlaceWhenProseStartsAndSupportsInterleavedWaves() {
        val u1 = message("u1")
        val wave1 = ChatFeedItem.CompletedTools(
            firstBlockKey = "w1", count = 2, expanded = false, isRunning = false
        )
        val commentary = ChatFeedItem.AssistantBlock(
            messageId = "a1",
            blockIndex = 0,
            block = com.agclio.ui.components.MarkdownBlock.Paragraph("我先定位了相关文件。"),
            isFirst = true,
            isLast = false
        )
        val wave2 = ChatFeedItem.CompletedTools(
            firstBlockKey = "w2", count = 1, expanded = false, isRunning = true
        )
        val finalAnswer = ChatFeedItem.AssistantBlock(
            messageId = "a1",
            blockIndex = 1,
            block = com.agclio.ui.components.MarkdownBlock.Paragraph("全部改完并通过校验。"),
            isFirst = false,
            isLast = true
        )
        val reading = AgentRunSnapshot(conversationId = "chat", phase = AgentRunPhase.READING)
        val generating = AgentRunSnapshot(conversationId = "chat", phase = AgentRunPhase.GENERATING)

        // Wave 1 active at tail: wave1 hosts live Trace in place
        val wave1Feed = listOf(ChatFeedItem.User(u1), wave1)
        assertEquals(wave1.key, activeTailTraceKey(wave1Feed, reading))
        assertFalse(isStreamingProseAtTail(wave1Feed, reading))

        // Prose starts after wave1 (Gemini or Codex commentary): wave1 folds in place immediately
        val commentaryFeed = wave1Feed + commentary
        assertEquals(null, activeTailTraceKey(commentaryFeed, generating))
        assertTrue(isStreamingProseAtTail(commentaryFeed, generating))

        // Codex Wave 2 starts below commentary: wave2 becomes live Trace at bottom while wave1 stays folded
        val wave2Feed = commentaryFeed + wave2
        assertEquals(wave2.key, activeTailTraceKey(wave2Feed, reading))
        assertFalse(isStreamingProseAtTail(wave2Feed, reading))

        // Final answer starts after wave2: wave2 folds in place immediately
        val finalFeed = wave2Feed + finalAnswer
        assertEquals(null, activeTailTraceKey(finalFeed, generating))
        assertTrue(isStreamingProseAtTail(finalFeed, generating))

        // Turn settled (workingSnapshot == null): nothing is live
        assertEquals(null, activeTailTraceKey(wave2Feed, null))
    }

    @Test fun anchoredTraceKeepsTheLiveStatusAcrossNarrationAndSupplement() {
        val reading = AgentRunSnapshot(conversationId = "chat", phase = AgentRunPhase.READING)
        val group = ChatFeedItem.CompletedTools("trace", count = 2, expanded = false)
        val progress = ChatFeedItem.AssistantBlock(
            "progress", 0, MarkdownBlock.Paragraph("Checking files"), true, true, isIntermediate = true
        )
        val feed = listOf(
            ChatFeedItem.User(message("start")), group, progress,
            ChatFeedItem.AssistantFooter(message("progress", MessageRole.ASSISTANT)),
            ChatFeedItem.User(message("more").copy(isSupplement = true))
        )
        for (phase in listOf(AgentRunPhase.READING, AgentRunPhase.THINKING, AgentRunPhase.GENERATING, AgentRunPhase.RETRYING)) {
            val run = reading.copy(phase = phase)
            val key = activeTailTraceKey(feed, run)
            assertEquals(group.key, key)
            assertFalse(needsTailWorkingRow(feed, run, key))
        }
        val next = feed + ChatFeedItem.User(message("next"))
        assertEquals(null, activeTailTraceKey(next, reading))
        assertTrue(needsTailWorkingRow(next, reading, null))
        val thought = next + ChatFeedItem.AssistantThinking("next-reply", "…", null, true)
        val thinking = reading.copy(phase = AgentRunPhase.THINKING)
        assertFalse(needsTailWorkingRow(thought, thinking, null))
        assertTrue(needsTailWorkingRow(thought, thinking.copy(isCanceling = true), null))
        assertFalse(needsTailWorkingRow(thought, null, null))
    }

    @Test fun previewUsesTheFilteredTurnWithoutChangingCountsOrDetails() {
        val user = ChatFeedItem.User(message("start"))
        fun tool(index: Int, type: ToolType = ToolType.VIEW_FILE) = ChatFeedItem.AssistantBlock(
            "reply", index, MarkdownBlock.AgentTool(ToolCall(
                id = "call-$index", toolType = type, command = "file-$index", output = "result",
                status = if (index == 5) "RUNNING" else "SUCCESS"
            )), true, true
        )
        val child = ChatFeedItem.Structured("reply", StructuredBlock.SubagentActivity(
            id = "child", status = com.agclio.domain.model.ExecutionState.SUCCESS
        ))
        val rows = listOf(user, tool(1), tool(2), tool(3), child, tool(5),
            tool(6, ToolType.SYSTEM_NOTIFICATION), ChatFeedItem.AssistantThinking("reply", "…", null, false))
        val policy = ChatDisplayPolicy.forMode(ChatDisplayMode.STANDARD)
        fun group(p: ChatDisplayPolicy) = applyDisplayPolicyAndFolding(rows, p, emptySet())
            .filterIsInstance<ChatFeedItem.CompletedTools>().single()
        val trace = group(policy)
        val window = recentExecutionWindow(trace.records)
        assertEquals(listOf(tool(2), tool(3), child, tool(5)), window)
        assertEquals(4, trace.categoryCounts.sumOf { it.count })
        assertEquals(7, trace.records.size)
        assertEquals(1, trace.noticeCount)
        assertEquals(1, trace.thinkingCount)
        val hidden = group(policy.copy(showToolCalls = false, showToolResults = false))
        val live = recentExecutionWindow(hidden.records).single() as ChatFeedItem.AssistantBlock
        assertEquals(tool(5).key, live.key)
        assertEquals("", (live.block as MarkdownBlock.AgentTool).toolCall.output)
    }

    @Test fun coarseRustRunningPhaseUsesOnlyTheCurrentReplysLiveToolSemantics() {
        val user = message("user")
        val feed = listOf(ChatFeedItem.User(user))
        val run = AgentRunSnapshot(
            conversationId = "chat", agent = AgentKind.AGY,
            phase = AgentRunPhase.GENERATING, label = "CASCADE_RUN_STATUS_RUNNING", turnId = "active",
        )
        val tool = ToolCall(id = "read", toolType = ToolType.VIEW_FILE, command = "/tmp/README.md", status = "RUNNING")
        val reply = message("reply", MessageRole.ASSISTANT).copy(nativeTurnId = "active", toolCalls = listOf(tool))
        fun display(r: ChatMessage) = chatTailWorkingSnapshot(listOf(user, r), run, true, feed, false)
        assertEquals(AgentRunPhase.READING, display(reply)?.phase)
        assertEquals("", display(reply)?.label)
        assertEquals(run, display(reply.copy(nativeTurnId = "old")))
        assertEquals(run, display(reply.copy(toolCalls = listOf(tool.copy(status = "SUCCESS")))))

        val agyTrajectory = run.copy(turnId = "chat")
        val step = reply.copy(
            nativeTurnId = "step:12", isStreaming = true, toolCalls = listOf(tool.copy(stepIndex = 12)),
        )
        fun displayAgy(r: ChatMessage) = chatTailWorkingSnapshot(listOf(user, r), agyTrajectory, true, feed, false)
        assertEquals(AgentRunPhase.READING, displayAgy(step)?.phase)
        assertEquals(agyTrajectory, displayAgy(step.copy(nativeTurnId = "step:11")))
        assertEquals(agyTrajectory, displayAgy(step.copy(isStreaming = false)))
    }

    @Test fun pendingTurnWaitsForModelBeforeThereIsThoughtOrProse() {
        val user = message("user")
        val feed = listOf(ChatFeedItem.User(user))
        fun phase(messages: List<ChatMessage>) = chatTailWorkingSnapshot(
            messages, AgentRunSnapshot.IDLE, isActivelyRunning = true, feedItems = feed,
            pendingNativeInteraction = false
        )?.phase
        val reply = message("assistant", MessageRole.ASSISTANT).copy(content = "", isStreaming = true)

        assertEquals(AgentRunPhase.WAITING_MODEL, phase(listOf(user)))
        assertEquals(AgentRunPhase.THINKING, phase(listOf(user, reply.copy(thoughtText = "Thinking"))))
        assertEquals(AgentRunPhase.GENERATING, phase(listOf(user, reply.copy(content = "Checking files"))))
    }

    @Test fun explicitTraceDisclosureDoesNotDependOnLiveOrSettledPhase() {
        assertFalse(resolveTraceExpanded(true, false, "w1", emptySet()))
        assertFalse(resolveTraceExpanded(false, false, "w1", setOf("w1")))
        assertTrue(resolveTraceExpanded(true, false, "w1", setOf("w1")))
        assertFalse(resolveTraceExpanded(true, false, "w2", setOf("w1")))
    }

    @Test fun toolCommentaryPartialAnswerAndFurtherToolsKeepOneExpandedTraceAcrossReload() {
        val user = ChatFeedItem.User(message("prompt"))
        fun tool(id: String, index: Int, running: Boolean) = ChatFeedItem.AssistantBlock(
            "turn:native", index, MarkdownBlock.AgentTool(ToolCall(id = id, toolType = ToolType.BASH,
                command = "printf $id", status = if (running) "RUNNING" else "SUCCESS")),
            isFirst = index == 0, isLast = true
        )
        val a = tool("a", 0, false)
        val b = tool("b", 1, true)
        val commentary = ChatFeedItem.AssistantBlock("commentary", 0, MarkdownBlock.Paragraph("Checking files"),
            true, true, isIntermediate = true)
        val partial = ChatFeedItem.AssistantBlock("partial", 0, MarkdownBlock.Paragraph("First result"), true, true)
        val final = partial.copy(messageId = "answer", block = MarkdownBlock.Paragraph("Done"))
        val reading = AgentRunSnapshot(conversationId = "chat", agent = AgentKind.CODEX, phase = AgentRunPhase.READING)
        val generating = reading.copy(phase = AgentRunPhase.GENERATING)
        val policy = ChatDisplayPolicy.forMode(ChatDisplayMode.STANDARD)
        fun feed(vararg steps: ChatFeedItem) =
            applyDisplayPolicyAndFolding(listOf(user) + steps, policy, expandedKeys = emptySet())
        val first = feed(a)
        val anchor = first.filterIsInstance<ChatFeedItem.CompletedTools>().single().firstBlockKey
        val selected = setOf(anchor)
        fun assertTrace(rows: List<ChatFeedItem>, run: AgentRunSnapshot?, live: Boolean, records: List<ChatFeedItem>, prose: List<String>) {
            val trace = rows.filterIsInstance<ChatFeedItem.CompletedTools>().single()
            assertEquals(anchor, trace.firstBlockKey)
            assertEquals(first[1].key, trace.key)
            assertEquals(records, trace.records)
            assertEquals(prose, rows.filterIsInstance<ChatFeedItem.AssistantBlock>().map { it.messageId })
            assertEquals(if (live) trace.key else null, activeTailTraceKey(rows, run))
            assertTrue(resolveTraceExpanded(trace.records.isNotEmpty(), trace.expanded, trace.firstBlockKey, selected))
            assertFalse(resolveTraceExpanded(trace.records.isNotEmpty(), trace.expanded, trace.firstBlockKey, emptySet()))
        }
        assertTrace(first, reading, true, listOf(a), emptyList())
        assertTrace(feed(a, commentary), generating, true, listOf(a), listOf("commentary"))
        // The declared partial answer is substantive visible prose; even when
        // active status yields to the output, explicit disclosure persists.
        assertTrace(feed(a, commentary, partial), generating, false, listOf(a), listOf("commentary", "partial"))
        assertTrace(feed(a, commentary, partial, b), reading, true, listOf(a, b), listOf("commentary", "partial"))
        val doneB = tool("b", 1, false)
        assertTrace(feed(a, commentary, partial, doneB, final), generating, false,
            listOf(a, doneB), listOf("commentary", "partial", "answer"))
        // Native history uses the same turn-level tool container as live deltas;
        // the visible order of the prose stays unchanged, and reload keeps the key.
        assertTrace(feed(a, doneB, commentary, partial, final), null, false,
            listOf(a, doneB), listOf("commentary", "partial", "answer"))
        assertTrace(feed(a, b), reading, true, listOf(a, b), emptyList())
    }

    @Test
    fun interleavedTextKeepsItsOrderWithJustOneCompletedReplyFooter() {
        val note = message("checking", MessageRole.ASSISTANT).copy(nativeTurnId = "t", isReplyFragment = true)
        val answer = note.copy(id = "answer", content = "done")
        val prompt = message("prompt")
        val running = ChatFeedCache.buildFeedItems(listOf(prompt, note, answer), "model")
        assertTrue(running.none { it is ChatFeedItem.AssistantFooter })
        val completed = answer.copy(isReplyFragment = false, responseDurationMs = 4200L)
        val feed = ChatFeedCache.buildFeedItems(listOf(prompt, note, completed), "model")
        assertEquals(listOf("checking", "answer"), feed.filterIsInstance<ChatFeedItem.AssistantBlock>().map { it.messageId })
        assertEquals(completed, feed.filterIsInstance<ChatFeedItem.AssistantFooter>().single().message)
    }

    @Test
    fun tailWorkingRowSharesTurnExecutionKeyAndSuppressesThinkingReEnterOnHandoff() {
        val user = ChatFeedItem.User(message("u1"))
        val pendingFeed = listOf<ChatFeedItem>(user)
        val startupKey = tailWorkingRowKey(pendingFeed)
        assertEquals(turnExecutionFeedKey(user.key), startupKey)

        val liveThought = ChatFeedItem.AssistantThinking("a1", "checking", null, isStreaming = true)
        val thinkingFeed = applyDisplayPolicyAndFolding(
            listOf(user, liveThought),
            ChatDisplayPolicy.forMode(ChatDisplayMode.STANDARD),
            expandedKeys = emptySet(),
        )
        val thoughtRow = thinkingFeed.filterIsInstance<ChatFeedItem.AssistantThinking>().single()
        assertEquals(startupKey, thoughtRow.key)
        assertEquals("working_spinner", tailWorkingRowKey(thinkingFeed))

        val tracker = ChatUserEnterTracker()
        tracker.onFeedUpdated("chat", pendingFeed, isExistingConversation = true, isLoadingConversation = false)
        tracker.markExecutionSlotVisible(startupKey)
        tracker.onFeedUpdated("chat", thinkingFeed, isExistingConversation = true, isLoadingConversation = false)
        assertFalse(tracker.shouldAnimateThinking(thoughtRow.key))
    }
}
