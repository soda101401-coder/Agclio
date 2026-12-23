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
    private val connectionIdentity: () -> Pair<String, String?> = { "" to null },
    private val preparePaseoSession: (suspend () -> String?)? = null,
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
    private class Route(val profile: String, val scope: String, @Volatile var generation: String?)
    private class Focus(val key: SessionKey, val route: Route)

    private var focus: Focus? = null
    private var streamRoute: Route? = null
    private var streamAttempt: Any? = null
    private var catalogRoute: Route? = null
    private var catalogAttempt: Any? = null
    private val activeKey: SessionKey? get() = focus?.takeIf(::isCurrentFocus)?.key

    private fun currentRoute(): Route {
        val (scope, generation) = connectionIdentity()
        return Route(profileProvider(), scope, generation)
    }

    private fun isCurrentRoute(route: Route): Boolean {
        val (scope, generation) = connectionIdentity()
        if (route.scope != scope || route.profile != profileProvider()) return false
        // Before first host startup no generation exists. Bind once, rather than
        // treating the initial on-demand startup as a connection replacement.
        return synchronized(route) {
            if (route.generation == null) route.generation = generation
            route.generation == generation
        }
    }

    private fun isCurrentFocus(owner: Focus): Boolean = focus === owner && isCurrentRoute(owner.route)

    private suspend fun sessionCommandHeaders(): Map<String, String> {
        val runtimeId = preparePaseoSession?.invoke()
        val headers = extraHeadersProvider()
        return if (runtimeId == null) headers else headers + (AgclioSessionClient.INSTANCE_ID_HEADER to runtimeId)
    }

    private fun selectFocus(key: SessionKey, route: Route): Focus {
        if (focus?.key != key || focus?.route?.let(::isCurrentRoute) != true) clearProjection()
        return Focus(key, route).also { focus = it }
    }
    private var draftId: String? = null
    private var lastSnapshot: SessionSnapshot? = null

    fun agyHubRuntimeId(conversationId: String): String? {
        val owner = focus ?: return null
        if (provider != ProviderId.AGY || owner.key.conversationId != conversationId || !isCurrentFocus(owner)) return null
        val snapshot = lastSnapshot?.takeIf { it.key == owner.key } ?: return null
        val native = (snapshot.nativeExt as? JsonObject)?.get("agyHub") as? JsonObject
        return (native?.get("runtimeId") as? JsonPrimitive)?.contentOrNull
            ?.takeIf { it.isNotBlank() && lastSnapshot === snapshot && isCurrentFocus(owner) }
    }

    fun refreshSessions() {
        val route = currentRoute()
        val attempt = Any().also { catalogAttempt = it }
        if (catalogRoute?.let(::isCurrentRoute) != true) _conversations.value = emptyList()
        scope.launch {
            if (!isCurrentRoute(route)) return@launch
            client.listSessions(profile = route.profile, provider = provider, extraHeaders = extraHeadersProvider())
                .onSuccess { rows ->
                    if (isCurrentRoute(route) && catalogAttempt === attempt) {
                        catalogRoute = route
                        _conversations.value = rows.map { it.toConversation() }
                    }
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
        paseoWorkspaceId: String? = null,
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
            paseoWorkspaceId = if (provider == ProviderId.PASEO) paseoWorkspaceId else null,
            acpProvider = if (provider == ProviderId.ACP) acpProvider ?: "acp" else null,
        )
        store.currentConversation.value = draft
        clearProjection()
        _isLoadingConversation.value = false
        store.conversationError.value = null
    }

    fun isDraft(id: String): Boolean = id == draftId

    fun selectDraftWorkspace(id: String, workspace: String): Boolean {
        if (!isDraft(id) || currentConversation.value?.id != id) return false
        store.currentConversation.updateFocusedConversation(id) {
            val cwd = workspace.removePrefix("file://")
            it.copy(
                workspaceUri = workspace,
                workingDirectory = cwd,
                paseoWorkspaceId = if (it.workingDirectory == cwd) it.paseoWorkspaceId else null,
            )
        }
        return true
    }

    override fun selectConversation(id: String) {
        val route = currentRoute()
        val key = SessionKey(profile = route.profile, provider = provider, conversationId = id)
        val owner = selectFocus(key, route)
        _isLoadingConversation.value = true
        store.conversationError.value = null
        store.currentConversation.value = conversations.value
            .takeIf { catalogRoute?.let(::isCurrentRoute) == true }?.firstOrNull { it.id == id }
            ?: Conversation(
                id = id,
                title = provider.wire,
                sessionId = id,
                agent = kind,
                paseo = provider == ProviderId.PASEO,
                acpProvider = if (provider == ProviderId.ACP) "acp" else null,
            )

        attachStream(owner)
        scope.launch {
            if (!isCurrentFocus(owner)) return@launch
            val headers = try {
                sessionCommandHeaders()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (isCurrentFocus(owner)) {
                    store.conversationError.value = failure.message
                    _isLoadingConversation.value = false
                }
                return@launch
            }
            if (!isCurrentFocus(owner)) return@launch
            client.resumeSession(key, extraHeaders = headers)
                .onSuccess { snap ->
                    if (isCurrentFocus(owner) && snap.key == owner.key &&
                        (stream?.snapshot?.value?.takeIf { it.key == owner.key }?.let {
                            it.bridgeEpoch != snap.bridgeEpoch
                        } != true)) applySnapshot(snap)
                }
                .onFailure { err ->
                    if (err is CancellationException) throw err
                    if (isCurrentFocus(owner)) store.conversationError.value = err.message
                }
            if (isCurrentFocus(owner)) _isLoadingConversation.value = false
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
        paseoTurnBehavior: String? = null,
        onNotSent: (String) -> Unit = {},
        onAccepted: (String) -> Unit = {},
    ): Boolean {
        val text = content.trim()
        if (text.isEmpty() && attachments.isEmpty()) return false
        val route = currentRoute()
        val profile = route.profile
        val originalFocus = focus
        val focused = currentConversation.value?.takeIf { it.toProviderId() == provider }
        val currentKey = activeKey?.takeIf { it.profile == profile && it.conversationId == focused?.id }
        if (conversationId.isNullOrBlank() && currentKey == null &&
            focused?.id?.let(::isDraft) != true) return false
        scope.launch {
            if (!isCurrentRoute(route)) {
                onNotSent("The active storage profile changed")
                return@launch
            }
            val headers = try {
                sessionCommandHeaders()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (isCurrentRoute(route)) onNotSent(failure.message ?: "Paseo local service could not start")
                return@launch
            }
            if (!isCurrentRoute(route) || (preparePaseoSession != null && conversationId.isNullOrBlank() &&
                    (focus !== originalFocus || currentConversation.value?.id != focused?.id))) {
                onNotSent("The active conversation changed before sending")
                return@launch
            }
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
                            focused?.paseoWorkspaceId?.takeIf(String::isNotBlank)?.let { put("workspaceId", it) }
                            if (text.isNotEmpty()) put("initialPrompt", text)
                            if (sessionAttachments.isNotEmpty()) {
                                put("attachments", SessionRuntimeJson.encodeToJsonElement(sessionAttachments))
                            }
                            initialTurnDispatched = true
                        }
                    },
                    extraHeaders = headers,
                ).getOrElse { err ->
                    if (err is CancellationException) throw err
                    if (isCurrentRoute(route)) onNotSent(err.message ?: "Failed to create session")
                    return@launch
                }
                if (!isCurrentRoute(route)) return@launch
                if (currentConversation.value?.id != focused?.id || focus !== originalFocus) {
                    if (!initialTurnDispatched) onNotSent("The active conversation changed before sending")
                    else onAccepted(created.key.conversationId)
                    return@launch
                }
                if (created.key.profile != route.profile || created.key.provider != provider) return@launch
                draftId = null
                val owner = selectFocus(created.key, route)
                val paseoMetadata = (created.nativeExt as? JsonObject)?.takeIf { provider == ProviderId.PASEO }
                val createdCwd = (paseoMetadata?.get("cwd") as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)
                val createdWorkspace = (paseoMetadata?.get("workspaceId") as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)
                store.currentConversation.value = Conversation(
                    id = created.key.conversationId,
                    title = text.ifEmpty { attachments.firstOrNull()?.name ?: provider.wire }.take(40),
                    modelId = _selectedModelId.value,
                    sessionId = created.key.conversationId,
                    agent = kind,
                    workspaceUri = focused?.workspaceUri?.takeIf(String::isNotBlank) ?: createdCwd.orEmpty(),
                    workingDirectory = createdCwd ?: focused?.workingDirectory,
                    paseo = provider == ProviderId.PASEO,
                    paseoProvider = if (provider == ProviderId.PASEO) focused?.paseoProvider else null,
                    paseoWorkspaceId = if (provider == ProviderId.PASEO) createdWorkspace ?: focused?.paseoWorkspaceId else null,
                    acpProvider = if (provider == ProviderId.ACP) focused?.acpProvider ?: "acp" else null,
                )
                attachStream(owner)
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
                    if (provider == ProviderId.PASEO) {
                        paseoTurnBehavior?.let { put("activeTurnBehavior", it) }
                    }
                },
                extraHeaders = headers,
            ).onSuccess {
                if (isCurrentRoute(route)) onAccepted(key.conversationId)
            }.onFailure { err ->
                if (err is CancellationException) throw err
                if (!isCurrentRoute(route)) return@onFailure
                val msg = err.message ?: "Failed to send message"
                if (focus?.let { it === originalFocus && it.key == key } == true) store.conversationError.value = msg
                if ((err as? SessionCommandFailure)?.notAccepted == true) onNotSent(msg)
            }
        }
        return true
    }

    suspend fun createPaseoSession(parentId: String, params: JsonObject): Result<SessionSnapshot> {
        val parent = currentConversation.value
        val owner = focus?.takeIf {
            parent?.id == parentId && parent.toProviderId() == ProviderId.PASEO &&
                it.key.provider == ProviderId.PASEO && it.key.conversationId == parentId && isCurrentFocus(it)
        } ?: return Result.failure(SessionCommandFailure("The active Paseo parent changed", "notDispatched"))
        val request = JsonObject(params + ("callerAgentId" to JsonPrimitive(owner.key.conversationId)))
        return client.createSession(owner.key.profile, owner.key.provider, request, extraHeadersProvider())
            .mapCatching { created ->
                check(created.key.profile == owner.key.profile && created.key.provider == owner.key.provider) {
                    "Paseo returned a child outside its parent routing scope"
                }
                created
            }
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

    fun respondCurrentApproval(
        conversationId: String,
        approval: ApprovalItem,
        result: JsonElement? = null,
        error: JsonElement? = null,
        onAccepted: () -> Unit = {},
        onFailure: (String) -> Unit = {},
    ): Boolean = respondApproval(
        requestId = approval.requestId,
        result = result,
        error = error,
        expectedConversationId = conversationId,
        onFailure = onFailure,
        expectedApproval = approval,
        onAccepted = onAccepted,
    )

    fun respondApproval(requestId: String, result: JsonElement? = null, error: JsonElement? = null,
        expectedConversationId: String? = null, onFailure: (String) -> Unit = {},
    ): Boolean = respondApproval(requestId, result, error, expectedConversationId, onFailure, null)

    private fun respondApproval(
        requestId: String,
        result: JsonElement?,
        error: JsonElement?,
        expectedConversationId: String?,
        onFailure: (String) -> Unit,
        expectedApproval: ApprovalItem?,
        onAccepted: () -> Unit = {},
    ): Boolean {
        val owner = focus ?: return false
        val epoch = expectedApproval?.let { lastSnapshot?.takeIf { it.key == owner.key }?.bridgeEpoch }
        fun responseScopeCurrent(): Boolean = isCurrentFocus(owner) &&
            (epoch == null || lastSnapshot?.takeIf { it.key == owner.key }?.bridgeEpoch == epoch)
        fun stillCurrent(): Boolean = responseScopeCurrent() &&
            (expectedConversationId == null || owner.key.conversationId == expectedConversationId) &&
            (expectedApproval == null ||
                lastSnapshot?.takeIf { it.key == owner.key }?.pendingApprovals?.any { it === expectedApproval } == true)
        if (!stillCurrent()) return false
        scope.launch {
            if (!stillCurrent()) return@launch
            client.respondApproval(
                key = owner.key,
                requestId = requestId,
                result = result,
                error = error,
                extraHeaders = extraHeadersProvider(),
            ).onSuccess { if (responseScopeCurrent()) onAccepted() }.onFailure { err ->
                if (err is CancellationException) throw err
                if (responseScopeCurrent()) onFailure(err.message ?: "Failed to respond to approval")
            }
        }
        return true
    }

    fun updateConfig(patch: JsonElement) {
        val key = activeKey ?: return
        scope.launch {
            client.setConfig(key = key, patch = patch, extraHeaders = extraHeadersProvider())
        }
    }

    override fun detach() {
        focus = null
        draftId = null
        lastSnapshot = null
        closeStream()
    }

    override fun deleteConversation(id: String) {
        val route = currentRoute()
        val owner = focus
        val key = SessionKey(profile = route.profile, provider = provider, conversationId = id)
        scope.launch {
            if (!isCurrentRoute(route)) return@launch
            client.deleteSession(key, extraHeaders = extraHeadersProvider())
                .onSuccess {
                    if (!isCurrentRoute(route)) return@onSuccess
                    _conversations.value = _conversations.value.filterNot { it.id == id }
                    if (focus === owner && activeKey == key) startNewChat()
                }
                .onFailure { err ->
                    if (err is CancellationException) throw err
                    if (isCurrentRoute(route) && focus === owner) store.conversationError.value = err.message
                }
        }
    }

    override fun forkConversation(id: String) {
        val route = currentRoute()
        val owner = focus
        val originalDraft = draftId
        val key = SessionKey(profile = route.profile, provider = provider, conversationId = id)
        scope.launch {
            if (!isCurrentRoute(route)) return@launch
            client.forkSession(key, extraHeaders = extraHeadersProvider())
                .onSuccess { forked ->
                    if (!isCurrentRoute(route)) return@onSuccess
                    if (focus === owner && draftId == originalDraft &&
                        forked.key.profile == route.profile && forked.key.provider == provider) {
                        val next = selectFocus(forked.key, route)
                        attachStream(next)
                        applySnapshot(forked)
                    }
                    refreshSessions()
                }
                .onFailure { err ->
                    if (err is CancellationException) throw err
                    if (isCurrentRoute(route) && focus === owner) store.conversationError.value = err.message
                }
        }
    }

    override fun renameConversation(id: String, title: String) {
        val route = currentRoute()
        val owner = focus
        val key = SessionKey(profile = route.profile, provider = provider, conversationId = id)
        scope.launch {
            if (!isCurrentRoute(route)) return@launch
            client.renameSession(key, title = title, extraHeaders = extraHeadersProvider())
                .onSuccess {
                    if (!isCurrentRoute(route)) return@onSuccess
                    _conversations.value = _conversations.value.map { row ->
                        if (row.id == id) row.copy(title = title) else row
                    }
                    if (focus === owner && activeKey == key) {
                        store.currentConversation.value = store.currentConversation.value?.copy(title = title)
                    }
                }
                .onFailure { err ->
                    if (err is CancellationException) throw err
                    if (isCurrentRoute(route) && focus === owner) store.conversationError.value = err.message
                }
        }
    }

    override fun setArchived(id: String, archived: Boolean) {
        val route = currentRoute()
        val owner = focus
        val key = SessionKey(profile = route.profile, provider = provider, conversationId = id)
        scope.launch {
            if (!isCurrentRoute(route)) return@launch
            client.archiveSession(key, archived = archived, extraHeaders = extraHeadersProvider())
                .onSuccess {
                    if (!isCurrentRoute(route)) return@onSuccess
                    _conversations.value = _conversations.value.map { row ->
                        if (row.id == id) row.copy(archived = archived) else row
                    }
                }
                .onFailure { err ->
                    if (err is CancellationException) throw err
                    if (isCurrentRoute(route) && focus === owner) store.conversationError.value = err.message
                }
        }
    }

    fun compactConversation(
        id: String,
        params: JsonElement = JsonObject(emptyMap()),
        onFailure: (String) -> Unit = {},
    ): Boolean {
        val owner = focus?.takeIf { it.key.conversationId == id && isCurrentFocus(it) } ?: return false
        scope.launch {
            if (!isCurrentFocus(owner)) return@launch
            client.compactSession(owner.key, params = params, extraHeaders = extraHeadersProvider())
                .onFailure { err ->
                    if (err is CancellationException) throw err
                    if (!isCurrentFocus(owner)) return@onFailure
                    val message = err.message ?: "Failed to compact session"
                    store.conversationError.value = message
                    onFailure(message)
                }
        }
        return true
    }

    fun revertConversation(id: String, params: JsonElement = JsonObject(emptyMap())) {
        val route = currentRoute()
        val owner = focus
        val key = SessionKey(profile = route.profile, provider = provider, conversationId = id)
        scope.launch {
            if (!isCurrentRoute(route)) return@launch
            client.revertSession(key, params = params, extraHeaders = extraHeadersProvider())
                .onFailure { err ->
                    if (err is CancellationException) throw err
                    if (isCurrentRoute(route) && focus === owner) store.conversationError.value = err.message
                }
        }
    }

    fun dispatchNativeAction(id: String, action: String, params: JsonElement = JsonObject(emptyMap())) {
        val route = currentRoute()
        val owner = focus
        val key = SessionKey(profile = route.profile, provider = provider, conversationId = id)
        scope.launch {
            if (!isCurrentRoute(route)) return@launch
            client.nativeAction(key, action = action, params = params, extraHeaders = extraHeadersProvider())
                .onFailure { err ->
                    if (err is CancellationException) throw err
                    if (isCurrentRoute(route) && focus === owner) store.conversationError.value = err.message
                }
        }
    }

    override fun retryConnections() {
        val owner = reconnectFocus() ?: return
        closeStream()
        attachStream(owner)
    }

    override fun onAppForegrounded() {
        refreshSessions()
        val owner = reconnectFocus() ?: return
        if (stream?.connected?.value != true || streamRoute?.let(::isCurrentRoute) != true) attachStream(owner)
    }

    // --- AgentChatControlBackend ---

    override fun controls(conversationId: String): AgentChatControls? {
        val snap = lastSnapshot?.takeIf { it.key == activeKey && it.key.conversationId == conversationId } ?: return null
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

    private fun reconnectFocus(): Focus? {
        val owner = focus ?: return null
        if (isCurrentFocus(owner)) return owner
        val route = currentRoute()
        // A new local Host can replay the same profile's persisted session.
        // A changed account/endpoint/profile must be selected explicitly instead.
        if (route.profile != owner.route.profile || route.scope != owner.route.scope ||
            owner.route.generation == null || route.generation == null) return null
        return selectFocus(owner.key, route)
    }

    private fun closeStream() {
        streamAttempt = null
        streamRoute = null
        collectorJob?.cancel()
        collectorJob = null
        stream?.close()
        stream = null
    }

    private fun attachStream(owner: Focus) {
        val existing = stream
        // A → B → A must not reuse a subscription that can still deliver the
        // first A's late frames. Reuse only while the selected key is unchanged.
        if (existing != null && streamRoute?.let(::isCurrentRoute) == true &&
            existing.activeKey == owner.key && existing.connected.value) return

        closeStream()
        val attempt = Any().also { streamAttempt = it }
        collectorJob = scope.launch {
            if (!isCurrentFocus(owner)) return@launch
            val next = try {
                client.openStream(
                    initialKey = owner.key,
                    extraHeaders = extraHeadersProvider(),
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (isCurrentFocus(owner) && streamAttempt === attempt) store.conversationError.value = error.message
                return@launch
            }
            if (!isCurrentFocus(owner) || streamAttempt !== attempt) {
                next.close()
                return@launch
            }
            stream = next
            streamRoute = owner.route
            next.snapshot.collect { snap ->
                val current = focus
                if (snap != null && current != null && snap.key == current.key && isCurrentRoute(owner.route) &&
                    isCurrentFocus(current) && streamAttempt === attempt && stream === next) {
                    applySnapshot(snap)
                }
            }
        }
    }

    private fun applySnapshot(incoming: SessionSnapshot) {
        val previous = lastSnapshot
        val sameApprovalScope = previous?.key == incoming.key && previous.bridgeEpoch == incoming.bridgeEpoch
        if (sameApprovalScope && previous.revision > incoming.revision) return
        // Equal StateFlow values retain their published DTOs; reply admission tests identity.
        val published = _pendingApprovals.value
        val snap = if (sameApprovalScope && published !== incoming.pendingApprovals && published == incoming.pendingApprovals) incoming.copy(pendingApprovals = published) else incoming
        lastSnapshot = snap
        val agyApprovals = if (snap.key.provider == ProviderId.AGY) {
            snap.pendingApprovals.associateBy(ApprovalItem::requestId)
        } else null
        store.messages.value = snap.messages.map { it.toChatMessage(snap.key.conversationId, agyApprovals) }
        val run = snap.toAgentRunSnapshot()
        _runState.value = run
        _isStreaming.value = run.phase.isActive
        _contextState.value = snap.toContextWindowState()
        _sessionUsage.value = snap.toSessionUsageSummary()
        if (!sameApprovalScope) _pendingApprovals.value = emptyList()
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
