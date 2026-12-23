package ai.antigem.ui.chat

import ai.antigem.data.agent.AgentBackendRegistry
import ai.antigem.data.agent.codex.CodexPending
import ai.antigem.data.agent.codex.CodexTranscript
import ai.antigem.data.agent.codex.codexQuestionAnswers
import ai.antigem.data.agent.codex.codexQuestionnaire
import ai.antigem.data.agent.opencode.a
import ai.antigem.data.agent.opencode.obj
import ai.antigem.data.agent.opencode.str
import ai.antigem.data.remote.dto.AskQuestionResponseItemDto
import ai.antigem.data.session.ApprovalItem
import ai.antigem.data.session.editFocusedCodexUserMessage
import ai.antigem.data.context.DotSessionProfileRegistry
import ai.antigem.data.preferences.AuthPreferences
import androidx.lifecycle.viewModelScope
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.ToolCall
import ai.antigem.domain.model.ToolType
import ai.antigem.ui.agents.PendingQuestion
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.coroutines.launch

internal fun ChatViewModel.codexRequestBackend(conversation: Conversation?) =
    conversation?.takeIf { it.agent == AgentKind.CODEX && backendRegistry.ownerOf(it) == AgentBackendRegistry.Owner.NATIVE }
        ?.let(backendRegistry::rustBackendFor)

internal fun ApprovalItem.forCodexThread(conversationId: String): CodexPending? {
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

internal fun ChatViewModel.editCodexUserMessage(
    conversation: Conversation,
    messageId: String,
    onRestored: (String) -> Unit,
) {
    if (AuthPreferences.isRemoteEndpoint() || conversation.isCloud ||
        DotSessionProfileRegistry.resolve(conversation) != null) {
        codexBackend.editMessage(messageId, onRestored)
        return
    }
    val backend = codexRequestBackend(conversation) ?: return
    val origin = attachmentFocus()
    viewModelScope.launch {
        val result = backend.editFocusedCodexUserMessage(conversation.id, messageId)
        if (attachmentFocus() != origin) return@launch
        result.onSuccess(onRestored).onFailure { agentUiHooks.onErrorMessage(it.message ?: "无法编辑此 Codex 消息。") }
    }
}
