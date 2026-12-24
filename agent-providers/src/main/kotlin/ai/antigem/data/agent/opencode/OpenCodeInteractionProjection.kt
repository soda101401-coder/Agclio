package ai.antigem.data.agent.opencode

import ai.antigem.data.session.ApprovalItem
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.Conversation
import ai.antigem.data.remote.dto.AskQuestionResponseItemDto
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Child interaction rows are a read-only projection of the Rust session directory. */
internal fun List<Conversation>.openCodeChildInteractions(): List<OpenCodeSessionFacade.ChildInteraction> =
    mapNotNull { child ->
        val parentId = child.parentConversationId?.takeIf { it.isNotBlank() && it != child.id }
            ?: return@mapNotNull null
        if (child.agent != AgentKind.OPENCODE || child.paseo || child.acpProvider != null || child.isCloud ||
            child.readOnly || child.archived || child.hideFromConversationList) return@mapNotNull null
        val waitingInput = child.runPhase == AgentRunPhase.WAITING_INPUT
        // Rust's generic session summary may only report waitingApproval; the exact
        // permission/form/question remains in the session's native approval payload.
        val waitingApproval = !waitingInput && (child.runPhase == AgentRunPhase.WAITING_APPROVAL ||
            child.awaitingApproval || child.waitingStepCount > 0)
        if (!waitingInput && !waitingApproval) return@mapNotNull null
        OpenCodeSessionFacade.ChildInteraction(parentId, child.id, child.title, waitingApproval, waitingInput)
    }

internal fun ApprovalItem.openCodePermission(sessionId: String): OpenCodeTranscript.Permission? {
    if (kind != "permission.asked" && kind != "permission.updated") return null
    val obj = payload.obj() ?: return null
    if ((obj.str("sessionID") ?: obj.str("sessionId"))?.let { it != sessionId } == true) return null
    val tool = obj.o("tool")
    return OpenCodeTranscript.Permission(
        requestId, sessionId, obj.str("permission") ?: obj.str("action") ?: title,
        (obj.a("patterns") ?: obj.a("resources")).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content },
        (obj.a("always") ?: obj.a("save")).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content },
        tool.str("callID") ?: tool.str("id") ?: obj.str("toolCallId"),
        tool.str("messageID") ?: obj.str("messageId"),
        obj.o("metadata") ?: obj,
    )
}

internal fun ApprovalItem.openCodeForm(sessionId: String): OpenCodeTranscript.Form? {
    if (kind != "form.created" && kind != "question.asked") return null
    val obj = payload.obj() ?: return null
    if ((obj.str("sessionID") ?: obj.str("sessionId"))?.let { it != sessionId } == true) return null
    val fields = if (kind == "form.created") obj.a("fields").orEmpty().mapNotNull { it.obj() }
    else obj.a("questions").orEmpty().mapIndexedNotNull { index, element ->
        val question = element.obj() ?: return@mapIndexedNotNull null
        val prompt = question.str("question") ?: return@mapIndexedNotNull null
        buildJsonObject {
            put("key", index.toString())
            put("title", prompt)
            put("type", if (question.bool("multiple") == true) "multiselect" else "string")
            put("custom", question.bool("custom") != false)
            put("options", JsonArray(question.a("options").orEmpty().mapNotNull { option ->
                val value = option.obj().str("label") ?: return@mapNotNull null
                buildJsonObject {
                    put("value", value)
                    put("label", value)
                    option.obj().str("description")?.let { put("description", it) }
                }
            }))
        }
    }
    return OpenCodeTranscript.Form(requestId, sessionId, obj.str("title") ?: title, fields, obj.o("metadata") ?: obj)
}

internal fun ApprovalItem.openCodeFormReply(form: OpenCodeTranscript.Form, answer: JsonObject?): JsonObject? {
    if (answer == null) return null
    if (kind == "form.created") return buildJsonObject { put("answer", answer) }
    return buildJsonObject {
        put("answers", JsonArray(form.fields.map { field ->
            when (val selected = field.str("key")?.let { answer[it] }) {
                is JsonArray -> selected
                is JsonPrimitive -> JsonArray(listOf(selected))
                else -> JsonArray(emptyList())
            }
        }))
    }
}

internal fun OpenCodeTranscript.Form.openCodeAnswer(responses: List<AskQuestionResponseItemDto>): JsonObject? {
    if (fields.size != responses.size) return null
    val fieldsByKey = fields.zip(responses).map { (field, response) ->
        val key = field.str("key") ?: return null
        if (field.str("title") != response.question) return null
        val values = (response.selectedOptionIds.orEmpty() +
            listOfNotNull(response.writeInResponse?.trim()?.takeIf { it.isNotEmpty() })).distinct()
        val wire: JsonElement? = if (response.skipped == true || values.isEmpty()) null else when (field.str("type")) {
            "multiselect" -> JsonArray(values.map { JsonPrimitive(it) })
            "boolean" -> values.singleOrNull()?.toBooleanStrictOrNull()?.let { JsonPrimitive(it) } ?: return null
            "integer" -> values.singleOrNull()?.toLongOrNull()?.let { JsonPrimitive(it) } ?: return null
            "number" -> values.singleOrNull()?.toDoubleOrNull()?.takeIf { it.isFinite() }?.let { JsonPrimitive(it) } ?: return null
            else -> values.singleOrNull()?.let { JsonPrimitive(it) } ?: return null
        }
        wire?.let { key to it }
    }
    return JsonObject(fieldsByKey.filterNotNull().toMap())
}
