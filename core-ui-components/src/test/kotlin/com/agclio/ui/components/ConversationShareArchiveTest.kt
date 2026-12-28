package com.agclio.ui.components

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationShareArchiveTest {
    private fun read(version: Int, vararg entries: String): SharedConversationData {
        val header = """{"format":"antigem_trajectory","version":$version,"conversation_id":"fixture","step_count":${entries.size}}"""
        return ConversationShareHelper.parseSharedConversation(
            (listOf(header) + entries).joinToString("\n").byteInputStream()
        )
    }

    @Test
    fun rejectsLegacyProtoOnlyFileInsteadOfReturningEmptySuccess() {
        // Old proto3 Step: type USER_INPUT(14), field 19 user_input.query = "hello".
        val error = runCatching {
            read(1, """{"type":"proto_step","index":0,"data":"CA6aAQcKBWhlbGxv"}""")
        }.exceptionOrNull()
        assertNotNull("valid legacy archive was silently imported as empty", error)
        assertTrue(error is UnsupportedLegacyConversationArchiveException)
    }

    @Test
    fun readsPreviouslyExportedPlainMessages() {
        val result = read(1, """{"type":"chat_message","id":"m1","role":"USER","content":"hello","createdAt":1}""")
        assertEquals("hello", result.messages.single().content)
        assertEquals("fixture", result.messages.single().conversationId)
    }

    @Test
    fun readsAlreadyExportedJsonStepsAndNewVersion() {
        val entry = JSONObject().put("type", "step_json").put("index", 0)
            .put("data", """{"type":14,"userInput":{"query":"hello"}}""").toString()
        for (version in listOf(1, 2)) {
            val result = read(version, entry)
            assertEquals("hello", result.messages.single().content)
            assertEquals(1, result.rawStepCount)
        }
    }

    @Test
    fun usesPortableMessageRecordsIfLegacyFileIncludesThem() {
        val result = read(1,
            """{"type":"proto_step","index":0,"data":"CA6aAQcKBWhlbGxv"}""",
            """{"type":"chat_message","role":"USER","content":"hello"}"""
        )
        assertEquals("hello", result.messages.single().content)
    }

    @Test
    fun jsonStepExportUsesNewVersionAndRoundTrips() {
        val raw = """{"type":14,"userInput":{"query":"hello"}}"""
        val export = ConversationShareHelper.generateAntigemJsonl("Title", "fixture", listOf(raw), emptyList())
        assertEquals(2, JSONObject(export.lineSequence().first()).getInt("version"))
        assertEquals("hello", ConversationShareHelper.parseSharedConversation(export.byteInputStream()).messages.single().content)
    }
}
