package com.agclio.data.agent.dsh

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Native Team work inherits the provider default; Dot WORK uses DSH's
 * native full-access preset. Explicit read-only work and isolated IM retain read-only. */
internal fun buildDshTeamDraft(
    readOnly: Boolean,
    dotImMode: Boolean,
    agentPreset: String?,
    model: String,
    reasoningEffort: String?,
    autonomousDotWork: Boolean = false,
): JsonObject = buildJsonObject {
    if (readOnly || dotImMode) put("permissionPreset", "read-only")
    else if (autonomousDotWork) put("permissionPreset", "danger-full-access")
    agentPreset?.let { put("agentPreset", it) }
    if (model.isNotBlank()) {
        put("reasoningModel", model)
        reasoningEffort?.let { put("reasoningEffort", it) }
    }
}
