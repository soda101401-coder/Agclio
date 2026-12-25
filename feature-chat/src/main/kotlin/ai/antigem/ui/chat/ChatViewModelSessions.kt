package ai.antigem.ui.chat

import ai.antigem.data.session.ProviderId

import ai.antigem.data.agent.isPaseoDraftId

import ai.antigem.core.resources.R
import ai.antigem.data.agent.AgentBackendRegistry
import ai.antigem.data.local.RuntimeEnvironments
import android.app.Application
import androidx.lifecycle.viewModelScope
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import ai.antigem.ui.chat.ChatViewModel.*

/** Capture the selected row's actual provider and route before its menu closes. */
internal fun ChatViewModel.prepareHistoryStop(conversation: Conversation): (() -> Unit)? {
    if (dotIsolatedRegistry.isIsolated(conversation)) return null
    val backend = backendRegistry.rustBackendFor(conversation) ?: return null
    return backend.prepareHistoryStop(conversation) {
        if (dotIsolatedRegistry.isIsolated(conversation)) false
        else {
            if (conversation.acpProvider != null && !conversation.paseo) {
                cancelPendingAcpFirstSend(conversationId = conversation.id)
            }
            true
        }
    }
}

internal fun ChatViewModel.canChangeWorkingDirectoryImpl(conversation: Conversation?): Boolean =
    conversation?.acpProvider != null ||
        (conversation?.agent == AgentKind.CODEX && !conversation.paseo && codexBackend.canChangeWorkingDirectory())


internal fun ChatViewModel.changeWorkingDirectoryImpl(conversationId: String, path: String): String? {
    val target = store.currentConversation.value?.takeIf { it.id == conversationId }
        ?: return getApplication<Application>().getString(R.string.agent_working_directory_unavailable)
    return when (backendRegistry.ownerOf(target)) {
        AgentBackendRegistry.Owner.ACP -> null
        AgentBackendRegistry.Owner.NATIVE -> if (target.agent == AgentKind.CODEX)
            codexBackend.changeWorkingDirectory(conversationId, path).also { error ->
                if (error == null && target.id.startsWith("codex-new-")) {
                    val app = getApplication<Application>()
                    val host = RuntimeEnvironments.hostProjectPath(app, path)
                    val root = ai.antigem.data.local.LocalEnvironmentManager.getProjectsDir(app)
                    val project = if (host.startsWith(root.absolutePath + "/"))
                        ai.antigem.data.daemon.ProjectItem(java.io.File(path).name, path) else null
                    ai.antigem.data.daemon.IdeDaemonManager.setActiveProject(project)
                }
            }
        else getApplication<Application>().getString(R.string.agent_working_directory_unavailable)
        else -> getApplication<Application>().getString(R.string.agent_working_directory_unavailable)
    }
}


internal fun ChatViewModel.onProjectChangedImpl(projectPath: String) {
    applyChatWorkspace(projectPath)
}

/** Change only the selected chat, using its owner's existing workspace semantics. */

internal fun ChatViewModel.applyChatWorkspace(projectPath: String, onError: (String) -> Unit = {}): Boolean {
    val conversation = store.currentConversation.value ?: return false
    val desired = projectPath.removePrefix("file://").trimEnd('/')
    val owner = backendRegistry.ownerOf(conversation)
    backendRegistry.rustBackendFor(conversation)?.let { rust ->
        if (rust.isDraft(conversation.id)) {
            return rust.selectDraftWorkspace(conversation.id, projectPath)
        }
    }
    val checkDirectory = owner == AgentBackendRegistry.Owner.NATIVE &&
        (conversation.agent == AgentKind.OPENCODE || conversation.agent == AgentKind.CODEX)
    fun matches(): Boolean = store.currentConversation.value?.let {
        val cwd = it.workingDirectory?.removePrefix("file://")?.trimEnd('/')
        it.id == conversation.id && it.workspaceUri.removePrefix("file://").trimEnd('/') == desired &&
            (!checkDirectory || cwd == null || cwd == desired)
    } == true
    if (matches()) return true
    when (owner) {
        AgentBackendRegistry.Owner.ACP -> return true
        AgentBackendRegistry.Owner.PASEO -> paseoBackend.setDraftProject(projectPath)
        AgentBackendRegistry.Owner.NATIVE -> when (conversation.agent) {
            AgentKind.AGY -> agyBackend.onProjectChanged(projectPath)
            AgentKind.CODEX -> if (codexBackend.canChangeWorkingDirectory()) {
                codexBackend.updateWorkspace(projectPath)?.let {
                    onError(it)
                    return false
                }
            } else codexBackend.setWorkspaceOfNewChat(projectPath)
            AgentKind.CLAUDE -> claudeBackend.setWorkspaceOfNewChat(projectPath)
            AgentKind.OPENCODE -> openCodeBackend.setWorkspaceOfNewChat(projectPath)
            AgentKind.DSH -> dshBackend.setWorkspaceOfNewChat(projectPath)
        }
    }
    return matches()
}


