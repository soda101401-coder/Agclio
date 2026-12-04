package ai.antigem.data.agent.codex

import ai.antigem.data.remote.dto.AskQuestionResponseItemDto
import ai.antigem.domain.model.ChoiceQuestion
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CodexQuestionAnswersTest {
    @Test
    fun nativeNotesAndSkipAllUseOfficialWireFormat() {
        val questions = listOf(ChoiceQuestion(id = "a", prompt = "Choose"), ChoiceQuestion(id = "b", prompt = "Free"))
        val responses = listOf(
            AskQuestionResponseItemDto("Choose", selectedOptionIds = listOf("None of the above"), writeInResponse = "Another approach"),
            AskQuestionResponseItemDto("Free")
        )
        assertEquals(Json.parseToJsonElement("""{"a":{"answers":["None of the above","user_note: Another approach"]},"b":{"answers":[]}}"""),
            codexQuestionAnswers(questions, responses))
        assertEquals(Json.parseToJsonElement("{}"),
            codexQuestionAnswers(questions, responses.map { it.copy(skipped = true) }))
    }

    @Test
    fun duplicatePromptsKeepDistinctNativeIds() {
        val questions = listOf(
            ChoiceQuestion(id = "first", prompt = "Choose"),
            ChoiceQuestion(id = "second", prompt = "Choose"),
            ChoiceQuestion(id = "third", prompt = "Other")
        )
        val responses = listOf(
            AskQuestionResponseItemDto("Choose", selectedOptionIds = listOf("A")),
            AskQuestionResponseItemDto("Choose", selectedOptionIds = listOf("B")),
            AskQuestionResponseItemDto("Other", skipped = true)
        )
        assertEquals(
            Json.parseToJsonElement("""{"first":{"answers":["A"]},"second":{"answers":["B"]},"third":{"answers":[]}}"""),
            codexQuestionAnswers(questions, responses)
        )
        assertNull(codexQuestionAnswers(questions, responses.dropLast(1)))
    }
}
