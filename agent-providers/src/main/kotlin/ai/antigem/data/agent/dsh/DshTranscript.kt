package ai.antigem.data.agent.dsh

import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.TokenUsage
import ai.antigem.domain.model.ToolCall
import ai.antigem.domain.model.ToolType
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.util.TreeMap

/**
 * Folds official `@deepseek-ai/dsh` `session/follow` frames (`snapshot`, `event`,
 * `assistant-stream`) into Agclio's [ChatMessage] list and [AgentRunPhase].
 */
class DshTranscript(private val conversationId: String) {
    private val durableEvents = TreeMap<Int, JsonObject>()
    private var draftAttemptId: String? = null
    private val draftText = StringBuilder()
    private val draftReasoning = StringBuilder()
    private val draftToolCalls = LinkedHashMap<String, MutableToolDraft>()
    private var running = false
    private var title: String? = null

    private data class MutableToolDraft(
        val callId: String,
        var name: String,
        val args: StringBuilder = StringBuilder()
    )

    val isRunning: Boolean get() = running
    val sessionTitle: String? get() = title

    /** Applies one JSON frame emitted by `session/follow`. */
    fun applyFollowFrame(frame: JsonElement) {
        val obj = frame as? JsonObject ?: return
        when (obj.str("type")) {
            "snapshot" -> applySnapshot(obj)
            "event" -> recordDurableEvent((obj["event"] as? JsonObject) ?: obj)
            "assistant-stream" -> applyAssistantStream(obj)
        }
    }

    private fun applySnapshot(snapshot: JsonObject) {
        durableEvents.clear()
        clearDraft()
        val projections = snapshot["projections"] as? JsonObject
        projections?.str("title")?.takeIf { it.isNotBlank() }?.let { title = it }
        (snapshot["events"] as? JsonArray)?.forEach { el ->
            (el as? JsonObject)?.let { recordDurableEvent(it) }
        }
        projections?.str("running")?.let { running = it == "true" }
    }

    private fun recordDurableEvent(event: JsonObject) {
        val seq = event.int("seq") ?: ((if (durableEvents.isEmpty()) 0 else durableEvents.lastKey()) + 1)
        durableEvents[seq] = event
        when (event.str("type")) {
            "turn/start" -> running = true
            "turn/end" -> {
                running = false
                clearDraft()
            }
            "assistant/message" -> clearDraft()
            "session/title" -> event.str("title")?.takeIf { it.isNotBlank() }?.let { title = it }
        }
    }

    private fun applyAssistantStream(frame: JsonObject) {
        running = true
        val attemptId = frame.str("attemptId")
        if (attemptId != null && attemptId != draftAttemptId) {
            clearDraft()
            draftAttemptId = attemptId
        }
        val chunk = (frame["chunk"] as? JsonObject) ?: frame
        when (chunk.str("type")) {
            "text-delta" -> (chunk.str("delta") ?: chunk.str("text"))?.let(draftText::append)
            "reasoning-delta" -> (chunk.str("delta") ?: chunk.str("text"))?.let(draftReasoning::append)
            "tool-call-delta" -> {
                val callId = chunk.str("callId") ?: return
                val name = chunk.str("name") ?: "tool"
                val delta = chunk.str("argumentsDelta") ?: chunk.str("delta") ?: ""
                val entry = draftToolCalls.getOrPut(callId) { MutableToolDraft(callId, name) }
                if (name.isNotBlank() && entry.name == "tool") entry.name = name
                entry.args.append(delta)
            }
            "block-start" -> {
                if (chunk.str("blockType") == "tool-call") {
                    val callId = chunk.str("callId") ?: return
                    val name = chunk.str("name") ?: "tool"
                    draftToolCalls.getOrPut(callId) { MutableToolDraft(callId, name) }
                }
            }
        }
    }

    fun currentPhase(): AgentRunPhase {
        if (!running) return AgentRunPhase.IDLE
        if (draftToolCalls.isNotEmpty()) return AgentRunPhase.RUNNING_COMMAND
        if (draftReasoning.isNotEmpty() && draftText.isEmpty()) return AgentRunPhase.THINKING
        if (draftText.isNotEmpty()) return AgentRunPhase.GENERATING
        return AgentRunPhase.WAITING_MODEL
    }

