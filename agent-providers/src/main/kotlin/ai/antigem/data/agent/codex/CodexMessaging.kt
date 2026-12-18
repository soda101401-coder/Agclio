package ai.antigem.data.agent.codex

import ai.antigem.data.local.RustCodexRuntime
import ai.antigem.core.resources.R
import ai.antigem.data.local.LocalEnvironmentManager
import ai.antigem.data.preferences.AuthPreferences
import android.util.Log
import ai.antigem.data.agent.withDraftWorkspace
import ai.antigem.data.agent.opencode.a
import ai.antigem.data.agent.opencode.o
import ai.antigem.data.agent.opencode.obj
import ai.antigem.data.agent.opencode.str
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.FirstPromptHandoff
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.SessionUsageSummary
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID
import ai.antigem.data.agent.codex.CodexChatBackend.*
import ai.antigem.data.agent.codex.CodexChatBackend.Companion.MAX_SHADOWS
import ai.antigem.data.agent.codex.CodexChatBackend.Companion.TAG

internal fun CodexChatBackend.startNewChatImpl() {
    persistentRestore = null
    _effectivePermission.value = null
    _nativeServiceTierChoice.value = null
    val id = "codex-new-" + UUID.randomUUID()
    client.pinDraftRuntime(id)
    val draftCatalog = _availableModels.value.takeIf { modelCatalogOwner == (defaultAccountScope() to null) }.orEmpty()
    _selectedModelId.value = prefs.model.value.takeIf { p -> draftCatalog.any { it.id == p } }
        ?: draftCatalog.firstOrNull { it.isDefault }?.id.orEmpty()
    _effort.value = prefs.effort.value
        .takeIf { _selectedModelId.value.isNotBlank() && !isCodexPersistentEffort(it) }.orEmpty()
    syncEfforts()
    val workspace = ai.antigem.data.agent.nativeDraftWorkspace(application, client.runtimeIdForThread(id))
    val draftConv = Conversation(
        id = id, title = "New Chat", modelId = _selectedModelId.value, sessionId = id,
        agent = AgentKind.CODEX
    ).withDraftWorkspace(workspace)
    val savedPermission = prefs.permissionMode.value
    val restoredPermission = if (savedPermission in CodexPreferences.MODES || CodexPreferences.nativeProfileId(savedPermission) != null) {
        runCatching { permissionScope(draftConv) }.getOrNull()?.let { scope ->
            sessionPermissionChoices[id] = ScopedNativePermission(savedPermission, scope)
            savedPermission
        } ?: "inherit"
    } else {
        "inherit"
    }
    requestedPermission.value = restoredPermission
    store.currentConversation.value = draftConv
    _planMode.value = null
    submittedControls = controlRevisions()
    wantedId = id
    _conversationError.value = null
    _isLoadingConversation.value = false
    _isStreaming.value = false
    _pendingApprovals.value = emptyList()
    _queuedMessages.value = emptyList()
    _notice.value = null
    _runState.value = AgentRunSnapshot.IDLE
    _contextState.value = ContextWindowState.EMPTY
    _sessionUsage.value = SessionUsageSummary.EMPTY
    backendScope.launch(worker) {
        switchTo(id)
        emitNow()
    }
}

internal fun CodexChatBackend.setWorkspaceOfNewChatImpl(path: String) {
    val conv = store.currentConversation.value ?: return
    if (conv.agent != AgentKind.CODEX || conv.id in created) return
    store.currentConversation.value = conv.withDraftWorkspace(path).copy(cloudProjectId = null)
}

internal fun CodexChatBackend.setNewChatCloudEnvImpl(envId: String) {
    val conv = store.currentConversation.value ?: return
    if (conv.agent != AgentKind.CODEX || conv.id in created) return
    store.currentConversation.value = conv.copy(
        workspaceUri = "",
        workingDirectory = null,
        cloudProjectId = envId.trim()
    )
}

internal fun CodexChatBackend.updateWorkspaceImpl(path: String) : String? {
    val conversation = store.currentConversation.value?.takeIf { it.agent == AgentKind.CODEX } ?: return application.getString(R.string.agent_working_directory_unavailable)
    val updated = conversation.withDraftWorkspace(path)
    if (updated.workingDirectory != null) validateExecutionDirectory(updated)?.let { return it }
    store.currentConversation.value = updated
    restorePermissionChoice(updated)
    if (updated.workingDirectory != null) {
        saveWorkingDirectory(updated)
    } else if (updated.id in created) {
        directoryPreferences.edit()
            .remove("cwd:${updated.id}")
            .remove("workspace:${updated.id}")
            .apply()
    }
    return null
}

internal fun CodexChatBackend.changeWorkingDirectoryImpl(id: String, directory: String) : String? {
    val conversation = store.currentConversation.value?.takeIf { it.id == id && it.agent == AgentKind.CODEX }
        ?: return null
    if (!canChangeWorkingDirectory()) return application.getString(R.string.agent_working_directory_unavailable)
    if (_isStreaming.value || _queuedMessages.value.isNotEmpty()) {
        return application.getString(R.string.agent_working_directory_busy)
    }
    val updated = conversation.copy(
        workingDirectory = directory,
        workspaceUri = if (conversation.id.startsWith("codex-new-")) ai.antigem.data.agent.workspaceUri(directory)
            else conversation.workspaceUri,
    )
    validateExecutionDirectory(updated)?.let { return it }
    store.currentConversation.value = updated
    saveWorkingDirectory(updated)
    return null
}

internal fun CodexChatBackend.saveWorkingDirectoryImpl(conversation: Conversation) {
    val directory = conversation.workingDirectory ?: return
    if (conversation.id !in created) return
    directoryPreferences.edit()
        .putString("cwd:${conversation.id}", directory)
        .putString("workspace:${conversation.id}", conversation.workspaceUri)
        .apply()
}

