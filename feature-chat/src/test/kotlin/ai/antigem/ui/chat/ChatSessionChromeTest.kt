package ai.antigem.ui.chat

import ai.antigem.data.session.PlanEntry
import ai.antigem.data.session.ProviderId
import ai.antigem.data.session.SessionCanonicalMeta
import ai.antigem.data.session.SessionPlan
import ai.antigem.data.session.SessionQueueEntry
import ai.antigem.domain.model.ExecutionState
import ai.antigem.data.session.RunPhase
import ai.antigem.data.session.RunState
import ai.antigem.data.session.SessionKey
import ai.antigem.data.session.SessionSnapshot
import ai.antigem.data.session.SessionSubagent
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
    fun replacementConversationDoesNotInheritVisibleChrome() {
        val chrome = snapshot(ProviderId.PASEO, """{"waitingOn":"check","backgroundWork":2,"lastSendDisposition":"queued"}""")
            .toChatSessionChrome()

        assertEquals("check", chrome.waitingOn)
        assertEquals(2, chrome.backgroundWorkCount)
        assertEquals("queued", chrome.sendDisposition)
        assertEquals(ChatSessionChrome(), chrome.forSession(SessionKey("profile", ProviderId.PASEO, "chat-b")))
        assertEquals(ChatSessionChrome(), chrome.forSession(SessionKey("other-profile", ProviderId.PASEO, "chat-a")))
        assertEquals(ChatSessionChrome(), chrome.forSession(SessionKey("profile", ProviderId.ACP, "chat-a")))
    }

    @Test
    fun onlyBoundProviderCanExposeItsNativeBanners() {
        val ext = """{"lastNotice":"notice","shellActive":true,"revertStaged":true,"quotaExhausted":true,"lastHookEvent":{"subtype":"hook_started","hookName":"pre-tool"},"mcpToolProgress":{"id":{"message":"downloading"}}}"""
        val openCode = snapshot(ProviderId.OPENCODE, ext).toChatSessionChrome()
        assertTrue(openCode.shellActive)
        assertTrue(openCode.revertStaged)
        assertTrue(openCode.quotaExhausted)
        assertNull(openCode.acpNotice)
        assertNull(openCode.claudeHook)
        assertNull(openCode.mcpProgress)
        assertFalse(snapshot(ProviderId.CLAUDE, ext).toChatSessionChrome().shellActive)
        assertEquals("pre-tool", snapshot(ProviderId.CLAUDE, ext).toChatSessionChrome().claudeHook)
        assertEquals("downloading", snapshot(ProviderId.CODEX, ext).toChatSessionChrome().mcpProgress)
    }

    @Test
    fun rustRunPhaseOwnsPromptSuggestionVisibility() {
        val ext = """{"lastNotice":"notice","promptSuggestions":["hello",{"prompt":"follow up"}]}"""
        val running = snapshot(ProviderId.ACP, ext, RunPhase.RUNNING).toChatSessionChrome()
        val waiting = snapshot(ProviderId.ACP, ext, RunPhase.WAITING_APPROVAL).toChatSessionChrome()
        val idle = snapshot(ProviderId.ACP, ext).toChatSessionChrome()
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
}
