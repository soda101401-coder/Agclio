package ai.antigem.data.session

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.MessageRole
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionSnapshotMapperTest {
    @Test
    fun mapsSnapshotToDomainModelsPreservingTelemetryAndRunPhase() {
        val key = SessionKey("work", ProviderId.DSH, "dsh-42")
        val snap = SessionSnapshot(
            key = key,
            revision = 9L,
            messages = listOf(
                SessionMessage("m1", "user", "hi", updatedAtMs = 100L),
                SessionMessage("m2", "assistant", "hello", turnId = "t1", streaming = true, updatedAtMs = 101L),
            ),
            runState = RunState(
                phase = RunPhase.WAITING_APPROVAL,
                activeTurnId = "t1",
                statusText = "Needs approval",
            ),
            contextState = ContextWindowState(usedTokens = 4000, maxTokens = 200000, percent = 2f),
            usage = UsageSummary(inputTokens = 3000, outputTokens = 1000, cachedInputTokens = 500, totalTokens = 4000),
            pendingApprovals = listOf(ApprovalItem("req-1", "dsh_permission", "Allow tool")),
            nativeExt = buildJsonObject { put("planMode", JsonPrimitive("active")) },
            updatedAtMs = 101L,
        )

        val msgs = snap.messages.map { it.toChatMessage(key.conversationId) }
        assertEquals(MessageRole.USER, msgs[0].role)
        assertEquals(MessageRole.ASSISTANT, msgs[1].role)
        assertTrue(msgs[1].isStreaming)

        val run = snap.toAgentRunSnapshot()
        assertEquals(AgentKind.DSH, run.agent)
        assertEquals(AgentRunPhase.WAITING_APPROVAL, run.phase)
        assertEquals(1, run.pendingApprovalCount)
        assertEquals("t1", run.turnId)

        val ctx = snap.toContextWindowState()
        assertEquals(4000, ctx.currentTokens.value)
        assertEquals(200000, ctx.maxContextTokens.value)

        val usage = snap.toSessionUsageSummary()
        assertEquals(3000L, usage.totalInputTokens)
        assertEquals(1000L, usage.totalOutputTokens)
        assertEquals(500L, usage.totalCacheReadTokens)
    }
}
