package ai.antigem.data.agent.codex

import ai.antigem.core.resources.R
import ai.antigem.data.agent.AgentCliJobObserver
import ai.antigem.data.agent.codex.CodexChatBackend.AppCommand
import ai.antigem.data.agent.codex.CodexChatBackend.EventStream
import ai.antigem.data.agent.codex.CodexChatBackend.NativeServiceTier
import ai.antigem.data.agent.codex.CodexChatBackend.PersistentModeSelection
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.RustCodexRuntime
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.SlashCommandItem
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.SessionUsageSummary
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Whether Codex can be used, as the chat screen and the settings show it. */
enum class CodexState(val label: String) {
    CHECKING("检查中…"),
    READY("就绪"),
    SIGNED_OUT("未登录"),
    NOT_INSTALLED("未安装"),
    DISABLED("服务器上已停用"),
    OUTDATED("需要更新服务器"),
    INACTIVE("未运行"),
    OFFLINE("服务器离线"),
    ERROR("出错");

    /** Sending a message cannot work in this state. */
    val isBlocking get() = this == NOT_INSTALLED || this == DISABLED || this == OUTDATED || this == OFFLINE || this == SIGNED_OUT
}

/** The signed-in account (`account/read`). */
data class CodexAccount(val type: String, val email: String?, val plan: String?)

/** One usage-limit window (`account/rateLimits/read`): share used, its length and when it resets (epoch seconds). */
data class CodexLimitWindow(val usedPercent: Double, val windowMinutes: Long?, val resetsAt: Long?)

data class CodexRateLimits(val primary: CodexLimitWindow?, val secondary: CodexLimitWindow?, val plan: String?)

/** A sign-in in progress: open [url] (and type [code], for a device code sign-in). */
data class CodexLogin(val loginId: String, val url: String, val code: String?,
    internal val binding: RustCodexRuntime.Binding? = null)

/** A request Codex is waiting on: an approval or a question (answered through the bridge by [key]). */
data class CodexPending(
    val key: String,
    val method: String,
    val params: JsonObject,
    val threadId: String?,
    val turnId: String?,
    val itemId: String?,
    internal val binding: RustCodexRuntime.Binding? = null
) {
    val isQuestion get() = method == "item/tool/requestUserInput"
    val isElicitation get() = method == "mcpServer/elicitation/request"
    // Null is an older server; an empty array is an explicit native catalogue.
    val commandDecisions: JsonArray? get() = if (method == "item/commandExecution/requestApproval")
        params["availableDecisions"] as? JsonArray else null
}

internal fun CodexChatBackend.createChatRateLimits(): StateFlow<CodexRateLimits?> =
    combine(store.currentConversation, _rateLimits, focusedNativeAccount) { conv, defaults, focused ->
        val owner = conv?.takeIf { it.agent == AgentKind.CODEX }?.id?.let { nativeRuntimeId(it) }
        if (owner == null || owner == defaultAccountScope()) defaults
        else focused?.takeIf { it.first == conv?.id }?.second?.limits
    }.stateIn(backendScope, SharingStarted.Eagerly, null)

internal fun CodexChatBackend.serviceTierOptionsImpl(tiers: List<NativeServiceTier>?): List<NativeServiceTier> =
    if (tiers.isNullOrEmpty()) emptyList() else listOf(
        NativeServiceTier("default", application.getString(R.string.agent_control_standard), "")
    ) + tiers

internal fun CodexChatBackend.createPersistentMode(): Flow<PersistentModeSelection?> =
    combine(efforts, effort, selectedModelId) { _, current, modelId ->
        CodexPersistentModeOptions(modelEfforts[modelId].orEmpty()).persistentEffort?.let {
            PersistentModeSelection(modelId, isCodexPersistentEffort(current))
        }
    }.distinctUntilChanged()

internal fun CodexChatBackend.isFocusedNativeChatImpl(conversation: Conversation?): Boolean =
    conversation?.agent == AgentKind.CODEX && conversation.acpProvider == null &&
        !conversation.paseo && !conversation.isCloud

internal fun CodexChatBackend.isFocusedDefaultChatImpl(conversation: Conversation?): Boolean {
    if (conversation == null || !isFocusedNativeChat(conversation)) return false
    val owner = nativeRuntimeId(conversation.id)
    return owner == null || owner == RuntimeEnvironments.current(application).id
}

