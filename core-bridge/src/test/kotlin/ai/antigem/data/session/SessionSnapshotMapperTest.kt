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

    @Test
    fun preservesAcpAndPaseoIdentityAndToolMetaInsteadOfCollapsingIntoAgy() {
        val acpSummary = SessionSummary(
            key = SessionKey("default", ProviderId.ACP, "acp-1"),
            title = "ACP Task",
            nativeExt = buildJsonObject {
                put("acpProvider", JsonPrimitive("gemini-cli"))
                put("acpProviderName", JsonPrimitive("Gemini CLI"))
            },
        )
        val acpConv = acpSummary.toConversation()
        assertEquals("gemini-cli", acpConv.acpProvider)
        assertEquals("Gemini CLI", acpConv.acpProviderName)
        assertEquals(ProviderId.ACP, acpConv.toProviderId())

        val paseoSummary = SessionSummary(
            key = SessionKey("default", ProviderId.PASEO, "paseo-1"),
            title = "Paseo Agent",
            nativeExt = buildJsonObject {
                put("workspaceId", JsonPrimitive("ws-9"))
                put("provider", JsonPrimitive("codex"))
            },
        )
        val paseoConv = paseoSummary.toConversation()
        assertTrue(paseoConv.paseo)
        assertEquals("ws-9", paseoConv.paseoWorkspaceId)
        assertEquals(ProviderId.PASEO, paseoConv.toProviderId())

        val tool = ToolRecord(
            id = "t1",
            kind = "bash",
            name = "bash",
            status = "SUCCESS",
            command = "ls",
            meta = buildJsonObject {
                put("actionTitle", JsonPrimitive("List files"))
                put("durationMs", JsonPrimitive(42L))
                put("path", JsonPrimitive("/tmp/a.txt"))
            },
        ).toToolCall()
        assertEquals("List files", tool.actionTitle)
        assertEquals(42L, tool.durationMs)
        assertEquals(listOf("/tmp/a.txt"), tool.filePaths)
    }

    @Test
    fun mapsWaitingApprovalPhaseAndPendingApprovalCountOnSessionSummary() {
        val waitingWithCount = SessionSummary(
            key = SessionKey("work", ProviderId.CODEX, "codex-wait"),
            title = "Needs Approval",
            phase = RunPhase.WAITING_APPROVAL,
            nativeExt = buildJsonObject {
                put("pendingApprovalCount", JsonPrimitive(2))
            },
        ).toConversation()
        assertTrue(waitingWithCount.awaitingApproval)
        assertEquals(2, waitingWithCount.waitingStepCount)
        assertEquals(AgentRunPhase.WAITING_APPROVAL, waitingWithCount.runPhase)

        val waitingPhaseOnly = SessionSummary(
            key = SessionKey("work", ProviderId.ACP, "acp-wait"),
            title = "ACP Approval",
            phase = RunPhase.WAITING_APPROVAL,
        ).toConversation()
        assertTrue(waitingPhaseOnly.awaitingApproval)
        assertEquals(1, waitingPhaseOnly.waitingStepCount)
    }

    @Test
    fun resolvesCustomApprovalRejectOptionIdWithoutApprovalKind() {
        val approval = ApprovalItem(
            requestId = "req-acp-1",
            kind = "acp_permission",
            title = "Run shell command",
            options = listOf(
                ApprovalOption(id = "allow_once", label = "Allow once"),
                ApprovalOption(id = "reject_once", label = "Reject once"),
            ),
        ).toAgentApproval()
        assertEquals("reject_once", approval.denyId)
    }
    @Test
    fun unknownOptionsCannotBecomeTheCancelButton() {
        val approval = ApprovalItem(
            requestId = "req-acp-2",
            kind = "acp_permission",
            title = "Run shell command",
            options = listOf(
                ApprovalOption(id = "numeric-choice", label = "Do not reject: proceed"),
                ApprovalOption(id = "allow_always", label = "Reject once", kind = "allow_always"),
            ),
        ).toAgentApproval()
        assertEquals(null, approval.denyId)
    }
}
