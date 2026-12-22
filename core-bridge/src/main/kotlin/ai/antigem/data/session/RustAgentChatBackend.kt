package ai.antigem.data.session

import ai.antigem.data.agent.AgentChatBackend
import ai.antigem.data.agent.ChatSessionStore
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.SessionUsageSummary
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID

/**
 * Unified thin Kotlin [AgentChatBackend] delegating all session execution, state projection,
 * and streaming to Rust `session-runtime-v2` via [AgclioSessionClient].
 *
 * Works identically for all 7 providers while preserving provider-specific extensions
 * (DSH suggestedActions/planMode, ACP configOptions, Codex hooks, etc.) via [nativeExt].
 */
class RustAgentChatBackend(
    private val provider: ProviderId,
    private val client: AgclioSessionClient,
    private val store: ChatSessionStore = ChatSessionStore(),
    private val profileProvider: () -> String = { "default" },
    private val extraHeadersProvider: () -> Map<String, String> = { emptyMap() },
    parentScope: CoroutineScope? = null,
) : AgentChatBackend {

    private val scope: CoroutineScope = parentScope ?: CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override val kind: AgentKind = provider.toAgentKind()
    override val conversations: StateFlow<List<Conversation>> = store.conversations.asStateFlow()
    override val currentConversation: StateFlow<Conversation?> = store.currentConversation.asStateFlow()
    override val messages: StateFlow<List<ChatMessage>> = store.messages.asStateFlow()
    override val conversationError: StateFlow<String?> = store.conversationError.asStateFlow()

    private val _isStreaming = MutableStateFlow(false)
    override val isStreaming: StateFlow<Boolean> = _isStreaming.asStateFlow()

    private val _isLoadingConversation = MutableStateFlow(false)
    override val isLoadingConversation: StateFlow<Boolean> = _isLoadingConversation.asStateFlow()

    private val _availableModels = MutableStateFlow<List<AiModel>>(emptyList())
    override val availableModels: StateFlow<List<AiModel>> = _availableModels.asStateFlow()

    private val _selectedModelId = MutableStateFlow("")
    override val selectedModelId: StateFlow<String> = _selectedModelId.asStateFlow()

    private val _isRefreshingModels = MutableStateFlow(false)
    override val isRefreshingModels: StateFlow<Boolean> = _isRefreshingModels.asStateFlow()

    private val _runState = MutableStateFlow(AgentRunSnapshot.IDLE)
    override val runState: StateFlow<AgentRunSnapshot> = _runState.asStateFlow()

    private val _contextState = MutableStateFlow(ContextWindowState.EMPTY)
    override val contextState: StateFlow<ContextWindowState> = _contextState.asStateFlow()

    private val _sessionUsage = MutableStateFlow(SessionUsageSummary.EMPTY)
    override val sessionUsage: StateFlow<SessionUsageSummary> = _sessionUsage.asStateFlow()

    private val _pendingApprovals = MutableStateFlow<List<ApprovalItem>>(emptyList())
    val pendingApprovals: StateFlow<List<ApprovalItem>> = _pendingApprovals.asStateFlow()

    private val _configOptions = MutableStateFlow<List<ConfigOption>>(emptyList())
    val configOptions: StateFlow<List<ConfigOption>> = _configOptions.asStateFlow()

    private val _nativeExt = MutableStateFlow<JsonElement>(JsonNull)
    val nativeExt: StateFlow<JsonElement> = _nativeExt.asStateFlow()

    private var stream: SessionStream? = null
    private var collectorJob: Job? = null
    private var activeKey: SessionKey? = null

    fun refreshSessions() {
        scope.launch {
            val profile = profileProvider()
            client.listSessions(profile = profile, provider = provider, extraHeaders = extraHeadersProvider())
                .onSuccess { rows ->
                    store.conversations.value = rows.map { it.toConversation() }
                }
        }
    }

    override fun selectModel(modelId: String) {
        _selectedModelId.value = modelId
        val key = activeKey ?: return
        scope.launch {
            client.setConfig(
                key = key,
                patch = buildJsonObject { put("model", modelId) },
                extraHeaders = extraHeadersProvider(),
            )
        }
    }

    override fun startNewChat() {
        val draftId = "${provider.wire}-new-${UUID.randomUUID()}"
        val draft = Conversation(
            id = draftId,
            title = "New Chat",
            modelId = _selectedModelId.value,
            sessionId = draftId,
            agent = kind,
        )
        activeKey = null
        store.currentConversation.value = draft
        store.messages.value = emptyList()
        store.conversationError.value = null
        _isStreaming.value = false
        _runState.value = AgentRunSnapshot.IDLE
        _contextState.value = ContextWindowState.EMPTY
        _sessionUsage.value = SessionUsageSummary.EMPTY
        _pendingApprovals.value = emptyList()
        _configOptions.value = emptyList()
        _nativeExt.value = JsonNull
    }

    override fun selectConversation(id: String) {
        val profile = profileProvider()
        val key = SessionKey(profile = profile, provider = provider, conversationId = id)
        activeKey = key
        _isLoadingConversation.value = true
        store.conversationError.value = null
        store.currentConversation.value = store.conversations.value.firstOrNull { it.id == id }
            ?: Conversation(id = id, title = provider.wire, sessionId = id, agent = kind)

        attachStream(key)
        scope.launch {
            client.resumeSession(key, extraHeaders = extraHeadersProvider())
                .onSuccess { snap ->
                    if (activeKey == key) applySnapshot(snap)
                }
                .onFailure { err ->
                    if (activeKey == key) store.conversationError.value = err.message
                }
            if (activeKey == key) _isLoadingConversation.value = false
        }
    }

    override fun sendMessageWithReceipt(
        content: String,
        onNotSent: (String) -> Unit,
        onAccepted: (String) -> Unit,
    ): Boolean {
        val text = content.trim()
        if (text.isEmpty()) return false
        scope.launch {
            val profile = profileProvider()
            val headers = extraHeadersProvider()
            val key = activeKey ?: run {
                val created = client.createSession(
                    profile = profile,
                    provider = provider,
                    params = JsonObject(emptyMap()),
                    extraHeaders = headers,
                ).getOrElse { err ->
                    onNotSent(err.message ?: "Failed to create session")
                    return@launch
                }
                activeKey = created.key
                store.currentConversation.value = Conversation(
                    id = created.key.conversationId,
                    title = text.take(40),
                    modelId = _selectedModelId.value,
                    sessionId = created.key.conversationId,
                    agent = kind,
                )
                attachStream(created.key)
                applySnapshot(created)
                created.key
            }

            client.sendTurn(
                key = key,
                input = JsonPrimitive(text),
                extraHeaders = headers,
            ).onSuccess {
                onAccepted(key.conversationId)
            }.onFailure { err ->
                val msg = err.message ?: "Failed to send message"
                store.conversationError.value = msg
                onNotSent(msg)
            }
        }
        return true
    }

    override fun stopStreaming() {
        val key = activeKey ?: return
        scope.launch {
            client.cancelTurn(key, extraHeaders = extraHeadersProvider())
        }
    }

    fun respondApproval(requestId: String, result: JsonElement? = null, error: JsonElement? = null) {
        val key = activeKey ?: return
        scope.launch {
            client.respondApproval(
                key = key,
                requestId = requestId,
                result = result,
                error = error,
                extraHeaders = extraHeadersProvider(),
            )
        }
    }

    fun updateConfig(patch: JsonElement) {
        val key = activeKey ?: return
        scope.launch {
            client.setConfig(key = key, patch = patch, extraHeaders = extraHeadersProvider())
        }
    }

    override fun detach() {
        collectorJob?.cancel()
        collectorJob = null
        stream?.close()
        stream = null
    }

    override fun deleteConversation(id: String) {
        store.conversations.value = store.conversations.value.filterNot { it.id == id }
        if (activeKey?.conversationId == id) startNewChat()
    }

    override fun forkConversation(id: String) = Unit

    override fun renameConversation(id: String, title: String) {
        store.conversations.value = store.conversations.value.map { row ->
            if (row.id == id) row.copy(title = title) else row
        }
    }

    override fun setArchived(id: String, archived: Boolean) = Unit

    override fun retryConnections() {
        val key = activeKey ?: return
        detach()
        attachStream(key)
    }

    override fun onAppForegrounded() {
        refreshSessions()
        val key = activeKey ?: return
        if (stream?.connected?.value != true) {
            attachStream(key)
        }
    }

    fun close() {
        detach()
        scope.cancel()
    }

    private fun attachStream(key: SessionKey) {
        val existing = stream
        if (existing != null && existing.connected.value) {
            existing.switch(key)
            return
        }
        collectorJob?.cancel()
        existing?.close()
        val next = client.openStream(key, extraHeaders = extraHeadersProvider())
        stream = next
        collectorJob = scope.launch {
            next.snapshot.collect { snap ->
                if (snap != null && snap.key == activeKey) {
                    applySnapshot(snap)
                }
            }
        }
    }

    private fun applySnapshot(snap: SessionSnapshot) {
        store.messages.value = snap.messages.map { it.toChatMessage(snap.key.conversationId) }
        val run = snap.toAgentRunSnapshot()
        _runState.value = run
        _isStreaming.value = run.phase.isActive
        _contextState.value = snap.toContextWindowState()
        _sessionUsage.value = snap.toSessionUsageSummary()
        _pendingApprovals.value = snap.pendingApprovals
        _configOptions.value = snap.configOptions
        _nativeExt.value = snap.nativeExt
        if (snap.runState.error != null) {
            store.conversationError.value = snap.runState.error
        }
    }
}
