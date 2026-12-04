package ai.antigem.data.agent.claude

import ai.antigem.data.remote.dto.AskQuestionResponseItemDto
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ClaudeQuestionInputTest {
    private val input = Json.parseToJsonElement("""{"questions":[{"question":"Choose","options":[{"label":"A"}]},{"question":"Multiple","multiSelect":true,"options":[{"label":"B"}]},{"question":"Skip","options":[{"label":"C"}]}]}""").jsonObject

    @Test fun preservesNativeSelectionsNotesAndQuotedMultiSelect() {
        val responses = listOf(
            AskQuestionResponseItemDto("Choose", selectedOptionIds = listOf("1"), writeInResponse = "note"),
            AskQuestionResponseItemDto("Multiple", selectedOptionIds = listOf("1"), writeInResponse = "Redis, not Memcached"),
            AskQuestionResponseItemDto("Skip", skipped = true)
        )
        val result = checkNotNull(claudeQuestionInput(input, responses, true))
        assertEquals(Json.parseToJsonElement("""{"Choose":"A","Multiple":"B, \"Redis, not Memcached\""}"""), result["answers"])
        assertEquals(Json.parseToJsonElement("""{"Choose":{"notes":"note"},"Skip":{"unanswered":"skipped"}}"""), result["annotations"])
        assertNull(claudeQuestionInput(input, responses.dropLast(1), true))
    }

    @Test fun declineUsesEmptyAnswersAndCapabilityGatedAnnotations() {
        val result = checkNotNull(claudeQuestionInput(input, null, true))
        assertEquals(Json.parseToJsonElement("{}"), result["answers"])
        assertEquals(Json.parseToJsonElement("""{"Choose":{"unanswered":"dismissed"},"Multiple":{"unanswered":"dismissed"},"Skip":{"unanswered":"dismissed"}}"""), result["annotations"])
        assertNull(checkNotNull(claudeQuestionInput(input, null, false))["annotations"])
    }
}
