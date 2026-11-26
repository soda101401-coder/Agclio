package ai.antigem.data.agent.paseo

import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.ToolCall
import ai.antigem.domain.model.ToolType
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

internal data class PaseoTimelineRow(val position: PaseoTimelinePosition, val item: JSONObject, val timestamp: String, val overlaps: Boolean = false)

internal fun projectPaseoRow(
    messages: MutableList<ChatMessage>,
    conversationId: String,
    row: PaseoTimelineRow,
    live: Boolean,
    attachments: List<ChatAttachment> = emptyList(),
) {
    val item = row.item
    val msgId = item.optString("messageId").ifBlank { "paseo:${row.position.seq}" }
    val time = runCatching { Instant.parse(row.timestamp).toEpochMilli() }.getOrDefault(0L)
    fun append(role: MessageRole, text: String, id: String = msgId) {
        messages += ChatMessage(id = id, conversationId = conversationId, role = role, content = text, createdAt = time)
    }
    when (item.optString("type")) {
        "user_message" -> {
            val id = item.optString("clientMessageId").ifBlank { msgId }
            if (messages.any { it.id == id }) return
            messages += ChatMessage(id = id, conversationId = conversationId, role = MessageRole.USER,
                content = item.optString("text"), attachments = attachments, createdAt = time)
        }
        "assistant_message" -> {
            val text = item.optString("text")
            val last = messages.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT }
            val sameMessage = last != null && (last.id == msgId ||
                (live && last.isStreaming && (last.content.isEmpty() || item.optString("messageId").isBlank())) ||
                (row.overlaps && item.optString("messageId").isBlank() && text.startsWith(last.content)))
            if (sameMessage && last != null) {
                val merged = if (!live || text.startsWith(last.content)) text else last.content + text
                messages[messages.lastIndex] = last.copy(content = merged, isStreaming = live)
            } else {
                messages += ChatMessage(id = msgId, conversationId = conversationId, role = MessageRole.ASSISTANT,
                    content = text, isStreaming = live, createdAt = time)
            }
        }
        "reasoning" -> {
            val text = item.optString("text")
            val last = messages.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT }
            if (last != null) {
                val before = last.thoughtText.orEmpty()
                messages[messages.lastIndex] = last.copy(thoughtText =
                    if ((live || row.overlaps) && text.startsWith(before)) text else listOf(before, text).filter(String::isNotEmpty).joinToString("\n"))
            } else if (live) {
                messages += ChatMessage(id = msgId, conversationId = conversationId, role = MessageRole.ASSISTANT,
                    content = "", thoughtText = text, isStreaming = true, createdAt = time)
            }
        }
        "tool_call" -> {
            val callId = item.optString("callId", msgId)
            val index = messages.indexOfLast { message -> message.toolCalls.any { it.id == callId } }
            val current = messages.getOrNull(index)?.toolCalls?.firstOrNull { it.id == callId }
            val tool = ToolCall(
                id = callId,
                name = item.optString("name").ifBlank { current?.name ?: "tool" },
                toolType = ToolType.MCP,
                command = item.optJSONObject("detail")?.toString() ?: item.optString("detail").ifBlank { current?.command.orEmpty() },
                status = when (item.optString("status")) {
                    "completed" -> "SUCCESS"
                    "failed" -> "FAILED"
                    "canceled" -> "TERMINATED"
                    "running", "pending" -> "RUNNING"
                    else -> current?.status ?: "RUNNING"
                },
            )
            if (index >= 0) {
                val message = messages[index]
                messages[index] = message.copy(toolCalls = message.toolCalls.map { if (it.id == callId) tool else it })
            } else {
                val last = messages.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT }
                if (last != null) messages[messages.lastIndex] = last.copy(toolCalls = last.toolCalls + tool)
                else messages += ChatMessage(id = msgId, conversationId = conversationId, role = MessageRole.ASSISTANT,
                    content = "", toolCalls = listOf(tool), isStreaming = live, createdAt = time)
            }
        }
        "todo" -> {
            val items = item.optJSONArray("items") ?: JSONArray()
            val text = (0 until items.length()).mapNotNull(items::optJSONObject).joinToString("\n") {
                val marker = if (it.optBoolean("completed")) "✓" else "•"
                "$marker ${it.optString("text")}"
            }
            if (text.isNotBlank()) append(MessageRole.SYSTEM, text)
        }
        "compaction" -> {
            val summary = item.optString("summary").ifBlank { item.optString("text") }
            if (summary.isNotBlank()) append(MessageRole.SUMMARY, summary)
            else append(MessageRole.SYSTEM, "上下文已压缩")
        }
        "error", "notification" -> item.optString("message").takeIf(String::isNotBlank)?.let { append(MessageRole.SYSTEM, it) }
    }
}
