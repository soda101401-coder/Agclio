package ai.antigem.data.agent.codex

import ai.antigem.data.remote.AndroidAutomationMcpPreset
import ai.antigem.data.remote.AndroidPhoneReadScope
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Only an existing, exact in-app preset qualifies; explicit native settings keep precedence. */
internal fun phoneReadOverrides(server: JsonObject, url: String, deviceId: String, scope: String): JsonObject? {
    val tool = AndroidPhoneReadScope.TOOL
    val headers = server["http_headers"] as? JsonObject ?: return null
    if (server["url"] != JsonPrimitive(url) || deviceId.isBlank() ||
        headers.size != 1 || headers.entries.single().let { (key, value) ->
            !key.equals(AndroidAutomationMcpPreset.DEVICE_HEADER, ignoreCase = true) || value != JsonPrimitive(deviceId)
        } ||
        listOf("command", "bearer_token_env_var", "env_http_headers", "oauth", "environment", "environment_id").any { server[it] != null && server[it] != JsonNull } ||
        server["enabled"] == JsonPrimitive(false) ||
        server["default_tools_approval_mode"]?.let { it != JsonNull } == true) return null
    val tools = server["tools"]?.takeUnless { it == JsonNull }
    if (tools != null && tools !is JsonObject) return null
    val existing = tools?.get(tool)?.takeUnless { it == JsonNull }
    if (existing != null && (existing !is JsonObject || existing["approval_mode"]?.let { it != JsonNull } == true)) return null
    val enabled = server["enabled_tools"] as? JsonArray
    val disabled = server["disabled_tools"] as? JsonArray
    if (disabled?.contains(JsonPrimitive(tool)) == true || (enabled != null && JsonPrimitive(tool) !in enabled)) return null
    val prefix = "mcp_servers.${AndroidAutomationMcpPreset.SERVER}"
    return buildJsonObject {
        put("$prefix.tools.$tool.approval_mode", "approve")
        put("$prefix.http_headers.${AndroidPhoneReadScope.HEADER}", scope)
    }
}
