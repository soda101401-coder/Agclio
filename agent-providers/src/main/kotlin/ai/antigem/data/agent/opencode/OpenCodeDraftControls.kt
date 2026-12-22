package ai.antigem.data.agent.opencode

import ai.antigem.data.agent.AgentControlBinding
import ai.antigem.data.agent.AgentControlScope
import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.Conversation

internal data class OpenCodeDraftOrigin(val runtimeId: String?, val remoteHost: String?, val profile: String)

internal data class OpenCodeDraftControls(
    val binding: AgentControlBinding, val revision: Long, val workspace: String,
    val agent: String, val variant: String?, val permission: String,
) {
    val origin: OpenCodeDraftOrigin get() = binding.owner as OpenCodeDraftOrigin
}

internal fun OpenCodeChatBackend.snapshotDraftControls(conv: Conversation): OpenCodeDraftControls {
    val remote = AuthPreferences.isRemoteEndpoint()
    val origin = OpenCodeDraftOrigin(
        runtimeId = if (remote) null else RuntimeEnvironments.current(application).id,
        remoteHost = if (remote) AuthPreferences.currentBridgeHttpUrl.trimEnd('/') else null,
        profile = AgentPersistentStorage.activeProfile(application),
    )
    val model = _selectedModelId.value
    val variant = if (draftVariantChoice.value == "inherit-model-variant") {
        rememberedVariant(model, honorPreference = false)
    } else _variant.value
    return OpenCodeDraftControls(
        AgentControlBinding(owner = origin, scope = AgentControlScope.SESSION, conversationId = conv.id,
            sessionId = null, workspaceId = workspacePath(conv), modelId = model),
        draftControlRevision.get(), conv.workspaceUri, _agent.value, variant,
        effectivePermissionMode.value.ifBlank { prefs.permissionMode.value },
    )
}

internal fun OpenCodeChatBackend.ownsDraftControls(snapshot: OpenCodeDraftControls): Boolean =
    store.currentConversation.value?.takeIf { it.agent == kind && it.id == snapshot.binding.conversationId &&
        it.id !in created && !it.readOnly && it.acpProvider == null && !it.paseo }
        ?.let { runCatching { snapshotDraftControls(it) }.getOrNull() } == snapshot

internal fun OpenCodeDraftControls.ownsCreationLocation(location: OpenCodeBridgeClient.McpLocation): Boolean =
    if (location.native) location.isNativeConnected && location.runtimeId == origin.runtimeId
    else origin.remoteHost != null && origin.remoteHost == location.base.trimEnd('/')
