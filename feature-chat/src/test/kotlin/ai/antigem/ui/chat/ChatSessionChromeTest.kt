package ai.antigem.ui.chat

import ai.antigem.data.session.ProviderId
import ai.antigem.data.session.RunPhase
import ai.antigem.data.session.RunState
import ai.antigem.data.session.SessionKey
import ai.antigem.data.session.SessionSnapshot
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
}