internal fun CodexChatBackend.startImpl() {
    if (loopJob?.isActive == true) return
    loopJob = backendScope.launch {
        // The foreground startup wave owns launch. Reread the catalogue once its precise owner
        // exists; a status refresh while hidden must never resurrect a retired app-server.
        launch {
            combine(store.currentConversation, RustCodexRuntime.bindingRevision,
                ai.antigem.data.local.LocalAgentLifecycleSignal.window) { conversation, _, window ->
                if (window.foreground && client.usesRustRuntime() && isFocusedDefaultChat(conversation))
                    RustCodexRuntime.existingBinding(application)?.generation else null
            }.distinctUntilChanged().collect { generation ->
                if (generation != null) {
                    refreshStatus()
                    refreshModels()
                }
            }
        }
        if (!client.usesRustRuntime()) {
            refreshStatus()
            if (_state.value == CodexState.READY || _state.value == CodexState.SIGNED_OUT) refreshModels()
            if (_state.value == CodexState.READY) refreshSkills()
        } else if (!isFocusedDefaultChat() && RustCodexRuntime.existingBinding(application) == null) {
            _state.value = CodexState.INACTIVE
        }
        while (isActive) {
            refreshThreadsPeriodically()
            delay(if (_state.value == CodexState.READY) 60_000 else 15_000)
            if (_state.value != CodexState.READY &&
                (!client.usesRustRuntime() || isFocusedDefaultChat() ||
                    RustCodexRuntime.existingBinding(application) != null)) refreshStatus()
        }
    }
    eventsJob = backendScope.launch(worker) {
        coroutineScope {
            val jobs = mutableMapOf<RustCodexRuntime.Binding?, Job>()
            val auth = AuthPreferences.getInstance(application)
            var remoteScope: String? = null
            var handledReconnectRev = foregroundReconnectRevision.value
            val trigger = combine(
                RustCodexRuntime.bindingRevision,
                LocalServerManager.rustHostStatus,
                auth.observeRemoteMode(), auth.agyBridgeHttpUrl,
                RuntimeEnvironments.observeCurrent(application)
            ) { _, _, _, _, _ -> Unit }
            combine(trigger, foregroundReconnectRevision) { _, reconnectRev -> reconnectRev }.collect { reconnectRev ->
                localTeam.onBindingsChanged()
                val forceReconnect = reconnectRev != handledReconnectRev
                if (forceReconnect) {
                    handledReconnectRev = reconnectRev
                    // Preserve healthy, connected WebSockets on foreground resume; only tear down stale or unhealthy ones.
                    for (binding in jobs.keys.toList()) {
                        val jobActive = jobs[binding]?.isActive == true
                        val bindingValid = binding == null || RustCodexRuntime.isActiveBinding(application, binding)
                        val defaultReady = !controlsDefault(binding) || _state.value == CodexState.READY
                        val healthy = jobActive && bindingValid && defaultReady &&
                            kotlinx.coroutines.withTimeoutOrNull(5_000L) {
                                client.pendingRequests(binding).isSuccess
                            } == true
                        if (!healthy) {
                            jobs.remove(binding)?.cancel()
                        }
                    }
                }
                val selectedRemote = defaultAccountScope().takeIf { AuthPreferences.isRemoteEndpoint() }
                if (remoteScope != selectedRemote) {
                    jobs.remove(null)?.cancel()
                    eventStreams.remove(null)
                    loginAttempts.remove(null)
                    earlyLoginCompletions.keys.removeAll { it.first == null }
                    remoteScope = selectedRemote
                }
                val bindings = if (client.usesRustRuntime()) RustCodexRuntime.activeBindings(application)
                    else listOf(null)
                for (binding in jobs.keys.toList() - bindings.toSet()) {
                    jobs.remove(binding)?.cancel()
                    eventStreams.remove(binding)
                    loginAttempts.remove(binding)
                    pendingAll.values.removeAll { it.binding === binding }
                    emitNow()
                }
                for (binding in bindings) {
                    if (jobs[binding]?.isActive == true) continue
                    val stream = eventStreams.getOrPut(binding) { EventStream(binding) }
                    jobs[binding] = launch { followEvents(stream) }
                }
                publishLogin()
            }
        }
    }
}

