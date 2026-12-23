package ai.antigem.domain.chat

import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import exa.language_server_pb.CortexStepStatus
import exa.language_server_pb.CortexStepType
import exa.language_server_pb.Step

/**
 * Lightweight Wire-protobuf Step projection helper retained for offline `.antigem`
 * archive import/export fallback and live AGY Hub team child observation after
 * retiring the legacy Kotlin TrajectoryEngine.
 */
object ProtoStepTranscriptMapper {

    fun isUserStep(step: Step): Boolean =
        step.type == CortexStepType.CORTEX_STEP_TYPE_USER_INPUT || step.user_input != null

    fun isWaitingInteraction(step: Step): Boolean {
        val isTerminal = step.status == CortexStepStatus.CORTEX_STEP_STATUS_DONE ||
            step.status == CortexStepStatus.CORTEX_STEP_STATUS_CANCELED ||
            step.status == CortexStepStatus.CORTEX_STEP_STATUS_ERROR
        val isAskChoice = step.type == CortexStepType.CORTEX_STEP_TYPE_ASK_QUESTION ||
            step.metadata?.tool_call?.name == "ask_question" ||
            step.ask_question != null ||
            step.requested_interaction?.ask_question != null
        return step.status == CortexStepStatus.CORTEX_STEP_STATUS_WAITING ||
            step.requested_interaction != null ||
            (isAskChoice && !isTerminal)
    }

    fun isAskInputStep(step: Step): Boolean =
        step.type == CortexStepType.CORTEX_STEP_TYPE_ASK_QUESTION ||
            step.metadata?.tool_call?.name == "ask_question" ||
            step.ask_question != null ||
            step.requested_interaction?.ask_question != null

    fun isActiveStep(step: Step): Boolean =
        step.status == CortexStepStatus.CORTEX_STEP_STATUS_RUNNING ||
            step.status == CortexStepStatus.CORTEX_STEP_STATUS_PENDING ||
            step.status == CortexStepStatus.CORTEX_STEP_STATUS_GENERATING ||
            step.status == CortexStepStatus.CORTEX_STEP_STATUS_QUEUED

    fun extractUserText(step: Step): String {
        val input = step.user_input ?: return ""
        val joined = input.items
            .mapNotNull { it.text.takeIf(String::isNotBlank) }
            .joinToString("\n")
            .trim()
        return joined.ifBlank { input.query.trim() }
    }

    fun extractAssistantText(step: Step): String? {
        step.planner_response?.response?.trim()?.takeIf(String::isNotEmpty)?.let { return it }
        step.notify_user?.notification_content?.trim()?.takeIf(String::isNotEmpty)?.let { return it }
        return null
    }

    fun extractErrorMessage(step: Step): String? {
        val err = step.error_message?.error ?: step.error ?: return null
        return err.user_error_message.takeIf(String::isNotBlank)
            ?: err.model_error_message.takeIf(String::isNotBlank)
    }

    fun projectSteps(steps: List<Step>, conversationId: String): List<ChatMessage> {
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
            step.planner_response?.thinking?.trim()?.takeIf(String::isNotEmpty)?.let {
                assistantThoughts.add(it)
            }
            extractAssistantText(step)?.let { assistantTexts.add(it) }
            if (step.type == CortexStepType.CORTEX_STEP_TYPE_ERROR_MESSAGE ||
                step.status == CortexStepStatus.CORTEX_STEP_STATUS_ERROR
            ) {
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
