package ai.antigem.ui.chat

import ai.antigem.data.remote.SlashCommandItem
import ai.antigem.domain.model.AgentKind
import org.junit.Assert.*
import org.junit.Test

class SlashCommandPresentationTest {
    @Test fun searchMatchesLocalizedAndOriginalText() {
        val item = SlashCommandItem("compact", "/compact", "Summarize history", "command")
        val display = SlashCommandPresentation("压缩上下文", "释放上下文空间")
        for (query in listOf("compact", "/compact", "压缩", "释放", "summarize")) {
            assertTrue(query, display.matches(item, query))
        }
        assertFalse(display.matches(item, "重命名"))
        assertEquals("/compact", item.command)
    }

    @Test fun nativeDescriptionTakesPrecedenceOverLocalFallback() {
        val item = SlashCommandItem("compact", "/compact", "New native behavior", "command")
        assertEquals("New native behavior", slashDisplayDescription(item, "旧版说明"))
        assertEquals("旧版说明", slashDisplayDescription(item.copy(description = ""), "旧版说明"))
        assertEquals("New native behavior", slashDisplayDescription(item, ""))
    }

    @Test fun sameCommandUsesProviderSpecificMeaning() {
        val item = SlashCommandItem("agents", "/agents", "", "command")
        assertEquals("agents_codex", slashTextKey(AgentKind.CODEX, item))
        assertEquals("agents_claude", slashTextKey(AgentKind.CLAUDE, item))
        assertEquals("agents", slashTextKey(AgentKind.OPENCODE, item))
    }

    @Test fun customSkillsAndUnknownProvidersKeepTheirNativeText() {
        val item = SlashCommandItem("review", "/review", "User-defined workflow", "skill")
        assertNull(slashTextKey(AgentKind.CODEX, item))
        assertNull(slashTextKey(AgentKind.CODEX, item.copy(type = "custom")))
        assertNull(slashTextKey(AgentKind.CODEX, item.copy(type = "command", pluginName = "extension")))
        assertNull(slashTextKey(null, item.copy(type = "command")))
    }
}
