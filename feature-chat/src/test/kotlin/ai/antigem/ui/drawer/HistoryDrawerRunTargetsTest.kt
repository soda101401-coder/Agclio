package ai.antigem.ui.drawer

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.Conversation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryDrawerRunTargetsTest {
    private fun chat(id: String, running: Boolean = false, kind: AgentKind = AgentKind.CODEX) =
        Conversation(id = id, sessionId = id, agent = kind, isRunning = running)

    private fun phase(chat: Conversation, phase: AgentRunPhase) =
        AgentRunSnapshot(conversationId = chat.id, agent = chat.agent, phase = phase)

    @Test
    fun foldedChildrenWithLiveRequestsSortBeforeRunningRoots() {
        val root = chat("parent", running = true)
        val approval = chat("approval").copy(parentConversationId = root.id, acpProvider = "agy")
        val question = chat("question", kind = AgentKind.OPENCODE).copy(parentConversationId = root.id)
        val result = historyDrawerRunTargets(
            listOf(root, approval, question), null,
            fixtureRunDirectory(approval to phase(approval, AgentRunPhase.WAITING_APPROVAL)),
            connectedAcpIds = setOf(approval.id),
            openCodeChildWaits = mapOf(question.id to AgentRunPhase.WAITING_INPUT),
        )
        assertEquals(listOf(approval.id, question.id, root.id), result.map { it.conversation.id })
        assertEquals(2, result.count { it.kind.needsUser })
    }

    @Test
    fun disconnectAndKnownTerminalStateSuppressStaleSummaries() {
        val disconnected = chat("offline-acp", running = true).copy(acpProvider = "qoder")
        val terminal = chat("completed", running = true)
        val limited = chat("limited", running = true)
        val reconnecting = chat("reconnecting", running = true)
        val readOnly = chat("read-only").copy(readOnly = true)
        val historical = chat("historical").copy(runPhase = AgentRunPhase.WAITING_APPROVAL, awaitingApproval = true)
        val rows = historyDrawerRunTargets(
            listOf(disconnected, terminal, limited, reconnecting, readOnly, historical), null,
            fixtureRunDirectory(
                disconnected to phase(disconnected, AgentRunPhase.WAITING_INPUT),
                terminal to phase(terminal, AgentRunPhase.COMPLETED),
                limited to phase(limited, AgentRunPhase.RATE_LIMITED),
                reconnecting to phase(reconnecting, AgentRunPhase.RECONNECTING),
                readOnly to phase(readOnly, AgentRunPhase.WAITING_INPUT),
            ),
        )
        assertTrue(rows.isEmpty())
    }

    @Test
    fun dshBackgroundRequestRequiresItsLiveProvider() {
        val background = chat("dsh", kind = AgentKind.DSH).copy(awaitingApproval = true)
        assertEquals(
            DrawerRunKind.NEEDS_USER,
            historyDrawerRunTargets(listOf(background), null, fixtureRunDirectory()).single().kind,
        )
        assertTrue(historyDrawerRunTargets(
            listOf(background), null, fixtureRunDirectory(), unavailableNativeAgents = setOf(AgentKind.DSH),
        ).isEmpty())
    }

    @Test
    fun agyHubWaitingSessionsEnterNeedsUserAndRespectAvailabilityAndHiddenFlag() {
        val awaitingFlag = chat("agy-awaiting", kind = AgentKind.AGY).copy(awaitingApproval = true)
        val waitingSteps = chat("agy-steps", kind = AgentKind.AGY).copy(waitingStepCount = 2)
        val headlessHidden = chat("agy-hidden", kind = AgentKind.AGY).copy(
            waitingStepCount = 1,
            hideFromConversationList = true,
        )
        val targets = historyDrawerRunTargets(
            listOf(awaitingFlag, waitingSteps, headlessHidden),
            null,
            fixtureRunDirectory(),
        )
        assertEquals(listOf("agy-awaiting", "agy-steps"), targets.map { it.conversation.id })
        assertTrue(targets.all { it.kind == DrawerRunKind.NEEDS_USER })

        // When AGY hub is offline, AGY waiting targets are suppressed.
        assertTrue(
            historyDrawerRunTargets(
                listOf(awaitingFlag, waitingSteps),
                null,
                fixtureRunDirectory(),
                unavailableNativeAgents = setOf(AgentKind.AGY),
            ).isEmpty()
        )
    }

    @Test
    fun aliasesCountOnceAndNeverPointBackToTheCurrentSession() {
        val original = chat("same-native", running = true)
        val alias = original.copy(id = "different-visible-row")
        val otherOwner = alias.copy(id = "different-provider", agent = AgentKind.CLAUDE)
        val approval = phase(alias, AgentRunPhase.WAITING_APPROVAL)
        val inputs = listOf(original, alias, alias, otherOwner)
        assertEquals(listOf(alias.id, otherOwner.id),
            historyDrawerRunTargets(inputs, null, fixtureRunDirectory(alias to approval)).map { it.conversation.id })
        assertEquals(listOf(otherOwner.id),
            historyDrawerRunTargets(inputs, original.id, fixtureRunDirectory(alias to approval)).map { it.conversation.id })
    }

    @Test
    fun disconnectedPaseoDoesNotCountButUnrelatedNativeChatStillWorks() {
        val paseo = chat("remote", running = true).copy(paseo = true)
        val native = chat("local", running = true)
        val entries = historyDrawerRunTargets(listOf(paseo, native), null, fixtureRunDirectory())
        assertEquals(native.id, entries.single().conversation.id)
        assertEquals(DrawerRunKind.WORKING, entries.single().kind)
    }
    @Test
    fun globalRunListIncludesFocusedSessionAndAllProviderCatalogueApprovals() {
        val focused = chat("focused", running = true)
        val claude = chat("claude-approval").copy(agent = AgentKind.CLAUDE, awaitingApproval = true, waitingStepCount = 1)
        val acp = chat("acp-approval").copy(acpProvider = "agent", awaitingApproval = true, waitingStepCount = 1)
        val paseo = chat("paseo-approval").copy(paseo = true, waitingStepCount = 1)
        val result = historyDrawerRunTargets(listOf(focused, claude, acp, paseo), null, fixtureRunDirectory(),
            connectedAcpIds = setOf(acp.id), paseoConnected = true)
        assertEquals(listOf(claude.id, acp.id, paseo.id, focused.id), result.map { it.conversation.id })
        assertTrue(result.take(3).all { it.kind.needsUser })
    }
}
