package ai.antigem.data.agent.agy

import ai.antigem.data.agent.agy.AgyChatBackend.*
import ai.antigem.core.resources.R
import android.app.Application
import android.net.Uri
import androidx.lifecycle.viewModelScope
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.remote.AgyHubClient
import ai.antigem.data.remote.services.AgyHubPinnedOperation
import ai.antigem.data.remote.RemoteServerManager
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.chat.ChatErrorPresentation
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.ModelQuota
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import android.util.Log
import java.util.UUID
import ai.antigem.data.agent.AgentChatBackend
import ai.antigem.data.agent.AgentChatOptionsBackend
import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentControlChoice
import ai.antigem.data.agent.AgentControlScope
import ai.antigem.data.agent.AgentControlPlacement
import ai.antigem.data.local.RustPermissionManager
import ai.antigem.domain.model.agyReasoningVariants
import ai.antigem.data.agent.updateConversationRow
import ai.antigem.data.agent.updateFocusedConversation
import ai.antigem.domain.model.AgentKind
import ai.antigem.data.agent.ChatSessionStore
import ai.antigem.data.agent.mergeAgentConversations
import ai.antigem.domain.model.PendingToolApproval
import kotlinx.coroutines.CoroutineScope

internal fun AgyChatBackend.queueOrigin(runtimeId: String? = null): QueueOrigin {
    val manager = ai.antigem.data.local.LocalServerManager
    val status = runtimeId?.let(manager::agyHubStatusForRuntime) ?: manager.agyHubPreviewStatus.value
    val local = manager.ownsAgyHub()
    return QueueOrigin(
        if (local && status.port != null) "http://127.0.0.1:${status.port}" else AuthPreferences.currentHubUrl,
        AuthPreferences.currentBridgeHttpUrl, status.hostGeneration, status.generation, status.accountRevision,
        if (local) 0L else ai.antigem.data.remote.AgyAccounts.executionGeneration,
        if (local) status.runtimeId else null)
}

