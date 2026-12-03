package ai.antigem.domain.model

import exa.language_server_pb.AskQuestionEntry

/**
 * Constructs a [ChoiceQuestionnaire] directly from typed Wire Protobuf [AskQuestionEntry] objects.
 */
fun ChoiceQuestionnaire.Companion.fromProto(
    title: String,
    questions: List<AskQuestionEntry>,
    description: String? = null
): ChoiceQuestionnaire {
    return ChoiceQuestionnaire(
        title = title.ifBlank { "澄清与选项" },
        description = description,
        questions = questions.mapIndexed { idx, q ->
            ChoiceQuestion(
                id = (idx + 1).toString(),
                prompt = q.question,
                isMultiSelect = q.is_multi_select,
                options = q.options.mapIndexed { optIdx, opt ->
                    ChoiceOption(
                        id = opt.id.ifBlank { (optIdx + 1).toString() },
                        label = opt.text
                    )
                }
            )
        }
    )
}