internal fun ChatViewModel.canChangeChatWorkspaceImpl(conversation: Conversation?): Boolean {
    if (conversation == null) return true
    backendRegistry.rustBackendFor(conversation)?.let { rust ->
        if (rust.isDraft(conversation.id)) return true
    }
    return when (backendRegistry.ownerOf(conversation)) {
        AgentBackendRegistry.Owner.ACP -> true
        AgentBackendRegistry.Owner.PASEO -> isPaseoDraftId(conversation.id)
        AgentBackendRegistry.Owner.NATIVE -> when (conversation.agent) {
            AgentKind.AGY -> agyBackend.canChangeWorkspace(conversation.id)
            AgentKind.CODEX -> codexBackend.canChangeWorkspace(conversation.id)
            AgentKind.CLAUDE -> claudeBackend.canChangeWorkspace()
            AgentKind.OPENCODE -> openCodeBackend.canChangeWorkspace(conversation.id)
            AgentKind.DSH -> dshBackend.canChangeWorkspace(conversation.id)
        }
    }
}

/** Publish the active project only after the selected chat accepts it. */

internal fun ChatViewModel.selectChatWorkspaceImpl(project: ai.antigem.data.daemon.ProjectItem?): Boolean {
    if (store.currentConversation.value == null) startNewChat()
    val conversation = store.currentConversation.value
    if (conversation?.paseo != true && conversation?.acpProvider == null && conversation?.agent == AgentKind.AGY) {
        setNewAgyChatCloudProject(null)
    }
    var failure: String? = null
    if (!applyChatWorkspace(project?.path.orEmpty()) { failure = it }) {
        agentUiHooks.onErrorMessage(failure ?: "当前会话的工作区无法切换，请新建会话或使用原生工作目录设置。")
        return false
    }
    if (conversation?.workspaceUri != store.currentConversation.value?.workspaceUri) {
        conversation?.id?.let { cancelPendingAcpFirstSend(conversationId = it) }
    }
    ai.antigem.data.daemon.IdeDaemonManager.setActiveProject(project)
    return true
}


/** An existing native session keeps its original cwd; switching worktree creates a new draft. */
internal fun ChatViewModel.selectVerifiedWorktree(project:ai.antigem.data.daemon.ProjectItem,runtimeId:String):Boolean{
    val app=getApplication<Application>()
    if(!AuthPreferences.isRemoteEndpoint() && ai.antigem.data.local.RuntimeEnvironments.current(app).id!=runtimeId){
        agentUiHooks.onErrorMessage(app.getString(R.string.workspace_worktree_select_runtime_first))
        return false
    }
    val previous=store.currentConversation.value
    val rust=previous?.let(backendRegistry::rustBackendFor)
    if(previous?.readOnly==true)return false
    if(previous!=null&&rust!=null&&!rust.isDraft(previous.id)&&previous.workspaceUri.removePrefix("file://").trimEnd('/')!=project.path.trimEnd('/')){
        saveCurrentAttachments();clearPendingThreadContexts();restoreAttachmentsFor(null)
        backendRegistry.detachAllExceptProvider(rust.provider)
        rust.startNewDraft(workspace=project.path,acpProvider=previous.acpProvider,paseoProvider=previous.paseoProvider,modelId=previous.modelId,paseoWorkspaceId=previous.paseoWorkspaceId)
        ai.antigem.data.daemon.IdeDaemonManager.setActiveProject(project)
        return true
    }
    return selectChatWorkspace(project)
}

internal fun ChatViewModel.startNewChatDefaultImpl() {
    startNewChat(newChatAgent.value.takeIf { it in enabledAgents.value }
        ?: if (AgentKind.AGY in enabledAgents.value) AgentKind.AGY else enabledAgents.value.firstOrNull() ?: AgentKind.AGY)
}


internal fun ChatViewModel.startNewAcpChatImpl(provider: ai.antigem.data.agent.acp.AcpProvider) {
    val hostAgent = enabledAgents.value.firstOrNull { it != AgentKind.AGY }
        ?: newChatAgent.value.takeIf { it in enabledAgents.value }
        ?: enabledAgents.value.firstOrNull()
        ?: AgentKind.OPENCODE
    startNewChatInternal(hostAgent, nativeOnly = false, provider = provider)
}


internal fun ChatViewModel.startCloudChatImpl(projectId: String) {
    startNewChatInternal(AgentKind.AGY, nativeOnly = true)
    setNewAgyChatCloudProject(projectId)
}


