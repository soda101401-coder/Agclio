package com.agclio.domain.chat

import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.MessageRole
import org.json.JSONObject

/**
 * Lightweight AGY trajectory step projection helper for offline archive export/import
 * and live AGY Hub team child observation over framed gRPC-Web JSON.
 */
object ProtoStepTranscriptMapper {
    const val STATUS_UNSPECIFIED = "CORTEX_STEP_STATUS_UNSPECIFIED"
    const val STATUS_PENDING = "CORTEX_STEP_STATUS_PENDING"
    const val STATUS_RUNNING = "CORTEX_STEP_STATUS_RUNNING"
    const val STATUS_DONE = "CORTEX_STEP_STATUS_DONE"
    const val STATUS_CANCELED = "CORTEX_STEP_STATUS_CANCELED"
    const val STATUS_ERROR = "CORTEX_STEP_STATUS_ERROR"
    const val STATUS_GENERATING = "CORTEX_STEP_STATUS_GENERATING"
    const val STATUS_WAITING = "CORTEX_STEP_STATUS_WAITING"
    const val STATUS_QUEUED = "CORTEX_STEP_STATUS_QUEUED"
    const val STATUS_INTERRUPTED = "CORTEX_STEP_STATUS_INTERRUPTED"

    private const val TYPE_UNSPECIFIED = "CORTEX_STEP_TYPE_UNSPECIFIED"
    private const val TYPE_USER_INPUT = "CORTEX_STEP_TYPE_USER_INPUT"
    private const val TYPE_ERROR_MESSAGE = "CORTEX_STEP_TYPE_ERROR_MESSAGE"
    private const val TYPE_ASK_QUESTION = "CORTEX_STEP_TYPE_ASK_QUESTION"

    private val STATUS_BY_NUMBER = mapOf(
        0 to STATUS_UNSPECIFIED,
        1 to STATUS_PENDING,
        2 to STATUS_RUNNING,
        3 to STATUS_DONE,
        4 to "CORTEX_STEP_STATUS_INVALID",
        5 to "CORTEX_STEP_STATUS_CLEARED",
        6 to STATUS_CANCELED,
        7 to STATUS_ERROR,
        8 to STATUS_GENERATING,
        9 to STATUS_WAITING,
        11 to STATUS_QUEUED,
        12 to STATUS_INTERRUPTED,
    )

    private val TYPE_BY_NUMBER = mapOf(
        0 to TYPE_UNSPECIFIED,
        14 to TYPE_USER_INPUT,
        17 to TYPE_ERROR_MESSAGE,
        138 to TYPE_ASK_QUESTION,
    )

    private fun JSONObject.str(key: String): String =
        if (isNull(key)) "" else optString(key, "")

    private fun JSONObject.enumName(key: String, byNumber: Map<Int, String>, defaultName: String): String {
        val raw = opt(key) ?: return defaultName
        if (raw === JSONObject.NULL) return defaultName
        return when (raw) {
            is Number -> byNumber[raw.toInt()] ?: defaultName
            is String -> raw.trim().let { text ->
                if (text.isEmpty()) defaultName
                else text.toIntOrNull()?.let { byNumber[it] } ?: text
            }
            else -> defaultName
        }
    }

    fun stepType(step: JSONObject): String = step.enumName("type", TYPE_BY_NUMBER, TYPE_UNSPECIFIED)

    fun stepStatus(step: JSONObject): String = step.enumName("status", STATUS_BY_NUMBER, STATUS_UNSPECIFIED)

    fun isUserStep(step: JSONObject): Boolean =
        stepType(step) == TYPE_USER_INPUT || step.optJSONObject("userInput") != null

    fun isWaitingInteraction(step: JSONObject): Boolean {
        val status = stepStatus(step)
        val isTerminal = status == STATUS_DONE ||
            status == STATUS_CANCELED ||
            status == STATUS_ERROR
        val isAskChoice = isAskInputStep(step)
        return status == STATUS_WAITING ||
            step.optJSONObject("requestedInteraction") != null ||
            (isAskChoice && !isTerminal)
    }

