package ai.antigem.data.remote

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptExpansionTest {
    @After fun clear() { CustomSlashCommands.commands.clear() }

    @Test fun customCommandExpandsAndCollapsesBack() {
        CustomSlashCommands.save(CustomSlashCommand("review", expansion = "Review the diff carefully."))
        val sent = PromptExpansion.expand("/review then summarize")
        assertTrue(sent.contains("Review the diff carefully."))
        assertEquals("/review then summarize", PromptExpansion.collapse(sent))
    }

    @Test fun argumentsAreConsumedAndShownWithTheCommand() {
        CustomSlashCommands.save(CustomSlashCommand("fix", expansion = "Fix this bug: \$ARGUMENTS"))
        val sent = PromptExpansion.expand("please /fix the \"login\" <crash>")
        assertTrue(sent.contains("Fix this bug: the \"login\" <crash>"))
        assertEquals("please /fix the \"login\" <crash>", PromptExpansion.collapse(sent))
    }

    @Test fun unknownCommandsAndPathsAreLeftAlone() {
        CustomSlashCommands.save(CustomSlashCommand("usr", expansion = "x"))
        listOf("/compact", "see /usr/bin", "a/usr").forEach { assertEquals(it, PromptExpansion.expand(it)) }
    }
}
