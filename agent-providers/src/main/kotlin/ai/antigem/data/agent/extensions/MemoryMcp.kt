package ai.antigem.data.agent.extensions

import ai.antigem.data.agent.acp.AcpPreferences
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.RustPublicServices.MemoryMcpEndpoint
import ai.antigem.data.memory.AgentMemory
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

/** The one built-in MCP registration shared by every local Agent host. */
internal const val AGCLIO_MEMORY_MCP_NAME = "agclio-memory"

private const val MEMORY_PROJECTION_ID = "00000000000000000000000000000000"

/**
 * Reuse the existing native MCP projection rules for the built-in memory service.
 * The endpoint is resolved by the caller so this helper stays pure and testable.
 */
internal fun memoryMcpConfig(endpoint: MemoryMcpEndpoint, agent: AgentKind): JsonObject =
    nativeMcpConfig(
        SharedMcpDefinition(
            name = "memory",
            url = endpoint.url,
            headers = endpoint.headers,
            id = MEMORY_PROJECTION_ID,
        ),
        agent,
    )

/** Standard ACP `session/new` representation of the same HTTP MCP server. */
internal fun memoryMcpAcpEntry(endpoint: MemoryMcpEndpoint): JsonObject = buildJsonObject {
    put("type", "http")
    put("name", AGCLIO_MEMORY_MCP_NAME)
    put("url", endpoint.url)
    put("headers", JsonArray(endpoint.headers.toSortedMap().map { (name, value) ->
        buildJsonObject {
            put("name", name)
            put("value", value)
        }
    }))
}

/** Only an exact endpoint/configuration match is managed by Agclio. */
internal fun memoryMcpMatches(endpoint: MemoryMcpEndpoint, agent: AgentKind, actual: JsonObject): Boolean =
    matchesMcpConfig(memoryMcpConfig(endpoint, agent), actual)

/** A stale Agclio loopback registration may be refreshed; an unrelated same-name server may not. */
internal fun memoryMcpLooksLikeAgclio(actual: JsonObject): Boolean =
    listOf("url", "serverUrl").mapNotNull { (actual[it] as? JsonPrimitive)?.contentOrNull }
        .any { raw ->
            runCatching { URI(raw) }.getOrNull()?.let { uri ->
                uri.scheme in setOf("http", "https") &&
                    uri.host in setOf("127.0.0.1", "localhost", "::1", "[::1]") &&
                    uri.path.trimEnd('/') == "/api/mcp/memory"
            } == true
        }

internal sealed interface MemoryMcpAction {
    data object NoOp : MemoryMcpAction
    data object Remove : MemoryMcpAction
    data class Upsert(val endpoint: MemoryMcpEndpoint, val replacing: Boolean) : MemoryMcpAction
}

/**
 * Pure reconciliation policy shared by local native Agent backends (Codex, OpenCode, Claude, DSH)
 * so attachment, refresh, conflict protection, and removal rules stay in a single place.
 */
internal inline fun planMemoryMcpAction(
    agent: AgentKind,
    shouldAttach: Boolean,
    existingPresent: Boolean,
    existingConfig: JsonObject?,
    resolveEndpoint: () -> MemoryMcpEndpoint?,
    isExistingEnabled: Boolean = true,
): MemoryMcpAction {
    if (!shouldAttach) {
        return if (existingConfig != null && isExistingEnabled && memoryMcpLooksLikeAgclio(existingConfig)) {
            MemoryMcpAction.Remove
        } else {
            MemoryMcpAction.NoOp
        }
    }
    if (existingConfig != null && !memoryMcpLooksLikeAgclio(existingConfig)) {
        return MemoryMcpAction.NoOp
    }
    if (existingConfig == null && existingPresent) {
        // An uninspectable same-name entry is not safe to replace.
        return MemoryMcpAction.NoOp
    }
    val endpoint = resolveEndpoint() ?: return MemoryMcpAction.NoOp
    if (existingConfig != null && isExistingEnabled && memoryMcpMatches(endpoint, agent, existingConfig)) {
        return MemoryMcpAction.NoOp
    }
    return MemoryMcpAction.Upsert(endpoint = endpoint, replacing = existingConfig != null)
}

internal fun shouldAttachLocalMemoryMcp(context: Context, agent: AgentKind, force: Boolean = false): Boolean =
    force || AgentMemory.shouldAutoAttachMcp(agent, AcpPreferences.get(context).memoryMcpAutoInject)

/**
 * Shared local-memory MCP reconciler for native Agent backends.
 * Returns `true` when the backend's MCP configuration was modified.
 */
internal suspend fun reconcileLocalMemoryMcp(
    context: Context,
    agent: AgentKind,
    runtimeId: String? = RuntimeEnvironments.current(context).id,
    force: Boolean = false,
    existingPresent: Boolean,
    existingConfig: JsonObject?,
    isExistingEnabled: Boolean = true,
    onMissingEndpoint: (() -> Nothing)? = null,
    onRemove: suspend (JsonObject) -> Unit,
    onUpsert: suspend (endpoint: MemoryMcpEndpoint, replacing: Boolean) -> Unit,
): Boolean {
    if (AuthPreferences.isRemoteEndpoint()) return false
    val shouldAttach = shouldAttachLocalMemoryMcp(context, agent, force = force)
    val action = planMemoryMcpAction(
        agent = agent,
        shouldAttach = shouldAttach,
        existingPresent = existingPresent,
        existingConfig = existingConfig,
        isExistingEnabled = isExistingEnabled,
        resolveEndpoint = {
            val readOnly = AgentMemory.isMcpReadOnly(agent)
            RustPublicServices.localMemoryMcpEndpoint(context, runtimeId, readOnly = readOnly)
                ?: onMissingEndpoint?.invoke()
        },
    )
    return when (action) {
        MemoryMcpAction.NoOp -> false
        MemoryMcpAction.Remove -> {
            onRemove(requireNotNull(existingConfig))
            true
        }
        is MemoryMcpAction.Upsert -> {
            onUpsert(action.endpoint, action.replacing)
            true
        }
    }
}
