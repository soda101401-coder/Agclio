package ai.antigem.data.agent.opencode

import ai.antigem.data.agent.AgentChatOptionsBackend
import ai.antigem.data.agent.AgentControl
import ai.antigem.data.remote.SlashCommandItem
import ai.antigem.data.remote.dto.AskQuestionResponseItemDto
import ai.antigem.data.session.AgclioV2ServicesClient
import ai.antigem.data.session.AuthPhase
import ai.antigem.data.session.ProviderId
import ai.antigem.data.session.RustAgentChatBackend
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.QueuedMessage
import ai.antigem.domain.model.ToolCall
import android.app.Application
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Thin UI/settings facade replacing deleted legacy `OpenCodeChatBackend`.
 * Session lifecycle and streaming are owned by Rust `session-runtime-v2` via [rustBackend];
 * provider/MCP/PTY management stays wired to [client] and [v2Services].
 */
class OpenCodeSessionFacade(
    private val application: Application,
    private val scope: CoroutineScope,
    val prefs: OpenCodePreferences,
    val rustBackend: RustAgentChatBackend,
    private val v2Services: AgclioV2ServicesClient = AgclioV2ServicesClient.forSharedBridge(),
    val client: OpenCodeBridgeClient = OpenCodeBridgeClient(context = application),
) : AgentChatOptionsBackend {

    companion object {
        @Volatile
        var activeInstance: OpenCodeSessionFacade? = null
            private set

        fun newId(prefix: String, descending: Boolean): String = OpenCodeIds.newId(prefix, descending)
    }

    init {
        activeInstance = this
    }

    data class NativeContextEntry(val type: String, val preview: String)
    class NativeContextSnapshot internal constructor(
        val sessionId: String,
        val count: Int,
        val entries: List<NativeContextEntry>,
        val canCompact: Boolean,
        internal val location: OpenCodeBridgeClient.McpLocation,
    )

    data class NativeRevertFile(
        val path: String,
        val additions: Long?,
        val deletions: Long?,
        val patch: String,
    )

    data class NativeRevertState(
        val sessionId: String,
        val messageId: String,
        val files: List<NativeRevertFile>,
        val reviewId: String,
        val unavailable: Boolean = false,
        val busy: Boolean = false,
    )

    class NativeImportReview internal constructor(
        val id: String,
        val title: String,
        val messageCount: Int,
        val parentId: String?,
        val directory: String,
        val carriesPermissions: Boolean,
        internal val info: JsonObject,
        internal val messages: JsonArray,
        internal val location: OpenCodeBridgeClient.McpLocation,
    ) {
        internal val submitted = AtomicBoolean(false)
    }

    class NativeMoveReview internal constructor(
        val id: String,
        val title: String,
        val source: String,
        val destination: String,
        internal val location: OpenCodeBridgeClient.McpLocation,
    ) {
        internal val submitted = AtomicBoolean(false)
    }

    class NativePluginInventory internal constructor(
        val directory: String,
        val entries: List<OpenCodeBridgeClient.NativePlugin>,
        val canCheck: Boolean,
        val canUpdate: Boolean,
        internal val location: OpenCodeBridgeClient.McpLocation,
    )

    data class ChildInteraction(
        val parentId: String,
        val sessionId: String,
        val title: String,
        val needsApproval: Boolean,
        val needsInput: Boolean,
    )

    data class ProviderLogin(
        val location: OpenCodeBridgeClient.McpLocation,
        val integrationId: String,
        val methodId: String,
        val attempt: OpenCodeAuth.Attempt? = null,
        val starting: Boolean = true,
        val completed: Boolean = false,
        val error: String? = null,
    ) {
        val active: Boolean get() = error == null && !completed && (starting || attempt != null)
    }

    val conversations: StateFlow<List<Conversation>> = rustBackend.conversations
    val currentConversation: StateFlow<Conversation?> = rustBackend.currentConversation
    val isStreaming: StateFlow<Boolean> = rustBackend.isStreaming
    val isCurrentChatActivelyRunning: StateFlow<Boolean> = rustBackend.isStreaming
    val availableModels: StateFlow<List<AiModel>> = rustBackend.availableModels
    val allModels: StateFlow<List<AiModel>> = rustBackend.availableModels
    val chatAvailableModels: StateFlow<List<AiModel>> = rustBackend.availableModels
    val selectedModelId: StateFlow<String> = rustBackend.selectedModelId

    val hiddenModels: StateFlow<Set<String>> = prefs.hiddenModels
    val hiddenProviders: StateFlow<Set<String>> = prefs.hiddenProviders

    private val _state = MutableStateFlow(OpenCodeState.INACTIVE)
    val state: StateFlow<OpenCodeState> = _state.asStateFlow()

    private val _status = MutableStateFlow<OpenCodeStatus?>(null)
    val status: StateFlow<OpenCodeStatus?> = _status.asStateFlow()

    private val _connectedProviders = MutableStateFlow<List<String>>(emptyList())
    val connectedProviders: StateFlow<List<String>> = _connectedProviders.asStateFlow()

    private val _providerSignIns = MutableStateFlow<List<ProviderLogin>>(emptyList())
    val providerSignIns: StateFlow<List<ProviderLogin>> = _providerSignIns.asStateFlow()

    private val _pendingPermissions = MutableStateFlow<List<OpenCodeTranscript.Permission>>(emptyList())
    val pendingPermissions: StateFlow<List<OpenCodeTranscript.Permission>> = _pendingPermissions.asStateFlow()

    private val _pendingForms = MutableStateFlow<List<OpenCodeTranscript.Form>>(emptyList())
    val pendingForms: StateFlow<List<OpenCodeTranscript.Form>> = _pendingForms.asStateFlow()

    private val _submittingForms = MutableStateFlow<Set<Pair<String, String>>>(emptySet())
    val submittingForms: StateFlow<Set<Pair<String, String>>> = _submittingForms.asStateFlow()

    private val _childInteractions = MutableStateFlow<List<ChildInteraction>>(emptyList())
    val childInteractions: StateFlow<List<ChildInteraction>> = _childInteractions.asStateFlow()

    private val _queuedMessages = MutableStateFlow<List<QueuedMessage>>(emptyList())
    val queuedMessages: StateFlow<List<QueuedMessage>> = _queuedMessages.asStateFlow()

    private val _isLoadingConversation = MutableStateFlow(false)
    val isLoadingConversation: StateFlow<Boolean> = _isLoadingConversation.asStateFlow()

    private val _focusedEventStreamConnected = MutableStateFlow(true)
    val focusedEventStreamConnected: StateFlow<Boolean> = _focusedEventStreamConnected.asStateFlow()

    private val _chatModelsError = MutableStateFlow<String?>(null)
    val chatModelsError: StateFlow<String?> = _chatModelsError.asStateFlow()

    private val _chatIsRefreshingModels = MutableStateFlow(false)
    val chatIsRefreshingModels: StateFlow<Boolean> = _chatIsRefreshingModels.asStateFlow()

    private val _slashCommands = MutableStateFlow<List<SlashCommandItem>>(emptyList())
    val slashCommands: StateFlow<List<SlashCommandItem>> = _slashCommands.asStateFlow()

    private val _nativeRevert = MutableStateFlow<NativeRevertState?>(null)
    val nativeRevert: StateFlow<NativeRevertState?> = _nativeRevert.asStateFlow()

    private val _nativeCompactionRequest = MutableStateFlow<String?>(null)
    val nativeCompactionRequest: StateFlow<String?> = _nativeCompactionRequest.asStateFlow()

    private val _nativePluginRevision = MutableStateFlow(0)
    val nativePluginRevision: StateFlow<Int> = _nativePluginRevision.asStateFlow()

    private val _mcpRevision = MutableStateFlow(0)
    val mcpRevision: StateFlow<Int> = _mcpRevision.asStateFlow()

    private val _cliJob = MutableStateFlow<OpenCodeCliJob?>(null)
    val cliJob: StateFlow<OpenCodeCliJob?> = _cliJob.asStateFlow()

    private val _toasts = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val toasts: SharedFlow<String> = _toasts.asSharedFlow()

    internal val teamSessionEvents = MutableSharedFlow<OpenCodeTeamEvent>(extraBufferCapacity = 64)

    override fun observeChatOptions(@Suppress("UNUSED_PARAMETER") modelId: String): Flow<List<AgentControl>> =
        flowOf(emptyList())

    override fun selectChatOption(
        @Suppress("UNUSED_PARAMETER") conversationId: String?,
        @Suppress("UNUSED_PARAMETER") modelId: String,
        @Suppress("UNUSED_PARAMETER") optionId: String,
        @Suppress("UNUSED_PARAMETER") choiceId: String,
    ) = Unit

    fun observeDefaultChatOptions(): Flow<List<AgentControl>> = flowOf(emptyList())
    fun selectDefaultChatOption(@Suppress("UNUSED_PARAMETER") optionId: String, @Suppress("UNUSED_PARAMETER") choiceId: String) = Unit
    fun observeSpeedBaseIds(): Flow<Map<String, String>> = flowOf(emptyMap())

    fun start() { scope.launch { refreshStatus() } }
    fun stop() = Unit
    fun onAppForegrounded() = rustBackend.onAppForegrounded()
    fun retryConnections() = rustBackend.retryConnections()
    fun onDefaultRuntimeChanged() { scope.launch { refreshStatus() } }
    suspend fun markInactiveIfIdle() { if (!isStreaming.value) _state.value = OpenCodeState.INACTIVE }

    fun selectModel(modelId: String) {
        prefs.setModel(modelId)
        rustBackend.selectModel(modelId)
    }

    fun providerOf(modelId: String): String = modelId.substringBefore('/')
    fun nativeRuntimeId(sessionId: String): String? = client.sessionRuntimeId(sessionId)
    suspend fun nativeSessionState(@Suppress("UNUSED_PARAMETER") sessionId: String): OpenCodeState? = _state.value

    suspend fun refreshStatus(@Suppress("UNUSED_PARAMETER") showProgress: Boolean = false) {
        _state.value = OpenCodeState.CHECKING
        v2Services.getAuthStatus(ProviderId.OPENCODE)
            .onSuccess { auth ->
                _state.value = when (auth.phase) {
                    AuthPhase.SIGNED_IN -> OpenCodeState.READY
                    AuthPhase.SIGNING_IN -> OpenCodeState.CHECKING
                    AuthPhase.ERROR -> OpenCodeState.ERROR
                    AuthPhase.SIGNED_OUT, AuthPhase.EXPIRED, AuthPhase.UNKNOWN -> OpenCodeState.INACTIVE
                }
            }
            .onFailure { _state.value = OpenCodeState.OFFLINE }
        rustBackend.refreshSessions()
    }

    fun restartServer(onDone: (String?) -> Unit = {}) {
        scope.launch {
            refreshStatus(showProgress = true)
            onDone(null)
        }
    }

    fun refreshModels() { scope.launch { rustBackend.refreshSessions() } }
    fun refreshChatModels() = refreshModels()

    fun refreshSlashCommands() {
        scope.launch {
            v2Services.getSlashCommands().onSuccess { resp ->
                _slashCommands.value = resp.commands.map {
                    SlashCommandItem(name = it.name, command = "/${it.name.removePrefix("/")}", description = it.description, type = "opencode")
                }
            }
        }
    }

    fun startCliJob(action: String) {
        scope.launch { client.startCliJob(action).onSuccess { _cliJob.value = it } }
    }

    fun refreshCliJob() {
        scope.launch { client.cliJob().onSuccess { _cliJob.value = it } }
    }

    fun setModelEnabled(modelId: String, enabled: Boolean) {
        val next = prefs.hiddenModels.value.toMutableSet()
        if (enabled) next.remove(modelId) else next.add(modelId)
        prefs.setHiddenModels(next)
    }

    fun setProviderEnabled(providerId: String, enabled: Boolean) {
        val next = prefs.hiddenProviders.value.toMutableSet()
        if (enabled) next.remove(providerId) else next.add(providerId)
        prefs.setHiddenProviders(next)
    }

    fun setProviderModelsEnabled(providerId: String, enabled: Boolean) {
        val ids = availableModels.value.filter { providerOf(it.id) == providerId }.map { it.id }
        val next = prefs.hiddenModels.value.toMutableSet()
        if (enabled) next.removeAll(ids.toSet()) else next.addAll(ids)
        prefs.setHiddenModels(next)
    }

    fun providerSignIn(
        location: OpenCodeBridgeClient.McpLocation,
        integrationId: String,
        entries: List<ProviderLogin> = _providerSignIns.value,
    ): ProviderLogin? = entries.firstOrNull { it.location == location && it.integrationId == integrationId }

    fun startProviderSignIn(
        location: OpenCodeBridgeClient.McpLocation,
        integrationId: String,
        methodId: String,
        @Suppress("UNUSED_PARAMETER") answer: Map<String, JsonElement>,
    ) {
        val entry = ProviderLogin(location, integrationId, methodId, starting = false, error = "请在设置中直接完成提供商登录")
        _providerSignIns.value = _providerSignIns.value.filterNot { it.location == location && it.integrationId == integrationId } + entry
    }

    fun forgetProviderSignIn(location: OpenCodeBridgeClient.McpLocation, integrationId: String) {
        _providerSignIns.value = _providerSignIns.value.filterNot { it.location == location && it.integrationId == integrationId }
    }

    fun cancelProviderSignIn(location: OpenCodeBridgeClient.McpLocation, integrationId: String) {
        forgetProviderSignIn(location, integrationId)
    }

    fun replyPermission(requestId: String, @Suppress("UNUSED_PARAMETER") decision: String, @Suppress("UNUSED_PARAMETER") message: String? = null) {
        _pendingPermissions.value = _pendingPermissions.value.filterNot { it.id == requestId }
    }

    fun approveTool(@Suppress("UNUSED_PARAMETER") toolCall: ToolCall) = Unit
    fun rejectTool(@Suppress("UNUSED_PARAMETER") toolCall: ToolCall, @Suppress("UNUSED_PARAMETER") reason: String? = null) = Unit
    fun submitChoices(@Suppress("UNUSED_PARAMETER") toolCall: ToolCall, @Suppress("UNUSED_PARAMETER") responses: List<AskQuestionResponseItemDto>) = Unit
    fun cancelChoices(@Suppress("UNUSED_PARAMETER") toolCall: ToolCall) = Unit

    fun replyNativeForm(form: OpenCodeTranscript.Form, @Suppress("UNUSED_PARAMETER") answer: JsonObject?) {
        _pendingForms.value = _pendingForms.value.filterNot { it.id == form.id }
    }

    fun sendQueuedNow(id: String) { _queuedMessages.value = _queuedMessages.value.filterNot { it.id == id } }
    fun deleteQueued(id: String) { _queuedMessages.value = _queuedMessages.value.filterNot { it.id == id } }
    fun editMessage(@Suppress("UNUSED_PARAMETER") userMessageId: String, @Suppress("UNUSED_PARAMETER") restoreFiles: Boolean, @Suppress("UNUSED_PARAMETER") onRestored: (String) -> Unit) = Unit
    fun regenerate(@Suppress("UNUSED_PARAMETER") assistantMessageId: String) = Unit
    fun canChangeWorkspace(@Suppress("UNUSED_PARAMETER") conversationId: String): Boolean = true
    fun setWorkspaceOfNewChat(@Suppress("UNUSED_PARAMETER") path: String) = Unit
    suspend fun loadMessages(@Suppress("UNUSED_PARAMETER") id: String): List<ChatMessage> = emptyList()
    suspend fun discoverNativeChild(@Suppress("UNUSED_PARAMETER") parentId: String, @Suppress("UNUSED_PARAMETER") childId: String): Result<Unit> = Result.success(Unit)
    suspend fun exportNativeSession(@Suppress("UNUSED_PARAMETER") id: String, @Suppress("UNUSED_PARAMETER") sanitize: Boolean): Result<String> =
        Result.failure(UnsupportedOperationException("Session export moved to Rust v2"))

    internal fun modelRefJson(modelId: String, variant: String? = null): JsonObject? {
        val provider = modelId.substringBefore('/', "")
        val model = modelId.substringAfter('/', "")
        if (provider.isBlank() || model.isBlank()) return null
        return buildJsonObject {
            put("id", model)
            put("providerID", provider)
            if (!variant.isNullOrBlank()) put("variant", variant)
        }
    }

    suspend fun interrupt(id: String): Result<Unit> = runCatching {
        val scope = client.mcpLocation(null, id)
        client.post("/session/$id/interrupt", location = scope).getOrThrow()
        Unit
    }

    suspend fun mcpSettingsLocation(
        conversation: Conversation?,
        globalDirectory: String? = null,
    ): OpenCodeBridgeClient.McpLocation {
        val dir = conversation?.workingDirectory?.takeIf { it.startsWith("/") }
            ?: conversation?.workspaceUri?.removePrefix("file://")?.takeIf { it.startsWith("/") }
            ?: globalDirectory?.removePrefix("file://")?.takeIf { it.startsWith("/") }
        return client.mcpLocation(dir)
    }

    suspend fun readNativeContext(@Suppress("UNUSED_PARAMETER") id: String): Result<NativeContextSnapshot> =
        Result.failure(UnsupportedOperationException("Native context inspection moved to Rust v2"))

    fun requestNativeCompaction(snapshot: NativeContextSnapshot) { _nativeCompactionRequest.value = snapshot.sessionId }
    fun settleNativeRevert(
        @Suppress("UNUSED_PARAMETER") sessionId: String,
        @Suppress("UNUSED_PARAMETER") messageId: String,
        @Suppress("UNUSED_PARAMETER") reviewId: String,
        @Suppress("UNUSED_PARAMETER") commit: Boolean,
    ) { _nativeRevert.value = null }

    suspend fun prepareNativeImport(@Suppress("UNUSED_PARAMETER") text: String): Result<NativeImportReview> =
        Result.failure(UnsupportedOperationException("Session import moved to Rust v2"))

    suspend fun confirmNativeImport(@Suppress("UNUSED_PARAMETER") review: NativeImportReview): Result<String> =
        Result.failure(UnsupportedOperationException("Session import moved to Rust v2"))

    suspend fun prepareNativeMove(@Suppress("UNUSED_PARAMETER") id: String): Result<NativeMoveReview> =
        Result.failure(UnsupportedOperationException("Session move moved to Rust v2"))

    suspend fun confirmNativeMove(@Suppress("UNUSED_PARAMETER") review: NativeMoveReview): Result<Boolean> =
        Result.failure(UnsupportedOperationException("Session move moved to Rust v2"))

    suspend fun readNativePlugins(
        @Suppress("UNUSED_PARAMETER") previous: NativePluginInventory? = null,
        @Suppress("UNUSED_PARAMETER") checkUpdates: Boolean = false,
    ): Result<NativePluginInventory> =
        Result.failure(UnsupportedOperationException("Plugin inventory moved to Rust v2"))

    suspend fun updateNativePlugin(
        @Suppress("UNUSED_PARAMETER") snapshot: NativePluginInventory,
        @Suppress("UNUSED_PARAMETER") reviewed: OpenCodeBridgeClient.NativePlugin,
    ): Result<Unit> = Result.failure(UnsupportedOperationException("Plugin updates moved to Rust v2"))

    suspend fun installNativePlugin(
        @Suppress("UNUSED_PARAMETER") snapshot: NativePluginInventory,
        @Suppress("UNUSED_PARAMETER") packageSpec: String,
    ): Result<Unit> = Result.failure(UnsupportedOperationException("Plugin installs moved to Rust v2"))
}
