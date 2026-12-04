package ai.antigem.data.agent.paseo

import ai.antigem.domain.model.ChoiceOption
import ai.antigem.domain.model.ChoiceQuestion
import ai.antigem.domain.model.ChoiceQuestionnaire
import org.json.JSONObject

/** Paseo v0.19.1 question-form-card-core contract: original input plus answers keyed by header. */
class PaseoQuestionForm private constructor(
    val questionnaire: ChoiceQuestionnaire,
    val dismissLabel: String?,
    private val input: JSONObject,
) {
    fun answerResponse(answers: Map<String, List<String>>): JSONObject? {
        val questions = questionnaire.questions
        if (answers.keys != questions.map { it.id }.toSet()) return null
        val native = JSONObject()
        for (q in questions) {
            val values = answers.getValue(q.id)
            if ((values.isEmpty() && !q.allowEmpty) || (!q.isMultiSelect && values.size > 1) ||
                values.any { it.isBlank() || (!q.allowCustomAnswer && q.options.none { opt -> opt.id == it }) }) return null
            // The official client omits empty optional choices; free-text fields send an empty string.
            if (values.isNotEmpty() || q.options.isEmpty()) native.put(q.id, values.joinToString(", "))
        }
        return JSONObject().put("behavior", "allow")
            .put("updatedInput", JSONObject(input.toString()).put("answers", native))
    }

    fun dismissResponse(): JSONObject =
        if (questionnaire.questions.all { it.allowEmpty && it.options.isEmpty() })
            checkNotNull(answerResponse(questionnaire.questions.associate { it.id to emptyList<String>() }))
        else JSONObject().put("behavior", "deny").put("message", "Dismissed by user")

    companion object {
        fun parse(request: JSONObject): PaseoQuestionForm? {
            if (request.optString("kind") != "question") return null
            val input = request.optJSONObject("input") ?: return null
            val raw = input.optJSONArray("questions") ?: return null
            if (raw.length() == 0) return null
            var dismissLabel: String? = null
            val questions = (0 until raw.length()).map { index ->
                val q = raw.optJSONObject(index) ?: return null
                val header = (q.opt("header") as? String)?.takeIf { it.isNotBlank() } ?: return null
                val prompt = q.opt("question") as? String ?: return null
                val choices = q.optJSONArray("options") ?: return null
                val options = (0 until choices.length()).map { i ->
                    val option = choices.optJSONObject(i) ?: return null
                    val label = option.opt("label") as? String ?: return null
                    ChoiceOption(id = label, label = label, description = option.opt("description") as? String)
                }
                if (options.map { it.id }.distinct().size != options.size) return null
                if (dismissLabel == null) dismissLabel = q.opt("dismissLabel") as? String
                ChoiceQuestion(
                    id = header,
                    prompt = prompt,
                    description = header.takeIf { it != prompt },
                    isMultiSelect = q.opt("multiSelect") == true,
                    options = options,
                    allowCustomAnswer = options.isEmpty() || q.opt("allowOther") == true || q.opt("isOther") == true,
                    allowEmpty = (options.isEmpty() || q.opt("allowOther") == true || q.opt("isOther") == true) &&
                        q.opt("allowEmpty") == true,
                )
            }
            if (questions.map { it.id }.distinct().size != questions.size) return null
            return PaseoQuestionForm(
                ChoiceQuestionnaire(title = request.optString("title").ifBlank { "Paseo 问答" },
                    description = request.opt("description") as? String,
                    questions = questions, allowCustomNote = false),
                dismissLabel, input,
            )
        }
    }
}
