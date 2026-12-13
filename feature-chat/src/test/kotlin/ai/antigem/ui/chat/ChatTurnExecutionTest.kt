package ai.antigem.ui.chat

import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import org.junit.Assert.*
import org.junit.Test

class ChatTurnExecutionTest {
    private val first = ChatMessage("a", "chat", MessageRole.USER, "old")
    private val prompt = first.copy(id = "b")
    private val reply = first.copy(id = "answer", role = MessageRole.ASSISTANT, modelId = "model",
        responseDurationMs = 3210)
    private val request = ChatFeedItem.User(prompt)
    private val thought = ChatFeedItem.AssistantThinking("answer", "details", 2L, false)
    private val group = ChatFeedItem.CompletedTools(request.key, 1, false, records = listOf(thought))
    private val waiting = AgentRunSnapshot(conversationId = "chat", phase = AgentRunPhase.WAITING_APPROVAL,
        completedSteps = 2, totalSteps = 4)

    @Test fun singleHeaderKeepsOrderAndOriginalDisclosure() {
        val update = ChatFeedItem.AssistantBlock("answer", 0,
            ai.antigem.ui.components.MarkdownBlock.Paragraph("update"), true, false)
        val supplement = first.copy(id = "extra", isSupplement = true)
        val footer = ChatFeedItem.AssistantFooter(reply)
        val input = listOf(request, update, ChatFeedItem.User(supplement), group, footer)
        val out = inlineTurnFeed(input, listOf(prompt, supplement, reply)) { "name: $it" }
        val header = out.filterIsInstance<ChatFeedItem.TurnHeader>().single()
        assertEquals(listOf(request, header, update, ChatFeedItem.User(supplement), footer), out)
        assertSame(group, header.group)
        assertEquals("name: model", header.modelName)
        assertEquals(3210L, header.durationMs)
    }

    @Test fun noHistoryOrOtherChatReceivesCurrentRun() {
        val out = inlineTurnFeed(listOf(ChatFeedItem.User(first), request),
            listOf(first, reply, prompt)) { it }
        val headers = out.filterIsInstance<ChatFeedItem.TurnHeader>()
        assertEquals("model", headers.first().modelName)
        assertNull(headers.last().modelName)
        assertNull(headers.last().durationMs)
        assertNull(headers.first().matchingRun(prompt, waiting))
        assertNull(headers.last().matchingRun(prompt, waiting.copy(conversationId = "elsewhere")))
        assertNull(headers.last().matchingRun(first, waiting))
        assertSame(waiting, headers.last().matchingRun(prompt, waiting))
    }

    @Test fun boundaryGroupsAreNotPulledAcrossAnApprovalOrFoldedInDetailedMode() {
        val isolated = group.copy(firstBlockKey = thought.key)
        val boundary = ChatFeedItem.Divider("change", "new model")
        val out = inlineTurnFeed(listOf(request, boundary, isolated), listOf(prompt, reply)) { it }
        assertSame(isolated, out.last())
        assertNull((out[1] as ChatFeedItem.TurnHeader).group)
        val detailed = inlineTurnFeed(listOf(request, thought), listOf(prompt, reply)) { it }
        assertSame(thought, detailed.last())
        assertNull((detailed[1] as ChatFeedItem.TurnHeader).group)
    }

    @Test fun progressNeverUsesActivityCountAsDenominator() {
        assertEquals("2/4", waiting.turnProgress())
        assertNull(waiting.copy(totalSteps = null).turnProgress())
        assertNull(waiting.copy(totalSteps = 0).turnProgress())
        assertNull(waiting.copy(totalSteps = 1).turnProgress())
    }

    @Test fun noActivityDoesNotCreateFakeRecordsOrAdoptSelectedModel() {
        val header = inlineTurnFeed(listOf(request), listOf(prompt)) { error("no model") }
            .filterIsInstance<ChatFeedItem.TurnHeader>().single()
        assertNull(header.group)
        assertNull(header.modelName)
        assertNull(header.durationMs)
        assertEquals(header.key, inlineTurnFeed(listOf(request, group), listOf(prompt, reply)) { it }[1].key)
    }
}