internal fun CodexChatBackend.executionDirectory(conversation: Conversation, pinnedRuntime: ai.antigem.data.local.RuntimeEnvironment? = null) : String? {
    val project = workspacePath(conversation)
    val runtimeId = client.runtimeIdForThread(conversation.id)
    val runtime = pinnedRuntime ?: RustCodexRuntime.runtimeForPaths(application, runtimeId)
    val requested = conversation.workingDirectory?.takeIf { it.isNotBlank() } ?: project
    if (runtime != null) {
        return RustCodexRuntime.workingDirectory(application, runtime, requested)
    }
    check(runtimeId == null) { "此会话所属的 Codex 环境不可用：$runtimeId" }
    if (!canChangeWorkingDirectory()) return project
    return requested.orEmpty()
        .ifEmpty { LocalEnvironmentManager.getHomeDir(application).absolutePath }
}

internal fun CodexChatBackend.validateExecutionDirectory(conversation: Conversation) : String? {
    if (!canChangeWorkingDirectory()) return null
    val unavailable = application.getString(R.string.agent_working_directory_unavailable)
    return runCatching {
        // Selecting a project must not require a running CLI. Sending still
        // validates the directory against the actual pinned service binding.
        val draftRuntime = if (conversation.id.startsWith("codex-new-")) {
            client.runtimeIdForThread(conversation.id)?.let {
                ai.antigem.data.local.RuntimeEnvironments.byId(application, it)
            }
        } else null
        val path = executionDirectory(conversation, draftRuntime) ?: return null
        if (draftRuntime == null && !RustCodexRuntime.managesLocal(application)) {
            val directory = java.io.File(path)
            check(directory.isAbsolute && directory.isDirectory && directory.canExecute()) { "$unavailable $path" }
        }
    }.exceptionOrNull()?.let { it.message ?: unavailable }
}

internal fun CodexChatBackend.selectConversationImpl(id: String) {
    val focused = store.currentConversation.value?.takeIf { it.id == id && it.agent == AgentKind.CODEX }
    val keepVisibleHistory = focused?.isCloud == false && canKeepCodexVisibleHistory(focused.id, id, _messages.value)
    // Reselecting the visible running turn is not a reason to reset its state or approvals.
    if (keepVisibleHistory && (_isStreaming.value || _runState.value.isActive || _pendingApprovals.value.isNotEmpty())) return
    persistentRestore = null
    _effectivePermission.value = null
    _nativeServiceTierChoice.value = null
    val conv = _conversations.value.find { it.id == id }
        ?: focused ?: Conversation(id = id, title = "Codex 聊天", sessionId = id, agent = AgentKind.CODEX)
    store.currentConversation.value = conv.copy(firstPromptHandoff = focused?.firstPromptHandoff)
    restorePermissionChoice(conv)
    _selectedModelId.value = conv.modelId
    _effort.value = ""
    syncEfforts()
    _planMode.value = null
    submittedControls = controlRevisions()
    wantedId = id
    _conversationError.value = null
    _isLoadingConversation.value = true
    _pendingApprovals.value = emptyList()
    _queuedMessages.value = emptyList()
    _notice.value = null
    _runState.value = AgentRunSnapshot.IDLE
    _contextState.value = ContextWindowState.EMPTY
    _sessionUsage.value = SessionUsageSummary.EMPTY
    if (conv.isCloud) {
        _isLoadingConversation.value = false
        store.messages.value = CodexCloudWorkspace.messagesFor(id).orEmpty()
        return
    }
    if (!keepVisibleHistory) _messages.value = emptyList()
    backendScope.launch(worker) {
        // another chat was opened meanwhile: this one's load is no longer wanted
        if (wantedId != id) return@launch
        // Rereading the attached thread must not replace its live transcript with an empty one.
        if (attachedId != id) switchTo(id)
        if (id.startsWith("codex-new-")) {
            client.pinDraftRuntime(id)
            emitNow()
        } else {
            created.add(id)
            loadingHistory = true
            val result = try {
                reload(id, restoreChoices = true)
            } finally {
                loadingHistory = false
            }
            if (result.shouldPublish(keepVisibleHistory)) emitNow()
        }
        if (wantedId == id) {
            _isLoadingConversation.value = false
            // With a visible transcript the empty-screen retry card is not mounted.
            if (keepVisibleHistory) _conversationError.value?.let(_toasts::tryEmit)
        }
    }
}