internal fun ChatViewModel.startNewChatInternal(
    agent: AgentKind,
    nativeOnly: Boolean,
    provider: ai.antigem.data.agent.acp.AcpProvider? = if (nativeOnly) null else acpPrefs.provider(agent),
) {
    val rustAcp = if (provider != null) backendRegistry.rustBackend(ProviderId.ACP) else null
    saveCurrentAttachments()
    if (provider != null) {
        val workspace = store.currentConversation.value?.workspaceUri?.takeIf { it.isNotBlank() }
            ?: ai.antigem.data.daemon.IdeDaemonManager.activeProject.value?.path.orEmpty()
        clearPendingThreadContexts()
        restoreAttachmentsFor(null)
        if (rustAcp != null) {
            backendRegistry.detachAllExceptProvider(ProviderId.ACP)
            rustAcp.startNewDraft(workspace = workspace, acpProvider = provider.id)
        }
        return
    }
    backendRegistry.detachAllExcept(keep = agent)
    clearPendingThreadContexts()
    restoreAttachmentsFor(null)
    backendRegistry.backendOf(agent).startNewChat()
}
/** Switch an unsent AGY session between native Hub and official ACP (`agy acp`). */

internal fun ChatViewModel.switchAgyProtocolImpl(expectedId: String?, useAcp: Boolean): Boolean {
    val current = store.currentConversation.value
    val isFresh = current?.id == expectedId && current?.paseo != true && current?.isCloud != true &&
        messages.value.isEmpty() && !isCurrentChatActivelyRunning.value &&
        !isLoadingConversation.value && _attachments.value.isEmpty() && !_isUploadingAttachment.value
    if (!isFresh) {
        agentUiHooks.onErrorMessage("请新建会话后切换运行方式。")
        return false
    }
    if (useAcp && ai.antigem.data.preferences.AuthPreferences.currentRemoteMode) {
        agentUiHooks.onErrorMessage("远程模式下暂不支持切换本机 AGY ACP。")
        return false
    }
    val workspace = current?.workspaceUri?.removePrefix("file://").orEmpty()
    acpPrefs.select(AgentKind.AGY, if (useAcp) "acp" else "")
    claudePrefs.setNewChatAgent(AgentKind.AGY)
    startNewChatInternal(AgentKind.AGY, nativeOnly = !useAcp)
    if (workspace.isNotBlank() && store.currentConversation.value?.paseo != true) {
        onProjectChanged(workspace)
    }
    return true
}

/** Select Paseo before the first send. The configured Paseo daemon owns the actual Agent. */

private fun matchPaseoModelId(models: List<ai.antigem.data.agent.paseo.PaseoModel>, modelId: String): String? {
    val trimmed = modelId.trim()
    if (trimmed.isBlank()) return null
    models.firstOrNull { it.id == trimmed }?.let { return it.id }
    val bare = trimmed.substringAfterLast('/').lowercase()
    return models.firstOrNull {
        it.id.equals(trimmed, ignoreCase = true) ||
            it.id.substringAfterLast('/').equals(bare, ignoreCase = true)
    }?.id
}

internal suspend fun ChatViewModel.enterTeamModeImpl(expectedId: String?, agent: AgentKind, modelId: String): Boolean {
    if (agent !in enabledAgents.value) {
        agentUiHooks.onErrorMessage("主智能体尚未启用。")
        return false
    }
    val providerId = ai.antigem.data.agent.paseo.teamProviderId(agent)
    if (providerId == null) {
        agentUiHooks.onErrorMessage("当前智能体不支持 Paseo 协作工具。")
        return false
    }
    return enterTeamModeForProviderImpl(expectedId, providerId, modelId, preferredNewChatAgent = agent)
}

internal suspend fun ChatViewModel.enterTeamModeForProviderImpl(
    expectedId: String?,
    providerId: String,
    modelId: String,
    preferredNewChatAgent: AgentKind? = ai.antigem.data.agent.paseo.paseoAgentKind(providerId),
): Boolean {
    val origin = store.currentConversation.value
    fun reject(message: String): Boolean {
        agentUiHooks.onErrorMessage(message)
        return false
    }
    fun fresh(): Boolean {
        val current = store.currentConversation.value
        return current?.id == expectedId && current?.paseo != true &&
            (current == null || current.title == "New Chat") && current?.isCloud != true &&
            messages.value.isEmpty() && !isCurrentChatActivelyRunning.value &&
            !isLoadingConversation.value && _attachments.value.isEmpty() && !_isUploadingAttachment.value
    }
    if (!fresh()) return reject("请在未发送消息的新会话中选择 Paseo。")
    val config = paseoBackend.connectionConfig.value
    val injected = try {
        paseoBackend.prepareTeam(providerId)
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        return reject(error.message ?: "无法验证 Paseo 协作工具。")
    }
    if (!injected) return reject("请在 Paseo 设置中开启「注入 Paseo 工具」。")
    if (!fresh() || !paseoBackend.connected.value || paseoBackend.connectionConfig.value != config)
        return reject("会话或 Paseo 服务已切换，请重试。")
    val liveProvider = paseoBackend.providers.value.firstOrNull { it.id == providerId && it.available }
        ?: return reject("Paseo Provider ($providerId) 已不可用。")
    val matchingModel = matchPaseoModelId(liveProvider.models, modelId)
    val workspace = if (config.mode == ai.antigem.data.agent.paseo.PaseoConnectionMode.AUTO)
        origin?.workspaceUri?.removePrefix("file://").orEmpty() else ""
    saveCurrentAttachments()
    val rustPaseo = backendRegistry.rustBackend(ProviderId.PASEO)
    if (rustPaseo != null) {
        backendRegistry.detachAllExceptProvider(ProviderId.PASEO)
        paseoBackend.detach()
        restoreAttachmentsFor(null)
        paseoBackend.startNewChat(workspace, providerId, matchingModel)
    } else {
        backendRegistry.detachAllExcept(keep = null)
        restoreAttachmentsFor(null)
        paseoBackend.startNewChat(workspace, providerId, matchingModel)
    }
    preferredNewChatAgent?.let { claudePrefs.setNewChatAgent(it) }
    return true
}

