package ai.antigem.data.session

import ai.antigem.data.agent.AgentChatBackend
import ai.antigem.data.agent.AgentChatControlBackend
import ai.antigem.data.agent.AgentChatControls
import ai.antigem.data.agent.AgentConnection
import ai.antigem.data.agent.AgentContextUsage
import ai.antigem.data.agent.AgentControlChoice
import ai.antigem.data.agent.AgentMessageDeliveryBackend
import ai.antigem.data.agent.ChatSessionStore
import ai.antigem.data.agent.updateFocusedConversation
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.SessionUsageSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import java.util.UUID

/**
 * Unified thin Kotlin [AgentChatBackend] + [AgentChatControlBackend] + [AgentMessageDeliveryBackend]
 * delegating all session execution, state projection, controls, approvals, and streaming to Rust
 * `session-runtime-v2` via [AgclioSessionClient].
 */
class RustAgentChatBackend(
    val provider: ProviderId,
    private val client: AgclioSessionClient,
    private val store: ChatSessionStore = ChatSessionStore(),
    private val profileProvider: () -> String = { "default" },
    private val extraHeadersProvider: () -> Map<String, String> = { emptyMap() },
    parentScope: CoroutineScope? = null,
) : AgentChatBackend, AgentChatControlBackend, AgentMessageDeliveryBackend {

    private val scope = CoroutineScope(
        (parentScope?.coroutineContext ?: Dispatchers.IO) + SupervisorJob(parentScope?.coroutineContext?.get(Job))
    )

    override val kind: AgentKind = provider.toAgentKind()
    private val _conversations = MutableStateFlow<List<Conversation>>(emptyList())
    override val conversations: StateFlow<List<Conversation>> = _conversations.asStateFlow()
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
    private var draftId: String? = null
    private var lastSnapshot: SessionSnapshot? = null

    fun refreshSessions() {
        scope.launch {
            val profile = profileProvider()
            client.listSessions(profile = profile, provider = provider, extraHeaders = extraHeadersProvider())
                .onSuccess { rows ->
                    if (profile == profileProvider()) _conversations.value = rows.map { it.toConversation() }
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

    override fun selectModel(conversationId: String, modelId: String) {
        _selectedModelId.value = modelId
        val key = SessionKey(profile = profileProvider(), provider = provider, conversationId = conversationId)
        scope.launch {
            client.setConfig(
                key = key,
                patch = buildJsonObject { put("model", modelId) },
                extraHeaders = extraHeadersProvider(),
            )
        }
    }

    override fun startNewChat() {
        startNewDraft()
    }

    fun startNewDraft(
        workspace: String = "",
        acpProvider: String? = null,
        paseoProvider: String? = null,
        modelId: String? = null,
    ) {
        detach()
        if (!modelId.isNullOrBlank()) _selectedModelId.value = modelId
        val id = "${provider.wire}-new-${UUID.randomUUID()}"
        draftId = id
        val cleanWorkspace = workspace.trim()
        val draft = Conversation(
            id = id,
            title = "New Chat",
            modelId = _selectedModelId.value,
            sessionId = id,
            agent = kind,
            workspaceUri = cleanWorkspace,
            workingDirectory = cleanWorkspace.removePrefix("file://").takeIf { it.isNotBlank() },
            paseo = provider == ProviderId.PASEO,
            paseoProvider = if (provider == ProviderId.PASEO) paseoProvider else null,
            acpProvider = if (provider == ProviderId.ACP) acpProvider ?: "acp" else null,
        )
        activeKey = null
        store.currentConversation.value = draft
        clearProjection()
        _isLoadingConversation.value = false
        store.conversationError.value = null
    }

    fun isDraft(id: String): Boolean = id == draftId

    fun selectDraftWorkspace(id: String, workspace: String): Boolean {
        if (!isDraft(id) || currentConversation.value?.id != id) return false
        store.currentConversation.updateFocusedConversation(id) {
            it.copy(workspaceUri = workspace, workingDirectory = workspace.removePrefix("file://"))
        }
        return true
    }

    override fun selectConversation(id: String) {
        val profile = profileProvider()
        val key = SessionKey(profile = profile, provider = provider, conversationId = id)
        if (activeKey != key) clearProjection()
        activeKey = key
        _isLoadingConversation.value = true
        store.conversationError.value = null
        store.currentConversation.value = conversations.value.firstOrNull { it.id == id }
            ?: Conversation(
                id = id,
                title = provider.wire,
                sessionId = id,
                agent = kind,
                paseo = provider == ProviderId.PASEO,
                acpProvider = if (provider == ProviderId.ACP) "acp" else null,
            )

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
    ): Boolean = sendMessageWithAttachments(
        content = content,
        attachments = emptyList(),
        onNotSent = onNotSent,
        onAccepted = onAccepted,
    )

    fun sendMessageWithAttachments(
        content: String,
        attachments: List<ChatAttachment>,
        conversationId: String? = null,
        onNotSent: (String) -> Unit = {},
        onAccepted: (String) -> Unit = {},
    ): Boolean {
        val text = content.trim()
        if (text.isEmpty() && attachments.isEmpty()) return false
        val profile = profileProvider()
        val focused = currentConversation.value?.takeIf { it.toProviderId() == provider }
        val currentKey = activeKey?.takeIf { it.profile == profile && it.conversationId == focused?.id }
        if (conversationId.isNullOrBlank() && currentKey == null &&
            focused?.id?.let(::isDraft) != true) return false
        scope.launch {
            if (profile != profileProvider()) {
                onNotSent("The active storage profile changed")
                return@launch
            }
            val headers = extraHeadersProvider()
            val explicitKey = conversationId?.takeIf { it.isNotBlank() }?.let {
                SessionKey(profile = profile, provider = provider, conversationId = it)
            }
            val sessionAttachments = attachments.map { it.toSessionAttachment() }
            var initialTurnDispatched = false
            val key = explicitKey ?: currentKey ?: run {
                val resolvedCwd = (focused?.workingDirectory ?: focused?.workspaceUri?.removePrefix("file://"))
                    ?.takeIf { it.isNotBlank() }
                val created = client.createSession(
                    profile = profile,
                    provider = provider,
                    params = buildJsonObject {
                        if (_selectedModelId.value.isNotBlank()) put("model", _selectedModelId.value)
                        resolvedCwd?.let { put("cwd", it) }
                        if (provider == ProviderId.ACP) {
                            focused?.acpProvider?.takeIf { it.isNotBlank() }?.let { put("providerId", it) }
                        }
                        if (provider == ProviderId.PASEO) {
                            focused?.paseoProvider?.takeIf { it.isNotBlank() }?.let { put("provider", it) }
                            put("workspaceId", resolvedCwd ?: "default")
                            if (text.isNotEmpty()) put("initialPrompt", text)
                            if (sessionAttachments.isNotEmpty()) {
                                put("attachments", SessionRuntimeJson.encodeToJsonElement(sessionAttachments))
                            }
                            initialTurnDispatched = true
                        }
                    },
                    extraHeaders = headers,
                ).getOrElse { err ->
                    onNotSent(err.message ?: "Failed to create session")
                    return@launch
                }
                if (currentConversation.value?.id != focused?.id || profile != profileProvider()) {
                    onNotSent("The active conversation changed before sending")
                    return@launch
                }
                draftId = null
                activeKey = created.key
                store.currentConversation.value = Conversation(
                    id = created.key.conversationId,
                    title = text.ifEmpty { attachments.firstOrNull()?.name ?: provider.wire }.take(40),
                    modelId = _selectedModelId.value,
                    sessionId = created.key.conversationId,
                    agent = kind,
                    workspaceUri = focused?.workspaceUri.orEmpty(),
                    workingDirectory = focused?.workingDirectory,
                    paseo = provider == ProviderId.PASEO,
                    paseoProvider = if (provider == ProviderId.PASEO) focused?.paseoProvider else null,
                    acpProvider = if (provider == ProviderId.ACP) focused?.acpProvider ?: "acp" else null,
                )
                attachStream(created.key)
                applySnapshot(created)
                created.key
            }

            if (initialTurnDispatched) {
                onAccepted(key.conversationId)
                return@launch
            }

            client.sendTurn(
                key = key,
                input = JsonPrimitive(text),
                attachments = sessionAttachments,
                params = buildJsonObject {
                    if (_selectedModelId.value.isNotBlank()) put("model", _selectedModelId.value)
                },
                extraHeaders = headers,
            ).onSuccess {
                onAccepted(key.conversationId)
            }.onFailure { err ->
                if (err is CancellationException) throw err
                val msg = err.message ?: "Failed to send message"
                if (activeKey == key) store.conversationError.value = msg
                if ((err as? SessionCommandFailure)?.notAccepted == true) onNotSent(msg)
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

    override fun stopStreaming(conversation: Conversation) {
        val key = SessionKey(
            profile = profileProvider(),
            provider = conversation.toProviderId(),
            conversationId = conversation.id,
        )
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
        activeKey = null
        draftId = null
        lastSnapshot = null
        collectorJob?.cancel()
        collectorJob = null
        stream?.close()
        stream = null
    }

    override fun deleteConversation(id: String) {
        val key = SessionKey(profile = profileProvider(), provider = provider, conversationId = id)
        scope.launch {
            client.deleteSession(key, extraHeaders = extraHeadersProvider())
                .onSuccess {
                    _conversations.value = _conversations.value.filterNot { it.id == id }
                    if (activeKey?.conversationId == id) startNewChat()
                }
                .onFailure { err ->
                    store.conversationError.value = err.message
                }
        }
    }

    override fun forkConversation(id: String) {
        val key = SessionKey(profile = profileProvider(), provider = provider, conversationId = id)
        scope.launch {
            client.forkSession(key, extraHeaders = extraHeadersProvider())
                .onSuccess { forked ->
                    activeKey = forked.key
                    attachStream(forked.key)
                    applySnapshot(forked)
                    refreshSessions()
                }
                .onFailure { err ->
                    store.conversationError.value = err.message
                }
        }
    }

    override fun renameConversation(id: String, title: String) {
        val key = SessionKey(profile = profileProvider(), provider = provider, conversationId = id)
        scope.launch {
            client.renameSession(key, title = title, extraHeaders = extraHeadersProvider())
                .onSuccess {
                    _conversations.value = _conversations.value.map { row ->
                        if (row.id == id) row.copy(title = title) else row
                    }
                    if (store.currentConversation.value?.id == id) {
                        store.currentConversation.value = store.currentConversation.value?.copy(title = title)
                    }
                }
                .onFailure { err ->
                    store.conversationError.value = err.message
                }
        }
    }

    override fun setArchived(id: String, archived: Boolean) {
        val key = SessionKey(profile = profileProvider(), provider = provider, conversationId = id)
        scope.launch {
            client.archiveSession(key, archived = archived, extraHeaders = extraHeadersProvider())
                .onSuccess {
                    _conversations.value = _conversations.value.map { row ->
                        if (row.id == id) row.copy(archived = archived) else row
                    }
                }
                .onFailure { err ->
                    store.conversationError.value = err.message
                }
        }
    }

    fun compactConversation(id: String, params: JsonElement = JsonObject(emptyMap())) {
        val key = SessionKey(profile = profileProvider(), provider = provider, conversationId = id)
        scope.launch {
            client.compactSession(key, params = params, extraHeaders = extraHeadersProvider())
                .onFailure { err -> store.conversationError.value = err.message }
        }
    }

    fun revertConversation(id: String, params: JsonElement = JsonObject(emptyMap())) {
        val key = SessionKey(profile = profileProvider(), provider = provider, conversationId = id)
        scope.launch {
            client.revertSession(key, params = params, extraHeaders = extraHeadersProvider())
                .onFailure { err -> store.conversationError.value = err.message }
        }
    }

    fun dispatchNativeAction(id: String, action: String, params: JsonElement = JsonObject(emptyMap())) {
        val key = SessionKey(profile = profileProvider(), provider = provider, conversationId = id)
        scope.launch {
            client.nativeAction(key, action = action, params = params, extraHeaders = extraHeadersProvider())
                .onFailure { err -> store.conversationError.value = err.message }
        }
    }

    override fun retryConnections() {
        val key = activeKey ?: return
        stream?.close()
        attachStream(key)
    }

    override fun onAppForegrounded() {
        refreshSessions()
        val key = activeKey ?: return
        if (stream?.connected?.value != true) {
            attachStream(key)
        }
    }

    // --- AgentChatControlBackend ---

    override fun controls(conversationId: String): AgentChatControls? {
        val snap = lastSnapshot?.takeIf { it.key.conversationId == conversationId } ?: return null
        val connection = when {
            stream?.connected?.value == true -> AgentConnection.READY
            _isLoadingConversation.value -> AgentConnection.CONNECTING
            else -> AgentConnection.DISCONNECTED
        }
        val commands = ((snap.nativeExt as? JsonObject)?.get("slashCommands") as? JsonArray)
            ?.mapNotNull { elem ->
                val obj = elem as? JsonObject ?: return@mapNotNull null
                val name = (obj["name"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                AgentControlChoice(
                    id = name,
                    label = name,
                    description = (obj["description"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                    argumentHint = (obj["argumentHint"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                )
            }
            .orEmpty()
        val ctx = if (snap.contextState.maxTokens > 0L) {
            AgentContextUsage(used = snap.contextState.usedTokens, limit = snap.contextState.maxTokens)
        } else null
        return AgentChatControls(
            conversationId = conversationId,
            connection = connection,
            models = _availableModels.value,
            modelId = _selectedModelId.value,
            options = snap.configOptions.map { it.toAgentControl() },
            context = ctx,
            commands = commands,
            approval = snap.pendingApprovals.firstOrNull()?.toAgentApproval(),
            canSteer = snap.runState.phase == RunPhase.RUNNING,
            canSend = snap.runState.phase != RunPhase.CANCELLING,
        )
    }

    override fun connect(conversationId: String) {
        selectConversation(conversationId)
    }

    override fun sendPrompt(conversationId: String, content: String, attachments: List<ChatAttachment>): Boolean =
        sendMessageWithAttachments(content = content, attachments = attachments, conversationId = conversationId)

    override fun selectOption(conversationId: String, optionId: String, choiceId: String) {
        val key = SessionKey(profile = profileProvider(), provider = provider, conversationId = conversationId)
        scope.launch {
            client.setConfig(
                key = key,
                patch = buildJsonObject { put(optionId, choiceId) },
                extraHeaders = extraHeadersProvider(),
            )
        }
    }

    override fun answerApproval(conversationId: String, requestId: String, choiceId: String?) {
        val key = SessionKey(profile = profileProvider(), provider = provider, conversationId = conversationId)
        val result = choiceId?.let {
            buildJsonObject {
                put("choiceId", it)
                put("decision", it)
            }
        }
        val error = if (choiceId == null) {
            buildJsonObject { put("cancelled", true) }
        } else null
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

    // --- AgentMessageDeliveryBackend ---

    override fun localDeliveryMessages(conversationId: String): Flow<List<ChatMessage>> = flowOf(emptyList())

    override fun retryMessageDelivery(conversationId: String, messageId: String) {
        val text = store.messages.value.firstOrNull {
            it.conversationId == conversationId && it.id == messageId
        }?.content ?: return
        sendMessageWithAttachments(content = text, attachments = emptyList(), conversationId = conversationId)
    }

    fun close() {
        detach()
        scope.cancel()
    }

    private fun attachStream(key: SessionKey) {
        val existing = stream
        if (existing != null && existing.connected.value && existing.activeKey.profile == key.profile &&
            existing.switch(key)) return
        collectorJob?.cancel()
        existing?.close()
        stream = null
        collectorJob = scope.launch {
            val next = try {
                client.openStream(
                    initialKey = key,
                    extraHeaders = extraHeadersProvider(),
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (activeKey == key) store.conversationError.value = error.message
                return@launch
            }
            if (activeKey != key) {
                next.close()
                return@launch
            }
            stream = next
            next.snapshot.collect { snap ->
                if (snap != null && snap.key == activeKey) {
                    applySnapshot(snap)
                }
            }
        }
    }

    private fun applySnapshot(snap: SessionSnapshot) {
        val previous = lastSnapshot
        if (previous?.key == snap.key && previous.bridgeEpoch == snap.bridgeEpoch &&
            previous.revision > snap.revision) return
        lastSnapshot = snap
        store.messages.value = snap.messages.map { it.toChatMessage(snap.key.conversationId) }
        val run = snap.toAgentRunSnapshot()
        _runState.value = run
        _isStreaming.value = run.phase.isActive
        _contextState.value = snap.toContextWindowState()
        _sessionUsage.value = snap.toSessionUsageSummary()
        _pendingApprovals.value = snap.pendingApprovals
        _configOptions.value = snap.configOptions
        _nativeExt.value = snap.nativeExt
        extractModels(snap)
        if (snap.runState.error != null) {
            store.conversationError.value = snap.runState.error
        }
    }

    private fun clearProjection() {
        lastSnapshot = null
        store.messages.value = emptyList()
        _isStreaming.value = false
        _runState.value = AgentRunSnapshot.IDLE
        _contextState.value = ContextWindowState.EMPTY
        _sessionUsage.value = SessionUsageSummary.EMPTY
        _pendingApprovals.value = emptyList()
        _configOptions.value = emptyList()
        _nativeExt.value = JsonNull
    }

    private fun extractModels(snap: SessionSnapshot) {
        val modelOption = snap.configOptions.firstOrNull {
            it.category.equals("model", ignoreCase = true) || it.id.equals("model", ignoreCase = true)
        }
        if (modelOption != null) {
            (modelOption.value as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }?.let {
                _selectedModelId.value = it
            }
            val parsed = modelOption.choices.mapNotNull { elem ->
                when (elem) {
                    is JsonPrimitive -> elem.contentOrNull?.let { AiModel(id = it, displayName = it) }
                    is JsonObject -> {
                        val id = (elem["id"] as? JsonPrimitive)?.contentOrNull
                            ?: (elem["value"] as? JsonPrimitive)?.contentOrNull
                            ?: return@mapNotNull null
                        val name = (elem["label"] as? JsonPrimitive)?.contentOrNull
                            ?: (elem["name"] as? JsonPrimitive)?.contentOrNull
                            ?: id
                        AiModel(
                            id = id,
                            displayName = name,
                            description = (elem["description"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                        )
                    }
                    else -> null
                }
            }
            if (parsed.isNotEmpty()) {
                _availableModels.value = parsed
            }
        }
    }
}
