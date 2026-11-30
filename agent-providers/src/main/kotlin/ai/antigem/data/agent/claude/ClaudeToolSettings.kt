package ai.antigem.data.agent.claude

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Narrow projection of Claude Code's documented native settings.json env block. */
internal object ClaudeToolSettings {
    fun systemRipgrep(settings: JsonObject, enabled: Boolean): JsonObject? {
        val raw = settings["env"]
        if (raw != null && raw !is JsonObject) return null
        val env = (raw as? JsonObject).orEmpty()
        val old = env["USE_BUILTIN_RIPGREP"]
        if (old != null && old != JsonPrimitive("0") && old != JsonPrimitive("1")) return null
        if (!enabled && old != JsonPrimitive("0")) return settings
        val next = if (enabled) env + ("USE_BUILTIN_RIPGREP" to JsonPrimitive("0"))
            else env - "USE_BUILTIN_RIPGREP"
        return JsonObject(settings + ("env" to JsonObject(next)))
    }
}