/** Leave an unsent Paseo draft; an existing daemon session is never migrated or stopped here. */

internal fun ChatViewModel.leaveTeamModeImpl(expectedId: String?, plan: Boolean? = null): Boolean {
    val current = store.currentConversation.value
    if (current == null || current.id != expectedId || !current.paseo ||
        !isPaseoDraftId(current.id) || messages.value.isNotEmpty() ||
        isCurrentChatActivelyRunning.value || _attachments.value.isNotEmpty() || _isUploadingAttachment.value) {
        agentUiHooks.onErrorMessage("请新建会话后切换运行方式。")
        return false
    }
    val agent = ai.antigem.data.agent.paseo.paseoAgentKind(current.paseoProvider)
        ?: return false
    if (agent !in enabledAgents.value) {
        agentUiHooks.onErrorMessage("主智能体尚未启用。")
        return false
    }
    val workspace = current.workspaceUri.takeIf {
        paseoBackend.connectionConfig.value.mode == ai.antigem.data.agent.paseo.PaseoConnectionMode.AUTO
    }.orEmpty().removePrefix("file://")
    claudePrefs.setNewChatAgent(agent)
    startNewChatInternal(agent, nativeOnly = plan != null)
    if (plan != null && agent == AgentKind.CODEX) codexBackend.setPlanMode(plan, store.currentConversation.value?.id)
    if (workspace.isNotBlank() && store.currentConversation.value?.paseo != true) onProjectChanged(workspace)
    return store.currentConversation.value?.paseo != true
}

internal fun ChatViewModel.openOpenCodeChildImpl(parentId: String, childId: String) {
    if (store.currentConversation.value?.id != parentId) return
    val child = openCodeBackend.conversations.value.firstOrNull {
        it.id == childId && it.parentConversationId == parentId
    }
    if (child != null) {
        selectConversation(childId)
        return
    }
    viewModelScope.launch {
        openCodeBackend.discoverNativeChild(parentId, childId)
            .onSuccess {
                if (store.currentConversation.value?.id == parentId) selectConversation(childId)
            }
            .onFailure {
                if (store.currentConversation.value?.id == parentId)
                    agentUiHooks.onErrorMessage(it.message ?: "无法打开子 Agent。")
            }
    }
}


internal fun ChatViewModel.activeTargetEngineKey(): String {
    val conv = store.currentConversation.value
    val acp = conv?.acpProvider?.takeIf { it.isNotBlank() }
    if (acp != null) return "acp:$acp"
    return (conv?.agent ?: newChatAgent.value).name.lowercase()
}


internal suspend fun ChatViewModel.attachThreadReferenceImpl(
    threadId: String,
    title: String,
    sourceAgent: String,
): Result<Unit> {
    val targetConversationId = store.currentConversation.value?.id
    val historyScope = ai.antigem.data.history.UnifiedConversationStore.storageScope()
    val target = activeTargetEngineKey()
    val handoff = ai.antigem.data.history.UnifiedConversationStore.handoff(
        id = threadId,
        targetAgent = target,
        mode = "reference",
        scope = historyScope,
    ).getOrElse { return Result.failure(it) }
    val hidden = ai.antigem.data.history.UnifiedConversationStore.formatHiddenHandoffBlock(handoff)
        ?: return Result.failure(IllegalStateException("该对话暂无可引用的有效内容。"))
    if (ai.antigem.data.history.UnifiedConversationStore.storageScope() != historyScope ||
        handoff.threadId != threadId ||
        store.currentConversation.value?.id != targetConversationId || activeTargetEngineKey() != target) {
        return Result.failure(IllegalStateException("当前会话已切换，未添加历史引用。"))
    }
    val item = PendingThreadContext(
        threadId = threadId,
        title = handoff.title.ifBlank { title.ifBlank { "历史对话" } },
        sourceAgent = handoff.sourceAgent.ifBlank { sourceAgent },
        mode = "reference",
        hiddenBlock = hidden,
    )
    _pendingThreadContexts.update { current ->
        current.filterNot { it.threadId == threadId } + item
    }
    return Result.success(Unit)
}


