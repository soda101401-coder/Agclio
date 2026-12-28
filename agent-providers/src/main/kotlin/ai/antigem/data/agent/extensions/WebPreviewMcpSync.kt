package ai.antigem.data.agent.extensions

import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.preferences.WebPreviewPrefs
import ai.antigem.data.remote.AndroidLocalBridgeServer
import ai.antigem.data.webpreview.WebPreviewMcp
import ai.antigem.domain.model.AgentKind
import android.content.Context
import android.provider.Settings
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject

internal const val WEB_PREVIEW_MCP_NAME = WebPreviewMcp.SERVER_NAME

private const val WEB_PREVIEW_PROJECTION_ID = "00000000000000000000000000000002"

internal data class WebPreviewMcpEndpoint(
    val url: String,
    val headers: Map<String, String>,
)

internal fun shouldAttachLocalWebPreviewMcp(context: Context): Boolean {
    if (AuthPreferences.isRemoteEndpoint()) return false
    WebPreviewPrefs.ensureInit(context)
    return WebPreviewPrefs.settings.value.agentMcpEnabled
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
        repeat(30) {
            delay(50)
            port = bridge.listeningPort()
            if (port != null) return@repeat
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

internal inline fun planWebPreviewMcpAction(
    agent: AgentKind,
    shouldAttach: Boolean,
    existingPresent: Boolean,
    existingConfig: JsonObject?,
    resolveEndpoint: () -> WebPreviewMcpEndpoint?,
    isExistingEnabled: Boolean = true,
): LocalMcpAction<WebPreviewMcpEndpoint> = planLocalMcpAction(
    shouldAttach = shouldAttach,
    existingPresent = existingPresent,
    existingConfig = existingConfig,
    expectedPath = WebPreviewMcp.PATH,
    matches = { endpoint, actual -> webPreviewMcpMatches(endpoint, agent, actual) },
    resolveEndpoint = resolveEndpoint,
    isExistingEnabled = isExistingEnabled,
)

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