internal fun CodexChatBackend.controlsDefaultImpl(binding: RustCodexRuntime.Binding?): Boolean =
    if (binding == null) AuthPreferences.isRemoteEndpoint()
    else !AuthPreferences.isRemoteEndpoint() && RustCodexRuntime.existingBinding(application) === binding

internal fun CodexChatBackend.stopImpl() {
    loopJob?.cancel(); loopJob = null
    eventsJob?.cancel(); eventsJob = null
    historyPublisher.cancel()
    limitsJob?.cancel(); limitsJob = null
    messagePublisher.cancel()
    historyRefreshQueue.cancel()
    historyReads.clear()
    detach()
    _conversations.value = emptyList()
    _login.value = null
    _account.value = null
    _rateLimits.value = null
    _status.value = null
    _state.value = CodexState.DISABLED
    backendScope.launch(worker) {
        loginAttempts.clear()
        startingLogin.clear()
        earlyLoginCompletions.clear()
        if (!RustCodexRuntime.isAgentEnabled(application)) {
            conversationCatalog.localRows.clear()
            conversationCatalog.nativeRows = emptyList()
            pendingAll.clear()
            running.clear()
            shadows.clear()
            sentTo.clear()
            created.clear()
            eventStreams.clear()
            runCatching { RustCodexRuntime.stopIfDisabled(application) }
        }
    }
}

internal fun CodexChatBackend.detachImpl() {
    _effectivePermission.value = null
    nativeChildParents.clear()
    requestedPermission.value = "inherit"
    _nativeServiceTierChoice.value = null
    _nativeServiceTiers.value = emptyMap()
    nativeModePresets.value = emptyList()
    wantedId = null
    _isStreaming.value = false
    _isLoadingConversation.value = false
    _pendingApprovals.value = emptyList()
    _queuedMessages.value = emptyList()
    _notice.value = null
    _runState.value = AgentRunSnapshot.IDLE
    _contextState.value = ContextWindowState.EMPTY
    _sessionUsage.value = SessionUsageSummary.EMPTY
    backendScope.launch(worker) {
        effectivePermissionJob?.cancel(); effectivePermissionJob = null
        queueRefreshJob?.cancel(); queueRefreshJob = null
        queueReadSequence++
        switchTo(null)
        _messages.value = emptyList()
    }
}

internal fun CodexChatBackend.onDefaultRuntimeChangedImpl() {
    cliObserver.refresh()
    limitsJob?.cancel(); limitsJob = null
    _account.value = null
    _rateLimits.value = null
    _status.value = null
    _state.value = CodexState.CHECKING
    if (AuthPreferences.isRemoteEndpoint() || isFocusedDefaultChat()) retryConnections()
    else backendScope.launch {
        // Switching back to an existing service does not produce another
        // attachment event. Refresh the selected history without disturbing
        // the open conversation in another environment.
        RustCodexRuntime.existingBinding(application)?.let { refreshThreads(it) }
    }
}

internal fun CodexChatBackend.retryConnectionsImpl() {
    backendScope.launch {
        if (!client.usesRustRuntime() || !isFocusedNativeChat() || isFocusedDefaultChat()) {
            refreshStatus(showProgress = true)
        }
        refreshModels()
        refreshThreads()
        backendScope.launch(worker) { attachedId?.takeIf { it in created }?.let { reload(it) } }
    }
}

internal fun CodexChatBackend.onAppForegroundedImpl() {
    backendScope.launch {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            client.evictIdleConnections()
        }
        foregroundReconnectRevision.value += 1
        val focused = isFocusedNativeChat()
        val shouldCheckStatus = !client.usesRustRuntime() ||
            isFocusedDefaultChat() ||
            RustCodexRuntime.existingBinding(application) != null
        if (shouldCheckStatus) refreshStatus()
        if (_availableModels.value.isEmpty() && (!client.usesRustRuntime() || focused)) {
            refreshModels()
        }
        refreshThreads()
        backendScope.launch(worker) { attachedId?.takeIf { it in created }?.let { reload(it) } }
    }
}