internal data class CrossEngineHandoffPreview(
    val context: ai.antigem.data.history.UnifiedConversationStore.HandoffContext,
    val fence: HandoffDestinationFence,
    val targetAgent: AgentKind,
    val targetAcpProvider: ai.antigem.data.agent.acp.AcpProvider?,
    val sourceTitle: String,
    val sourceAgent: String,
)

internal suspend fun ChatViewModel.prepareCrossEngineHandoff(
    conversationId: String,
    title: String,
    sourceAgent: String,
    targetAgent: AgentKind,
    targetAcpProvider: ai.antigem.data.agent.acp.AcpProvider? = null,
    sourceProvider: String? = null,
): Result<CrossEngineHandoffPreview> {
    val sendOrigin = currentSendOrigin()
    if (targetAcpProvider == null && targetAgent !in enabledAgents.value ||
        targetAcpProvider != null && acpProviders.value.none { it.id == targetAcpProvider.id && it.enabled }) {
        return Result.failure(IllegalStateException("Target agent is not enabled"))
    }
    val targetKey = targetAcpProvider?.let { "acp:${it.id}" } ?: targetAgent.name.lowercase()
    val historyScope = ai.antigem.data.history.UnifiedConversationStore.storageScope()
    var handoffResult = ai.antigem.data.history.UnifiedConversationStore.handoff(
        id = conversationId,
        targetAgent = targetKey,
        mode = "continue",
        scope = historyScope,
        provider = sourceProvider,
    )
    if (ai.antigem.data.history.UnifiedConversationStore.isMissing(handoffResult.exceptionOrNull()) &&
        ai.antigem.data.history.UnifiedConversationStore.storageScope() == historyScope) {
        val liveConv = sourceProvider?.let { provider ->
            fun matches(c: Conversation) = c.id == conversationId && ai.antigem.data.history.UnifiedConversationStore.providerFor(c) == provider
            conversations.value.firstOrNull(::matches) ?: store.currentConversation.value?.takeIf(::matches)
        }
        if (liveConv != null && ai.antigem.data.agent.UnifiedHistorySync.mirrorNow(this, liveConv, historyScope)) {
            handoffResult = ai.antigem.data.history.UnifiedConversationStore.handoff(
                id = conversationId,
                targetAgent = targetKey,
                mode = "continue",
                scope = historyScope,
                provider = sourceProvider,
            )
        }
    }
    val handoff = handoffResult.getOrElse { return Result.failure(it) }
    val correctSource = if (sourceProvider == null) handoff.threadId == conversationId else
        handoff.nativeId == conversationId && handoff.nativeProvider == sourceProvider
    if (ai.antigem.data.history.UnifiedConversationStore.storageScope() != historyScope || !correctSource) {
        return Result.failure(IllegalStateException("历史存储配置已切换，请重试。"))
    }
    val fence = HandoffDestinationFence(historyScope, sendOrigin.snapshot(), sendOrigin.pendingAuthFence)
    val current = currentSendOrigin()
    if (handoff.context.isBlank() || !fence.matches(ai.antigem.data.history.UnifiedConversationStore.storageScope(), current.snapshot(), current.pendingAuthFence)) {
        return Result.failure(IllegalStateException("The selected context or active route changed"))
    }
    return Result.success(CrossEngineHandoffPreview(handoff, fence, targetAgent, targetAcpProvider, title, sourceAgent))
}

/** Confirm only the exact preview the user has inspected; never dispatch a prompt here. */
internal fun ChatViewModel.confirmCrossEngineHandoff(preview: CrossEngineHandoffPreview): Result<Unit> {
    val current = currentSendOrigin()
    if (!preview.fence.matches(ai.antigem.data.history.UnifiedConversationStore.storageScope(), current.snapshot(), current.pendingAuthFence)) {
        return Result.failure(IllegalStateException("The active route changed; review the handoff again"))
    }
    val targetAgent = preview.targetAgent
    val targetAcpProvider = preview.targetAcpProvider
    val handoff = preview.context
    val title = preview.sourceTitle
    val sourceAgent = preview.sourceAgent
    val hidden = ai.antigem.data.history.UnifiedConversationStore.formatHiddenHandoffBlock(handoff)
        ?: return Result.failure(IllegalStateException("The source has no transferable context"))
    if (targetAcpProvider != null) {
        val enabled = acpProviders.value.firstOrNull { it.id == targetAcpProvider.id && it.enabled }
            ?: return Result.failure(IllegalStateException("Target agent is not enabled"))
        startNewAcpChat(enabled)
    } else {
        if (targetAgent !in enabledAgents.value) return Result.failure(IllegalStateException("Target agent is not enabled"))
        startNewChatInternal(targetAgent, nativeOnly = true)
    }
    val target = store.currentConversation.value
    val expectedTarget = targetAcpProvider?.let { "acp:${it.id}" } ?: targetAgent.name.lowercase()
    if (target == null || activeTargetEngineKey() != expectedTarget ||
        backendRegistry.rustBackendFor(target)?.isDraft(target.id) != true ||
        ai.antigem.data.history.UnifiedConversationStore.storageScope() != preview.fence.historyScope) {
        return Result.failure(IllegalStateException("The target draft could not be verified"))
    }
    _pendingThreadContexts.value = listOf(
        PendingThreadContext(
            threadId = handoff.threadId,
            title = handoff.title.ifBlank { title.ifBlank { "历史对话" } },
            sourceAgent = handoff.sourceAgent.ifBlank { sourceAgent },
            mode = "continue",
            hiddenBlock = hidden,
        )
    )
    return Result.success(Unit)
}


