package ai.antigem.data.agent.paseo

import android.app.Application
import android.net.Uri
import ai.antigem.data.agent.ChatSessionStore
import ai.antigem.data.agent.AgentChatOptionsBackend
import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentControlChoice
import ai.antigem.data.agent.AgentControlScope
import ai.antigem.data.agent.AgentControlType
import ai.antigem.data.agent.mergeAgentConversations
import ai.antigem.data.agent.updateConversationRow
import ai.antigem.data.agent.updateFocusedConversation
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.ComponentTasks
import ai.antigem.data.remote.SlashCommandItem
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.ModelQuota
import ai.antigem.domain.model.QueuedMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.io.File

enum class PaseoStartupPhase { IDLE, STARTING, CONNECTING, INITIALIZING, READY, FAILED }

/** Paseo daemon owns agent execution; this class only adapts its timeline to AntiGem chat state. */
class PaseoChatBackend(
    private val app: Application,
    private val scope: CoroutineScope,
    private val store: ChatSessionStore,
    // APP supplies its existing attachment storage; the Paseo module stays independent of core-bridge.
    private val retainAttachments: (String, String, String, List<ChatAttachment>) -> Unit = { _, _, _, _ -> },
    private val restoreAttachments: (String, String, String) -> List<ChatAttachment> = { _, _, _ -> emptyList() },
    private val discardAttachments: (List<ChatAttachment>) -> Unit = {},
    private val releaseAttachments: (String, String, String) -> Unit = { _, _, _ -> }
) : AgentChatOptionsBackend {
    private val client = PaseoDaemonClient(app)
    private val localDaemon = PaseoLocalDaemonAccess(app)
    private val _localService = PaseoManagedInstallation.status
    val localService = combine(_localService, RuntimeEnvironments.observeCurrent(app)) { states, target ->
        states[target.id] ?: PaseoLocalServiceStatus(runtimeId = target.id)
    }.stateIn(scope, SharingStarted.Eagerly, PaseoLocalServiceStatus(runtimeId = RuntimeEnvironments.current(app).id))

    private fun updateLocalService(runtimeId: String, transform: (PaseoLocalServiceStatus) -> PaseoLocalServiceStatus) {
        _localService.update { states ->
            states + (runtimeId to transform(states[runtimeId] ?: PaseoLocalServiceStatus(runtimeId = runtimeId)))
        }
    }

    fun refreshLocalService() {
        val target = RuntimeEnvironments.current(app)
        scope.launch(Dispatchers.IO) {
            val before = _localService.value[target.id]
            if (before?.installing == true) return@launch
            try {
                val status = localDaemon.installationStatus(target)
                _localService.update { states ->
                    if (states[target.id] != before) states
                    else states + (target.id to status.copy(error = before?.error))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                _localService.update { states ->
                    if (states[target.id] != before) states
                    else states + (target.id to PaseoLocalServiceStatus(runtimeId = target.id,
                        error = failure.message ?: "Paseo installation status unavailable."))
                }
            }
        }
    }

    suspend fun localServiceVersions(): List<String> = PaseoManagedInstallation.onlineVersions()
    suspend fun installedLocalServiceVersions(): List<String> = withContext(Dispatchers.IO) {
        localDaemon.installedVersions()
    }

    fun installLocalService(requestedVersion: String = PaseoManagedInstallation.COMPATIBLE_VERSION) {
        val target = RuntimeEnvironments.current(app)
        val origin = target.identity
        val before = _localService.value[target.id] ?: return
        if (before.installing || !before.prerequisitesReady) return
        val started = ComponentTasks.start(
            id = "paseo:${target.id}", exclusiveGroup = "agent-cli:${target.id}",
            onStart = { updateLocalService(target.id) { it.copy(installing = true, error = null, progress = "") } },
            onComplete = { failure ->
                updateLocalService(target.id) { it.copy(installing = false, progress = "", error = when (failure) {
                    null -> null
                    is CancellationException -> "Paseo installation cancelled."
                    else -> failure.message ?: "Paseo installation failed."
                }) }
                if (failure == null &&
                    RuntimeEnvironments.current(app).id == target.id &&
                    connectionPreferences.load().mode == PaseoConnectionMode.AUTO
                ) {
                    reconnect()
                }
            }
        ) {
            localDaemon.installManaged(origin, requestedVersion) { line ->
                updateLocalService(target.id) { it.copy(progress = line.takeLast(240)) }
            }
            val status = localDaemon.installationStatus(target)
            updateLocalService(target.id) { status.copy(installing = true, progress = it.progress) }
        }
        if (!started) updateLocalService(target.id) { if (it.installing) it else
            it.copy(error = "当前运行环境已有 CLI 组件操作。") }
    }
    private val connectionPreferences = PaseoConnectionPreferences(app)

    /** Only the currently connected, locally discovered daemon's own session catalog identifies local files. */
    fun fileRuntimeId(conversationId: String): String? {
        if (!client.discoveredLocally || !client.connected || _conversations.value.none { it.id == conversationId }) return null
        val connection = client.activeConnection ?: return null
        val selection = connection.linuxRuntime ?: return RuntimeEnvironments.appRuntime(app).id
        val distro = RuntimeEnvironments.independentDistro(selection) ?: return null
        return RuntimeEnvironments.independentLinux(app, distro).id
    }

    private val _conversations = MutableStateFlow<List<Conversation>>(emptyList())
    val conversations = _conversations.asStateFlow()
    private val _teamDirectoryReady = MutableStateFlow(false)
    val teamDirectoryReady = _teamDirectoryReady.asStateFlow()
    private val _workspaces = MutableStateFlow<List<PaseoWorkspace>>(emptyList())
    val workspaces = _workspaces.asStateFlow()
    private val _hosts = MutableStateFlow<List<PaseoHost>>(emptyList())
    val hosts = _hosts.asStateFlow()
    private val _error = MutableStateFlow<String?>(null)
    val error = _error.asStateFlow()
    private val _submissions = MutableStateFlow<Map<String, PaseoSubmission>>(emptyMap())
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
    private val _usage = MutableStateFlow<Map<String, PaseoChatUsage>>(emptyMap())
    val usage = _usage.asStateFlow()
    private val _connected = MutableStateFlow(false)
    val connected = _connected.asStateFlow()
    private val _permissions = MutableStateFlow<Map<String, PaseoPermission>>(emptyMap())
    val permissions = _permissions.asStateFlow()
    private val submittedPermissions = java.util.concurrent.ConcurrentHashMap<String, Any>()
    private val turnPhases = MutableStateFlow<Map<String, AgentRunPhase>>(emptyMap())
    val isStreaming = combine(store.currentConversation, conversations, turnPhases) { conv, listed, phases ->
        conv?.takeIf { it.paseo }?.id?.let { id ->
            listed.firstOrNull { it.id == id }?.isRunning ?: (phases[id]?.isActive == true)
        } ?: false
    }.stateIn(scope, SharingStarted.Eagerly, false)
    val runStates = combine(conversations, permissions, turnPhases, connected) { conversations, permissions, phases, connected ->
        val awaitingPermission = permissions.values.mapTo(HashSet()) { it.agentId }
        conversations.associate { conversation ->
            val turnPhase = phases[conversation.id] ?: when (conversation.runStatus) {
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
                updatedAtMs = conversation.updatedAt
            )
        }
    }.stateIn(scope, SharingStarted.Eagerly, emptyMap())

    private fun applyTurnPhase(id: String, phase: AgentRunPhase) {
        if (id.isBlank()) return
        turnPhases.update { it + (id to phase) }
        setAgentRunning(id, phase.isActive)
    }

    private val _connectionConfig = MutableStateFlow(connectionPreferences.load())
    val connectionConfig = _connectionConfig.asStateFlow()
    private val _providers = MutableStateFlow<List<PaseoProvider>>(emptyList())
    val providers = _providers.asStateFlow()
    private val _profiles = MutableStateFlow<List<PaseoAgentProfile>>(emptyList())
    val profiles = _profiles.asStateFlow()
    private val _diagnostic = MutableStateFlow<PaseoDiagnostic?>(null)
    val diagnostic = _diagnostic.asStateFlow()
    private val _activities = MutableStateFlow<Map<String, PaseoAgentActivity>>(emptyMap())
    val activities = _activities.asStateFlow()
    private val _slashCommands = MutableStateFlow<List<SlashCommandItem>>(emptyList())
    val slashCommands = _slashCommands.asStateFlow()
    private var slashCommandsJob: Job? = null
    data class SessionControls(
        val model: String?,
        val modeId: String?,
        val thinkingOptionId: String?,
        val modeChoices: List<AgentControlChoice>,
        val options: List<PaseoOptionControl> = emptyList(),
    ) {
        val availableModes: Set<String> get() = modeChoices.mapTo(mutableSetOf()) { it.id }
    }
    private val _sessionControls = MutableStateFlow<Map<String, SessionControls>>(emptyMap())
    val sessionControls = _sessionControls.asStateFlow()

    private data class DraftControlsKey(
        val id: String, val provider: String, val model: String, val cwd: String,
        val config: PaseoConnectionConfig
    )

    private fun draftControlsKey(conv: Conversation?, config: PaseoConnectionConfig): DraftControlsKey? {
        if (conv?.paseo != true || !conv.id.startsWith("paseo-draft:")) return null
        val provider = conv.paseoProvider ?: return null
        val cwd = conv.workspaceUri.removePrefix("file://").ifBlank { return null }
        return DraftControlsKey(conv.id, provider, conv.modelId.orEmpty(), cwd, config)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val draftProviderControls by lazy {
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

    override fun observeChatOptions(modelId: String): Flow<List<AgentControl>> =
        combine(store.currentConversation, providers, connectionConfig, sessionControls, draftProviderControls) { conv, providers, config, sessions, draftOptions ->
            if (conv?.paseo != true) return@combine emptyList()
            val selection = config.selection
            val providerId = conv.paseoProvider ?: return@combine emptyList()
            val provider = providers.firstOrNull { it.id == providerId }
            val draft = conv.id.startsWith("paseo-draft:")
            val native = sessions[conv.id].takeUnless { draft }
            val activeModel = if (draft) conv.modelId else native?.model
            val model = provider?.models?.firstOrNull { it.id == activeModel && it.id == modelId }
            val thinking = if (draft) selection.thinkingOptionId.takeIf {
                selection.provider == providerId && selection.model == activeModel
            } ?: model?.defaultThinkingOptionId else native?.thinkingOptionId
            val mode = if (draft) selection.modeId.takeIf { selection.provider == providerId }
                ?: provider?.defaultModeId else native?.modeId
            val modes = if (draft) provider?.modes.orEmpty().map {
                AgentControlChoice(it.id, it.label, it.description.orEmpty())
            } else native?.modeChoices.orEmpty()
            buildList {
                // OpenCode's native variants can contain settings other than reasoning effort.
                val agentKind = paseoAgentKind(providerId)
                val modelVariant = agentKind == AgentKind.OPENCODE
                add(AgentControl("reasoning", if (modelVariant) "模型变体" else "推理", thinking,
                    model?.thinkingOptions.orEmpty().map { AgentControlChoice(it.id, it.label, it.description.orEmpty()) },
                    category = if (modelVariant) "model_config" else "thought_level",
                    placement = ai.antigem.data.agent.AgentControlPlacement.QUICK))
                val permissionMode = agentKind in setOf(AgentKind.CLAUDE, AgentKind.CODEX, AgentKind.AGY)
                add(AgentControl("mode", if (permissionMode) "权限" else "模式", mode, modes,
                    category = if (permissionMode) "permission" else "mode"))
                val optionControls = if (draft) draftOptions?.takeIf { it.first == draftControlsKey(conv, config) }?.second.orEmpty()
                    else native?.options.orEmpty()
                optionControls.forEach { control ->
                    control.toAgentControl(AgentControlScope.SESSION)?.let { add(it.copy(id = "feature:${it.id}")) }
                }
            }.filter { it.choices.isNotEmpty() }
        }

    override fun selectChatOption(conversationId: String?, modelId: String, optionId: String, choiceId: String) {
        val conv = store.currentConversation.value?.takeIf { it.paseo && it.id == conversationId } ?: return
        when (optionId) {
            "reasoning" -> {
                val activeModel = if (conv.id.startsWith("paseo-draft:")) conv.modelId else sessionControls.value[conv.id]?.model
                if (activeModel == modelId) selectPaseoThinking(choiceId)
            }
            "mode" -> selectPaseoMode(choiceId)
            else -> if (optionId.startsWith("feature:")) {
                val key = optionId.removePrefix("feature:")
                if (conv.id.startsWith("paseo-draft:")) {
                    val catalog = draftProviderControls.value ?: return
                    if (catalog.first != draftControlsKey(conv, connectionConfig.value) || conv.modelId != modelId) return
                    val value = catalog.second.firstOrNull { it.key == key }?.nativeChoiceValue(choiceId) ?: return
                    setDefaultProviderOption(catalog.first.provider, modelId, key, value)
                } else {
                    val native = sessionControls.value[conv.id] ?: return
                    if (native.model.orEmpty() != modelId) return
                    val value = native.options.firstOrNull { it.key == key }?.nativeChoiceValue(choiceId) ?: return
                    selectSessionProviderOption(conv.id, key, value)
                }
            }
        }
    }

    private val selection get() = _connectionConfig.value.selection
    private var currentId: String? = null
    private class TimelineReplica {
        var position: PaseoTimelinePosition? = null
        var generation = 0L
        var recovering = false
        var revision = 0L
        var publishedRevision = -1L
        @Volatile var publishedMessages: List<ChatMessage> = emptyList()
        val messages = mutableListOf<ChatMessage>()
        val pending = ArrayDeque<PaseoTimelineRow>()
    }
    private val timelineReplicas = ConcurrentHashMap<String, TimelineReplica>()
    private val dirtyTimelines = ConcurrentHashMap.newKeySet<String>()
    private val timelinePublications = Channel<Unit>(Channel.CONFLATED)
    private var reconnecting = false
    private val syncMutex = Mutex()
    private val coreMutex = Mutex()
    private val orchestrationMutex = Mutex()
    private val workspaceMutex = Mutex()
    private val _startupPhase = MutableStateFlow(PaseoStartupPhase.IDLE)
    val startupPhase = _startupPhase.asStateFlow()
    private val _startupError = MutableStateFlow<String?>(null)
    val startupError = _startupError.asStateFlow()
    private val _toolsInjected = MutableStateFlow<Boolean?>(null)
    val toolsInjected = _toolsInjected.asStateFlow()
    private var readyServerId: String? = null
    private var readyCwd: String? = null
    private var startupJob: Job? = null
    private val _connectionTest = MutableStateFlow<PaseoConnectionTest?>(null)
    val connectionTest = _connectionTest.asStateFlow()
    private var connectionTestJob: Job? = null
    private var directoryDetailsJob: Job? = null
    private val timelineRefreshes = Channel<String>(Channel.CONFLATED)
    private val legacyTimelineRefreshes = Channel<String>(Channel.CONFLATED)

    init {
        client.onMessage = onMessage@{ message ->
            val messageType = message.optString("type")
            val payload = message.optJSONObject("payload") ?: return@onMessage
            if (messageType == "agent_status") {
                payload.optJSONObject("info")?.let(::applySnapshot)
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
                    "turn_started" -> applyTurnPhase(id, AgentRunPhase.GENERATING)
                    "turn_completed" -> {
                        finishTimelineTurn(id)
                        applyTurnPhase(id, AgentRunPhase.COMPLETED)
                        updateUsage(id, event.optJSONObject("usage"))
                    }
                    "turn_failed", "turn_canceled" -> {
                        finishTimelineTurn(id)
                        val phase = if (event.optString("type") == "turn_failed") AgentRunPhase.FAILED else AgentRunPhase.CANCELED
                        applyTurnPhase(id, phase)
                    }
                }
                if (event?.optString("type") == "timeline" && store.currentConversation.value?.id == id) {
                    acceptTimelineEvent(id, payload, event)
                }
            }
        }
        client.onDisconnected = { reason ->
            submittedPermissions.clear()
            _permissions.update { entries -> entries.mapValues { (_, item) -> item.copy(responding = false) } }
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
            if (!reconnecting) {
                reconnecting = true
                scope.launch {
                    var waitMs = 1_000L
                    repeat(5) {
                        if (!reconnecting) return@launch
                        kotlinx.coroutines.delay(waitMs)
                        syncAgents()
                        if (_error.value == null) {
                            reconnecting = false
                            return@launch
                        }
                        waitMs = (waitMs * 2).coerceAtMost(30_000L)
                    }
                    reconnecting = false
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
                    if (dirtyTimelines.remove(id)) publishTimeline(id)
                }
            }
        }
        val config = _connectionConfig.value
        if (config.startupPolicy == PaseoStartupPolicy.MANAGED) startOnAppLaunch()
        else if (config.mode == PaseoConnectionMode.AUTO && config != PaseoConnectionConfig.default()) {
            // Restore an already-running local service without launching one in on-demand mode.
            scope.launch(Dispatchers.IO) {
                if (runCatching { localDaemon.hasRunningDaemon() }.getOrDefault(false)) {
                    syncAgents(startIfMissing = false)
                }
            }
        }
    }

    fun startNewChat(workspace: String = "", providerId: String? = null, modelId: String? = null) {
        if (!client.connected) refresh()
        val id = "paseo-draft:${UUID.randomUUID()}"
        if (providerId != null) {
            val provider = _providers.value.firstOrNull { it.id == providerId && it.available }
                ?: error("Paseo 主智能体不可用。")
            require(modelId == null || provider.models.any { it.id == modelId && it.isSelectable }) { "Paseo 模型不可用。" }
            val previous = selection
            val sameProvider = previous.provider == provider.id
            val resolvedModel = modelId ?: previous.model.takeIf { sameProvider }
            val sameModel = sameProvider && previous.model == resolvedModel
            // An explicit launch of the same Provider retains its selected native defaults.
            persistSelection(previous.copy(
                provider = provider.id, model = resolvedModel,
                profileId = previous.profileId.takeIf { sameModel },
                modeId = if (sameProvider) previous.modeId else provider.defaultModeId,
                thinkingOptionId = previous.thinkingOptionId.takeIf { sameModel },
                featuresJson = if (sameProvider) previous.featuresJson else "{}"
            ))
        }
        val defaults = selection
        val provider = providerId ?: defaults.provider ?: _providers.value.firstOrNull { it.available }?.id
        val model = defaults.model ?: if (providerId != null) "" else
            _providers.value.firstOrNull { it.id == provider }?.models?.firstOrNull { it.isSelectable }?.id.orEmpty()
        val conv = Conversation(id = id, sessionId = id, title = "新建 Paseo Agent", workspaceUri = workspace,
            agent = AgentKind.AGY, paseo = true, paseoProvider = provider, modelId = model)
        currentId = id
        store.currentConversation.value = conv
        store.messages.value = emptyList()
    }

    fun saveConnectionConfig(config: PaseoConnectionConfig) {
        val current = _connectionConfig.value
        connectionPreferences.save(config.copy(enabled = current.enabled, selection = current.selection, startupPolicy = current.startupPolicy))
        val saved = connectionPreferences.load()
        _connectionConfig.value = saved
        if (!saved.sameConnectionAs(current)) {
            _teamDirectoryReady.value = false
            directoryDetailsJob?.cancel()
            connectionTestJob?.cancel()
            _connectionTest.value = null
            _submissions.value = emptyMap()
            _sessionControls.value = emptyMap()
            _usage.value = emptyMap()
            client.resetConnection()
            _connected.value = false
            _providers.value = emptyList()
            _toolsInjected.value = null
            _startupError.value = null
            _startupPhase.value = PaseoStartupPhase.IDLE
            _diagnostic.value = null
        }
        if (saved.mode != current.mode || saved.endpoint != current.endpoint || saved.dataDirectory != current.dataDirectory) {
            _workspaces.value = emptyList()
            _conversations.value = emptyList()
            _hosts.value = emptyList()
            _providers.value = emptyList()
            _profiles.value = emptyList()
            _permissions.value = emptyMap()
            submittedPermissions.clear()
            turnPhases.value = emptyMap()
            _activities.value = emptyMap()
            dirtyTimelines.clear()
            timelineReplicas.clear()
            currentId = null
            if (store.currentConversation.value?.paseo == true) {
                store.currentConversation.value = null
                store.messages.value = emptyList()
            }
        }
        refresh()
    }

    fun reconnect() {
        if (!_connectionConfig.value.enabled) return
        _error.value = null
        _startupError.value = null
        // Avoid tearing down an already in-flight cold start, which causes a redundant bind race.
        val phase = _startupPhase.value
        if (startupJob?.isActive == true &&
            phase in setOf(PaseoStartupPhase.STARTING, PaseoStartupPhase.CONNECTING, PaseoStartupPhase.INITIALIZING)
        ) {
            return
        }
        startupJob = scope.launch(Dispatchers.IO) { syncAgents(reconnect = true) }
    }

    suspend fun loadChatQuota(agentId: String, modelId: String): ModelQuota? {
        if (agentId.startsWith("paseo-draft:")) return null
        val serverId = client.serverId?.takeIf { client.connected } ?: return null
        val features = client.serverInfo?.features.orEmpty()
        if ("usageSources" !in features && "providerUsageList" !in features) return null
        val reports = client.listAgentUsage(agentId)
        if (!client.connected || client.serverId != serverId) return null
        val windows = reports.flatMap { entry ->
            val report = entry.optJSONObject("report")?.takeIf { it.optString("status") == "available" }
            val items = report?.optJSONArray("windows") ?: return@flatMap emptyList()
            (0 until items.length()).mapNotNull { items.optJSONObject(it) }
        }
        val window = windows.firstOrNull { it.optBoolean("summary") && it.remainingFraction() != null }
            ?: windows.firstOrNull { it.remainingFraction() != null } ?: return null
        return ModelQuota(
            modelId = modelId,
            remainingFraction = window.remainingFraction(),
            resetTime = window.optString("resetsAt").takeIf { !window.isNull("resetsAt") && it.isNotBlank() },
            pillIsWeekly = window.optLong("durationSeconds") == 7 * 24 * 60 * 60L
        )
    }

    private fun JSONObject.remainingFraction(): Float? =
        (optDouble("remainingPct").takeIf(Double::isFinite)
            ?: optDouble("usedPct").takeIf(Double::isFinite)?.let { 100.0 - it })
            ?.takeIf { it in 0.0..100.0 }?.div(100.0)?.toFloat()

    fun testConnection() {
        if (connectionTestJob?.isActive == true) return
        val config = _connectionConfig.value
        _connectionTest.value = PaseoConnectionTest("正在验证 Paseo 握手…")
        connectionTestJob = scope.launch(Dispatchers.IO) {
            val probe = PaseoDaemonClient(app, connectionProbe = true)
            try {
                probe.configure(localDaemon.connect(config, startIfMissing = false))
                probe.awaitHandshake()
                if (_connectionConfig.value.sameConnectionAs(config)) {
                    _connectionTest.value = PaseoConnectionTest("Paseo 握手与认证成功。", success = true)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (_connectionConfig.value.sameConnectionAs(config)) {
                    _connectionTest.value = PaseoConnectionTest(error.message ?: "Paseo 连接测试失败。", success = false)
                }
            } finally {
                probe.close()
            }
        }
    }

    fun selectPaseoProvider(provider: String, model: String? = null) {
        val conv = store.currentConversation.value?.takeIf { it.paseo } ?: return
        if (!conv.id.startsWith("paseo-draft:")) {
            // agent.config.apply cannot replace the native provider.
            if (provider == conv.paseoProvider && model != null) selectPaseoModel(model)
            return
        }
        val catalog = _providers.value.firstOrNull { it.id == provider && it.available } ?: return
        if (!model.isNullOrBlank() && catalog.models.none { it.id == model && it.isSelectable }) return
        val resolvedModel = model.orEmpty()
        val previous = selection
        val providerChanged = previous.provider != provider
        val modelChanged = providerChanged || previous.model != model
        store.currentConversation.value = conv.copy(paseoProvider = provider, modelId = resolvedModel)
        persistSelection(previous.copy(
            provider = provider, model = model, profileId = null,
            modeId = if (providerChanged) _providers.value.firstOrNull { it.id == provider }?.defaultModeId else previous.modeId,
            thinkingOptionId = if (modelChanged) null else previous.thinkingOptionId,
            featuresJson = if (providerChanged) "{}" else previous.featuresJson
        ))
    }

    fun selectPaseoModel(model: String) {
        val conv = store.currentConversation.value?.takeIf { it.paseo } ?: return
        val provider = _providers.value.firstOrNull { it.id == conv.paseoProvider } ?: return
        if (provider.models.none { it.id == model && it.isSelectable }) return
        if (conv.id.startsWith("paseo-draft:")) {
            store.currentConversation.value = conv.copy(modelId = model)
            persistSelection(selection.copy(model = model, profileId = null,
                thinkingOptionId = selection.thinkingOptionId.takeIf { selection.model == model }))
        } else {
            applySessionControls(conv, PaseoAgentSettings(provider.id, model = model))
        }
    }

    fun selectPaseoMode(modeId: String?) {
        val conv = store.currentConversation.value?.takeIf { it.paseo } ?: return
        val providerId = conv.paseoProvider ?: return
        val draft = conv.id.startsWith("paseo-draft:")
        val availableModes = if (draft) _providers.value.firstOrNull { it.id == providerId }?.modes.orEmpty().map { it.id }
            else _sessionControls.value[conv.id]?.availableModes.orEmpty()
        if (modeId == null || modeId !in availableModes) return
        if (draft) {
            persistSelection(selection.copy(modeId = modeId, profileId = null))
        } else applySessionControls(conv, PaseoAgentSettings(providerId, modeId = modeId))
    }

    fun selectPaseoThinking(thinkingOptionId: String?) {
        val conv = store.currentConversation.value?.takeIf { it.paseo } ?: return
        val provider = _providers.value.firstOrNull { it.id == conv.paseoProvider } ?: return
        val draft = conv.id.startsWith("paseo-draft:")
        val modelId = if (draft) conv.modelId else _sessionControls.value[conv.id]?.model ?: return
        val model = provider.models.firstOrNull { it.id == modelId } ?: return
        if (thinkingOptionId == null || model.thinkingOptions.none { it.id == thinkingOptionId }) return
        if (draft) persistSelection(selection.copy(thinkingOptionId = thinkingOptionId, profileId = null))
        else applySessionControls(conv, PaseoAgentSettings(provider.id, thinkingOptionId = thinkingOptionId))
    }

    private fun applySessionControls(conv: Conversation, settings: PaseoAgentSettings) {
        val target = client.captureConnectedSocket() ?: run {
            _error.value = "Paseo 未连接，无法修改会话设置。"
            return
        }
        scope.launch {
            runCatching {
                client.updateAgent(conv.id, settings = settings, expectedSocket = target).forEach { response ->
                    val payload = response.optJSONObject("payload") ?: response
                    check(payload.optBoolean("accepted")) {
                        payload.optString("error").takeUnless { it.isBlank() || it == "null" } ?: "Paseo 未接受设置修改"
                    }
                }
                val response = client.request("fetch_agent_request", JSONObject().put("agentId", conv.id), expectedSocket = target)
                val agent = (response.optJSONObject("payload") ?: response).optJSONObject("agent")
                if (client.ownsSocket(target) && agent?.optString("id") == conv.id) applySnapshot(agent)
            }.onFailure {
                if (it is CancellationException) throw it
                _error.value = it.message ?: "Paseo 会话设置修改失败"
            }
        }
    }

    fun selectSessionProviderOption(agentId: String, key: String, value: Any) {
        val conv = store.currentConversation.value?.takeIf { it.paseo && it.id == agentId && !it.id.startsWith("paseo-draft:") } ?: return
        val provider = conv.paseoProvider ?: return
        applySessionControls(conv, PaseoAgentSettings(provider, features = mapOf(key to value)))
    }

    /** Native daemon resolves the available controls and effective options for new agents. */
    suspend fun readDefaultProviderControls(provider: String, model: String?, cwd: String): List<PaseoOptionControl> {
        val serverId = client.serverId?.takeIf { client.connected } ?: error("请先连接 Paseo Daemon。")
        val settings = selectedSettings(provider, model)
        val target = client.captureConnectedSocket() ?: error("请先连接 Paseo Daemon。")
        val response = client.request(PaseoProtocol.providerControls(settings, cwd), expectedSocket = target)
        check(client.ownsSocket(target) && client.serverId == serverId) { "Paseo Daemon 已切换。" }
        val payload = response.optJSONObject("payload") ?: response
        if (!payload.isNull("error")) error(payload.optString("error"))
        check(payload.optString("provider") == provider) { "Provider 已切换。" }
        return paseoOptionControls(payload)
    }

    fun setDefaultProviderOption(provider: String, model: String?, key: String, value: Any) {
        val settings = selectedSettings(provider, model)
        val options = JSONObject(settings.features).put(key, value)
        persistSelection(selection.copy(
            provider = settings.provider, model = settings.model,
            modeId = settings.modeId, thinkingOptionId = settings.thinkingOptionId,
            featuresJson = options.toString(), profileId = null
        ))
    }

    fun setDefaultPaseoSelection(provider: String?, model: String?, profileId: String?) {
        val profile = profileId?.let { id -> _profiles.value.firstOrNull { it.id == id } }
        val defaultProvider = profile?.provider ?: provider?.takeIf(String::isNotBlank)
        val defaultModel = profile?.model?.takeIf(String::isNotBlank) ?: model?.takeIf(String::isNotBlank)
        val previous = selection
        val sameProvider = previous.provider == defaultProvider
        val sameModel = sameProvider && previous.model == defaultModel
        persistSelection(
            previous.copy(
                provider = defaultProvider,
                model = defaultModel,
                profileId = profile?.id,
                modeId = if (profile != null) profile.modeId else previous.modeId.takeIf { sameProvider }
                    ?: _providers.value.firstOrNull { it.id == defaultProvider }?.defaultModeId,
                thinkingOptionId = if (profile != null) profile.thinkingOptionId else previous.thinkingOptionId.takeIf { sameModel },
                featuresJson = if (profile != null) profile.options?.let(::JSONObject)?.toString() ?: "{}"
                    else previous.featuresJson.takeIf { sameProvider } ?: "{}"
            )
        )
        store.currentConversation.value?.takeIf { it.paseo && it.id.startsWith("paseo-draft:") }?.let { draft ->
            store.currentConversation.value = draft.copy(
                paseoProvider = defaultProvider ?: draft.paseoProvider,
                modelId = defaultModel ?: draft.modelId.takeIf { defaultProvider == null || defaultProvider == draft.paseoProvider }.orEmpty()
            )
        }
    }

    fun consoleWebUrl(): String {
        val ws = _diagnostic.value?.endpoint ?: _connectionConfig.value.endpoint
        val http = when {
            ws.startsWith("wss://", ignoreCase = true) -> "https://" + ws.substring(6)
            ws.startsWith("ws://", ignoreCase = true) -> "http://" + ws.substring(5)
            else -> ws
        }
        return http.removeSuffix("/ws").trimEnd('/') + "/"
    }

    fun selectHost(registrationId: String?) = persistSelection(selection.copy(hostId = registrationId))

    fun selectWorkspace(workspaceId: String?) = persistSelection(selection.copy(workspaceId = workspaceId))

    fun setEnabled(enabled: Boolean) {
        val current = _connectionConfig.value
        if (current.enabled == enabled) return
        val updated = current.copy(enabled = enabled)
        connectionPreferences.save(updated)
        _connectionConfig.value = updated
        if (!enabled) {
            startupJob?.cancel()
            directoryDetailsJob?.cancel()
            connectionTestJob?.cancel()
            _teamDirectoryReady.value = false
            _connectionTest.value = null
            _submissions.value = emptyMap()
            _sessionControls.value = emptyMap()
            _usage.value = emptyMap()
            client.resetConnection()
            _connected.value = false
            _providers.value = emptyList()
            _conversations.value = emptyList()
            _toolsInjected.value = null
            _startupError.value = null
            _error.value = null
            _startupPhase.value = PaseoStartupPhase.IDLE
            _diagnostic.value = null
            currentId = null
            if (store.currentConversation.value?.paseo == true) {
                store.currentConversation.value = null
                store.messages.value = emptyList()
            }
        } else {
            if (updated.startupPolicy == PaseoStartupPolicy.MANAGED) startOnAppLaunch()
            else refresh()
        }
    }

    fun setStartupPolicy(policy: PaseoStartupPolicy) {
        val config = _connectionConfig.value.copy(startupPolicy = policy)
        connectionPreferences.save(config)
        _connectionConfig.value = config
        if (config.enabled && policy == PaseoStartupPolicy.MANAGED) startOnAppLaunch()
    }

    /** Managed startup prepares the same backend that Team uses; never depends on notification permission. */
    fun startOnAppLaunch() {
        if (_connectionConfig.value.enabled &&
            _connectionConfig.value.startupPolicy == PaseoStartupPolicy.MANAGED &&
            _startupPhase.value != PaseoStartupPhase.READY) launchInitialSync()
    }

    @Synchronized
    private fun launchInitialSync() {
        if (startupJob?.isActive == true) return
        startupJob = scope.launch(Dispatchers.IO) { syncAgents() }
    }

    /** Explicit Team entry waits for authentication and the requested provider instead of reading an empty cache. */
    suspend fun prepareTeam(providerId: String): Boolean = withContext(Dispatchers.IO) {
        check(_connectionConfig.value.enabled) { "Paseo 已禁用，请先在设置 → Paseo 中启用。" }
        if (!client.connected || _startupPhase.value != PaseoStartupPhase.READY) launchInitialSync()
        prepareCore(requiredProvider = providerId)
        val provider = _providers.value.firstOrNull { it.id == providerId && it.available }
        if (provider == null) {
            val detail = _providers.value.firstOrNull { it.id == providerId }?.error
            error(detail?.takeIf(String::isNotBlank) ?: "当前 Paseo 服务未提供可用的 $providerId Provider。")
        }
        check(provider.models.isNotEmpty()) { "$providerId 模型列表尚未就绪，请刷新后重试。" }
        // The core prefetch is valid for this connection; writes update it and first send revalidates.
        if (_toolsInjected.value == true) true else orchestrationEnabled()
    }

    fun runExecutionVerification(profileId: String? = null) {
        scope.launch {
            try {
                if (_workspaces.value.isEmpty() || _providers.value.none { it.available }) {
                    syncAgents()
                }
                val workspaces = _workspaces.value
                val workspace = workspaces.firstOrNull { it.id == selection.workspaceId }
                    ?: workspaces.firstOrNull()
                    ?: resolveWorkspace("", null)
                val profile = profileId?.let { id -> _profiles.value.firstOrNull { it.id == id } }
                val provider = profile?.provider ?: _providers.value.firstOrNull { it.available }?.id
                    ?: throw IllegalStateException("没有可用 Provider，无法执行验证")
                val model = profile?.model ?: _providers.value.firstOrNull { it.id == provider }?.models?.firstOrNull { it.isSelectable }?.id
                createAgent(
                    title = "Agclio Paseo 执行验证",
                    cwd = workspace.workspaceDirectory.ifBlank { workspace.projectRootPath },
                    prompt = "请读取当前工作目录，并返回你看到的目录路径、文件列表摘要以及所使用的 Provider 和模型。",
                    settings = profile?.toAgentSettings()?.copy(model = model) ?: PaseoAgentSettings(provider, model),
                    requestedWorkspaceId = workspace.id,
                    idempotencyKey = "antigem-verification:${UUID.randomUUID()}"
                )
            } catch (t: Throwable) {
                _error.value = t.message ?: "Paseo 执行验证失败"
            }
        }
    }

    fun setDraftProject(path: String) {
        if (_connectionConfig.value.mode != PaseoConnectionMode.AUTO) return
        val conv = store.currentConversation.value?.takeIf { it.id.startsWith("paseo-draft:") } ?: return
        store.currentConversation.value = conv.copy(workspaceUri = path, paseoWorkspaceId = null)
    }

    suspend fun orchestrationEnabled(enabled: Boolean? = null): Boolean = orchestrationMutex.withLock {
        val serverId = client.serverId?.takeIf { client.connected } ?: error("请先连接 Paseo Daemon。")
        val response = if (enabled == null) client.listProfiles() else client.request(
            "set_daemon_config_request",
            JSONObject().put("config", JSONObject().put("mcp", JSONObject().put("injectIntoAgents", enabled))),
            expectedResponseType = "set_daemon_config_response"
        )
        check(client.connected && client.serverId == serverId) { "Paseo 连接已切换，请重新读取设置。" }
        val payload = response.optJSONObject("payload") ?: response
        val mcp = payload.optJSONObject("config")?.optJSONObject("mcp")
        ((mcp?.opt("injectIntoAgents") as? Boolean) ?: error("Paseo 未返回工具注入设置。"))
            .also { _toolsInjected.value = it }
    }

    /** New root agents use the selected local execution environment. Child agents
     * continue to use the parent daemon, and manual connections are explicit. */
    private fun requireNewAgentRuntime(connection: PaseoLocalDaemonAccess.Connection) {
        if (_connectionConfig.value.mode != PaseoConnectionMode.AUTO) return
        check(connection.discoveredLocally) { "Paseo 本机 Daemon 归属未确认。" }
        val owner = connection.linuxRuntime?.let { selection ->
            val distro = checkNotNull(RuntimeEnvironments.independentDistro(selection)) {
                "Paseo 原有 Linux 环境不可识别。"
            }
            RuntimeEnvironments.independentLinux(app, distro)
        } ?: RuntimeEnvironments.appRuntime(app)
        check(owner.identity == RuntimeEnvironments.current(app).identity) {
            "Paseo Daemon 尚未连接所选运行环境；不会在其他环境创建新任务。"
        }
    }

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
    ): Conversation {
        require(prompt.isNotBlank() || images.isNotEmpty() || attachments.isNotEmpty()) { "Paseo Agent 初始提示不能为空" }
        if (parentId != null) {
            check(_conversations.value.any { it.id == parentId }) { "当前 Paseo Daemon 中找不到父 Agent。" }
            require(!requestedWorkspaceId.isNullOrBlank()) { "请为 Paseo 子 Agent 选择工作区。" }
        }
        val serverId = client.serverId?.takeIf { client.connected } ?: error("请先连接 Paseo Daemon。")
        val connection = checkNotNull(client.activeConnection) { "Paseo 连接未确认。" }
        if (parentId == null) requireNewAgentRuntime(connection)
        val resolvedWorkspace = resolveWorkspace(cwd, requestedWorkspaceId)
        check(client.connected && client.serverId == serverId && client.activeConnection == connection) {
            "Paseo 连接已变化，请重新选择工作区。"
        }
        if (parentId == null) requireNewAgentRuntime(connection)
        val actualCwd = resolvedWorkspace.workspaceDirectory.takeIf(String::isNotBlank)
            ?: resolvedWorkspace.projectRootPath.takeIf(String::isNotBlank)
            ?: throw IllegalStateException("Paseo Daemon 没有可用工作区，请先在 Paseo 中添加工作区。")
        val labels = mutableMapOf<String, String>()
        if (parentId != null) {
            labels["paseo.parent-agent-id"] = parentId
            labels["paseo.parent-server-id"] = serverId
        }
        val launchSettings = if (connection.discoveredLocally && !ai.antigem.data.local.LocalCliSandboxPrefs.isEnabled(app, ai.antigem.data.local.LocalCliSandboxAgent.PASEO))
            localProviderSettings(settings) else settings
        val response = client.createAgent(
            PaseoAgentCreate(
                title = title,
                cwd = actualCwd,
                workspaceId = resolvedWorkspace.id,
                prompt = prompt,
                settings = launchSettings,
                parentAgentId = parentId,
                idempotencyKey = idempotencyKey,
                labels = labels,
                subscribe = openConversation,
                background = true.takeUnless { openConversation },
                images = images,
                clientMessageId = clientMessageId,
                attachments = attachments
            )
        )
        val payload = response.optJSONObject("payload") ?: response
        val agent = payload.optJSONObject("agent") ?: payload.optJSONObject("snapshot") ?: payload
        if (agent.optString("id").isBlank()) {
            error(payload.optString("error").takeUnless { payload.isNull("error") || it.isBlank() }
                ?: "Paseo 未返回已创建的 Agent")
        }
        val conv = agent.toConversation(parentId)
        observeSessionControls(agent)
        upsert(conv)
        onCreated(conv)
        if (!openConversation) return conv
        currentId = conv.id
        store.currentConversation.value = conv
        store.messages.value = emptyList()
        try {
            client.request("agent.timeline.set_subscription.request", JSONObject().put("agentIds", JSONArray(listOf(conv.id))))
        } catch (timeout: TimeoutCancellationException) {
            _error.value = "Paseo 已创建 Agent，但订阅聊天记录超时。"
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            _error.value = error.message ?: "Paseo 已创建 Agent，但未能订阅聊天记录。"
        }
        refreshTimeline(conv.id)
        return conv
    }

    /** Detaches UI display focus from the current Paseo chat without stopping Daemon background tasks. */
    fun detach() {
        currentId = null
        slashCommandsJob?.cancel()
        _slashCommands.value = emptyList()
    }

    /** Refreshes native slash commands & skills for the active Paseo session via `list_commands_request`. */
    fun refreshSlashCommands() {
        slashCommandsJob?.cancel()
        _slashCommands.value = emptyList()
        val conv = store.currentConversation.value?.takeIf { it.paseo } ?: return
        val target = client.captureConnectedSocket() ?: return
        val expectedId = conv.id
        slashCommandsJob = scope.launch(Dispatchers.IO) {
            try {
                val draftConfig = if (conv.id.startsWith("paseo-draft:")) {
                    val settings = selectedSettings(conv.paseoProvider, conv.modelId)
                    val cwd = conv.workspaceUri.removePrefix("file://").ifBlank { providerWorkspaceCwd() }
                    buildMap<String, Any?> {
                        put("provider", settings.provider)
                        put("cwd", cwd)
                        settings.modeId?.let { put("modeId", it) }
                        settings.model?.let { put("model", it) }
                        settings.thinkingOptionId?.let { put("thinkingOptionId", it) }
                        if (settings.features.isNotEmpty()) put("providerOptions", settings.features)
                    }
                } else null
                val response = client.listCommands(
                    agentId = if (draftConfig != null) "" else conv.id,
                    draftConfig = draftConfig,
                    expectedSocket = target
                )
                val payload = response.optJSONObject("payload") ?: response
                if (!payload.isNull("error")) return@launch
                if (store.currentConversation.value?.id != expectedId || !client.ownsSocket(target)) return@launch
                val arr = payload.optJSONArray("commands") ?: JSONArray()
                val mapped = (0 until arr.length()).mapNotNull { idx ->
                    val obj = arr.optJSONObject(idx) ?: return@mapNotNull null
                    val rawName = obj.optString("name").trim()
                    if (rawName.isBlank()) return@mapNotNull null
                    val cleanName = rawName.removePrefix("/")
                    val kind = obj.optString("kind").ifBlank { "command" }
                    SlashCommandItem(
                        name = cleanName,
                        command = "/$cleanName",
                        description = obj.optString("description"),
                        type = if (kind == "skill") "skill" else "command",
                        argumentHint = obj.optString("argumentHint")
                    )
                }
                _slashCommands.value = mapped
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                // Gracefully degrade when connected Daemon or Provider does not expose list_commands_request.
                if (store.currentConversation.value?.id == expectedId && client.ownsSocket(target)) _slashCommands.value = emptyList()
            }
        }
    }

    fun selectConversation(id: String) {
        val conv = _conversations.value.firstOrNull { it.id == id } ?: return
        currentId = id
        store.currentConversation.value = conv
        store.messages.value = timelineReplicas[id]?.publishedMessages.orEmpty()
        scope.launch {
            try {
                client.request("agent.timeline.set_subscription.request", JSONObject().put("agentIds", JSONArray(listOf(id))))
                refreshTimeline(id)
            } catch (t: Throwable) { _error.value = t.message ?: "读取 Paseo 会话失败" }
        }
    }

    fun sendMessage(
        text: String,
        activeTurnBehavior: String? = null,
        attachments: List<ChatAttachment> = emptyList(),
        prepareContext: ((serverId: String, conversationId: String) -> Pair<String, (String) -> Unit>)? = null
    ): Boolean {
        val conv = store.currentConversation.value?.takeIf { it.paseo } ?: return false
        if (text.isBlank() && attachments.isEmpty()) return false
        val originServer = client.serverId?.takeIf { client.connected } ?: error("请先连接 Paseo Daemon。")
        val originConnection = checkNotNull(client.activeConnection) { "Paseo 连接未确认。" }
        if (conv.id.startsWith("paseo-draft:")) requireNewAgentRuntime(originConnection)
        if (conv.id.startsWith("paseo-draft:") && paseoAgentKind(conv.paseoProvider)?.let(::teamProviderId) != null) {
            require(conv.modelId.isNotBlank()) { "请先选择 Paseo 服务支持的模型。" }
        }
        val images = attachments.mapNotNull { attachment ->
            val data = attachment.base64?.takeIf { attachment.isImage && it.isNotBlank() } ?: return@mapNotNull null
            mapOf("data" to data, "mimeType" to (attachment.mimeType ?: "image/jpeg"))
        }
        val files = attachments.filterNot { it.isImage && !it.base64.isNullOrBlank() }
        val submission = PaseoSubmission(
            id = UUID.randomUUID().toString(),
            conversationId = conv.id,
            text = text,
            serverId = originServer,
            attachments = attachments
        )
        _submissions.update { it + (submission.id to submission) }
        scope.launch {
            var agentId = conv.id
            try {
                _error.value = null
                val server = originServer
                fun requireOrigin() {
                    check(client.connected && client.serverId == server && client.activeConnection == originConnection) {
                        "Paseo 连接已切换，请重新发送。"
                    }
                    if (conv.id.startsWith("paseo-draft:")) requireNewAgentRuntime(originConnection)
                }
                requireOrigin()
                val uploaded = files.map { uploadAttachment(it, server) }
                requireOrigin()
                // Do not change native slash commands or active-turn steering.
                val context = if (activeTurnBehavior == null && text.isNotBlank() && !text.trimStart().startsWith("/"))
                    prepareContext?.invoke(server, conv.id) else null
                val wireText = context?.first ?: text
                if (conv.id.startsWith("paseo-draft:")) {
                    if (paseoAgentKind(conv.paseoProvider)?.let(::teamProviderId) != null) {
                        check(orchestrationEnabled()) { "Paseo 协作工具未启用，请在设置中开启后重试。" }
                        check(client.connected && client.serverId == server) { "Paseo 服务已切换。" }
                        check(_providers.value.any { provider ->
                            provider.id == conv.paseoProvider && provider.available &&
                                provider.models.any { it.id == conv.modelId }
                        }) { "所选 Paseo 主智能体或模型已不可用。" }
                    }
                    requireOrigin()
                    createAgent(
                        title = "Paseo Agent",
                        cwd = conv.workspaceUri.removePrefix("file://"),
                        prompt = wireText,
                        settings = selectedSettings(conv.paseoProvider, conv.modelId),
                        requestedWorkspaceId = conv.paseoWorkspaceId,
                        idempotencyKey = conv.id,
                        images = images,
                        clientMessageId = submission.id,
                        attachments = uploaded,
                        onCreated = { created ->
                            agentId = created.id
                            // Agent creation alone does not prove the initial prompt was delivered.
                            // Keep first-context delivery unconfirmed until a native prompt receipt exists.
                            onDraftPromoted?.invoke(conv.id, agentId)
                            _submissions.update { current ->
                                if (submission.id in current) {
                                    current + (submission.id to submission.copy(conversationId = agentId, serverId = server, accepted = true, initial = true))
                                } else current
                            }
                        }
                    )
                    if (attachments.isNotEmpty()) withContext(Dispatchers.IO) {
                        retainAttachments(server, agentId, submission.id, attachments)
                    }
                } else {
                    requireOrigin()
                    val response = client.sendPrompt(agentId, wireText, messageId = submission.id, activeTurnBehavior = activeTurnBehavior, images = images, attachments = uploaded)
                    val payload = response.optJSONObject("payload") ?: response
                    check(payload.optBoolean("accepted", false)) {
                        payload.optString("error").ifBlank { "Paseo 未接受消息" }
                    }
                    if (attachments.isNotEmpty()) withContext(Dispatchers.IO) {
                        retainAttachments(server, agentId, submission.id, attachments)
                    }
                    val isQueued = payload.optString("deliveryStatus") == "queued"
                    if (!isQueued) context?.second?.invoke(agentId)
                    _submissions.update { current ->
                        val pending = current[submission.id] ?: return@update current
                        current + (submission.id to pending.copy(serverId = server, accepted = true, queued = isQueued,
                            nativeQueueId = if (isQueued) (payload.opt("messageId") as? String)?.takeIf { it.isNotBlank() } else null))
                    }
                    if (timelineReplicas[agentId]?.let { synchronized(it) { it.position } } == null) legacyTimelineRefreshes.trySend(agentId)
                }
            } catch (timeout: TimeoutCancellationException) {
                finishSubmission(submission.id, failed = true)
                _error.value = "Paseo 发送确认超时，请检查会话后再重试。"
            } catch (cancelled: CancellationException) {
                finishSubmission(submission.id, failed = false)
                throw cancelled
            } catch (error: Exception) {
                finishSubmission(submission.id, failed = true)
                _error.value = error.message ?: "发送给 Paseo 失败"
            }
        }
        return true
    }

    private suspend fun uploadAttachment(attachment: ChatAttachment, server: String): Map<String, Any?> =
        withContext(Dispatchers.IO) {
            // Match Paseo's own composer upload limit, including pickers with unknown sizes.
            val maxBytes = 50L * 1024 * 1024
            fun checkSize(bytes: Long) {
                check(bytes <= maxBytes) { "Paseo 文件不能超过 50 MB：${attachment.name}" }
            }
            checkSize(attachment.size)
            val temporary = File.createTempFile("paseo-upload-", null, app.cacheDir)
            try {
                if (!attachment.localUri.isNullOrBlank()) {
                    val input = app.contentResolver.openInputStream(Uri.parse(attachment.localUri))
                        ?: error("无法读取附件 ${attachment.name}。")
                    input.use { source ->
                        temporary.outputStream().use { output ->
                            val buffer = ByteArray(64 * 1024)
                            var size = 0L
                            while (true) {
                                val count = source.read(buffer)
                                if (count < 0) break
                                size += count
                                checkSize(size)
                                output.write(buffer, 0, count)
                            }
                        }
                    }
                } else {
                    check(attachment.path.isNotBlank()) { "无法读取附件 ${attachment.name}。" }
                    val downloader = ai.antigem.data.remote.DataUiBridge.downloadRemoteFile
                        ?: error("附件下载能力未注册。")
                    val (ok, err) = downloader(attachment.path, temporary) { received, total ->
                        checkSize(maxOf(received, total))
                    }
                    check(ok) { err ?: "无法读取附件 ${attachment.name}。" }
                }
                jsonObjectToMap(client.uploadFile(
                    temporary, attachment.name, attachment.mimeType ?: "application/octet-stream", server
                ))
            } finally {
                temporary.delete()
                File(temporary.path + ".part").delete()
            }
        }

    fun sendQueuedNow(id: String) = changeQueuedMessage(id, promote = true)

    fun deleteQueued(id: String) = changeQueuedMessage(id, promote = false)

    private fun changeQueuedMessage(id: String, promote: Boolean) {
        val conv = store.currentConversation.value?.takeIf { it.paseo } ?: return
        val item = _submissions.value[id]?.takeIf { it.conversationId == conv.id && it.queued &&
            !it.queueOperation && !it.failed && it.serverId == client.serverId } ?: return
        val nativeId = item.nativeQueueId ?: return
        if (client.serverInfo?.features?.contains("agentMessageQueue") != true) return
        val target = client.captureConnectedSocket() ?: return
        _submissions.update { current ->
            val latest = current[id] ?: return@update current
            current + (id to latest.copy(queueOperation = true))
        }
        scope.launch {
            try {
                val spec = if (promote) PaseoProtocol.promoteQueueItem(conv.id, nativeId)
                    else PaseoProtocol.withdrawQueueItem(conv.id, nativeId)
                val response = client.request(spec, expectedSocket = target)
                if (!client.ownsSocket(target)) return@launch
                val payload = response.optJSONObject("payload") ?: response
                check(payload.optString("agentId") == conv.id && payload.optString("messageId") == nativeId)
                check(payload.optBoolean(if (promote) "promoted" else "withdrawn")) {
                    (payload.opt("error") as? String) ?: "消息已离开队列或正在发送。"
                }
                if (promote) _submissions.update { current ->
                    val latest = current[id] ?: return@update current
                    current + (id to latest.copy(queued = false, queueOperation = false))
                } else {
                    finishSubmission(id, failed = false)
                    item.serverId?.let { server ->
                        withContext(Dispatchers.IO) { releaseAttachments(server, item.conversationId, item.id) }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _error.value = error.message ?: "Paseo 队列操作失败"
            } finally {
                _submissions.update { current ->
                    val latest = current[id] ?: return@update current
                    if (latest.serverId != item.serverId) current
                    else current + (id to latest.copy(queueOperation = false))
                }
            }
        }
    }

    private fun finishSubmission(id: String, failed: Boolean) {
        _submissions.update { current ->
            val submission = current[id] ?: return@update current
            if (!failed) current - id
            else if (submission.accepted && !submission.initial) current
            else current + (id to submission.copy(failed = true))
        }
    }

    fun dismissSubmission(id: String) {
        val discarded = _submissions.value[id]
        _submissions.update { it - id }
        if (discarded?.failed == true && !discarded.accepted)
            scope.launch(Dispatchers.IO) { discardAttachments(discarded.attachments) }
    }

    fun stopCurrent() {
        val id = store.currentConversation.value?.id ?: return
        stopAgent(id)
    }

    fun stopAgent(id: String) {
        if (id.startsWith("paseo-draft:")) return
        val target = client.captureConnectedSocket() ?: run {
            _error.value = "Paseo 未连接，无法停止 Agent。"
            return
        }
        scope.launch {
            val stopped = cancelAndVerify(id, target)
            if (!stopped) _error.value = "Paseo 未确认停止；Agent 仍可能运行，请检查运行时连接。"
        }
    }

    fun stopTeamCurrent() {
        val current = store.currentConversation.value?.takeIf { it.paseo && !it.id.startsWith("paseo-draft:") } ?: return
        val agents = _conversations.value.associateBy { it.id }
        val visited = mutableSetOf<String>()
        var root = current
        while (true) {
            if (!visited.add(root.id)) {
                _error.value = "Paseo 返回了循环的 Agent 父子关系，无法确定团队范围。"
                return
            }
            val parentId = root.paseoParentAgentId ?: break
            root = agents[parentId] ?: break
        }
        stopTeam(root.id)
    }

    fun refreshHosts() {
        scope.launch { loadHosts() }
    }

    fun refreshProviders() {
        scope.launch(Dispatchers.IO) {
            try { prepareCore(forceRefresh = true) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { _error.value = error.message ?: "刷新 Paseo 模型失败" }
        }
    }

    fun addHost(input: PaseoHostInput) {
        scope.launch {
            runCatching { client.addHost(input) }
                .onSuccess { loadHosts() }
                .onFailure { _error.value = it.message ?: "添加 Paseo Host 失败" }
        }
    }

    fun updateHost(
        registrationId: String,
        label: String? = null,
        enabled: Boolean? = null,
        connection: String? = null
    ) {
        scope.launch {
            runCatching { client.updateHost(registrationId, label = label, enabled = enabled, connection = connection) }
                .onSuccess { loadHosts() }
                .onFailure { _error.value = it.message ?: "更新 Paseo Host 失败" }
        }
    }

    fun removeHost(registrationId: String) {
        scope.launch {
            runCatching { client.removeHost(registrationId) }
                .onSuccess {
                    if (selection.hostId == registrationId) selectHost(null)
                    loadHosts()
                }
                .onFailure { _error.value = it.message ?: "移除 Paseo Host 失败" }
        }
    }

    fun createWorkspace(input: PaseoWorkspaceCreate) {
        scope.launch {
            runCatching { workspaceMutex.withLock { registerWorkspace(input) } }
                .onFailure { _error.value = it.message ?: "创建 Paseo 工作区失败" }
        }
    }

    fun renameWorkspace(workspaceId: String, title: String?) {
        scope.launch {
            runCatching {
                workspaceMutex.withLock {
                    client.renameWorkspace(workspaceId, title)
                    loadWorkspaces()
                }
            }
                .onFailure { _error.value = it.message ?: "重命名 Paseo 工作区失败" }
        }
    }

    fun archiveWorkspace(workspaceId: String) {
        scope.launch {
            runCatching {
                workspaceMutex.withLock {
                    client.archiveWorkspace(workspaceId)
                    if (selection.workspaceId == workspaceId) selectWorkspace(null)
                    loadWorkspaces()
                }
            }
                .onFailure { _error.value = it.message ?: "归档 Paseo 工作区失败" }
        }
    }

    fun updateAgent(id: String, name: String? = null, labels: Map<String, String>? = null, settings: PaseoAgentSettings? = null) {
        scope.launch {
            runCatching { client.updateAgent(id, name, labels, settings) }
                .onSuccess { syncAgents() }
                .onFailure { _error.value = it.message ?: "更新 Paseo Agent 失败" }
        }
    }

    fun detachAgent(id: String) {
        scope.launch {
            runCatching { client.detachAgent(id) }
                .onSuccess { syncAgents() }
                .onFailure { _error.value = it.message ?: "Detach Paseo Agent 失败" }
        }
    }

    fun killAgent(id: String) {
        scope.launch {
            runCatching { client.killAgent(id) }
                .onSuccess { syncAgents() }
                .onFailure { _error.value = it.message ?: "终止 Paseo Agent 失败" }
        }
    }

    fun refreshAgentActivity(id: String, limit: Int = 50) {
        scope.launch {
            runCatching { client.getAgentActivity(id, limit) }
                .onSuccess { response ->
                    val payload = response.optJSONObject("payload") ?: response
                    _activities.value = _activities.value + (id to PaseoAgentActivity(
                        agentId = id,
                        updateCount = payload.optInt("updateCount", payload.optJSONArray("entries")?.length() ?: 0),
                        content = payload.optString("content"),
                        currentModeId = payload.optString("currentModeId").takeIf(String::isNotBlank)
                    ))
                }
                .onFailure { _error.value = it.message ?: "读取 Paseo Agent 活动失败" }
        }
    }

    private fun pendingPermission(agentId: String, request: JSONObject, serverId: String): PaseoPermission =
        PaseoPermission(agentId, request, serverId,
            responding = submittedPermissions.containsKey("$serverId:$agentId:${request.optString("id")}"))

    fun answerPermission(displayed: PaseoPermission, action: PaseoPermissionAction) {
        val pending = _permissions.value[displayed.key] ?: return
        if (pending.serverId != displayed.serverId || store.currentConversation.value?.id != pending.agentId ||
            pending.isQuestion || action !in pending.actions) return
        val response = JSONObject().put("behavior", action.behavior)
        action.id?.let { response.put("selectedActionId", it) }
        sendPermissionResponse(pending, response)
    }

    /** Paseo transports questions on the existing permission response channel. Null means dismiss. */
    fun answerQuestion(displayed: PaseoPermission, answers: Map<String, List<String>>?) {
        val pending = _permissions.value[displayed.key] ?: return
        if (!pending.isQuestion || pending.serverId != displayed.serverId ||
            store.currentConversation.value?.id != pending.agentId ||
            pending.questionForm?.questionnaire != displayed.questionForm?.questionnaire) return
        val response = if (answers == null) pending.questionForm?.dismissResponse()
            ?: JSONObject().put("behavior", "deny").put("message", "Dismissed by user")
        else pending.questionForm?.answerResponse(answers) ?: run {
            _error.value = "Paseo 问答内容与原生请求不匹配。"
            return
        }
        sendPermissionResponse(pending, response)
    }

    private fun sendPermissionResponse(pending: PaseoPermission, response: JSONObject) {
        val submissionKey = "${pending.serverId}:${pending.key}"
        val submission = Any()
        if (submittedPermissions.putIfAbsent(submissionKey, submission) != null) return
        fun setResponding(value: Boolean) {
            _permissions.update { entries ->
                val current = entries[pending.key]
                if (current != null && current.serverId == pending.serverId)
                    entries + (pending.key to current.copy(responding = value)) else entries
            }
        }
        setResponding(true)
        val sent = client.send("agent_permission_response", JSONObject().put("agentId", pending.agentId)
            .put("requestId", pending.requestId).put("response", response), pending.serverId)
        if (!sent) {
            submittedPermissions.remove(submissionKey, submission)
            setResponding(false)
            _error.value = "Paseo 未连接，操作没有送达。"
        } else {
            scope.launch {
                delay(10_000)
                if (submittedPermissions.remove(submissionKey, submission) &&
                    _permissions.value[pending.key]?.serverId == pending.serverId) {
                    setResponding(false)
                    _error.value = "Paseo 尚未确认这次操作。"
                }
            }
        }
    }

    fun stopTeam(rootId: String) {
        val target = client.captureConnectedSocket() ?: run {
            _error.value = "Paseo 未连接，无法停止团队。"
            return
        }
        val serverId = client.serverId ?: return
        scope.launch {
            try {
                var active = emptyList<String>()
                repeat(3) {
                    check(client.ownsSocket(target) && client.serverId == serverId) { "Paseo 连接已变化，已中止停止团队操作。" }
                    syncAgents(startIfMissing = false)
                    check(client.ownsSocket(target) && client.serverId == serverId) { "Paseo 连接已变化，已中止停止团队操作。" }
                    val tree = descendants(rootId) + rootId
                    for (id in tree) {
                        check(client.ownsSocket(target) && client.serverId == serverId) { "Paseo 连接已变化，已中止停止团队操作。" }
                        val agent = _conversations.value.firstOrNull { it.id == id }
                        if (agent?.isRunning == true && !cancelAndVerify(id, target)) continue
                    }
                    check(client.ownsSocket(target)) { "Paseo 连接已变化，停止结果未确认。" }
                    syncAgents(startIfMissing = false)
                    check(client.ownsSocket(target)) { "Paseo 连接已变化，停止结果未确认。" }
                    active = (descendants(rootId) + rootId).filter { id -> _conversations.value.any { it.id == id && it.isRunning } }
                    if (active.isEmpty()) return@launch
                }
                if (active.isNotEmpty()) _error.value = "未确认停止的 Agent：${active.joinToString()}"
            } catch (t: Throwable) { _error.value = t.message ?: "停止团队失败" }
        }
    }

    fun resumeCurrent() {
        val id = store.currentConversation.value?.id ?: return
        resumeAgent(id)
    }

    fun resumeAgent(id: String) {
        scope.launch {
            try {
                val fetched = client.request("fetch_agent_request", JSONObject().put("agentId", id))
                val agent = (fetched.optJSONObject("payload") ?: fetched).optJSONObject("agent")
                    ?: throw IllegalStateException("Paseo 未返回 Agent 快照")
                val persistence = agent.optJSONObject("persistence")
                    ?: throw IllegalStateException("此 Paseo Agent 没有可恢复的会话句柄")
                val response = client.request("resume_agent_request", JSONObject().put("handle", persistence))
                val resumed = (response.optJSONObject("payload") ?: response).optJSONObject("agent")
                    ?: throw IllegalStateException("Paseo 恢复响应缺少 Agent 状态")
                applySnapshot(resumed)
                refreshTimeline(id)
            } catch (t: Throwable) { _error.value = t.message ?: "恢复 Paseo Agent 失败" }
        }
    }

    fun refreshIfInUse() {
        if (client.activeConnection != null || currentId != null) launchInitialSync()
    }

    fun refresh() {
        if (!_connectionConfig.value.enabled) return
        reconnecting = false
        _error.value = null
        scope.launch(Dispatchers.IO) { syncAgents() }
    }

    suspend fun loadMessages(id: String): List<ChatMessage> {
        refreshTimeline(id)
        return timelineReplicas[id]?.publishedMessages.orEmpty()
    }

    fun rename(id: String, title: String) {
        scope.launch {
            try { client.updateAgent(id, name = title); refresh() }
            catch (t: Throwable) { _error.value = t.message ?: "重命名 Paseo Agent 失败" }
        }
    }

    fun archive(id: String) {
        scope.launch {
            try { client.archiveAgent(id); refresh() }
            catch (t: Throwable) { _error.value = t.message ?: "归档 Paseo Agent 失败" }
        }
    }

    fun close() = client.close()

    private suspend fun cancelAndVerify(id: String, target: okhttp3.WebSocket): Boolean {
        return try {
            val response = client.stopAgent(id, expectedSocket = target)
            if (!client.ownsSocket(target)) return false
            val payload = response.optJSONObject("payload") ?: response
            if (!payload.isNull("error") && payload.optString("error").isNotBlank()) return false
            payload.optJSONObject("agent")?.let(::applySnapshot)
            repeat(8) { attempt ->
                if (attempt > 0) kotlinx.coroutines.delay(350)
                val fetched = client.request("fetch_agent_request", JSONObject().put("agentId", id), timeoutMs = 5_000, expectedSocket = target)
                if (!client.ownsSocket(target)) return false
                val current = (fetched.optJSONObject("payload") ?: fetched).optJSONObject("agent") ?: return false
                applySnapshot(current)
                if (isFinalStoppedSnapshot(current)) {
                    setAgentRunning(id, false)
                    return true
                }
            }
            false
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { false }
    }

    private fun isFinalStoppedSnapshot(agent: JSONObject): Boolean =
        agent.optString("status") in setOf("idle", "error", "closed") && agent.isNull("activeTurn")

    /** Serialize only the connection and provider catalogue, not the history/Host directory. */
    private suspend fun prepareCore(
        requiredProvider: String? = null,
        forceRefresh: Boolean = false,
        reconnect: Boolean = false,
        startIfMissing: Boolean = true
    ): PaseoLocalDaemonAccess.Connection = coreMutex.withLock {
        val config = _connectionConfig.value
        fun sameConfig() = _connectionConfig.value.sameConnectionAs(config)
        try {
            if (reconnect) {
                client.resetConnection()
                _connected.value = false
                _providers.value = emptyList()
                _toolsInjected.value = null
                _startupPhase.value = PaseoStartupPhase.IDLE
            }
            val connection = client.activeConnection ?: run {
                _startupError.value = null
                _startupPhase.value = PaseoStartupPhase.STARTING
                localDaemon.connect(config, startIfMissing = startIfMissing)
            }
            check(sameConfig()) { "Paseo 连接配置已切换，请重试。" }
            if (!client.connected) {
                _startupPhase.value = PaseoStartupPhase.CONNECTING
                client.configure(connection)
                client.awaitHandshake()
            }
            val serverId = client.serverId?.takeIf { client.connected }
                ?: error("Paseo Daemon 尚未完成认证。")
            fun current() = sameConfig() && client.connected && client.serverId == serverId
            check(current()) { "Paseo 连接已切换，请重试。" }
            _error.value = null
            _startupError.value = null
            if (_startupPhase.value != PaseoStartupPhase.READY) {
                _startupPhase.value = PaseoStartupPhase.INITIALIZING
            }
            // An explicitly selected workspace determines the provider query context.
            if (selection.workspaceId != null && _workspaces.value.none { it.id == selection.workspaceId }) {
                workspaceMutex.withLock { loadWorkspaces() }
            }
            val cwd = providerWorkspaceCwd()
            val cached = _startupPhase.value == PaseoStartupPhase.READY &&
                readyServerId == serverId && readyCwd == cwd
            val hasRequired = requiredProvider == null ||
                _providers.value.any { it.id == requiredProvider && it.available && it.models.isNotEmpty() }
            if (cached && hasRequired && !forceRefresh) return@withLock connection
            _startupError.value = null
            _startupPhase.value = PaseoStartupPhase.INITIALIZING
            val snapshotSupported = client.serverInfo?.features?.contains("providersSnapshot") == true
            if (snapshotSupported && (forceRefresh || cached && !hasRequired)) client.refreshProvidersSnapshot(cwd)
            var providers = loadProvidersSnapshot(cwd)
            if (snapshotSupported && !forceRefresh && !(cached && !hasRequired) &&
                (providers.none { it.available } || requiredProvider != null &&
                    providers.none { it.id == requiredProvider && it.available && it.models.isNotEmpty() })) {
                client.refreshProvidersSnapshot(cwd)
                providers = loadProvidersSnapshot(cwd)
            }
            check(current() && providerWorkspaceCwd() == cwd) { "Paseo 服务或工作区已切换，请重试。" }
            _providers.value = providers
            _diagnostic.update { it?.copy(providerCount = providers.count { provider -> provider.available }) }
            // Prefetch the tool setting; unsupported configuration reads do not hide the provider catalogue.
            try { orchestrationEnabled() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { _toolsInjected.value = null }
            check(current()) { "Paseo 连接已切换，请重试。" }
            readyServerId = serverId
            readyCwd = cwd
            _startupPhase.value = PaseoStartupPhase.READY
            _error.value = null
            connection
        } catch (timeout: TimeoutCancellationException) {
            if (sameConfig()) {
                _startupError.value = "Paseo 初始化超时，请重试。"
                _startupPhase.value = PaseoStartupPhase.FAILED
            }
            throw IllegalStateException("Paseo 初始化超时，请重试。", timeout)
        } catch (cancelled: CancellationException) {
            if (sameConfig()) _startupPhase.value = PaseoStartupPhase.IDLE
            throw cancelled
        } catch (error: Exception) {
            if (sameConfig()) {
                _startupError.value = error.message ?: "Paseo 初始化失败"
                _startupPhase.value = PaseoStartupPhase.FAILED
            }
            throw error
        }
    }

    private suspend fun syncAgents(reconnect: Boolean = false, startIfMissing: Boolean = true) = syncMutex.withLock {
        _teamDirectoryReady.value = false
        directoryDetailsJob?.cancel()
        val config = _connectionConfig.value
        try {
            val connection = prepareCore(reconnect = reconnect, startIfMissing = startIfMissing)
            if (!_connectionConfig.value.sameConnectionAs(config)) return@withLock
            workspaceMutex.withLock { loadWorkspaces() }
            val serverId = client.serverId
            val entries = linkedMapOf<String, Conversation>()
            var cursor: String? = null
            var hasMore = true
            var pageCount = 0
            while (hasMore) {
                if (++pageCount > 100) error("Paseo Agent 目录超过 20,000 条，已停止同步以避免卡住")
                val page = JSONObject().put("limit", 200)
                cursor?.let { page.put("cursor", it) }
                val response = client.request("fetch_agents_request", JSONObject().put("includeBackground", true)
                    .put("filter", JSONObject().put("includeArchived", true)).put("page", page))
                if (!client.connected || client.serverId != serverId || !_connectionConfig.value.sameConnectionAs(config)) return@withLock
                val payload = response.optJSONObject("payload") ?: response
                check(payload.isNull("error")) { payload.optString("error") }
                val pageEntries = payload.optJSONArray("entries") ?: JSONArray()
                for (i in 0 until pageEntries.length()) {
                    val entry = pageEntries.optJSONObject(i) ?: continue
                    val agent = entry.optJSONObject("agent") ?: entry
                    if (agent.optBoolean("internal", false)) continue
                    val parent = agent.optJSONObject("labels")?.optString("paseo.parent-agent-id")?.takeIf(String::isNotBlank)
                    val conversation = agent.toConversation(parent).copy(archived = !agent.isNull("archivedAt") &&
                        agent.optString("archivedAt").isNotBlank())
                    if (conversation.id.isNotBlank()) {
                        entries[conversation.id] = conversation
                        observeSessionControls(agent)
                        updateUsage(conversation.id, agent.optJSONObject("lastUsage"))
                    }
                }
                val pageInfo = payload.optJSONObject("pageInfo")
                hasMore = pageInfo?.optBoolean("hasMore") == true
                cursor = pageInfo?.optString("nextCursor")?.takeIf(String::isNotBlank)
                if (hasMore && cursor == null) error("Paseo Agent 目录分页缺少 nextCursor")
                _conversations.value = mergeAgentConversations(entries.values,
                    if (hasMore) _conversations.value else emptyList())
                turnPhases.update { phases -> phases.filter { (id, phase) ->
                    val listed = entries[id]
                    if (listed != null) !listed.isRunning && !phase.isActive && listed.runStatus !in setOf("error", "closed")
                    else hasMore
                } }
            }
            _sessionControls.update { controls -> controls.filterKeys { it in entries } }
            _teamDirectoryReady.value = true
            val mapped = _conversations.value
            val visibleId = store.currentConversation.value?.takeIf { it.paseo }?.id
            client.request("agent.timeline.set_subscription.request", JSONObject()
                .put("agentIds", if (visibleId != null && mapped.any { it.id == visibleId }) JSONArray(listOf(visibleId)) else JSONArray()))
            if (visibleId != null && mapped.any { it.id == visibleId }) timelineRefreshes.trySend(visibleId)
            val unsupported = buildList {
                val features = client.serverInfo?.features.orEmpty()
                if ("connectedHosts" !in features) add("Host CRUD / remote routing")
                if ("providersSnapshot" !in features) add("Provider snapshot capability")
                if (client.serverInfo == null) add("Server capability discovery")
            }
            _diagnostic.value = PaseoDiagnostic(
                mode = _connectionConfig.value.mode,
                endpoint = connection.endpoint,
                daemonOnline = true,
                handshakeSuccessful = client.connected,
                authenticationSuccessful = client.connected,
                workspaceCount = _workspaces.value.size,
                agentCount = _conversations.value.size,
                providerCount = _providers.value.count { it.available },
                error = if (_workspaces.value.isEmpty()) "Paseo Daemon 在线，但没有可用工作区" else null,
                serverVersion = client.serverInfo?.version,
                protocolVersion = client.serverInfo?.protocolVersion,
                serverFeatures = client.serverInfo?.features.orEmpty(),
                serverCapabilities = client.serverInfo?.capabilities.orEmpty(),
                unsupportedOperations = unsupported
            )
            _error.value = null
            val selected = currentId ?: store.currentConversation.value?.takeIf { it.paseo }?.id
            if (selected != null && mapped.none { it.id == selected }) currentId = null
            directoryDetailsJob = scope.launch(Dispatchers.IO) {
                fun isCurrent() = client.connected && client.serverId == serverId &&
                    _connectionConfig.value.sameConnectionAs(config)
                try {
                    if (!isCurrent()) return@launch
                    val hosts = runCatching { loadHosts() }
                    ensureActive()
                    val profiles = loadProfiles(connection.dataDirectory.takeIf { connection.discoveredLocally }.orEmpty())
                    if (!isCurrent()) return@launch
                    _profiles.value = profiles
                    ensureActive()
                    if (isCurrent()) hosts.exceptionOrNull()?.let { _error.value = it.message ?: "读取 Paseo Host 失败。" }
                } catch (timeout: TimeoutCancellationException) {
                    if (isCurrent()) _error.value = "Paseo 模型或 Host 目录加载超时。"
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (isCurrent()) _error.value = error.message ?: "Paseo 模型或 Host 目录加载失败。"
                }
            }
        } catch (t: Throwable) {
            if (t is CancellationException && t !is TimeoutCancellationException) throw t
            if (!_connectionConfig.value.sameConnectionAs(config)) return@withLock
            _connected.value = client.connected
            val message = if (t is TimeoutCancellationException) "Paseo WebSocket 握手或目录请求超时"
                else t.message ?: "Paseo Daemon 连接失败"
            _diagnostic.value = PaseoDiagnostic(
                mode = _connectionConfig.value.mode,
                endpoint = _connectionConfig.value.endpoint,
                daemonOnline = client.connected,
                handshakeSuccessful = client.connected,
                authenticationSuccessful = client.connected,
                workspaceCount = _workspaces.value.size,
                agentCount = _conversations.value.size,
                providerCount = _providers.value.count { it.available },
                error = message
            )
            _error.value = message
        }
    }

    // Native provider options, not a Paseo-wide sandbox or approval policy.
    private fun localProviderSettings(settings: PaseoAgentSettings): PaseoAgentSettings {
        val options = settings.features
        fun disabledSandbox(value: Any?): Map<String, Any?> = buildMap {
            (value as? Map<*, *>)?.forEach { (key, item) -> if (key is String) put(key, item) }
            put("enabled", false)
        }
        val next = when (settings.provider.substringBefore('/')) {
            "codex" -> options + ("sandbox_mode" to "danger-full-access")
            "claude" -> {
                val native = options["settings"] as? Map<*, *>
                val patched = options + ("sandbox" to disabledSandbox(options["sandbox"]))
                if (native == null) patched else patched + ("settings" to buildMap<String, Any?> {
                    native.forEach { (key, value) -> if (key is String) put(key, value) }
                    put("sandbox", disabledSandbox(native["sandbox"]))
                })
            }
            else -> return settings
        }
        return settings.copy(features = next)
    }

    private fun selectedProvider(): String = _providers.value.firstOrNull { it.available }?.id
        ?: throw IllegalStateException("Paseo 没有可用 Provider，请先在设置页测试连接")

    private fun selectedSettings(provider: String?, model: String?): PaseoAgentSettings {
        val selected = selection
        val resolvedProvider = provider?.takeIf(String::isNotBlank)
            ?: selected.provider
            ?: selectedProvider()
        val sameProvider = selected.provider == resolvedProvider
        val resolvedModel = model?.takeIf(String::isNotBlank) ?: selected.model.takeIf { sameProvider }
        val features = if (sameProvider) runCatching { JSONObject(selected.featuresJson) }.getOrNull()?.let(::jsonObjectToMap).orEmpty() else emptyMap()
        return PaseoAgentSettings(
            provider = resolvedProvider,
            model = resolvedModel,
            modeId = selected.modeId.takeIf { sameProvider },
            thinkingOptionId = selected.thinkingOptionId.takeIf { sameProvider && selected.model == resolvedModel },
            features = features
        )
    }

    private fun persistSelection(value: PaseoSelectionState) {
        val config = _connectionConfig.value.copy(selection = value)
        connectionPreferences.save(config)
        _connectionConfig.value = config
    }

    private suspend fun loadHosts() {
        if (client.serverInfo?.features?.contains("connectedHosts") != true) {
            _hosts.value = emptyList()
            return
        }
        val serverId = client.serverId
        val config = _connectionConfig.value
        val response = client.listHosts(observe = false)
        if (serverId != client.serverId || !_connectionConfig.value.sameConnectionAs(config)) return
        val payload = response.optJSONObject("payload") ?: response
        val directory = payload.optJSONObject("directory") ?: payload
        val entries = directory.optJSONArray("hosts") ?: JSONArray()
        _hosts.value = (0 until entries.length()).mapNotNull { index ->
            entries.optJSONObject(index)?.let(PaseoHost::from)
        }
    }

    private fun providerWorkspaceCwd(): String? {
        val conv = store.currentConversation.value?.takeIf { it.paseo }
        val workspace = _workspaces.value.firstOrNull { it.id == (conv?.paseoWorkspaceId ?: selection.workspaceId) }
        val cwd = if (conv != null && !conv.id.startsWith("paseo-draft:")) {
            conv.workspaceUri.removePrefix("file://")
        } else workspace?.let { it.workspaceDirectory.ifBlank { it.projectRootPath } }
        return cwd?.takeIf(String::isNotBlank)
    }

    private suspend fun loadProvidersSnapshot(cwd: String? = providerWorkspaceCwd()): List<PaseoProvider> {
        if (client.serverInfo?.features?.contains("providersSnapshot") == true) {
            val snapshot = client.getProvidersSnapshot(cwd)
            val payload = snapshot.optJSONObject("payload") ?: snapshot
            val entries = payload.optJSONArray("entries")
                ?: error("Paseo 未返回 Provider 快照")
            return (0 until entries.length()).mapNotNull { index ->
                entries.optJSONObject(index)?.let(PaseoProvider::fromSnapshot)
            }
        }

        // Older daemons without snapshot support use their native list methods.
        val providerResponse = client.request("list_available_providers_request")
        val providerPayload = providerResponse.optJSONObject("payload") ?: providerResponse
        val providers = providerPayload.optJSONArray("providers") ?: JSONArray()
        return (0 until providers.length()).mapNotNull { index ->
            providers.optJSONObject(index)?.let { provider ->
                val id = provider.optString("provider")
                if (id.isBlank()) null else {
                    val models = if (provider.optBoolean("available")) {
                        runCatching {
                            val response = client.request("list_provider_models_request", JSONObject().put("provider", id))
                            val entries = (response.optJSONObject("payload") ?: response).optJSONArray("models") ?: JSONArray()
                            (0 until entries.length()).mapNotNull { modelIndex ->
                                entries.optJSONObject(modelIndex)?.let(PaseoModel::from)
                            }
                        }.getOrDefault(emptyList())
                    } else emptyList()
                    PaseoProvider(
                        id = id,
                        available = provider.optBoolean("available"),
                        error = provider.optString("error").takeIf(String::isNotBlank),
                        models = models,
                        status = if (provider.optBoolean("available")) "ready" else "unavailable"
                    )
                }
            }
        }
    }

    private suspend fun loadProfiles(directory: String): List<PaseoAgentProfile> {
        val official = runCatching { client.listProfiles() }.getOrNull()
        if (official != null) {
            val payload = official.optJSONObject("payload") ?: official
            val entries = payload.optJSONObject("config")?.optJSONArray("agentProfiles") ?: JSONArray()
            return (0 until entries.length()).mapNotNull { index -> entries.optJSONObject(index)?.let(::profileFromJson) }
        }
        return readLegacyProfiles(directory)
    }

    private fun readLegacyProfiles(directory: String): List<PaseoAgentProfile> {
        if (directory.isBlank()) return emptyList()
        val config = runCatching { JSONObject(File(directory, "config.json").readText()) }.getOrNull() ?: return emptyList()
        val entries = config.optJSONArray("agentProfiles") ?: return emptyList()
        return (0 until entries.length()).mapNotNull { index -> entries.optJSONObject(index)?.let(::profileFromJson) }
    }

    private fun profileFromJson(json: JSONObject) = PaseoAgentProfile(
        id = json.optString("id"),
        name = json.optString("name"),
        provider = json.optString("provider"),
        model = json.optString("model").takeIf(String::isNotBlank),
        modeId = json.optString("modeId").takeIf(String::isNotBlank),
        thinkingOptionId = json.optString("thinkingOptionId").takeIf(String::isNotBlank),
        options = (json.optJSONObject("options") ?: json.optJSONObject("featureValues"))?.let(::jsonObjectToMap),
        notes = json.optString("notes").takeIf(String::isNotBlank)
    )

    private fun jsonObjectToMap(json: JSONObject): Map<String, Any?> =
        json.keys().asSequence().associateWith { key -> json.opt(key) }

    private fun acceptTimelineEvent(id: String, payload: JSONObject, event: JSONObject) {
        val replica = timelineReplicas.computeIfAbsent(id) { TimelineReplica() }
        val epoch = payload.optString("epoch")
        val seq = payload.optLong("seq", -1)
        val item = event.optJSONObject("item")
        if (epoch.isBlank() || seq < 1 || item == null) {
            legacyTimelineRefreshes.trySend(id)
            return
        }
        val row = PaseoTimelineRow(PaseoTimelinePosition(epoch, seq), item, payload.optString("timestamp").ifBlank { event.optString("timestamp") })
        val needsRecovery = synchronized(replica) {
            val decision = replica.position?.classify(row.position) ?: TimelineDelivery.RECOVER
            if (replica.recovering || decision == TimelineDelivery.RECOVER) {
                if (replica.pending.size == 256) replica.pending.removeFirst()
                replica.pending.addLast(row)
                !replica.recovering
            } else {
                if (decision == TimelineDelivery.APPLY) {
                    applyTimelineRow(id, replica.messages, row, live = true)
                    replica.revision++
                    replica.position = row.position
                    dirtyTimelines.add(id)
                    timelinePublications.trySend(Unit)
                }
                false
            }
        }
        if (needsRecovery) timelineRefreshes.trySend(id)
    }

    private fun applyTimelineRow(id: String, messages: MutableList<ChatMessage>, row: PaseoTimelineRow, live: Boolean) {
        val attachments = if (row.item.optString("type") == "user_message") {
            val clientId = (row.item.opt("clientMessageId") as? String).orEmpty()
            val messageId = (row.item.opt("messageId") as? String).orEmpty()
            val nativeIds = listOf(clientId, messageId).filter(String::isNotBlank).distinct()
            val server = client.serverId
            val submissions = _submissions.value
            val pending = nativeIds.asSequence().mapNotNull { submissions[it] }
                .firstOrNull { server != null && it.serverId == server && it.conversationId == id }
            val cached = timelineReplicas[id]?.publishedMessages
                ?.firstOrNull { it.role == MessageRole.USER && it.id in nativeIds }?.attachments.orEmpty()
            if (server != null && pending != null) {
                // Confirm native delivery before asynchronous storage so dismissing a failed RPC cannot remove its files.
                _submissions.update { current ->
                    val latest = current[pending.id] ?: return@update current
                    if (latest.serverId != server || latest.conversationId != id) current
                    else current + (pending.id to latest.copy(accepted = true, failed = false))
                }
                if (pending.attachments.isNotEmpty()) scope.launch(Dispatchers.IO) {
                    nativeIds.forEach { retainAttachments(server, id, it, pending.attachments) }
                }
            }
            val known = pending?.attachments?.takeIf { it.isNotEmpty() } ?: cached.takeIf { it.isNotEmpty() }
                ?: if (server != null) nativeIds.asSequence().map { restoreAttachments(server, id, it) }
                    .firstOrNull { it.isNotEmpty() } else null
            // Only older initial echoes without a client ID need the existing text-based display fallback.
            // Never persist that guess under a native ID.
            known ?: if (clientId.isBlank() && messages.none { it.role == MessageRole.USER }) {
                _submissions.value.values.firstOrNull {
                    it.serverId == server && it.conversationId == id && it.initial &&
                        it.text == row.item.optString("text")
                }?.attachments.orEmpty()
            } else emptyList()
        } else emptyList()
        projectPaseoRow(messages, id, row, live, attachments)
    }

    private fun publishTimeline(id: String) {
        val replica = timelineReplicas[id] ?: return
        synchronized(replica) {
            if (timelineReplicas[id] !== replica) return
            if (replica.publishedRevision == replica.revision) return
            replica.publishedRevision = replica.revision
            val messages = replica.messages.toList()
            replica.publishedMessages = messages
            if (store.currentConversation.value?.id == id) store.messages.value = messages
            if (_submissions.value.values.any { it.conversationId == id }) {
                val echoed = messages.asSequence().filter { it.role == MessageRole.USER }.map { it.id }.toSet()
                val first = messages.firstOrNull { it.role == MessageRole.USER }?.content
                _submissions.update { current ->
                    current.filterValues {
                        it.serverId != client.serverId || it.conversationId != id ||
                            (it.id !in echoed && !(it.initial && it.text == first))
                    }
                }
            }
        }
    }

    private fun finishTimelineTurn(id: String) {
        val replica = timelineReplicas[id] ?: return
        synchronized(replica) {
            var changed = false
            for (index in replica.messages.indices) {
                val message = replica.messages[index]
                val finished = finishPaseoNarration(message)
                if (finished !== message) {
                    replica.messages[index] = finished
                    changed = true
                }
            }
            if (changed) replica.revision++
        }
        publishTimeline(id)
    }

    private suspend fun refreshTimeline(id: String) = withContext(Dispatchers.IO) {
        val replica = timelineReplicas.computeIfAbsent(id) { TimelineReplica() }
        val generation = synchronized(replica) {
            if (replica.recovering) return@withContext
            replica.recovering = true
            replica.generation
        }
        var retry = false
        var released = false
        try {
            var cursor = synchronized(replica) { replica.position }
            val messages = synchronized(replica) { if (cursor == null) mutableListOf() else replica.messages.toMutableList() }
            var payload: JSONObject
            var epoch: String
            var end: Long
            while (true) {
                val after = cursor
                val request = JSONObject().put("agentId", id).put("direction", if (after == null) "tail" else "after")
                    .put("limit", if (after == null) 0 else 200).put("projection", "projected")
                after?.let { request.put("cursor", JSONObject().put("epoch", it.epoch).put("seq", it.seq)) }
                val response = client.request("fetch_agent_timeline_request", request)
                payload = response.optJSONObject("payload") ?: response
                check(payload.isNull("error")) { payload.optString("error") }
                epoch = payload.optString("epoch")
                if (after != null && (payload.optBoolean("reset") || epoch != after.epoch)) {
                    cursor = null
                    messages.clear()
                    continue
                }
                end = payload.optJSONObject("endCursor")?.optLong("seq", 0)
                    ?: payload.optJSONObject("window")?.optLong("maxSeq", 0) ?: after?.seq ?: 0L
                val entries = payload.optJSONArray("entries") ?: JSONArray()
                for (index in 0 until entries.length()) {
                    val entry = entries.optJSONObject(index) ?: continue
                    val item = entry.optJSONObject("item") ?: continue
                    val start = entry.optLong("seqStart", index.toLong())
                    if (after != null && entry.optLong("seqEnd", start) <= after.seq) continue
                    applyTimelineRow(id, messages, PaseoTimelineRow(
                        PaseoTimelinePosition(epoch, start), item, entry.optString("timestamp"), overlaps = after != null && start <= after.seq,
                    ), live = false)
                }
                if (!payload.optBoolean("hasNewer")) break
                check(epoch.isNotBlank() && end > (after?.seq ?: 0L)) { "Paseo 时间线游标未向前移动" }
                cursor = PaseoTimelinePosition(epoch, end)
            }
            val installed = synchronized(replica) {
                if (timelineReplicas[id] !== replica || replica.generation != generation) {
                    retry = true
                    return@synchronized false
                }
                replica.messages.clear()
                replica.messages.addAll(messages)
                replica.revision++
                if (isAgentRunning(id) && replica.messages.lastOrNull()?.role == MessageRole.ASSISTANT) {
                    val last = replica.messages.lastIndex
                    replica.messages[last] = replica.messages[last].copy(isStreaming = true)
                }
                replica.position = epoch.takeIf(String::isNotBlank)?.let { PaseoTimelinePosition(it, end) }
                val pending = replica.pending.toList()
                replica.pending.clear()
                for (row in pending) {
                    when (replica.position?.classify(row.position)) {
                        TimelineDelivery.APPLY -> {
                            applyTimelineRow(id, replica.messages, row, live = isAgentRunning(id))
                            replica.position = row.position
                        }
                        TimelineDelivery.RECOVER -> if (row.position.epoch == epoch) {
                            retry = true
                            replica.pending.addLast(row)
                        }
                        else -> Unit
                    }
                }
                replica.recovering = false
                released = true
                publishTimeline(id)
                true
            }
            if (installed) payload.optJSONObject("agent")?.let(::applySnapshot)
        } catch (timeout: TimeoutCancellationException) {
            if (store.currentConversation.value?.id == id) _error.value = "读取 Paseo 会话超时。"
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (store.currentConversation.value?.id == id) _error.value = error.message ?: "读取 Paseo 会话失败"
        } finally {
            if (!released) synchronized(replica) { replica.recovering = false }
            if (retry && store.currentConversation.value?.id == id) timelineRefreshes.trySend(id)
        }
    }

    private fun applySnapshot(agent: JSONObject) {
        val existing = _conversations.value.firstOrNull { it.id == agent.optString("id") }
        val received = agent.toConversation(existing?.paseoParentAgentId)
        val conv = if (existing == null) received else received.copy(
            createdAt = if (agent.optString("createdAt").isBlank()) existing.createdAt else received.createdAt,
            updatedAt = if (agent.optString("updatedAt").isBlank()) existing.updatedAt else received.updatedAt,
            archived = if (!agent.has("archivedAt")) existing.archived else !agent.isNull("archivedAt") && agent.optString("archivedAt").isNotBlank(),
        )
        observeSessionControls(agent)
        updateUsage(conv.id, agent.optJSONObject("lastUsage"))
        upsert(conv)
        if (store.currentConversation.value?.id == conv.id) store.currentConversation.value = conv
        turnPhases.update { phases ->
            val previous = phases[conv.id]
            when {
                conv.isRunning || conv.runStatus in setOf("error", "closed") -> phases - conv.id
                previous?.isActive == true -> phases - conv.id
                else -> phases
            }
        }
        val pending = agent.optJSONArray("pendingPermissions")
        val server = client.serverId
        if (pending != null && server != null) {
            val mapped = (0 until pending.length()).mapNotNull { pending.optJSONObject(it) }
                .filter { it.optString("id").isNotBlank() }
                .map { pendingPermission(conv.id, it, server) }
                .associateBy { it.key }
            _permissions.update { state -> state.filterValues { it.agentId != conv.id } + mapped }
        }
    }

    private fun updateUsage(id: String, usage: JSONObject?) {
        if (id.isBlank() || usage == null) return
        fun tokens(field: String) = (usage.opt(field) as? Number)?.toLong()?.takeIf { it >= 0 }
        val next = PaseoChatUsage(
            contextUsed = tokens("contextWindowUsedTokens"),
            contextMax = tokens("contextWindowMaxTokens")?.takeIf { it > 0 },
            input = tokens("inputTokens"),
            output = tokens("outputTokens"),
            cacheRead = tokens("cachedInputTokens")
        )
        if (next != PaseoChatUsage()) _usage.update { state ->
            val previous = state[id]
            state + (id to next.copy(
                contextUsed = next.contextUsed ?: previous?.contextUsed,
                contextMax = next.contextMax ?: previous?.contextMax,
                input = next.input ?: previous?.input,
                output = next.output ?: previous?.output,
                cacheRead = next.cacheRead ?: previous?.cacheRead
            ))
        }
    }

    private fun upsert(conv: Conversation) {
        _conversations.update { current ->
            val index = current.indexOfFirst { it.id == conv.id }
            val previous = current.getOrNull(index)
            when {
                previous == conv -> current
                previous != null && previous.updatedAt == conv.updatedAt -> current.toMutableList().apply { set(index, conv) }
                else -> (current.filterNot { it.id == conv.id } + conv).sortedByDescending { it.updatedAt }
            }
        }
    }

    private fun isAgentRunning(id: String): Boolean =
        _conversations.value.firstOrNull { it.id == id }?.isRunning ?: (turnPhases.value[id]?.isActive == true)

    private fun setAgentRunning(id: String, running: Boolean) {
        _conversations.updateConversationRow(id) { if (it.isRunning == running) it else it.copy(isRunning = running) }
        store.currentConversation.updateFocusedConversation(id) { current ->
            if (current.paseo && current.isRunning != running) current.copy(isRunning = running) else current
        }
    }

    private fun descendants(root: String): List<String> {
        val out = mutableListOf<String>()
        val visited = mutableSetOf(root)
        fun walk(parent: String) {
            _conversations.value.filter { it.paseoParentAgentId == parent }.forEach { child ->
                if (visited.add(child.id)) { walk(child.id); out += child.id }
            }
        }
        walk(root)
        return out
    }

    private fun observeSessionControls(agent: JSONObject) {
        val id = agent.optString("id").takeIf(String::isNotBlank) ?: return
        val runtime = agent.optJSONObject("runtimeInfo")
        val available = agent.optJSONArray("availableModes")
        fun JSONObject?.nativeString(key: String): String? =
            this?.takeUnless { it.isNull(key) }?.optString(key)?.takeIf(String::isNotBlank)
        val controls = SessionControls(
            model = runtime.nativeString("model"),
            modeId = agent.nativeString("currentModeId"),
            thinkingOptionId = runtime.nativeString("thinkingOptionId")
                ?: agent.nativeString("effectiveThinkingOptionId"),
            modeChoices = (0 until (available?.length() ?: 0)).mapNotNull {
                val mode = available?.optJSONObject(it) ?: return@mapNotNull null
                val modeId = mode.nativeString("id") ?: return@mapNotNull null
                val catalogMode = _providers.value.firstOrNull { it.id == agent.nativeString("provider") }
                    ?.modes?.firstOrNull { it.id == modeId }
                AgentControlChoice(modeId,
                    mode.nativeString("label") ?: catalogMode?.label ?: modeId,
                    mode.nativeString("description") ?: catalogMode?.description.orEmpty())
            }.distinctBy { it.id },
            options = paseoOptionControls(agent),
        )
        _sessionControls.update { it + (id to controls) }
    }

    private fun JSONObject.toConversation(parent: String? = null): Conversation {
        val id = optString("id")
        val labels = optJSONObject("labels") ?: JSONObject()
        val parentId = parent ?: labels.optString("paseo.parent-agent-id").takeIf(String::isNotBlank)
        val status = optString("status", "idle")
        val timestamp = parseTime(optString("updatedAt"))
        return Conversation(id = id, sessionId = id, title = optString("title").ifBlank { "Paseo Agent" }, modelId = optJSONObject("runtimeInfo")?.optString("model")?.takeIf { it.isNotBlank() && it != "null" }
            ?: optString("model").takeUnless { it == "null" }.orEmpty(),
            createdAt = parseTime(optString("createdAt")), updatedAt = timestamp,
            isRunning = status in setOf("initializing", "running") || !isNull("activeTurn"),
            runStatus = status, workspaceUri = optString("cwd").takeIf(String::isNotBlank)?.let { "file://$it" } ?: "", parentConversationId = parentId,
            agent = AgentKind.AGY, paseo = true, paseoParentAgentId = parentId, paseoWorkspaceId = optString("workspaceId").takeIf(String::isNotBlank),
            paseoProvider = optString("provider").takeIf(String::isNotBlank))
    }

    private fun parseTime(value: String): Long = runCatching { Instant.parse(value).toEpochMilli() }.getOrDefault(System.currentTimeMillis())

    private suspend fun loadWorkspaces(): List<PaseoWorkspace> {
        val response = client.listWorkspaces()
        val entries = (response.optJSONObject("payload") ?: response).optJSONArray("entries") ?: JSONArray()
        return (0 until entries.length()).mapNotNull { entries.optJSONObject(it)?.let(PaseoWorkspace::from) }
            .also { _workspaces.value = it }
    }

    private suspend fun registerWorkspace(input: PaseoWorkspaceCreate): PaseoWorkspace {
        val workspace = client.createWorkspace(input)
        _workspaces.update { workspaces -> workspaces.filterNot { it.id == workspace.id } + workspace }
        return workspace
    }

    private suspend fun bindLocalWorkspace(cwd: String): PaseoWorkspace {
        check(_connectionConfig.value.mode == PaseoConnectionMode.AUTO && client.connected && client.discoveredLocally) {
            "请先连接自动发现的本机 Paseo，或选择当前 Daemon 已登记的工作区。"
        }
        val distro = client.activeConnection?.linuxRuntime?.let(RuntimeEnvironments::independentDistro)
        val hostRuntime = RuntimeEnvironments.appRuntime(app)
        val path: String
        if (distro != null) {
            val runtime = RuntimeEnvironments.independentLinux(app, distro)
            path = if (cwd.isBlank()) runtime.projectsPath else RuntimeEnvironments.projectPathForRuntime(app, runtime, cwd)
            require(path.startsWith("/") && path == File(path).toPath().normalize().toString()) { "Linux 工作区路径无效。" }
            // Validate using the guest's filesystem rather than Android's.
            // No new host directory is exposed by this operation.
            val quoted = "'" + path.replace("'", "'\\''") + "'"
            val result = runtime.executeCommand("test -d $quoted && test -x $quoted", timeoutSeconds = 20)
            require(result.exitCode == 0) { "该工作区在 Paseo 所在 Linux 环境中不可用。" }
        } else {
            val directory = if (cwd.isBlank()) {
                File(hostRuntime.projectsPath).also { it.mkdirs() }
            } else File(RuntimeEnvironments.projectPathForRuntime(app, hostRuntime, cwd))
            require(directory.isAbsolute && directory.isDirectory) { "Agclio 项目目录不存在，请选择 Paseo 工作区。" }
            path = directory.canonicalPath
        }
        val matches = loadWorkspaces().filter {
            val workspacePath = it.workspaceDirectory.ifBlank { it.projectRootPath }
            workspacePath.isNotBlank() && if (distro != null) File(workspacePath).toPath().normalize().toString() == path
                else File(workspacePath).canonicalPath == path
        }
        check(matches.size <= 1) { "该目录对应多个 Paseo 工作区，请明确选择。" }
        return matches.singleOrNull() ?: registerWorkspace(PaseoWorkspaceCreate(
            source = PaseoWorkspaceSource.Directory(path = path),
            title = File(path).name.ifBlank { "Workspace" }
        ))
    }

    private suspend fun resolveWorkspace(cwd: String, requestedId: String?): PaseoWorkspace = workspaceMutex.withLock {
        if (!requestedId.isNullOrBlank()) {
            val workspaces = _workspaces.value.ifEmpty { loadWorkspaces() }
            return@withLock workspaces.firstOrNull { it.id == requestedId }
                ?: error("所选工作区在当前 Paseo Daemon 中不可用，请重新选择。")
        }
        if (cwd.isBlank() || _connectionConfig.value.mode == PaseoConnectionMode.MANUAL) {
            selection.workspaceId?.let { id ->
                val workspaces = _workspaces.value.ifEmpty { loadWorkspaces() }
                workspaces.firstOrNull { it.id == id }?.let { return@withLock it }
            }
        }
        check(_connectionConfig.value.mode == PaseoConnectionMode.AUTO) {
            "请从当前 Paseo Daemon 选择工作区，或在设置中指定默认工作区。"
        }
        bindLocalWorkspace(cwd)
    }
}

/** Built-in providers with Paseo orchestration tools. Antigravity currently lacks tool injection. */
fun teamProviderId(agent: AgentKind): String? = when (agent) {
    AgentKind.CLAUDE -> "claude"
    AgentKind.CODEX -> "codex"
    AgentKind.OPENCODE -> "opencode"
    AgentKind.AGY, AgentKind.DSH -> null
}

fun paseoAgentKind(provider: String?): AgentKind? = when (provider) {
    "claude" -> AgentKind.CLAUDE
    "codex" -> AgentKind.CODEX
    "opencode" -> AgentKind.OPENCODE
    "antigravity", "agy" -> AgentKind.AGY
    else -> null
}

data class PaseoChatUsage(
    val contextUsed: Long? = null,
    val contextMax: Long? = null,
    val input: Long? = null,
    val output: Long? = null,
    val cacheRead: Long? = null
) {
    val contextFraction: Double?
        get() = contextUsed?.let { used -> contextMax?.let { used.toDouble() / it } }
}

data class PaseoConnectionTest(val message: String, val success: Boolean? = null)

data class PaseoSubmission(
    val id: String,
    val conversationId: String,
    val text: String,
    val failed: Boolean = false,
    val accepted: Boolean = false,
    val queued: Boolean = false,
    val initial: Boolean = false,
    val serverId: String? = null,
    val nativeQueueId: String? = null,
    val queueOperation: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
    val attachments: List<ChatAttachment> = emptyList()
)

data class PaseoPermissionAction(val id: String?, val label: String, val behavior: String)

data class PaseoPermission(val agentId: String, val request: JSONObject, val serverId: String, val responding: Boolean = false) {
    val isQuestion = request.optString("kind") == "question"
    val questionForm = if (isQuestion) PaseoQuestionForm.parse(request) else null
    val requestId = request.optString("id")
    val key = "$agentId:$requestId"
    val actions = request.optJSONArray("actions")?.let { entries ->
        (0 until entries.length()).mapNotNull { index ->
            val entry = entries.optJSONObject(index) ?: return@mapNotNull null
            val id = entry.optString("id").takeIf(String::isNotBlank) ?: return@mapNotNull null
            val behavior = entry.optString("behavior").takeIf { it == "allow" || it == "deny" }
                ?: return@mapNotNull null
            PaseoPermissionAction(id, entry.optString("label").ifBlank { id }, behavior)
        }
    } ?: listOf(PaseoPermissionAction(null, "拒绝", "deny"), PaseoPermissionAction(null, "允许", "allow"))
}
data class PaseoWorkspace(
    val id: String,
    val projectRootPath: String,
    val workspaceDirectory: String,
    val title: String? = null,
    val status: String? = null,
    val kind: String? = null
) {
    val displayName: String get() = workspaceDirectory.substringAfterLast('/').ifBlank { projectRootPath.substringAfterLast('/') }.ifBlank { projectRootPath }
    companion object {
        fun from(json: JSONObject) = PaseoWorkspace(
            id = json.optString("id"),
            projectRootPath = json.optString("projectRootPath"),
            workspaceDirectory = json.optString("workspaceDirectory"),
            title = json.optString("title").takeIf(String::isNotBlank),
            status = json.optString("status").takeIf(String::isNotBlank),
            kind = json.optString("workspaceKind").takeIf(String::isNotBlank)
        )
    }
}

data class PaseoHost(
    val registrationId: String,
    val serverId: String?,
    val label: String?,
    val enabled: Boolean,
    val status: String,
    val targetDescription: String,
    val error: String?
) {
    companion object {
        fun from(json: JSONObject) = PaseoHost(
            registrationId = json.optString("registrationId"),
            serverId = json.optString("serverId").takeIf(String::isNotBlank),
            label = json.optString("label").takeIf(String::isNotBlank),
            enabled = json.optBoolean("enabled"),
            status = json.optString("status"),
            targetDescription = json.optString("targetDescription"),
            error = json.optJSONObject("error")?.optString("message")?.takeIf(String::isNotBlank)
        )
    }
}

/** Native daemon option controls, shared by draft settings and running-agent controls. */
data class PaseoOptionChoice(val value: String, val label: String, val description: String? = null)

data class PaseoOptionControl(
    val key: String,
    val label: String,
    val description: String?,
    val type: String,
    val value: Any?,
    val choices: List<PaseoOptionChoice>
) {
    private fun choiceValues(): List<Pair<Any, String>> = when (type) {
        "toggle" -> listOf(true to "开启", false to "关闭")
        "select" -> choices.map { it.value to it.label }
        else -> emptyList()
    }

    /** Preserve the actual native value type, including JSON booleans. */
    fun nativeChoiceValue(id: String): Any? = choiceValues().singleOrNull { it.first.toString() == id }?.first

    fun toAgentControl(scope: AgentControlScope): AgentControl? {
        val values = choiceValues()
        if (values.isEmpty()) return null
        // Unknown values remain unselected. The shared renderer offers choices instead of
        // pretending an unknown native toggle is on or off.
        return AgentControl(key, label, values.singleOrNull { it.first == value }?.first?.toString(),
            values.map { (value, label) -> AgentControlChoice(value.toString(), label,
                choices.firstOrNull { it.value == value }?.description.orEmpty()) },
            scope = scope, type = if (type == "toggle") AgentControlType.TOGGLE else AgentControlType.SELECT,
            description = description.orEmpty())
    }
}

private fun paseoOptionControls(payload: JSONObject): List<PaseoOptionControl> {
    val controls = payload.optJSONArray("controls") ?: return emptyList()
    val options = payload.optJSONObject("options")
    return (0 until controls.length()).mapNotNull { index ->
        val control = controls.optJSONObject(index) ?: return@mapNotNull null
        val key = control.optString("key").takeIf(String::isNotBlank) ?: return@mapNotNull null
        val type = control.optString("type")
        if (type != "toggle" && type != "select") return@mapNotNull null
        val choices = control.optJSONArray("choices")
        val nativeChoices = (0 until (choices?.length() ?: 0)).mapNotNull { n ->
            val choice = choices?.optJSONObject(n) ?: return@mapNotNull null
            val value = choice.opt("value") as? String ?: return@mapNotNull null
            PaseoOptionChoice(value, (choice.opt("label") as? String) ?: value, choice.opt("description") as? String)
        }
        val reported = options?.opt(key)
        val default = control.opt("defaultValue")
        // Match the daemon client's native option presentation, including descriptor defaults.
        val effective = if (type == "toggle") (reported as? Boolean) ?: (default as? Boolean) ?: false
            else (reported as? String)?.takeIf { value -> nativeChoices.any { it.value == value } }
                ?: (default as? String)
        PaseoOptionControl(key, control.optString("label", key),
            (control.opt("description") as? String) ?: (control.opt("tooltip") as? String), type, effective,
            nativeChoices)
    }
}

data class PaseoProvider(
    val id: String,
    val available: Boolean,
    val error: String?,
    var models: List<PaseoModel> = emptyList(),
    val modes: List<PaseoMode> = emptyList(),
    val defaultModeId: String? = null,
    val status: String = if (available) "ready" else "unavailable"
) {
    companion object {
        fun fromSnapshot(json: JSONObject): PaseoProvider? {
            val id = json.optString("provider").takeIf(String::isNotBlank) ?: return null
            val models = json.optJSONArray("models") ?: JSONArray()
            val modes = json.optJSONArray("modes") ?: JSONArray()
            val status = json.optString("status").ifBlank { "unavailable" }
            return PaseoProvider(
                id = id,
                available = json.optBoolean("enabled", true) && status == "ready",
                error = json.optString("error").takeIf(String::isNotBlank),
                models = (0 until models.length()).mapNotNull { models.optJSONObject(it)?.let(PaseoModel::from) },
                modes = (0 until modes.length()).mapNotNull { modes.optJSONObject(it)?.let(PaseoMode::from) },
                defaultModeId = json.optString("defaultModeId").takeIf(String::isNotBlank),
                status = status
            )
        }
    }
}
data class PaseoThinkingOption(val id: String, val label: String, val description: String? = null) {
    companion object {
        fun from(json: JSONObject) = PaseoThinkingOption(
            id = json.optString("id"),
            label = json.optString("label").ifBlank { json.optString("id") },
            description = json.optString("description").takeIf(String::isNotBlank)
        )
    }
}
data class PaseoModel(
    val id: String,
    val label: String,
    val thinkingOptions: List<PaseoThinkingOption> = emptyList(),
    val defaultThinkingOptionId: String? = null,
    val isSelectable: Boolean = true,
    val description: String? = null
) {
    companion object {
        fun from(json: JSONObject): PaseoModel {
            val thinking = json.optJSONArray("thinkingOptions") ?: JSONArray()
            return PaseoModel(
                id = json.optString("id"),
                label = json.optString("label").ifBlank { json.optString("id") },
                thinkingOptions = (0 until thinking.length()).mapNotNull {
                    thinking.optJSONObject(it)?.let(PaseoThinkingOption::from)
                },
                defaultThinkingOptionId = (json.opt("defaultThinkingOptionId") as? String)?.takeIf(String::isNotBlank),
                isSelectable = json.opt("isSelectable") != false,
                description = json.opt("description") as? String
            )
        }
    }
}
data class PaseoMode(val id: String, val label: String, val description: String?) {
    companion object {
        fun from(json: JSONObject) = PaseoMode(json.optString("id"), json.optString("label"), json.optString("description").takeIf(String::isNotBlank))
    }
}
data class PaseoAgentActivity(val agentId: String, val updateCount: Int, val content: String, val currentModeId: String?)
data class PaseoDiagnostic(
    val mode: PaseoConnectionMode,
    val endpoint: String,
    val daemonOnline: Boolean,
    val handshakeSuccessful: Boolean,
    val authenticationSuccessful: Boolean,
    val workspaceCount: Int,
    val agentCount: Int,
    val providerCount: Int,
    val error: String?,
    val serverVersion: String? = null,
    val protocolVersion: Int? = null,
    val serverFeatures: Set<String> = emptySet(),
    val serverCapabilities: Map<String, Any?> = emptyMap(),
    val unsupportedOperations: List<String> = emptyList()
)
