package com.agclio.data.agent.team

import android.content.Context
import com.agclio.data.agent.extensions.AGCLIO_NOVEL_MEMORY_MCP_NAME
import com.agclio.data.agent.extensions.AGCLIO_VIDEO_MCP_NAME
import com.agclio.data.agent.extensions.novelMemoryMcpConfig
import com.agclio.data.agent.extensions.videoMcpConfig
import com.agclio.data.local.RustPublicServices
import com.agclio.domain.model.AgentKind
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Normalizes a team member's profile ID into the `x-agclio-novel-role` lock header value. */
internal fun resolveNovelLockedRole(profileId: String?): String? =
    profileId?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }

/** Explicit work entrypoints use their real local service, not a global config side effect. */
internal suspend fun workflowMcpEntry(
    context: Context,
    kind: AgentKind,
    surface: TeamWorkSurface?,
    lockedRole: String? = null,
): Pair<String, JsonObject>? = when (surface) {
    TeamWorkSurface.VIDEO -> AGCLIO_VIDEO_MCP_NAME to videoMcpConfig(
        RustPublicServices.localVideoMcpEndpoint(context) ?: error("Video Studio MCP is unavailable"),
        kind,
    )
    TeamWorkSurface.NOVEL -> AGCLIO_NOVEL_MEMORY_MCP_NAME to novelMemoryMcpConfig(
        RustPublicServices.localNovelMemoryMcpEndpoint(
            context,
            lockedRole = resolveNovelLockedRole(lockedRole),
        ) ?: error("Novel Memory MCP is unavailable"),
        kind,
    )
    null -> null
}

/** Codex itself reports failure if an explicitly required service cannot initialize. */
internal fun requiredCodexWorkflow(entry: Pair<String, JsonObject>): Pair<String, JsonObject> =
    "mcp_servers.${entry.first}" to JsonObject(entry.second + mapOf(
        "required" to JsonPrimitive(true),
        "enabled" to JsonPrimitive(true),
    ))