/** Loads the chat's turns (without loading the thread in Codex: reading needs no subscription). On [worker]. */
internal suspend fun CodexChatBackend.reload(id: String, restoreChoices: Boolean = false, completedTurnId: String? = null): CodexHistoryReload {
    val effortRevisionAtStart = effortSelectionRevision.get()
    val modelRevisionAtStart = modelSelectionRevision.get()
    val planRevisionAtStart = planSelectionRevision.get()
    val nativeRevisionAtStart = nativeControlsRevision
    val reloadStartedAt = System.nanoTime()
    val binding = try {
        client.captureLocalBinding(id)
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        if (attachedId == id) _conversationError.value = "无法连接此会话的 Codex 实例：${failure.message}"
        return CodexHistoryReload.NOT_APPLIED
    }
    val (readResponse, read, turns) = readCodexHistorySnapshot(id, completedTurnOnly = completedTurnId != null) { method, params ->
        client.rpc(method, params, binding = binding)
    }.getOrElse { error ->
        if (attachedId == id && wantedId == id) _conversationError.value = "无法加载此聊天：${error.message}"
        return CodexHistoryReload.NOT_APPLIED
    }
    if (attachedId != id) return CodexHistoryReload.NOT_APPLIED
    val active = read.o("status").str("type") == "active"
    if (completedTurnId != null && (active || transcript.isTurnActive || turnStartedAt > reloadStartedAt)) return CodexHistoryReload.NOT_APPLIED
    // a turn started while this was loading: the snapshot is older than what is on screen, its end reloads again
    if (!active && transcript.isTurnActive && turnStartedAt > reloadStartedAt) return CodexHistoryReload.NOT_APPLIED
    // each turn's model and token use: Codex's record on disk (history has neither)
    val meta = client.turnsMeta(id, binding).getOrNull()
    if (attachedId != id || wantedId != id) return CodexHistoryReload.NOT_APPLIED
    if (binding != null && !RustCodexRuntime.isActiveBinding(application, binding)) {
        _conversationError.value = "Codex 服务实例已变化，请重新加载会话。"
        return CodexHistoryReload.NOT_APPLIED
    }
    recordSessionSettings(id, JsonObject(read + readResponse), fromSettings = false, binding = binding)
    if (attachedId != id || wantedId != id) return CodexHistoryReload.NOT_APPLIED
    if (completedTurnId != null) {
        if (transcript.isTurnActive || turnStartedAt > reloadStartedAt) return CodexHistoryReload.NOT_APPLIED
        val completed = turns.singleOrNull()?.takeIf { it.str("id") == completedTurnId }
        if (completed == null || !transcript.mergeCompletedTurn(completed)) {
            return reload(id)
        }
        meta?.get(completedTurnId)?.let { transcript.applyMeta(mapOf(completedTurnId to it)) }
    } else {
        transcript.loadHistory(turns.asReversed(), active)
        meta?.let { transcript.applyMeta(it) }
    }
    transcript.model = read.str("model")
    if (restoreChoices && nativeControlsRevision == nativeRevisionAtStart) {
        // Current thread settings take precedence over historical turn metadata.
        // Preserve any next-turn choice that has not yet been dispatched.
        val last = turns.firstNotNullOfOrNull { t -> t.str("id")?.let { meta?.get(it) }?.takeIf { it.model != null } }
        if (modelSelectionRevision.get() == modelRevisionAtStart && modelRevisionAtStart == submittedControls.first) {
            (read.str("model") ?: readResponse.str("model") ?: last?.model)?.takeIf { it.isNotBlank() }?.let { _selectedModelId.value = it }
        }
        // A thread read can finish after the user has chosen the effort for the next turn.
        if (modelSelectionRevision.get() == submittedControls.first &&
            effortSelectionRevision.get() == effortRevisionAtStart && effortRevisionAtStart == submittedControls.second) {
            (read.str("reasoningEffort") ?: readResponse.str("reasoningEffort") ?: last?.effort)?.takeIf { it.isNotBlank() }?.let { _effort.value = it }
        }
        if (planSelectionRevision.get() == planRevisionAtStart && planRevisionAtStart == submittedControls.third) {
            when ((read.o("collaborationMode") ?: readResponse.o("collaborationMode")).str("mode")) {
                "plan" -> _planMode.value = true
                "default" -> _planMode.value = false
            }
        }
        _efforts.value = modelEfforts[_selectedModelId.value].orEmpty()
    }
    if (active) running.add(id) else running.remove(id)
    val catalogUpdated = updateThreadSummary(id, read, binding)
    if (!catalogUpdated) conversationCatalog.publish()
    refreshQueue(id)
    emitNow()
    // Optional feature discovery must not block chat history or mark it as failed.
    if (completedTurnId == null) backendScope.launch(worker) {
        if (attachedId == id && wantedId == id && !_goalBusy.value) readGoal(id)
    }
    return if (catalogUpdated) CodexHistoryReload.TRANSCRIPT_AND_CATALOG else CodexHistoryReload.TRANSCRIPT_ONLY
}

