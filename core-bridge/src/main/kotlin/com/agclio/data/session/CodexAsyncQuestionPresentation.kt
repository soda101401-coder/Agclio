package com.agclio.data.session

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Codex's Rust adapter recognizes the complete native reply envelope and emits
 * codexAsyncQuestionAnswers. Its raw message remains untouched for transport/history.
 * Mirror the upstream TUI's quoted question followed by the selected answer; never
 * inspect arbitrary user text for XML markers or reinterpret incomplete metadata.
 */
internal fun SessionMessage.codexAsyncAnswerDisplay(provider: ProviderId?): String? {
    if (role != "user" || (provider != null && provider != ProviderId.CODEX)) return null
    val rows = ((meta as? JsonObject)?.get("codexAsyncQuestionAnswers") as? JsonArray)
        ?.takeIf { it.isNotEmpty() } ?: return null
    val answers = rows.map { row ->
        val entry = row as? JsonObject ?: return null
        fun field(name: String): String? =
            (entry[name] as? JsonPrimitive)?.takeIf { it.isString }?.content
        // Empty IDs are valid in mixed native replies (oversized identity fallback).
        field("questionItemId") ?: return null
        val question = field("question") ?: return null
        val answer = field("answer") ?: return null
        if (question.isBlank()) answer else {
            val quoted = question.lines().joinToString("\n") { if (it.isEmpty()) ">" else "> $it" }
            "$quoted\n\n$answer"
        }
    }
    return answers.joinToString("\n\n").takeIf { it.isNotBlank() }
}
