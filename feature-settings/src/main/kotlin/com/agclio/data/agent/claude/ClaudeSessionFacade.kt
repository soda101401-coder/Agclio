package com.agclio.data.agent.claude

import com.agclio.data.agent.AgentChatOptionsBackend
import com.agclio.data.agent.AgentMessageActionsBackend
import com.agclio.data.agent.AgentControl
import com.agclio.data.agent.AgentControlBinding
import com.agclio.data.agent.AgentControlChoice
import com.agclio.data.agent.AgentControlRequest
import com.agclio.data.agent.AgentControlWriteState
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.session.toAgentControl
import com.agclio.data.remote.SlashCommandItem
import com.agclio.data.remote.dto.AskQuestionResponseItemDto
import com.agclio.data.session.ConfigOption
import com.agclio.data.session.RustAgentChatBackend
import com.agclio.domain.model.AiModel
import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.Conversation
import com.agclio.domain.model.ToolCall
import android.app.Application
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put

/**
 * Thin UI/settings facade replacing deleted legacy `ClaudeChatBackend`.
 * Session lifecycle and streaming are owned by Rust `session-runtime-v2` via [rustBackend];
 * custom provider management and CLI metadata stay wired to [client].
 */
class ClaudeSessionFacade(
    private val application: Application,
    private val scope: CoroutineScope,
    val prefs: ClaudePreferences,
    val rustBackend: RustAgentChatBackend,
    val client: ClaudeBridgeClient = ClaudeBridgeClient(context = application),
) : AgentChatOptionsBackend, AgentMessageActionsBackend {
    companion object {
        private const val TAG = "ClaudeSessionFacade"
        fun providerOf(modelId: String): String =
            if (modelId.startsWith("@")) modelId.drop(1).substringBefore('/') else ""
        fun rawModel(modelId: String): String =
            if (modelId.startsWith("@")) modelId.substringAfter('/') else modelId
    }

    val conversations: StateFlow<List<Conversation>> = rustBackend.conversations
    val currentConversation: StateFlow<Conversation?> = rustBackend.currentConversation
    val availableModels: StateFlow<List<AiModel>> = rustBackend.availableModels
    val selectedModelId: StateFlow<String> = rustBackend.selectedModelId
    val isCurrentChatActivelyRunning: StateFlow<Boolean> = rustBackend.isStreaming

    private val _modelInfos = MutableStateFlow<List<ClaudeModelInfo>>(emptyList())
    val modelInfos: StateFlow<List<ClaudeModelInfo>> = _modelInfos.asStateFlow()
    private val modelInfoOrigin = MutableStateFlow<String?>(null)

    private val _modelsError = MutableStateFlow<String?>(null)
    val modelsError: StateFlow<String?> = _modelsError.asStateFlow()

    private val _isRefreshingModels = MutableStateFlow(false)
    val isRefreshingModels: StateFlow<Boolean> = _isRefreshingModels.asStateFlow()

    private fun stagedDraftChoice(
        selection: RustAgentChatBackend.DraftControlSelection?,
        conversationId: String?,
        optionId: String,
    ): String? = selection?.takeIf { it.owner.conversationId == conversationId }?.choices?.get(optionId)?.id

    val permissionMode: StateFlow<String> = combine(
        currentConversation, rustBackend.configOptions, rustBackend.draftControlSelection,
    ) { conversation, options, draft ->
        if (conversation?.id?.let(rustBackend::isDraft) == true) {
            stagedDraftChoice(draft, conversation.id, "permission_mode").orEmpty()
        } else {
            (options.firstOrNull { it.id == "permission_mode" }?.value as? JsonPrimitive)?.contentOrNull.orEmpty()
        }
    }.stateIn(scope, SharingStarted.WhileSubscribed(5_000), "")

    private val _slashCommands = MutableStateFlow<List<SlashCommandItem>>(emptyList())
    val slashCommands: StateFlow<List<SlashCommandItem>> = _slashCommands.asStateFlow()

    private val _providers = MutableStateFlow<List<ClaudeProvider>>(emptyList())
    val providers: StateFlow<List<ClaudeProvider>> = _providers.asStateFlow()

    private val _settingsEndpoint = MutableStateFlow<String?>(null)
    val settingsEndpoint: StateFlow<String?> = _settingsEndpoint.asStateFlow()

    private val _settingsConflicts = MutableStateFlow<List<String>>(emptyList())
    val settingsConflicts: StateFlow<List<String>> = _settingsConflicts.asStateFlow()

    val pendingPermissions: StateFlow<List<ClaudePendingPermission>> = combine(
        currentConversation, rustBackend.pendingApprovals,
    ) { conversation, approvals ->
        val id = conversation?.id ?: return@combine emptyList()
        val owner = rustBackend.claudeInteractionOwner(id) ?: return@combine emptyList()
        approvals.mapNotNull { approval ->
            ClaudePendingPermission.fromNative(id, approval, owner)
                ?.takeIf { rustBackend.ownsPendingApproval(id, approval) }
        }
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    val queuedMessages = rustBackend.queuedMessages

    private val _controlMessages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val controlMessages: SharedFlow<String> = _controlMessages.asSharedFlow()

    fun start() {
        refreshInfo(force = false)
        scope.launch { refreshProviders() }
    }

    fun retryConnections() = rustBackend.retryConnections()
    fun onAppForegrounded() {
        rustBackend.onAppForegrounded()
    }
    override fun observeChatOptions(modelId: String): Flow<List<AgentControl>> = combine(
        currentConversation, rustBackend.configOptions, rustBackend.draftControlSelection, modelInfos,
    ) { conversation, options, draft, models ->
        if (conversation?.id?.let(rustBackend::isDraft) == true) draftOptions(modelId, draft, conversation.id, models)
        else options.map { it.toAgentControl().copy(confirmedWrite = true) }
            .filterNot { it.id == "model" || it.id == "output_style" }
    }

    private fun draftOptions(
        modelId: String,
        selection: RustAgentChatBackend.DraftControlSelection?,
        conversationId: String,
        models: List<ClaudeModelInfo>,
    ): List<AgentControl> =
        buildList {
            add(AgentControl("permission_mode", "Permission Mode",
                stagedDraftChoice(selection, conversationId, "permission_mode") ?: "default",
                listOf(AgentControlChoice("default", "Default"), AgentControlChoice("plan", "Plan")), category = "permission"))
            val efforts = models.firstOrNull { it.value == modelId || it.resolvedModel == modelId }
                ?.supportedEffortLevels.orEmpty().filter { it.isNotBlank() && it != "default" }.distinct()
            if (efforts.isNotEmpty()) add(AgentControl("effort", "Effort",
                stagedDraftChoice(selection, conversationId, "effort") ?: "default",
                listOf(AgentControlChoice("default", "Default")) + efforts.map { AgentControlChoice(it, it) }, category = "thought_level"))
        }

    private fun stageClaudeDraftOption(
        conversationId: String,
        modelId: String,
        option: AgentControl,
        choiceId: String,
    ) {
        val owner = rustBackend.draftControlOwner(conversationId) ?: return
        val wireOption = ConfigOption(
            id = option.id,
            category = option.category ?: return,
            label = option.label,
            value = JsonPrimitive(option.selectedId ?: "default"),
            choices = option.choices.map { JsonPrimitive(it.id) },
        )
        rustBackend.stageDraftControl(owner, wireOption, choiceId, modelId)
    }

    override fun confirmedChatOptionsScope(): Any? = rustBackend.claudeInteractionOwner(currentConversation.value?.id)
    override fun controlBinding(conversationId: String?, modelId: String, option: AgentControl): AgentControlBinding? {
        val conversation = currentConversation.value?.takeIf { it.id == conversationId } ?: return null
        if (selectedModelId.value != modelId) return null
        if (rustBackend.isDraft(conversation.id)) {
            if (draftOptions(modelId, rustBackend.draftControlSelection.value, conversation.id, modelInfos.value).none { it.id == option.id }) return null
            return AgentControlBinding(conversation.id, option.scope, conversationId,
                conversation.sessionId, conversation.workspaceUri, modelId)
        }
        val owner = rustBackend.claudeInteractionOwner(conversationId) ?: return null
        if (rustBackend.configOptions.value.none { it.id == option.id }) return null
        return AgentControlBinding(owner, option.scope, conversationId, conversation.sessionId, conversation.workspaceUri, modelId)
    }

    override fun selectChatOption(conversationId: String?, modelId: String, optionId: String, choiceId: String) {
        if (conversationId != null && rustBackend.isDraft(conversationId) &&
            currentConversation.value?.id == conversationId && selectedModelId.value == modelId
        ) {
            val option = draftOptions(modelId, rustBackend.draftControlSelection.value, conversationId, modelInfos.value)
                .firstOrNull { it.id == optionId } ?: return
            if (option.choices.none { it.id == choiceId }) return
            stageClaudeDraftOption(conversationId, modelId, option, choiceId)
            return
        }
        val option = rustBackend.configOptions.value.firstOrNull { it.id == optionId }?.toAgentControl() ?: return
        val binding = controlBinding(conversationId, modelId, option) ?: return
        selectConfirmedChatOption(AgentControlRequest(binding, optionId, choiceId, option.semantic)) { result ->
            if (result is AgentControlWriteState.Rejected) result.reason?.let(_controlMessages::tryEmit)
        }
    }

    override fun selectConfirmedChatOption(request: AgentControlRequest, onComplete: (AgentControlWriteState) -> Unit) {
        val option = rustBackend.configOptions.value.firstOrNull { it.id == request.optionId }?.toAgentControl()
        val binding = request.binding
        if (option == null || option.choices.none { it.id == request.choiceId } ||
            controlBinding(binding.conversationId, binding.modelId, option) != binding
        ) {
            onComplete(AgentControlWriteState.Rejected())
            return
        }
        rustBackend.configureClaude(binding.owner, binding.conversationId, buildJsonObject {
            put("configId", request.optionId)
            put("value", request.choiceId)
        }) { result ->
            onComplete(result.fold({ AgentControlWriteState.AwaitingNative }, { AgentControlWriteState.Rejected(it.message) }))
        }
    }

    fun observeDefaultChatOptions(config: ClaudeConfigManager, account: ClaudeAccountManager): Flow<List<AgentControl>> =
        combine(config.chatDefaults, modelInfos, account.status, modelInfoOrigin) { _, models, _, origin ->
            if (origin != client.settingsScope()) emptyList()
            else projectClaudeChatDefaults(config.currentChatDefaults(), models, account.currentSettingsCliVersion())
        }

    fun selectDefaultChatOption(config: ClaudeConfigManager, account: ClaudeAccountManager, rendered: List<AgentControl>,
        id: String, choice: String) {
        val defaults = config.currentChatDefaults() ?: return
        if (modelInfoOrigin.value != client.settingsScope()) return
        val models = modelInfos.value
        val current = projectClaudeChatDefaults(defaults, models, account.currentSettingsCliVersion())
        if (rendered != current || current.firstOrNull { it.id == id }?.choices?.any { it.id == choice } != true) return
        val modelKey = when (id) {
            "model" -> null
            "effort" -> defaultEffortModel(defaults, models)?.first ?: return
            else -> return
        }
        val change = buildJsonObject {
            put("kind", id)
            if (modelKey != null) put("model", modelKey)
            put("value", if (choice == "default") JsonNull else JsonPrimitive(choice))
        }
        config.saveChatDefault(defaults, change)
    }
    fun refreshContextUsage() {
        val id = currentConversation.value?.id ?: return
        if (rustBackend.claudeInteractionOwner(id) != null) rustBackend.dispatchNativeAction(id, "context_usage")
    }
    fun selectModel(modelId: String) = rustBackend.selectModel(modelId)

    fun setComposerPlanMode(planning: Boolean) {
        val id = currentConversation.value?.id ?: return
        if (rustBackend.isDraft(id)) {
            val modelId = selectedModelId.value
            val option = draftOptions(modelId, rustBackend.draftControlSelection.value, id, modelInfos.value)
                .firstOrNull { it.id == "permission_mode" } ?: return
            stageClaudeDraftOption(id, modelId, option, if (planning) "plan" else "default")
            return
        }
        val owner = rustBackend.claudeInteractionOwner(id) ?: return
        rustBackend.configureClaude(owner, id, buildJsonObject { put("planEnabled", planning) }) { result ->
            result.onFailure { it.message?.let(_controlMessages::tryEmit) }
        }
    }

    fun canChangeWorkspace(): Boolean = currentConversation.value?.id?.let(rustBackend::isDraft) == true

    fun setWorkspaceOfNewChat(path: String) {
        currentConversation.value?.id?.let { rustBackend.selectDraftWorkspace(it, path) }
    }

    fun nativeRuntimeId(id: String): String? =
        if (AuthPreferences.isRemoteEndpoint()) null
        else rustBackend.sessionRuntimeId(id)
    fun requiresNativeAccount(id: String): Boolean = !rustBackend.isDraft(id)

    fun quotaSessionOwner(id: String): Any? = rustBackend.claudeInteractionOwner(id)?.let {
        it to rustBackend.currentClaudeOwnerSignal()
    }

    suspend fun refreshSessions() {
        rustBackend.refreshSessions()
    }

    suspend fun loadMessages(conversationId: String): List<ChatMessage> = rustBackend.readClaudeMessages(conversationId)

    fun refreshInfoForChat() = refreshInfo(force = false)

    fun refreshInfo(force: Boolean = true) {
        val origin = client.settingsScope()
        scope.launch {
            if (origin != client.settingsScope()) return@launch
            _isRefreshingModels.value = true
            try {
                client.info(refresh = force)
                    .onSuccess { resp ->
                        if (origin != client.settingsScope()) return@onSuccess
                        val info = resp.info
                        if (resp.success && info != null) {
                            _modelInfos.value = info.models
                            modelInfoOrigin.value = origin
                            _modelsError.value = null
                            _slashCommands.value = info.commands.map {
                                SlashCommandItem(name = it.name, command = "/${it.name.removePrefix("/")}", description = it.description, type = "claude", argumentHint = it.argumentHint)
                            }
                        } else if (!resp.success) {
                            _modelsError.value = resp.error
                        }
                    }
                    .onFailure { _modelsError.value = it.message }
            } finally {
                _isRefreshingModels.value = false
            }
        }
    }

    fun modelLabel(modelId: String): String {
        val provider = providerOf(modelId)
        val model = availableModels.value.find { it.id == modelId }
        if (provider.isEmpty()) return "Claude " + (model?.displayName ?: modelId)
        val providerName = _providers.value.find { it.id == provider }?.name ?: provider
        return (model?.displayName ?: rawModel(modelId)) + " · " + providerName
    }

    suspend fun refreshProviders() {
        client.providers()
            .onSuccess { resp ->
                if (!resp.success) return@onSuccess
                _providers.value = resp.providers
                _settingsEndpoint.value = resp.settings_endpoint?.takeIf { it.isNotBlank() }
                _settingsConflicts.value = resp.settings_conflicts
            }
            .onFailure { Log.w(TAG, "providers failed: ${it.message}") }
    }

    fun saveProvider(provider: ClaudeProvider, onDone: (String?) -> Unit = {}) {
        scope.launch {
            val err = client.saveProvider(provider).fold(
                { if (it.success) null else it.error ?: "桥接服务拒绝了请求" },
                { it.message ?: "失败" },
            )
            if (err == null) refreshProviders()
            withContext(Dispatchers.Main) { onDone(err) }
        }
    }

    fun deleteProvider(id: String) {
        scope.launch {
            client.deleteProvider(id).onFailure { _controlMessages.tryEmit("无法移除此提供商：${it.message}") }
            refreshProviders()
        }
    }

    fun restartChat(id: String, onDone: (String) -> Unit) {
        scope.launch {
            client.restartSession(id).fold(
                { withContext(Dispatchers.Main) { onDone(if (it.success) "已重启会话" else it.error ?: "重启失败") } },
                { withContext(Dispatchers.Main) { onDone(it.message ?: "连不上桥接服务") } },
            )
        }
    }

    fun restartProviderChats(id: String, onDone: (restarted: Int, busy: Int, error: String?) -> Unit) {
        scope.launch {
            client.restartProviderSessions(id).fold(
                { onDone(it.restarted, it.busy, if (it.success) null else it.error ?: "本地服务拒绝了请求") },
                { onDone(0, 0, it.message ?: "连不上桥接服务") },
            )
        }
    }

    fun fetchFormModels(provider: ClaudeProvider, freeOnly: Boolean, onResult: (ClaudeFetchOutcome) -> Unit) {
        scope.launch {
            onResult(
                client.fetchFormModels(provider, freeOnly).fold(
                    {
                        if (it.success) ClaudeFetchOutcome(it.models, null, it.raw)
                        else ClaudeFetchOutcome(error = it.error ?: "提供商没有回答", raw = it.raw)
                    },
                    { ClaudeFetchOutcome(error = it.message ?: "连不上桥接服务") },
                ),
            )
        }
    }

    fun testProvider(provider: ClaudeProvider, model: String, onResult: (ClaudeProviderTestResult) -> Unit) {
        scope.launch {
            val res = client.testProvider(provider, model).fold(
                { it.result ?: ClaudeProviderTestResult(error = it.error ?: "桥接服务没有回应") },
                { ClaudeProviderTestResult(error = it.message ?: "连不上桥接服务") },
            )
            onResult(res)
        }
    }

    fun importSettingsProvider(onDone: (String?) -> Unit = {}) {
        scope.launch {
            val err = client.importSettingsProvider().fold(
                { if (it.success) null else it.error ?: "桥接服务拒绝了请求" },
                { it.message ?: "失败" },
            )
            if (err == null) refreshProviders()
            withContext(Dispatchers.Main) { onDone(err) }
        }
    }

    private fun currentPermission(toolCall: ToolCall): ClaudePendingPermission? =
        pendingPermissions.value.singleOrNull { it.toolUseId == toolCall.id && it.conversationId == currentConversation.value?.id }

    private fun respond(pending: ClaudePendingPermission, result: JsonObject? = null, error: JsonObject? = null) {
        val native = pending.nativeRequest ?: return
        val id = pending.conversationId ?: return
        if (pending.nativeOwner == null || rustBackend.claudeInteractionOwner(id) !== pending.nativeOwner) return
        rustBackend.respondCurrentApproval(id, native, result, error) { _controlMessages.tryEmit(it) }
    }

    fun approveTool(toolCall: ToolCall) { currentPermission(toolCall)?.let { approveToolAlways(it, -1) } }

    fun approveToolAlways(pending: ClaudePendingPermission, suggestionIndex: Int) {
        if (pending.toolName == "ExitPlanMode" || pending.toolName == "AskUserQuestion") return
        if (suggestionIndex >= 0 && pending.suggestions?.getOrNull(suggestionIndex) !is JsonObject) return
        respond(pending, buildJsonObject {
            if (suggestionIndex >= 0) put("suggestionIndex", suggestionIndex) else put("decision", "allow")
        })
    }

    fun rejectTool(toolCall: ToolCall, reason: String? = null) { currentPermission(toolCall)?.let { rejectToolById(it, reason) } }

    fun rejectToolById(pending: ClaudePendingPermission, reason: String?, interrupt: Boolean = false) {
        respond(pending, error = buildJsonObject {
            reason?.takeIf { it.isNotBlank() }?.let { put("message", it) }
            if (interrupt) put("interrupt", true)
        })
    }

    fun approvePlan(pending: ClaudePendingPermission, nextMode: String) {
        if (pending.toolName == "ExitPlanMode") respond(pending, buildJsonObject { put("nextMode", nextMode) })
    }

    fun keepPlanning(pending: ClaudePendingPermission, feedback: String) {
        if (pending.toolName != "ExitPlanMode") return
        respond(pending, buildJsonObject {
            put("decision", "keep_planning")
            if (feedback.isNotBlank()) put("feedback", feedback)
        })
    }

    fun submitChoices(pending: ClaudePendingPermission, responses: List<AskQuestionResponseItemDto>) {
        if (pending.toolName == "AskUserQuestion") respond(pending, buildJsonObject {
            put("responses", Json.encodeToJsonElement(responses))
        })
    }

    fun submitChoices(toolCall: ToolCall, responses: List<AskQuestionResponseItemDto>, @Suppress("UNUSED_PARAMETER") summaryDisplay: String) {
        currentPermission(toolCall)?.let { submitChoices(it, responses) }
    }

    fun skipChoices(pending: ClaudePendingPermission) {
        if (pending.toolName == "AskUserQuestion") respond(pending, buildJsonObject { put("skip", true) })
    }

    fun skipChoices(toolCall: ToolCall) { currentPermission(toolCall)?.let(::skipChoices) }

    fun cancelChoices(pending: ClaudePendingPermission) {
        if (pending.toolName == "AskUserQuestion") rejectToolById(pending, "The user cancelled the question.", interrupt = true)
    }

    fun cancelChoices(toolCall: ToolCall) { currentPermission(toolCall)?.let(::cancelChoices) }

    override fun sendQueuedNow(conversation: Conversation, queuedMessageId: String) =
        sendQueuedNow(queuedMessageId)

    override fun deleteQueued(conversation: Conversation, queuedMessageId: String) =
        deleteQueued(queuedMessageId)

    fun sendQueuedNow(id: String) = queuedAction("send_queued_now", id)
    fun deleteQueued(id: String) = queuedAction("cancel_queued", id)

    private fun queuedAction(action: String, id: String) {
        val current = currentConversation.value?.id ?: return
        if (rustBackend.claudeInteractionOwner(current) == null || queuedMessages.value.none { it.id == id }) return
        rustBackend.dispatchNativeAction(current, action, buildJsonObject { put("messageUuid", id) })
    }

    fun appCommand(text: String): ClaudeAppCommand? {
        val trimmed = text.trim()
        if (!trimmed.startsWith("/")) return null
        val command = Regex("""^/([A-Za-z0-9_.:-]+)(?:\s+([\s\S]*))?$""").matchEntire(trimmed) ?: return null
        val name = command.groupValues[1].lowercase()
        val arg = command.groupValues[2].trim()
        return when (name) {
            "usage", "cost" -> ClaudeAppCommand.Usage
            "context" -> ClaudeAppCommand.Context
            "mcp" -> if (arg.isBlank()) ClaudeAppCommand.Mcp else null
            "config" -> if (arg.isBlank()) ClaudeAppCommand.Settings else null
            "permissions", "allowed-tools" -> if (arg.isBlank()) ClaudeAppCommand.Permissions else null
            "memory" -> if (arg.isBlank()) ClaudeAppCommand.Memory else null
            "plugin", "plugins" -> if (arg.isBlank()) ClaudeAppCommand.Plugins else null
            "skills" -> if (arg.isBlank()) ClaudeAppCommand.Skills else null
            "model" -> if (arg.isBlank()) ClaudeAppCommand.ModelPicker else null
            "clear", "new" -> if (arg.isBlank()) ClaudeAppCommand.NewChat else null
            "login" -> if (arg.isBlank()) ClaudeAppCommand.Account else null
            else -> null
        }
    }
}
