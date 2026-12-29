package com.agclio.data.agent.extensions

import android.content.Context
import com.agclio.data.local.RustPublicServices
import com.agclio.data.local.RustPublicServices.NovelMemoryMcpEndpoint
import com.agclio.domain.model.AgentKind
import kotlinx.serialization.json.JsonObject

/** Built-in MCP registration for Agclio's 5-layer novel memory engine (`/api/mcp/novel-memory`). */
internal const val AGCLIO_NOVEL_MEMORY_MCP_NAME = "agclio-novel-memory"

private const val NOVEL_MEMORY_PROJECTION_ID = "00000000000000000000000000000002"
private const val NOVEL_MEMORY_MCP_PATH = "/api/mcp/novel-memory"

internal fun novelMemoryMcpConfig(endpoint: NovelMemoryMcpEndpoint, agent: AgentKind): JsonObject =
    localMcpConfig(
        name = "novel-memory",
        projectionId = NOVEL_MEMORY_PROJECTION_ID,
        url = endpoint.url,
        headers = endpoint.headers,
        agent = agent,
    )

internal fun novelMemoryMcpMatches(endpoint: NovelMemoryMcpEndpoint, agent: AgentKind, actual: JsonObject): Boolean =
    matchesMcpConfig(novelMemoryMcpConfig(endpoint, agent), actual)

internal suspend fun reconcileLocalNovelMemoryMcp(
    context: Context,
    agent: AgentKind,
    lockedRole: String? = null,
    existingPresent: Boolean,
    existingConfig: JsonObject?,
    isExistingEnabled: Boolean = true,
    onRemove: suspend (JsonObject) -> Unit,
    onUpsert: suspend (endpoint: NovelMemoryMcpEndpoint, replacing: Boolean) -> Unit,
): Boolean = reconcileLocalMcp(
    shouldAttach = RustPublicServices.hasActiveCapability("novel-memory-v1"),
    existingPresent = existingPresent,
    existingConfig = existingConfig,
    expectedPath = NOVEL_MEMORY_MCP_PATH,
    isExistingEnabled = isExistingEnabled,
    matches = { endpoint, actual -> novelMemoryMcpMatches(endpoint, agent, actual) },
    resolveEndpoint = {
        RustPublicServices.localNovelMemoryMcpEndpoint(context, lockedRole = lockedRole)
    },
    onRemove = { onRemove(it) },
    onUpsert = { endpoint, replacing -> onUpsert(endpoint, replacing) },
)

/** Global app-owned registration. Native session-scoped workflow attachments stay separate. */
suspend fun SharedMcpManager.syncNovelMemoryMcp(
    context: Context,
    targetAgents: Set<AgentKind>,
): Boolean {
    if (!RustPublicServices.hasActiveCapability("novel-memory-v1")) return true
    val endpoint = RustPublicServices.localNovelMemoryMcpEndpoint(context) ?: return false
    return reconcileBuiltin(AGCLIO_NOVEL_MEMORY_MCP_NAME, NOVEL_BUILTIN_ID, endpoint.url, endpoint.headers, targetAgents)
}