internal fun AgyChatBackend.conversationQueueOrigin(id: String): QueueOrigin = queueOrigin(nativeRuntimeId(id))

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal fun AgyChatBackend.observeChatOptionsImpl(modelId: String): Flow<List<AgentControl>> {
    val reasoning = enabledModels.map { models ->
        val variants = agyReasoningVariants(models, modelId)
        if (variants.isEmpty()) null else AgentControl("reasoning-model", "推理", modelId,
            variants.map { AgentControlChoice(it.model.id, it.tierLabel.ifBlank { it.model.displayName }) },
            category = "thought_level")
    }.distinctUntilChanged()
    val hubTarget = combine(
        authPrefs.agyHubUrl.distinctUntilChanged(), authPrefs.observeRemoteMode(),
        LocalServerManager.agyHubPreviewStatus.map { status ->
            listOf(status.phase, status.runtimeId, status.generation, status.accountRevision, status.port, status.hostGeneration)
        }.distinctUntilChanged(),
        LocalServerManager.rustHostStatus.map { LocalServerManager.rustHostConnection().generation }.distinctUntilChanged()
    ) { url, remote, status, host -> listOf(url, remote, status, host) }.distinctUntilChanged()
    val security = hubTarget.flatMapLatest {
        flow<List<AgentControl>> {
            // The pinned RPC resolves the actual local port. The settings manager
            // takes the configured endpoint identity, not the transient RPC address.
            if (LocalServerManager.ownsAgyHub() && LocalServerManager.currentAgyHubRpcBinding() == null) {
                emit(emptyList())
                return@flow
            }
            val url = AuthPreferences.currentHubUrl
            // Join the initial settings read so we never expose an old account snapshot,
            // but avoid clearing and blocking when settings for the active Hub are already loaded
            // (e.g. while sliding between AGY model reasoning tiers).
            if (securityManager.globalSecuritySettings.value == null) {
                emit(emptyList())
                securityManager.loadSecurityAndProjectSettings(url).join()
            } else {
                securityManager.loadSecurityAndProjectSettings(url)
            }
            val settings = combine(currentConversation, securityManager.globalSecuritySettings, securityManager.projectsList) { conv, global, _ ->
                if (AuthPreferences.currentHubUrl != url || !canConfigureConversationSecurity(conv)) null
                else global?.let { conversationSecurityProject(conv) to it }
            }.distinctUntilChanged()
            val permissions = settings.map { pair ->
                pair?.let { (project, global) ->
                    val inherited = project != null &&
                        project.autoExecutionPolicy == null &&
                        project.fileAccessPolicy == null
                    listOf(
                        project?.id,
                        inherited,
                        project?.autoExecutionPolicy ?: global.autoExecutionPolicy,
                        project?.fileAccessPolicy ?: global.nonWorkspaceFileAccessPolicy
                    )
                }
            }.distinctUntilChanged().flatMapLatest { effective -> flow {
                // Do not combine the new project's review state with the old project's permission catalog.
                emit(null as AgentControl?)
                if (effective == null) return@flow
                val projectId = effective[0] as String?
                val inherited = effective[1] as Boolean
                val command = effective[2] as String?
                val fileAccess = effective[3] as String?
                val catalog = try {
                    RustPermissionManager.catalog(source = "agy-hub", agyHubContext = org.json.JSONObject()
                        .put("hasGlobal", true)
                        .put("hasProject", projectId != null)
                        .put("inherited", inherited)
                        .put("autoExecutionPolicy", command)
                        .put("fileAccessPolicy", fileAccess))
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: Exception) { null } ?: return@flow
                val options = catalog.shortcuts
                val title = if (projectId != null) {
                    if (catalog.customPreset) "权限 · 自定义" else "权限"
                } else if (catalog.customPreset) "权限 · 全局自定义" else "权限 · 全局"
                emit(AgentControl("permission", title, options.firstOrNull { it.selected }?.id,
                    options.map { option ->
                        when (option.id) {
                            "wide" -> AgentControlChoice(option.id,
                                application.getString(R.string.quick_permission_extended),
                                application.getString(R.string.quick_permission_extended_description))
                            "auto" -> AgentControlChoice(option.id,
                                application.getString(R.string.quick_permission_complete),
                                application.getString(R.string.quick_permission_complete_description))
                            else -> AgentControlChoice(option.id, option.id, permissionKind = option.kind)
                        }
                    }, category = "permission", scope = if (projectId == null) AgentControlScope.GLOBAL else AgentControlScope.WORKSPACE,
                    confirmedWrite = true, placement = AgentControlPlacement.QUICK,
                    quickChoiceIds = setOf("manual", "smart", "auto")))
            } }
            emitAll(permissions.map { permission -> listOfNotNull(permission).filter { it.choices.isNotEmpty() } })
        }
    }
    return combine(reasoning, security) { effort, controls -> listOfNotNull(effort) + controls }
}

internal fun AgyChatBackend.selectChatOptionImpl(conversationId: String?, modelId: String, optionId: String, choiceId: String) {
    val conv = currentConversation.value
    if (conv?.id != conversationId || (conv != null && (conv.agent != kind || conv.acpProvider != null || conv.paseo)) ||
        selectedModelId.value != modelId || optionId != "reasoning-model") return
    if (agyReasoningVariants(enabledModels.value, modelId).any { it.model.id == choiceId }) selectModel(choiceId)
}

internal fun AgyChatBackend.confirmedChatOptionsScopeImpl(): Any? {
    val conv = currentConversation.value
    if (!canConfigureConversationSecurity(conv)) return null
    return Triple(queueOrigin(), conv?.workspaceUri, conversationSecurityProject(conv)?.id)
}

internal fun AgyChatBackend.selectConfirmedChatOptionImpl(conversationId: String?, modelId: String, optionId: String, choiceId: String,
                                       onComplete: (Boolean) -> Unit) {
    val conv = currentConversation.value
    if (conv?.id != conversationId || (conv != null && (conv.agent != kind || conv.acpProvider != null || conv.paseo)) ||
        selectedModelId.value != modelId || !canConfigureConversationSecurity(conv)) {
        onComplete(false)
        return
    }
    val project = conversationSecurityProject(conv)
    when (optionId) {
        "permission" -> if (choiceId in setOf("inherit", "manual", "smart", "wide", "auto"))
            securityManager.applySecurityPreset(project, choiceId, onComplete) else onComplete(false)
        "review" -> if (choiceId in setOf("ARTIFACT_REVIEW_MODE_ALWAYS", "ARTIFACT_REVIEW_MODE_AUTO", "ARTIFACT_REVIEW_MODE_TURBO")) {
            if (project != null) securityManager.updateProjectReview(project, choiceId, onComplete)
            else securityManager.updateGlobalArtifactReviewMode(choiceId, onComplete)
        } else onComplete(false)
        else -> onComplete(false)
    }
}

