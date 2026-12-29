package com.agclio.data.agent.extensions

import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.remote.AndroidLocalBridgeServer
import com.agclio.data.webpreview.WebPreviewMcp
import com.agclio.domain.model.AgentKind
import android.content.Context
import android.provider.Settings
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject

internal const val WEB_PREVIEW_MCP_NAME = WebPreviewMcp.SERVER_NAME

private const val WEB_PREVIEW_BUILTIN_ID = "f418162530144069bc0b5933a3247ea2"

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
internal suspend fun resolveLocalWebPreviewMcpEndpoint(context: Context, startIfNeeded: Boolean = true): WebPreviewMcpEndpoint? {
    if (AuthPreferences.isRemoteEndpoint()) return null
    val bridge = AndroidLocalBridgeServer.instance
    var port = bridge.listeningPort()
    if (port == null && startIfNeeded) {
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

/** Project the host's actual endpoint through the same Rust-owned shared catalog. */
suspend fun SharedMcpManager.syncWebPreviewMcp(context: Context, targetAgents: Set<AgentKind>): Boolean {
    if (!shouldAttachLocalWebPreviewMcp(context)) return true
    val endpoint = resolveLocalWebPreviewMcpEndpoint(context, startIfNeeded = false) ?: return false
    return reconcileBuiltin(WEB_PREVIEW_MCP_NAME, WEB_PREVIEW_BUILTIN_ID, endpoint.url, endpoint.headers, targetAgents)
}
