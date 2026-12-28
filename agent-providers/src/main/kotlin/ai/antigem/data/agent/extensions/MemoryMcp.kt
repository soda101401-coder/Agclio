package ai.antigem.data.agent.extensions

import ai.antigem.data.agent.acp.AcpPreferences
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.RustPublicServices.MemoryMcpEndpoint
import ai.antigem.data.memory.AgentMemory
import ai.antigem.domain.model.AgentKind
import android.content.Context
import kotlinx.serialization.json.JsonObject

/** The one built-in MCP registration shared by every local Agent host. */
internal const val AGCLIO_MEMORY_MCP_NAME = "agclio-memory"

private const val MEMORY_PROJECTION_ID = "00000000000000000000000000000000"
private const val MEMORY_MCP_PATH = "/api/mcp/memory"

/**
 * Reuse the existing native MCP projection rules for the built-in memory service.
 * The endpoint is resolved by the caller so this helper stays pure and testable.
 */
internal fun memoryMcpConfig(endpoint: MemoryMcpEndpoint, agent: AgentKind): JsonObject =
    localMcpConfig(
        name = "memory",
        projectionId = MEMORY_PROJECTION_ID,
        url = endpoint.url,
        headers = endpoint.headers,
        agent = agent,
    )

/** Only an exact endpoint/configuration match is managed by Agclio. */
internal fun memoryMcpMatches(endpoint: MemoryMcpEndpoint, agent: AgentKind, actual: JsonObject): Boolean =
    matchesMcpConfig(memoryMcpConfig(endpoint, agent), actual)

/** A stale Agclio loopback registration may be refreshed; an unrelated same-name server may not. */
internal fun memoryMcpLooksLikeAgclio(actual: JsonObject): Boolean =
    looksLikeAgclioLoopbackMcp(actual, MEMORY_MCP_PATH)

internal inline fun planMemoryMcpAction(
    agent: AgentKind,
    shouldAttach: Boolean,
    existingPresent: Boolean,
    existingConfig: JsonObject?,
    resolveEndpoint: () -> MemoryMcpEndpoint?,
    isExistingEnabled: Boolean = true,
): LocalMcpAction<MemoryMcpEndpoint> = planLocalMcpAction(
    shouldAttach = shouldAttach,
    existingPresent = existingPresent,
    existingConfig = existingConfig,
    expectedPath = MEMORY_MCP_PATH,
    matches = { endpoint, actual -> memoryMcpMatches(endpoint, agent, actual) },
    resolveEndpoint = resolveEndpoint,
    isExistingEnabled = isExistingEnabled,
)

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
): Boolean = reconcileLocalMcp(
    shouldAttach = shouldAttachLocalMemoryMcp(context, agent, force = force),
    existingPresent = existingPresent,
    existingConfig = existingConfig,
    expectedPath = MEMORY_MCP_PATH,
    isExistingEnabled = isExistingEnabled,
    matches = { endpoint, actual -> memoryMcpMatches(endpoint, agent, actual) },
    resolveEndpoint = {
        val readOnly = AgentMemory.isMcpReadOnly(agent)
        RustPublicServices.localMemoryMcpEndpoint(context, runtimeId, readOnly = readOnly)
            ?: onMissingEndpoint?.invoke()
    },
    onRemove = { onRemove(it) },
    onUpsert = { endpoint, replacing -> onUpsert(endpoint, replacing) },
)
