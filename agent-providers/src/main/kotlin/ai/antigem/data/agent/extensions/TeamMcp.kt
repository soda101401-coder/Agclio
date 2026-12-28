package ai.antigem.data.agent.extensions

import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.RustPublicServices.TeamMcpEndpoint
import ai.antigem.domain.model.AgentKind
import android.content.Context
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

internal inline fun planTeamMcpAction(
    agent: AgentKind,
    shouldAttach: Boolean,
    existingPresent: Boolean,
    existingConfig: JsonObject?,
    resolveEndpoint: () -> TeamMcpEndpoint?,
    isExistingEnabled: Boolean = true,
): LocalMcpAction<TeamMcpEndpoint> = planLocalMcpAction(
    shouldAttach = shouldAttach,
    existingPresent = existingPresent,
    existingConfig = existingConfig,
    expectedPath = TEAM_MCP_PATH,
    matches = { endpoint, actual -> teamMcpMatches(endpoint, agent, actual) },
    resolveEndpoint = resolveEndpoint,
    isExistingEnabled = isExistingEnabled,
)

/**
 * Shared local-team MCP reconciler for native Agent backends.
 * Returns `true` when the backend's MCP configuration was modified.
 */
internal suspend fun reconcileLocalTeamMcp(
    context: Context,
    agent: AgentKind,
    callerSessionId: String?,
    callerToken: String?,
    shouldAttach: Boolean = !callerSessionId.isNullOrBlank() && !callerToken.isNullOrBlank(),
    existingPresent: Boolean,
    existingConfig: JsonObject?,
    isExistingEnabled: Boolean = true,
    onMissingEndpoint: (() -> Nothing)? = null,
    onRemove: suspend (JsonObject) -> Unit,
    onUpsert: suspend (endpoint: TeamMcpEndpoint, replacing: Boolean) -> Unit,
): Boolean = reconcileLocalMcp(
    shouldAttach = shouldAttach,
    existingPresent = existingPresent,
    existingConfig = existingConfig,
    expectedPath = TEAM_MCP_PATH,
    isExistingEnabled = isExistingEnabled,
    matches = { endpoint, actual -> teamMcpMatches(endpoint, agent, actual) },
    resolveEndpoint = {
        val sessionId = callerSessionId?.takeIf { it.isNotBlank() }
        val token = callerToken?.takeIf { it.isNotBlank() }
        val resolved = if (sessionId != null && token != null) {
            RustPublicServices.localTeamMcpEndpoint(context, sessionId, token)
        } else {
            null
        }
        resolved ?: onMissingEndpoint?.invoke()
    },
    onRemove = { onRemove(it) },
    onUpsert = { endpoint, replacing -> onUpsert(endpoint, replacing) },
)
