package ai.antigem.data.agent.team

import ai.antigem.domain.model.AgentKind
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

internal fun parseAgentKind(raw: String): AgentKind? =
    AgentKind.entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) }

internal fun parseDeliveryMode(raw: String?): TeamDeliveryMode? {
    if (raw.isNullOrBlank()) return TeamDeliveryMode.QUEUE
    return TeamDeliveryMode.entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) }
}

internal fun JsonObject.stringArg(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull

internal fun JsonObject.booleanArg(key: String): Boolean? =
    (this[key] as? JsonPrimitive)?.booleanOrNull

internal fun JsonObject.targetSessionId(): String? =
    (stringArg("target_session_id") ?: stringArg("agent_id") ?: stringArg("session_id"))?.trim()?.takeIf { it.isNotBlank() }

private fun TeamProviderCapabilities.toJson(): JsonObject = buildJsonObject {
    put("read_only", supportsReadOnly)
    put("worktree", supportsWorktree)
    put("steer", supportsSteer)
    put("queue", supportsQueue)
    put("interrupt", supportsInterrupt)
    put("multi_hop", supportsMultiHop)
}

private fun clipHandoffContext(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.length <= TeamOrchestrator.MAX_HANDOFF_CONTEXT_CHARS) return trimmed
    return trimmed.take(TeamOrchestrator.MAX_HANDOFF_CONTEXT_CHARS - 14).trimEnd() + " … [truncated]"
}

internal fun formatHandoffContext(element: kotlinx.serialization.json.JsonElement?): String? {
    if (element == null) return null
    val formatted = when (element) {
        is JsonPrimitive -> element.takeIf { it.isString }?.contentOrNull?.trim()?.takeIf { it.isNotBlank() }
        is JsonObject -> buildString {
            fun appendField(label: String, key: String) {
                val value = element[key] ?: return
                when (value) {
                    is JsonPrimitive -> value.contentOrNull?.trim()?.takeIf { it.isNotBlank() }?.let {
                        if (isNotEmpty()) append("\n")
                        append("$label: $it")
                    }
                    is JsonArray -> {
                        val items = value.mapNotNull { item ->
                            (item as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotBlank)
                                ?: item.toString().trim().takeIf { it.isNotBlank() && it != "null" }
                        }
                        if (items.isNotEmpty()) {
                            if (isNotEmpty()) append("\n")
                            append("$label:\n")
                            items.forEach { append("- $it\n") }
                            setLength(length - 1)
                        }
                    }
                    else -> value.toString().trim().takeIf { it.isNotBlank() && it != "null" }?.let {
                        if (isNotEmpty()) append("\n")
                        append("$label: $it")
                    }
                }
            }
            appendField("Summary", "summary")
            appendField("Decisions", "decisions")
            appendField("Relevant Files", "files")
            appendField("Constraints", "constraints")
            appendField("Open Questions", "open_questions")
            val knownKeys = setOf("summary", "decisions", "files", "constraints", "open_questions")
            for ((k, v) in element) {
                if (k !in knownKeys) {
                    val rendered = (v as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotBlank() }
                        ?: v.toString().trim().takeIf { it.isNotBlank() && it != "null" }
                    if (rendered != null) {
                        if (isNotEmpty()) append("\n")
                        append("$k: $rendered")
                    }
                }
            }
        }.trim().takeIf { it.isNotBlank() }
        else -> null
    }
    return formatted?.let(::clipHandoffContext)
}

internal fun TeamMemberProfile.toJson(): JsonObject = buildJsonObject {
    put("id", id)
    put("display_name", displayName)
    put("agent_kind", agentKind.name)
    put("model_id", modelId)
    put("role_description", roleDescription)
    put("available", available)
    put("capabilities", capabilities.toJson())
    if (roleInstructions.isNotBlank()) put("has_role_instructions", true)
    if (!acpProviderId.isNullOrBlank()) put("acp_provider_id", acpProviderId)
}

internal fun TeamSessionNode.toJson(): JsonObject = buildJsonObject {
    put("session_id", sessionId)
    if (parentSessionId != null) put("parent_session_id", parentSessionId)
    put("root_session_id", rootSessionId)
    attempt?.let {
        put("task_id", it.taskId)
        put("attempt_id", it.attemptId)
        put("result_delivery", it.delivery.name)
    }
    put("depth", depth)
    put("profile_id", profileId)
    put("agent_kind", agentKind.name)
    put("model_id", modelId)
    put("title", title)
    if (parentSessionId != null) {
        put("role_instructions", roleInstructions)
        put("capabilities", capabilities.toJson())
    }
    if (worktreePath != null) put("worktree_path", worktreePath)
    put("read_only", readOnly)
    put("status", status.name)
    put("last_summary", lastSummary)
    put("turn_count", turnCount)
    put("created_at_ms", createdAtMs)
    put("updated_at_ms", updatedAtMs)
}
