package com.agclio.data.agent.extensions

import android.content.Context
import com.agclio.data.local.RustPublicServices
import com.agclio.data.local.RustPublicServices.NovelMemoryMcpEndpoint
import com.agclio.domain.model.AgentKind
import java.net.URI
import kotlinx.coroutines.CancellationException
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

private fun isLoopbackNovelMemoryUrl(url: String): Boolean {
    val uri = runCatching { URI(url) }.getOrNull() ?: return false
    return uri.host in setOf("127.0.0.1", "localhost", "[::1]", "::1") &&
        uri.path?.trimEnd('/') == NOVEL_MEMORY_MCP_PATH
}

/**
 * Syncs the built-in `/api/mcp/novel-memory` MCP across enabled local native backends
 * (Claude, OpenCode, AGY) plus generic ACP providers via [SharedMcpManager].
 * Codex and DSH manage their own native attachment to avoid duplicate server entries.
 */
suspend fun SharedMcpManager.syncNovelMemoryMcp(
    context: Context,
    targetAgents: Set<AgentKind>,
): Boolean {
    if (!RustPublicServices.hasActiveCapability("novel-memory-v1")) return true
    val endpoint = RustPublicServices.localNovelMemoryMcpEndpoint(context) ?: return false
    val snap = snapshot()
    val existing = snap.definitions.firstOrNull {
        it.name == AGCLIO_NOVEL_MEMORY_MCP_NAME || isLoopbackNovelMemoryUrl(it.url)
    }
    if (existing != null && !isLoopbackNovelMemoryUrl(existing.url)) return true

    var def = existing
    var currentSnap = snap
    if (existing != null && (existing.url != endpoint.url || existing.headers != endpoint.headers)) {
        val currentStates = currentSnap.states[existing.id].orEmpty()
        for ((agent, state) in currentStates) {
            if (state != SharedMcpState.ASSIGNED && state != SharedMcpState.PENDING_SESSION) continue
            try {
                assign(existing.id, agent, false)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return false
            }
        }
        if (existing.id in currentSnap.acpAssigned) {
            try {
                assignGenericAcp(existing.id, false)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return false
            }
        }
        val updated = existing.copy(url = endpoint.url, headers = endpoint.headers, assignments = emptySet())
        try {
            replace(updated)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return false
        }
        def = updated
        currentSnap = snapshot()
    }
    if (def == null) {
        val created = SharedMcpDefinition(
            name = AGCLIO_NOVEL_MEMORY_MCP_NAME,
            url = endpoint.url,
            headers = endpoint.headers,
        )
        try {
            add(created)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return false
        }
        def = created
    }
    val activeDef = checkNotNull(def)
    val diskTargets = buildSet {
        addAll(targetAgents)
        remove(AgentKind.CODEX)
        remove(AgentKind.DSH)
        if (currentSnap.nativeAgyScope) remove(AgentKind.AGY)
    }
    val currentStates = currentSnap.states[activeDef.id].orEmpty()
    var failed = false
    for (agent in diskTargets) {
        val state = currentStates[agent]
        if (state == SharedMcpState.ASSIGNED || state == SharedMcpState.PENDING_SESSION) continue
        try {
            assign(activeDef.id, agent, true)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        }
    }
    if (activeDef.id !in currentSnap.acpAssigned) {
        try {
            assignGenericAcp(activeDef.id, true)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        }
    }
    return !failed
}
