package ai.antigem.data.agent.opencode

import ai.antigem.data.agent.AgentControlBinding
import ai.antigem.data.agent.AgentControlRequest
import ai.antigem.data.agent.AgentControlScope
import ai.antigem.data.agent.AgentControlWriteState
import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.RustOpenCodeRuntime
import ai.antigem.data.preferences.AuthPreferences
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject

private data class OpenCodePermissionOwner(
    val profile: String, val endpoint: String, val connection: RustOpenCodeRuntime.Connection?,
) {
    fun location() = OpenCodeBridgeClient.McpLocation(null, endpoint, connection != null,
        connection?.runtimeId, connection)
}

internal fun OpenCodeChatBackend.permissionControlBinding(): AgentControlBinding? {
    val conv = store.currentConversation.value?.takeIf {
        it.agent == kind && !it.readOnly && it.acpProvider == null && !it.paseo
    } ?: return null
    if (conv.id !in created) return runCatching { snapshotDraftControls(conv).binding }.getOrNull()
    if (!isCurrentNativeSession(conv.id)) return null
    val remote = AuthPreferences.isRemoteEndpoint()
    val connection = if (remote) null else {
        val runtime = client.sessionRuntimeId(conv.id) ?: return null
        RustOpenCodeRuntime.activeChatConnections(application).firstOrNull { it.runtimeId == runtime } ?: return null
    }
    val owner = OpenCodePermissionOwner(AgentPersistentStorage.activeProfile(application),
        connection?.host?.baseUrl ?: AuthPreferences.currentBridgeHttpUrl.trimEnd('/'), connection)
    return AgentControlBinding(owner, AgentControlScope.SESSION, conv.id, conv.id,
        conv.workingDirectory ?: conv.workspaceUri, _selectedModelId.value)
}

internal fun OpenCodeChatBackend.setPermissionModeImpl(
    mode: String, binding: AgentControlBinding? = permissionControlBinding(),
    onComplete: (AgentControlWriteState) -> Unit = {},
) {
    if (binding == null) {
        onComplete(AgentControlWriteState.Rejected())
        return
    }
    fun ownsRequest() = permissionControlBinding() == binding
    backendScope.launch(worker) {
        var outcome: AgentControlWriteState = AgentControlWriteState.Rejected()
        nativeControlLane.run {
            if (!ownsRequest()) return@run
            outcome = if (binding.sessionId == null) {
                val activeAgent = _agent.value
                val rules = resolveRustPermissionRules(mode, activeAgent)
                if (!ownsRequest() || _agent.value != activeAgent) AgentControlWriteState.Rejected()
                else rules.fold(onSuccess = {
                    prefs.setPermissionMode(mode)
                    draftControlRevision.incrementAndGet()
                    effectivePermissionMode.value = mode
                    AgentControlWriteState.PreparedForNextTurn
                }, onFailure = { AgentControlWriteState.Rejected(it.message) })
            } else writeLivePermission(binding, mode, ::ownsRequest)
        }
        onComplete(outcome)
    }
}

private suspend fun OpenCodeChatBackend.writeLivePermission(
    binding: AgentControlBinding, mode: String, ownsRequest: () -> Boolean,
): AgentControlWriteState {
    val id = requireNotNull(binding.sessionId)
    val location = (binding.owner as OpenCodePermissionOwner).location()
    // Build rules for the native agent that won the preceding control write.
    val agent = readNativeControlState(id, location)?.agent ?: return AgentControlWriteState.Unconfirmed
    val rules = resolveRustPermissionRules(mode, agent).getOrElse { return AgentControlWriteState.Rejected(it.message) }
    if (!ownsRequest()) return AgentControlWriteState.Rejected()
    val result = client.api("PATCH", "/session/$id", buildJsonObject {
        put("permissions", rules ?: JsonArray(emptyList()))
    }, location)
    result.exceptionOrNull()?.let {
        return if (isDecisiveOpenCodePromptRejection(it)) AgentControlWriteState.Rejected(it.message)
            else AgentControlWriteState.Unconfirmed
    }
    // OpenCode v2 acknowledges PATCH with no body. Use the native session snapshot,
    // not an HTTP success status, as the permission receipt.
    if (!ownsRequest()) return AgentControlWriteState.Unconfirmed
    val confirmed = result.getOrNull().obj().o("data")?.takeIf {
        it.str("id") == id && !it.str("agent").isNullOrBlank() && it["permissions"] is JsonArray
    }
    val observed = refreshEffectivePermission(id, location, confirmed, ownsRequest)
    return if (observed?.mode == mode) AgentControlWriteState.Accepted else AgentControlWriteState.Unconfirmed
}
