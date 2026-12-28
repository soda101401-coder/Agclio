package com.agclio.ui.chat

import com.agclio.domain.model.Conversation
import com.agclio.ui.claude.ClaudeSettingsPage
import com.agclio.ui.codex.CodexSettingsPage
import com.agclio.ui.dsh.DshSettingsPage
import com.agclio.ui.opencode.OpenCodeSettingsPage
import com.agclio.ui.settings.SettingsSection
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
