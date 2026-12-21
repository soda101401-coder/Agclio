package ai.antigem.data.agent.claude

import android.app.Application
import android.util.Log
import ai.antigem.data.agent.AgentChatBackend
import ai.antigem.data.agent.AgentChatOptionsBackend
import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentControlRequest
import ai.antigem.data.agent.AgentControlWriteState
import ai.antigem.data.agent.AgentControlChoice
import ai.antigem.data.agent.AgentControlCategory
import ai.antigem.data.agent.AgentControlScope
import ai.antigem.data.agent.AgentControlType
import ai.antigem.data.agent.AgentControlPlacement
import ai.antigem.data.local.LocalServerManager
import ai.antigem.core.resources.R
import ai.antigem.data.agent.updateConversationRow
import ai.antigem.data.agent.updateFocusedConversation
import ai.antigem.data.agent.ChatSessionStore
import ai.antigem.data.agent.AgentCoalescingTask
import ai.antigem.data.agent.mergeAgentConversations
import ai.antigem.data.local.RustPermissionManager
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.SlashCommandItem
import ai.antigem.data.remote.dto.AskQuestionResponseItemDto
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.ContextTokenGroup
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.MetricSource
import ai.antigem.domain.model.MetricValue
import ai.antigem.domain.model.SessionUsageSummary
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.ToolCall
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.UUID
import ai.antigem.data.agent.claude.ClaudeChatBackend.*
import ai.antigem.data.agent.claude.ClaudeChatBackend.Companion.APP_COMMANDS
import ai.antigem.data.agent.claude.ClaudeChatBackend.Companion.HIDDEN_COMMANDS
import ai.antigem.data.agent.claude.ClaudeChatBackend.Companion.IMAGE_TYPES
import ai.antigem.data.agent.claude.ClaudeChatBackend.Companion.INLINE_IMAGE_BYTES
import ai.antigem.data.agent.claude.ClaudeChatBackend.Companion.PERMISSION_MODES
import ai.antigem.data.agent.claude.ClaudeChatBackend.Companion.STARTUP_NOTICE_DELAY_MS
import ai.antigem.data.agent.claude.ClaudeChatBackend.Companion.TAG
import ai.antigem.data.agent.claude.ClaudeChatBackend.Companion.providerOf
import ai.antigem.data.agent.claude.ClaudeChatBackend.Companion.rawModel

internal fun ClaudeChatBackend.effortLabel(level: String?): String = when (level) {
    null -> application.getString(R.string.claude_ui_kit_effort_default)
    "none" -> "关闭"
    "low" -> application.getString(R.string.claude_ui_kit_effort_low)
    "medium" -> application.getString(R.string.claude_ui_kit_effort_medium)
    "high" -> application.getString(R.string.claude_ui_kit_effort_high)
    "xhigh" -> application.getString(R.string.claude_ui_kit_effort_xhigh)
    "max" -> application.getString(R.string.claude_ui_kit_effort_max)
    else -> level.replaceFirstChar { it.uppercase() }
}

/** Default configuration and chat controls share the native model catalog and capability contract. */
internal fun ClaudeChatBackend.observeDefaultChatOptionsImpl(config: ClaudeConfigManager): Flow<List<AgentControl>> =
    combine(config.settings, modelInfos, outputStyles) { settings, models, styles ->
        defaultChatOptions(settings, models, styles)
    }.distinctUntilChanged()

