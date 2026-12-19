package ai.antigem.data.agent.codex

import ai.antigem.data.agent.opencode.o
import ai.antigem.data.agent.opencode.obj
import ai.antigem.data.local.RustCodexRuntime
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Session overrides use the effective native config, including workspace MCP servers. */
internal suspend fun CodexBridgeClient.dotPureChatConfig(
    binding: RustCodexRuntime.Binding?,
    cwd: String?,
): Result<JsonObject> = runCatching {
    val effective = rpc("config/read", buildJsonObject {
        put("includeLayers", false)
        cwd?.let { put("cwd", it) }
    }, binding = binding).getOrThrow().obj().o("config") ?: error("Codex configuration is unavailable")
    buildJsonObject {
        put("features.shell_tool", false)
        put("web_search", "disabled")
        put("mcp_servers", buildJsonObject {
            effective.o("mcp_servers")?.keys?.forEach { name ->
                put(name, buildJsonObject { put("enabled", false) })
            }
        })
    }
}