internal fun CodexChatBackend.submitMessage(content: String, onNotSent: (String) -> Unit, onAccepted: (String) -> Unit,
                              replayInput: JsonArray? = null, replayAttachments: List<ChatAttachment> = emptyList()) : Boolean {
    val atts = if (replayInput == null) store.attachments.value else replayAttachments
    if (content.isBlank() && atts.isEmpty() && replayInput.isNullOrEmpty()) return false
    val conv = store.currentConversation.value ?: return false
    if (conv.agent != AgentKind.CODEX) return false
    if (conv.isCloud) {
        if (replayInput == null) store.attachments.value = emptyList()
        return CodexCloudWorkspace.submitCloudTurn(
            backend = this,
            conv = conv,
            prompt = content.trim(),
            modelId = _selectedModelId.value,
            onAccepted = onAccepted,
        )
    }
    // commands are read without the app's hidden notes (its global context goes in front of messages)
    val command = content.takeIf { replayInput == null && atts.isEmpty() }
        ?.let { ai.antigem.data.remote.PromptExpansion.collapse(it).trim() }
    val planPrompt = command?.let(::codexPlanPrompt)
    if (planPrompt?.isEmpty() == true) return selectCodexMode(conv.id, "plan")
    if (command != null && planPrompt == null && runCommand(conv, command)) return true
    if (_state.value.isBlocking && client.runtimeIdForThread(conv.id) == null) {
        _toasts.tryEmit("Codex 不可用：${_state.value.label}。请检查设置 → Codex。")
        return false
    }
    if (validatingPermission == (conv.id to permissionSelectionRevision.get())) {
        _toasts.tryEmit("权限正在确认，请确认完成后重新发送。")
        return false
    }
    val selectedMode = requestedPermission.value
    permissionScopeError(conv, selectedMode)?.let {
        _toasts.tryEmit(it)
        return false
    }
    val runtimeId = client.runtimeIdForThread(conv.id)
    val expectedLocal = RustCodexRuntime.managesLocal(application)
    val expectedHost = AuthPreferences.currentBridgeHttpUrl
    if (planPrompt != null && !selectCodexMode(conv.id, "plan")) return false
    val selectedModel = _selectedModelId.value
    val selectedEffort = _effort.value
    val selectedPlanMode = _planMode.value
    if (selectedPlanMode == true && focusedCodexModePresets()?.none { it.codexModeId() == "plan" } == true) {
        _toasts.tryEmit(application.getString(R.string.codex_mode_unavailable))
        return false
    }
    val selectedControls = controlRevisions()
    val selectedTier = _nativeServiceTierChoice.value?.takeIf {
        it.conversationId == conv.id && it.modelId == selectedModel
    }
    if (replayInput == null) store.attachments.value = emptyList()
    val text = planPrompt ?: content.trim()
    val title = if (conv.title == "New Chat" || conv.title.isBlank()) {
        val first = ai.antigem.data.remote.PromptExpansion.collapse(text.ifBlank { "Attachment" }).lines().firstOrNull { it.isNotBlank() } ?: "Chat"
        first.take(40) + if (first.length > 40) "..." else ""
    } else conv.title
    val updated = conv.copy(title = title, updatedAt = System.currentTimeMillis(), modelId = selectedModel)
    store.currentConversation.value = updated
    _conversationError.value = null
    _isStreaming.value = true
    val clientId = "agm_" + UUID.randomUUID()
    backendScope.launch(worker) {
        fun restoreBeforeSend(message: String) {
            onNotSent(conv.id)
            _toasts.tryEmit(message)
            if (store.currentConversation.value?.id == conv.id) {
                if (replayInput == null && store.attachments.value.isEmpty()) store.attachments.value = atts
                if (!transcript.isTurnActive) _isStreaming.value = false
                _conversationError.value = message
            }
        }
        if (wantedId != conv.id || store.currentConversation.value?.id != conv.id) {
            restoreBeforeSend("会话已切换，消息未发送。")
            return@launch
        }
        val binding = try {
            if (conv.id in created) client.captureLocalBinding(conv.id) else client.bindForNewSession(conv.id)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            restoreBeforeSend(error.message ?: "无法连接 Codex 服务。")
            return@launch
        }
        fun sameService(): Boolean = if (binding != null) {
            RustCodexRuntime.isActiveBinding(application, binding)
        } else !RustCodexRuntime.managesLocal(application) && AuthPreferences.currentBridgeHttpUrl == expectedHost
        if (expectedLocal != (binding != null) ||
            (runtimeId != null && binding?.runtime?.id != runtimeId) || !sameService()) {
            restoreBeforeSend("Codex 服务已切换，消息未发送。")
            return@launch
        }
        if (wantedId != conv.id || store.currentConversation.value?.id != conv.id) {
            restoreBeforeSend("会话已切换，消息未发送。")
            return@launch
        }
        val isNew = conv.id !in created
        // Resolve the receiving session's directory once, using its pinned
        // runtime. Thread/start and turn/start consume the same native path.
        val cwd = try {
            if (isNew || canChangeWorkingDirectory()) executionDirectory(conv, binding?.runtime) else null
        } catch (failure: Exception) {
            restoreBeforeSend(failure.message ?: "Codex 工作目录不可用。")
            return@launch
        }
        if (canChangeWorkingDirectory() && binding == null && cwd != null) {
            val directory = java.io.File(cwd)
            if (!directory.isAbsolute || !directory.isDirectory || !directory.canExecute()) {
                restoreBeforeSend("${application.getString(R.string.agent_working_directory_unavailable)} $cwd")
                return@launch
            }
        }
        if (attachedId != conv.id) switchTo(conv.id)
        val busy = !isNew && transcript.isTurnActive
        val requestedMode = selectedMode
        permissionScopeError(conv, requestedMode)?.let {
            restoreBeforeSend(it)
            return@launch
        }
        val requestedTier = selectedTier
        val notes = mutableListOf<String>()
        val inputs = mutableListOf<JsonObject>()
        try {
            if (replayInput == null) for (a in atts) attachmentInput(a, workspacePath(updated).orEmpty(), inputs, notes, binding)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            restoreBeforeSend(error.message ?: "附件上传失败，消息未发送。")
            return@launch
        }
        if (!sameService() || wantedId != conv.id || store.currentConversation.value?.id != conv.id ||
            permissionScopeError(conv, requestedMode) != null) {
            restoreBeforeSend("会话、权限或服务已切换，消息未发送。")
            return@launch
        }
        ai.antigem.data.files.AttachedFiles.rememberMessage(application, conv.id, "codex", clientId, atts)
        val promptText = (listOf(text) + notes).filter { it.isNotBlank() }.joinToString("\n\n").ifBlank { "See the attached file." }
        // "/skill-name …": the skill goes along as Codex's own skill input
        val skill = Regex("^/([A-Za-z0-9_.:-]+)(\\s|$)").find(ai.antigem.data.remote.PromptExpansion.collapse(text).trim())?.groupValues?.get(1)?.let { n -> skillPaths[n]?.let { n to it } }
        val skillInput = skill?.let { (n, path) -> buildJsonObject { put("type", "skill"); put("name", n); put("path", path) } }
        val extensionInputs = CodexExtensionSelection.inputs(promptText) + listOfNotNull(skillInput)
        val input = replayInput ?: JsonArray(listOf(textInput(promptText)) + extensionInputs.distinct() + inputs)
        if (busy) {
            // Queue input has no per-message controls. Reuse the same Rust mapping
            // as turn/start to update the native settings inherited by future turns.
            val controls = resolveRustTurnControls(requestedMode, forTurn = true,
                model = selectedModel, effort = selectedEffort, planMode = selectedPlanMode
            ).getOrElse {
                restoreBeforeSend("无法解析 Codex 后续轮次设置：${it.message}")
                return@launch
            }
            val changes = buildJsonObject {
                selectedModel.takeIf { it.isNotBlank() }?.let { put("model", it) }
                selectedEffort.takeIf { it.isNotBlank() }?.let { put("effort", it) }
                controls.params.forEach { (key, value) -> put(key, value) }
                if (selectedPlanMode != null) controls.collaborationMode?.let { put("collaborationMode", it) }
            }
            if (!sameService() || wantedId != conv.id || store.currentConversation.value?.id != conv.id ||
                permissionScopeError(conv, requestedMode) != null) {
                restoreBeforeSend("Codex 会话或权限已切换，消息未加入队列。")
                return@launch
            }
            if (changes.isNotEmpty()) {
                submittedControls = selectedControls
                client.rpc("thread/settings/update", buildJsonObject {
                    put("threadId", conv.id)
                    changes.forEach { (key, value) -> put(key, value) }
                }, binding = binding).getOrElse {
                    restoreBeforeSend("Codex 未接受后续轮次设置，消息未加入队列：${it.message}")
                    return@launch
                }
            }
            if (!sameService() || wantedId != conv.id || store.currentConversation.value?.id != conv.id) {
                restoreBeforeSend("Codex 会话已切换，消息未加入队列。")
                return@launch
            }
            // Codex is working on this chat: the message waits in Codex's queue and runs after the current turn
            // (its project checkpoint, when on, is marked mid-turn and never holds the reply up)
            ai.antigem.data.checkpoint.ProjectCheckpoints.beforeTurnInBackground(AgentKind.CODEX, conv.id, updated.workspaceUri, clientId, text,
                storage = ai.antigem.data.checkpoint.ProjectCheckpoints.storageScope(binding?.runtime?.id))
            sentTo.add(conv.id)
            client.rpc("thread/queue/add", buildJsonObject {
                put("threadId", conv.id); put("input", input); put("clientUserMessageId", clientId)
            }, binding = binding).onSuccess {
                if (!sameService()) return@onSuccess
                onAccepted(conv.id)
                // Queue entries carry input only. They use the thread's native settings at dispatch.
                _toasts.tryEmit(if (requestedTier != null)
                    "已加入 Codex 队列，按会话设置运行；单轮服务档位保留至下次直接发送。"
                else "已加入 Codex 队列，将按执行时的原生会话设置运行。")
                if (attachedId == conv.id && !transcript.isTurnActive)
                    client.rpc("thread/queue/start", buildJsonObject { put("threadId", conv.id) }, binding = binding)
                refreshQueue(conv.id)
            }.onFailure { error ->
                if ((error is CodexRpcException && error.outcomeUnknown) || error is java.io.IOException) {
                    _toasts.tryEmit("Codex 队列接收结果尚未确认，请检查队列，不要重复发送。")
                    if (sameService()) refreshQueue(conv.id)
                } else restoreBeforeSend("无法将消息加入队列：${error.message}")
            }
            return@launch
        }
        if (!isNew) {
            resumeColdThreadWithPhoneRead(conv, binding, cwd, requestedMode)
            if (!sameService() || wantedId != conv.id || store.currentConversation.value?.id != conv.id ||
                permissionScopeError(conv, requestedMode) != null) {
                restoreBeforeSend("会话、权限或服务已切换，消息未发送。")
                return@launch
            }
        }
        // images show as previews, other files sent by the app by name; files by path come from the text's list
        val inline = atts.filter { !it.base64.isNullOrBlank() }
        transcript.addLocalPrompt(
            clientId, text, atts.filter { !it.reference && it !in inline }.map { it.name }, startsTurn = true, images = inline
        )
        turnStartedAt = System.nanoTime()
        _isStreaming.value = true
        emitNow()
        var threadId = conv.id
        var turnModel = selectedModel
        if (isNew) {
            conversationCatalog.localRows[conv.id] = updated
            conversationCatalog.publish()
            val mode = requestedMode
            val threadPermParams = resolveRustPermissionParams(mode, forTurn = false).getOrElse { err ->
                onNotSent(conv.id)
                fail(clientId, "无法解析 Codex 权限参数", err)
                return@launch
            }.first
            val r = startThreadWithPhoneRead(conv, binding, buildJsonObject {
                cwd?.let { put("cwd", it) }
                selectedModel.takeIf { it.isNotBlank() }?.let { put("model", it) }
                threadPermParams.forEach { (k, v) -> put(k, v) }
                put("serviceName", "Agclio")
            })
            val started = r.getOrNull().obj()
            val tid = started.o("thread").str("id")
            if (tid == null) {
                onNotSent(conv.id)
                fail(clientId, "无法启动 Codex 聊天", r.exceptionOrNull())
                return@launch
            }
            threadId = tid
            turnModel = codexStartedModel(selectedModel, started)
            client.rememberThreadBinding(tid, binding)
            remap(conv.id, tid, firstPromptClientId = clientId)
            recordSessionSettings(tid, started, fromSettings = false, binding = binding)
        }
        running.add(threadId)
        sentTo.add(threadId)
        conversationCatalog.publish()
        // the turn runs on the model picked now (its card and the "Switched to" divider show it)
        turnModel.takeIf { it.isNotBlank() }?.let { transcript.model = it }
        // project checkpoint (when on): the files right before Codex gets the message
        val checkpoint = ai.antigem.data.checkpoint.ProjectCheckpoints.beforeTurn(AgentKind.CODEX, threadId, updated.workspaceUri, clientId, text,
            storage = ai.antigem.data.checkpoint.ProjectCheckpoints.storageScope(binding?.runtime?.id))
        val mode = requestedMode
        val turnControls = resolveRustTurnControls(
            mode = mode,
            forTurn = true,
            model = turnModel,
            effort = selectedEffort,
            planMode = selectedPlanMode
        ).getOrElse { err ->
            onNotSent(threadId)
            fail(clientId, "无法解析 Codex 权限参数", err)
            return@launch
        }
        if (!sameService()) {
            onNotSent(threadId)
            if (attachedId == threadId && wantedId == threadId)
                fail(clientId, "Codex 服务已切换，消息未发送", null)
            else running.remove(threadId)
            return@launch
        }
        if (wantedId == threadId && store.currentConversation.value?.id == threadId)
            submittedControls = selectedControls
        val r = client.rpc("turn/start", buildJsonObject {
            put("threadId", threadId)
            if (canChangeWorkingDirectory()) cwd?.let { put("cwd", it) }
            put("input", input)
            put("clientUserMessageId", clientId)
            turnModel.takeIf { it.isNotBlank() }?.let { put("model", it) }
            selectedEffort.takeIf { it.isNotBlank() }?.let { put("effort", it) }
            // the model's thinking comes as a summary only when asked for: the chat shows it as the thinking block
            put("summary", "detailed")
            requestedTier?.tierId?.let { put("serviceTierForTurn", it) }
            turnControls.params.forEach { (k, v) -> put(k, v) }
            if (selectedPlanMode != null) turnControls.collaborationMode?.let { put("collaborationMode", it) }
        }, binding = binding)
        if (r.isSuccess && sameService()) onAccepted(threadId)
        if (r.isSuccess && requestedTier != null)
            _nativeServiceTierChoice.compareAndSet(requestedTier, null)
        if (r.isFailure) {
            val error = r.exceptionOrNull()
            if ((error is CodexRpcException && error.outcomeUnknown) || error is java.io.IOException) {
                // A lost response is not a rejection. Do not resend or remove the local prompt.
                _toasts.tryEmit("Codex 接收结果尚未确认，请检查会话状态，不要重复发送。")
                if (attachedId == threadId && wantedId == threadId) reload(threadId)
                scheduleRefresh()
            } else {
                onNotSent(threadId)
                fail(clientId, "Codex 没有接收这条消息", error)
            }
        }
        // the chat knows the message by its turn id once Codex has it
        else if (checkpoint != null) r.getOrNull().obj().o("turn").str("id")?.let { turnId ->
            backendScope.launch { ai.antigem.data.checkpoint.ProjectCheckpoints.bind(updated.workspaceUri, checkpoint, turnId) }
        }
    }
    return true
}

