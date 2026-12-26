package ai.antigem.ui.chat

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.ChatDisplayMode
import ai.antigem.domain.model.ChatDisplayPolicy
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.domain.model.ToolCall
import ai.antigem.domain.model.ToolType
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
            block = ai.antigem.ui.components.MarkdownBlock.Paragraph("我先定位了相关文件。"),
            isFirst = true,
            isLast = false
        )
        val wave2 = ChatFeedItem.CompletedTools(
            firstBlockKey = "w2", count = 1, expanded = false, isRunning = true
        )
        val finalAnswer = ChatFeedItem.AssistantBlock(
            messageId = "a1",
            blockIndex = 1,
            block = ai.antigem.ui.components.MarkdownBlock.Paragraph("全部改完并通过校验。"),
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

    @Test fun traceStaysCollapsedWhileLiveExpandsOnTapAndFoldsOnSettle() {
        // Live trace stays collapsed by default so the header shows only live action
        assertFalse(
            resolveTraceExpanded(
                isLiveTrace = true,
                hasRecords = true,
                feedExpanded = false,
                firstBlockKey = "w1",
                expandedToolRuns = emptySet(),
                expandedLiveTraceKeys = emptySet()
            )
        )
        // Live trace without records stays collapsed even if tapped
        assertFalse(
            resolveTraceExpanded(
                isLiveTrace = true,
                hasRecords = false,
                feedExpanded = false,
                firstBlockKey = "w1",
                expandedToolRuns = emptySet(),
                expandedLiveTraceKeys = setOf("w1")
            )
        )
        // User taps live trace -> expands in place to show counts + steps/changes
        assertTrue(
            resolveTraceExpanded(
                isLiveTrace = true,
                hasRecords = true,
                feedExpanded = false,
                firstBlockKey = "w1",
                expandedToolRuns = emptySet(),
                expandedLiveTraceKeys = setOf("w1")
            )
        )
        // Turn settles or prose starts -> auto-folds shut in place
        assertFalse(
            resolveTraceExpanded(
                isLiveTrace = false,
                hasRecords = true,
                feedExpanded = false,
                firstBlockKey = "w1",
                expandedToolRuns = emptySet(),
                expandedLiveTraceKeys = setOf("w1")
            )
        )
        // User taps settled trace -> opens vertical rail on demand
        assertTrue(
            resolveTraceExpanded(
                isLiveTrace = false,
                hasRecords = true,
                feedExpanded = false,
                firstBlockKey = "w1",
                expandedToolRuns = setOf("w1"),
                expandedLiveTraceKeys = emptySet()
            )
        )
    }
}
