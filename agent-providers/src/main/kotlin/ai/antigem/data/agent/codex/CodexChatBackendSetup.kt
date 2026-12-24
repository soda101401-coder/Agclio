package ai.antigem.data.agent.codex

import ai.antigem.data.agent.AgentCliJobObserver
import ai.antigem.data.local.LocalAgentLifecycleSignal
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.RustCodexRuntime
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.SlashCommandItem
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import ai.antigem.data.agent.opencode.str
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/**
 * Top-level models, lifecycle helpers, and builtin command definitions for [CodexSessionFacade].
 */
enum class CodexState(val label: String) {
    CHECKING("检查 Codex 状态…"),
    DISABLED("已关闭"),
    INACTIVE("未启动"),
    NOT_INSTALLED("未安装 Codex CLI"),
    OUTDATED("Codex CLI 版本过旧"),
    OFFLINE("Codex 服务未运行"),
    SIGNED_OUT("未登录 ChatGPT / OpenAI 账号"),
    READY("已就绪"),
    ERROR("Codex 错误");

    val isBlocking get() = this == NOT_INSTALLED || this == DISABLED || this == OUTDATED || this == OFFLINE || this == SIGNED_OUT || this == ERROR
}

data class CodexAccount(val type: String, val email: String?, val plan: String?)

data class CodexLimitWindow(val usedPercent: Double, val windowMinutes: Long?, val resetsAt: Long?)

data class CodexRateLimits(val primary: CodexLimitWindow?, val secondary: CodexLimitWindow?, val plan: String?)

data class CodexLogin(
    val loginId: String,
    val url: String,
    val code: String?,
    internal val binding: RustCodexRuntime.Binding? = null,
    internal val nativeGeneration:Long?=null,
    internal val nativeScope:String?=null,
)

data class CodexPending(
    val key: String,
    val method: String,
    val params: JsonObject,
    val threadId: String?,
    val turnId: String?,
    val itemId: String?,
    internal val binding: RustCodexRuntime.Binding? = null,
) {
    val isQuestion get() = method == "item/tool/requestUserInput"
    val isElicitation get() = method == "mcpServer/elicitation/request"
    val commandDecisions: JsonArray?
        get() = if (method == "item/commandExecution/requestApproval")
            params["availableDecisions"] as? JsonArray else null
}

internal fun CodexSessionFacade.createChatRateLimits(): StateFlow<CodexRateLimits?> =
    combine(store.currentConversation, _rateLimits, focusedNativeAccount) { conv, defaults, focused ->
        val owner = conv?.takeIf { it.agent == AgentKind.CODEX }?.id?.let { nativeRuntimeId(it) }
        if (owner == null || owner == defaultAccountScope()) defaults
        else focused?.takeIf { it.first == conv?.id }?.second?.limits
    }.stateIn(backendScope, SharingStarted.WhileSubscribed(5_000), null)

internal fun CodexSessionFacade.isFocusedNativeChatImpl(conversation: Conversation?): Boolean =
    conversation?.agent == AgentKind.CODEX && conversation.acpProvider == null &&
        !conversation.paseo && !conversation.isCloud

internal fun CodexSessionFacade.isFocusedDefaultChatImpl(conversation: Conversation?): Boolean {
    if (conversation == null || !isFocusedNativeChat(conversation)) return false
    val owner = nativeRuntimeId(conversation.id)
    return owner == null || owner == RuntimeEnvironments.current(application).id
}

