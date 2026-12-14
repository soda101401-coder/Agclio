package ai.antigem.ui.components

import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.TokenUsage
import ai.antigem.domain.model.TurnUsageStats
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class TelemetryTurnTest {
    private val user = ChatMessage(conversationId = "a", role = MessageRole.USER, content = "q")
    private val first = ChatMessage(conversationId = "a", role = MessageRole.ASSISTANT, content = "part",
        nativeTurnId = "one", turnUsage = TurnUsageStats(turnId = "one", inputTokens = 50))
    private val tail = first.copy(id = "tail", turnUsage = null, content = "done")

    @Test fun unansweredOrUnmeteredNewTurnDoesNotBorrowPreviousCounters() {
        val history = listOf(user, first, user.copy(id = "next"))
        assertNull(latestTelemetryReply("a", history))
        val next = tail.copy(nativeTurnId = "two", responseDurationMs = 300L)
        assertSame(next, latestTelemetryReply("a", history + next))
    }

    @Test fun chunksAndSupplementStayInOneTurnWithoutMixingReplies() {
        val history = listOf(user, first, user.copy(id = "extra", isSupplement = true), tail)
        assertSame(first, latestTelemetryReply("a", history))
        val measured = tail.copy(tokenUsage = TokenUsage(promptTokens = 12))
        assertSame(measured, latestTelemetryReply("a", history + measured))
        val partial = tail.copy(nativeReportedTokens = mapOf("outputTokens" to 8L))
        assertSame(partial, latestTelemetryReply("a", history + partial))
    }

    @Test fun switchMissingBoundaryAndMismatchedTurnFailClosed() {
        assertNull(latestTelemetryReply("b", listOf(user, first)))
        assertNull(latestTelemetryReply("a", listOf(first)))
        assertNull(latestTelemetryReply(null, listOf(user, first)))
        val next = tail.copy(nativeTurnId = "two")
        assertSame(next, latestTelemetryReply("a", listOf(user, first, next)))
    }
}
