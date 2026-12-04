package ai.antigem.domain.model

import kotlinx.serialization.Serializable
import java.util.UUID

@Serializable
data class ChoiceOption(
    val id: String = UUID.randomUUID().toString(),
    val label: String,
    val description: String? = null,
    val icon: String? = null,
    val isCustomInput: Boolean = false,
    val nestedQuestions: List<ChoiceQuestion> = emptyList()
)

@Serializable
data class ChoiceQuestion(
    val id: String = UUID.randomUUID().toString(),
    val prompt: String,
    val description: String? = null,
    val isMultiSelect: Boolean = false,
    val options: List<ChoiceOption> = emptyList(),
    val allowCustomAnswer: Boolean = true,
    val allowEmpty: Boolean = false,
    val isSecret: Boolean = false,
    val allowOptionNotes: Boolean = false
)

@Serializable
data class ChoiceQuestionnaire(
    val title: String = "澄清与选项",
    val description: String? = null,
    val questions: List<ChoiceQuestion> = emptyList(),
    val allowCustomNote: Boolean = true,
    val isBlocking: Boolean = true
) {
    companion object
}
