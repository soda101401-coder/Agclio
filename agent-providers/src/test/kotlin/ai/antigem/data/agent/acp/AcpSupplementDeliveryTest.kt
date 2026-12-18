package ai.antigem.data.agent.acp

import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.SupplementDelivery
import org.junit.Assert.*
import org.junit.Test

class AcpSupplementDeliveryTest {
    private val assistant = ChatMessage("reply", "c", MessageRole.ASSISTANT, "live", isStreaming = true)
    private val transcript = AcpChatBackend.Transcript(
        Conversation(id = "c"), AcpProvider("test", "Test", emptyList()), listOf(assistant)
    )
    private fun user(id: String) = ChatMessage(id, "c", MessageRole.USER, "same",
        isSupplement = true, supplementDelivery = SupplementDelivery.SENDING)

    @Test fun twoIdenticalSendsResolveIndependentlyBeforeStreamingAssistant() {
        val pending = transcript.stageSupplement(user("a")).stageSupplement(user("b"))
        assertEquals(listOf("a", "b", "reply"), pending.messages.map { it.id })
        assertEquals(SupplementDelivery.SENDING, pending.messages.first().supplementDelivery)
        val received = pending.resolveSupplement("a", null).resolveSupplement("a", null)
        assertEquals(setOf("b"), received.unconfirmedSupplementIds)
        assertNull(received.messages.first().supplementDelivery)
        assertSame(assistant, received.messages.last())
        assertEquals(3, received.messages.size)
    }

    @Test fun preflightRollbackCannotResurrectOnLateReply() {
        val removed = transcript.stageSupplement(user("a")).resolveSupplement("a", null, rollback = true)
        assertEquals(transcript, removed.resolveSupplement("a", null))
    }

    @Test fun uncertainDeliverySurvivesTransientFieldLossWithoutFalseReceipt() {
        val pending = transcript.stageSupplement(user("a")).resolveSupplement("a", SupplementDelivery.UNCONFIRMED)
        val reloaded = pending.copy(messages = pending.messages.map { it.copy(supplementDelivery = null) })
        assertEquals(SupplementDelivery.UNCONFIRMED, reloaded.restoredMessages().first().supplementDelivery)
        assertEquals(2, reloaded.restoredMessages().size)
    }

    @Test fun queuedTeamResultSurvivesDisconnectAndHistoryReplayWithOriginalText() {
        val one = user("one").copy(content = "first result", supplementDelivery = SupplementDelivery.QUEUED)
        val two = user("two").copy(content = "second result", supplementDelivery = SupplementDelivery.QUEUED)
        val queued = transcript.stageTeamRow(one).stageTeamRow(two)
        val closed = queued.finishTeamRow("one", false).finishTeamRow("two", false)
        assertEquals(SupplementDelivery.NOT_SENT, closed.messages.first().supplementDelivery)
        val restored = closed.copy(messages = closed.retainTeamRows(listOf(assistant)))
        assertEquals(listOf("first result", "second result", "live"), restored.messages.map { it.content })
        assertEquals(listOf(SupplementDelivery.NOT_SENT, SupplementDelivery.NOT_SENT, null),
            restored.restoredMessages().map { it.supplementDelivery })
        assertEquals(restored, restored.finishTeamRow("one", true)) // Not even submitted
        assertEquals(restored, restored.dropPendingSupplements())
    }

    @Test fun attemptedTeamResultRequiresItsOwnNativeEndTurnAndIsNeverAutomaticallyRequeued() {
        val row = user("result")
        val queued = transcript.stageTeamRow(row)
        val attempted = queued.copy(pendingTeamRows = mapOf(row.id to true))
        val closed = attempted.finishTeamRow(row.id, false)
        assertEquals(SupplementDelivery.UNCONFIRMED, closed.restoredMessages().first().supplementDelivery)
        assertEquals(1, closed.retainTeamRows(closed.messages).count { it.id == row.id })
        val accepted = closed.finishTeamRow(row.id, true)
        assertTrue(accepted.pendingTeamRows.isEmpty())
        assertNull(accepted.messages.first().supplementDelivery)
        assertEquals(accepted, accepted.finishTeamRow(row.id, false))
    }

    @Test fun stopDropsOnlyUnconfirmedSupplementRows() {
        val pending = transcript.stageSupplement(user("a")).stageSupplement(user("b")).resolveSupplement("b", null)
        val stopped = pending.dropPendingSupplements()
        assertEquals(listOf("b", "reply"), stopped.messages.map { it.id })
        assertTrue(stopped.unconfirmedSupplementIds.isEmpty())
    }
}