internal fun ChatViewModel.selectConversationImpl(id: String) {
    if (dotIsolatedRegistry.contains(id)) return
    val target = requireConversation(id) ?: return
    if (dotIsolatedRegistry.isIsolated(target)) return
    val owner = backendRegistry.ownerOf(target)
    val rustTarget = backendRegistry.rustBackendFor(target)
    val useRustPaseo = owner == AgentBackendRegistry.Owner.PASEO && rustTarget != null &&
        (id.startsWith("paseo-new-") || rustTarget.conversations.value.any { it.id == id })
    val switching = store.currentConversation.value?.id != id
    if (switching) saveCurrentAttachments()
    when (owner) {
        AgentBackendRegistry.Owner.ACP -> {
            backendRegistry.detachAllExceptProvider(ProviderId.ACP)
            rustTarget?.selectConversation(id)
        }
        AgentBackendRegistry.Owner.PASEO -> {
            if (useRustPaseo) {
                backendRegistry.detachAllExceptProvider(ProviderId.PASEO)
                paseoBackend.detach()
                rustTarget?.selectConversation(id)
            } else {
                backendRegistry.detachAllExcept(keep = null)
                paseoBackend.selectConversation(id)
            }
        }
        AgentBackendRegistry.Owner.NATIVE -> {
            backendRegistry.detachAllExcept(keep = target.agent)
            backendRegistry.backendOf(target.agent).selectConversation(id)
        }
    }
    if (switching) {
        restoreAttachmentsFor(id)
        clearPendingThreadContexts()
    }
}

internal fun ChatViewModel.startPersistentStreamImpl(conversationId: String) {
    val target = conversationFor(conversationId) ?: return
    if (backendRegistry.ownerOf(target) == AgentBackendRegistry.Owner.NATIVE && target.agent == AgentKind.AGY) {
        agyBackend.startPersistentStream(conversationId)
    }
}

internal fun ChatViewModel.deleteConversationImpl(id: String) {
    val target = requireConversation(id) ?: return
    val owner = backendRegistry.ownerOf(target)
    if (owner == AgentBackendRegistry.Owner.PASEO) {
        if (backendRegistry.capabilitiesFor(target)?.supportsDelete == true) {
            backendRegistry.rustBackend(ProviderId.PASEO)?.deleteConversation(id)
            if (discardConversationDraft(id)) startNewChat()
        } else {
            ai.antigem.ui.components.AppToastHelper.showToast("Paseo 会话由 Daemon 保管；这里不删除其历史记录。", ai.antigem.ui.components.ChatToastType.INFO)
        }
        return
    }
    if (owner == AgentBackendRegistry.Owner.ACP) {
        backendRegistry.rustBackend(ProviderId.ACP)?.deleteConversation(id)
        if (discardConversationDraft(id)) startNewChat()
        return
    }
    backendRegistry.backendOf(target.agent).deleteConversation(id)
    if (discardConversationDraft(id)) startNewChat()
    // The owning backend releases saved copies after confirming native deletion.
}
/** Clear local draft resources after the owning backend accepts deletion. */

internal fun ChatViewModel.discardConversationDraft(id: String): Boolean {
    clearDraft(id)
    _conversationAttachments.remove(id)?.forEach({ discardAttachment(it) })
    if (store.currentConversation.value?.id != id) return false
    val activeAttachments = _attachments.value
    _attachments.value = emptyList()
    activeAttachments.forEach({ discardAttachment(it) })
    return true
}