internal fun CodexSessionFacade.startImpl() {
    if (loopJob?.isActive == true) return
    loopJob = backendScope.launch {
        launch {
            combine(
                store.currentConversation,
                RustCodexRuntime.bindingRevision,
                LocalAgentLifecycleSignal.window,
            ) { conversation, _, window ->
                if (window.foreground && client.usesRustRuntime() && isFocusedDefaultChat(conversation))
                    RustCodexRuntime.existingBinding(application)?.generation else null
            }.distinctUntilChanged().collect { generation ->
                if (generation != null) {
                    refreshStatus()
                    refreshModels()
                }
            }
        }
        launch {
            RustCodexRuntime.bindingRevision.collect {
                localTeam.onBindingsChanged()
                publishLogin()
            }
        }
        // Lightweight /api/codex/ws listener solely for account/login completion & account updates.
        launch {
            combine(
                RustCodexRuntime.bindingRevision,
                _login,
                LocalAgentLifecycleSignal.window,
            ) { _, activeLogin, window ->
                val activeBinding = if (client.usesRustRuntime()) RustCodexRuntime.existingBinding(application) else null
                val shouldListen = window.foreground && (activeLogin != null || !client.usesRustRuntime() || activeBinding != null)
                if (shouldListen) activeBinding to (if(client.usesNativeAuth())"" else activeLogin?.loginId ?: "") else null
            }.distinctUntilChanged().collectLatest { target ->
                if (target == null) return@collectLatest
                val binding = target.first
                while (isActive) {
                    runCatching {
                        if(client.usesNativeAuth()){
                            nativeLoginEvents(binding).collect{frame->
                                withContext(worker){
                                    val transaction=frame["transaction"] as? JsonObject
                                    if(transaction!=null)projectNativeLogin(transaction,binding)
                                }
                                if(frame.str("accountChanged")=="true"&&controlsDefault(binding)){
                                    refreshAccountOn(binding,defaultAccountScope());refreshModels()
                                }
                            }
                        }else client.eventsOnBinding(0L, binding).collect { ev ->
                            if (ev is CodexSocketEvent.Frame) {
                                val frame = ev.frame
                                val frameType = frame.str("type")
                                if (frameType == "bridge_state") {
                                    val completion = frame["loginCompletion"] as? JsonObject
                                    val cid = completion?.str("loginId") ?: completion?.str("id")
                                    if (!cid.isNullOrBlank() && completion != null) completeLogin(cid, completion, binding)
                                } else if (frameType == "bridge_line") {
                                    val line = frame["line"] as? JsonObject ?: frame
                                    val method = line.str("method")
                                    val params = line["params"] as? JsonObject
                                    when (method) {
                                        "account/login/completed" -> {
                                            val cid = params?.str("loginId") ?: params?.str("id")
                                            if (!cid.isNullOrBlank() && params != null) completeLogin(cid, params, binding)
                                        }
                                        "account/updated",
                                        "mcpServer/oauthLogin/completed" -> {
                                            val origin = defaultAccountScope()
                                            if (controlsDefault(binding)) {
                                                refreshAccountOn(binding, origin)
                                                refreshModels()
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    delay(2_000)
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
            delay(if (_state.value == CodexState.READY) 60_000 else 15_000)
            if (_state.value != CodexState.READY &&
                (!client.usesRustRuntime() || isFocusedDefaultChat() ||
                    RustCodexRuntime.existingBinding(application) != null)
            ) refreshStatus()
        }
    }
}

internal fun CodexSessionFacade.controlsDefaultImpl(binding: RustCodexRuntime.Binding?): Boolean =
    if (binding == null) AuthPreferences.isRemoteEndpoint()
    else !AuthPreferences.isRemoteEndpoint() && RustCodexRuntime.existingBinding(application) === binding

internal fun CodexSessionFacade.stopImpl() {
    loopJob?.cancel(); loopJob = null
    limitsJob?.cancel(); limitsJob = null
    detach()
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
            created.clear()
            runCatching { RustCodexRuntime.stopIfDisabled(application) }
        }
    }
}

internal fun CodexSessionFacade.detachImpl() {
    _effectivePermission.value = null
    nativeChildParents.clear()
    requestedPermission.value = "inherit"
    _nativeServiceTierChoice.value = null
    _nativeServiceTiers.value = emptyMap()
    _planMode.value = null
    preparedEffort.value = null
    nativeModePresets.value = null
    _notice.value = null
    backendScope.launch(worker) {
        effectivePermissionJob?.cancel(); effectivePermissionJob = null
    }
}

internal fun CodexSessionFacade.onDefaultRuntimeChangedImpl() {
    cliObserver.refresh()
    limitsJob?.cancel(); limitsJob = null
    _account.value = null
    _rateLimits.value = null
    _status.value = null
    _state.value = CodexState.CHECKING
    if (AuthPreferences.isRemoteEndpoint() || isFocusedDefaultChat()) retryConnections()
    else rustBackend.refreshSessions()
}

internal fun CodexSessionFacade.retryConnectionsImpl() {
    rustBackend.retryConnections()
    backendScope.launch {
        if (!client.usesRustRuntime() || !isFocusedNativeChat() || isFocusedDefaultChat()) {
            refreshStatus(showProgress = true)
        }
        refreshModels()
    }
}

internal fun CodexSessionFacade.onAppForegroundedImpl() {
    rustBackend.onAppForegrounded()
    backendScope.launch {
        withContext(Dispatchers.IO) { client.evictIdleConnections() }
        val focused = isFocusedNativeChat()
        val shouldCheckStatus = !client.usesRustRuntime() ||
            isFocusedDefaultChat() ||
            RustCodexRuntime.existingBinding(application) != null
        if (shouldCheckStatus) refreshStatus()
        if (_availableModels.value.isEmpty() && (!client.usesRustRuntime() || focused)) {
            refreshModels()
        }
    }
}

internal suspend fun CodexSessionFacade.markInactiveIfIdleImpl() {
    if (!client.usesRustRuntime()) return
    if (LocalAgentLifecycleSignal.window.value.foreground && isFocusedDefaultChat()) return
    if (RustCodexRuntime.activeBindings(application).isNotEmpty()) return
    if (_state.value !in setOf(CodexState.DISABLED, CodexState.NOT_INSTALLED, CodexState.OUTDATED)) {
        _state.value = CodexState.INACTIVE
        _status.value = _status.value?.copy(error = null)
    }
}

internal fun CodexSessionFacade.createCliObserver() =
    AgentCliJobObserver(
        backendScope, "Codex", _cliJob, client::startCliJob, client::cliJob,
        waitThroughMissing = true, notify = { _toasts.tryEmit(it) },
        onFinished = { ok ->
            refreshStatus()
            if (ok) {
                refreshModels()
                rustBackend.refreshSessions()
            }
        },
    )

internal fun CodexSessionFacade.restartServerImpl(onDone: (String?) -> Unit) {
    backendScope.launch {
        val r = client.restart()
        refreshStatus()
        refreshModels()
        onDone(r.exceptionOrNull()?.message)
    }
}

internal fun CodexSessionFacade.appCommandImpl(text: String): CodexSessionFacade.AppCommand? =
    when (text.trim().lowercase()) {
        "/model", "/models" -> CodexSessionFacade.AppCommand.MODEL_PICKER
        "/status", "/usage", "/limits", "/account", "/login", "/logout" -> CodexSessionFacade.AppCommand.SETTINGS
        "/mcp" -> CodexSessionFacade.AppCommand.MCP
        "/goal" -> CodexSessionFacade.AppCommand.GOAL
        "/agents", "/subagents" -> CodexSessionFacade.AppCommand.SUBAGENTS
        "/ps", "/clean" -> CodexSessionFacade.AppCommand.BACKGROUND_TERMINALS
        "/new", "/clear" -> CodexSessionFacade.AppCommand.NEW_CHAT
        else -> null
    }

internal fun CodexSessionFacade.requireCurrentCodexThreadImpl(threadId: String) {
    val current = store.currentConversation.value
    check(current?.agent == AgentKind.CODEX && current.id == threadId && wantedId == threadId) {
        "当前 Codex 会话已切换，请重新打开管理面板。"
    }
}

internal fun createNativeInstructionKeys(): LinkedHashMap<String, Boolean> = linkedMapOf(
    "model_instructions_file" to false,
    "developer_instructions" to false,
    "personality" to false,
    "project_doc_fallback_filenames" to false,
    "project_doc_max_bytes" to false,
    "compact_prompt" to false,
    "experimental_compact_prompt_file" to false,
    "review_model" to false,
)

internal fun createCodexBuiltinCommands(): List<SlashCommandItem> = listOf(
    SlashCommandItem("model", "/model", "切换 Codex 模型", "command"),
    SlashCommandItem("plan", "/plan", "开关计划模式（先出方案再动手）", "command"),
    SlashCommandItem("compact", "/compact", "压缩当前 Codex 上下文", "command"),
    SlashCommandItem("review", "/review", "让 Codex 审查当前未提交改动（可附说明）", "command"),
    SlashCommandItem("goal", "/goal", "查看或设置当前会话的原生目标（/goal [内容]）", "command"),
    SlashCommandItem("agents", "/agents", "查看当前会话派生的原生子代理及历史", "command"),
    SlashCommandItem("ps", "/ps", "查看或清理当前会话的后台终端进程", "command"),
    SlashCommandItem("mcp", "/mcp", "查看或配置 Codex MCP 工具", "command"),
    SlashCommandItem("fork", "/fork", "从当前会话分支出新会话", "command"),
    SlashCommandItem("new", "/new", "开始新的 Codex 对话", "command"),
    SlashCommandItem("status", "/status", "查看 Codex 登录状态和用量限额", "command"),
    SlashCommandItem("stop", "/stop", "中止当前 Codex 回复", "command"),
)
