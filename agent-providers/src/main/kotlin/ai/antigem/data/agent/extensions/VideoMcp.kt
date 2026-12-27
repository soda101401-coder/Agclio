package ai.antigem.data.agent.extensions

import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.RustPublicServices.VideoMcpEndpoint
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.AgentKind
import android.content.Context
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.net.URI

/** Built-in local Video Studio MCP registration shared by local Agent hosts. */
internal const val AGCLIO_VIDEO_MCP_NAME = "agclio-video"

private const val VIDEO_PROJECTION_ID = "00000000000000000000000000000003"

/**
 * Reuse native MCP projection rules for the built-in local video studio service.
 */
internal fun videoMcpConfig(endpoint: VideoMcpEndpoint, agent: AgentKind): JsonObject =
    nativeMcpConfig(
        SharedMcpDefinition(
            name = "video",
            url = endpoint.url,
            headers = endpoint.headers,
            id = VIDEO_PROJECTION_ID,
        ),
        agent,
    )

/** Only an exact endpoint/configuration match is managed by Agclio. */
internal fun videoMcpMatches(endpoint: VideoMcpEndpoint, agent: AgentKind, actual: JsonObject): Boolean =
    matchesMcpConfig(videoMcpConfig(endpoint, agent), actual)

/** A stale Agclio loopback `/api/mcp/video` registration may be refreshed; unrelated servers may not. */
internal fun videoMcpLooksLikeAgclio(actual: JsonObject): Boolean =
    listOf("url", "serverUrl").mapNotNull { (actual[it] as? JsonPrimitive)?.contentOrNull }
        .any { raw ->
            runCatching { URI(raw) }.getOrNull()?.let { uri ->
                uri.scheme in setOf("http", "https") &&
                    uri.host in setOf("127.0.0.1", "localhost", "::1", "[::1]") &&
                    uri.path.trimEnd('/') == "/api/mcp/video"
            } == true
        }

internal sealed interface VideoMcpAction {
    data object NoOp : VideoMcpAction
    data object Remove : VideoMcpAction
    data class Upsert(val endpoint: VideoMcpEndpoint, val replacing: Boolean) : VideoMcpAction
}

internal inline fun planVideoMcpAction(
    agent: AgentKind,
    shouldAttach: Boolean,
    existingPresent: Boolean,
    existingConfig: JsonObject?,
    resolveEndpoint: () -> VideoMcpEndpoint?,
    isExistingEnabled: Boolean = true,
): VideoMcpAction {
    if (!shouldAttach) {
        return if (existingConfig != null && isExistingEnabled && videoMcpLooksLikeAgclio(existingConfig)) {
            VideoMcpAction.Remove
        } else {
            VideoMcpAction.NoOp
        }
    }
    if (existingConfig != null && !videoMcpLooksLikeAgclio(existingConfig)) {
        return VideoMcpAction.NoOp
    }
    if (existingConfig == null && existingPresent) {
        return VideoMcpAction.NoOp
    }
    val endpoint = resolveEndpoint() ?: return VideoMcpAction.NoOp
    if (existingConfig != null && isExistingEnabled && videoMcpMatches(endpoint, agent, existingConfig)) {
        return VideoMcpAction.NoOp
    }
    return VideoMcpAction.Upsert(endpoint = endpoint, replacing = existingConfig != null)
}

internal suspend fun reconcileLocalVideoMcp(
    context: Context,
    agent: AgentKind,
    shouldAttach: Boolean = true,
    existingPresent: Boolean,
    existingConfig: JsonObject?,
    isExistingEnabled: Boolean = true,
    onRemove: suspend (JsonObject) -> Unit,
    onUpsert: suspend (endpoint: VideoMcpEndpoint, replacing: Boolean) -> Unit,
): Boolean {
    if (AuthPreferences.isRemoteEndpoint()) return false
    val action = planVideoMcpAction(
        agent = agent,
        shouldAttach = shouldAttach,
        existingPresent = existingPresent,
        existingConfig = existingConfig,
        isExistingEnabled = isExistingEnabled,
        resolveEndpoint = { RustPublicServices.localVideoMcpEndpoint(context) },
    )
    return when (action) {
        VideoMcpAction.NoOp -> false
        VideoMcpAction.Remove -> {
            onRemove(requireNotNull(existingConfig))
            true
        }
        is VideoMcpAction.Upsert -> {
            onUpsert(action.endpoint, action.replacing)
            true
        }
    }
}
