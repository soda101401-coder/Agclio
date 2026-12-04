package ai.antigem.data.agent.codex

import ai.antigem.data.remote.dto.AskQuestionResponseItemDto
import ai.antigem.domain.model.ChoiceQuestion
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CodexQuestionAnswersTest {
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
            Json.parseToJsonElement("""{"first":{"answers":["A"]},"second":{"answers":["B"]}}"""),
            codexQuestionAnswers(questions, responses)
        )
        assertNull(codexQuestionAnswers(questions, responses.dropLast(1)))
    }
}
