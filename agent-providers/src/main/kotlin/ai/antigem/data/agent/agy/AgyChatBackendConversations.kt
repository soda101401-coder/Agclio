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
                val quickChoiceIds = if (projectId != null) {
                    setOf("inherit", "manual", "smart", "auto")
                } else {
                    setOf("manual", "smart", "auto")
                }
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
                    quickChoiceIds = quickChoiceIds))
            } }
            val reviewControls = settings.map { pair ->
                pair?.let { (project, global) ->
                    val effectiveReview = project?.artifactReviewMode?.takeIf {
                        it.isNotBlank() && it != "ARTIFACT_REVIEW_MODE_UNSPECIFIED"
                    } ?: global.artifactReviewMode.takeIf {
                        it.isNotBlank() && it != "ARTIFACT_REVIEW_MODE_UNSPECIFIED"
                    }
                    AgentControl(
                        id = "review",
                        label = if (project != null) "审查" else "审查 · 全局",
                        selectedId = effectiveReview,
                        choices = listOf(
                            AgentControlChoice("ARTIFACT_REVIEW_MODE_ALWAYS", "Always", "每次等待人工审查产出物"),
                            AgentControlChoice("ARTIFACT_REVIEW_MODE_AUTO", "Auto", "由 Agent 决定是否请求审查"),
                            AgentControlChoice("ARTIFACT_REVIEW_MODE_TURBO", "Turbo", "跳过审查直接推进"),
                        ),
                        category = "review",
                        scope = if (project == null) AgentControlScope.GLOBAL else AgentControlScope.WORKSPACE,
                        confirmedWrite = true,
                        placement = AgentControlPlacement.MORE,
                    )
                }
            }.distinctUntilChanged()
            val observedHubMode = ai.antigem.data.remote.services.AgyProjectService.instance.lastObservedPlanningMode(url)
            if (observedHubMode == "PLANNING_MODE_ON" || observedHubMode == "PLANNING_MODE_OFF") {
                setPlanningMode(observedHubMode)
            }
            val modeControls = combine(settings, planningMode) { pair, currentMode ->
                pair?.let {
                    val effectiveMode = ai.antigem.data.remote.services.AgyProjectService.instance
                        .lastObservedPlanningMode(url)
                        .takeIf { it == "PLANNING_MODE_ON" || it == "PLANNING_MODE_OFF" }
                        ?: currentMode
                    AgentControl(
                        id = "mode",
                        label = "模式",
                        selectedId = effectiveMode,
                        choices = listOf(
                            AgentControlChoice("PLANNING_MODE_ON", "Plan", "先规划方案，确认后再修改"),
                            AgentControlChoice("PLANNING_MODE_OFF", "Build", "直接执行任务并修改"),
                        ),
                        category = "mode",
                        scope = AgentControlScope.GLOBAL,
                        confirmedWrite = true,
                        placement = AgentControlPlacement.QUICK,
                    )
                }
            }.distinctUntilChanged()
            emitAll(combine(modeControls, permissions, reviewControls) { mode, permission, review ->
                listOfNotNull(mode, permission, review).filter { it.choices.isNotEmpty() }
            })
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
        "mode" -> if (choiceId in setOf("PLANNING_MODE_ON", "PLANNING_MODE_OFF")) {
            val hubUrl = AuthPreferences.currentHubUrl
            val pinned = runCatching { AgyHubPinnedOperation.capture() }.getOrNull()
            if (pinned == null) {
                onComplete(false)
            } else {
                backendScope.launch(pinned) {
                    val res = ai.antigem.data.remote.services.AgyProjectService.instance
                        .writeGlobalUserSettings(hubUrl = hubUrl, planningMode = choiceId)
                    if (res.isSuccess) {
                        setPlanningMode(choiceId)
                        securityManager.loadSecurityAndProjectSettings(hubUrl)
                        onComplete(true)
                    } else {
                        uiHooks.onErrorMessage("模式切换失败：${res.exceptionOrNull()?.message ?: "Hub 未确认"}")
                        onComplete(false)
                    }
                }
            }
        } else onComplete(false)
        "review" -> if (choiceId in setOf("ARTIFACT_REVIEW_MODE_ALWAYS", "ARTIFACT_REVIEW_MODE_AUTO", "ARTIFACT_REVIEW_MODE_TURBO")) {
            if (project != null) securityManager.updateProjectReview(project, choiceId, onComplete)
            else securityManager.updateGlobalArtifactReviewMode(choiceId, onComplete)
        } else onComplete(false)
        else -> onComplete(false)
    }
}

