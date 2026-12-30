package com.agclio.data.session

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CodexAsyncQuestionPresentationTest {
    private val key = SessionKey("default", ProviderId.CODEX, "conversation")
    private val answers = Json.parseToJsonElement("""
        [{"answer":"聊天里让 AI 剪视频，调用不了工具","question":"你遇到的是剪辑的哪一步用不了？","questionItemId":"[\"request_user_input_async\",\"call_91ed8b8613334ebeb98cae16b7eb320b\",0]"}]
    """.trimIndent()) as JsonArray
    private val protocol = "<send_user_message_question_reply>\n$answers\n</send_user_message_question_reply>"
    private val native = SessionMessage("answer", "user", protocol,
        meta = JsonObject(mapOf("codexAsyncQuestionAnswers" to answers)))
    private val display = "> 你遇到的是剪辑的哪一步用不了？\n\n聊天里让 AI 剪视频，调用不了工具"

    @Test fun fullAndIncrementalTranscriptShowAnswerAndRetainRawPayload() {
        val snapshot = SessionSnapshot(key, messages = listOf(native))
        for (rendered in listOf(snapshot.projectChatMessages(), SessionTranscriptProjection().project(snapshot))) {
            assertEquals(display, rendered.single().content)
            assertEquals(protocol, rendered.single().sentContent)
            assertEquals("answer", rendered.single().id)
        }
        assertEquals(display, native.toChatMessage("conversation").content)
        assertEquals(protocol, snapshot.messages.single().text)
    }

    @Test fun pastedTextAndForeignOrMalformedMetadataStayLiteral() {
        val pasted = native.copy(meta = JsonObject(emptyMap()))
        assertEquals(protocol, pasted.toChatMessage("conversation", provider = ProviderId.CODEX).content)
        assertNull(pasted.toChatMessage("conversation", provider = ProviderId.CODEX).sentContent)
        val manual = pasted.copy(text = "这是一个调试例子：\n$protocol")
        assertEquals(manual.text, manual.toChatMessage("conversation", provider = ProviderId.CODEX).content)
        assertEquals(protocol, native.toChatMessage("conversation", provider = ProviderId.CLAUDE).content)
        assertEquals(protocol, native.copy(role = "assistant").toChatMessage("conversation", provider = ProviderId.CODEX).content)
        val malformed = native.copy(meta = JsonObject(mapOf("codexAsyncQuestionAnswers" to
            JsonArray(answers + JsonObject(mapOf("answer" to JsonPrimitive("B")))))))
        assertEquals(protocol, malformed.toChatMessage("conversation", provider = ProviderId.CODEX).content)
    }

    @Test fun multipleAnswersKeepQuestionOrderAndLiteralCustomText() {
        val mixed = JsonArray(answers + JsonObject(mapOf(
            "questionItemId" to JsonPrimitive(""),
            "question" to JsonPrimitive("第二个问题"),
            "answer" to JsonPrimitive("自定义，保留\n\$value @tool"),
        )))
        val row = native.copy(meta = JsonObject(mapOf("codexAsyncQuestionAnswers" to mixed)))
        assertEquals("$display\n\n> 第二个问题\n\n自定义，保留\n\$value @tool",
            row.toChatMessage("conversation", provider = ProviderId.CODEX).content)
    }
}
