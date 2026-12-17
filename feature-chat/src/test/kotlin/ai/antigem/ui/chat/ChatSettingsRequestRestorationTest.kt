package ai.antigem.ui.chat

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import ai.antigem.ui.claude.ClaudeSettingsPage
import ai.antigem.ui.codex.CodexSettingsPage
import ai.antigem.ui.dsh.DshSettingsPage
import ai.antigem.ui.opencode.OpenCodeSettingsPage
import ai.antigem.ui.settings.SettingsSection
import androidx.compose.runtime.saveable.SaverScope
import org.junit.Assert.*
import org.junit.Test

class ChatSettingsRequestRestorationTest {
    private fun roundTrip(request: ChatSettingsRequest?, resolve: (String) -> Conversation? = { null }): ChatSettingsRequest? {
        val saver = chatSettingsRequestSaver(resolve)
        val saved = with(saver) { SaverScope { it is String || it is Boolean || it is ArrayList<*> }.save(request) }
        return saved?.let(saver::restore)
    }

    @Test fun generalSettingsRestoresAcrossRepeatedRecreationsButDismissedSettingsStayClosed() {
        val opened = ChatSettingsRequest()
        assertEquals(opened, roundTrip(roundTrip(opened)))
        assertNull(roundTrip(null))
    }

    @Test fun directEntryRestoresTheSamePageAndScopedDestinations() {
        val claude = Conversation(id = "claude-thread", agent = AgentKind.CLAUDE)
        val openCode = Conversation(id = "open-code-thread", agent = AgentKind.OPENCODE)
        val threads = mapOf(claude.id to claude, openCode.id to openCode)
        val opened = ChatSettingsRequest(
            section = SettingsSection.APPEARANCE, agyUseAcp = false, agyConfigRuntimeId = "runtime",
            agyConfigWorkspace = "/workspace", claudePage = ClaudeSettingsPage.MCP,
            openCodePage = OpenCodeSettingsPage.MCP, codexPage = CodexSettingsPage.MCP, dshPage = DshSettingsPage.MCP,
            codexMcpThreadId = "codex-thread", claudeMcpConversation = claude,
            openCodeMcpConversation = openCode, returnToChat = true,
        )
        assertEquals(opened, roundTrip(opened, threads::get))
        assertNull(roundTrip(opened, resolve = { null }))
    }
}