internal fun AgyChatBackend.startNewChatImpl() {
    if (_messages.value.isEmpty()) _currentConversation.value?.let { unstartedCascadeIds.remove(it.id) }
    // A draft can be reconstructed while the app is hidden. Visible demand is admitted centrally.
    persistentStreamJob?.cancel()
    persistentStreamJob = null
    activeStreamConversationId = null
    currentAssistantMsgId = null
    currentTurnStartStep = 0
    totalStepsCount = 0
    isPromptInFlight = false
    hasStartedRunning = false
    hasSeenTurnActivity = false
    _isStreaming.value = false
    _bridgeStatusMessage.value = null
    clearOptimisticSend()
    _streamRun.value = null
    _queuedMessages.value = emptyList()
    // a new chat starts on the model the user last picked, not on the one an opened chat showed
    _availableModels.value.firstOrNull { it.id == pickedModelId || it.key == pickedModelId }
        ?.let { _selectedModelId.value = it.id }

    val modelToUse = if (_selectedModelId.value.isNotBlank()) {
        ai.antigem.data.remote.AgyHubClient.resolveModelEnum(_selectedModelId.value)
    } else {
        (_enabledModels.value.firstOrNull()?.id ?: "")
    }
    val defaultWorkspaceUri = ai.antigem.data.agent.activeWorkspaceUri()
    // a cloud project picked in the project chooser: the chat runs in Google's cloud (Remote Agents)
    val cloudProject = AgyCloud.selectedProjectId.value?.takeIf { AgyCloud.enabled.value }
    val newConv = Conversation(
        id = UUID.randomUUID().toString(),
        title = "New Chat",
        modelId = modelToUse,
        sessionId = UUID.randomUUID().toString(),
        workspaceUri = if (cloudProject != null) "" else defaultWorkspaceUri,
        cloudProjectId = cloudProject
    )
    unstartedCascadeIds.add(newConv.id)
    _currentConversation.value = newConv
    trajectoryEngine.reset(newConv.id, force = true)
    uiHooks.onChatFocusChanged(newConv.id)
    _messages.value = emptyList()
    _isLoadingConversation.value = false
    _conversationError.value = null
}

