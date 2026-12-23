package ai.antigem.data.agent.codex

import ai.antigem.data.agent.acp.AcpElicitationForm
import ai.antigem.data.agent.opencode.a
import ai.antigem.data.agent.opencode.o
import ai.antigem.data.agent.opencode.obj
import ai.antigem.data.agent.opencode.str
import ai.antigem.data.agent.safeTranscriptId
import ai.antigem.data.remote.dto.AskQuestionResponseItemDto
import ai.antigem.domain.model.ChoiceOption
import ai.antigem.domain.model.ChoiceQuestion
import ai.antigem.domain.model.ChoiceQuestionnaire
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Minimal Codex UI-facing helpers preserved after Rust session-runtime-v2 transcript cutover. */
object CodexTranscript {
    class Question(
        val key: String,
        val turnId: String?,
        val questions: List<JsonObject>,
        val isBlocking: Boolean = true,
    )

    fun questionToolId(key: String): String = "codexq_" + safeTranscriptId(key)

    /** `/bin/bash -lc "cmd"` → `cmd`. */
    fun unwrapShell(command: String): String {
        val m = Regex("^\\S*(?:ba|z)?sh\\s+-l?c\\s+(['\"])(.*)\\1\\s*$", RegexOption.DOT_MATCHES_ALL)
            .find(command.trim())
        return m?.groupValues?.get(2) ?: command
    }
}

/** Preserve exactly the CLI reply shape and the choices declared on that request. */
fun codexApprovalReply(request: CodexPending, allow: Boolean, forSession: Boolean = false): JsonObject? =
    when (request.method) {
        "item/tool/requestUserInput" -> null
        "item/permissions/requestApproval" -> buildJsonObject {
            put("permissions", if (allow) request.params.o("permissions") ?: JsonObject(emptyMap()) else JsonObject(emptyMap()))
            put("scope", if (allow && forSession) "session" else "turn")
        }
        "mcpServer/elicitation/request" -> if (allow) null else codexElicitationResponse(request.params, "decline", null)
        "applyPatchApproval", "execCommandApproval" -> codexApprovalDecision(
            request, JsonPrimitive(if (!allow) "denied" else if (forSession) "approved_for_session" else "approved")
        )
        else -> codexApprovalDecision(
            request, JsonPrimitive(if (!allow) "decline" else if (forSession) "acceptForSession" else "accept")
        )
    }

fun codexApprovalDecision(request: CodexPending, decision: JsonElement): JsonObject? {
    if (request.commandDecisions?.contains(decision) == false) return null
    return buildJsonObject { put("decision", decision) }
}

fun codexApprovalRuleReply(request: CodexPending): JsonObject? {
    val rule = request.params.a("proposedExecpolicyAmendment") ?: return null
    return codexApprovalDecision(request, buildJsonObject {
        put("acceptWithExecpolicyAmendment", buildJsonObject { put("execpolicy_amendment", rule) })
    })
}

/** The common questionnaire preserves Codex's native IDs and response order. */
fun codexQuestionAnswers(
    questions: List<ChoiceQuestion>,
    responses: List<AskQuestionResponseItemDto>,
): JsonObject? {
    if (questions.size != responses.size || questions.zip(responses).any { (q, r) -> q.prompt != r.question })
        return null
    return buildJsonObject {
        questions.zip(responses).forEach { (q, r) ->
            val values = if (r.skipped == true) emptyList() else
                r.selectedOptionIds.orEmpty() + listOfNotNull(
                    r.writeInResponse?.trim()?.takeIf { it.isNotBlank() }?.let { "user_note: $it" }
                )
            if (!responses.all { it.skipped == true })
                put(q.id, buildJsonObject { put("answers", JsonArray(values.map { JsonPrimitive(it) })) })
        }
    }
}

/** Standard MCP form mode uses the same flat typed schema as ACP. */
fun codexElicitationResponse(params: JsonObject, action: String, content: JsonObject?): JsonObject? {
    if (action !in setOf("accept", "decline", "cancel")) return null
    if (action == "accept" && (content == null || AcpElicitationForm.parse(params)?.accepts(content) != true)) return null
    return buildJsonObject {
        put("action", action)
        put("content", if (action == "accept") content ?: JsonNull else JsonNull)
        put("_meta", JsonNull)
    }
}

fun codexQuestionnaire(q: CodexTranscript.Question): ChoiceQuestionnaire? {
    val questions = q.questions.mapNotNull { o ->
        val qid = o.str("id") ?: return@mapNotNull null
        val opts = o.a("options").orEmpty().mapNotNull { it.obj() }
        ChoiceQuestion(
            id = qid,
            prompt = o.str("question") ?: o.str("header") ?: qid,
            description = o.str("header")?.takeIf { it != o.str("question") },
            options = opts.mapNotNull { op ->
                op.str("label")?.let { ChoiceOption(id = it, label = it, description = op.str("description")) }
            } + if (opts.isNotEmpty() && o["isOther"]?.toString() == "true" &&
                opts.none { it.str("label") == "None of the above" }
            ) listOf(ChoiceOption(id = "None of the above", label = "None of the above")) else emptyList(),
            allowCustomAnswer = opts.isEmpty(),
            allowEmpty = true,
            isSecret = o["isSecret"]?.toString() == "true",
            allowOptionNotes = true,
        )
    }
    if (questions.isEmpty()) return null
    return ChoiceQuestionnaire(
        title = "Codex 有问题要问",
        questions = questions,
        allowCustomNote = false,
        isBlocking = q.isBlocking,
        description = if (q.isBlocking) null else "非阻塞问答，Codex 可继续执行任务。",
    )
}
