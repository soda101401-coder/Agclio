package ai.antigem.data.agent.claude

import ai.antigem.data.agent.AgentControlBinding
import ai.antigem.data.agent.AgentControlScope
import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.RustClaudeRuntime
import ai.antigem.data.preferences.AuthPreferences

private data class ClaudeThinkingOrigin(
    val socket: ClaudeSocket?, val nativeOwner: Any?, val profile: String, val runtime: String?, val endpoint: String?,
)

internal fun ClaudeChatBackend.thinkingControlBinding(): AgentControlBinding? {
    val conv = store.currentConversation.value?.takeIf {
        it.id == attachedId && it.agent == kind && !it.readOnly && it.acpProvider == null && !it.paseo
    } ?: return null
    val remote = AuthPreferences.isRemoteEndpoint()
    val nativeOwner = client.currentControlOwner(conv.id)
    if (processLive && client.ownsRustChat(conv.id) && nativeOwner == null) return null
    val origin = ClaudeThinkingOrigin(socket, nativeOwner, AgentPersistentStorage.activeProfile(application),
        if (remote) null else RustClaudeRuntime.runtimeIdForSession(application, conv.id),
        if (remote) AuthPreferences.currentBridgeHttpUrl.trimEnd('/') else null)
    return AgentControlBinding(owner = origin, scope = AgentControlScope.SESSION, conversationId = conv.id,
        sessionId = conv.sessionId, workspaceId = conv.workingDirectory ?: conv.workspaceUri,
        modelId = _selectedModelId.value)
}