internal fun AgyChatBackend.selectConversationImpl(id: String) {
    if (_messages.value.isEmpty()) _currentConversation.value?.takeIf { it.id != id }
        ?.let { unstartedCascadeIds.remove(it.id) }
    Log.d("CHAT_OPEN_DEBUG", "👉 [ChatViewModel.selectConversation] id=$id, activeStreamId=$activeStreamConversationId, isLoading=${_isLoadingConversation.value}, msgCount=${_messages.value.size}")
    if (id == activeStreamConversationId && !_isLoadingConversation.value && _messages.value.isNotEmpty()) {
        Log.d("CHAT_OPEN_DEBUG", "👉 [ChatViewModel.selectConversation] Skipped: already active conversation with messages")
        return
    }

    persistentStreamJob?.cancel()
    persistentStreamJob = null
    activeStreamConversationId = id
    currentAssistantMsgId = null
    currentTurnStartStep = 0
    totalStepsCount = 0
    isPromptInFlight = false
    hasStartedRunning = false
    hasSeenTurnActivity = false
    trajectoryEngine.reset(id, force = true)
    uiHooks.onChatFocusChanged(id)
    currentTrajectoryId = ""
    _isStreaming.value = false
    _bridgeStatusMessage.value = null
    _messages.value = emptyList()
    _isLoadingConversation.value = true
    clearOptimisticSend()
    _streamRun.value = null
    _queuedMessages.value = emptyList()

    backendScope.launch {
        _conversationError.value = null

        val conv = _conversations.value.find { it.id == id }
            ?: Conversation(id = id, title = "Antigravity Chat", sessionId = id)
        Log.d("CHAT_OPEN_DEBUG", "👉 [ChatViewModel.selectConversation] Launching stream for conv: title='${conv.title}', id=${conv.id}")
        _currentConversation.value = conv
        // this app's pending queued sends for the chat (the daemon's queue arrives with the first frame)
        refreshQueuedMessages(id)
        _selectedModelId.value = chatModels[id] ?: conv.modelId.takeIf { it.isNotBlank() }
            ?: _availableModels.value.firstOrNull { it.id == pickedModelId || it.key == pickedModelId }?.id
            ?: _availableModels.value.firstOrNull { it.isDefault }?.id.orEmpty()
        // Reuse the recorded owner rather than the currently selected environment.
        if (!conv.isCloud && ai.antigem.data.local.LocalServerManager.ownsAgyHub()) {
            val owner = targetRuntime(conv)
            if (owner != null) {
                val manager = ai.antigem.data.local.LocalServerManager
                // A verified binding is already usable; do not queue behind startup or
                // wait for the foreground environment when opening another runtime's history.
                if (manager.currentAgyHubRpcBinding(owner) == null) {
                    manager.ensureAgyHubStarted(application, owner)?.join()
                    withTimeoutOrNull(45_000L) {
                        manager.agyHubStatuses.first { statuses ->
                            statuses[owner]?.phase != LocalServerManager.AgyHubPreviewPhase.STARTING
                        }
                    }
                }
            }
        } else if (conv.isCloud) {
            ai.antigem.data.local.LocalServerManager.ensureAgyHubStarted(application)
        }
        if (activeStreamConversationId != id) return@launch
        // Selecting an ID alone is not evidence that the active Hub owns it.
        if (!localCascadeMatches(id, conv.isCloud)) {
            _conversationError.value = "AGY 会话所属环境尚未连接或无法确认。"
            _isLoadingConversation.value = false
            return@launch
        }

        knownDaemonCascadeIds.add(id)

        // Connect persistent stream for real-time live streaming.
        // StreamAgentStateUpdates delivers the complete history in Chunk 0!
        startPersistentStream(id)
    }
}

/**
 * The project chooser picked a cloud project ([projectId]) or a local one (null). New chats start there, and the
 * chat on screen moves there too while nothing was sent in it yet.
 */
internal fun AgyChatBackend.setNewChatCloudProjectImpl(projectId: String?) {
    AgyCloud.select(projectId)
    val conv = _currentConversation.value ?: return
    if (conv.agent != AgentKind.AGY || _messages.value.isNotEmpty() || conv.cloudProjectId == projectId) return
    if (knownDaemonCascadeIds.contains(conv.id)) {
        // nothing sent yet, but the chat already exists on the hub (e.g. a voice call started it) and a hub chat
        // can't move between the cloud and the hub's machine: a fresh chat starts in the picked place instead
        startNewChat()
        return
    }
    _currentConversation.value = conv.copy(cloudProjectId = projectId, workspaceUri = if (projectId != null) "" else conv.workspaceUri)
}

internal fun AgyChatBackend.pinCascadeAction(id: String): AgyHubPinnedOperation? {
    val conv = _currentConversation.value?.takeIf { it.id == id }
        ?: _conversations.value.find { it.id == id }
    return try {
        check(localCascadeMatches(id, conv?.isCloud == true)) { "AGY 会话所属环境尚未连接或无法确认。" }
        AgyHubPinnedOperation.capture(conv?.let { targetRuntime(it) })
    } catch (failure: Exception) {
        uiHooks.onErrorMessage(failure.message ?: "AGY 会话连接不可用。")
        null
    }
}

