package com.agclio.ui.chat

import com.agclio.data.session.SessionRunDirectory
import com.agclio.data.session.ProviderId
import com.agclio.data.session.SessionKey
import com.agclio.data.session.SessionSnapshot
import com.agclio.data.session.UsageSummary
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.AgentRunPhase
import com.agclio.domain.model.AgentRunSnapshot
import com.agclio.domain.model.Conversation
import com.agclio.domain.model.FirstPromptHandoff
import com.agclio.ui.drawer.fixtureRunDirectory
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FocusedChatRunObservationTest {
    @Test fun focusedSnapshotResubscribeDoesNotInventEmptyUsageAndRealOwnerLossClears() = runTest {
        for (provider in listOf(ProviderId.AGY, ProviderId.CODEX, ProviderId.CLAUDE, ProviderId.OPENCODE, ProviderId.DSH, ProviderId.ACP)) {
            val selected = MutableSharedFlow<Pair<ProviderId, String>?>(replay = 1)
            val firstKey = SessionKey("default", provider, "first")
            val secondKey = SessionKey("other-profile", provider, "second")
            val confirmed = SessionSnapshot(firstKey, bridgeEpoch = 7, revision = 4,
                usage = UsageSummary(totalTokens = 42))
            val first = MutableStateFlow<SessionSnapshot?>(confirmed)
            val other = MutableStateFlow<SessionSnapshot?>(null)
            var currentFirst = first
            val observed = mutableListOf<SessionSnapshot?>()
            val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                observeSelectedNativeSnapshots(selected) { (_, id) ->
                    if (id == "first") currentFirst else other
                }.collect { observed += it }
            }
            selected.emit(provider to "first")
            runCurrent()
            assertEquals(listOf(confirmed), observed)
            selected.emit(provider to "first") // same owner, header/connection observation reemits target
            runCurrent()
            assertEquals(listOf(confirmed, confirmed), observed)

            // Route/account changes must rely on the backend's exact owner observation.
            currentFirst = MutableStateFlow<SessionSnapshot?>(null)
            selected.emit(provider to "first")
            runCurrent()
            assertEquals(null, observed.last())
            val before = observed.size
            first.value = confirmed.copy(revision = 99)
            runCurrent()
            assertEquals(before, observed.size)

            selected.emit(provider to "second")
            runCurrent()
            assertEquals(null, observed.last())
            val new = SessionSnapshot(secondKey, bridgeEpoch = 8, revision = 1,
                usage = UsageSummary(totalTokens = 8))
            other.value = new
            runCurrent()
            assertEquals(new, observed.last())
            currentFirst.value = confirmed.copy(revision = 100) // obsolete source cannot retarget
            runCurrent()
            assertEquals(new, observed.last())
            selected.emit(null)
            runCurrent()
            assertEquals(null, observed.last())
            collector.cancel()
        }
    }

    @Test fun backgroundAgentRevisionsDoNotInvalidateFocusedChat() = runTest {
        val active = Conversation(id = "shared-id", agent = AgentKind.CODEX)
        val other = Conversation(id = "shared-id", agent = AgentKind.AGY)
        val reply = AgentRunSnapshot(conversationId = active.id, agent = active.agent, phase = AgentRunPhase.GENERATING)
        val background = AgentRunSnapshot(conversationId = other.id, agent = other.agent, phase = AgentRunPhase.GENERATING)
        val snapshots = MutableStateFlow(fixtureRunDirectory(active to reply, other to background))
        val observed = mutableListOf<AgentRunSnapshot>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            observeFocusedChatRun(active, snapshots).collect { observed += it }
        }
        runCurrent()
        repeat(600) { i ->
            snapshots.value = fixtureRunDirectory(active to reply, other to background.copy(updatedAtMs = i + 1L))
            runCurrent()
        }
        assertEquals(listOf(reply), observed)

        val waiting = reply.copy(phase = AgentRunPhase.WAITING_INPUT)
        snapshots.value = fixtureRunDirectory(active to waiting, other to background)
        runCurrent()
        snapshots.value = SessionRunDirectory()
        runCurrent()
        assertEquals(listOf(reply, waiting, AgentRunSnapshot.IDLE), observed)
    }

    @Test fun firstPromptPromotionRetainsOnlyMatchingDraftAndTerminalReceipt() = runTest {
        val active = Conversation(
            id = "thread", agent = AgentKind.CODEX,
            firstPromptHandoff = FirstPromptHandoff("draft", "thread", "first"),
        )
        val draft = active.copy(id = "draft")
        val pending = AgentRunSnapshot(conversationId = draft.id, agent = draft.agent, phase = AgentRunPhase.WAITING_MODEL)
        val snapshots = MutableStateFlow(fixtureRunDirectory(draft to pending))
        val observed = mutableListOf<AgentRunSnapshot>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            observeFocusedChatRun(active, snapshots).collect { observed += it }
        }
        runCurrent()
        val promoted = pending.copy(conversationId = active.id)
        snapshots.value = fixtureRunDirectory(active to promoted)
        runCurrent()
        val failed = promoted.copy(phase = AgentRunPhase.FAILED)
        snapshots.value = fixtureRunDirectory(active to failed)
        runCurrent()
        assertEquals(listOf(promoted, failed), observed)
    }
}
