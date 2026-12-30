package com.agclio.ui.chat

import com.agclio.data.session.toProviderId
import com.agclio.data.session.ProviderId
import com.agclio.data.session.selectDraftCodexCloudEnvironment


import com.agclio.core.resources.R
import com.agclio.data.agent.AgentBackendRegistry
import com.agclio.data.history.UnifiedConversationStore
import com.agclio.data.local.RuntimeEnvironments
import android.app.Application
import androidx.lifecycle.viewModelScope
import com.agclio.data.preferences.AuthPreferences
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.Conversation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.agclio.ui.chat.ChatViewModel.*

/** Capture the selected row's actual provider and route before its menu closes. */
internal fun ChatViewModel.prepareHistoryStop(conversation: Conversation): (() -> Unit)? {
    if (dotIsolatedRegistry.isIsolated(conversation)) return null
    val backend = backendRegistry.rustBackendFor(conversation) ?: return null
    return backend.prepareHistoryStop(conversation) {
        !dotIsolatedRegistry.isIsolated(conversation)
    }
}

internal fun ChatViewModel.canChangeWorkingDirectoryImpl(conversation: Conversation?): Boolean =
    AuthPreferences.isRemoteEndpoint() && conversation != null && !conversation.readOnly && when (backendRegistry.ownerOf(conversation)) {
        AgentBackendRegistry.Owner.ACP -> backendRegistry.rustBackend(ProviderId.ACP).isDraft(conversation.id)
        AgentBackendRegistry.Owner.NATIVE -> conversation.agent == AgentKind.CODEX && codexBackend.canChangeWorkingDirectory()
    }


internal fun ChatViewModel.changeWorkingDirectoryImpl(conversationId: String, path: String): String? {
    val unavailable = getApplication<Application>().getString(R.string.agent_working_directory_unavailable)
    val target = store.currentConversation.value?.takeIf { it.id == conversationId && !it.readOnly } ?: return unavailable
    return when (backendRegistry.ownerOf(target)) {
        AgentBackendRegistry.Owner.ACP -> {
            val cwd = path.removePrefix("file://")
            if (cwd.startsWith('/') && cwd.none(Char::isISOControl) &&
                backendRegistry.rustBackend(ProviderId.ACP).selectDraftWorkingDirectory(conversationId, cwd)) null
            else unavailable
        }
        AgentBackendRegistry.Owner.NATIVE -> if (target.agent == AgentKind.CODEX)
            codexBackend.changeWorkingDirectory(conversationId, path).also { error ->
                if (error == null && target.id.startsWith("codex-new-")) {
                    val app = getApplication<Application>()
                    val host = RuntimeEnvironments.hostProjectPath(app, path)
                    val root = com.agclio.data.local.LocalEnvironmentManager.getProjectsDir(app)
                    val project = if (host.startsWith(root.absolutePath + "/"))
                        com.agclio.data.daemon.ProjectItem(java.io.File(path).name, path) else null
                    com.agclio.data.daemon.IdeDaemonManager.setActiveProject(project, register = project != null)
                }
            }
        else unavailable
    }
}


internal fun ChatViewModel.onProjectChangedImpl(projectPath: String) {
    // Local IDE browsing is not a conversation mutation.
    if (AuthPreferences.isRemoteEndpoint()) applyChatWorkspace(projectPath)
}

/** Change only the selected chat, using its owner's existing workspace semantics. */

internal fun ChatViewModel.applyChatWorkspace(projectPath: String, onError: (String) -> Unit = {}): Boolean {
    val chat = store.currentConversation.value?.takeUnless { it.readOnly } ?: return false
    val rust = backendRegistry.rustBackendFor(chat) ?: return false
    if (rust.isDraft(chat.id)) return rust.selectDraftWorkspace(chat.id, projectPath)
    if (chat.isCloud) return false

    val app = getApplication<Application>()
    fun identity(path: String?) = RuntimeEnvironments.workspaceIdentityPath(app, path)
    val desired = identity(projectPath)
    val checkDirectory = rust.provider == ProviderId.OPENCODE || rust.provider == ProviderId.CODEX
    val cwd = chat.workingDirectory?.let(::identity)
    val unchanged = identity(chat.workspaceUri) == desired &&
        (!checkDirectory || cwd == null || cwd == desired)
    if (!unchanged && rust.provider == ProviderId.CODEX && codexBackend.canChangeWorkingDirectory()) {
        onError("已有消息的 Codex 会话无法更改工作目录。")
    }
    return unchanged
}

