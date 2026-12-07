package ai.antigem.data.agent.codex

import ai.antigem.data.remote.CustomSlashCommand
import ai.antigem.data.remote.SlashCommandItem
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CodexExtensionSelectionTest {
    @Test fun selectedPluginCarriesNativeIdentity() {
        val item = SlashCommandItem("greet", "/plugin:greet@market", "", "plugin",
            path = "plugin://greet@market", argumentHint = "Say hello")
        val text = requireNotNull(CodexExtensionSelection.selection(item))
        assertTrue(text.endsWith("Say hello"))
        val input = CodexExtensionSelection.inputs(text).single()
        assertEquals(JsonPrimitive("mention"), input["type"])
        assertEquals(JsonPrimitive("plugin://greet@market"), input["path"])
    }

    @Test fun duplicateSkillNamesKeepTheirExactPath() {
        val first = SlashCommandItem("greet", "/greet", "", path = "/one/SKILL.md")
        val second = first.copy(path = "/two/SKILL.md")
        val text = requireNotNull(CodexExtensionSelection.selection(first)) + " " +
            requireNotNull(CodexExtensionSelection.selection(second))
        assertEquals(listOf(JsonPrimitive("/one/SKILL.md"), JsonPrimitive("/two/SKILL.md")),
            CodexExtensionSelection.inputs(text).map { it["path"] })
    }

    @Test fun legacyBindingIsNotSilentlyMapped() {
        assertTrue(runCatching {
            CodexExtensionSelection.promptBinding(CustomSlashCommand("test", pluginId = "legacy"), emptyList())
        }.isFailure)
        val text = CodexExtensionSelection.promptBinding(
            CustomSlashCommand("test", pluginId = "greet@market", skill = "/one/SKILL.md"), emptyList())
        assertEquals(2, CodexExtensionSelection.inputs(text).size)
    }
}
