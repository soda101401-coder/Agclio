package ai.antigem.data.agent.opencode

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject

/** A delayed settings action keeps its focused native route, not whichever session is open later. */
internal fun OpenCodeChatBackend.updateNativeControls(
    id: String,
    model: Boolean = false,
    update: suspend (OpenCodeBridgeClient.McpLocation) -> Unit,
) {
    backendScope.launch(worker) {
        nativeControlLane.run(model) {
            if (!isCurrentNativeSession(id)) return@run
            val location = runCatching { client.mcpLocation(null, id) }.getOrElse {
                if (it is CancellationException) throw it
                _toasts.tryEmit("无法连接此会话的 OpenCode 实例：${it.message}")
                return@run
            }
            if (isCurrentNativeSession(id) && ownsFocusedSession(location)) update(location)
        }
    }
}

internal fun OpenCodeChatBackend.publishNativeModelControl(
    id: String, location: OpenCodeBridgeClient.McpLocation, nativeModel: JsonObject?,
): Boolean {
    if (!isCurrentNativeSession(id) || !ownsFocusedSession(location)) return false
    val modelId = OpenCodeTranscript.modelRef(nativeModel) ?: return false
    _selectedModelId.value = modelId
    _variant.value = nativeModel.str("variant")
    store.currentConversation.value?.takeIf { it.id == id && it.modelId != modelId }?.let {
        store.currentConversation.value = it.copy(modelId = modelId)
    }
    return true
}
