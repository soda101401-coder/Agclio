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
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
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
        val args: StringBuilder = StringBuilder(),
        var status: String = "RUNNING",
        var output: String = ""
    )

    val isRunning: Boolean get() = running
    val sessionTitle: String? get() = title

    fun clear() {
        durableEvents.clear()
        clearDraft()
        running = false
    }

    /** Applies one JSON frame emitted by `session/follow`. */
    fun applyFollowFrame(frame: JsonElement) {
        val obj = frame as? JsonObject ?: return
        when (obj["type"]?.jsonPrimitive?.contentOrNull) {
            "snapshot" -> applySnapshot(obj)
            "event" -> {
                val eventObj = (obj["event"] as? JsonObject) ?: obj
                recordDurableEvent(eventObj)
            }
            "assistant-stream" -> applyAssistantStream(obj)
        }
    }

    private fun applySnapshot(snapshot: JsonObject) {
        durableEvents.clear()
        clearDraft()
        val projections = snapshot["projections"] as? JsonObject
        projections?.get("title")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let { title = it }
        val events = snapshot["events"] as? JsonArray
        events?.forEach { el ->
            (el as? JsonObject)?.let { recordDurableEvent(it) }
        }
        val status = projections?.get("running")?.jsonPrimitive?.contentOrNull
        if (status != null) {
            running = status == "true"
        }
    }

    private fun recordDurableEvent(event: JsonObject) {
        val seq = event["seq"]?.jsonPrimitive?.intOrNull ?: (durableEvents.lastKeyOrZero() + 1)
        durableEvents[seq] = event
        when (event["type"]?.jsonPrimitive?.contentOrNull) {
            "turn/start" -> running = true
            "turn/end" -> {
                running = false
                clearDraft()
            }
            "assistant/message" -> clearDraft()
            "session/title" -> {
                event["title"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let { title = it }
            }
        }
    }

    private fun applyAssistantStream(frame: JsonObject) {
        running = true
        val attemptId = frame["attemptId"]?.jsonPrimitive?.contentOrNull
        if (attemptId != null && attemptId != draftAttemptId) {
            clearDraft()
            draftAttemptId = attemptId
        }
        val chunk = (frame["chunk"] as? JsonObject) ?: frame
        when (chunk["type"]?.jsonPrimitive?.contentOrNull) {
            "text-delta" -> {
                chunk["delta"]?.jsonPrimitive?.contentOrNull?.let { draftText.append(it) }
                    ?: chunk["text"]?.jsonPrimitive?.contentOrNull?.let { draftText.append(it) }
            }
            "reasoning-delta" -> {
                chunk["delta"]?.jsonPrimitive?.contentOrNull?.let { draftReasoning.append(it) }
                    ?: chunk["text"]?.jsonPrimitive?.contentOrNull?.let { draftReasoning.append(it) }
            }
            "tool-call-delta" -> {
                val callId = chunk["callId"]?.jsonPrimitive?.contentOrNull ?: return
                val name = chunk["name"]?.jsonPrimitive?.contentOrNull ?: "tool"
                val delta = chunk["argumentsDelta"]?.jsonPrimitive?.contentOrNull
                    ?: chunk["delta"]?.jsonPrimitive?.contentOrNull
                    ?: ""
                val entry = draftToolCalls.getOrPut(callId) { MutableToolDraft(callId, name) }
                if (name.isNotBlank() && entry.name == "tool") entry.name = name
                entry.args.append(delta)
            }
            "block-start" -> {
                if (chunk["blockType"]?.jsonPrimitive?.contentOrNull == "tool-call") {
                    val callId = chunk["callId"]?.jsonPrimitive?.contentOrNull ?: return
                    val name = chunk["name"]?.jsonPrimitive?.contentOrNull ?: "tool"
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
            if (event["type"]?.jsonPrimitive?.contentOrNull == "tool/result") {
                val callId = event["callId"]?.jsonPrimitive?.contentOrNull ?: continue
                val ok = event["failure"] == null
                val parts = event["parts"] as? JsonArray ?: event["content"] as? JsonArray
                val text = extractTextParts(parts)
                    .ifBlank { (event["failure"] as? JsonObject)?.get("message")?.jsonPrimitive?.contentOrNull.orEmpty() }
                toolResults[callId] = text to ok
            }
        }

        for ((seq, event) in durableEvents) {
            val type = event["type"]?.jsonPrimitive?.contentOrNull ?: continue
            val ts = event["timestamp"]?.jsonPrimitive?.longOrNull ?: System.currentTimeMillis()
            when (type) {
                "user/message" -> {
                    val sourceKind = (event["source"] as? JsonObject)?.get("kind")?.jsonPrimitive?.contentOrNull
                    if (sourceKind != null && sourceKind != "user") continue
                    val text = extractTextParts(event["content"] as? JsonArray)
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
                    val modelId = event["model"]?.jsonPrimitive?.contentOrNull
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
                        modelId = modelId,
                        sequence = seq
                    )
                }
            }
        }

        if (draftText.isNotEmpty() || draftReasoning.isNotEmpty() || draftToolCalls.isNotEmpty()) {
            val liveTools = draftToolCalls.values.map { td ->
                ToolCall(
                    id = td.callId,
                    name = td.name,
                    toolType = classifyToolType(td.name),
                    command = td.args.toString(),
                    status = td.status,
                    output = td.output,
                    inputRaw = td.args.toString()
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

    private fun TreeMap<Int, JsonObject>.lastKeyOrZero(): Int = if (isEmpty()) 0 else lastKey()

    private fun extractTextParts(parts: JsonArray?): String = extractPartsByType(parts, "text")

    private fun extractPartsByType(parts: JsonArray?, targetType: String): String {
        if (parts == null) return ""
        return buildString {
            for (el in parts) {
                val obj = el as? JsonObject ?: continue
                if (obj["type"]?.jsonPrimitive?.contentOrNull == targetType) {
                    val t = obj["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    if (t.isNotEmpty()) append(t)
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
            if (obj["type"]?.jsonPrimitive?.contentOrNull != "tool-call") continue
            val callId = obj["callId"]?.jsonPrimitive?.contentOrNull ?: continue
            val name = obj["name"]?.jsonPrimitive?.contentOrNull ?: "tool"
            val rawArgs = obj["arguments"]?.jsonPrimitive?.contentOrNull
                ?: obj["input"]?.toString()
                ?: ""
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
        val prompt = obj["inputTokens"]?.jsonPrimitive?.intOrNull
            ?: obj["promptTokens"]?.jsonPrimitive?.intOrNull ?: 0
        val output = obj["outputTokens"]?.jsonPrimitive?.intOrNull
            ?: obj["completionTokens"]?.jsonPrimitive?.intOrNull ?: 0
        val cached = obj["cacheReadTokens"]?.jsonPrimitive?.intOrNull ?: 0
        val reasoning = obj["reasoningTokens"]?.jsonPrimitive?.intOrNull ?: 0
        val total = obj["totalTokens"]?.jsonPrimitive?.intOrNull ?: (prompt + output)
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
}
