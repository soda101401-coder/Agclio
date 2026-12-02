package ai.antigem.domain.chat

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Shared error-card representation consumed by the chat renderer. Native error details stay with the provider. */
class ChatErrorPresentation(
    title: String,
    userMessage: String,
    shortError: String = userMessage,
    fullError: String = "",
    errorCode: Int? = null,
    errorId: String = "",
    action: String? = null,
) {
    val json: String = buildJsonObject {
        put("title", title)
        put("userMessage", userMessage)
        put("shortError", shortError)
        put("fullError", fullError)
        if (errorCode != null) put("errorCode", errorCode)
        if (errorId.isNotBlank()) put("errorId", errorId)
        if (action != null) put("action", action)
    }.toString()

    fun marker(stepIndex: Int? = null): String =
        "<!-- error${stepIndex?.let { ":$it" }.orEmpty()} -->\n$json\n<!-- /error -->"
}