internal fun ChatViewModel.forkConversationImpl(id: String) {
    val target = requireConversation(id) ?: return
    val owner = backendRegistry.ownerOf(target)
    if (owner == AgentBackendRegistry.Owner.ACP || owner == AgentBackendRegistry.Owner.PASEO) {
        val supportsFork = backendRegistry.capabilitiesFor(target)?.supportsFork == true
        if (!supportsFork) {
            if (owner == AgentBackendRegistry.Owner.ACP) {
                agentUiHooks.onErrorMessage("当前 ACP 尚未开放可安全使用的原生分叉。")
            } else {
                ai.antigem.ui.components.AppToastHelper.showToast("Paseo 会话暂不支持在本地分叉。", ai.antigem.ui.components.ChatToastType.INFO)
            }
            return
        }
        val provider = if (owner == AgentBackendRegistry.Owner.ACP) ProviderId.ACP else ProviderId.PASEO
        saveCurrentAttachments()
        backendRegistry.detachAllExceptProvider(provider)
        restoreAttachmentsFor(null)
        backendRegistry.rustBackend(provider)?.forkConversation(id)
        return
    }
    saveCurrentAttachments()
    backendRegistry.detachAllExcept(keep = target.agent)
    restoreAttachmentsFor(null)
    backendRegistry.backendOf(target.agent).forkConversation(id)
}

internal fun ChatViewModel.reconnectChatControlsImpl() {
    store.currentConversation.value?.let {
        if (backendRegistry.ownsAcp(it.id)) acpBackend.reconnectByUser(it.id)
        else backendRegistry.controlBackend(it)?.connect(it.id)
    }
}


internal fun ChatViewModel.selectChatOptionImpl(optionId: String, choiceId: String, expectedConversationId: String?) {
    val current = store.currentConversation.value
        ?.takeIf { expectedConversationId == null || it.id == expectedConversationId } ?: return
    val controls = backendRegistry.controlBackend(current)?.controls(current.id) ?: return
    val surface = routedControlSurface(controls) ?: return
    val option = controls.options.firstOrNull { it.id == optionId } ?: return
    val binding = captureControlBinding(surface, option) ?: return
    selectComposerControl(surface, option, choiceId, binding)
}


internal fun ChatViewModel.answerChatApprovalImpl(conversationId: String?, requestId: String, choiceId: String?) {
    val current = store.currentConversation.value?.takeIf { it.id == conversationId } ?: return
    val backend = backendRegistry.controlBackend(current) ?: return
    val request = backend.controls(current.id)?.approval?.takeIf { it.id == requestId } ?: return
    if (choiceId != null && request.choices.none { it.id == choiceId }) return
    backend.answerApproval(current.id, requestId, choiceId)
}


internal fun ChatViewModel.selectModelForConversationImpl(conversationId: String?, modelId: String) {
    val current = store.currentConversation.value
    if (current?.id != conversationId) return
    if (current != null && backendRegistry.ownerOf(current) == AgentBackendRegistry.Owner.ACP) {
        if (acpBackend.draftModels.select(current.id, modelId)) return
        val controls = backendRegistry.controlBackend(current)?.controls(current.id)
            ?.takeIf { it.conversationId == current.id && it.connection == ai.antigem.data.agent.AgentConnection.READY }
            ?: return
        if (controls.models.none { it.id == modelId }) return
    }
    backendRegistry.selectModel(current, modelId)
}

internal fun ChatViewModel.renameConversationImpl(id: String, title: String) {
    val target = requireConversation(id) ?: return
    backendRegistry.renameConversation(target, title)
}

/** Archives / unarchives a chat, each agent the way it stores it (AGY annotations, OpenCode session, Claude bridge list). */

internal fun ChatViewModel.setConversationArchivedImpl(id: String, archived: Boolean) {
    val target = requireConversation(id) ?: return
    if (!backendRegistry.setArchived(target, archived)) {
        ai.antigem.ui.components.AppToastHelper.showToast("Paseo Daemon 不支持取消归档。", ai.antigem.ui.components.ChatToastType.INFO)
    }
}

/** Sidebar archive view (archived chats only). Kept in memory only: the app always starts on the normal list. */

internal fun ChatViewModel.nativeAgentForMessage(messageId: String): AgentKind? =
    backendRegistry.nativeAgentForMessage(store.currentConversation.value, messageId)


internal fun ChatViewModel.approveAndExecuteTerminalToolImpl(toolCall: ai.antigem.domain.model.ToolCall, messageId: String, scope: String? = null) {
    when (nativeAgentForMessage(messageId)) {
        AgentKind.CODEX -> codexBackend.approveTool(toolCall)
        AgentKind.OPENCODE -> openCodeBackend.approveTool(toolCall)
        AgentKind.CLAUDE -> claudeBackend.approveTool(toolCall)
        AgentKind.AGY -> agyBackend.approveAndExecuteTerminalTool(toolCall, messageId, scope)
        AgentKind.DSH -> dshBackend.respondApproval(toolCall.id, allow = true)
        null -> Unit
    }
}


