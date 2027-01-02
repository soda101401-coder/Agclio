package com.agclio.data.agent.extensions

import com.agclio.data.local.RustPublicServices.TeamMcpEndpoint
import com.agclio.domain.model.AgentKind
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Built-in MCP registration for native multi-agent team orchestration. */
internal const val AGCLIO_TEAM_MCP_NAME = "agclio-team"

/** Session-scoped MCP server key for backends that share a global MCP registry (AGY Hub, OpenCode). */
internal fun scopedTeamMcpName(actorId: String): String {
    val suffix = actorId.filter { it.isLetterOrDigit() }.take(8).ifBlank { "session" }
    return "$AGCLIO_TEAM_MCP_NAME-$suffix"
}

private const val TEAM_PROJECTION_ID = "00000000000000000000000000000001"
private const val TEAM_MCP_PATH = "/api/mcp/team"

/**
 * Reuse the existing native MCP projection rules for the built-in team service.
 * The endpoint is resolved by the caller so this helper stays pure and testable.
 */
internal fun teamMcpConfig(endpoint: TeamMcpEndpoint, agent: AgentKind): JsonObject =
    localMcpConfig(
        name = "team",
        projectionId = TEAM_PROJECTION_ID,
        url = endpoint.url,
        headers = endpoint.headers,
        agent = agent,
    )

/** Standard ACP `session/new` representation of the same HTTP MCP server. */
internal fun teamMcpAcpEntry(endpoint: TeamMcpEndpoint): JsonObject = buildJsonObject {
    put("type", "http")
    put("name", AGCLIO_TEAM_MCP_NAME)
    put("url", endpoint.url)
    put("headers", JsonArray(endpoint.headers.toSortedMap().map { (name, value) ->
        buildJsonObject {
            put("name", name)
            put("value", value)
        }
    }))
}

/** Only an exact endpoint/configuration match is managed by Agclio. */
internal fun teamMcpMatches(endpoint: TeamMcpEndpoint, agent: AgentKind, actual: JsonObject): Boolean =
    matchesMcpConfig(teamMcpConfig(endpoint, agent), actual)

/** A stale Agclio loopback registration may be refreshed; an unrelated same-name server may not. */
internal fun teamMcpLooksLikeAgclio(actual: JsonObject): Boolean =
    looksLikeAgclioLoopbackMcp(actual, TEAM_MCP_PATH)
