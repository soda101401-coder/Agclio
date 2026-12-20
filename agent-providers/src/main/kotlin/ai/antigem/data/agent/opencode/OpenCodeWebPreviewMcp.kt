package ai.antigem.data.agent.opencode

import ai.antigem.data.agent.extensions.WEB_PREVIEW_MCP_NAME
import ai.antigem.data.agent.extensions.reconcileLocalWebPreviewMcp
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.AgentKind

/** Synchronize the local Web Dev Preview MCP before creating a new OpenCode session. */
internal suspend fun OpenCodeChatBackend.ensureWebPreviewMcpAttached(
    preferredLocation: OpenCodeBridgeClient.McpLocation? = null,
): Result<Boolean> = runCatching {
    if (AuthPreferences.isRemoteEndpoint()) return@runCatching false
    val runtimeId = RuntimeEnvironments.current(application).id
    val location = preferredLocation ?: client.catalogLocation(expectedRuntimeId = runtimeId)
    val existing = client.mcpList(location).getOrThrow()
        .firstOrNull { it.name == WEB_PREVIEW_MCP_NAME }
    reconcileLocalWebPreviewMcp(
        context = application,
        agent = AgentKind.OPENCODE,
        existingPresent = existing != null,
        existingConfig = existing?.config,
        onRemove = {
            client.removeMcp(
                WEB_PREVIEW_MCP_NAME,
                location = location,
            ).getOrThrow()
        },
        onUpsert = { endpoint, _ ->
            client.addRemoteMcp(
                WEB_PREVIEW_MCP_NAME,
                endpoint.url,
                endpoint.headers,
                location = location,
            ).getOrThrow()
        },
    )
}