internal suspend fun CodexChatBackend.markInactiveIfIdleImpl() {
    if (!client.usesRustRuntime()) return
    if (ai.antigem.data.local.LocalAgentLifecycleSignal.window.value.foreground && isFocusedDefaultChat()) return
    if (RustCodexRuntime.activeBindings(application).isNotEmpty()) return
    if (_state.value !in setOf(CodexState.DISABLED, CodexState.NOT_INSTALLED, CodexState.OUTDATED)) {
        _state.value = CodexState.INACTIVE
        _status.value = _status.value?.copy(error = null)
    }
}

internal fun CodexChatBackend.createCliObserver() =
    AgentCliJobObserver(backendScope, "Codex", _cliJob, client::startCliJob, client::cliJob,
        waitThroughMissing = true, notify = { _toasts.tryEmit(it) },
        onFinished = { ok ->
            refreshStatus()
            if (ok) {
                refreshModels()
                refreshThreads()
            }
        })

internal fun CodexChatBackend.restartServerImpl(onDone: (String?) -> Unit) {
    backendScope.launch {
        val r = client.restart()
        refreshStatus()
        refreshModels()
        onDone(r.exceptionOrNull()?.message)
    }
}

internal fun CodexChatBackend.initCachedCatalog() {
    val origin = defaultAccountScope()
    if (restoreCachedCatalog(origin)) {
        modelCatalogOwner = origin to null
    }
}

internal fun CodexChatBackend.appCommandImpl(text: String): AppCommand? = when (text.trim().lowercase()) {
    "/model", "/models" -> AppCommand.MODEL_PICKER
    "/status", "/usage", "/limits", "/account", "/login", "/logout" -> AppCommand.SETTINGS
    "/mcp" -> AppCommand.MCP
    "/goal" -> AppCommand.GOAL
    "/agents", "/subagents" -> AppCommand.SUBAGENTS
    "/ps", "/clean" -> AppCommand.BACKGROUND_TERMINALS
    "/new", "/clear" -> AppCommand.NEW_CHAT
    else -> null
}

internal fun CodexChatBackend.requireCurrentCodexThreadImpl(threadId: String) {
    val current = store.currentConversation.value
    check(current?.agent == AgentKind.CODEX && current.id == threadId && wantedId == threadId) {
        "当前 Codex 会话已切换，请重新打开管理面板。"
    }
}

internal fun createNativeInstructionKeys(): LinkedHashMap<String, Boolean> = linkedMapOf(
    "developer_instructions" to false,
    "model_instructions_file" to false,
    "experimental_compact_prompt_file" to false,
    "include_environment_context" to true,
    "include_environment_context_time" to true,
    "include_permissions_instructions" to true,
    "include_apps_instructions" to true,
    "include_collaboration_mode_instructions" to true
)

internal fun createCodexTitleSchema(): JsonObject = buildJsonObject {
    put("type", "object")
    put("properties", buildJsonObject {
        put("title", buildJsonObject { put("type", "string"); put("minLength", 1); put("maxLength", 36) })
    })
    put("required", JsonArray(listOf(JsonPrimitive("title"))))
    put("additionalProperties", false)
}

internal fun createCodexBuiltinCommands(): List<SlashCommandItem> = listOf(
    SlashCommandItem("goal", "/goal", "原生持续目标、预算与进度管理", "app"),
    SlashCommandItem("agents", "/agents", "查看原生子 Agent 及独立执行历史", "app"),
    SlashCommandItem("ps", "/ps", "查看和管理 Codex 原生后台终端", "app"),
    SlashCommandItem("compact", "/compact", "总结此前的对话以释放上下文", "command"),
    SlashCommandItem("review", "/review", "检查尚未提交的改动（或：/review 要检查什么）", "command"),
    SlashCommandItem("plan", "/plan", "计划模式：动手前先规划（或：/plan 任务）", "command"),
    SlashCommandItem("fork", "/fork", "把这个聊天复制成新聊天", "command"),
    SlashCommandItem("model", "/model", "选择模型", "app"),
    SlashCommandItem("status", "/status", "账号、额度限制和设置", "app"),
    SlashCommandItem("mcp", "/mcp", "Codex 可用的 MCP 服务", "app"),
    SlashCommandItem("new", "/new", "新建 Codex 聊天", "app")
)
