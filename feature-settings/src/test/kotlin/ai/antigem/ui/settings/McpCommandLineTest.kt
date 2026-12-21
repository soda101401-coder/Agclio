package ai.antigem.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

    @Test fun mcpFieldsKeepDelimitersInsideValuesAndAllowEmptyValues() {
        assertEquals(mapOf("X-Address" to "https://example.org:8080/mcp", "X-Empty" to ""),
            parseMcpFieldLines("  X-Address: https://example.org:8080/mcp\r\n\t\r\nX-Empty: ", ':'))
        assertEquals(mapOf("ARG" to "a=b=c", "UNICODE" to "你好", "EMPTY" to ""),
            parseMcpFieldLines("ARG=a=b=c\nUNICODE=你好\nEMPTY=", '='))
    }

    @Test fun blankMcpFieldsStillClearTheMap() {
        assertEquals(emptyMap<String, String>(), parseMcpFieldLines(" \t\n\r\n", ':'))
        assertEquals(emptyMap<String, String>(), parseMcpFieldLines("", '='))
    }

    @Test fun malformedMcpFieldsRejectTheWholeEdit() {
        assertNull(parseMcpFieldLines("Authorization Bearer sample", ':'))
        assertNull(parseMcpFieldLines("X-Valid: value\nAuthorization Bearer sample", ':'))
        assertNull(parseMcpFieldLines(": missing name", ':'))
        assertNull(parseMcpFieldLines("  : missing name", ':'))
        assertNull(parseMcpFieldLines("ARG value\nMODE=prod", '='))
        assertNull(parseMcpFieldLines("\t=value", '='))
    }
}
