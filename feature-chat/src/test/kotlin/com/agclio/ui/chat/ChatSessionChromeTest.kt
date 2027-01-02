package com.agclio.ui.chat

import com.agclio.data.session.CanonicalChatChrome
import com.agclio.data.session.CanonicalMcpToolProgress
import com.agclio.data.session.SessionProviderPresentation
import com.agclio.data.session.PlanEntry
import com.agclio.data.session.ProviderId
import com.agclio.data.session.SessionCanonicalMeta
import com.agclio.data.session.SessionPlan
import com.agclio.data.session.SessionQueueEntry
import com.agclio.domain.model.ExecutionState
import com.agclio.data.session.RunPhase
import com.agclio.data.session.RunState
import com.agclio.data.session.SessionKey
import com.agclio.data.session.SessionSnapshot
import com.agclio.data.session.SessionSubagent
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatSessionChromeTest {
    private fun snapshot(provider: ProviderId, ext: String, phase: RunPhase = RunPhase.IDLE) =
        SessionSnapshot(
            key = SessionKey("profile", provider, "chat-a"),
            runState = RunState(phase),
            nativeExt = Json.parseToJsonElement(ext),
        )

    @Test
    fun currentNativeSubagentsFilterOnlyVisibleTurnAndLiveChildren() {
        val old = snapshot(ProviderId.CODEX, "{}")
        val current = old.copy(
            runState = RunState(RunPhase.RUNNING, activeTurnId = "current"),
            canonicalMeta = old.canonicalMeta.copy(subagentProjectionComplete = true),
            subagents = listOf(
                com.agclio.data.session.SessionSubagent("old", status = "failed", turnId = "old"),
                com.agclio.data.session.SessionSubagent("this", status = "completed", turnId = "current"),
                com.agclio.data.session.SessionSubagent("live", status = "running", turnId = "old"),
            ),
        )
        val chrome = current.toChatSessionChrome()
        assertTrue(chrome.hasCanonicalSubagents)
        assertEquals(listOf("this", "live"), chrome.canonicalSubagents.map { it.nativeEventId })
        assertEquals(setOf("old", "this", "live"), chrome.canonicalSubagentIds)
        assertTrue(current.copy(subagents = emptyList()).toChatSessionChrome().hasCanonicalSubagents)
    }

    @Test
    fun currentEmptyPlanIsAuthoritativeBeforeAnyPlanWasEverSeen() {
        val old = snapshot(ProviderId.DSH, "{}")
        assertFalse(old.toChatSessionChrome().hasCanonicalPlan)
        val current = old.copy(canonicalMeta = old.canonicalMeta.copy(planProjectionComplete = true))
        val chrome = current.toChatSessionChrome()
        assertTrue(chrome.hasCanonicalPlan)
        assertNull(chrome.canonicalPlan)
        assertTrue(chrome.nextProjection(current.copy(bridgeEpoch = 42L)).hasCanonicalPlan)
    }

    @Test
    fun replacementConversationDoesNotInheritVisibleChrome() {
        val chrome = snapshot(ProviderId.ACP, "{}")
            .copy(
                canonicalMeta = SessionCanonicalMeta(
                    providerPresentation = SessionProviderPresentation(sessionNotice = "native notice"),
                ),
            )
            .toChatSessionChrome()

        assertEquals("native notice", chrome.acpNotice)
        assertEquals(ChatSessionChrome(), chrome.forSession(SessionKey("profile", ProviderId.ACP, "chat-b")))
        assertEquals(ChatSessionChrome(), chrome.forSession(SessionKey("other-profile", ProviderId.ACP, "chat-a")))
        assertEquals(ChatSessionChrome(), chrome.forSession(SessionKey("profile", ProviderId.CODEX, "chat-a")))
    }

    @Test
    fun onlyBoundProviderCanExposeItsNativeBanners() {
        val meta = SessionCanonicalMeta(
            providerPresentation = SessionProviderPresentation(
                sessionNotice = "notice",
                shellActive = true,
                revertStaged = true,
                quotaExhausted = true,
                activeHookNotice = "pre-tool",
            ),
            mcpToolProgress = listOf(CanonicalMcpToolProgress(itemId = "id", message = "downloading")),
        )
        val openCode = snapshot(ProviderId.OPENCODE, "{}").copy(canonicalMeta = meta).toChatSessionChrome()
        assertTrue(openCode.shellActive)
        assertTrue(openCode.revertStaged)
        assertTrue(openCode.quotaExhausted)
        assertNull(openCode.acpNotice)
        assertNull(openCode.claudeHook)
        assertNull(openCode.mcpProgress)
        assertFalse(snapshot(ProviderId.CLAUDE, "{}").copy(canonicalMeta = meta).toChatSessionChrome().shellActive)
        assertEquals("pre-tool", snapshot(ProviderId.CLAUDE, "{}").copy(canonicalMeta = meta).toChatSessionChrome().claudeHook)
        assertEquals("downloading", snapshot(ProviderId.CODEX, "{}").copy(canonicalMeta = meta).toChatSessionChrome().mcpProgress)
    }

    @Test
    fun rustRunPhaseOwnsPromptSuggestionVisibility() {
        val meta = SessionCanonicalMeta(
            providerPresentation = SessionProviderPresentation(
                sessionNotice = "notice",
                promptSuggestions = listOf("hello", "follow up"),
            ),
        )
        val running = snapshot(ProviderId.ACP, "{}", RunPhase.RUNNING).copy(canonicalMeta = meta).toChatSessionChrome()
        val waiting = snapshot(ProviderId.ACP, "{}", RunPhase.WAITING_APPROVAL).copy(canonicalMeta = meta).toChatSessionChrome()
        val idle = snapshot(ProviderId.ACP, "{}").copy(canonicalMeta = meta).toChatSessionChrome()
        assertTrue(running.promptSuggestions.isEmpty())
        assertTrue(waiting.promptSuggestions.isEmpty())
        assertEquals(listOf("hello", "follow up"), idle.promptSuggestions)
        assertEquals("notice", idle.acpNotice)
        assertEquals(ChatSessionChrome(), (null as SessionSnapshot?).toChatSessionChrome())
    }

    @Test
    fun queueDetailsAndCountUseTheSameRustProjection() {
        val base = snapshot(ProviderId.DSH, "{}")
        val countOnly = base.copy(canonicalMeta = SessionCanonicalMeta(queuedCount = 3)).toChatSessionChrome()
        assertEquals(3, countOnly.queuedCount)
        assertTrue(countOnly.queuedMessages.isEmpty())

        val first = SessionQueueEntry("q1", "Actual queued text", canDelete = true)
        val complete = base.copy(canonicalMeta = SessionCanonicalMeta(
            queuedCount = 3, queuedItems = listOf(first), queueDetailsComplete = true,
        )).toChatSessionChrome()
        assertEquals(1, complete.queuedCount)
        assertEquals("Actual queued text", complete.queuedMessages.single().text)
        assertTrue(complete.queuedMessages.single().canDelete)
        val nextProfile = complete.forSession(base.key.copy(profile = "other"))
        assertEquals(0, nextProfile.queuedCount)
        assertTrue(nextProfile.queuedMessages.isEmpty())
    }

    @Test
    fun typedPlanWinsForCurrentTurnAndExplicitEmptyDoesNotReviveOldPlan() {
        val base = snapshot(ProviderId.CODEX, "{}", RunPhase.RUNNING)
        val oldPlan = SessionPlan("old-turn", entries = listOf(PlanEntry("Finished", "completed")))
        val current = SessionPlan("new-turn", entries = listOf(PlanEntry("Working", "in_progress")))
        val updated = base.copy(runState = base.runState.copy(activeTurnId = current.planId), plans = listOf(current, oldPlan))
        val visible = updated.toChatSessionChrome()
        assertTrue(visible.hasCanonicalPlan)
        assertEquals("Working", visible.canonicalPlan?.steps?.single()?.text)
        assertEquals(ExecutionState.RUNNING, visible.canonicalPlan?.status)
        assertFalse(visible.forSession(base.key.copy(conversationId = "other")).hasCanonicalPlan)
        val cleared = updated.copy(plans = listOf(current.copy(entries = emptyList()), oldPlan)).toChatSessionChrome()
        assertTrue(cleared.hasCanonicalPlan)
        assertNull(cleared.canonicalPlan)
        val removed = visible.nextProjection(updated.copy(plans = emptyList()))
        assertTrue(removed.hasCanonicalPlan)
        assertNull(removed.canonicalPlan)
        assertFalse(removed.nextProjection(null).hasCanonicalPlan)
        assertFalse(removed.nextProjection(updated.copy(bridgeEpoch = 42L, plans = emptyList())).hasCanonicalPlan)
    }

    @Test
    fun projectsCanonicalRustSubagentsDirectlyIntoChrome() {
        val snap = snapshot(ProviderId.CODEX, "{}").copy(
            subagents = listOf(
                SessionSubagent(
                    subagentId = "thr-child-7",
                    childSessionId = "thr-child-7",
                    role = "Explorer",
                    agentType = "explorer",
                    status = "running",
                    taskPrompt = "Audit store.rs",
                    updatedAtMs = 900L,
                    canCancel = true,
                )
            )
        )
        val chrome = snap.toChatSessionChrome()
        assertEquals(1, chrome.canonicalSubagents.size)
        assertEquals("thr-child-7", chrome.canonicalSubagents[0].childConversationId)
        assertEquals("Explorer", chrome.canonicalSubagents[0].role)
        assertEquals(ExecutionState.RUNNING, chrome.canonicalSubagents[0].status)
    }

    @Test
    fun canonicalChatChromeOverridesLegacyNativeExtForDshResumeAndAgyQueue() {
        val dsh = snapshot(ProviderId.DSH, """{"dshQueue":[{"id":"q1","placement":"queued"}]}""").copy(
            canonicalMeta = SessionCanonicalMeta(chatChrome = CanonicalChatChrome(canResumeDshQueue = false)),
        )
        assertFalse(dsh.toChatSessionChrome().canResumeDshQueue)

        val agy = snapshot(ProviderId.AGY, """{"agyQueueObservedEpoch":1}""").copy(
            bridgeEpoch = 1L,
            canonicalMeta = SessionCanonicalMeta(
                chatChrome = CanonicalChatChrome(agyQueuedClientIds = listOf("cid-1")),
            ),
        )
        assertEquals(setOf("cid-1"), agy.nativeQueuePresentation()?.clientIds)

        val agyEpochMismatch = agy.copy(
            canonicalMeta = SessionCanonicalMeta(
                chatChrome = CanonicalChatChrome(agyQueuedClientIds = null),
            ),
        )
        assertNull(agyEpochMismatch.nativeQueuePresentation())
    }
}
