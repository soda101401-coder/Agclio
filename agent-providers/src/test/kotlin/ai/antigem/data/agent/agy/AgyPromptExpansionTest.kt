package ai.antigem.data.agent.agy

import ai.antigem.data.remote.CustomSlashCommand
import ai.antigem.data.remote.PromptExpansion
import ai.antigem.data.remote.SlashCommandItem
import org.junit.Assert.*
import org.junit.Test

class AgyPromptExpansionTest {
    private val catalogue = mutableListOf<CustomSlashCommand>()
    private fun expand(text: String, commands: List<SlashCommandItem>, plugins: List<AgyNativePlugin>? = null) =
        AgyPromptExpansion.expand(text, commands, plugins, findCommand = { name ->
            catalogue.firstOrNull { it.name.equals(name, true) }
        })

    private val skill = SlashCommandItem("deploy", "/deploy", "", "skill", pluginName = "example")

    @Test fun customPromptExpandsOnAgyWithoutReplacingNativeArguments() {
        catalogue.add(CustomSlashCommand("mine", expansion = "Inspect \$ARGUMENTS"))
        catalogue.add(CustomSlashCommand("deploy", expansion = "Wrong"))
        val sent = expand("/mine workspace", listOf(skill))
        assertTrue(sent.contains("Inspect workspace"))
        assertEquals("/mine workspace", PromptExpansion.collapse(sent))
        assertEquals("/deploy /mine workspace", expand("/deploy /mine workspace", listOf(skill)))
    }

    @Test fun hubUsesTheAdvertisedSkillAndKeepsLeadingSlash() {
        catalogue.add(CustomSlashCommand("ship", expansion = "Inspect \$ARGUMENTS",
            pluginId = "example", skill = "deploy"))
        assertEquals("/deploy Inspect production", expand("/ship production", listOf(skill)))
    }

    @Test fun acpChecksPluginOwnershipAgainstNativeInventory() {
        catalogue.add(CustomSlashCommand("ship", pluginId = "example", skill = "deploy"))
        val acp = skill.copy(type = "command", pluginName = null)
        val plugin = AgyNativePlugin("example", null, true, null, mapOf("skills" to listOf("deploy")))
        assertEquals("/deploy now", expand("/ship now", listOf(acp), listOf(plugin)))
        assertTrue(runCatching { expand("/ship now", listOf(acp), listOf(plugin.copy(enabled = false))) }.isFailure)
        assertTrue(runCatching { expand("/ship now", listOf(acp),
            listOf(plugin, plugin.copy(name = "another"))) }.isFailure)
        assertTrue(runCatching { expand("/ship now", emptyList(), listOf(plugin)) }.isFailure)
    }

    @Test fun pluginOnlyIsNotPretendedToBeAnExecutableCommand() {
        catalogue.add(CustomSlashCommand("pluginonly", pluginId = "example"))
        assertTrue(runCatching { expand("/pluginonly", listOf(skill)) }.isFailure)
    }
}
