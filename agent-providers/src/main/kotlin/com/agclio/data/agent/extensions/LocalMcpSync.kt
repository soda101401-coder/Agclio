package com.agclio.data.agent.extensions

import com.agclio.data.preferences.AuthPreferences
import com.agclio.domain.model.AgentKind
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.net.URI

internal sealed interface LocalMcpAction<out T> {
    data object NoOp : LocalMcpAction<Nothing>
    data object Remove : LocalMcpAction<Nothing>
    data class Upsert<T>(val endpoint: T, val replacing: Boolean) : LocalMcpAction<T>
}

internal fun localMcpConfig(
    name: String,
    projectionId: String,
    url: String,
    headers: Map<String, String>,
    agent: AgentKind,
): JsonObject = nativeMcpConfig(
    SharedMcpDefinition(
        name = name,
        url = url,
        headers = headers,
        id = projectionId,
    ),
    agent,
)

/** A stale Agclio loopback registration may be refreshed; an unrelated same-name server may not. */
internal fun looksLikeAgclioLoopbackMcp(actual: JsonObject, expectedPath: String): Boolean =
    listOf("url", "serverUrl").mapNotNull { (actual[it] as? JsonPrimitive)?.contentOrNull }
        .any { raw ->
            runCatching { URI(raw) }.getOrNull()?.let { uri ->
                uri.scheme in setOf("http", "https") &&
                    uri.host in setOf("127.0.0.1", "localhost", "::1", "[::1]") &&
                    uri.path.trimEnd('/') == expectedPath
            } == true
        }

/**
 * Pure reconciliation policy shared by local built-in MCP registrations (team, memory, web-preview)
 * so attachment, refresh, conflict protection, and removal rules stay in a single place.
 */
internal inline fun <T> planLocalMcpAction(
    shouldAttach: Boolean,
    existingPresent: Boolean,
    existingConfig: JsonObject?,
    expectedPath: String,
    matches: (endpoint: T, actual: JsonObject) -> Boolean,
    resolveEndpoint: () -> T?,
    isExistingEnabled: Boolean = true,
): LocalMcpAction<T> {
    if (!shouldAttach) {
        return if (existingConfig != null && isExistingEnabled && looksLikeAgclioLoopbackMcp(existingConfig, expectedPath)) {
            LocalMcpAction.Remove
        } else {
            LocalMcpAction.NoOp
        }
    }
    if (existingConfig != null && !looksLikeAgclioLoopbackMcp(existingConfig, expectedPath)) {
        return LocalMcpAction.NoOp
    }
    if (existingConfig == null && existingPresent) {
        // An uninspectable same-name entry is not safe to replace.
        return LocalMcpAction.NoOp
    }
    val endpoint = resolveEndpoint() ?: return LocalMcpAction.NoOp
    if (existingConfig != null && isExistingEnabled && matches(endpoint, existingConfig)) {
        return LocalMcpAction.NoOp
    }
    return LocalMcpAction.Upsert(endpoint = endpoint, replacing = existingConfig != null)
}

internal suspend inline fun <T> reconcileLocalMcp(
    shouldAttach: Boolean,
    existingPresent: Boolean,
    existingConfig: JsonObject?,
    expectedPath: String,
    isExistingEnabled: Boolean = true,
    matches: (endpoint: T, actual: JsonObject) -> Boolean,
    resolveEndpoint: () -> T?,
    onRemove: (JsonObject) -> Unit,
    onUpsert: (endpoint: T, replacing: Boolean) -> Unit,
): Boolean {
    if (AuthPreferences.isRemoteEndpoint()) return false
    val action = planLocalMcpAction(
        shouldAttach = shouldAttach,
        existingPresent = existingPresent,
        existingConfig = existingConfig,
        expectedPath = expectedPath,
        matches = matches,
        resolveEndpoint = resolveEndpoint,
        isExistingEnabled = isExistingEnabled,
    )
    return when (action) {
        LocalMcpAction.NoOp -> false
        LocalMcpAction.Remove -> {
            onRemove(requireNotNull(existingConfig))
            true
        }
        is LocalMcpAction.Upsert -> {
            onUpsert(action.endpoint, action.replacing)
            true
        }
    }
}
