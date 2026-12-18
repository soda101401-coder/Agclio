package ai.antigem.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Test

class McpCommandLineTest {
    @Test fun editingDoesNotChangeStoredArgv() {
        val values = listOf("", "plain", "two words", "tab\there", "O'Brien", "\"quoted\"", "a\\b", "  ", "中文", "'\"\\")
        for (first in values) for (second in values) {
            val original = listOf("node", first, second)
            assertEquals(original, splitMcpCommand(formatMcpCommand(original)))
        }
    }

    @Test fun preservesTypedEmptyValuesAndLiteralBackslashes() {
        assertEquals(listOf("tool", "", "joined words", "a\\b", ""),
            splitMcpCommand("tool '' join\"ed words\" a\\b \"\""))
        assertEquals(emptyList<String>(), splitMcpCommand("  "))
    }
}
