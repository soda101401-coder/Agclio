package com.agclio.data.appfunctions

import org.junit.Assert.*
import org.junit.Test

class AppFunctionMetadataParserTest {

    @Test
    fun validatesPackageAndFunctionIdStrictly() {
        assertTrue(AppFunctionMetadataParser.isValidPackageName("com.example.notes"))
        assertFalse(AppFunctionMetadataParser.isValidPackageName("com.example;rm -rf /"))
        assertFalse(AppFunctionMetadataParser.isValidPackageName("single"))

        assertTrue(AppFunctionMetadataParser.isValidFunctionId("com.example.notes/createNote"))
        assertTrue(AppFunctionMetadataParser.isValidFunctionId("notes.create_note-v1"))
        assertFalse(AppFunctionMetadataParser.isValidFunctionId("bad id with spaces"))
        assertFalse(AppFunctionMetadataParser.isValidFunctionId("bad;id"))
    }

    @Test
    fun parsesShellListOutputAndFiltersByQuery() {
        val sample = """
            package=com.example.notes functionId=com.example.notes/createNote enabled=true
            package=com.example.notes functionId=com.example.notes/deleteNote enabled=false
            package=com.example.clock functionId=com.example.clock/setAlarm enabled=true
        """.trimIndent()

        val parsed = AppFunctionMetadataParser.parseShellListOutput(sample)
        assertEquals(3, parsed.size)
        assertTrue(parsed[0].enabledByDefault)
        assertFalse(parsed[1].enabledByDefault)

        val formatted = AppFunctionMetadataParser.formatListJson(parsed, query = "alarm")
        assertEquals(1, formatted.getInt("count"))
        assertEquals(AppFunctionLimits.SOURCE_ROLE_METADATA, formatted.getString("source_role"))
    }

    @Test
    fun shellSingleQuoteEscapesEmbeddedQuotesSafely() {
        assertEquals("'hello'\"'\"'world'", AppFunctionMetadataParser.shellSingleQuote("hello'world"))
    }
}
