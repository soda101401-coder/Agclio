package ai.antigem.data.remote.services

import exa.language_server_pb.SlashCommandArgument
import exa.language_server_pb.SlashCommandDefinition
import exa.language_server_pb.SlashCommandInfo
import exa.language_server_pb.SlashCommandType
import org.junit.Assert.*
import org.junit.Test

class AgyNativeSlashCommandTest {
    private fun definition(name: String, vararg arguments: SlashCommandArgument) =
        SlashCommandDefinition(
            info = SlashCommandInfo(name = name, type = SlashCommandType.SLASH_COMMAND_TYPE_SYSTEM),
            arguments = arguments.toList()
        )

    @Test fun compactUsesNativeScopeNotLiteralPrompt() {
        val command = definition("compact")
        val items = AgyChatService.nativeSlashItems("/compact", listOf(command))
        assertEquals(1, items.size)
        assertEquals(command.info, items.single().item?.slash_command?.info)
        assertEquals("", items.single().text)
    }

    @Test fun taskIsPassedAsNativeArgument() {
        val command = definition("goal", SlashCommandArgument(name = "objective", required = true))
        val scope = AgyChatService.nativeSlashItems("/goal finish the tests", listOf(command))
            .single().item?.slash_command
        assertEquals(mapOf("objective" to "finish the tests"), scope?.argument_values)
    }

    @Test fun unknownCommandAndMissingArgumentFailInsteadOfPromptingModel() {
        assertTrue(runCatching { AgyChatService.nativeSlashItems("/usage", emptyList()) }.isFailure)
        val command = definition("goal", SlashCommandArgument(name = "objective", required = true))
        assertTrue(runCatching { AgyChatService.nativeSlashItems("/goal", listOf(command)) }.isFailure)
    }

    @Test fun skillWithoutNamedArgumentsPreservesFollowingTask() {
        val skill = SlashCommandDefinition(info = SlashCommandInfo(
            name = "my-skill", type = SlashCommandType.SLASH_COMMAND_TYPE_SKILL,
            definition_path = "/home/user/skills/my-skill/SKILL.md"
        ))
        val items = AgyChatService.nativeSlashItems("/my-skill review this diff", listOf(skill))
        assertEquals(skill.info, items.first().item?.slash_command?.info)
        assertEquals("review this diff", items.last().text)
    }

    @Test fun ordinaryTextAndNestedAbsolutePathsStayText() {
        for (text in listOf("check /compact", "/home/user/project")) {
            val item = AgyChatService.nativeSlashItems(text, emptyList()).single()
            assertEquals(text, item.text)
            assertNull(item.item)
        }
    }
}