/**
 * Makes [id] the chat on screen (null: none). The chat left keeps a live copy when its reply is still running; the
 * chat opened takes over its live copy, if it has one (on [worker]).
 */
internal fun CodexChatBackend.switchTo(id: String?) {
    val left = attachedId
    if (left != id) {
        goalRevision.incrementAndGet()
        _goal.value = null
        _goalError.value = null
        _goalLoaded.value = false
    }
    if (left != null && left != id && !left.startsWith("codex-new-") &&
        (transcript.isTurnActive || (transcript.hasPendingSupplements && shadows.size < MAX_SHADOWS))) {
        shadows[left] = transcript
    }
    transcript = id?.let { shadows.remove(it) } ?: CodexTranscript(id.orEmpty(), application)
    transcript.threadId = id.orEmpty()
    attachedId = id
}

/** A new chat got its thread id: the app's temporary id is replaced everywhere (on [worker]). */
internal fun CodexChatBackend.remap(tempId: String, threadId: String, firstPromptClientId: String? = null) {
    created.add(threadId)
    client.forgetDraftRuntime(tempId)
    val local = conversationCatalog.localRows.remove(tempId)
    if (attachedId == tempId) {
        attachedId = threadId
        transcript.threadId = threadId
    }
    if (wantedId == tempId) wantedId = threadId
    persistentRestore?.takeIf { it.conversationId == tempId }?.let {
        persistentRestore = it.copy(conversationId = threadId)
    }
    sessionPermissionChoices.remove(tempId)?.let {
        sessionPermissionChoices[threadId] = it.copy(scope = it.scope.copy(conversationId = threadId))
    }
    val cur = store.currentConversation.value
    val firstPrompt = firstPromptClientId?.let { FirstPromptHandoff(tempId, threadId, it) }
    store.currentConversation.update { current ->
        if (current?.id == tempId) current.copy(id = threadId, sessionId = threadId, firstPromptHandoff = firstPrompt)
        else current
    }
    if (firstPrompt != null && store.currentConversation.value?.firstPromptHandoff == firstPrompt) emitNow()
    conversationCatalog.localRows[threadId] = (local ?: cur ?: Conversation(id = threadId, agent = AgentKind.CODEX)).copy(id = threadId, sessionId = threadId)
    conversationCatalog.localRows[threadId]?.let { saveWorkingDirectory(it) }
    // thread/start only creates the thread. Delivery is confirmed by turn/start.
    ai.antigem.data.context.GlobalContext.forget(tempId)
    // files copied for the first message were kept under the temporary id
    ai.antigem.data.files.AttachedFiles.moveCopies(application, tempId, threadId)
    conversationCatalog.publish()
}

