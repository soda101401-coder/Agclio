package ai.antigem.ui.chat

import ai.antigem.data.agent.AgentChatBackend
import ai.antigem.data.agent.AgentChatControlBackend
import ai.antigem.data.agent.AgentChatControls
import ai.antigem.data.agent.AgentChatOptionsBackend
import ai.antigem.data.agent.AgentConnection
import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentControlBinding
import ai.antigem.data.agent.AgentControlMutation
import ai.antigem.data.agent.AgentControlRequest
import ai.antigem.data.agent.AgentControlScope
import ai.antigem.data.agent.AgentControlType
import ai.antigem.data.agent.AgentControlWriteState
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal data class ComposerControlSurface(
    val backend: Any,
    val conversationId: String?,
    val modelId: String,
    val scopeOwner: Any,
    val nativeSession: String?,
    val workspace: String?,
)

internal data class ComposerControlKey(val surface: ComposerControlSurface, val optionId: String)

internal fun ChatViewModel.nativeControlSurface(
    backend: AgentChatOptionsBackend, conversationId: String?, modelId: String,
): ComposerControlSurface? {
    if (!isFocusedNativeOptionsBackend(backend, conversationId)) return null
    if ((backend as? AgentChatBackend)?.selectedModelId?.value?.let { it != modelId } == true) return null
    val current = store.currentConversation.value
    return ComposerControlSurface(backend, conversationId, modelId, backend.confirmedChatOptionsScope() ?: backend,
        current?.sessionId, current?.workspaceUri)
}

internal fun ChatViewModel.routedControlSurface(controls: AgentChatControls): ComposerControlSurface? {
    val current = store.currentConversation.value?.takeIf { it.id == controls.conversationId } ?: return null
    val backend = backendRegistry.controlBackend(current) ?: return null
    if (backend.controls(current.id)?.let {
        it.connection == AgentConnection.READY && it.modelId == controls.modelId
    } != true) return null
    return ComposerControlSurface(backend, current.id, controls.modelId, backend, current.sessionId, current.workspaceUri)
}

/** All visible selectors capture the same choice target; protocol-specific owners replace the compatibility binding. */
internal fun ChatViewModel.captureControlBinding(surface: ComposerControlSurface, option: AgentControl): AgentControlBinding? {
    val native = surface.backend as? AgentChatOptionsBackend
    val routed = surface.backend as? AgentChatControlBackend
    if (native != null) {
        if (nativeControlSurface(native, surface.conversationId, surface.modelId) != surface) return null
        native.controlBinding(surface.conversationId, surface.modelId, option)?.let { return it }
    } else if (routed != null) {
        val id = surface.conversationId ?: return null
        val live = routed.controls(id)?.takeIf { routedControlSurface(it) == surface } ?: return null
        if (live.options.none { it.id == option.id && it.scope == option.scope }) return null
        routed.controlBinding(id, option)?.let { return it }
    } else return null
    return AgentControlBinding(surface.scopeOwner, option.scope, surface.conversationId, surface.nativeSession,
        surface.workspace, surface.modelId)
}

internal fun ChatViewModel.attachControlSurface(surface: ComposerControlSurface) {
    visibleControlSurfaces[surface] = (visibleControlSurfaces[surface] ?: 0) + 1
}

internal fun ChatViewModel.detachControlSurface(surface: ComposerControlSurface) {
    val remaining = (visibleControlSurfaces[surface] ?: 1) - 1
    if (remaining > 0) {
        visibleControlSurfaces[surface] = remaining
    } else {
        visibleControlSurfaces.remove(surface)
        _composerControlMutations.update { all ->
            all.filterNot { (key, change) -> key.surface == surface && change.inFlight == null }
        }
    }
}

internal fun ChatViewModel.selectComposerControl(
    surface: ComposerControlSurface, option: AgentControl, choice: String, binding: AgentControlBinding,
) {
    if (option.type == AgentControlType.READ_ONLY || option.choices.none { it.id == choice } ||
        captureControlBinding(surface, option) != binding) return
    val request = AgentControlRequest(binding, option.id, choice, option.semantic)
    val native = surface.backend as? AgentChatOptionsBackend
    if (native != null && !option.confirmedWrite) {
        native.selectChatOption(request)
        return
    }
    val key = ComposerControlKey(surface, option.id)
    val previous = _composerControlMutations.value[key]?.takeIf { it.request.binding == binding }
    if (previous?.inFlight != null && previous.target == choice) return
    _composerControlMutations.update { it + (key to (previous?.select(request) ?: AgentControlMutation.begin(request))) }
    if (previous?.inFlight == null) submitControlRequest(key, option, request)
}

private fun ChatViewModel.submitControlRequest(key: ComposerControlKey, option: AgentControl, request: AgentControlRequest) {
    if (captureControlBinding(key.surface, option) != request.binding) {
        _composerControlMutations.update { it - key }
        return
    }
    val completion: (AgentControlWriteState) -> Unit = { state ->
        viewModelScope.launch(Dispatchers.Main.immediate) {
            val current = _composerControlMutations.value[key] ?: return@launch
            if (current.inFlight?.operationId != request.operationId) return@launch
            val next = current.complete(request, state)
            val rejectedReason = (state as? AgentControlWriteState.Rejected)?.reason?.takeIf { it.isNotBlank() }
            if (captureControlBinding(key.surface, option) != request.binding) {
                _composerControlMutations.update { it - key }
                if (rejectedReason != null) {
                    ai.antigem.ui.components.AppToastHelper.showToast(
                        rejectedReason,
                        ai.antigem.ui.components.ChatToastType.ERROR,
                    )
                }
                return@launch
            }
            val detached = next.inFlight == null && key.surface !in visibleControlSurfaces
            _composerControlMutations.update {
                if (detached) it - key else it + (key to next)
            }
            if (detached && rejectedReason != null) {
                ai.antigem.ui.components.AppToastHelper.showToast(
                    rejectedReason,
                    ai.antigem.ui.components.ChatToastType.ERROR,
                )
            }
            next.inFlight?.let { submitControlRequest(key, option, it) }
        }
    }
    when (val backend = key.surface.backend) {
        is AgentChatOptionsBackend -> backend.selectConfirmedChatOption(request, completion)
        is AgentChatControlBackend -> backend.selectOption(request, completion)
    }
}

internal fun ChatViewModel.observeComposerControls(surface: ComposerControlSurface, options: List<AgentControl>) {
    val live = options.associateBy { it.id }
    _composerControlMutations.update { all ->
        buildMap {
            for ((key, change) in all) {
                if (key.surface != surface) {
                    if (key.surface.backend !== surface.backend || change.inFlight != null) put(key, change)
                    continue
                }
                val option = live[key.optionId]
                val binding = option?.let { captureControlBinding(surface, it) } ?: change.request.binding
                change.observe(option?.selectedId, option?.choices?.any { it.id == change.target } == true, binding)
                    ?.let { put(key, it) }
            }
        }
    }
}

internal fun ChatViewModel.hasPendingControlSecurity(backend: AgentChatOptionsBackend?, conversationId: String?): Boolean {
    val routed = store.currentConversation.value?.let(backendRegistry::controlBackend)
    return _composerControlMutations.value.any { (key, mutation) ->
        val scope = mutation.securityScope ?: return@any false
        mutation.inFlight != null && (key.surface.backend === backend || key.surface.backend === routed) &&
            (key.surface.conversationId == conversationId || (scope != AgentControlScope.SESSION &&
                key.surface.scopeOwner == backend?.confirmedChatOptionsScope()))
    }
}
