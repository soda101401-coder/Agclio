package com.agclio.data.agent.extensions

import android.content.Context
import com.agclio.data.local.RustPublicServices
import com.agclio.data.local.RustPublicServices.VideoMcpEndpoint
import com.agclio.domain.model.AgentKind
import kotlinx.serialization.json.JsonObject

/** Built-in MCP registration for Agclio's local video studio engine (`/api/mcp/video`). */
internal const val AGCLIO_VIDEO_MCP_NAME = "agclio-video"

private const val VIDEO_PROJECTION_ID = "00000000000000000000000000000003"
private const val VIDEO_MCP_PATH = "/api/mcp/video"

internal fun videoMcpConfig(endpoint: VideoMcpEndpoint, agent: AgentKind): JsonObject =
    localMcpConfig(
        name = "video",
        projectionId = VIDEO_PROJECTION_ID,
        url = endpoint.url,
        headers = endpoint.headers,
        agent = agent,
    )

internal fun videoMcpMatches(endpoint: VideoMcpEndpoint, agent: AgentKind, actual: JsonObject): Boolean =
    matchesMcpConfig(videoMcpConfig(endpoint, agent), actual)

internal suspend fun reconcileLocalVideoMcp(
    context: Context,
    agent: AgentKind,
    existingPresent: Boolean,
    existingConfig: JsonObject?,
    isExistingEnabled: Boolean = true,
    onRemove: suspend (JsonObject) -> Unit,
    onUpsert: suspend (endpoint: VideoMcpEndpoint, replacing: Boolean) -> Unit,
): Boolean = if (existingPresent && !isExistingEnabled) false else reconcileLocalMcp(
    shouldAttach = RustPublicServices.hasActiveCapability("video-studio-v1"),
    existingPresent = existingPresent,
    existingConfig = existingConfig,
    expectedPath = VIDEO_MCP_PATH,
    isExistingEnabled = isExistingEnabled,
    matches = { endpoint, actual -> videoMcpMatches(endpoint, agent, actual) },
    resolveEndpoint = {
        RustPublicServices.localVideoMcpEndpoint(context)
    },
    onRemove = { onRemove(it) },
    onUpsert = { endpoint, replacing -> onUpsert(endpoint, replacing) },
)

/** Global app-owned registration. Native session-scoped workflow attachments stay separate. */
suspend fun SharedMcpManager.syncVideoMcp(
    context: Context,
    targetAgents: Set<AgentKind>,
): Boolean {
    if (!RustPublicServices.hasActiveCapability("video-studio-v1")) return true
    val endpoint = RustPublicServices.localVideoMcpEndpoint(context) ?: return false
    return reconcileBuiltin(AGCLIO_VIDEO_MCP_NAME, VIDEO_BUILTIN_ID, endpoint.url, endpoint.headers, targetAgents)
}