internal suspend fun CodexChatBackend.attachmentInput(a: ChatAttachment, project: String, inputs: MutableList<JsonObject>, notes: MutableList<String>,
        binding: RustCodexRuntime.Binding?) {
    val b64 = a.base64
    // a file by path is already listed in the message's text; only an image's shrunk copy is sent itself
    if (a.reference && b64.isNullOrBlank() && a.path.isNotBlank()) return
    if (b64.isNullOrBlank()) {
        require(a.path.startsWith("/")) { "无法读取附件：${a.name}" }
        if (a.isImage) inputs.add(buildJsonObject { put("type", "localImage"); put("path", a.path) })
        else notes.add("Attached file: ${a.path}")
        return
    }
    val mime = a.mimeType.orEmpty()
    // Keep direct images within the RPC budget; larger batches retain the native localImage compatibility path.
    val inlineLimit = if (binding != null) 4 * 1024 * 1024 else 1024 * 1024
    val inlineUsed = inputs.sumOf { it.str("url")?.length ?: 0 }
    if ((a.isImage || mime.startsWith("image/")) && b64.length <= inlineLimit - inlineUsed) {
        inputs.add(buildJsonObject {
            put("type", "image")
            put("url", "data:${mime.ifBlank { "image/png" }};base64,$b64")
        })
        return
    }
    ai.antigem.data.files.AttachedFiles.decodeInlineText(a)?.let { content ->
        inputs.add(textInput("Attached file: ${a.name}\n$content"))
        return
    }
    // Preserve the existing compatibility input for unsupported binary attachments.
    val path = client.upload(a.name, b64, project, binding).getOrThrow()
    if (a.isImage || mime.startsWith("image/")) inputs.add(buildJsonObject { put("type", "localImage"); put("path", path) })
    else notes.add("Attached file `${a.name}` (saved at $path)")
}

internal fun CodexChatBackend.fail(clientId: String, title: String, e: Throwable?) {
    Log.w(TAG, "$title: ${e?.message}")
    transcript.removeLocalPrompt(clientId)
    transcript.addError(title, e?.message ?: "未知错误")
    attachedId?.let { running.remove(it) }
    conversationCatalog.publish()
    emitNow()
}

internal suspend fun CodexChatBackend.nativeThreadAccountImpl(threadId: String) : NativeThreadAccount? {
    val runtimeId = nativeRuntimeId(threadId) ?: return null
    val offline = NativeThreadAccount(CodexState.OFFLINE, null, null)
    val binding = RustCodexRuntime.existingBinding(application, runtimeId) ?: return offline
    val accountResult = client.rpc("account/read", buildJsonObject { put("refreshToken", false) },
        timeoutMs = 12_000, binding = binding)
    val response = accountResult.getOrNull().obj() ?: run {
        val failure = accountResult.exceptionOrNull()
        val isTransientTimeout = failure is java.net.SocketTimeoutException ||
            failure is kotlinx.coroutines.TimeoutCancellationException ||
            failure?.message.orEmpty().let { it.contains("timeout", ignoreCase = true) || it.contains("timed out", ignoreCase = true) }
        if (isTransientTimeout && RustCodexRuntime.isActiveBinding(application, binding) && nativeRuntimeId(threadId) == runtimeId) {
            return _focusedNativeAccount.value?.takeIf { it.first == threadId && it.second.state != CodexState.OFFLINE }?.second
                ?: NativeThreadAccount(CodexState.CHECKING, null, null)
        }
        return offline
    }
    val account = response.o("account")?.let {
        CodexAccount(it.str("type").orEmpty(), it.str("email"), it.str("planType"))
    }
    val limits = if (account != null) client.rpc("account/rateLimits/read",
        timeoutMs = 10_000, binding = binding).getOrNull()?.obj()?.o("rateLimits")?.let { limitsOf(it) } else null
    if (!RustCodexRuntime.isActiveBinding(application, binding) || nativeRuntimeId(threadId) != runtimeId) return offline
    return NativeThreadAccount(
        nativeAccountState(response),
        account, limits
    )
}