    fun isAskInputStep(step: JSONObject): Boolean =
        stepType(step) == TYPE_ASK_QUESTION ||
            step.optJSONObject("metadata")?.optJSONObject("toolCall")?.str("name") == "ask_question" ||
            step.optJSONObject("askQuestion") != null ||
            step.optJSONObject("requestedInteraction")?.optJSONObject("askQuestion") != null

    fun isActiveStep(step: JSONObject): Boolean = when (stepStatus(step)) {
        STATUS_RUNNING, STATUS_PENDING, STATUS_GENERATING, STATUS_QUEUED -> true
        else -> false
    }

    fun extractUserText(step: JSONObject): String {
        val input = step.optJSONObject("userInput") ?: return ""
        val items = input.optJSONArray("items")
        val parts = mutableListOf<String>()
        if (items != null) {
            for (i in 0 until items.length()) {
                val text = items.optJSONObject(i)?.str("text")?.takeIf(String::isNotBlank)
                if (text != null) parts.add(text)
            }
        }
        val joined = parts.joinToString("\n").trim()
        return joined.ifBlank { input.str("query").trim() }
    }

    fun extractAssistantText(step: JSONObject): String? {
        step.optJSONObject("plannerResponse")?.str("response")?.trim()?.takeIf(String::isNotEmpty)?.let { return it }
        step.optJSONObject("notifyUser")?.str("notificationContent")?.trim()?.takeIf(String::isNotEmpty)?.let { return it }
        return null
    }

    fun extractErrorMessage(step: JSONObject): String? {
        val err = step.optJSONObject("errorMessage")?.optJSONObject("error")
            ?: step.optJSONObject("error")
            ?: return null
        return err.str("userErrorMessage").takeIf(String::isNotBlank)
            ?: err.str("modelErrorMessage").takeIf(String::isNotBlank)
    }

    fun projectSteps(steps: List<JSONObject>, conversationId: String): List<ChatMessage> {
        val messages = mutableListOf<ChatMessage>()
        val assistantTexts = mutableListOf<String>()
        val assistantThoughts = mutableListOf<String>()
        var turnIndex = 0
        var streaming = false

        fun flushAssistant() {
            if (assistantTexts.isEmpty() && assistantThoughts.isEmpty()) return
            messages.add(
                ChatMessage(
                    id = "${conversationId}_assistant_${turnIndex++}",
                    conversationId = conversationId,
                    role = MessageRole.ASSISTANT,
                    content = assistantTexts.joinToString("\n\n").trim(),
                    thoughtText = assistantThoughts.joinToString("\n\n").trim().takeIf(String::isNotEmpty),
                    isStreaming = streaming,
                )
            )
            assistantTexts.clear()
            assistantThoughts.clear()
            streaming = false
        }

        for ((idx, step) in steps.withIndex()) {
            if (isUserStep(step)) {
                flushAssistant()
                val text = extractUserText(step)
                if (text.isNotEmpty()) {
                    messages.add(
                        ChatMessage(
                            id = "${conversationId}_user_$idx",
                            conversationId = conversationId,
                            role = MessageRole.USER,
                            content = text,
                            isStreaming = false,
                        )
                    )
                }
                continue
            }

            if (isActiveStep(step)) {
                streaming = true
            }
            step.optJSONObject("plannerResponse")?.str("thinking")?.trim()?.takeIf(String::isNotEmpty)?.let {
                assistantThoughts.add(it)
            }
            extractAssistantText(step)?.let { assistantTexts.add(it) }
            if (stepType(step) == TYPE_ERROR_MESSAGE || stepStatus(step) == STATUS_ERROR) {
                extractErrorMessage(step)?.let { errMsg ->
                    if (assistantTexts.none { it.contains(errMsg) }) {
                        assistantTexts.add(errMsg)
                    }
                }
            }
        }
        flushAssistant()
        return messages
    }
}
