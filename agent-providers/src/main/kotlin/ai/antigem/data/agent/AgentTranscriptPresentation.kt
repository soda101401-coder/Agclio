package ai.antigem.data.agent

import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.StructuredBlock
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

/** Visible first-message text and file names for an agent's own title-generation request. */
internal fun titleSubject(raw: String): String {
    val typed = ai.antigem.data.remote.PromptExpansion.cleanTitle(raw).trim()
    val files = ai.antigem.data.files.AttachedFiles.parse(raw).map { it.path.substringAfterLast('/') }
    return listOfNotNull(
        typed.takeIf { it.isNotBlank() },
        files.takeIf { it.isNotEmpty() }?.let { "Attached files: " + it.joinToString(", ") }
    ).joinToString("\n")
}

internal fun transcriptAttachmentSuffix(names: List<String>): String =
    names.takeIf { it.isNotEmpty() }?.let { "\n\n📎 " + it.joinToString(", ") }.orEmpty()

/** The native event keeps its ID and turn ownership while sharing the same summary projection. */
internal fun transcriptCompactionMessage(
    conversationId: String, eventId: String, content: String, timestamp: Long,
    summary: String = content.ifBlank { "上下文已压缩" },
    status: ExecutionState = ExecutionState.SUCCESS, nativeTurnId: String? = null,
): ChatMessage = ChatMessage(
    id = eventId, conversationId = conversationId, role = MessageRole.SUMMARY,
    content = content, contextSummary = content, createdAt = timestamp,
    structuredBlocks = listOf(StructuredBlock.CompactionEvent(
        id = safeTranscriptId(eventId), sequence = 0, timestampMs = timestamp,
        status = status, nativeEventId = eventId, summary = summary,
    )),
    nativeTurnId = nativeTurnId, nativeEventId = eventId,
)
