package ai.antigem.data.agent.paseo

import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.PlanStepItem
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.ToolCall
import ai.antigem.domain.model.ToolType
import ai.antigem.domain.model.toSemanticCategory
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
    // Simple native events retain their chronology within the same message; special
    // notice/plan records keep their existing independent identity.
    fun lastSimple() = messages.lastOrNull()?.takeIf { message ->
        message.role == MessageRole.ASSISTANT && message.structuredBlocks.all {
            it is StructuredBlock.Text || it is StructuredBlock.Thinking || it is StructuredBlock.ToolExecution
        }
    }
    fun toolBlock(tool: ToolCall, sequence: Int) = StructuredBlock.ToolExecution(
        id = "paseo:tool:${tool.id}", sequence = sequence, timestampMs = time,
        nativeEventId = tool.id, status = ExecutionState.fromLegacyStatus(tool.status),
        toolCallId = tool.id, toolCall = tool, argumentsRaw = tool.inputRaw
    )
    fun blocksOf(message: ChatMessage): List<StructuredBlock> {
        if (message.structuredBlocks.isNotEmpty()) return message.structuredBlocks
        // Compatibility for already-projected legacy records: keep uncertain prose visible.
        return buildList {
            message.thoughtText?.takeIf { it.isNotBlank() }?.let {
                add(StructuredBlock.Thinking("${message.id}:legacy-thought", sequence = size, text = it))
            }
            if (message.content.isNotBlank()) add(StructuredBlock.Text(
                "${message.id}:legacy-text", sequence = size, markdown = message.content))
            message.toolCalls.forEach { add(toolBlock(it, size)) }
        }
    }
    fun closeTail(blocks: MutableList<StructuredBlock>, intermediate: Boolean = false) {
        val tail = blocks.lastOrNull() ?: return
        when (tail) {
            is StructuredBlock.Text -> blocks[blocks.lastIndex] = tail.copy(isStreaming = false,
                status = ExecutionState.SUCCESS, isIntermediate = tail.isIntermediate || intermediate)
            is StructuredBlock.Thinking -> blocks[blocks.lastIndex] = tail.copy(isStreaming = false,
                status = ExecutionState.SUCCESS)
            else -> Unit
        }
    }
    val liveState = if (live) ExecutionState.RUNNING else ExecutionState.SUCCESS
    when (item.optString("type")) {
        "user_message" -> {
            val echoedClientId = item.optString("clientMessageId").takeIf(String::isNotBlank)
            val id = echoedClientId ?: msgId
            if (messages.any { it.id == id }) return
            messages += ChatMessage(id = id, conversationId = conversationId, role = MessageRole.USER,
                content = item.optString("text"), attachments = attachments, createdAt = time,
                renderClientId = echoedClientId)
        }
        "assistant_message" -> {
            val text = item.optString("text")
            val last = lastSimple()
            val sameMessage = last != null && (last.id == msgId ||
                (live && last.isStreaming && (last.content.isEmpty() || item.optString("messageId").isBlank())) ||
                (row.overlaps && item.optString("messageId").isBlank() && text.startsWith(last.content)))
            if (sameMessage && last != null) {
                val merged = if (!live || text.startsWith(last.content)) text else last.content + text
                val blocks = blocksOf(last).toMutableList()
                val tail = blocks.lastOrNull() as? StructuredBlock.Text
                if (tail != null && !tail.isIntermediate) {
                    val delta = if (merged.startsWith(last.content)) merged.removePrefix(last.content) else null
                    val markdown = when {
                        merged == last.content -> tail.markdown
                        blocks.count { it is StructuredBlock.Text } == 1 -> merged
                        delta != null -> tail.markdown + delta
                        else -> text
                    }
                    blocks[blocks.lastIndex] = tail.copy(markdown = markdown, isStreaming = live, status = liveState)
                } else {
                    closeTail(blocks)
                    val delta = merged.removePrefix(last.content)
                    if (delta.isNotBlank()) blocks += StructuredBlock.Text(
                        "$msgId:text:${blocks.size}", sequence = blocks.size, timestampMs = time,
                        markdown = delta, isStreaming = live, status = liveState)
                }
                messages[messages.lastIndex] = last.copy(content = merged, isStreaming = live, structuredBlocks = blocks)
            } else {
                messages += ChatMessage(id = msgId, conversationId = conversationId, role = MessageRole.ASSISTANT,
                    content = text, isStreaming = live, createdAt = time,
                    structuredBlocks = listOf(StructuredBlock.Text("$msgId:text:0", timestampMs = time,
                        markdown = text, isStreaming = live, status = liveState)))
            }
        }
        "reasoning" -> {
            val text = item.optString("text")
            val last = lastSimple()
            if (last != null) {
                val before = last.thoughtText.orEmpty()
                val merged = if ((live || row.overlaps) && text.startsWith(before)) text
                    else listOf(before, text).filter(String::isNotEmpty).joinToString("\n")
                val blocks = blocksOf(last).toMutableList()
                val tail = blocks.lastOrNull() as? StructuredBlock.Thinking
                if (tail != null) {
                    val update = if ((live || row.overlaps) && text.startsWith(tail.text)) text
                        else listOf(tail.text, text).filter(String::isNotEmpty).joinToString("\n")
                    blocks[blocks.lastIndex] = tail.copy(text = update, isStreaming = live, status = liveState)
                } else {
                    closeTail(blocks)
                    blocks += StructuredBlock.Thinking("$msgId:thought:${blocks.size}", sequence = blocks.size,
                        timestampMs = time, text = text, isStreaming = live, status = liveState)
                }
                messages[messages.lastIndex] = last.copy(thoughtText = merged, structuredBlocks = blocks)
            } else {
                messages += ChatMessage(id = msgId, conversationId = conversationId, role = MessageRole.ASSISTANT,
                    content = "", thoughtText = text, isStreaming = live, createdAt = time,
                    structuredBlocks = listOf(StructuredBlock.Thinking("$msgId:thought:0", timestampMs = time,
                        text = text, isStreaming = live, status = liveState)))
            }
        }
        "tool_call" -> {
            val callId = item.optString("callId", msgId)
            val index = messages.indexOfLast { message -> message.toolCalls.any { it.id == callId } }
            val current = messages.getOrNull(index)?.toolCalls?.firstOrNull { it.id == callId }
            val tool = projectPaseoTool(item, callId, current)
            if (index >= 0) {
                val message = messages[index]
                val blocks = blocksOf(message).map {
                    if (it is StructuredBlock.ToolExecution && it.toolCallId == callId)
                        it.copy(status = ExecutionState.fromLegacyStatus(tool.status), toolCall = tool,
                            argumentsRaw = tool.inputRaw, argumentsSummary = tool.command, category = tool.toolType.toSemanticCategory(tool.name, tool.command))
                    else it
                }
                messages[index] = message.copy(toolCalls = message.toolCalls.map { if (it.id == callId) tool else it },
                    structuredBlocks = blocks)
            } else {
                val last = lastSimple()
                if (last != null) {
                    val blocks = blocksOf(last).toMutableList()
                    closeTail(blocks, intermediate = true)
                    blocks += toolBlock(tool, blocks.size)
                    messages[messages.lastIndex] = last.copy(toolCalls = last.toolCalls + tool, structuredBlocks = blocks)
                } else messages += ChatMessage(id = msgId, conversationId = conversationId, role = MessageRole.ASSISTANT,
                    content = "", toolCalls = listOf(tool), isStreaming = live, createdAt = time,
                    structuredBlocks = listOf(toolBlock(tool, 0)))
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

/** Turn completion closes narration, not independent native tool or plan state. */
internal fun finishPaseoNarration(message: ChatMessage): ChatMessage {
    if (message.role != MessageRole.ASSISTANT) return message
    if (!message.isStreaming && message.structuredBlocks.none {
        (it is StructuredBlock.Text && it.isStreaming) ||
            (it is StructuredBlock.Thinking && it.isStreaming)
    }) return message
    return message.copy(isStreaming = false, structuredBlocks = message.structuredBlocks.map { block ->
        when (block) {
            is StructuredBlock.Text -> if (block.isStreaming) block.copy(isStreaming = false, status = ExecutionState.SUCCESS) else block
            is StructuredBlock.Thinking -> if (block.isStreaming) block.copy(isStreaming = false, status = ExecutionState.SUCCESS) else block
            else -> block
        }
    })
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
        "running" -> "RUNNING"
        "pending" -> "QUEUED"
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
