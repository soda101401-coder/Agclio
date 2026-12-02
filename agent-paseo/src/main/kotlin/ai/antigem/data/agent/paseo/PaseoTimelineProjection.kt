package ai.antigem.data.agent.paseo

import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.PlanStepItem
import ai.antigem.domain.model.StructuredBlock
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
    fun appendBlock(block: StructuredBlock, text: String = "") {
        messages += ChatMessage(id = block.id, conversationId = conversationId,
            role = MessageRole.ASSISTANT, content = text, createdAt = time, structuredBlocks = listOf(block))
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
            val last = messages.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT && it.structuredBlocks.isEmpty() }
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
            val last = messages.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT && it.structuredBlocks.isEmpty() }
            if (last != null) {
                val before = last.thoughtText.orEmpty()
                messages[messages.lastIndex] = last.copy(thoughtText =
                    if ((live || row.overlaps) && text.startsWith(before)) text else listOf(before, text).filter(String::isNotEmpty).joinToString("\n"))
            } else {
                messages += ChatMessage(id = msgId, conversationId = conversationId, role = MessageRole.ASSISTANT,
                    content = "", thoughtText = text, isStreaming = live, createdAt = time)
            }
        }
        "tool_call" -> {
            val callId = item.optString("callId", msgId)
            val index = messages.indexOfLast { message -> message.toolCalls.any { it.id == callId } }
            val current = messages.getOrNull(index)?.toolCalls?.firstOrNull { it.id == callId }
            val tool = projectPaseoTool(item, callId, current)
            if (index >= 0) {
                val message = messages[index]
                messages[index] = message.copy(toolCalls = message.toolCalls.map { if (it.id == callId) tool else it })
            } else {
                val last = messages.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT && it.structuredBlocks.isEmpty() }
                if (last != null) messages[messages.lastIndex] = last.copy(toolCalls = last.toolCalls + tool)
                else messages += ChatMessage(id = msgId, conversationId = conversationId, role = MessageRole.ASSISTANT,
                    content = "", toolCalls = listOf(tool), isStreaming = live, createdAt = time)
            }
        }
        "todo" -> {
            val items = item.optJSONArray("items") ?: JSONArray()
            val steps = (0 until items.length()).mapNotNull(items::optJSONObject).map {
                PlanStepItem(it.optString("text"), it.optString("status").ifBlank {
                    if (it.optBoolean("completed")) "completed" else "pending"
                })
            }
            if (steps.isNotEmpty()) appendBlock(StructuredBlock.PlanProgress(
                id = "paseo:plan:${row.position.seq}", timestampMs = time,
                status = if (steps.all { it.status == "completed" }) ExecutionState.SUCCESS else ExecutionState.RUNNING,
                steps = steps
            ))
        }
        "compaction" -> {
            val summary = item.optString("summary").ifBlank { item.optString("text") }
            appendBlock(StructuredBlock.CompactionEvent(
                id = "paseo:compaction:${row.position.seq}", timestampMs = time,
                status = if (item.optString("status") == "loading") ExecutionState.RUNNING else ExecutionState.SUCCESS,
                summary = summary.ifBlank { if (item.optString("status") == "loading") "正在压缩上下文" else "上下文已压缩" },
                beforeTokens = item.optInt("preTokens", -1).takeIf { it >= 0 }
            ))
        }
        "error", "notification" -> item.optString("message").takeIf(String::isNotBlank)?.let { message ->
            val id = "paseo:notice:${row.position.seq}"
            if (item.optString("type") == "error" || item.optString("level") == "error") {
                appendBlock(StructuredBlock.ErrorDetail(id = id, timestampMs = time,
                    userMessage = message, shortError = message, rawJson = item.toString()), message)
            } else {
                appendBlock(StructuredBlock.SystemNotice(id = id, timestampMs = time,
                    title = if (item.optString("level") == "warning") "警告" else "系统通知",
                    content = message), message)
            }
        }
        "plugin" -> appendBlock(StructuredBlock.RawEventFallback(
            id = "paseo:plugin:${row.position.seq}", timestampMs = time,
            provider = "paseo", eventType = item.optString("kind").ifBlank { "plugin" },
            summary = item.optString("pluginId"), rawPayload = item.toString()
        ))
    }
}