internal suspend fun CodexChatBackend.refreshFocusedNativeAccountImpl(threadId: String) {
    if (nativeRuntimeId(threadId) == defaultAccountScope()) {
        refreshRateLimits()
        return
    }
    val snapshot = nativeThreadAccount(threadId)
    if (store.currentConversation.value?.id == threadId) {
        _focusedNativeAccount.value = snapshot?.let { threadId to it }
    }
}

internal suspend fun CodexChatBackend.verifyNativeTuiHandoffImpl(threadId: String) : Result<Unit> = runCatching {
    requireCurrentCodexThread(threadId)
    check(threadId in created) { "当前会话尚未创建。" }
    fun requireIdle(raw: JsonElement) {
        val thread = raw.obj().o("thread")
        check(thread.str("id") == threadId) { "无法确认当前 Codex 会话身份。" }
        check(thread.o("status").str("type") in setOf("idle", "notLoaded")) {
            "官方服务尚未确认会话空闲，请等待任务结束或打开独立终端。"
        }
    }
    suspend fun read(method: String, extra: JsonObject = buildJsonObject {}): JsonElement =
        client.rpc(method, buildJsonObject {
            put("threadId", threadId)
            extra.forEach { (name, value) -> put(name, value) }
        }, timeoutMs = 5_000).getOrThrow()
    requireIdle(read("thread/read"))
    val turns = read("thread/turns/list", buildJsonObject {
        put("limit", 1); put("sortDirection", "desc")
    }).obj().a("data") ?: error("无法确认任务历史。")
    check(turns.isEmpty() || turns.first().obj().str("status") in setOf("completed", "interrupted", "failed")) {
        "最近一轮任务尚未结束。"
    }
    suspend fun optional(method: String): JsonElement? {
        val response = client.rpc(method, buildJsonObject { put("threadId", threadId) }, timeoutMs = 5_000)
        return response.getOrElse {
            if (it is CodexRpcException && it.code == -32601) null else throw it
        }
    }
    optional("thread/queue/list")?.let { response ->
        val queue = response.obj().a("data") ?: error("无法确认后台队列状态。")
        check(queue.isEmpty()) { "仍有排队消息，请等待队列结束或清理后再接管。" }
    }
    optional("thread/goal/get")?.let { response ->
        val goal = response.obj()?.get("goal") ?: error("无法确认持续目标状态。")
        if (goal != JsonNull) check(goal.obj().str("status") in setOf("paused", "blocked", "usageLimited", "budgetLimited", "complete")) {
            "持续目标仍在运行，请暂停目标后再接管。"
        }
    }
    check(client.pendingRequests().getOrThrow().none { request ->
        val params = request.o("params")
        (params.str("threadId") ?: params.str("conversationId")) == threadId
    }) { "当前会话还有待处理审批或问题。" }
    requireIdle(read("thread/read"))
    requireCurrentCodexThread(threadId)
    Unit
}.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

internal suspend fun CodexChatBackend.interruptImpl(threadId: String) : Result<Unit> {
    val knownTurn = if (threadId == attachedId) transcript.activeTurnId else null
    val turnId = knownTurn ?: run {
        val result = client.rpc("thread/turns/list", buildJsonObject {
            put("threadId", threadId); put("limit", 1); put("sortDirection", "desc")
        }).getOrElse { return Result.failure(it) }
        val turns = result.obj().a("data")
            ?: return Result.failure(java.io.IOException("无法确认 Codex 当前任务状态"))
        val turn = turns.firstOrNull().obj()
        if (turn?.str("status") == "inProgress") {
            turn.str("id") ?: return Result.failure(java.io.IOException("Codex 未返回活动任务 ID"))
        } else {
            if (turns.isNotEmpty() && turn?.str("status") !in setOf("completed", "interrupted", "failed")) {
                return Result.failure(java.io.IOException("无法确认 Codex 当前任务已停止"))
            }
            return Result.success(Unit)
        }
    }
    return client.rpc("turn/interrupt", buildJsonObject { put("threadId", threadId); put("turnId", turnId) }).map { }
}

internal fun CodexChatBackend.stopStreamingImpl() {
    val conv = store.currentConversation.value?.takeIf { it.agent == AgentKind.CODEX } ?: return
    if (conv.isCloud && CodexCloudWorkspace.cancel(conv.id)) return
    val id = conv.id
    backendScope.launch(worker) {
        interrupt(id).onFailure { _toasts.tryEmit("无法停止：${it.message}") }
            .onSuccess { if (id == attachedId && transcript.dropPendingSupplements()) emitNow() }
    }
}

internal fun CodexChatBackend.deleteConversationImpl(id: String) {
    val connection = ai.antigem.data.local.RustPublicServices.editorConnectionScope()
    backendScope.launch {
        if (id in created) {
            val r = client.rpc("thread/delete", buildJsonObject { put("threadId", id) })
            if (r.isFailure) {
                _toasts.tryEmit("无法删除聊天：${r.exceptionOrNull()?.message}")
                return@launch
            }
            localTeam.onThreadDeleted(id)
        }
        backendScope.launch(worker) {
            conversationCatalog.localRows.remove(id)
            sessionPermissionChoices.remove(id)
            client.forgetDraftRuntime(id)
            directoryPreferences.edit().remove("cwd:$id").remove("workspace:$id").apply()
            conversationCatalog.nativeRows = conversationCatalog.nativeRows.filter { it.id != id }
            created.remove(id)
            conversationCatalog.publish()
        }
        if (store.currentConversation.value?.id == id) startNewChat()
        ai.antigem.data.files.AttachedFiles.deleteChatCopies(application, id, connection)
    }
}

