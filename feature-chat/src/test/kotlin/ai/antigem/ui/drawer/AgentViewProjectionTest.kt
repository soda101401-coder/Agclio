package ai.antigem.ui.drawer

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.Conversation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentViewProjectionTest {
    private val now = 1_750_000_000_000L
    private val oneHourAgo = now - 60L * 60L * 1000L
    private val tenDaysAgo = now - 10L * 24L * 60L * 60L * 1000L

    private fun conv(
        id: String,
        agent: AgentKind = AgentKind.AGY,
        updatedAt: Long = oneHourAgo,
    ) = Conversation(id = id, sessionId = id, agent = agent, updatedAt = updatedAt)

    @Test
    fun projectsConversationsIntoSixPrioritySectionsWithoutDuplicates() {
        val serverPinned = conv("server-pinned", updatedAt = tenDaysAgo).copy(
            pinned = true,
            awaitingApproval = true, // Pinned outranks Needs you
        )
        val localPinned = conv("local-pinned", updatedAt = oneHourAgo)
        val needsYouAgy = conv("needs-agy").copy(waitingStepCount = 1, waitingStepIndex = 4)
        val needsYouDsh = conv("needs-dsh", agent = AgentKind.DSH).copy(awaitingApproval = true)
        val working = conv("working").copy(isRunning = true, hasUnread = true) // Working outranks Unread
        val unread = conv("unread").copy(hasUnread = true)
        val currentUnread = conv("current-unread").copy(hasUnread = true) // Current chat goes to Recent, not Unread
        val recent = conv("recent", updatedAt = oneHourAgo)
        val older = conv("older", updatedAt = tenDaysAgo)
        val hidden = conv("hidden").copy(
            hideFromConversationList = true,
            awaitingApproval = true,
            pinned = true,
        )

        val sections = buildAgentViewSections(
            conversations = listOf(
                older, recent, currentUnread, unread, working, needsYouDsh, needsYouAgy,
                localPinned, serverPinned, hidden,
            ),
            localPinnedIds = setOf(localPinned.id),
            currentConversationId = currentUnread.id,
            isHubOnline = true,
            nowMs = now,
        )

        assertEquals(
            listOf(
                AgentViewSection.PINNED,
                AgentViewSection.NEEDS_YOU,
                AgentViewSection.WORKING,
                AgentViewSection.UNREAD,
                AgentViewSection.RECENT,
                AgentViewSection.OLDER,
            ),
            sections.map { it.section },
        )

        val bySection = sections.associate { it.section to it.conversations.map { c -> c.id } }
        assertEquals(listOf("local-pinned", "server-pinned"), bySection[AgentViewSection.PINNED])
        assertEquals(setOf("needs-agy", "needs-dsh"), bySection[AgentViewSection.NEEDS_YOU]?.toSet())
        assertEquals(listOf("working"), bySection[AgentViewSection.WORKING])
        assertEquals(listOf("unread"), bySection[AgentViewSection.UNREAD])
        assertEquals(setOf("recent", "current-unread"), bySection[AgentViewSection.RECENT]?.toSet())
        assertEquals(listOf("older"), bySection[AgentViewSection.OLDER])

        // Hidden headless session must not appear in any section.
        val allIds = sections.flatMap { it.conversations }.map { it.id }
        assertFalse("hidden" in allIds)
        assertEquals(allIds.size, allIds.toSet().size)
    }

    @Test
    fun combinePinnedIdsMergesServerAndLocalPins() {
        val c1 = conv("c1").copy(pinned = true)
        val c2 = conv("c2").copy(pinned = false)
        val combined = combinePinnedIds(setOf("c2", "c3"), listOf(c1, c2))
        assertEquals(setOf("c1", "c2", "c3"), combined)
        assertTrue(c1.isPinnedEffective(emptySet()))
        assertTrue(c2.isPinnedEffective(setOf("c2")))
    }

    @Test
    fun countNeedsYouSessionsCountsAgyDshAndLiveWaitsWhileExcludingArchivedHiddenAndReadOnly() {
        val agyWaitingStep = conv("agy-step").copy(waitingStepCount = 2)
        val agyAwaiting = conv("agy-flag").copy(awaitingApproval = true)
        val dshAwaiting = conv("dsh-flag", agent = AgentKind.DSH).copy(awaitingApproval = true)
        val codexLiveApproval = conv("codex-live", agent = AgentKind.CODEX)
        val archivedWaiting = conv("archived").copy(archived = true, awaitingApproval = true)
        val hiddenWaiting = conv("hidden").copy(hideFromConversationList = true, waitingStepCount = 1)
        val readOnlyWaiting = conv("readonly").copy(readOnly = true, awaitingApproval = true)
        val duplicate = agyWaitingStep.copy()

        val all = listOf(
            agyWaitingStep, agyAwaiting, dshAwaiting, codexLiveApproval,
            archivedWaiting, hiddenWaiting, readOnlyWaiting, duplicate,
        )

        // Single-argument helper call works cleanly for main chat top bar badge.
        assertEquals(3, countNeedsYouSessions(all))

        // With live runStates, Codex WAITING_APPROVAL is also counted.
        val withLive = countNeedsYouSessions(
            conversations = all,
            runStates = fixtureRunDirectory(
                codexLiveApproval to AgentRunSnapshot(
                    conversationId = codexLiveApproval.id,
                    agent = AgentKind.CODEX,
                    phase = AgentRunPhase.WAITING_APPROVAL,
                )
            ),
        )
        assertEquals(4, withLive)

        // Excluding the currently focused session reduces the count by 1.
        assertEquals(2, countNeedsYouSessions(all, excludeConversationId = agyWaitingStep.id))
    }
}