    /** Projects durable events + active streaming draft into Agclio [ChatMessage]s. */
    fun toChatMessages(): List<ChatMessage> {
        val result = ArrayList<ChatMessage>(durableEvents.size + 1)
        val toolResults = HashMap<String, Pair<String, Boolean>>() // callId -> (output, ok)

        for (event in durableEvents.values) {
            if (event.str("type") == "tool/result") {
                val callId = event.str("callId") ?: continue
                val ok = event["failure"] == null
                val parts = event["parts"] as? JsonArray ?: event["content"] as? JsonArray
                val text = extractPartsByType(parts, "text")
                    .ifBlank { (event["failure"] as? JsonObject)?.str("message").orEmpty() }
                toolResults[callId] = text to ok
            }
        }

        for ((seq, event) in durableEvents) {
            val type = event.str("type") ?: continue
            val ts = event.long("timestamp") ?: System.currentTimeMillis()
            when (type) {
                "user/message" -> {
                    val sourceKind = (event["source"] as? JsonObject)?.str("kind")
                    if (sourceKind != null && sourceKind != "user") continue
                    val text = extractPartsByType(event["content"] as? JsonArray, "text")
                    if (text.isBlank()) continue
                    result += ChatMessage(
                        id = "dsh-u-$seq",
                        conversationId = conversationId,
                        role = MessageRole.USER,
                        content = text,
                        createdAt = ts,
                        sequence = seq
                    )
                }
                "assistant/message" -> {
                    val contentArr = event["content"] as? JsonArray
                    val text = extractPartsByType(contentArr, "text")
                    val reasoning = extractPartsByType(contentArr, "reasoning").takeIf { it.isNotBlank() }
                    val calls = extractToolCalls(contentArr, toolResults)
                    val usage = parseUsage(event["usage"] as? JsonObject)
                    result += ChatMessage(
                        id = "dsh-a-$seq",
                        conversationId = conversationId,
                        role = MessageRole.ASSISTANT,
                        content = text,
                        thoughtText = reasoning,
                        toolCalls = calls,
                        isStreaming = false,
                        tokenUsage = usage,
                        createdAt = ts,
                        modelId = event.str("model"),
                        sequence = seq
                    )
                }
            }
        }

        if (draftText.isNotEmpty() || draftReasoning.isNotEmpty() || draftToolCalls.isNotEmpty()) {
            val liveTools = draftToolCalls.values.map { td ->
                val argsText = td.args.toString()
                ToolCall(
                    id = td.callId,
                    name = td.name,
                    toolType = classifyToolType(td.name),
                    command = argsText,
                    status = "RUNNING",
                    output = "",
                    inputRaw = argsText
                )
            }
            result += ChatMessage(
                id = "dsh-draft-${draftAttemptId ?: "live"}",
                conversationId = conversationId,
                role = MessageRole.ASSISTANT,
                content = draftText.toString(),
                thoughtText = draftReasoning.toString().takeIf { it.isNotBlank() },
                toolCalls = liveTools,
                isStreaming = true
            )
        }
        return result
    }

    private fun clearDraft() {
        draftAttemptId = null
        draftText.setLength(0)
        draftReasoning.setLength(0)
        draftToolCalls.clear()
    }

    private fun extractPartsByType(parts: JsonArray?, targetType: String): String {
        if (parts == null) return ""
        return buildString {
            for (el in parts) {
                val obj = el as? JsonObject ?: continue
                if (obj.str("type") == targetType) {
                    obj.str("text")?.takeIf { it.isNotEmpty() }?.let(::append)
                }
            }
        }
    }

    private fun extractToolCalls(
        parts: JsonArray?,
        results: Map<String, Pair<String, Boolean>>
    ): List<ToolCall> {
        if (parts == null) return emptyList()
        val list = ArrayList<ToolCall>()
        for (el in parts) {
            val obj = el as? JsonObject ?: continue
            if (obj.str("type") != "tool-call") continue
            val callId = obj.str("callId") ?: continue
            val name = obj.str("name") ?: "tool"
            val rawArgs = obj.str("arguments") ?: obj["input"]?.toString() ?: ""
            val res = results[callId]
            list += ToolCall(
                id = callId,
                name = name,
                toolType = classifyToolType(name),
                command = rawArgs,
                status = when {
                    res == null -> if (running) "RUNNING" else "SUCCESS"
                    res.second -> "SUCCESS"
                    else -> "FAILED"
                },
                output = res?.first.orEmpty(),
                inputRaw = rawArgs
            )
        }
        return list
    }

    private fun parseUsage(obj: JsonObject?): TokenUsage? {
        if (obj == null) return null
        val prompt = obj.int("inputTokens") ?: obj.int("promptTokens") ?: 0
        val output = obj.int("outputTokens") ?: obj.int("completionTokens") ?: 0
        val cached = obj.int("cacheReadTokens") ?: 0
        val reasoning = obj.int("reasoningTokens") ?: 0
        val total = obj.int("totalTokens") ?: (prompt + output)
        if (total == 0 && prompt == 0 && output == 0) return null
        return TokenUsage(
            promptTokens = prompt,
            outputTokens = output,
            cachedTokens = cached,
            reasoningTokens = reasoning,
            totalTokens = total
        )
    }

    private fun classifyToolType(name: String): ToolType {
        val lower = name.lowercase()
        return when {
            lower.contains("bash") || lower.contains("shell") || lower.contains("exec") -> ToolType.BASH
            lower.contains("read") || lower.contains("view") -> ToolType.VIEW_FILE
            lower.contains("edit") || lower.contains("write") || lower.contains("patch") -> ToolType.EDIT_FILE
            lower.contains("grep") || lower.contains("search") -> ToolType.GREP_SEARCH
            lower.contains("glob") || lower.contains("find") -> ToolType.FIND
            lower.contains("list") || lower.contains("ls") -> ToolType.LIST_DIR
            lower.startsWith("mcp__") -> ToolType.MCP
            else -> ToolType.UNKNOWN
        }
    }

    private fun JsonObject.str(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.int(key: String): Int? = (get(key) as? JsonPrimitive)?.intOrNull
    private fun JsonObject.long(key: String): Long? = (get(key) as? JsonPrimitive)?.longOrNull
}