internal fun ClaudeChatBackend.defaultChatOptions(settings: JsonObject?, models: List<ClaudeModelInfo>, styles: List<String>): List<AgentControl> {
    settings ?: return emptyList()
    fun str(key: String) = (settings[key] as? JsonPrimitive)?.contentOrNull
    val model = (settings["model"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?.takeIf { it.isNotBlank() } ?: "default"
    val defaultLabel = effortLabel(null)
    val selectableModels = models.filterNot { it.disabled }
    val modelInfo = selectableModels.firstOrNull { it.value == model }
        ?: selectableModels.singleOrNull { it.resolvedModel == model }
    val levels = modelInfo?.supportedEffortLevels.orEmpty().filterNot { it == CLAUDE_SESSION_MAX_EFFORT }
    val effort = claudeConfiguredEffort(settings, modelInfo, model)?.takeIf { it in levels } ?: "default"
    val thinking = (settings["alwaysThinkingEnabled"] as? JsonPrimitive)?.takeUnless { it.isString }?.contentOrNull?.toBooleanStrictOrNull()
    return buildList {
        add(AgentControl("model", application.getString(R.string.claude_settings_screen_default_model), model,
            claudeDefaultModelChoices(selectableModels, model, defaultLabel),
            category = "model", scope = AgentControlScope.GLOBAL))
        if (levels.isNotEmpty()) add(AgentControl("effortLevel", application.getString(R.string.claude_settings_screen_default_effort), effort,
            (listOf(AgentControlChoice("default", defaultLabel)) + levels.map { AgentControlChoice(it, effortLabel(it)) }).distinctBy { it.id },
            category = "thought_level", scope = AgentControlScope.GLOBAL))
        if (thinking != null) add(AgentControl("alwaysThinkingEnabled", application.getString(R.string.claude_chat_controls_thinking),
            thinking.toString(), listOf(AgentControlChoice("true", "开启"), AgentControlChoice("false", "关闭")),
            category = "thought_level", scope = AgentControlScope.GLOBAL, type = AgentControlType.TOGGLE,
            description = application.getString(R.string.claude_settings_screen_reason_before_answering)))
        if (styles.isNotEmpty()) add(AgentControl("outputStyle", application.getString(R.string.claude_settings_screen_output_style),
            str("outputStyle") ?: "default", styles.distinct().map { AgentControlChoice(it, it) },
            scope = AgentControlScope.GLOBAL, description = application.getString(R.string.claude_settings_screen_how_claude_writes_its_replies)))
    }
}

/** A pinned native ID remains distinct from a selectable alias or the floating default. */
internal fun claudeDefaultModelChoices(
    selectable: List<ClaudeModelInfo>, configured: String, defaultLabel: String,
): List<AgentControlChoice> {
    val choices = (selectable.map { AgentControlChoice(it.value, it.presentationName(), it.description) } +
        AgentControlChoice("default", defaultLabel)).distinctBy { it.id }
    return if (choices.any { it.id == configured }) choices
    else choices + AgentControlChoice(configured, configured)
}

internal fun ClaudeChatBackend.selectDefaultChatOptionImpl(config: ClaudeConfigManager, id: String, choice: String) {
    val control = defaultChatOptions(config.settings.value, modelInfos.value, outputStyles.value)
        .firstOrNull { it.id == id } ?: return
    if ((id == "model" && choice == control.selectedId) || control.choices.none { it.id == choice }) return
    val value = when {
        control.type == AgentControlType.TOGGLE -> JsonPrimitive(choice.toBooleanStrict())
        choice == "default" -> null
        else -> JsonPrimitive(choice)
    }
    if (id == "effortLevel") {
        val settings = config.settings.value ?: return
        val model = (settings["model"] as? JsonPrimitive)?.contentOrNull ?: "default"
        val info = modelInfos.value.firstOrNull { it.value == model }
            ?: modelInfos.value.singleOrNull { it.resolvedModel == model }
        config.saveSettings(claudeWriteConfiguredEffort(settings, info, model, value))
    } else config.setValue(id, value)
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun ClaudeChatBackend.observeChatOptionsImpl(modelId: String): Flow<List<AgentControl>> {
    val custom = providerOf(modelId).isNotEmpty()
    val modelInfo = modelInfos.map { models -> models.chatModelInfo(modelId) }
        .distinctUntilChanged()
    val reasoning = combine(modelInfo, effort, appliedEffort, thinkingEnabled) { info, selected, applied, thinking ->
        val levels = info?.supportedEffortLevels.orEmpty()
        when {
            levels.isNotEmpty() -> AgentControl("reasoning", "推理", selected ?: "default",
                (listOf<String?>(null) + levels).map { level ->
                    AgentControlChoice(level ?: "default", effortLabel(level) +
                        if (level == null && applied != null) " (${effortLabel(applied)})" else "")
                }, category = "thought_level")
            info != null && !custom && info.supportsThinkingOff != false -> AgentControl("thinking",
                application.getString(R.string.claude_chat_controls_thinking), thinking.toString(),
                listOf(AgentControlChoice("true", application.getString(R.string.agclio_composer_on)),
                    AgentControlChoice("false", application.getString(R.string.agclio_ui_off))), category = "thought_level",
                type = AgentControlType.TOGGLE)
            else -> null
        }
    }
    val hostGeneration = LocalServerManager.rustHostStatus.map { LocalServerManager.rustHostConnection().generation }
        .distinctUntilChanged()
    val focusedId = currentConversation.map { it?.id }.distinctUntilChanged()
    val controls = combine(modelInfo, permissionMode, hostGeneration, focusedId, composerPlanPermissions) {
        info, mode, generation, conversationId, restore ->
        conversationId?.let { owner ->
            val execution = if (mode == "plan") {
                restore[owner] ?: defaultExecutionPermission()
            } else mode
            Triple(info, mode, execution).takeIf { generation != null && mode.isNotBlank() }
        }
    }.flatMapLatest { state ->
        flow {
            emit(emptyList<AgentControl>())
            val (info, mode, execution) = state ?: return@flow
            if (info == null && !custom) return@flow
            val catalog = try {
                RustPermissionManager.catalog(source = "claude", claudeContext = org.json.JSONObject()
                    .put("currentMode", execution).put("customProvider", custom)
                    .put("supportsAutoMode", info?.supportsAutoMode == true))
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) { null } ?: return@flow
            val shortcuts = catalog.shortcuts.filterNot { it.id == "plan" }
            val activeNonShortcut = catalog.options.firstOrNull { option ->
                option.selected && option.id != "plan" && shortcuts.none { it.id == option.id }
            }
            emit(buildList {
                if (catalog.shortcuts.any { it.id == "plan" }) {
                    add(AgentControl("mode", application.getString(R.string.agent_control_mode),
                        if (mode == "plan") "plan" else "execute",
                        listOf(
                            AgentControlChoice("execute", application.getString(R.string.codex_control_execute)),
                            AgentControlChoice("plan", application.getString(R.string.quick_permission_plan)),
                        ), category = "mode"))
                }
                val displayed = (shortcuts + listOfNotNull(activeNonShortcut)).map {
                    AgentControlChoice(it.id, it.id, permissionKind = it.kind)
                }
                if (displayed.isNotEmpty()) {
                    add(AgentControl("permission", application.getString(if (mode == "plan")
                        R.string.composer_claude_execution_permission else R.string.agent_control_permissions),
                        shortcuts.firstOrNull { it.selected }?.id ?: activeNonShortcut?.id,
                        displayed, category = "permission", confirmedWrite = true))
                }
            })
        }
    }
    val nativeFlags = combine(modelInfo, sessionFlags) { info, flags ->
        buildList {
            if (info?.supportsFastMode == true && flags.fast != null) {
                add(AgentControl("speed", "Fast", (flags.fast != "off").toString(),
                    listOf(AgentControlChoice("false", "关闭"), AgentControlChoice("true", "开启")),
                    category = "speed", type = AgentControlType.TOGGLE,
                    description = listOfNotNull(
                        "快速模式可能增加费用。",
                        "当前冷却中".takeIf { flags.fast == "cooldown" },
                        flags.fastDisabledReason?.takeUnless { it in setOf("sdk_opt_in_required", "pending") }
                    ).joinToString(" · ")))
            }
            if (flags.ultracodeAvailable == true && flags.ultracodeRequested != null) {
                add(AgentControl("ultracode", "Ultracode", flags.ultracodeRequested.toString(),
                    listOf(AgentControlChoice("false", "关闭"), AgentControlChoice("true", "开启")),
                    category = "model_config", type = AgentControlType.TOGGLE,
                    placement = AgentControlPlacement.QUICK,
                    description = "每次任务启用动态工作流"))
            }
        }
    }
    return combine(reasoning, controls, nativeFlags) { reasoningOption, modeAndPermission, flags ->
        listOfNotNull(reasoningOption) + modeAndPermission + flags
    }
}

internal fun ClaudeChatBackend.selectChatOptionImpl(conversationId: String?, modelId: String, optionId: String, choiceId: String) {
    val conv = store.currentConversation.value ?: return
    if (conv.id != conversationId || conv.agent != kind || conv.acpProvider != null || conv.paseo ||
        selectedModelId.value != modelId) return
    val info = modelInfos.value.chatModelInfo(modelId)
    when (optionId) {
        "reasoning" -> if (info?.supportedEffortLevels.orEmpty().isNotEmpty() &&
            (choiceId == "default" || choiceId in info?.supportedEffortLevels.orEmpty()))
            setEffort(choiceId.takeUnless { it == "default" })
        "thinking" -> if (info != null && info.supportedEffortLevels.isEmpty() && choiceId in setOf("true", "false"))
            setThinking(choiceId == "true")
        "mode" -> when (choiceId) {
            "plan" -> setComposerPlanMode(true)
            "execute" -> setComposerPlanMode(false)
        }
        "permission" -> if (choiceId != "plan") {
            setPermissionModeImpl(choiceId, expectedOwner = conv.id, deferDuringPlan = true)
        }
        "speed" -> if (info?.supportsFastMode == true && sessionFlags.value.fast != null &&
            choiceId in setOf("true", "false")) setSessionFlag("fastMode", choiceId == "true")
        "ultracode" -> if (sessionFlags.value.ultracodeAvailable == true &&
            sessionFlags.value.ultracodeRequested != null && choiceId in setOf("true", "false"))
            setSessionFlag("ultracode", choiceId == "true")
    }
}


/** Only live native settings are changed; the CLI's next report owns the displayed state. */
internal fun ClaudeChatBackend.setSessionFlag(key: String, enabled: Boolean) {
    val owner = store.currentConversation.value?.takeIf { it.agent == kind }?.id ?: return
    val model = _selectedModelId.value
    backendScope.launch(worker) {
        controlMutex.withLock {
            val connection = socket ?: return@withLock
            fun current() = processLive && attachedId == owner &&
                store.currentConversation.value?.id == owner && socket === connection && _selectedModelId.value == model
            if (!current()) return@withLock
            suspend fun apply(value: Boolean): Boolean {
                val reply = request(ClaudeControlRequestBody(subtype = "apply_flag_settings",
                    settings = buildJsonObject { put(key, JsonPrimitive(value)) }), timeoutMs = 15_000)
                if (!current()) return false
                if (reply?.subtype != "success") {
                    _controlMessages.tryEmit(reply?.error ?: "Claude Code 未确认配置变更")
                    return false
                }
                return true
            }
            // Match the upstream adapter: reset a stale Fast flag before opting in again.
            if (key == "fastMode" && enabled && !apply(false)) return@withLock
            if (apply(enabled)) syncApplied()
        }
    }
}

// ------------------------------------------------------------------ chat controls

internal fun ClaudeChatBackend.selectModelImpl(modelId: String) {
    val previous = _selectedModelId.value
    if (providerOf(modelId) != providerOf(previous)) {
        // the endpoint is fixed when the process starts: another provider means a new process
        val conv = store.currentConversation.value
        if (conv != null && (_messages.value.isNotEmpty() || isOnDisk(conv.id))) {
            _pendingProviderSwitch.value = ProviderSwitch(
                modelId = modelId,
                fromLabel = modelLabel(previous),
                toLabel = modelLabel(modelId),
                resendTokens = _contextUsage.value?.totalTokens?.takeIf { it > 0 } ?: _cacheInfo.value?.recacheTokens?.takeIf { it > 0 }
            )
            return
        }
        switchProvider(modelId)
        return
    }
    val sameProvider = providerOf(modelId)
    if (sameProvider.isNotEmpty()) {
        // context window, output limit and thinking budget are fixed when the process starts: a model of the same
        // provider with other limits needs a new process (the chat is resumed, nothing is lost)
        val p = _providers.value.find { it.id == sameProvider }
        if (p != null && p.limitsOf(rawModel(modelId)) != p.limitsOf(rawModel(previous))) {
            _controlMessages.tryEmit("${modelLabel(modelId)} 有不同的限制：聊天将重新启动以应用这些限制")
            switchProvider(modelId)
            return
        }
    }
    applyControl(
        // a provider's process knows its models by their own id
        live = ClaudeControlRequestBody(subtype = "set_model", model = rawModel(modelId)),
        spawn = BridgeConfigFrame(model = modelId),
        what = "模型",
        commit = {
            controlsTouched = true
            val previousEffort = _effort.value
            setSelectedModel(modelId)
            val info = _modelInfos.value.chatModelInfo(modelId)
            val levels = info?.supportedEffortLevels.orEmpty()
            if (!processLive) {
                val nextEffort = configuredEffort(modelId)
                _effort.value = nextEffort
                if (previousEffort != null && previousEffort != nextEffort && levels.isNotEmpty() && previousEffort !in levels) {
                    _controlMessages.tryEmit("当前模型不支持「$previousEffort」推理强度，已恢复为模型默认档位")
                }
            } else {
                if (previousEffort != null && levels.isNotEmpty() && previousEffort !in levels) {
                    setEffort(null)
                    _controlMessages.tryEmit("当前模型不支持「$previousEffort」推理强度，已恢复为模型默认档位")
                }
            }
            val supportsAuto = providerOf(modelId).isEmpty() && info?.supportsAutoMode == true
            if (_permissionMode.value == "auto" && info != null && !supportsAuto) {
                setPermissionModeImpl("default")
                _controlMessages.tryEmit("当前模型不支持自动权限模式，已切换为「手动确认」")
            }
        },
        // the bridge remembers the chat's model for its next start (a reopened chat stays on the provider)
        configureLive = true
    )
}

/** The user confirmed moving this chat to [ProviderSwitch.modelId]'s provider. */
internal fun ClaudeChatBackend.confirmProviderSwitchImpl() {
    val sw = _pendingProviderSwitch.value ?: return
    _pendingProviderSwitch.value = null
    switchProvider(sw.modelId)
}

internal fun ClaudeChatBackend.cancelProviderSwitchImpl() {
    _pendingProviderSwitch.value = null
}

/** Opens a new chat (same folder) on the model of the pending switch instead of moving this one. */
internal fun ClaudeChatBackend.startNewChatWithPendingModelImpl() {
    val sw = _pendingProviderSwitch.value ?: return
    _pendingProviderSwitch.value = null
    val workspace = store.currentConversation.value?.workspaceUri
    startNewChat()
    if (!workspace.isNullOrBlank()) store.currentConversation.value?.let { store.currentConversation.value = it.copy(workspaceUri = workspace) }
    switchProvider(sw.modelId)
}

/**
 * Moves the chat to [modelId] of another provider: the process is stopped and the next prompt starts a new one
 * there, resuming the chat from its transcript. A running reply finishes first.
 */
internal fun ClaudeChatBackend.switchProvider(modelId: String) {
    controlsTouched = true
    val previousEffort = _effort.value
    setSelectedModel(modelId)
    if (providerOf(modelId).isNotEmpty()) {
        _effort.value = null
        if (previousEffort != null) {
            _controlMessages.tryEmit("自定义提供商不支持推理强度档位，已恢复为默认")
        }
        if (_permissionMode.value == "auto") {
            modeTouched = true
            _permissionMode.value = "default"
            _controlMessages.tryEmit("自定义提供商不支持自动权限模式，已切换为「手动确认」")
        }
    }
    if (_isTurnActive.value) {
        queuedRestart = modelId
        _controlMessages.tryEmit("本条回复后切换到 ${modelLabel(modelId)}")
        return
    }
    restartOn(modelId)
}

internal fun ClaudeChatBackend.restartOn(modelId: String) {
    backendScope.launch(worker) {
        if (socket == null && !processLive) return@launch // not connected: the next connect sends the new model
        val id = attachedId
        if (id != null && client.ownsRustChat(id)) {
            client.restartSession(id).onFailure { _controlMessages.tryEmit("Claude 重启失败：${it.message}") }
            return@launch
        }
        send(ClaudeJson.encodeToString(BridgeConfigFrame(type = "bridge_restart", model = modelId, effort = _effort.value ?: "default")))
    }
}

internal fun ClaudeChatBackend.setSelectedModel(modelId: String) {
    _selectedModelId.value = modelId
    val conv = store.currentConversation.value
    if (conv != null && conv.agent == AgentKind.CLAUDE) store.currentConversation.value = conv.copy(modelId = modelId)
}

/** level: low | medium | high | xhigh | max, or null for the model default. */
internal fun ClaudeChatBackend.setEffortImpl(level: String?) {
    val owner = store.currentConversation.value?.id ?: return
    val modelId = _selectedModelId.value
    backendScope.launch(worker) {
        controlMutex.withLock {
            if (store.currentConversation.value?.id != owner || attachedId != owner ||
                _selectedModelId.value != modelId) return@withLock
            val supported = _modelInfos.value.chatModelInfo(modelId)?.supportedEffortLevels.orEmpty()
            if (level != null && supported.isNotEmpty() && level !in supported) {
                _controlMessages.tryEmit("当前模型不支持「${effortName(level)}」推理强度")
                return@withLock
            }
            val resolved = RustPermissionManager.claudeEffortControl(application, level).getOrElse { err ->
                _controlMessages.tryEmit(err.message ?: "无效的推理强度")
                return@withLock
            }
            if (store.currentConversation.value?.id != owner || attachedId != owner ||
                _selectedModelId.value != modelId) return@withLock
            applyLockedControl(
                owner = owner,
                live = ClaudeControlRequestBody(
                    subtype = "apply_flag_settings",
                    settings = buildJsonObject {
                        put("effortLevel", resolved.effort?.let { JsonPrimitive(it) } ?: kotlinx.serialization.json.JsonNull)
                        if (sessionFlags.value.ultracodeRequested == true) put("ultracode", JsonPrimitive(true))
                    },
                ),
                spawn = BridgeConfigFrame(effort = resolved.spawnEffort),
                what = "推理强度",
                commit = { controlsTouched = true; _effort.value = resolved.effort },
            )
        }
    }
}

internal fun ClaudeChatBackend.setThinkingImpl(enabled: Boolean) {
    val binding = thinkingControlBinding() ?: return
    val request = AgentControlRequest(binding, "thinking", enabled.toString(), AgentControlCategory.REASONING)
    val owner = binding.conversationId ?: return
    val modelId = binding.modelId
    backendScope.launch(worker) {
        val providerId = providerOf(modelId)
        val customProvider = providerId.isNotEmpty()
        val customBudget = if (customProvider) {
            _providers.value.find { it.id == providerId }?.limitsOf(rawModel(modelId))?.thinkingBudget ?: 0
        } else 0
        val resolved = RustPermissionManager.claudeThinkingControl(
            application, request.choiceId.toBooleanStrict(), customProvider, customBudget
        ).getOrElse { err ->
            if (thinkingControlBinding() == request.binding)
                _controlMessages.tryEmit(err.message ?: "无法设置思考模式")
            return@launch
        }
        controlMutex.withLock {
            applyLockedControl(
                owner = owner,
                live = if (!resolved.sendLive) null else ClaudeControlRequestBody(
                    subtype = "set_max_thinking_tokens",
                    max_thinking_tokens = resolved.maxThinkingTokens,
                    thinking_display = resolved.thinkingDisplay
                ),
                spawn = BridgeConfigFrame(thinking = resolved.spawnThinking),
                what = "思考",
                commit = { controlsTouched = true; _thinkingEnabled.value = resolved.enabled },
                ownsRequest = { thinkingControlBinding() == request.binding },
            )
        }
    }
}

private fun ClaudeChatBackend.defaultExecutionPermission(): String =
    defaultPermissionMode.takeIf { it.isNotBlank() && it != "plan" } ?: "default"

internal fun ClaudeChatBackend.executionPermission(owner: String): String =
    composerPlanPermissions.value[owner] ?: defaultExecutionPermission()

internal fun ClaudeChatBackend.selectConfirmedPermission(
    request: AgentControlRequest, onComplete: (AgentControlWriteState) -> Unit,
) {
    if (request.optionId != "permission" || request.choiceId == "plan" || thinkingControlBinding() != request.binding) {
        onComplete(AgentControlWriteState.Rejected())
        return
    }
    setPermissionModeImpl(request.choiceId, expectedOwner = request.binding.conversationId, deferDuringPlan = true,
        expected = request, onComplete = onComplete)
}

/** A null target exits Plan and restores this chat's execution permission. */
internal fun ClaudeChatBackend.setPermissionModeImpl(
    mode: String?,
    expectedOwner: String? = null,
    deferDuringPlan: Boolean = false,
    expected: AgentControlRequest? = null,
    onComplete: (AgentControlWriteState) -> Unit = {},
) {
    val binding = expected?.binding ?: thinkingControlBinding()
    val owner = binding?.conversationId
    if (owner == null || (expectedOwner != null && owner != expectedOwner)) {
        onComplete(AgentControlWriteState.Rejected())
        return
    }
    fun ownsRequest() = thinkingControlBinding() == binding
    backendScope.launch(worker) {
        val outcome = controlMutex.withLock {
            if (!ownsRequest()) return@withLock AgentControlWriteState.Rejected()
            val current = _permissionMode.value
            val requested = mode ?: if (current == "plan") executionPermission(owner)
                else return@withLock AgentControlWriteState.Rejected()
            if (requested == current && expected == null) return@withLock AgentControlWriteState.Accepted
            val selected = binding.modelId
            val customProvider = providerOf(selected).isNotEmpty()
            val supportsAuto = _modelInfos.value.chatModelInfo(selected)?.supportsAutoMode == true
            val validatedMode = RustPermissionManager.claudePermissionParams(
                application, requested, customProvider, supportsAuto
            ).getOrElse { err ->
                _controlMessages.tryEmit(err.message ?: "当前模型不支持该权限模式")
                return@withLock AgentControlWriteState.Rejected(err.message)
            }
            if (!ownsRequest()) return@withLock AgentControlWriteState.Rejected()
            if (deferDuringPlan && _permissionMode.value == "plan") {
                composerPlanPermissions.update { it + (owner to validatedMode) }
                return@withLock AgentControlWriteState.PreparedForNextTurn
            }
            applyLockedControl(
                owner = owner,
                live = ClaudeControlRequestBody(subtype = "set_permission_mode", mode = validatedMode),
                spawn = BridgeConfigFrame(permission_mode = validatedMode),
                what = "模式",
                commit = {
                    val previous = _permissionMode.value
                    if (validatedMode == "plan" && previous.isNotBlank() && previous != "plan") {
                        composerPlanPermissions.update { it + (owner to previous) }
                    } else if (validatedMode != "plan") {
                        composerPlanPermissions.update { it - owner }
                    }
                    modeTouched = true
                    _permissionMode.value = validatedMode
                },
                ownsRequest = ::ownsRequest,
                permissionWrite = true,
            )
        }
        onComplete(outcome)
    }
}

/** An active CLI confirms the requested change before the controls publish it. */
internal fun ClaudeChatBackend.applyControl(
    live: ClaudeControlRequestBody?,
    spawn: BridgeConfigFrame,
    what: String,
    commit: () -> Unit,
    configureLive: Boolean = false
) {
    val owner = store.currentConversation.value?.takeIf { it.agent == AgentKind.CLAUDE }?.id ?: return
    backendScope.launch(worker) {
        controlMutex.withLock {
            if (store.currentConversation.value?.id != owner || attachedId != owner) return@withLock
            applyLockedControl(owner, live, spawn, what, commit, configureLive)
        }
    }
}

private suspend fun ClaudeChatBackend.applyLockedControl(
    owner: String,
    live: ClaudeControlRequestBody?,
    spawn: BridgeConfigFrame,
    what: String,
    commit: () -> Unit,
    configureLive: Boolean = false,
    ownsRequest: () -> Boolean = { true },
    permissionWrite: Boolean = false,
): AgentControlWriteState {
    if (attachedId != owner || store.currentConversation.value?.id != owner || !ownsRequest())
        return AgentControlWriteState.Rejected()
    val connection = socket
    val native = client.ownsRustChat(owner)
    if (!processLive) {
        if (!native && connection != null) send(ClaudeJson.encodeToString(spawn))
        commit()
        return AgentControlWriteState.PreparedForNextTurn
    }
    if (connection == null || live == null) {
        _controlMessages.tryEmit("当前 Claude 进程无法实时应用${what}变更")
        return AgentControlWriteState.Unconfirmed
    }
    val reply = request(live, timeoutMs = 15_000, liveOnly = permissionWrite)
    if (attachedId != owner || store.currentConversation.value?.id != owner || socket !== connection || !ownsRequest())
        return AgentControlWriteState.Unconfirmed
    return when (reply?.subtype) {
        "success" -> {
            commit()
            if (configureLive && (!native || spawn.model?.startsWith("@") == true))
                send(ClaudeJson.encodeToString(spawn))
            if (!permissionWrite) syncApplied()
            AgentControlWriteState.Accepted
        }
        "error" -> {
            _controlMessages.tryEmit("Claude Code 未接受${what}变更：${reply.error ?: "未知响应"}")
            AgentControlWriteState.Rejected(reply.error)
        }
        else -> {
            _controlMessages.tryEmit("Claude Code 未确认${what}变更")
            if (!permissionWrite) syncApplied()
            AgentControlWriteState.Unconfirmed
        }
    }
}

/** Reads only server-reported applied model and effort. */
internal suspend fun ClaudeChatBackend.syncApplied() {
    val owner = attachedId ?: return
    val connection = socket ?: return
    if (!processLive || store.currentConversation.value?.id != owner) return
    val response = request(ClaudeControlRequestBody(subtype = "get_settings"), timeoutMs = 15_000)?.response ?: return
    if (attachedId != owner || store.currentConversation.value?.id != owner || socket !== connection) return
    val applied = runCatching { ClaudeJson.decodeFromJsonElement<ClaudeGetSettingsResult>(response) }.getOrNull()?.applied ?: return
    val flags = response["applied"] as? JsonObject
    fun flag(key: String) = (flags?.get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.contentOrNull?.toBooleanStrictOrNull()
    sessionFlags.value = sessionFlags.value.copy(
        ultracodeAvailable = flag("ultracodeAvailable"),
        ultracodeRequested = flag("ultracodeRequested")
    )
    applied.model?.let { selectResolvedModel(it) }
    _appliedEffort.value = applied.effort
    if ((response["applied"] as? JsonObject)?.containsKey("effort") == true) _effort.value = applied.effort
}

/**
 * Shows the model alias that runs [resolved] (a full id like `claude-opus-5-5`). The current choice is kept when
 * it already resolves to it (e.g. "default" → Opus 5.5).
 */
internal fun ClaudeChatBackend.selectResolvedModel(resolved: String) {
    val provider = providerOf(_selectedModelId.value)
    if (provider.isNotEmpty()) {
        // a provider's process reports the model's own id; a router (openrouter/free) reports the model it picked,
        // which is not one of the provider's models: the choice stays
        val known = _providers.value.find { it.id == provider }?.models?.any { it.id == resolved } == true
        if (known && rawModel(_selectedModelId.value) != resolved) setSelectedModel("@$provider/$resolved")
        return
    }
    val infos = _modelInfos.value
    val selected = _selectedModelId.value
    if (selected == resolved || infos.firstOrNull { it.value == selected }?.resolvedModel == resolved) return
    val match = infos.firstOrNull { it.value == resolved } ?: infos.resolvedCatalogModel(resolved)
    setSelectedModel(match?.value ?: resolved)
}

private fun List<ClaudeModelInfo>.resolvedCatalogModel(modelId: String): ClaudeModelInfo? {
    return firstOrNull { it.resolvedModel == modelId && it.value != "default" }
        ?: firstOrNull { it.resolvedModel == modelId }
}

/** Use native catalog metadata without rewriting a pinned model ID to its floating alias. */
private fun List<ClaudeModelInfo>.chatModelInfo(modelId: String): ClaudeModelInfo? {
    if (providerOf(modelId).isNotEmpty()) return null
    return (firstOrNull { it.value == modelId } ?: resolvedCatalogModel(modelId))?.takeUnless { it.disabled }
}

/** New chats start with the settings.json defaults (the Chat defaults page). */
internal fun ClaudeChatBackend.applyChatDefaults() {
    controlsTouched = false
    val d = chatDefaults
    _selectedModelId.value = d.model ?: "default"
    _effort.value = configuredEffort(_selectedModelId.value)
    _appliedEffort.value = null
    _thinkingEnabled.value = d.thinking
}

/** Reads the defaults for new chats from settings.json (and applies them to a new chat nothing was sent in). */
internal fun ClaudeChatBackend.loadChatDefaultsImpl() {
    backendScope.launch {
        client.settings().onSuccess { resp ->
            if (!resp.success) return@onSuccess
            val st = resp.settings
            fun str(key: String) = (st[key] as? JsonPrimitive)?.contentOrNull
            chatDefaults = ChatDefaults(
                model = str("model"),
                settings = st,
                thinking = str("alwaysThinkingEnabled")?.toBooleanStrictOrNull() ?: true
            )
            val cur = store.currentConversation.value
            if (!controlsTouched && cur != null && cur.agent == AgentKind.CLAUDE && !isOnDisk(cur.id) && _messages.value.isEmpty()) {
                applyChatDefaults()
            }
        }
    }
}

internal fun ClaudeChatBackend.configuredEffort(modelId: String): String? {
    if (providerOf(modelId).isNotEmpty()) return null
    val info = modelInfos.value.firstOrNull { it.value == modelId }
        ?: modelInfos.value.singleOrNull { it.resolvedModel == modelId }
    val value = claudeConfiguredEffort(chatDefaults.settings, info, modelId)
    return value?.takeIf { info == null || it in info.supportedEffortLevels }
}


// Claude accepts max for the active session, but not in either saved effort field.
private const val CLAUDE_SESSION_MAX_EFFORT = "max"

/** Native modelSettings takes precedence over the legacy top-level effortLevel. */
private fun canonicalClaudeModelSettingsKey(value: String): String =
    value.trim().lowercase().replace(Regex("-(\\d+m)$"), "[$1]")

private fun claudeEffortSettingsKeys(info: ClaudeModelInfo?, modelId: String): List<String> =
    listOfNotNull(info?.resolvedModel, info?.value, modelId).filter { it.isNotBlank() }.distinct()

internal fun claudeConfiguredEffort(settings: JsonObject, info: ClaudeModelInfo?, modelId: String): String? {
    fun JsonElement?.savedEffort() = (this as? JsonPrimitive)?.takeIf { it.isString && it.content != CLAUDE_SESSION_MAX_EFFORT }?.content
    val models = settings["modelSettings"] as? JsonObject
    for (key in claudeEffortSettingsKeys(info, modelId)) {
        (models?.get(key) as? JsonObject)?.get("effortLevel").savedEffort()?.let { return it }
        val canonical = canonicalClaudeModelSettingsKey(key)
        val entry = models?.entries?.firstOrNull { canonicalClaudeModelSettingsKey(it.key) == canonical }?.value as? JsonObject
        entry?.get("effortLevel").savedEffort()?.let { return it }
    }
    return settings["effortLevel"].savedEffort()
}

internal fun claudeWriteConfiguredEffort(settings: JsonObject, info: ClaudeModelInfo?, modelId: String, value: JsonElement?): JsonObject {
    val models = (settings["modelSettings"] as? JsonObject).orEmpty()
    val candidates = claudeEffortSettingsKeys(info, modelId)
    // Keep the native key spelling already in use. Prefer a resolved ID for a new entry.
    val existing = candidates.firstNotNullOfOrNull { id ->
        models.keys.firstOrNull { it == id }
            ?: models.keys.firstOrNull { canonicalClaudeModelSettingsKey(it) == canonicalClaudeModelSettingsKey(id) }
    }
    val key = existing ?: info?.resolvedModel?.takeIf { it.isNotBlank() && it != "default" }
    if (key == null) return JsonObject(if (value == null) settings - "effortLevel" else settings + ("effortLevel" to value))
    val entry = (models[key] as? JsonObject).orEmpty()
    val updated = if (value == null) entry - "effortLevel" else entry + ("effortLevel" to value)
    val next = if (updated.isEmpty()) models - key else models + (key to JsonObject(updated))
    return JsonObject(if (next.isEmpty()) settings - "modelSettings" else settings + ("modelSettings" to JsonObject(next)))
}