internal fun AgyChatBackend.startNewChatImpl() {
    dismissSideQuestion()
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
    if (_currentConversation.value?.id != id) dismissSideQuestion()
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
        markConversationViewed(id)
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
        removePersistedChatModel(id)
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

private val PRE_TURN_CONFIG_STEP_TYPES = setOf(
    exa.language_server_pb.CortexStepType.CORTEX_STEP_TYPE_UNSPECIFIED,
    exa.language_server_pb.CortexStepType.CORTEX_STEP_TYPE_DUMMY,
    exa.language_server_pb.CortexStepType.CORTEX_STEP_TYPE_CONVERSATION_HISTORY,
    exa.language_server_pb.CortexStepType.CORTEX_STEP_TYPE_DIRECTORY_RULES,
    exa.language_server_pb.CortexStepType.CORTEX_STEP_TYPE_EPHEMERAL_MESSAGE,
    exa.language_server_pb.CortexStepType.CORTEX_STEP_TYPE_KNOWLEDGE_ARTIFACTS,
)

private suspend fun AgyChatBackend.resolveForkStepIndex(
    cascadeId: String,
    requestedStepIndex: Int?,
    hubUrl: String
): Int? {
    if (requestedStepIndex == null) return null
    val steps = agyHubClient.getCascadeTrajectorySteps(cascadeId, hubUrl).getOrNull()
        ?.takeIf { it.isNotEmpty() }
        ?: return requestedStepIndex.coerceAtLeast(0)
    val firstUserIdx = steps.indexOfFirst {
        it.type == exa.language_server_pb.CortexStepType.CORTEX_STEP_TYPE_USER_INPUT || it.user_input != null
    }
    var idx = requestedStepIndex.coerceIn(0, steps.lastIndex)
    val floor = if (firstUserIdx >= 0) firstUserIdx else 0
    while (idx > floor && steps[idx].type in PRE_TURN_CONFIG_STEP_TYPES) {
        idx--
    }
    if (idx < floor) idx = floor
    return idx
}

internal fun AgyChatBackend.forkConversationImpl(id: String, forkAtStepIndex: Int? = null) {
    val pinned = pinCascadeAction(id) ?: return
    val source = _conversations.value.find { it.id == id }
        ?: _currentConversation.value?.takeIf { it.id == id }
    backendScope.launch(pinned) {
        _isLoadingConversation.value = true
        _conversationError.value = null
        try {
            val hubUrl = AuthPreferences.currentHubUrl
            val resolvedStepIndex = resolveForkStepIndex(id, forkAtStepIndex, hubUrl)
            val res = agyHubClient.forkConversation(
                sourceCascadeId = id,
                forkAtStepIndex = resolvedStepIndex,
                hubUrl = hubUrl
            )
            if (res.isSuccess) {
                val newCascadeId = res.getOrThrow()
                if (newCascadeId.isNotBlank()) {
                    pinned.verify()
                    if (ai.antigem.data.local.LocalServerManager.ownsAgyHub() && source?.isCloud != true)
                        check(rememberCascadeOwner(newCascadeId, pinned.runtimeId)) { "无法确认分叉会话所属环境。" }
                    chatModels[id]?.takeIf { it.isNotBlank() }?.let { rememberChatModel(newCascadeId, it) }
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

/** Pins or unpins a chat on the Hub (`ConversationAnnotations.pinned`), reverting on failure. */
internal fun AgyChatBackend.setPinnedImpl(id: String, pinned: Boolean) {
    val before = _conversations.value.find { it.id == id }?.pinned ?: return
    if (before == pinned) return
    val op = pinCascadeAction(id) ?: return
    _conversations.updateConversationRow(id) { it.copy(pinned = pinned) }
    _currentConversation.updateFocusedConversation(id) { it.copy(pinned = pinned) }
    backendScope.launch(op) {
        ai.antigem.data.remote.services.AgyConversationService.instance
            .setConversationPinned(id, pinned, AuthPreferences.currentHubUrl)
            .onFailure { e ->
                Log.w("AgyChatBackend", "pin failed: ${e.message}")
                _conversations.updateConversationRow(id) { it.copy(pinned = before) }
                _currentConversation.updateFocusedConversation(id) { it.copy(pinned = before) }
                uiHooks.onErrorMessage("无法${if (pinned) "置顶" else "取消置顶"}：${e.message}")
            }
    }
}

/** Marks a chat as unread or read on the Hub (`ConversationAnnotations.marked_as_unread`). */
internal fun AgyChatBackend.setMarkedAsUnreadImpl(id: String, unread: Boolean) {
    val before = _conversations.value.find { it.id == id }?.hasUnread ?: return
    if (before == unread) return
    val op = pinCascadeAction(id) ?: return
    _conversations.updateConversationRow(id) { it.copy(hasUnread = unread) }
    _currentConversation.updateFocusedConversation(id) { it.copy(hasUnread = unread) }
    backendScope.launch(op) {
        ai.antigem.data.remote.services.AgyConversationService.instance
            .setConversationMarkedAsUnread(id, unread, AuthPreferences.currentHubUrl)
            .onFailure { e ->
                Log.w("AgyChatBackend", "mark unread failed: ${e.message}")
                _conversations.updateConversationRow(id) { it.copy(hasUnread = before) }
                _currentConversation.updateFocusedConversation(id) { it.copy(hasUnread = before) }
                uiHooks.onErrorMessage("无法更新未读状态：${e.message}")
            }
    }
}

/** Records `last_user_view_time` on the Hub and clears local unread indicator. */
internal fun AgyChatBackend.markConversationViewedImpl(id: String, viewedAtMs: Long) {
    if (id.isBlank() || id in unstartedCascadeIds) return
    _conversations.updateConversationRow(id) {
        it.copy(lastUserViewTimeMs = viewedAtMs, hasUnread = false)
    }
    _currentConversation.updateFocusedConversation(id) {
        it.copy(lastUserViewTimeMs = viewedAtMs, hasUnread = false)
    }
    val conv = _currentConversation.value?.takeIf { it.id == id } ?: _conversations.value.find { it.id == id }
    val op = runCatching {
        check(localCascadeMatches(id, conv?.isCloud == true))
        AgyHubPinnedOperation.capture(conv?.let { targetRuntime(it) })
    }.getOrNull() ?: return
    backendScope.launch(op) {
        ai.antigem.data.remote.services.AgyConversationService.instance
            .updateLastUserViewTime(id, viewedAtMs, clearUnread = true, hubUrl = AuthPreferences.currentHubUrl)
            .onFailure { e -> Log.d("AgyChatBackend", "updateLastUserViewTime ignored: ${e.message}") }
    }
}
