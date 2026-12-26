package ai.antigem.ui.chat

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
        val opened = ChatSettingsRequest(
            section = SettingsSection.APPEARANCE, agyUseAcp = false, agyConfigRuntimeId = "runtime",
            agyConfigWorkspace = "/workspace", claudePage = ClaudeSettingsPage.PERMISSIONS,
            openCodePage = OpenCodeSettingsPage.PROVIDERS, codexPage = CodexSettingsPage.ACCOUNT,
            dshPage = DshSettingsPage.ACCOUNT, returnToChat = true,
        )
        assertEquals(opened, roundTrip(opened))
    }
}
