package ai.antigem.data.remote.services

import ai.antigem.data.remote.SlashCommandsCache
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

    @Test fun compactWithNativeDefaultDoesNotRequireUserArgument() {
        val command = definition("compact", SlashCommandArgument(
            name = "message", required = true, default_value = "auto"
        ))
        assertEquals("[message]", SlashCommandsCache.mapDefinition(command)?.argumentHint)
        assertEquals(command.info, AgyChatService.nativeSlashItems("/compact", listOf(command), compactAction = true)
            .single().item?.slash_command?.info)
        val required = definition("compact", SlashCommandArgument(name = "message", required = true))
        assertEquals("<message>", SlashCommandsCache.mapDefinition(required)?.argumentHint)
        assertTrue(runCatching { AgyChatService.nativeSlashItems("/compact", listOf(required), compactAction = true) }.isFailure)
    }

    @Test fun compactNeverFallsBackToASameNamedSkillOnRefresh() {
        val skill = SlashCommandDefinition(info = SlashCommandInfo(
            name = "compact", type = SlashCommandType.SLASH_COMMAND_TYPE_SKILL
        ))
        assertEquals(skill.info, AgyChatService.nativeSlashItems("/compact", listOf(skill)).single().item?.slash_command?.info)
        assertTrue(runCatching { AgyChatService.nativeSlashItems("/compact", listOf(skill), compactAction = true) }.isFailure)
        val system = definition("compact")
        assertTrue(runCatching { AgyChatService.nativeSlashItems("/compact", listOf(skill, system), compactAction = true) }.isFailure)
        assertEquals(system.info, AgyChatService.nativeSlashItems("/compact", listOf(system), compactAction = true)
            .single().item?.slash_command?.info)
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
