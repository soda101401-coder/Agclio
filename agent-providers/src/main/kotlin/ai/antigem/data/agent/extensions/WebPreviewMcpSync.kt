package ai.antigem.data.agent.extensions

import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.preferences.WebPreviewPrefs
import ai.antigem.data.remote.AndroidLocalBridgeServer
import ai.antigem.data.webpreview.WebPreviewMcp
import ai.antigem.domain.model.AgentKind
import android.content.Context
import android.provider.Settings
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.net.URI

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
    nativeMcpConfig(
        SharedMcpDefinition(
            name = WEB_PREVIEW_MCP_NAME,
            url = endpoint.url,
            headers = endpoint.headers,
            id = WEB_PREVIEW_PROJECTION_ID,
        ),
        agent,
    )

internal fun webPreviewMcpAcpEntry(endpoint: WebPreviewMcpEndpoint): JsonObject = buildJsonObject {
    put("type", "http")
    put("name", WEB_PREVIEW_MCP_NAME)
    put("url", endpoint.url)
    put("headers", JsonArray(endpoint.headers.toSortedMap().map { (name, value) ->
        buildJsonObject {
            put("name", name)
            put("value", value)
        }
    }))
}

internal fun webPreviewMcpMatches(endpoint: WebPreviewMcpEndpoint, agent: AgentKind, actual: JsonObject): Boolean =
    matchesMcpConfig(webPreviewMcpConfig(endpoint, agent), actual)

/** Only Agclio-managed loopback `/web-preview` registrations may be refreshed or removed. */
internal fun webPreviewMcpLooksLikeAgclio(actual: JsonObject): Boolean =
    listOf("url", "serverUrl").mapNotNull { (actual[it] as? JsonPrimitive)?.contentOrNull }
        .any { raw ->
            runCatching { URI(raw) }.getOrNull()?.let { uri ->
                uri.scheme in setOf("http", "https") &&
                    uri.host in setOf("127.0.0.1", "localhost", "::1", "[::1]") &&
                    uri.path.trimEnd('/') == WebPreviewMcp.PATH
            } == true
        }

internal sealed interface WebPreviewMcpAction {
    data object NoOp : WebPreviewMcpAction
    data object Remove : WebPreviewMcpAction
    data class Upsert(val endpoint: WebPreviewMcpEndpoint, val replacing: Boolean) : WebPreviewMcpAction
}

internal inline fun planWebPreviewMcpAction(
    agent: AgentKind,
    shouldAttach: Boolean,
    existingPresent: Boolean,
    existingConfig: JsonObject?,
    resolveEndpoint: () -> WebPreviewMcpEndpoint?,
    isExistingEnabled: Boolean = true,
): WebPreviewMcpAction {
    if (!shouldAttach) {
        return if (existingConfig != null && isExistingEnabled && webPreviewMcpLooksLikeAgclio(existingConfig)) {
            WebPreviewMcpAction.Remove
        } else {
            WebPreviewMcpAction.NoOp
        }
    }
    if (existingConfig != null && !webPreviewMcpLooksLikeAgclio(existingConfig)) {
        return WebPreviewMcpAction.NoOp
    }
    if (existingConfig == null && existingPresent) {
        return WebPreviewMcpAction.NoOp
    }
    val endpoint = resolveEndpoint() ?: return WebPreviewMcpAction.NoOp
    if (existingConfig != null && isExistingEnabled && webPreviewMcpMatches(endpoint, agent, existingConfig)) {
        return WebPreviewMcpAction.NoOp
    }
    return WebPreviewMcpAction.Upsert(endpoint = endpoint, replacing = existingConfig != null)
}

internal suspend fun reconcileLocalWebPreviewMcp(
    context: Context,
    agent: AgentKind,
    existingPresent: Boolean,
    existingConfig: JsonObject?,
    isExistingEnabled: Boolean = true,
    onRemove: suspend (JsonObject) -> Unit,
    onUpsert: suspend (endpoint: WebPreviewMcpEndpoint, replacing: Boolean) -> Unit,
): Boolean {
    if (AuthPreferences.isRemoteEndpoint()) return false
    val shouldAttach = shouldAttachLocalWebPreviewMcp(context)
    val action = planWebPreviewMcpAction(
        agent = agent,
        shouldAttach = shouldAttach,
        existingPresent = existingPresent,
        existingConfig = existingConfig,
        isExistingEnabled = isExistingEnabled,
        resolveEndpoint = { resolveLocalWebPreviewMcpEndpoint(context) },
    )
    return when (action) {
        WebPreviewMcpAction.NoOp -> false
        WebPreviewMcpAction.Remove -> {
            onRemove(requireNotNull(existingConfig))
            true
        }
        is WebPreviewMcpAction.Upsert -> {
            onUpsert(action.endpoint, action.replacing)
            true
        }
    }
}