/** Paseo v0.18.2 ToolCallDetail discriminated union. Keep omitted update fields from the prior call. */
internal fun projectPaseoTool(item: JSONObject, id: String, previous: ToolCall?): ToolCall {
    val detail = item.optJSONObject("detail")
    val kind = detail?.optString("type").orEmpty()
    fun field(key: String): String? = detail?.opt(key)?.takeUnless { it == JSONObject.NULL }?.toString()
    val name = item.optString("name").ifBlank { previous?.name ?: "tool" }
    val type = when (kind) {
        "shell", "worktree_setup" -> ToolType.BASH
        "read" -> ToolType.VIEW_FILE
        "edit", "write" -> ToolType.EDIT_FILE
        "search" -> when (field("toolName")) {
            "glob" -> ToolType.FIND
            "web_search" -> ToolType.SEARCH_WEB
            else -> ToolType.GREP_SEARCH
        }
        "fetch" -> ToolType.READ_URL
        "" -> previous?.toolType ?: ToolType.UNKNOWN
        else -> if (name.startsWith("mcp__")) ToolType.MCP else ToolType.UNKNOWN
    }
    val command = when (kind) {
        "shell" -> field("command")
        "read", "edit", "write" -> field("filePath")
        "search" -> field("query")
        "fetch" -> field("url")
        "worktree_setup" -> field("worktreePath")
        "sub_agent" -> field("description")
        "plain_text" -> field("label")
        "plan" -> field("text")
        "unknown" -> field("input")
        else -> null
    } ?: previous?.command ?: name
    val output = when (kind) {
        "shell" -> field("output")
        "read", "write" -> field("content")
        "edit" -> field("unifiedDiff") ?: listOfNotNull(field("oldString")?.let { "-$it" }, field("newString")?.let { "+$it" }).joinToString("\n").takeIf { it.isNotEmpty() }
        "search" -> listOfNotNull(field("content"), field("filePaths"), field("webResults"), field("annotations")).joinToString("\n").takeIf { it.isNotEmpty() }
        "fetch" -> field("result")
        "worktree_setup", "sub_agent" -> listOfNotNull(field("log"), field(if (kind == "sub_agent") "actions" else "commands")).joinToString("\n").takeIf { it.isNotEmpty() }
        "plain_text", "plan" -> field("text")
        "unknown" -> field("output")
        else -> null
    }
    val error = item.opt("error")?.takeUnless { it == JSONObject.NULL }?.toString()?.takeIf { it.isNotBlank() }
    val result = output ?: previous?.output.orEmpty()
    val status = when (item.optString("status")) {
        "completed" -> "SUCCESS"
        "failed" -> "FAILED"
        "canceled" -> "TERMINATED"
        "running", "pending" -> "RUNNING"
        else -> previous?.status ?: "RUNNING"
    }
    return ToolCall(
        id = id, name = name, toolType = type, command = command, status = status,
        output = listOfNotNull(result.takeIf { it.isNotBlank() }, error?.takeUnless { result.contains(it) }).joinToString("\n"),
        exitCode = (detail?.opt("exitCode") as? Number)?.toInt() ?: previous?.exitCode,
        durationMs = (detail?.opt("durationMs") as? Number)?.toLong()
            ?: (detail?.opt("durationSeconds") as? Number)?.let { (it.toDouble() * 1000).toLong() }
            ?: previous?.durationMs,
        inputRaw = detail?.toString() ?: previous?.inputRaw,
        filePaths = field("filePath")?.takeIf { it.isNotBlank() }?.let { listOf(it) } ?: previous?.filePaths.orEmpty()
    )
}
