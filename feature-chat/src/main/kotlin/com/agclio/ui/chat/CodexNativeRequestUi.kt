package com.agclio.ui.chat

import com.agclio.data.agent.AgentBackendRegistry
import com.agclio.data.agent.codex.CodexPending
import com.agclio.data.agent.codex.CodexTranscript
import com.agclio.data.agent.codex.codexQuestionAnswers
import com.agclio.data.agent.codex.codexQuestionnaire
import com.agclio.data.agent.opencode.a
import com.agclio.data.agent.opencode.obj
import com.agclio.data.agent.opencode.str
import com.agclio.data.remote.dto.AskQuestionResponseItemDto
import com.agclio.data.session.ApprovalItem
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.Conversation
import com.agclio.domain.model.ToolCall
import com.agclio.domain.model.ToolType
import com.agclio.ui.agents.PendingQuestion
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal fun ChatViewModel.codexRequestBackend(conversation: Conversation?) =
    conversation?.takeIf { it.agent == AgentKind.CODEX && backendRegistry.ownerOf(it) == AgentBackendRegistry.Owner.NATIVE }
        ?.let(backendRegistry::rustBackendFor)

internal fun ApprovalItem.forCodexThread(conversationId: String): CodexPending? {
    // Async questions are native agent messages answered by a user turn, not server-request replies.
    if (kind == "codex_async_question") return null
    val params = payload as? JsonObject ?: return null
    if (params.str("threadId") != conversationId) return null
    return CodexPending(requestId, kind, params, conversationId, params.str("turnId"), params.str("itemId"))
}

internal fun CodexPending.dockedQuestion(): PendingQuestion? {
    if (!isQuestion) return null
    val questions = params.a("questions").orEmpty().mapNotNull { it.obj() }
    val native = CodexTranscript.Question(key, turnId, questions, isBlocking = params["isBlocking"] != JsonPrimitive(false))
    val questionnaire = codexQuestionnaire(native) ?: return null
    // A display adapter for the existing panel, not a synthetic transcript message.
    return PendingQuestion(AgentKind.CODEX, ToolCall(
        id = CodexTranscript.questionToolId(key), name = "question",
        toolType = ToolType.ASK_CHOICE, command = questionnaire.title, status = "AWAITING_CHOICE",
        interactionType = "codex", questionnaire = questionnaire,
    ), key)
}

internal fun CodexPending.questionReply(responses: List<AskQuestionResponseItemDto>?): JsonObject? {
    if (!isQuestion) return null
    val answers = if (responses == null) JsonObject(emptyMap()) else {
        val questions = dockedQuestion()?.toolCall?.questionnaire?.questions ?: return null
        val ids = params.a("questions").orEmpty().mapNotNull { it.obj()?.str("id") }
        if (questions.map { it.id } != ids) return null
        codexQuestionAnswers(questions, responses) ?: return null
    }
    return buildJsonObject { put("answers", answers) }
}

internal fun CodexPending.denialNote(feedback: String?): JsonObject? {
    val current = turnId ?: return null
    val text = feedback?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return buildJsonObject {
        put("expectedTurnId", current)
        put("input", JsonArray(listOf(buildJsonObject {
            put("type", "text")
            put("text", text)
            put("text_elements", JsonArray(emptyList()))
        })))
    }
}
