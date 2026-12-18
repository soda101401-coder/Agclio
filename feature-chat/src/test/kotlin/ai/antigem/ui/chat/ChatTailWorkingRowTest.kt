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

    @Test fun liveToolRecordsKeepTheSameTailStatusUntilTheRunEnds() {
        val user = message("user")
        val run = AgentRunSnapshot(conversationId = "chat", phase = AgentRunPhase.RUNNING_COMMAND)
        val first = ToolCall(id = "A", toolType = ToolType.BASH, status = "RUNNING")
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
            toolCall = ToolCall(id = "e1", toolType = ToolType.EDIT_FILE, status = "RUNNING")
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
}
