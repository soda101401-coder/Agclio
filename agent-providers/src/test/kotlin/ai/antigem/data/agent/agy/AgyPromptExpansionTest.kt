package ai.antigem.data.agent.agy

import ai.antigem.data.remote.CustomSlashCommand
import ai.antigem.data.remote.CustomSlashCommands
import ai.antigem.data.remote.PromptExpansion
import ai.antigem.data.remote.SlashCommandItem
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class AgyPromptExpansionTest {
    private val skill = SlashCommandItem("deploy", "/deploy", "", "skill", pluginName = "example")
    @After fun clear() { listOf("mine", "deploy", "ship", "pluginonly").forEach(CustomSlashCommands::delete) }

    @Test fun customPromptExpandsOnAgyWithoutReplacingNativeArguments() {
        CustomSlashCommands.save(CustomSlashCommand("mine", expansion = "Inspect \$ARGUMENTS"))
        CustomSlashCommands.save(CustomSlashCommand("deploy", expansion = "Wrong"))
        val sent = AgyPromptExpansion.expand("/mine workspace", listOf(skill))
        assertTrue(sent.contains("Inspect workspace"))
        assertEquals("/mine workspace", PromptExpansion.collapse(sent))
        assertEquals("/deploy /mine workspace", AgyPromptExpansion.expand("/deploy /mine workspace", listOf(skill)))
    }

    @Test fun hubUsesTheAdvertisedSkillAndKeepsLeadingSlash() {
        CustomSlashCommands.save(CustomSlashCommand("ship", expansion = "Inspect \$ARGUMENTS",
            pluginId = "example", skill = "deploy"))
        assertEquals("/deploy Inspect production", AgyPromptExpansion.expand("/ship production", listOf(skill)))
    }

    @Test fun acpChecksPluginOwnershipAgainstNativeInventory() {
        CustomSlashCommands.save(CustomSlashCommand("ship", pluginId = "example", skill = "deploy"))
        val acp = skill.copy(type = "command", pluginName = null)
        val plugin = AgyNativePlugin("example", null, true, null, mapOf("skills" to listOf("deploy")))
        assertTrue(AgyPromptExpansion.needsPluginInventory("/ship now", listOf(acp)))
        assertEquals("/deploy now", AgyPromptExpansion.expand("/ship now", listOf(acp), listOf(plugin)))
        assertTrue(runCatching { AgyPromptExpansion.expand("/ship now", listOf(acp), listOf(plugin.copy(enabled = false))) }.isFailure)
        assertTrue(runCatching { AgyPromptExpansion.expand("/ship now", listOf(acp),
            listOf(plugin, plugin.copy(name = "another"))) }.isFailure)
        assertTrue(runCatching { AgyPromptExpansion.expand("/ship now", emptyList(), listOf(plugin)) }.isFailure)
    }

    @Test fun pluginOnlyIsNotPretendedToBeAnExecutableCommand() {
        CustomSlashCommands.save(CustomSlashCommand("pluginonly", pluginId = "example"))
        assertTrue(runCatching { AgyPromptExpansion.expand("/pluginonly", listOf(skill)) }.isFailure)
    }
}