internal fun ChatViewModel.canChangeChatWorkspaceImpl(conversation: Conversation?): Boolean =
    AuthPreferences.isRemoteEndpoint() && (conversation == null || (!conversation.readOnly &&
        backendRegistry.rustBackendFor(conversation)?.isDraft(conversation.id) == true))

/** Publish the active project only after the selected chat accepts it. */

internal fun ChatViewModel.selectChatWorkspaceImpl(project: com.agclio.data.daemon.ProjectItem?): Boolean {
    if (!AuthPreferences.isRemoteEndpoint()) {
        com.agclio.data.daemon.IdeDaemonManager.setActiveProject(project)
        return true
    }
    if (store.currentConversation.value == null) startNewChat()
    val conversation = store.currentConversation.value
    var failure: String? = null
    if (!applyChatWorkspace(project?.path.orEmpty()) { failure = it }) {
        agentUiHooks.onErrorMessage(failure ?: "当前会话的工作区无法切换，请新建会话或使用原生工作目录设置。")
        return false
    }
    if (conversation?.acpProvider == null && conversation?.agent == AgentKind.AGY) {
        com.agclio.data.session.RustBridgeControlStore.selectAgyCloudProject(null)
    }
    com.agclio.data.daemon.IdeDaemonManager.setActiveProject(project)
    return true
}


/**
 * Choosing a verified Git worktree is an explicit execution-directory intent,
 * unlike selecting an ordinary project for browsing. Never move an active
 * native session: reuse an unsent draft, or start a separate native draft.
 */
internal fun ChatViewModel.selectVerifiedWorktree(project: com.agclio.data.daemon.ProjectItem, runtimeId: String): Boolean {
    val app = getApplication<Application>()
    if (!AuthPreferences.isRemoteEndpoint() && RuntimeEnvironments.current(app).id != runtimeId) {
        agentUiHooks.onErrorMessage(app.getString(R.string.workspace_worktree_select_runtime_first))
        return false
    }
    if (store.currentConversation.value == null) startNewChat()
    val previous = store.currentConversation.value?.takeUnless { it.readOnly || it.isCloud } ?: return false
    val rust = backendRegistry.rustBackendFor(previous) ?: return false
    val desired = RuntimeEnvironments.workspaceIdentityPath(app, project.path)
    val current = RuntimeEnvironments.workspaceIdentityPath(app, previous.workingDirectory ?: previous.workspaceUri)
    if (rust.isDraft(previous.id)) {
        if (!rust.selectDraftWorkspace(previous.id, project.path)) return false
    } else if (current != desired) {
        saveCurrentAttachments()
        clearPendingThreadContexts()
        restoreAttachmentsFor(null)
        backendRegistry.detachAllExceptProvider(rust.provider)
        rust.startNewDraft(workspace = project.path, acpProvider = previous.acpProvider, modelId = previous.modelId)
    }
    com.agclio.data.daemon.IdeDaemonManager.setActiveProject(project, register = true)
    return true
}


internal fun ChatViewModel.startNewChatDefaultImpl() {
    startNewChat(newChatAgent.value.takeIf { it in enabledAgents.value }
        ?: if (AgentKind.AGY in enabledAgents.value) AgentKind.AGY else enabledAgents.value.firstOrNull() ?: AgentKind.AGY)
}


internal fun ChatViewModel.startNewAcpChatImpl(provider: com.agclio.data.agent.acp.AcpProvider) {
    val hostAgent = enabledAgents.value.firstOrNull { it != AgentKind.AGY }
        ?: newChatAgent.value.takeIf { it in enabledAgents.value }
        ?: enabledAgents.value.firstOrNull()
        ?: AgentKind.OPENCODE
    startNewChatInternal(hostAgent, nativeOnly = false, provider = provider)
}


