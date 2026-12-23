package ai.antigem.data.agent.claude

import ai.antigem.data.agent.AgentChatOptionsBackend
import ai.antigem.data.agent.AgentControl
import ai.antigem.data.remote.SlashCommandItem
import ai.antigem.data.remote.dto.AskQuestionResponseItemDto
import ai.antigem.data.session.AgclioV2ServicesClient
import ai.antigem.data.session.RustAgentChatBackend
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.QueuedMessage
import ai.antigem.domain.model.ToolCall
import android.app.Application
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Thin UI/settings facade replacing deleted legacy `ClaudeChatBackend`.
 * Session lifecycle and streaming are owned by Rust `session-runtime-v2` via [rustBackend];
 * custom provider management and CLI metadata stay wired to [client] and [v2Services].
 */
class ClaudeSessionFacade(
    private val application: Application,
    private val scope: CoroutineScope,
    val prefs: ClaudePreferences,
    val rustBackend: RustAgentChatBackend,
    val client: ClaudeBridgeClient = ClaudeBridgeClient(context = application),
    private val v2Services: AgclioV2ServicesClient = AgclioV2ServicesClient.forSharedBridge(),
) : AgentChatOptionsBackend {
    data class ProviderSwitch(
        val modelId: String,
        val fromLabel: String,
        val toLabel: String,
        val resendTokens: Long?,
    )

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

    private val _startupStatus = MutableStateFlow<String?>(null)
    val startupStatus: StateFlow<String?> = _startupStatus.asStateFlow()

    private val _modelInfos = MutableStateFlow<List<ClaudeModelInfo>>(emptyList())
    val modelInfos: StateFlow<List<ClaudeModelInfo>> = _modelInfos.asStateFlow()

    private val _modelsError = MutableStateFlow<String?>(null)
    val modelsError: StateFlow<String?> = _modelsError.asStateFlow()

    private val _isRefreshingModels = MutableStateFlow(false)
    val isRefreshingModels: StateFlow<Boolean> = _isRefreshingModels.asStateFlow()

    private val _activeModel = MutableStateFlow<String?>(null)
    val activeModel: StateFlow<String?> = _activeModel.asStateFlow()

    private val _permissionMode = MutableStateFlow("")
    val permissionMode: StateFlow<String> = _permissionMode.asStateFlow()

    private val _slashCommands = MutableStateFlow<List<SlashCommandItem>>(emptyList())
    val slashCommands: StateFlow<List<SlashCommandItem>> = _slashCommands.asStateFlow()

    private val _providers = MutableStateFlow<List<ClaudeProvider>>(emptyList())
    val providers: StateFlow<List<ClaudeProvider>> = _providers.asStateFlow()

    private val _settingsEndpoint = MutableStateFlow<String?>(null)
    val settingsEndpoint: StateFlow<String?> = _settingsEndpoint.asStateFlow()

    private val _settingsConflicts = MutableStateFlow<List<String>>(emptyList())
    val settingsConflicts: StateFlow<List<String>> = _settingsConflicts.asStateFlow()

    private val _pendingProviderSwitch = MutableStateFlow<ProviderSwitch?>(null)
    val pendingProviderSwitch: StateFlow<ProviderSwitch?> = _pendingProviderSwitch.asStateFlow()

    private val _rateLimits = MutableStateFlow<Map<String, ClaudeUnifiedWindow>>(emptyMap())
    val rateLimits: StateFlow<Map<String, ClaudeUnifiedWindow>> = _rateLimits.asStateFlow()

    private val _sessionCost = MutableStateFlow(0.0)
    val sessionCost: StateFlow<Double> = _sessionCost.asStateFlow()

    private val _needsLogin = MutableStateFlow(false)
    val needsLogin: StateFlow<Boolean> = _needsLogin.asStateFlow()

    private val _pendingPermissions = MutableStateFlow<List<ClaudePendingPermission>>(emptyList())
    val pendingPermissions: StateFlow<List<ClaudePendingPermission>> = _pendingPermissions.asStateFlow()

    private val _queuedMessages = MutableStateFlow<List<QueuedMessage>>(emptyList())
    val queuedMessages: StateFlow<List<QueuedMessage>> = _queuedMessages.asStateFlow()

    private val _controlMessages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val controlMessages: SharedFlow<String> = _controlMessages.asSharedFlow()

    var onTurnFinished: (() -> Unit)? = null

    fun start() {
        refreshInfo(force = false)
        scope.launch { refreshProviders() }
    }

    fun stop() = Unit
    fun retryConnections() = rustBackend.retryConnections()
    fun onAppForegrounded() = rustBackend.onAppForegrounded()
    override fun observeChatOptions(@Suppress("UNUSED_PARAMETER") modelId: String): Flow<List<AgentControl>> = flowOf(emptyList())
    override fun selectChatOption(
        @Suppress("UNUSED_PARAMETER") conversationId: String?,
        @Suppress("UNUSED_PARAMETER") modelId: String,
        @Suppress("UNUSED_PARAMETER") optionId: String,
        @Suppress("UNUSED_PARAMETER") choiceId: String,
    ) = Unit
    fun observeDefaultChatOptions(@Suppress("UNUSED_PARAMETER") config: ClaudeConfigManager): Flow<List<AgentControl>> = flowOf(emptyList())
    fun selectDefaultChatOption(
        @Suppress("UNUSED_PARAMETER") config: ClaudeConfigManager,
        @Suppress("UNUSED_PARAMETER") id: String,
        @Suppress("UNUSED_PARAMETER") choice: String,
    ) = Unit
    fun loadChatDefaults() = Unit
    fun refreshContextUsage() = Unit
    fun dropLiveRateLimits() { _rateLimits.value = emptyMap() }
    fun selectModel(modelId: String) = rustBackend.selectModel(modelId)

    fun setComposerPlanMode(planning: Boolean) {
        _permissionMode.value = if (planning) "plan" else ""
    }

    fun canChangeWorkspace(): Boolean = rustBackend.messages.value.isEmpty()
    fun setWorkspaceOfNewChat(@Suppress("UNUSED_PARAMETER") path: String) = Unit

    fun nativeRuntimeId(@Suppress("UNUSED_PARAMETER") id: String): String? = null
    fun requiresNativeAccount(@Suppress("UNUSED_PARAMETER") id: String): Boolean = false

    suspend fun refreshSessions() {
        rustBackend.refreshSessions()
    }

    suspend fun loadMessages(@Suppress("UNUSED_PARAMETER") conversationId: String): List<ChatMessage> = emptyList()

    fun refreshInfoForChat() = refreshInfo(force = false)

    fun refreshInfo(force: Boolean = true) {
        scope.launch {
            _isRefreshingModels.value = true
            try {
                client.info(refresh = force)
                    .onSuccess { resp ->
                        val info = resp.info
                        if (resp.success && info != null) {
                            _modelInfos.value = info.models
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

    fun confirmProviderSwitch() { _pendingProviderSwitch.value = null }
    fun cancelProviderSwitch() { _pendingProviderSwitch.value = null }
    fun startNewChatWithPendingModel() {
        val pending = _pendingProviderSwitch.value ?: return
        _pendingProviderSwitch.value = null
        rustBackend.startNewChat()
        rustBackend.selectModel(pending.modelId)
    }

    fun approveTool(@Suppress("UNUSED_PARAMETER") toolCall: ToolCall) = Unit
    fun approveToolAlways(toolUseId: String, @Suppress("UNUSED_PARAMETER") suggestionIndex: Int) {
        _pendingPermissions.value = _pendingPermissions.value.filterNot { it.toolUseId == toolUseId }
    }
    fun rejectTool(@Suppress("UNUSED_PARAMETER") toolCall: ToolCall, @Suppress("UNUSED_PARAMETER") reason: String? = null) = Unit
    fun rejectToolById(
        toolUseId: String,
        @Suppress("UNUSED_PARAMETER") reason: String?,
        @Suppress("UNUSED_PARAMETER") interrupt: Boolean = false,
    ) {
        _pendingPermissions.value = _pendingPermissions.value.filterNot { it.toolUseId == toolUseId }
    }
    fun approvePlan(toolUseId: String, nextMode: String) {
        _permissionMode.value = nextMode
        _pendingPermissions.value = _pendingPermissions.value.filterNot { it.toolUseId == toolUseId }
    }
    fun keepPlanning(toolUseId: String, @Suppress("UNUSED_PARAMETER") feedback: String) {
        _pendingPermissions.value = _pendingPermissions.value.filterNot { it.toolUseId == toolUseId }
    }

    fun submitChoices(
        @Suppress("UNUSED_PARAMETER") toolCall: ToolCall,
        @Suppress("UNUSED_PARAMETER") responses: List<AskQuestionResponseItemDto>,
        @Suppress("UNUSED_PARAMETER") summaryDisplay: String,
    ) = Unit
    fun skipChoices(@Suppress("UNUSED_PARAMETER") toolCall: ToolCall) = Unit
    fun cancelChoices(@Suppress("UNUSED_PARAMETER") toolCall: ToolCall) = Unit

    fun editMessage(
        @Suppress("UNUSED_PARAMETER") userMessageId: String,
        @Suppress("UNUSED_PARAMETER") restoreCode: Boolean,
        @Suppress("UNUSED_PARAMETER") onRestored: (String) -> Unit,
    ) = Unit
    fun regenerate(@Suppress("UNUSED_PARAMETER") assistantMessageId: String) = Unit
    fun sendQueuedNow(id: String) { _queuedMessages.value = _queuedMessages.value.filterNot { it.id == id } }
    fun deleteQueued(id: String) { _queuedMessages.value = _queuedMessages.value.filterNot { it.id == id } }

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
