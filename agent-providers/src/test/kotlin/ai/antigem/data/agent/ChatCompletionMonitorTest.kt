package ai.antigem.data.agent

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.OperationSummaryCount
import ai.antigem.domain.model.ToolCall
import ai.antigem.domain.model.ToolType
import ai.antigem.domain.model.ToolSemanticCategory
import org.junit.Assert.assertEquals
import org.junit.Test

class ChatCompletionMonitorTest {
    private val chat = Conversation(id = "current", agent = AgentKind.CODEX)
    private val prompt = ChatMessage(conversationId = chat.id, role = MessageRole.USER, content = "Start", createdAt = 1L)
    private val command = ChatMessage(
        conversationId = chat.id,
        role = MessageRole.ASSISTANT,
        content = "",
        toolCalls = listOf(ToolCall(command = "pwd")),
        createdAt = 2L,
    )
    private val followUp = prompt.copy(id = "follow-up", createdAt = 3L, isSupplement = true)

    @Test fun supplementKeepsTheCurrentRoundsLiveToolAndCounts() {
        val live = checkNotNull(ChatCompletionMonitor.deriveFrontendSnapshot(
            chat, listOf(prompt, command, followUp), isStreaming = false, displayName = "",
        ))
        assertEquals(AgentRunPhase.RUNNING_COMMAND, live.phase)
        assertEquals(listOf(OperationSummaryCount(ToolSemanticCategory.RUN_COMMAND, 1)), live.operationCounts)
    }

    @Test fun supplementDoesNotRestartTheWaitingClock() {
        val live = checkNotNull(ChatCompletionMonitor.deriveFrontendSnapshot(
            chat, listOf(prompt, followUp), isStreaming = true, displayName = "",
        ))
        assertEquals(1L, live.startedAtMs)
    }

    @Test fun newUserTurnCannotInheritThePreviousTools() {
        val live = checkNotNull(ChatCompletionMonitor.deriveFrontendSnapshot(
            chat, listOf(prompt, command, followUp.copy(isSupplement = false)), isStreaming = true, displayName = "",
        ))
        assertEquals(AgentRunPhase.WAITING_MODEL, live.phase)
        assertEquals(3L, live.startedAtMs)
        assertEquals(emptyList<OperationSummaryCount>(), live.operationCounts)
    }
    @Test fun nativeWaitingToolsRemainVisibleBeforeRunStateArrives() {
        for ((type, status, phase) in listOf(
            Triple(ToolType.BASH, "PENDING_APPROVAL", AgentRunPhase.WAITING_APPROVAL),
            Triple(ToolType.ASK_CHOICE, "AWAITING_CHOICE", AgentRunPhase.WAITING_INPUT),
        )) {
            val assistant = command.copy(toolCalls = listOf(ToolCall(toolType = type, command = "request", status = status)))
            for (streaming in listOf(false, true)) {
                assertEquals(phase, ChatCompletionMonitor.deriveFrontendSnapshot(
                    chat, listOf(prompt, assistant), isStreaming = streaming, displayName = "",
                )?.phase)
            }
        }
    }
}
