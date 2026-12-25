package ai.antigem.data.agent.dsh

import ai.antigem.protocol.dsh.DshModelSelection
import ai.antigem.protocol.dsh.DshProtocolException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal suspend fun selectDshAgentPreset(
    agentId: String, presetId: String, call: suspend (String, JsonObject) -> JsonElement,
): String {
    require(agentId.isNotBlank())
    val reply = call("agentPresets/select", buildJsonObject { put("agentId", agentId); put("agentPreset", presetId) })
    return reply.confirmedString() ?: throw DshProtocolException("agentPresets/select returned no agent preset")
}

internal fun decodeDshSelectedModel(reply: JsonObject?): DshModelSelection {
    val selected = reply?.get("selected") as? JsonObject
    val provider = selected?.get("provider").confirmedString()
    val model = selected?.get("model").confirmedString()
    if (provider == null || model == null) throw DshProtocolException("session/selectModel returned no selected model")
    return DshModelSelection(provider, model, selected?.get("reasoningEffort").confirmedString())
}

private fun JsonElement?.confirmedString(): String? =
    (this as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
