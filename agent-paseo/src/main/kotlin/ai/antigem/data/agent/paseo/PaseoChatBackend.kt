package ai.antigem.data.agent.paseo

import android.app.Application
import android.content.ComponentCallbacks2
import ai.antigem.data.agent.AgentChatOptionsBackend
import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentControlBinding
import ai.antigem.data.agent.AgentControlRequest
import ai.antigem.data.agent.AgentControlChoice
import ai.antigem.data.agent.ChatSessionStore
import ai.antigem.data.local.LocalAgentLifecycleSignal
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.remote.SlashCommandItem
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.ModelQuota
import ai.antigem.domain.model.QueuedMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.ConcurrentHashMap

enum class PaseoStartupPhase { IDLE, STARTING, CONNECTING, INITIALIZING, READY, FAILED }

/** Paseo daemon owns agent execution; this class only adapts its timeline to AntiGem chat state. */
class PaseoChatBackend(
    internal val app: Application,
    internal val scope: CoroutineScope,
    internal val store: ChatSessionStore,
    // APP supplies its existing attachment storage; the Paseo module stays independent of core-bridge.
    internal val retainAttachments: (String, String, String, List<ChatAttachment>) -> Unit = { _, _, _, _ -> },
    internal val restoreAttachments: (String, String, String) -> List<ChatAttachment> = { _, _, _ -> emptyList() },
    internal val discardAttachments: (List<ChatAttachment>) -> Unit = {},
    internal val releaseAttachments: (String, String, String) -> Unit = { _, _, _ -> }
) : AgentChatOptionsBackend {
    internal val client = PaseoDaemonClient(app)
    internal val localDaemon = PaseoLocalDaemonAccess(app)
    internal val _localService = PaseoManagedInstallation.status
    val localService = combine(_localService, RuntimeEnvironments.observeCurrent(app)) { states, target ->
        states[target.id] ?: PaseoLocalServiceStatus(runtimeId = target.id)
    }.stateIn(scope, SharingStarted.Eagerly, PaseoLocalServiceStatus(runtimeId = RuntimeEnvironments.current(app).id))

    internal val connectionPreferences = PaseoConnectionPreferences(app)

    internal val _conversations = MutableStateFlow<List<Conversation>>(emptyList())
    val conversations = _conversations.asStateFlow()
    internal val _teamDirectoryReady = MutableStateFlow(false)
    val teamDirectoryReady = _teamDirectoryReady.asStateFlow()
    internal val _workspaces = MutableStateFlow<List<PaseoWorkspace>>(emptyList())
    val workspaces = _workspaces.asStateFlow()
    internal val _hosts = MutableStateFlow<List<PaseoHost>>(emptyList())
    val hosts = _hosts.asStateFlow()
    internal val _error = MutableStateFlow<String?>(null)
    val error = _error.asStateFlow()
    internal val _submissions = MutableStateFlow<Map<String, PaseoSubmission>>(emptyMap())
    val submissions = _submissions.asStateFlow()
    /** Queued messages confirmed by Paseo Daemon (`deliveryStatus == "queued"`), scoped to active session & Host. */
    val queuedMessages = combine(store.currentConversation, _submissions) { conv, map ->
        val activeId = conv?.takeIf { it.paseo }?.id ?: return@combine emptyList()
        val activeServer = client.serverId
        map.values
            .filter {
                it.conversationId == activeId &&
                    it.queued &&
                    !it.failed &&
                    (activeServer == null || it.serverId == null || it.serverId == activeServer)
            }
            .sortedBy { it.createdAt }
            .map {
                QueuedMessage(
                    id = it.id,
                    text = it.text,
                    attachmentCount = it.attachments.size,
                    canSendNow = it.nativeQueueId != null && client.serverInfo?.features?.contains("agentMessageQueue") == true && !it.queueOperation,
                    canDelete = it.nativeQueueId != null && client.serverInfo?.features?.contains("agentMessageQueue") == true && !it.queueOperation,
                    isPending = !it.accepted || it.queueOperation
                )
            }
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())
    /** Invoked when a temporary `paseo-draft:<uuid>` session is promoted to a formal Daemon `agentId`. */
    var onDraftPromoted: ((draftId: String, formalId: String) -> Unit)? = null
    internal val _usage = MutableStateFlow<Map<String, PaseoChatUsage>>(emptyMap())
    val usage = _usage.asStateFlow()
    internal val _connected = MutableStateFlow(false)
    val connected = _connected.asStateFlow()
    internal val _permissions = MutableStateFlow<Map<String, PaseoPermission>>(emptyMap())
    val permissions = _permissions.asStateFlow()
    internal val submittedPermissions = java.util.concurrent.ConcurrentHashMap<String, Any>()
    internal val turnPhases = MutableStateFlow<Map<String, AgentRunSnapshot>>(emptyMap())
    val isStreaming = combine(store.currentConversation, conversations, turnPhases) { conv, listed, phases ->
        conv?.takeIf { it.paseo }?.id?.let { id ->
            listed.firstOrNull { it.id == id }?.isRunning ?: (phases[id]?.isActive == true)
        } ?: false
    }.stateIn(scope, SharingStarted.Eagerly, false)
    val runStates = combine(conversations, permissions, turnPhases, connected) { conversations, permissions, phases, connected ->
        val awaitingPermission = permissions.values.mapTo(HashSet()) { it.agentId }
        conversations.associate { conversation ->
            val turn = phases[conversation.id]
            val turnPhase = turn?.phase?.takeUnless { it == AgentRunPhase.IDLE } ?: when (conversation.runStatus) {
                "initializing" -> AgentRunPhase.WAITING_MODEL
                "error" -> AgentRunPhase.FAILED
                "closed" -> AgentRunPhase.INTERRUPTED
                else -> if (conversation.isRunning) AgentRunPhase.GENERATING else AgentRunPhase.IDLE
            }
            val phase = when {
                turnPhase.isTerminal -> turnPhase
                !connected && turnPhase.isActive -> AgentRunPhase.RECONNECTING
                conversation.id in awaitingPermission -> AgentRunPhase.WAITING_APPROVAL
                else -> turnPhase
            }
            conversation.id to AgentRunSnapshot(
                conversationId = conversation.id,
                agent = conversation.agent,
                phase = phase,
                updatedAtMs = conversation.updatedAt,
                turnId = turn?.turnId,
                startedAtMs = turn?.startedAtMs,
                terminalConfirmed = turn?.phase == phase && turn?.terminalConfirmed == true,
            )
        }
    }.stateIn(scope, SharingStarted.Eagerly, emptyMap())

    internal val _connectionConfig = MutableStateFlow(connectionPreferences.load())
    val connectionConfig = _connectionConfig.asStateFlow()
    internal val _providers = MutableStateFlow<List<PaseoProvider>>(emptyList())
    val providers = _providers.asStateFlow()
    internal val _profiles = MutableStateFlow<List<PaseoAgentProfile>>(emptyList())
    val profiles = _profiles.asStateFlow()
    internal val _diagnostic = MutableStateFlow<PaseoDiagnostic?>(null)
    val diagnostic = _diagnostic.asStateFlow()
    internal val _activities = MutableStateFlow<Map<String, PaseoAgentActivity>>(emptyMap())
    val activities = _activities.asStateFlow()
    internal val _slashCommands = MutableStateFlow<List<SlashCommandItem>>(emptyList())
    val slashCommands = _slashCommands.asStateFlow()
    internal var slashCommandsJob: Job? = null
    data class SessionControls(
        val model: String?,
        val modeId: String?,
        val thinkingOptionId: String?,
        val modeChoices: List<AgentControlChoice>,
        val options: List<PaseoOptionControl> = emptyList(),
    ) {
        val availableModes: Set<String> get() = modeChoices.mapTo(mutableSetOf()) { it.id }
    }
    internal val _sessionControls = MutableStateFlow<Map<String, SessionControls>>(emptyMap())
    val sessionControls = _sessionControls.asStateFlow()

    internal data class DraftControlsKey(
        val id: String, val provider: String, val model: String, val cwd: String,
        val config: PaseoConnectionConfig
    )


    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    internal val draftProviderControls by lazy {
        combine(store.currentConversation, connectionConfig, connected) { conv, config, online ->
            if (online) draftControlsKey(conv, config) else null
        }.distinctUntilChanged().flatMapLatest { key ->
            flow<Pair<DraftControlsKey, List<PaseoOptionControl>>?> {
                emit(null)
                if (key != null) {
                    try {
                        val controls = readDefaultProviderControls(key.provider, key.model, key.cwd)
                        emit(key to controls)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // Do not fabricate options when discovery fails or is unsupported.
                    }
                }
            }
        }.stateIn(scope, SharingStarted.WhileSubscribed(0, 0), null)
    }

    internal val selection get() = _connectionConfig.value.selection
    internal var currentId: String? = null
    internal class TimelineReplica {
        @Volatile var lastAccessedAtMs: Long = System.currentTimeMillis()
        var position: PaseoTimelinePosition? = null
        var generation = 0L
        var recovering = false
        var revision = 0L
        var publishedRevision = -1L
        @Volatile var publishedMessages: List<ChatMessage> = emptyList()
        val messages = mutableListOf<ChatMessage>()
        val pending = ArrayDeque<PaseoTimelineRow>()
    }
    internal val timelineReplicas = ConcurrentHashMap<String, TimelineReplica>()
    internal val dirtyTimelines = ConcurrentHashMap.newKeySet<String>()
    internal val timelinePublications = Channel<Unit>(Channel.CONFLATED)
    @Volatile internal var reconnecting = false
    @Volatile private var closed = false
    private var reconnectJob: Job? = null
    internal val syncMutex = Mutex()
    internal val coreMutex = Mutex()
    internal val orchestrationMutex = Mutex()
    internal val workspaceMutex = Mutex()
    internal val _startupPhase = MutableStateFlow(PaseoStartupPhase.IDLE)
    val startupPhase = _startupPhase.asStateFlow()
    internal val _startupError = MutableStateFlow<String?>(null)
    val startupError = _startupError.asStateFlow()
    internal val _toolsInjected = MutableStateFlow<Boolean?>(null)
    val toolsInjected = _toolsInjected.asStateFlow()
    internal var readyServerId: String? = null
    internal var readyCwd: String? = null
    internal var startupJob: Job? = null
    internal val _connectionTest = MutableStateFlow<PaseoConnectionTest?>(null)
    val connectionTest = _connectionTest.asStateFlow()
    internal var connectionTestJob: Job? = null
    internal var directoryDetailsJob: Job? = null
    internal val timelineRefreshes = Channel<String>(Channel.CONFLATED)
    internal val legacyTimelineRefreshes = Channel<String>(Channel.CONFLATED)

    init {
        client.onMessage = onMessage@{ message ->
            val messageType = message.optString("type")
            val payload = message.optJSONObject("payload") ?: return@onMessage
            if (messageType == "agent_status") {
                payload.optJSONObject("info")?.let { applySnapshot(it) }
            } else if (messageType == "agent.timeline.replacement") {
                val id = payload.optString("agentId")
                timelineReplicas[id]?.let { replica -> synchronized(replica) {
                    replica.generation++
                    replica.position = null
                    replica.pending.clear()
                } }
                if (store.currentConversation.value?.id == id) timelineRefreshes.trySend(id)
            } else if (messageType == "agent_stream") {
                val id = payload.optString("agentId")
                val event = payload.optJSONObject("event")
                when (event?.optString("type")) {
                    "permission_requested" -> {
                        val request = event.optJSONObject("request")
                        val server = client.serverId
                        if (server != null && request != null && request.optString("id").isNotBlank()) {
                            val permission = pendingPermission(id, request, server)
                            _permissions.update { it + (permission.key to permission) }
                        }
                    }
                    "permission_resolved" -> {
                        val requestId = event.optString("requestId")
                        _permissions.update { it - "$id:$requestId" }
                        client.serverId?.let { submittedPermissions.remove("$it:$id:$requestId") }
                    }
                    "turn_started" -> applyTurnPhase(id, AgentRunPhase.GENERATING, event)
                    "turn_completed", "turn_failed", "turn_canceled" -> {
                        val phase = when (event.optString("type")) {
                            "turn_failed" -> AgentRunPhase.FAILED
                            "turn_canceled" -> AgentRunPhase.CANCELED
                            else -> AgentRunPhase.COMPLETED
                        }
                        if (applyTurnPhase(id, phase, event)) {
                            finishTimelineTurn(id)
                            if (phase == AgentRunPhase.COMPLETED) updateUsage(id, event.optJSONObject("usage"))
                        }
                    }
                }
                if (event?.optString("type") == "timeline" && store.currentConversation.value?.id == id) {
                    acceptTimelineEvent(id, payload, event)
                }
            }
        }
        client.onDisconnected = { reason ->
            submittedPermissions.clear()
            _permissions.value = emptyMap()
            turnPhases.update { phases ->
                phases.mapValues { (_, snapshot) ->
                    if (snapshot.isActive) snapshot.copy(phase = AgentRunPhase.RECONNECTING, terminalConfirmed = false) else snapshot
                }
            }
            for (replica in timelineReplicas.values) synchronized(replica) {
                replica.generation++
                replica.pending.clear()
            }
            _connected.value = false
            _providers.value = emptyList()
            _toolsInjected.value = null
            _startupError.value = reason
            _startupPhase.value = PaseoStartupPhase.FAILED
            _error.value = reason
            if (!reconnecting && !closed) {
                reconnecting = true
                reconnectJob?.cancel()
                reconnectJob = scope.launch {
                    var waitMs = 1_000L
                    try {
                        while (reconnecting && !closed) {
                            kotlinx.coroutines.delay(waitMs)
                            if (!reconnecting || closed) break
                            try {
                                syncAgents()
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                // Keep retrying with capped backoff while backend is active.
                            }
                            if (client.connected || _error.value == null) {
                                break
                            }
                            waitMs = (waitMs * 2).coerceAtMost(30_000L)
                        }
                    } finally {
                        reconnecting = false
                    }
                }
            }
        }
        client.onConnected = { _connected.value = true }
        scope.launch {
            for (id in timelineRefreshes) {
                if (client.connected && store.currentConversation.value?.id == id) refreshTimeline(id)
            }
        }
        scope.launch {
            for (id in legacyTimelineRefreshes) {
                kotlinx.coroutines.delay(250)
                if (client.connected && store.currentConversation.value?.id == id) refreshTimeline(id)
            }
        }
        scope.launch(Dispatchers.Default) {
            for (signal in timelinePublications) {
                delay(24)
                for (id in dirtyTimelines.toList()) {
                    if (dirtyTimelines.remove(id)) {
                        touchTimelineReplica(id)
                        publishTimeline(id)
                    }
                }
                if (timelineReplicas.size > MAX_INACTIVE_TIMELINE_REPLICAS + 2) {
                    trimInactiveTimelineReplicas(MAX_INACTIVE_TIMELINE_REPLICAS)
                }
            }
        }
        scope.launch(Dispatchers.Default) {
            LocalAgentLifecycleSignal.trimMemoryEvents.collect { level ->
                if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
                    level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
                    level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
                ) {
                    trimInactiveTimelineReplicas(maxInactive = 0)
                }
            }
        }
        val config = _connectionConfig.value
        if (config.mode == PaseoConnectionMode.AUTO && config != PaseoConnectionConfig.default()) {
            // Restore an already-running local service without launching one in on-demand mode.
            scope.launch(Dispatchers.IO) {
                if (runCatching { localDaemon.hasRunningDaemon() }.getOrDefault(false)) {
                    syncAgents(startIfMissing = false)
                }
            }
        }
    }

    @Synchronized
    internal fun launchInitialSync() {
        if (startupJob?.isActive == true) return
        startupJob = scope.launch(Dispatchers.IO) { syncAgents() }
    }

    fun refreshLocalService() = refreshLocalServiceImpl()

    suspend fun localServiceVersions(): List<String> = PaseoManagedInstallation.onlineVersions()

    suspend fun installedLocalServiceVersions(): List<String> = installedLocalServiceVersionsImpl()

    fun installLocalService(requestedVersion: String = PaseoManagedInstallation.COMPATIBLE_VERSION) =
        installLocalServiceImpl(requestedVersion)

    /** Only the currently connected, locally discovered daemon's own session catalog identifies local files. */
    fun fileRuntimeId(conversationId: String): String? = fileRuntimeIdImpl(conversationId)

    override fun observeChatOptions(modelId: String): Flow<List<AgentControl>> =
        observeChatOptionsImpl(modelId)

    override fun controlBinding(conversationId: String?, modelId: String, option: AgentControl): AgentControlBinding? =
        paseoControlBinding(conversationId, modelId, option.scope)

    override fun selectChatOption(request: AgentControlRequest) = selectBoundPaseoControl(request)

    override fun selectChatOption(conversationId: String?, modelId: String, optionId: String, choiceId: String) =
        selectChatOptionImpl(conversationId, modelId, optionId, choiceId)

    fun startNewChat(workspace: String = "", providerId: String? = null, modelId: String? = null) =
        startNewChatImpl(workspace, providerId, modelId)

    fun saveConnectionConfig(config: PaseoConnectionConfig) = saveConnectionConfigImpl(config)

    fun reconnect() = reconnectImpl()

    suspend fun loadChatQuota(agentId: String, modelId: String): ModelQuota? = loadChatQuotaImpl(agentId, modelId)

    fun testConnection() = testConnectionImpl()

    fun selectPaseoProvider(provider: String, model: String? = null) = selectPaseoProviderImpl(provider, model)

    fun selectPaseoModel(model: String) = selectPaseoModelImpl(model)

    fun selectPaseoMode(modeId: String?) = selectPaseoModeImpl(modeId)

    fun selectPaseoThinking(thinkingOptionId: String?) = selectPaseoThinkingImpl(thinkingOptionId)

    fun selectSessionProviderOption(agentId: String, key: String, value: Any) =
        selectSessionProviderOptionImpl(agentId, key, value)

    /** Native daemon resolves the available controls and effective options for new agents. */
    suspend fun readDefaultProviderControls(provider: String, model: String?, cwd: String): List<PaseoOptionControl> =
        readDefaultProviderControlsImpl(provider, model, cwd)

    fun setDefaultProviderOption(provider: String, model: String?, key: String, value: Any) =
        setDefaultProviderOptionImpl(provider, model, key, value)

    fun setDefaultPaseoSelection(provider: String?, model: String?, profileId: String?) =
        setDefaultPaseoSelectionImpl(provider, model, profileId)

    fun consoleWebUrl(): String = consoleWebUrlImpl()

    fun selectHost(registrationId: String?) = persistSelection(selection.copy(hostId = registrationId))

    fun selectWorkspace(workspaceId: String?) = persistSelection(selection.copy(workspaceId = workspaceId))

    fun setEnabled(enabled: Boolean) = setEnabledImpl(enabled)

    fun setStartupPolicy(policy: PaseoStartupPolicy) = setStartupPolicyImpl(policy)

    /** Managed startup prepares the same backend that Team uses; never depends on notification permission. */
    fun startOnAppLaunch() = startOnAppLaunchImpl()

    /** Explicit Team entry waits for authentication and the requested provider instead of reading an empty cache. */
    suspend fun prepareTeam(providerId: String): Boolean = prepareTeamImpl(providerId)

    fun setDraftProject(path: String) = setDraftProjectImpl(path)

    suspend fun orchestrationEnabled(enabled: Boolean? = null): Boolean = orchestrationEnabledImpl(enabled)

    suspend fun createAgent(
        title: String,
        cwd: String,
        prompt: String,
        settings: PaseoAgentSettings,
        parentId: String? = null,
        requestedWorkspaceId: String? = null,
        idempotencyKey: String? = null,
        openConversation: Boolean = true,
        images: List<Map<String, String>> = emptyList(),
        clientMessageId: String? = null,
        attachments: List<Map<String, Any?>> = emptyList(),
        onCreated: (Conversation) -> Unit = {}
    ): Conversation = createAgentImpl(
        title = title,
        cwd = cwd,
        prompt = prompt,
        settings = settings,
        parentId = parentId,
        requestedWorkspaceId = requestedWorkspaceId,
        idempotencyKey = idempotencyKey,
        openConversation = openConversation,
        images = images,
        clientMessageId = clientMessageId,
        attachments = attachments,
        onCreated = onCreated
    )

    /** Detaches UI display focus from the current Paseo chat without stopping Daemon background tasks. */
    fun detach() = detachImpl()

    /** Refreshes native slash commands & skills for the active Paseo session via `list_commands_request`. */
    fun refreshSlashCommands() = refreshSlashCommandsImpl()

    fun selectConversation(id: String) {
        touchTimelineReplica(id)
        selectConversationImpl(id)
        trimInactiveTimelineReplicas(MAX_INACTIVE_TIMELINE_REPLICAS)
    }

    fun sendMessage(
        text: String,
        activeTurnBehavior: String? = null,
        attachments: List<ChatAttachment> = emptyList(),
        prepareContext: ((serverId: String, conversationId: String) -> Pair<String, (String) -> Unit>)? = null
    ): Boolean = sendMessageImpl(text, activeTurnBehavior, attachments, prepareContext)

    fun sendQueuedNow(id: String) = changeQueuedMessage(id, promote = true)

    fun deleteQueued(id: String) = changeQueuedMessage(id, promote = false)

    fun dismissSubmission(id: String) = dismissSubmissionImpl(id)

    fun stopAgent(id: String) = stopAgentImpl(id)

    fun refreshHosts() = refreshHostsImpl()

    fun refreshProviders() = refreshProvidersImpl()

    fun addHost(input: PaseoHostInput) = addHostImpl(input)

    fun updateHost(
        registrationId: String,
        label: String? = null,
        enabled: Boolean? = null,
        connection: String? = null
    ) = updateHostImpl(registrationId, label, enabled, connection)

    fun removeHost(registrationId: String) = removeHostImpl(registrationId)

    fun createWorkspace(input: PaseoWorkspaceCreate) = createWorkspaceImpl(input)

    fun renameWorkspace(workspaceId: String, title: String?) = renameWorkspaceImpl(workspaceId, title)

    fun archiveWorkspace(workspaceId: String) = archiveWorkspaceImpl(workspaceId)

    fun updateAgent(id: String, name: String? = null, labels: Map<String, String>? = null, settings: PaseoAgentSettings? = null) =
        updateAgentImpl(id, name, labels, settings)

    fun detachAgent(id: String) = detachAgentImpl(id)

    fun killAgent(id: String) = killAgentImpl(id)

    fun answerPermission(displayed: PaseoPermission, action: PaseoPermissionAction) =
        answerPermissionImpl(displayed, action)

    /** Paseo transports questions on the existing permission response channel. Null means dismiss. */
    fun answerQuestion(displayed: PaseoPermission, answers: Map<String, List<String>>?) =
        answerQuestionImpl(displayed, answers)

    fun refreshIfInUse() = refreshIfInUseImpl()

    fun refresh() = refreshImpl()

    suspend fun loadMessages(id: String): List<ChatMessage> {
        val messages = loadMessagesImpl(id)
        touchTimelineReplica(id)
        trimInactiveTimelineReplicas(MAX_INACTIVE_TIMELINE_REPLICAS)
        return messages
    }

    fun rename(id: String, title: String) = renameImpl(id, title)

    fun archive(id: String) = archiveImpl(id)

    private fun touchTimelineReplica(id: String) {
        timelineReplicas[id]?.lastAccessedAtMs = System.currentTimeMillis()
    }

    internal fun trimInactiveTimelineReplicas(maxInactive: Int) {
        if (timelineReplicas.size <= maxInactive) return
        val focusedId = store.currentConversation.value?.id
        val selectedId = currentId
        val runningIds = buildSet {
            _conversations.value.forEach { if (it.isRunning) add(it.id) }
            turnPhases.value.forEach { (id, phase) -> if (phase.isActive) add(id) }
            _submissions.value.values.forEach { if (!it.failed) add(it.conversationId) }
        }
        val inactive = mutableListOf<Pair<String, TimelineReplica>>()
        for ((id, replica) in timelineReplicas.entries) {
            if (id == focusedId || id == selectedId || id in runningIds) continue
            val isRecovering = synchronized(replica) { replica.recovering }
            if (isRecovering) continue
            inactive.add(id to replica)
        }
        val toEvict = inactive.size - maxInactive
        if (toEvict <= 0) return
        inactive.sortBy { it.second.lastAccessedAtMs }
        for (i in 0 until toEvict) {
            val (id, replica) = inactive[i]
            if (id == store.currentConversation.value?.id || id == currentId) continue
            val canRemove = synchronized(replica) { !replica.recovering }
            if (canRemove && timelineReplicas.remove(id, replica)) {
                dirtyTimelines.remove(id)
            }
        }
    }

    fun close() {
        closed = true
        reconnecting = false
        reconnectJob?.cancel()
        reconnectJob = null
        client.close()
    }

    private companion object {
        const val MAX_INACTIVE_TIMELINE_REPLICAS = 5
    }
}