internal fun ChatViewModel.selectCodexCloudEnvironmentImpl(envId: String) {
    val targetEnv = envId.trim().ifBlank { com.agclio.data.agent.codex.CodexCloudWorkspace.DEFAULT_ENV_ID }
    if (!codexBackend.rustBackend.selectDraftCodexCloudEnvironment(targetEnv)) {
        startNewChatInternal(AgentKind.CODEX, nativeOnly = true)
        if (!codexBackend.rustBackend.selectDraftCodexCloudEnvironment(targetEnv)) {
            agentUiHooks.onErrorMessage("Codex 云端环境选择未生效，请重试。")
        }
    }
}

internal fun ChatViewModel.startCloudChatImpl(projectId: String) {
    val owner = com.agclio.data.session.RustBridgeControlStore.currentAgyCloudOwner()
    if (owner == null || projectId.isBlank()) {
        agentUiHooks.onErrorMessage("云端项目归属尚未确认，请刷新后重新选择。")
        return
    }
    startNewChatInternal(AgentKind.AGY, nativeOnly = true)
    if (!setNewAgyChatCloudProject(projectId, owner)) {
        agentUiHooks.onErrorMessage("云端项目选择未生效，请重新选择。")
    }
}


internal fun ChatViewModel.startNewChatInternal(
    agent: AgentKind,
    nativeOnly: Boolean,
    provider: com.agclio.data.agent.acp.AcpProvider? = if (nativeOnly) null else acpPrefs.provider(agent),
) {
    val rustAcp = if (provider != null) backendRegistry.rustBackend(ProviderId.ACP) else null
    saveCurrentAttachments()
    if (provider != null) {
        val workspace = if (AuthPreferences.isRemoteEndpoint()) {
            store.currentConversation.value?.workspaceUri?.takeIf { it.isNotBlank() }
                ?: com.agclio.data.daemon.IdeDaemonManager.activeProject.value?.path.orEmpty()
        } else ""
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
internal fun ChatViewModel.openOpenCodeChildImpl(parentId: String, childId: String) {
    if (store.currentConversation.value?.id != parentId) return
    val child = (backendRegistry.rustBackend(ProviderId.OPENCODE)?.conversations?.value ?: openCodeBackend.conversations.value).firstOrNull {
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


internal suspend fun ChatViewModel.attachThreadReference(
    thread: UnifiedConversationStore.UnifiedThreadSummary,
): Result<Unit> {
    val historyScope = UnifiedConversationStore.storageScope()
    val origin = currentSendOrigin()
    val fence = HandoffDestinationFence(historyScope, origin.snapshot(), origin.pendingAuthFence)
    val target = activeTargetEngineKey()
    val native = thread.nativeKey
    val handoff = UnifiedConversationStore.handoff(
        id = native?.conversationId ?: thread.id,
        provider = native?.provider?.wire,
        targetAgent = target,
        mode = "reference",
        scope = historyScope,
    ).getOrElse { return Result.failure(it) }
    val hidden = UnifiedConversationStore.formatHiddenHandoffBlock(handoff)
        ?: return Result.failure(IllegalStateException("该对话暂无可引用的有效内容。"))
    val current = currentSendOrigin()
    if (!fence.matches(UnifiedConversationStore.storageScope(), current.snapshot(), current.pendingAuthFence) ||
        handoff.threadId != thread.id || activeTargetEngineKey() != target) {
        return Result.failure(IllegalStateException("当前会话已切换，未添加历史引用。"))
    }
    val item = PendingThreadContext(
        threadId = thread.id,
        title = handoff.title.ifBlank { thread.title.ifBlank { "历史对话" } },
        sourceAgent = handoff.sourceAgent.ifBlank { thread.primaryAgent },
        mode = "reference",
        hiddenBlock = hidden,
    )
    _pendingThreadContexts.update { current ->
        current.filterNot { it.threadId == thread.id } + item
    }
    return Result.success(Unit)
}


internal data class CrossEngineHandoffPreview(
    val context: UnifiedConversationStore.HandoffContext,
    val fence: HandoffDestinationFence,
    val targetAgent: AgentKind,
    val targetAcpProvider: com.agclio.data.agent.acp.AcpProvider?,
    val sourceTitle: String,
    val sourceAgent: String,
)

internal suspend fun ChatViewModel.prepareCrossEngineHandoff(
    conversationId: String,
    title: String,
    sourceAgent: String,
    targetAgent: AgentKind,
    targetAcpProvider: com.agclio.data.agent.acp.AcpProvider? = null,
    sourceProvider: String? = null,
): Result<CrossEngineHandoffPreview> {
    val sendOrigin = currentSendOrigin()
    if (targetAcpProvider == null && targetAgent !in enabledAgents.value ||
        targetAcpProvider != null && acpProviders.value.none { it.id == targetAcpProvider.id && it.enabled }) {
        return Result.failure(IllegalStateException("Target agent is not enabled"))
    }
    val targetKey = targetAcpProvider?.let { "acp:${it.id}" } ?: targetAgent.name.lowercase()
    val historyScope = UnifiedConversationStore.storageScope()
    var handoffResult = UnifiedConversationStore.handoff(
        id = conversationId,
        targetAgent = targetKey,
        mode = "continue",
        scope = historyScope,
        provider = sourceProvider,
    )
    if (UnifiedConversationStore.isMissing(handoffResult.exceptionOrNull()) &&
        UnifiedConversationStore.storageScope() == historyScope) {
        val liveConv = sourceProvider?.let { provider ->
            fun matches(c: Conversation) = c.id == conversationId && UnifiedConversationStore.providerFor(c) == provider
            conversations.value.firstOrNull(::matches) ?: store.currentConversation.value?.takeIf(::matches)
        }
        if (liveConv != null) {
            suspend fun refreshRustHandoff(): Boolean {
                if (UnifiedConversationStore.storageScope() != historyScope) return false
                handoffResult = UnifiedConversationStore.handoff(
                    id = conversationId,
                    targetAgent = targetKey,
                    mode = "continue",
                    scope = historyScope,
                    provider = sourceProvider,
                )
                return UnifiedConversationStore.isMissing(handoffResult.exceptionOrNull())
            }
            val imported = com.agclio.data.agent.UnifiedHistorySync.mirrorNow(this, liveConv, historyScope) {
                refreshRustHandoff()
            }
            if (imported && UnifiedConversationStore.isMissing(handoffResult.exceptionOrNull())) refreshRustHandoff()
        }
    }
    val handoff = handoffResult.getOrElse { return Result.failure(it) }
    val correctSource = if (sourceProvider == null) handoff.threadId == conversationId else
        handoff.nativeId == conversationId && handoff.nativeProvider == sourceProvider
    if (UnifiedConversationStore.storageScope() != historyScope || !correctSource) {
        return Result.failure(IllegalStateException("历史存储配置已切换，请重试。"))
    }
    val fence = HandoffDestinationFence(historyScope, sendOrigin.snapshot(), sendOrigin.pendingAuthFence)
    val current = currentSendOrigin()
    if (handoff.context.isBlank() || !fence.matches(UnifiedConversationStore.storageScope(), current.snapshot(), current.pendingAuthFence)) {
        return Result.failure(IllegalStateException("The selected context or active route changed"))
    }
    return Result.success(CrossEngineHandoffPreview(handoff, fence, targetAgent, targetAcpProvider, title, sourceAgent))
}

/** Confirm only the exact preview the user has inspected; never dispatch a prompt here. */
internal fun ChatViewModel.confirmCrossEngineHandoff(preview: CrossEngineHandoffPreview): Result<Unit> {
    val current = currentSendOrigin()
    if (!preview.fence.matches(UnifiedConversationStore.storageScope(), current.snapshot(), current.pendingAuthFence)) {
        return Result.failure(IllegalStateException("The active route changed; review the handoff again"))
    }
    val targetAgent = preview.targetAgent
    val targetAcpProvider = preview.targetAcpProvider
    val handoff = preview.context
    val title = preview.sourceTitle
    val sourceAgent = preview.sourceAgent
    val hidden = UnifiedConversationStore.formatHiddenHandoffBlock(handoff)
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
        UnifiedConversationStore.storageScope() != preview.fence.historyScope) {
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


internal fun ChatViewModel.selectConversationImpl(id: String, provider: ProviderId? = null) {
    pendingColdHistoryOpen?.cancel()
    if (dotIsolatedRegistry.contains(id)) return
    fun liveCandidate() = backendRegistry.findConversation(id, store.currentConversation.value, provider)
    fun retainedCandidate() = backendRegistry.findHistorySelectionCandidate(id, provider)
    val live = liveCandidate()
    if (live != null) {
        selectResolvedHistory(live)
        return
    }
    // Native DSH child rows need not be part of the ordinary history list.
    // Reuse the exact focused parent's confirmed child directory, never synthesize a normal conversation.
    val parent = store.currentConversation.value
    val dsh = parent?.takeIf { it.toProviderId() == ProviderId.DSH }?.let(backendRegistry::rustBackendFor)
    if ((provider == null || provider == ProviderId.DSH) && parent != null && dsh != null && dsh.dshFocusToken(parent.id) != null) {
        val catalog = (dsh.nativeExt.value as? kotlinx.serialization.json.JsonObject)
            ?.get("dshSubagentCatalog") as? kotlinx.serialization.json.JsonArray
        if (catalog?.any { row ->
                val entry = row as? kotlinx.serialization.json.JsonObject
                entry?.get("id") == kotlinx.serialization.json.JsonPrimitive(id) &&
                    entry?.get("mode") != kotlinx.serialization.json.JsonPrimitive("external")
            } == true) {
            selectOwnedHistory(id, dsh)
            return
        }
    }
    val candidate = retainedCandidate() ?: coldHistoryCandidate(id, provider)
    val expectedOwner = localHistoryOwner.value
    if (candidate == null || expectedOwner == null) {
        agentUiHooks.onErrorMessage("会话已不可用，请刷新会话列表。")
        return
    }
    val app = getApplication<Application>()
    val previousFocus = store.currentConversation.value?.id
    pendingColdHistoryOpen = viewModelScope.launch {
        try {
            if (withContext(Dispatchers.IO) { com.agclio.data.local.currentLocalHistoryCatalogOwner(app) } != expectedOwner) return@launch
            // The cached row is only selection intent. The actual Rust session open remains authoritative.
            com.agclio.data.local.LocalServerManager.prepareLocalChatHost(app)
            if (localHistoryOwner.value != expectedOwner || store.currentConversation.value?.id != previousFocus ||
                withContext(Dispatchers.IO) { com.agclio.data.local.currentLocalHistoryCatalogOwner(app) } != expectedOwner) return@launch
            val target = liveCandidate() ?: retainedCandidate() ?: coldHistoryCandidate(id, provider) ?: run {
                agentUiHooks.onErrorMessage("会话已不可用，请刷新会话列表。")
                return@launch
            }
            if (target.toProviderId() == candidate.toProviderId()) selectResolvedHistory(target)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (localHistoryOwner.value == expectedOwner) agentUiHooks.onErrorMessage(failure.message ?: "会话尚未就绪。")
        }
    }
}

private fun ChatViewModel.selectResolvedHistory(target: Conversation) {
    val id = target.id
    if (dotIsolatedRegistry.isIsolated(target)) return
    val owner = backendRegistry.rustBackendFor(target) ?: return
    selectOwnedHistory(id, owner)
}

private fun ChatViewModel.selectOwnedHistory(id: String, owner: com.agclio.data.session.RustAgentChatBackend) {
    val current = store.currentConversation.value
    val switching = current?.id != id || backendRegistry.rustBackendFor(current) !== owner
    if (switching) saveCurrentAttachments()
    backendRegistry.detachAllExceptProvider(owner.provider)
    owner.selectConversation(id)
    if (switching) {
        restoreAttachmentsFor(id)
        clearPendingThreadContexts()
    }
}

/** The directory has already confirmed the exact worker key; never look up its ID across providers. */
internal fun ChatViewModel.openLinkedVoiceOperation(operation: com.agclio.data.session.LinkedVoiceOperation): Boolean {
    if (!linkedOperationCurrent(operation)) return false
    pendingColdHistoryOpen?.cancel()
    selectOwnedHistory(operation.worker.conversationId, backendRegistry.rustBackend(ProviderId.CODEX))
    return true
}

internal fun ChatViewModel.startPersistentStreamImpl(conversationId: String) {
    val target = conversationFor(conversationId) ?: return
    if (backendRegistry.ownerOf(target) == AgentBackendRegistry.Owner.NATIVE && target.agent == AgentKind.AGY) {
        agyBackend.startPersistentStream(conversationId)
    }
}

internal fun ChatViewModel.deleteConversationImpl(id: String, onDeleted: () -> Unit = {}) {
    val target = requireConversation(id) ?: return
    // Freeze the deleted row's true draft owner before starting the async native command.
    val scope = pendingInputScope(currentSendOrigin(target), id, newChatAgent.value.name)
    backendRegistry.deleteConversation(target, onDeleted = {
        discardConversationDraft(id, scope)
        onDeleted()
    }, onFailure = { agentUiHooks.onErrorMessage(it) })
}

internal fun ChatViewModel.discardConversationDraft(id: String, scope: String) {
    clearDraft(id, scope)
    val parked = _conversationAttachments.remove(scope).orEmpty()
    val active = store.currentConversation.value?.id == id && attachmentScopeKey(id) == scope
    val visible = if (active) _attachments.value else emptyList()
    if (active) {
        // Stop only preparation for the deleted conversation, not another owner's picks.
        restoreAttachmentsFor(null)
        clearPendingThreadContexts()
    }
    (parked + visible).distinctBy { it.id }.forEach { discardAttachment(it) }
}

private fun ChatViewModel.forkWithReceipt(target: Conversation, lastTurnId: String? = null,
    onSelected: () -> Unit = {}) {
    val original = currentSendOrigin()
    val originalFocus = attachmentFocus()
    val maySelect = { attachmentFocus() == originalFocus && original.matchesSendOwner(currentSendOrigin()) }
    val beforeSelect = {
        saveCurrentAttachments()
        backendRegistry.detachAllExceptProvider(target.toProviderId())
    }
    val afterSelect: (String) -> Unit = { id ->
        restoreAttachmentsFor(id)
        clearPendingThreadContexts()
        onSelected()
    }
    val failure: (String) -> Unit = { agentUiHooks.onErrorMessage(it) }
    if (lastTurnId == null) {
        backendRegistry.forkConversation(target, maySelect, beforeSelect, afterSelect, failure)
    } else {
        val backend = backendRegistry.rustBackendFor(target) ?: return failure("会话所属后端不可用。")
        backend.forkCodexConversationThroughTurn(target.id, lastTurnId, maySelect, beforeSelect, afterSelect, failure)
    }
}

internal fun ChatViewModel.forkConversationImpl(id: String, onSelected: () -> Unit = {}) {
    val target = requireConversation(id) ?: return
    val owner = backendRegistry.ownerOf(target)
    if (owner == AgentBackendRegistry.Owner.ACP &&
        backendRegistry.capabilitiesFor(target)?.supportsFork != true) {
        agentUiHooks.onErrorMessage("当前 ACP 尚未开放可安全使用的原生分叉。")
        return
    }
    forkWithReceipt(target, onSelected = onSelected)
}

internal fun ChatViewModel.forkCodexReplyThroughTurn(id: String, lastTurnId: String) {
    val target = store.currentConversation.value?.takeIf { it.id == id && !it.readOnly && it.agent == AgentKind.CODEX && it.acpProvider == null } ?: return
    forkWithReceipt(target, lastTurnId = lastTurnId)
}


internal fun ChatViewModel.reconnectChatControlsImpl() {
    val chat = store.currentConversation.value?.takeUnless { it.readOnly } ?: return
    val owner = backendRegistry.rustBackendFor(chat) ?: return
    if (!owner.isDraft(chat.id)) owner.connect(chat.id)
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
        val controls = backendRegistry.controlBackend(current)?.controls(current.id)
            ?.takeIf { it.conversationId == current.id && it.connection == com.agclio.data.agent.AgentConnection.READY }
            ?: return
        if (controls.models.none { it.id == modelId }) return
    }
    backendRegistry.selectModel(current, modelId)
    com.agclio.data.local.LocalAgentLifecycleSignal.commitModelSelection()
    viewModelScope.launch { wakeActiveProviderForIntent(reason = "modelSwitch", onlyIfSleeping = true) }
}

internal fun ChatViewModel.renameConversationImpl(id: String, title: String) {
    val target = requireConversation(id) ?: return
    backendRegistry.renameConversation(target, title)
}

/** Archives / unarchives a chat, each agent the way it stores it (AGY annotations, OpenCode session, Claude bridge list). */

internal fun ChatViewModel.setConversationArchivedImpl(id: String, archived: Boolean) {
    val target = requireConversation(id) ?: return
    backendRegistry.setArchived(target, archived)
}

/** Sidebar archive view (archived chats only). Kept in memory only: the app always starts on the normal list. */

internal fun ChatViewModel.nativeAgentForMessage(messageId: String): AgentKind? =
    backendRegistry.nativeAgentForMessage(store.currentConversation.value, messageId)


/** Single native message-card interaction boundary replacing 5 repeated `when (agent)` switches. */
private interface NativeMessageInteractionAdapter {
    fun approveTool(toolCall: com.agclio.domain.model.ToolCall, messageId: String, scope: String?)
    fun rejectTool(toolCall: com.agclio.domain.model.ToolCall, messageId: String, reason: String?)
    fun submitChoices(
        toolCall: com.agclio.domain.model.ToolCall,
        messageId: String,
        responses: List<com.agclio.data.remote.dto.AskQuestionResponseItemDto>,
        summaryDisplay: String,
    ) = Unit
    fun skipChoices(
        toolCall: com.agclio.domain.model.ToolCall,
        messageId: String,
        responses: List<com.agclio.data.remote.dto.AskQuestionResponseItemDto>,
    ) = cancelChoices(toolCall, messageId)
    fun cancelChoices(toolCall: com.agclio.domain.model.ToolCall, messageId: String) = Unit
}

private fun ChatViewModel.messageInteractionAdapter(messageId: String): NativeMessageInteractionAdapter? =
    when (nativeAgentForMessage(messageId)) {
        AgentKind.CODEX -> object : NativeMessageInteractionAdapter {
            override fun approveTool(toolCall: com.agclio.domain.model.ToolCall, messageId: String, scope: String?) = codexBackend.approveTool(toolCall)
            override fun rejectTool(toolCall: com.agclio.domain.model.ToolCall, messageId: String, reason: String?) = codexBackend.rejectTool(toolCall, reason)
            override fun submitChoices(toolCall: com.agclio.domain.model.ToolCall, messageId: String, responses: List<com.agclio.data.remote.dto.AskQuestionResponseItemDto>, summaryDisplay: String) = codexBackend.submitChoices(toolCall, responses)
            override fun cancelChoices(toolCall: com.agclio.domain.model.ToolCall, messageId: String) = codexBackend.cancelChoices(toolCall)
        }
        AgentKind.OPENCODE -> object : NativeMessageInteractionAdapter {
            override fun approveTool(toolCall: com.agclio.domain.model.ToolCall, messageId: String, scope: String?) = openCodeBackend.approveTool(toolCall)
            override fun rejectTool(toolCall: com.agclio.domain.model.ToolCall, messageId: String, reason: String?) = openCodeBackend.rejectTool(toolCall, reason)
            override fun submitChoices(toolCall: com.agclio.domain.model.ToolCall, messageId: String, responses: List<com.agclio.data.remote.dto.AskQuestionResponseItemDto>, summaryDisplay: String) = openCodeBackend.submitChoices(toolCall, responses)
            override fun cancelChoices(toolCall: com.agclio.domain.model.ToolCall, messageId: String) = openCodeBackend.cancelChoices(toolCall)
        }
        AgentKind.CLAUDE -> object : NativeMessageInteractionAdapter {
            override fun approveTool(toolCall: com.agclio.domain.model.ToolCall, messageId: String, scope: String?) = claudeBackend.approveTool(toolCall)
            override fun rejectTool(toolCall: com.agclio.domain.model.ToolCall, messageId: String, reason: String?) = claudeBackend.rejectTool(toolCall, reason)
            override fun submitChoices(toolCall: com.agclio.domain.model.ToolCall, messageId: String, responses: List<com.agclio.data.remote.dto.AskQuestionResponseItemDto>, summaryDisplay: String) = claudeBackend.submitChoices(toolCall, responses, summaryDisplay)
            override fun skipChoices(toolCall: com.agclio.domain.model.ToolCall, messageId: String, responses: List<com.agclio.data.remote.dto.AskQuestionResponseItemDto>) = claudeBackend.skipChoices(toolCall)
            override fun cancelChoices(toolCall: com.agclio.domain.model.ToolCall, messageId: String) = claudeBackend.cancelChoices(toolCall)
        }
        AgentKind.AGY -> object : NativeMessageInteractionAdapter {
            override fun approveTool(toolCall: com.agclio.domain.model.ToolCall, messageId: String, scope: String?) = agyBackend.approveAndExecuteTerminalTool(toolCall, messageId, scope)
            override fun rejectTool(toolCall: com.agclio.domain.model.ToolCall, messageId: String, reason: String?) = agyBackend.rejectTerminalTool(toolCall, messageId, reason)
            override fun submitChoices(toolCall: com.agclio.domain.model.ToolCall, messageId: String, responses: List<com.agclio.data.remote.dto.AskQuestionResponseItemDto>, summaryDisplay: String) = agyBackend.submitUserChoices(toolCall, messageId, responses, summaryDisplay)
            override fun skipChoices(toolCall: com.agclio.domain.model.ToolCall, messageId: String, responses: List<com.agclio.data.remote.dto.AskQuestionResponseItemDto>) = agyBackend.skipUserChoices(toolCall, messageId, responses)
            override fun cancelChoices(toolCall: com.agclio.domain.model.ToolCall, messageId: String) = agyBackend.cancelUserChoices(toolCall, messageId)
        }
        AgentKind.DSH -> object : NativeMessageInteractionAdapter {
            override fun approveTool(toolCall: com.agclio.domain.model.ToolCall, messageId: String, scope: String?) = dshBackend.respondApproval(toolCall.id, allow = true)
            override fun rejectTool(toolCall: com.agclio.domain.model.ToolCall, messageId: String, reason: String?) = dshBackend.respondApproval(toolCall.id, allow = false, reason = reason)
        }
        null -> null
    }

internal fun ChatViewModel.approveAndExecuteTerminalToolImpl(toolCall: com.agclio.domain.model.ToolCall, messageId: String, scope: String? = null) {
    messageInteractionAdapter(messageId)?.approveTool(toolCall, messageId, scope)
}

internal fun ChatViewModel.rejectTerminalToolImpl(toolCall: com.agclio.domain.model.ToolCall, messageId: String, reason: String? = null) {
    messageInteractionAdapter(messageId)?.rejectTool(toolCall, messageId, reason)
}

internal fun ChatViewModel.terminateRunningTerminalToolImpl(toolCall: com.agclio.domain.model.ToolCall, messageId: String) {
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

internal fun ChatViewModel.proceedAfterTerminationImpl(toolCall: com.agclio.domain.model.ToolCall, messageId: String, userInstructions: String?) {
    if (nativeAgentForMessage(messageId) == AgentKind.AGY) {
        agyBackend.proceedAfterTermination(toolCall, messageId, userInstructions)
    } else store.terminatedToolDialog.value = null
}

internal fun ChatViewModel.submitUserChoicesImpl(toolCall: com.agclio.domain.model.ToolCall, messageId: String, responses: List<com.agclio.data.remote.dto.AskQuestionResponseItemDto>, summaryDisplay: String) {
    messageInteractionAdapter(messageId)?.submitChoices(toolCall, messageId, responses, summaryDisplay)
}

internal fun ChatViewModel.skipUserChoicesImpl(toolCall: com.agclio.domain.model.ToolCall, messageId: String, responses: List<com.agclio.data.remote.dto.AskQuestionResponseItemDto> = emptyList()) {
    messageInteractionAdapter(messageId)?.skipChoices(toolCall, messageId, responses)
}

internal fun ChatViewModel.cancelUserChoicesImpl(toolCall: com.agclio.domain.model.ToolCall, messageId: String) {
    messageInteractionAdapter(messageId)?.cancelChoices(toolCall, messageId)
}


/** Other chats (any agent) still running in the project at [path]. */
internal fun ChatViewModel.runningChatsInProjectImpl(path: String): Int {
    val open = store.currentConversation.value?.id
    fun Conversation.isOtherChatInProject(): Boolean =
        id != open && com.agclio.data.checkpoint.ProjectCheckpoints.pathOf(workspaceUri) == path

    return allConversations.value.count {
        (it.isRunning || it.notFullyIdle) && it.isOtherChatInProject()
    }
}
