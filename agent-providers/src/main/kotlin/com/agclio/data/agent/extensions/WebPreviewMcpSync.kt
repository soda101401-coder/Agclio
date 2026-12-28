package com.agclio.data.agent.extensions

import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.remote.AndroidLocalBridgeServer
import com.agclio.data.webpreview.WebPreviewMcp
import com.agclio.domain.model.AgentKind
import android.content.Context
import android.provider.Settings
import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject

internal const val WEB_PREVIEW_MCP_NAME = WebPreviewMcp.SERVER_NAME

private const val WEB_PREVIEW_PROJECTION_ID = "00000000000000000000000000000002"

internal data class WebPreviewMcpEndpoint(
    val url: String,
    val headers: Map<String, String>,
)

/** Built-in controllable browser MCP is always enabled for local sessions (no manual toggle). */
internal fun shouldAttachLocalWebPreviewMcp(@Suppress("UNUSED_PARAMETER") context: Context): Boolean {
    return !AuthPreferences.isRemoteEndpoint()
}

/**
 * Ensures the local Android bridge is running and returns the loopback `/web-preview`
 * endpoint with `X-Device-Id` authentication when bound.
 */
internal suspend fun resolveLocalWebPreviewMcpEndpoint(context: Context): WebPreviewMcpEndpoint? {
    if (AuthPreferences.isRemoteEndpoint()) return null
    val bridge = AndroidLocalBridgeServer.instance
    var port = bridge.listeningPort()
    if (port == null) {
        bridge.start(context)
        for (attempt in 0 until 30) {
            delay(50)
            port = bridge.listeningPort()
            if (port != null) break
        }
    }
    val livePort = port ?: return null
    val deviceId = try {
        Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID).orEmpty()
    } catch (_: Exception) {
        ""
    }
    val headers = if (deviceId.isNotBlank()) mapOf("X-Device-Id" to deviceId) else emptyMap()
    return WebPreviewMcpEndpoint(
        url = "http://127.0.0.1:$livePort${WebPreviewMcp.PATH}",
        headers = headers,
    )
}

internal fun webPreviewMcpConfig(endpoint: WebPreviewMcpEndpoint, agent: AgentKind): JsonObject =
    localMcpConfig(
        name = WEB_PREVIEW_MCP_NAME,
        projectionId = WEB_PREVIEW_PROJECTION_ID,
        url = endpoint.url,
        headers = endpoint.headers,
        agent = agent,
    )

internal fun webPreviewMcpMatches(endpoint: WebPreviewMcpEndpoint, agent: AgentKind, actual: JsonObject): Boolean =
    matchesMcpConfig(webPreviewMcpConfig(endpoint, agent), actual)

/** Only Agclio-managed loopback `/web-preview` registrations may be refreshed or removed. */
internal fun webPreviewMcpLooksLikeAgclio(actual: JsonObject): Boolean =
    looksLikeAgclioLoopbackMcp(actual, WebPreviewMcp.PATH)

internal suspend fun reconcileLocalWebPreviewMcp(
    context: Context,
    agent: AgentKind,
    existingPresent: Boolean,
    existingConfig: JsonObject?,
    isExistingEnabled: Boolean = true,
    onRemove: suspend (JsonObject) -> Unit,
    onUpsert: suspend (endpoint: WebPreviewMcpEndpoint, replacing: Boolean) -> Unit,
): Boolean = reconcileLocalMcp(
    shouldAttach = shouldAttachLocalWebPreviewMcp(context),
    existingPresent = existingPresent,
    existingConfig = existingConfig,
    expectedPath = WebPreviewMcp.PATH,
    isExistingEnabled = isExistingEnabled,
    matches = { endpoint, actual -> webPreviewMcpMatches(endpoint, agent, actual) },
    resolveEndpoint = { resolveLocalWebPreviewMcpEndpoint(context) },
    onRemove = { onRemove(it) },
    onUpsert = { endpoint, replacing -> onUpsert(endpoint, replacing) },
)


private fun isLoopbackWebPreviewUrl(url: String): Boolean {
    val uri = runCatching { URI(url) }.getOrNull() ?: return false
    return uri.host in setOf("127.0.0.1", "localhost", "[::1]", "::1") &&
        uri.path?.trimEnd('/') == WebPreviewMcp.PATH
}

/**
 * Syncs the built-in `/web-preview` controllable browser MCP across enabled local native
 * backends (Claude, OpenCode, AGY) plus generic ACP providers via [SharedMcpManager].
 * Codex and DSH manage their own native attachment to avoid duplicate server entries.
 */
suspend fun SharedMcpManager.syncWebPreviewMcp(
    context: Context,
    targetAgents: Set<AgentKind>,
): Boolean {
    if (!shouldAttachLocalWebPreviewMcp(context)) return true
    val endpoint = resolveLocalWebPreviewMcpEndpoint(context) ?: return false
    val snap = snapshot()
    val existing = snap.definitions.firstOrNull {
        it.name == WEB_PREVIEW_MCP_NAME || isLoopbackWebPreviewUrl(it.url)
    }
    if (existing != null && !isLoopbackWebPreviewUrl(existing.url)) return true

    var def = existing
    var currentSnap = snap
    if (existing != null && (existing.url != endpoint.url || existing.headers != endpoint.headers)) {
        if (!detachWebPreviewDefinition(existing, currentSnap)) return false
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
            name = WEB_PREVIEW_MCP_NAME,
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
    val after = snapshot()
    val states = after.states[activeDef.id].orEmpty()
    val pending = diskTargets.any { agent ->
        val state = states[agent]
        state != SharedMcpState.ASSIGNED && state != SharedMcpState.PENDING_SESSION
    }
    return !failed && !pending && activeDef.id in after.acpAssigned
}

private suspend fun SharedMcpManager.detachWebPreviewDefinition(
    def: SharedMcpDefinition,
    snap: SharedMcpSnapshot,
): Boolean {
    var complete = true
    for (agent in assignedAgents(def)) {
        try {
            assign(def.id, agent, false)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            complete = false
        }
    }
    if (def.id in snap.acpAssigned) {
        try {
            assignGenericAcp(def.id, false)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            complete = false
        }
    }
    val after = snapshot()
    val latest = after.definitions.firstOrNull { it.id == def.id }
    return complete && latest != null && latest.assignments.isEmpty() && def.id !in after.acpAssigned
}