internal fun ChatViewModel.rejectTerminalToolImpl(toolCall: ai.antigem.domain.model.ToolCall, messageId: String, reason: String? = null) {
    when (nativeAgentForMessage(messageId)) {
        AgentKind.CODEX -> codexBackend.rejectTool(toolCall, reason)
        AgentKind.OPENCODE -> openCodeBackend.rejectTool(toolCall, reason)
        AgentKind.CLAUDE -> claudeBackend.rejectTool(toolCall, reason)
        AgentKind.AGY -> agyBackend.rejectTerminalTool(toolCall, messageId, reason)
        AgentKind.DSH -> dshBackend.respondApproval(toolCall.id, allow = false, reason = reason)
        null -> Unit
    }
}


internal fun ChatViewModel.approveAllPendingToolsImpl(list: List<PendingToolApproval>) {
    list.forEach { approveAndExecuteTerminalTool(it.toolCall, it.messageId) }
}


internal fun ChatViewModel.rejectAllPendingToolsImpl(list: List<PendingToolApproval>, reason: String? = null) {
    list.forEach { rejectTerminalTool(it.toolCall, it.messageId, reason) }
}


internal fun ChatViewModel.terminateRunningTerminalToolImpl(toolCall: ai.antigem.domain.model.ToolCall, messageId: String) {
    val conversation = store.currentConversation.value ?: return
    if (backendRegistry.ownerOf(conversation) == AgentBackendRegistry.Owner.NATIVE) {
        when (nativeAgentForMessage(messageId)) {
            AgentKind.AGY -> agyBackend.terminateRunningTerminalTool(toolCall, messageId)
            AgentKind.CODEX, AgentKind.OPENCODE, AgentKind.CLAUDE, AgentKind.DSH -> backendRegistry.stopStreaming(conversation)
            null -> Unit
        }
    } else if (messages.value.any { it.id == messageId && it.conversationId == conversation.id }) {
        backendRegistry.stopStreaming(conversation)
    }
}


internal fun ChatViewModel.proceedAfterTerminationImpl(toolCall: ai.antigem.domain.model.ToolCall, messageId: String, userInstructions: String?) {
    if (nativeAgentForMessage(messageId) == AgentKind.AGY) {
        agyBackend.proceedAfterTermination(toolCall, messageId, userInstructions)
    } else store.terminatedToolDialog.value = null
}


internal fun ChatViewModel.submitUserChoicesImpl(toolCall: ai.antigem.domain.model.ToolCall, messageId: String, responses: List<ai.antigem.data.remote.dto.AskQuestionResponseItemDto>, summaryDisplay: String) {
    when (nativeAgentForMessage(messageId)) {
        AgentKind.CODEX -> codexBackend.submitChoices(toolCall, responses)
        AgentKind.OPENCODE -> openCodeBackend.submitChoices(toolCall, responses)
        AgentKind.CLAUDE -> claudeBackend.submitChoices(toolCall, responses, summaryDisplay)
        AgentKind.AGY -> agyBackend.submitUserChoices(toolCall, messageId, responses, summaryDisplay)
        AgentKind.DSH, null -> Unit
    }
}


internal fun ChatViewModel.skipUserChoicesImpl(toolCall: ai.antigem.domain.model.ToolCall, messageId: String, responses: List<ai.antigem.data.remote.dto.AskQuestionResponseItemDto> = emptyList()) {
    when (nativeAgentForMessage(messageId)) {
        AgentKind.CODEX -> codexBackend.cancelChoices(toolCall)
        AgentKind.OPENCODE -> openCodeBackend.cancelChoices(toolCall)
        AgentKind.CLAUDE -> claudeBackend.skipChoices(toolCall)
        AgentKind.AGY -> agyBackend.skipUserChoices(toolCall, messageId, responses)
        AgentKind.DSH, null -> Unit
    }
}


internal fun ChatViewModel.cancelUserChoicesImpl(toolCall: ai.antigem.domain.model.ToolCall, messageId: String) {
    when (nativeAgentForMessage(messageId)) {
        AgentKind.CODEX -> codexBackend.cancelChoices(toolCall)
        AgentKind.OPENCODE -> openCodeBackend.cancelChoices(toolCall)
        AgentKind.CLAUDE -> claudeBackend.cancelChoices(toolCall)
        AgentKind.AGY -> agyBackend.cancelUserChoices(toolCall, messageId)
        AgentKind.DSH, null -> Unit
    }
}


/** Other chats (any agent) still running in the project at [path]. */
internal fun ChatViewModel.runningChatsInProjectImpl(path: String): Int {
    val open = store.currentConversation.value?.id
    fun Conversation.isOtherChatInProject(): Boolean =
        id != open && ai.antigem.data.checkpoint.ProjectCheckpoints.pathOf(workspaceUri) == path

    return allConversations.value.count {
        (it.isRunning || it.notFullyIdle) && it.isOtherChatInProject()
    }
}
