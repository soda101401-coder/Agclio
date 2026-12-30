package com.agclio.data.agent.dsh

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Team work inherits the native DSH default. Only explicit read-only work
 * and isolated IM sessions select the existing native read-only preset. */
internal fun buildDshTeamDraft(
    readOnly: Boolean,
    dotImMode: Boolean,
    agentPreset: String?,
    model: String,
    reasoningEffort: String?,
): JsonObject = buildJsonObject {
    if (readOnly || dotImMode) put("permissionPreset", "read-only")
    agentPreset?.let { put("agentPreset", it) }
    if (model.isNotBlank()) {
        put("reasoningModel", model)
        reasoningEffort?.let { put("reasoningEffort", it) }
    }
}