internal fun AgyChatBackend.deleteConversationImpl(id: String) {
    val pinned = pinCascadeAction(id) ?: return
    val connection = ai.antigem.data.local.RustPublicServices.editorConnectionScope()
    backendScope.launch(pinned) {
        val hubUrl = AuthPreferences.currentHubUrl
        val deleted = agyHubClient.deleteCascadeTrajectory(id, hubUrl)
        if (deleted.getOrNull() != true) {
            uiHooks.onErrorMessage("无法删除：${deleted.exceptionOrNull()?.message ?: "Hub 未确认删除"}")
            return@launch
        }
        _conversations.value = _conversations.value.filter { it.id != id }
        knownDaemonCascadeIds.remove(id)
        unstartedCascadeIds.remove(id)
        ai.antigem.data.files.AttachedFiles.deleteChatCopies(application, id, connection)
        if (_currentConversation.value?.id == id) {
            val remaining = _conversations.value
            if (remaining.isNotEmpty()) {
                selectConversation(remaining.first().id)
            } else {
                startNewChat()
            }
        }
    }
}

/** Renames a chat: the daemon stores the title in its annotations and the summaries stream pushes it back. */
internal fun AgyChatBackend.renameConversationImpl(id: String, title: String) {
    val clean = title.trim().ifBlank { return }
    val pinned = pinCascadeAction(id) ?: return
    val oldTitle = _conversations.value.find { it.id == id }?.title
    _conversations.updateConversationRow(id) { it.copy(title = clean) }
    _currentConversation.updateFocusedConversation(id) { it.copy(title = clean) }
    backendScope.launch(pinned) {
        agyHubClient.updateConversationTitle(id, clean, AuthPreferences.currentHubUrl).onFailure { e ->
            Log.w("AgyChatBackend", "rename failed: ${e.message}")
            if (oldTitle != null) {
                _conversations.updateConversationRow(id) { if (it.title == clean) it.copy(title = oldTitle) else it }
                _currentConversation.updateFocusedConversation(id) { if (it.title == clean) it.copy(title = oldTitle) else it }
            }
            uiHooks.onErrorMessage("无法重命名：${e.message}")
        }
    }
}

/** Archives / unarchives a chat: the daemon stores it in the chat's annotations and the summaries stream pushes it back. */
internal fun AgyChatBackend.setArchivedImpl(id: String, archived: Boolean) {
    val before = _conversations.value.find { it.id == id }?.archived ?: return
    if (before == archived) return
    val pinned = pinCascadeAction(id) ?: return
    _conversations.updateConversationRow(id) { it.copy(archived = archived) }
    _currentConversation.updateFocusedConversation(id) { it.copy(archived = archived) }
    backendScope.launch(pinned) {
        agyHubClient.setConversationArchived(id, archived, AuthPreferences.currentHubUrl).onFailure { e ->
            Log.w("AgyChatBackend", "archive failed: ${e.message}")
            _conversations.updateConversationRow(id) { it.copy(archived = before) }
            _currentConversation.updateFocusedConversation(id) { it.copy(archived = before) }
            uiHooks.onErrorMessage("Could not ${if (archived) "archive" else "unarchive"}: ${e.message}")
        }
    }
}

internal fun AgyChatBackend.forkConversationImpl(id: String) {
    val pinned = pinCascadeAction(id) ?: return
    val source = _conversations.value.find { it.id == id }
        ?: _currentConversation.value?.takeIf { it.id == id }
    backendScope.launch(pinned) {
        _isLoadingConversation.value = true
        _conversationError.value = null
        try {
            val hubUrl = AuthPreferences.currentHubUrl
            val res = agyHubClient.forkConversation(sourceCascadeId = id, forkAtStepIndex = null, hubUrl = hubUrl)
            if (res.isSuccess) {
                val newCascadeId = res.getOrThrow()
                if (newCascadeId.isNotBlank()) {
                    pinned.verify()
                    if (ai.antigem.data.local.LocalServerManager.ownsAgyHub() && source?.isCloud != true)
                        check(rememberCascadeOwner(newCascadeId, pinned.runtimeId)) { "无法确认分叉会话所属环境。" }
                    selectConversation(newCascadeId)
                }
            } else {
                _conversationError.value = "分叉失败：${res.exceptionOrNull()?.message}"
            }
        } catch (e: Exception) {
            android.util.Log.e("ChatViewModel", "Fork failed: ${e.message}")
            _conversationError.value = "分叉出错：${e.message}"
        } finally {
            _isLoadingConversation.value = false
        }
    }
}
