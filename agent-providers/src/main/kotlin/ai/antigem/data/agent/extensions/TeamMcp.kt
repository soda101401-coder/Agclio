package ai.antigem.data.agent.extensions

import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.RustPublicServices.TeamMcpEndpoint
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.AgentKind
import android.content.Context
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.net.URI

/** Built-in MCP registration for native multi-agent team orchestration. */
internal const val AGCLIO_TEAM_MCP_NAME = "agclio-team"

/** Session-scoped MCP server key for backends that share a global MCP registry (AGY Hub, OpenCode). */
internal fun scopedTeamMcpName(actorId: String): String {
    val suffix = actorId.filter { it.isLetterOrDigit() }.take(8).ifBlank { "session" }
    return "$AGCLIO_TEAM_MCP_NAME-$suffix"
}

private const val TEAM_PROJECTION_ID = "00000000000000000000000000000001"

/**
 * Reuse the existing native MCP projection rules for the built-in team service.
 * The endpoint is resolved by the caller so this helper stays pure and testable.
 */
internal fun teamMcpConfig(endpoint: TeamMcpEndpoint, agent: AgentKind): JsonObject =
    nativeMcpConfig(
        SharedMcpDefinition(
            name = "team",
            url = endpoint.url,
            headers = endpoint.headers,
            id = TEAM_PROJECTION_ID,
        ),
        agent,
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
    listOf("url", "serverUrl").mapNotNull { (actual[it] as? JsonPrimitive)?.contentOrNull }
        .any { raw ->
            runCatching { URI(raw) }.getOrNull()?.let { uri ->
                uri.scheme in setOf("http", "https") &&
                    uri.host in setOf("127.0.0.1", "localhost", "::1", "[::1]") &&
                    uri.path.trimEnd('/') == "/api/mcp/team"
            } == true
        }

internal sealed interface TeamMcpAction {
    data object NoOp : TeamMcpAction
    data object Remove : TeamMcpAction
    data class Upsert(val endpoint: TeamMcpEndpoint, val replacing: Boolean) : TeamMcpAction
}

/**
 * Pure reconciliation policy shared by local native Agent backends (Codex, OpenCode, Claude, DSH)
 * so attachment, refresh, conflict protection, and removal rules stay in a single place.
 */
internal inline fun planTeamMcpAction(
    agent: AgentKind,
    shouldAttach: Boolean,
    existingPresent: Boolean,
    existingConfig: JsonObject?,
    resolveEndpoint: () -> TeamMcpEndpoint?,
    isExistingEnabled: Boolean = true,
): TeamMcpAction {
    if (!shouldAttach) {
        return if (existingConfig != null && isExistingEnabled && teamMcpLooksLikeAgclio(existingConfig)) {
            TeamMcpAction.Remove
        } else {
            TeamMcpAction.NoOp
        }
    }
    if (existingConfig != null && !teamMcpLooksLikeAgclio(existingConfig)) {
        return TeamMcpAction.NoOp
    }
    if (existingConfig == null && existingPresent) {
        // An uninspectable same-name entry is not safe to replace.
        return TeamMcpAction.NoOp
    }
    val endpoint = resolveEndpoint() ?: return TeamMcpAction.NoOp
    if (existingConfig != null && isExistingEnabled && teamMcpMatches(endpoint, agent, existingConfig)) {
        return TeamMcpAction.NoOp
    }
    return TeamMcpAction.Upsert(endpoint = endpoint, replacing = existingConfig != null)
}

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
): Boolean {
    if (AuthPreferences.isRemoteEndpoint()) return false
    val action = planTeamMcpAction(
        agent = agent,
        shouldAttach = shouldAttach,
        existingPresent = existingPresent,
        existingConfig = existingConfig,
        isExistingEnabled = isExistingEnabled,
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
    )
    return when (action) {
        TeamMcpAction.NoOp -> false
        TeamMcpAction.Remove -> {
            onRemove(requireNotNull(existingConfig))
            true
        }
        is TeamMcpAction.Upsert -> {
            onUpsert(action.endpoint, action.replacing)
            true
        }
    }
}
