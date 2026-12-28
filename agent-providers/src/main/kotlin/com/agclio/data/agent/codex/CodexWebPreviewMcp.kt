package com.agclio.data.agent.codex

import com.agclio.data.agent.extensions.WEB_PREVIEW_MCP_NAME
import com.agclio.data.agent.extensions.reconcileLocalWebPreviewMcp
import com.agclio.data.local.RustCodexRuntime
import com.agclio.data.preferences.AuthPreferences
import com.agclio.domain.model.AgentKind
import kotlinx.serialization.json.JsonObject

/** Synchronize the local Web Dev Preview MCP before a new Codex thread is created. */
internal suspend fun CodexSessionFacade.ensureWebPreviewMcpAttached(
    binding: RustCodexRuntime.Binding?,
): Result<Boolean> = runCatching {
    if (AuthPreferences.isRemoteEndpoint()) return@runCatching false
    val configured = configuredMcpServers(binding).getOrThrow()
    val existing = configured[WEB_PREVIEW_MCP_NAME] as? JsonObject
    reconcileLocalWebPreviewMcp(
        context = application,
        agent = AgentKind.CODEX,
        existingPresent = existing != null,
        existingConfig = existing,
        onRemove = {
            removeMcp(
                WEB_PREVIEW_MCP_NAME,
                expectedTarget = mcpSettingsTarget(),
            ).getOrThrow()
        },
        onUpsert = { endpoint, replacing ->
            addRemoteMcp(
                WEB_PREVIEW_MCP_NAME,
                endpoint.url,
                endpoint.headers,
                expectedTarget = mcpSettingsTarget(),
                editing = replacing,
            ).getOrThrow()
        },
    )
}
