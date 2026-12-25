package ai.antigem.data.agent.dsh

import ai.antigem.data.agent.AgentControlBinding
import ai.antigem.data.agent.AgentControlScope

/** Read-only capture: neither choosing a draft nor asking who owns a control starts the CLI. */
internal fun DshBackendService.dshControlBinding(
    conversationId: String?, modelId: String, scope: AgentControlScope,
): AgentControlBinding? {
    val chat = _currentConversation.value
    if (chat?.readOnly == true || chat?.id.orEmpty() != conversationId.orEmpty()) return null
    val accountId = accountState.value.profile?.id
    val catalogDefault = modelCatalog.value.defaultSelection
    val draft = conversationId.isNullOrBlank()
    val currentModel = if (draft) {
        draftModelId
    } else _sessionControls.value?.displayedModel(conversationId.orEmpty(), catalogDefault)?.compositeId.orEmpty()
    if (currentModel.isNotBlank() && modelId.isNotBlank() && currentModel != modelId) return null
    if (!draft) return null
    val owner = DshDraftControlOwner(currentCacheOrigin(), draftControlIdentity, accountId)
    val path = dshDraftWorkspacePath()
    val workspace = ai.antigem.data.local.RuntimeEnvironments.appWorkspacePath(context, path).takeIf { it.isNotBlank() }
    return AgentControlBinding(owner, scope, conversationId, null, workspace, modelId.ifBlank { currentModel })
}

internal fun DshBackendService.dshDraftWorkspacePath(): String? = pendingWorkspaceCwd
    ?: ai.antigem.data.daemon.IdeDaemonManager.activeProject.value?.path
        ?.removePrefix("file://")?.trimEnd('/')?.takeIf { it.startsWith("/") }

internal fun DshBackendService.resolveValidatedReasoningEffort(
    compositeModelId: String,
    requestedEffort: String?,
    notifyOnAdjust: Boolean,
    draft: Boolean = false,
): String? {
    val candidate = requestedEffort?.trim()?.takeIf { it.isNotEmpty() }
    val catalog = _modelCatalog.value
    val allModels = catalog.providers.asSequence().flatMap { it.models.asSequence() }
    val spec = allModels.firstOrNull { it.compositeId.equals(compositeModelId, ignoreCase = true) }
        ?: allModels.firstOrNull { it.modelId.equals(compositeModelId, ignoreCase = true) }
        ?: return candidate
    val supported = spec.reasoningEfforts
    if (supported.isEmpty()) {
        if (candidate != null && notifyOnAdjust) {
            _toasts.tryEmit("当前模型不支持推理档位调节，已按模型默认能力运行")
        }
        return null
    }
    val resolved = spec.dshReasoningEffort(candidate, catalog.defaultSelection.takeIf { draft })
    if (notifyOnAdjust && candidate != null && candidate != resolved) {
        val next = resolved?.let { "「$it」" } ?: "模型默认档位"
        _toasts.tryEmit("当前模型不支持「$candidate」推理档位，已切换为$next")
    }
    return resolved
}

internal fun DshBackendService.checkDshControlBinding(binding: AgentControlBinding?, matchModel: Boolean = true) {
    if (binding == null) return
    val current = dshControlBinding(binding.conversationId, if (matchModel) binding.modelId else "", binding.scope)
    check(current?.let { if (matchModel) it else it.copy(modelId = binding.modelId) } == binding) { "SESSION_CHANGED" }
}

internal suspend fun DshBackendService.changeComposerPlanMode(
    conversationId: String, planning: Boolean, binding: AgentControlBinding? = null,
): Result<Unit> = Result.failure(IllegalStateException("SESSION_CHANGED"))

internal suspend fun DshBackendService.selectModelImpl(
    compositeModelId: String, reasoningEffort: String?, conversationId: String?, binding: AgentControlBinding?,
): Result<Unit> = Result.failure(IllegalStateException("DSH session is unavailable"))

internal suspend fun DshBackendService.setReasoningEffortImpl(
    effort: String, conversationId: String?, expectedModel: String, binding: AgentControlBinding?,
): Result<Unit> = Result.failure(IllegalStateException("DSH session is unavailable"))
