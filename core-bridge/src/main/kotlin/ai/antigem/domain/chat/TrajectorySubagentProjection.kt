package ai.antigem.domain.chat

import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.PlanStepItem
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.domain.model.ToolCall
import exa.language_server_pb.Step
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private val HUB_SUBAGENT_TOOL_NAMES = setOf("invoke_subagent", "browser_subagent")
private const val HUB_UPDATE_STEPS_TOOL_NAME = "update_steps"
private val CONVERSATION_ID_REGEX = Regex(""""conversationId"\s*:\s*"([^"]+)"""")

internal fun isHubSubagentToolName(name: String): Boolean =
    name.trim().lowercase() in HUB_SUBAGENT_TOOL_NAMES

internal fun isHubStructuredInputToolName(name: String): Boolean {
    val lower = name.trim().lowercase()
    return lower in HUB_SUBAGENT_TOOL_NAMES || lower == HUB_UPDATE_STEPS_TOOL_NAME
}

internal fun extractHubSubagentInputRaw(
    step: Step,
    argsMap: Map<String, String>,
    argumentsJson: String?,
): String? {
    argumentsJson?.takeIf { it.isNotBlank() }?.let { return it }
    val invoke = step.invoke_subagent
    if (argsMap.isEmpty() && invoke == null) return null
    return buildJsonObject {
        argsMap.forEach { (k, v) -> put(k, v) }
        if (invoke != null) {
            invoke.subagent_name.takeIf { it.isNotBlank() && "Role" !in argsMap }?.let { put("Role", it) }
            invoke.prompt.takeIf { it.isNotBlank() && "Prompt" !in argsMap }?.let { put("Prompt", it) }
            invoke.conversation_id.takeIf { it.isNotBlank() && "conversationId" !in argsMap }?.let { put("conversationId", it) }
        }
    }.toString()
}

internal fun extractHubSubagentActivity(
    toolCall: ToolCall,
    id: String,
    sequence: Int,
    stepIndex: Int,
): StructuredBlock.SubagentActivity? {
    if (!isHubSubagentToolName(toolCall.name)) return null
    val input = toolCall.inputRaw?.let { raw ->
        runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
    }
    fun arg(vararg keys: String): String = keys.firstNotNullOfOrNull { key ->
        (input?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
    }.orEmpty()

    val childId = CONVERSATION_ID_REGEX.find(toolCall.output)?.groupValues?.getOrNull(1)
        ?.takeIf { it.isNotBlank() }
        ?: arg("conversationId", "conversation_id").takeIf { it.isNotBlank() }
    val role = arg("Role", "role", "subagent_name")
        .ifBlank { toolCall.command.takeIf { it.isNotBlank() && it != toolCall.name }.orEmpty() }
    val agentType = arg("TypeName", "type_name")
        .ifBlank { if (toolCall.name.equals("browser_subagent", ignoreCase = true)) "browser" else "" }
    val prompt = arg("Prompt", "prompt", "Task", "task")
    return StructuredBlock.SubagentActivity(
        id = id,
        sequence = sequence,
        status = ExecutionState.fromLegacyStatus(toolCall.status),
        nativeEventId = stepIndex.toString(),
        childConversationId = childId,
        role = role,
        agentType = agentType,
        taskPrompt = prompt,
        durationMs = toolCall.durationMs,
    )
}

internal fun extractHubUpdateStepsPlan(
    toolCall: ToolCall,
    id: String,
    sequence: Int,
    stepIndex: Int,
): StructuredBlock.PlanProgress? {
    if (!toolCall.name.equals(HUB_UPDATE_STEPS_TOOL_NAME, ignoreCase = true)) return null
    if (ExecutionState.fromLegacyStatus(toolCall.status) != ExecutionState.SUCCESS) return null
    val input = toolCall.inputRaw?.let { raw ->
        runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
    } ?: return null
    val rawSteps = input["steps"] as? JsonArray
        ?: (input["steps"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.let { encoded ->
            runCatching { Json.parseToJsonElement(encoded) as? JsonArray }.getOrNull()
        }
        ?: return null
    val steps = rawSteps.mapNotNull { entry ->
        val obj = entry as? JsonObject ?: return@mapNotNull null
        val title = (obj["title"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val rawStatus = (obj["status"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val stepStatus = when (rawStatus) {
            "done" -> "completed"
            null -> "unknown"
            else -> rawStatus
        }
        PlanStepItem(text = title, status = stepStatus)
    }
    val planStatus = if (steps.isEmpty() || steps.all { it.executionState == ExecutionState.SUCCESS }) {
        ExecutionState.SUCCESS
    } else ExecutionState.RUNNING
    return StructuredBlock.PlanProgress(
        id = id,
        sequence = sequence,
        status = planStatus,
        nativeEventId = stepIndex.toString(),
        steps = steps,
    )
}