internal fun CodexChatBackend.forkConversationImpl(id: String) {
    backendScope.launch {
        if (id !in created) return@launch
        client.rpc("thread/fork", buildJsonObject { put("threadId", id); put("excludeTurns", true) })
            .onSuccess { res ->
                val newId = res.obj().o("thread").str("id")
                refreshThreads()
                if (newId != null) {
                    ai.antigem.data.files.AttachedFiles.shareCopies(application, id, newId)
                    selectConversation(newId)
                }
            }
            .onFailure { _toasts.tryEmit("无法复制聊天：${it.message}") }
    }
}

internal fun CodexChatBackend.renameConversationImpl(id: String, title: String) {
    backendScope.launch {
        if (id !in created) {
            backendScope.launch(worker) {
                conversationCatalog.localRows[id]?.let { conversationCatalog.localRows[id] = it.copy(title = title) }
                conversationCatalog.publish()
            }
            store.currentConversation.value?.takeIf { it.id == id }?.let { store.currentConversation.value = it.copy(title = title) }
            return@launch
        }
        client.rpc("thread/name/set", buildJsonObject { put("threadId", id); put("name", title) })
            .onSuccess { backendScope.launch(worker) { conversationCatalog.rename(id, title) } }
            .onFailure { _toasts.tryEmit("无法重命名：${it.message}") }
    }
}

internal fun CodexChatBackend.setArchivedImpl(id: String, archived: Boolean) {
    backendScope.launch {
        if (id !in created) return@launch
        client.rpc(if (archived) "thread/archive" else "thread/unarchive", buildJsonObject { put("threadId", id) })
            .onSuccess {
                // Local app-server also emits one event for each affected child.
                // Preserve the list refresh for older remote deployments.
                if (!client.usesRustRuntime() || !withContext(worker) { conversationCatalog.archive(id, archived) }) refreshThreads()
            }
            .onFailure { _toasts.tryEmit("无法${if (archived) "归档" else "取消归档"}聊天：${it.message}") }
    }
}

internal suspend fun CodexChatBackend.loadMessagesImpl(id: String) : List<ChatMessage> {
    val origin = defaultAccountScope()
    val binding = try { client.captureLocalBinding(id) } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (_: Exception) { return emptyList() }
    val res = client.rpc("thread/turns/list", buildJsonObject {
        put("threadId", id); put("limit", 100); put("itemsView", "full"); put("sortDirection", "desc")
    }, binding = binding).getOrNull() ?: return emptyList()
    val t = CodexTranscript(id, application)
    t.loadHistory(res.obj().a("data").orEmpty().mapNotNull { it.obj() }.asReversed(), active = false)
    client.turnsMeta(id, binding).getOrNull()?.let { t.applyMeta(it) }
    if (binding != null && !RustCodexRuntime.isActiveBinding(application, binding)) return emptyList()
    if (binding == null && origin != defaultAccountScope()) return emptyList()
    return t.toChatMessages(id, emptySet(), null)
}

/** Creates the thread of the fresh chat [conv] now (on [worker]); its id, or null after a toast. */
internal suspend fun CodexChatBackend.createThread(conv: Conversation, binding: RustCodexRuntime.Binding? = null) : String? {
    val newSessionBinding = binding ?: try {
        client.bindForNewSession(conv.id)
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        _toasts.tryEmit(failure.message ?: "无法连接 Codex 服务。")
        return null
    }
    validateExecutionDirectory(conv)?.let {
        _toasts.tryEmit(it)
        return null
    }
    val mode = requestedPermission.value
    permissionScopeError(conv, mode)?.let {
        _toasts.tryEmit(it)
        return null
    }
    val threadPermParams = resolveRustPermissionParams(mode, forTurn = false).getOrElse { err ->
        _toasts.tryEmit("无法解析 Codex 权限参数：${err.message}")
        return null
    }.first
    ensureMemoryMcpAttached(newSessionBinding).onFailure {
        Log.w("CodexChatBackend", "Unable to attach shared memory MCP", it)
    }
    val r = startThreadWithPhoneRead(conv, newSessionBinding, buildJsonObject {
        executionDirectory(conv, newSessionBinding?.runtime)?.let { put("cwd", it) }
        _selectedModelId.value.takeIf { it.isNotBlank() }?.let { put("model", it) }
        threadPermParams.forEach { (k, v) -> put(k, v) }
        put("serviceName", "Agclio")
    })
    val tid = r.getOrNull().obj().o("thread").str("id")
    if (tid == null) {
        _toasts.tryEmit("无法启动 Codex 聊天：${r.exceptionOrNull()?.message}")
        return null
    }
    conversationCatalog.localRows[conv.id] = conv
    client.rememberThreadBinding(tid, newSessionBinding)
    remap(conv.id, tid)
    recordSessionSettings(tid, r.getOrNull().obj(), fromSettings = false, binding = newSessionBinding)
    return tid
}

/** Synchronize the shared MCP before a new Codex thread is created; keep unrelated names untouched. */
internal suspend fun CodexChatBackend.ensureMemoryMcpAttached(binding: RustCodexRuntime.Binding?) : Result<Boolean> = runCatching {
    if (AuthPreferences.isRemoteEndpoint()) return@runCatching false
    val configured = configuredMcpServers(binding).getOrThrow()
    val existing = configured[ai.antigem.data.agent.extensions.AGCLIO_MEMORY_MCP_NAME] as? JsonObject
    val runtimeId = binding?.runtime?.id
        ?: ai.antigem.data.local.RuntimeEnvironments.current(application).id
    ai.antigem.data.agent.extensions.reconcileLocalMemoryMcp(
        context = application,
        agent = AgentKind.CODEX,
        runtimeId = runtimeId,
        existingPresent = existing != null,
        existingConfig = existing,
        onRemove = {
            removeMcp(
                ai.antigem.data.agent.extensions.AGCLIO_MEMORY_MCP_NAME,
                expectedTarget = mcpSettingsTarget(),
            ).getOrThrow()
        },
        onUpsert = { endpoint, replacing ->
            addRemoteMcp(
                ai.antigem.data.agent.extensions.AGCLIO_MEMORY_MCP_NAME,
                endpoint.url,
                endpoint.headers,
                expectedTarget = mcpSettingsTarget(),
                editing = replacing,
            ).getOrThrow()
        },
    )
}
