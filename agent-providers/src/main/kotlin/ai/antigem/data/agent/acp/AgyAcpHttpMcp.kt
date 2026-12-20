package ai.antigem.data.agent.acp

import ai.antigem.data.agent.acp.AcpChatBackend.Companion.str
import ai.antigem.data.agent.extensions.AGCLIO_MEMORY_MCP_NAME
import ai.antigem.data.agent.extensions.AGCLIO_TEAM_MCP_NAME
import ai.antigem.data.agent.extensions.WEB_PREVIEW_MCP_NAME
import ai.antigem.data.agent.extensions.memoryMcpAcpEntry
import ai.antigem.data.agent.extensions.resolveLocalWebPreviewMcpEndpoint
import ai.antigem.data.agent.extensions.shouldAttachLocalWebPreviewMcp
import ai.antigem.data.agent.extensions.teamMcpAcpEntry
import ai.antigem.data.agent.extensions.webPreviewMcpAcpEntry
import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.memory.AgentMemory
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.AgentKind
import ai.antigem.protocol.acp.AcpClient
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/** AGY manages its own native MCP configuration. Generic ACP assignments are not AGY grants. */
internal suspend fun AcpChatBackend.agyHttpMcpServers(
    provider: AcpProvider,
    agent: AgentKind,
    client: AcpClient,
    runtimeId: String,
    readOnly: Boolean,
    teamMcpEndpoint: RustPublicServices.TeamMcpEndpoint?,
): JsonArray {
    if (readOnly || AuthPreferences.isRemoteEndpoint() || AuthPreferences.currentRemoteMode ||
        !client.supportsHttpMcp) return JsonArray(emptyList())

    val entries = filterAgyHttpMcpServers(provider.mcpServers, supportsHttp = true).toMutableList()
    fun hasName(name: String) = entries.any { (it as? JsonObject)?.str("name") == name }
    if (AgentMemory.shouldAutoAttachMcp(agent, AcpPreferences.get(app).memoryMcpAutoInject) &&
        !hasName(AGCLIO_MEMORY_MCP_NAME)) {
        val endpoint = RustPublicServices.localMemoryMcpEndpoint(app, runtimeId, readOnly = AgentMemory.isMcpReadOnly(agent))
        if (endpoint != null) entries.add(memoryMcpAcpEntry(endpoint))
    }
    if (teamMcpEndpoint != null && !hasName(AGCLIO_TEAM_MCP_NAME)) {
        entries.add(teamMcpAcpEntry(teamMcpEndpoint))
    }
    if (shouldAttachLocalWebPreviewMcp(app) && !hasName(WEB_PREVIEW_MCP_NAME)) {
        resolveLocalWebPreviewMcpEndpoint(app)?.let { entries.add(webPreviewMcpAcpEntry(it)) }
    }
    return JsonArray(entries)
}

/**
 * AGY 1.5.26+ supports HTTP MCP forwarding when `mcpCapabilities.http == true`.
 * Forward only `type == "http"` entries with a non-blank `url`, omitting stdio MCPs
 * that AGY already manages natively via its own `mcp_config.json`.
 */
internal fun filterAgyHttpMcpServers(
    servers: JsonArray,
    supportsHttp: Boolean,
): JsonArray {
    if (!supportsHttp) return JsonArray(emptyList())
    val httpOnly = servers.mapNotNull { element ->
        val obj = element as? JsonObject ?: return@mapNotNull null
        val type = obj.str("type")
        val url = obj.str("url")
        if (type == "http" && !url.isNullOrBlank()) obj else null
    }
    return JsonArray(httpOnly)
}
