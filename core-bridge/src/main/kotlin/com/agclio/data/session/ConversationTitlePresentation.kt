package com.agclio.data.session

import com.agclio.data.remote.PromptExpansion
import com.agclio.domain.model.Conversation

/** Present existing opaque/legacy catalog rows consistently without rewriting native or user data. */
fun Conversation.meaningfulConversationTitle(): String? {
    val raw = title.trim()
    if (raw.isEmpty() || raw == id || raw == sessionId ||
        raw == "Conversation" || raw == "New Chat") return null
    val cleaned = PromptExpansion.cleanTitle(raw)
    return (if (PromptExpansion.isRealtimeTitle(raw)) automaticTitleSeed(cleaned) else cleaned)
        .trim().takeIf { it.isNotEmpty() && it != id && it != sessionId }
}

fun Conversation.displayConversationTitle(newChat: String, unknown: String): String =
    meaningfulConversationTitle() ?: if (title == "New Chat") newChat else unknown
