package ai.antigem.data.agent

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

private val unsafeTranscriptId = Regex("[^A-Za-z0-9_-]")

internal fun safeTranscriptId(raw: String): String = raw.replace(unsafeTranscriptId, "_")

internal fun renderTodoChecklist(input: JsonObject): String =
    (input["todos"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.joinToString("\n") { todo ->
        val mark = when ((todo["status"] as? JsonPrimitive)?.contentOrNull) {
            "completed" -> "☑"
            "in_progress" -> "◐"
            else -> "☐"
        }
        "$mark ${(todo["content"] as? JsonPrimitive)?.contentOrNull.orEmpty()}"
    }
