package com.agclio.ui.chat

import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.Conversation
import com.agclio.domain.model.ExecutionState
import com.agclio.domain.model.MessageRole
import com.agclio.domain.model.PlanStepItem
import com.agclio.domain.model.StructuredBlock
import com.agclio.domain.model.ToolCall
import com.agclio.ui.components.MarkdownBlock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatChromeStatusTest {
    @Test
    fun staleOtherChatDoesNotOwnATaskCapsule() {
        val previous = ChatMessage(id = "previous", conversationId = "previous-chat", role = MessageRole.ASSISTANT,
            content = "", structuredBlocks = listOf(StructuredBlock.SubagentActivity("child")))
        val current = ChatMessage(id = "current", conversationId = "current-chat", role = MessageRole.USER, content = "Hello")
        assertEquals(listOf(current), chatChromeTaskMessages("current-chat", listOf(previous, current)))
        assertTrue(chatChromeTaskMessages(null, listOf(current)).isEmpty())
    }

    @Test
    fun currentChatStreamingSnapshotDoesNotCopyHistory() {
        val user = ChatMessage(id = "question", conversationId = "current-chat", role = MessageRole.USER, content = "Hello")
        val assistant = ChatMessage(
            id = "reply", conversationId = "current-chat", role = MessageRole.ASSISTANT,
            content = "Streaming", isStreaming = true,
        )
        val snapshot = listOf(user, assistant)
        assertSame(snapshot, chatChromeTaskMessages("current-chat", snapshot))

        val stale = assistant.copy(id = "stale", conversationId = "previous-chat")
        assertEquals(snapshot, chatChromeTaskMessages("current-chat", listOf(user, stale, assistant)))
    }

    @Test
    fun executionStatusRequiresAnActualPlanOrChildForEitherWorkspaceLayout() {
        val plan = StructuredBlock.PlanProgress("plan", steps = listOf(PlanStepItem("Review", "pending")))
        val child = StructuredBlock.SubagentActivity("child", status = ExecutionState.WAITING_APPROVAL)
        assertFalse(hasChatExecutionStatus(plan = null, subagents = emptyList()))
        assertTrue(hasChatExecutionStatus(plan = plan, subagents = emptyList()))
        assertTrue(hasChatExecutionStatus(plan = null, subagents = listOf(child)))
        assertTrue(hasChatExecutionStatus(plan = plan, subagents = listOf(child)))
    }

    @Test
    fun hubBusyCancelingAndWaitingChildrenRemainVisibleUntilTheyFinish() {
        val child = Conversation(id = "child", parentConversationId = "parent", subagentRole = "worker")
        fun state(child: Conversation) =
            mergeHubSubagentConversations(emptyList(), listOf(child)).singleOrNull()?.status

        assertEquals(ExecutionState.RUNNING, state(child.copy(runStatus = "CASCADE_RUN_STATUS_BUSY")))
        assertEquals(ExecutionState.RUNNING, state(child.copy(runStatus = "CASCADE_RUN_STATUS_CANCELING")))
        assertEquals(ExecutionState.WAITING_APPROVAL, state(child.copy(isRunning = true, awaitingApproval = true)))
        for (type in listOf("ask_question", "elicitation")) {
            assertEquals(ExecutionState.WAITING_INPUT, state(child.copy(awaitingApproval = true, waitingInteractionType = type)))
        }
        assertTrue(state(child) == null)
    }

    @Test
    fun mergeHubSubagentConversationsOverlaysLiveStateAndKeepsRunningChildren() {
        val projected = listOf(
            StructuredBlock.SubagentActivity(
                id = "tool-1",
                status = ExecutionState.SUCCESS,
                childConversationId = "child-1",
                role = "Auditor",
                agentType = "research",
            ),
        )
        val conversations = listOf(
            Conversation(
                id = "child-1",
                parentConversationId = "parent",
                subagentRole = "Auditor",
                subagentTypeName = "research",
                isRunning = true,
                createdAt = 100L,
            ),
            Conversation(
                id = "child-2",
                parentConversationId = "parent",
                subagentRole = "Inspector",
                subagentTypeName = "research",
                isRunning = true,
                createdAt = 200L,
                title = "Inspect layout",
            ),
            Conversation(
                id = "child-done",
                parentConversationId = "parent",
                subagentRole = "Finished",
                isRunning = false,
            ),
            Conversation(
                id = "other-child",
                parentConversationId = "other",
                subagentRole = "Other",
                isRunning = true,
            ),
            Conversation(
                id = "archived-child",
                parentConversationId = "parent",
                subagentRole = "Archived",
                isRunning = true,
                archived = true,
            ),
            Conversation(id = "ordinary-chat", parentConversationId = "parent", isRunning = true),
        )
        val children = hubSubagentConversations("parent", conversations)
        assertEquals(listOf("child-1", "child-2", "child-done"), children.map { it.id })
        assertTrue(hubSubagentConversations(null, conversations).isEmpty())
        val merged = mergeHubSubagentConversations(projected, children)
        assertEquals(listOf("child-1", "child-2"), merged.map { it.childConversationId })
        assertEquals(ExecutionState.RUNNING, merged[0].status)
        assertEquals(100L, merged[0].timestampMs)
        assertEquals("Inspector", merged[1].role)
        assertEquals(ExecutionState.RUNNING, merged[1].status)
    }

    @Test
    fun mergeCanonicalSubagentsOverlaysStatusAndAppendsActiveCanonicalEntries() {
        val projected = listOf(
            StructuredBlock.SubagentActivity(
                id = "tool:sa-1",
                timestampMs = 100L,
                status = ExecutionState.RUNNING,
                nativeEventId = "sa-1",
                childConversationId = "child-1",
                role = "Explorer",
                taskPrompt = "Inspect store",
            )
        )
        val canonical = listOf(
            StructuredBlock.SubagentActivity(
                id = "rust-subagent:sa-1",
                timestampMs = 250L,
                status = ExecutionState.SUCCESS,
                nativeEventId = "sa-1",
                childConversationId = "child-1",
                resultSummary = "Done",
            ),
            StructuredBlock.SubagentActivity(
                id = "rust-subagent:sa-2",
                timestampMs = 300L,
                status = ExecutionState.RUNNING,
                nativeEventId = "sa-2",
                childConversationId = "child-2",
                role = "Verifier",
            ),
        )
        val merged = mergeCanonicalSubagents(projected, canonical)
        assertEquals(2, merged.size)
        assertEquals(ExecutionState.SUCCESS, merged[0].status)
        assertEquals("Explorer", merged[0].role)
        assertEquals("Done", merged[0].resultSummary)
        assertEquals("child-2", merged[1].childConversationId)
        assertEquals(ExecutionState.RUNNING, merged[1].status)
    }

    @Test
    fun mergeCanonicalSubagentsDeduplicatesByParentTaskIdAndPreservesAttribution() {
        val projected = listOf(
            StructuredBlock.SubagentActivity(
                id = "tool-call-9",
                timestampMs = 100L,
                status = ExecutionState.RUNNING,
                nativeEventId = "tool-call-9",
                role = "Explorer",
            )
        )
        val canonical = listOf(
            StructuredBlock.SubagentActivity(
                id = "rust-subagent:thr-child-9",
                timestampMs = 250L,
                status = ExecutionState.SUCCESS,
                parentTaskId = "tool-call-9",
                nativeEventId = "thr-child-9",
                childConversationId = "thr-child-9",
                resultSummary = "Verified",
            )
        )
        val merged = mergeCanonicalSubagents(projected, canonical)
        assertEquals(1, merged.size)
        assertEquals("tool-call-9", merged.single().parentTaskId)
        assertEquals("thr-child-9", merged.single().childConversationId)
        assertEquals(ExecutionState.SUCCESS, merged.single().status)
        assertEquals("Verified", merged.single().resultSummary)
    }

    @Test
    fun orderExecutionRecordsByParentToolNestsAttributedSubagentsUnderParentTool() {
        val parentTool = ChatFeedItem.AssistantBlock(
            messageId = "m1",
            blockIndex = 0,
            block = MarkdownBlock.AgentTool(ToolCall(id = "call-agent-1", name = "Agent", command = "Audit")),
            isFirst = true,
            isLast = false,
        )
        val otherTool = ChatFeedItem.AssistantBlock(
            messageId = "m1",
            blockIndex = 1,
            block = MarkdownBlock.AgentTool(ToolCall(id = "call-bash-2", name = "Bash", command = "ls")),
            isFirst = false,
            isLast = false,
        )
        val nestedChild = ChatFeedItem.Structured(
            messageId = "m1",
            block = StructuredBlock.SubagentActivity(
                id = "rust-subagent:child-1",
                parentTaskId = "call-agent-1",
                role = "Explore",
            ),
        )
        val orphanChild = ChatFeedItem.Structured(
            messageId = "m1",
            block = StructuredBlock.SubagentActivity(
                id = "rust-subagent:child-orphan",
                parentTaskId = "missing-call",
                role = "Orphan",
            ),
        )

        val ordered = orderExecutionRecordsByParentTool(listOf(parentTool, otherTool, nestedChild, orphanChild))
        assertEquals(listOf(parentTool, nestedChild, otherTool, orphanChild), ordered.map { it.item })
        assertEquals(listOf(false, true, false, false), ordered.map { it.isChildOfParentTool })
    }
}
