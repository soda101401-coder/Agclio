package ai.antigem.data.agent.paseo

import ai.antigem.data.agent.mergeAgentConversations
import ai.antigem.data.agent.paseo.PaseoChatBackend.*
import ai.antigem.data.local.ComponentTasks
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.Conversation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant

internal fun PaseoChatBackend.updateLocalService(runtimeId: String, transform: (PaseoLocalServiceStatus) -> PaseoLocalServiceStatus) {
    _localService.update { states ->
        states + (runtimeId to transform(states[runtimeId] ?: PaseoLocalServiceStatus(runtimeId = runtimeId)))
    }
}

internal fun PaseoChatBackend.refreshLocalServiceImpl() {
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

internal suspend fun PaseoChatBackend.installedLocalServiceVersionsImpl(): List<String> = withContext(Dispatchers.IO) {
    localDaemon.installedVersions()
}

internal fun PaseoChatBackend.installLocalServiceImpl(requestedVersion: String) {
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

internal fun PaseoChatBackend.fileRuntimeIdImpl(conversationId: String): String? {
    if (!client.discoveredLocally || !client.connected || _conversations.value.none { it.id == conversationId }) return null
    val connection = client.activeConnection ?: return null
    val selection = connection.linuxRuntime ?: return RuntimeEnvironments.appRuntime(app).id
    val distro = RuntimeEnvironments.independentDistro(selection) ?: return null
    return RuntimeEnvironments.independentLinux(app, distro).id
}

internal fun PaseoChatBackend.saveConnectionConfigImpl(config: PaseoConnectionConfig) {
    val current = _connectionConfig.value
    connectionPreferences.save(config.copy(enabled = current.enabled, selection = current.selection, startupPolicy = current.startupPolicy))
    val saved = connectionPreferences.load()
    _connectionConfig.value = saved
    v2Bridge?.let { bridge ->
        scope.launch(Dispatchers.IO) { runCatching { bridge.updateConfig(saved) } }
    }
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

internal fun PaseoChatBackend.reconnectImpl() {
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

internal fun PaseoChatBackend.testConnectionImpl() {
    if (connectionTestJob?.isActive == true) return
    val config = _connectionConfig.value
    _connectionTest.value = PaseoConnectionTest("正在验证 Paseo 握手…")
    connectionTestJob = scope.launch(Dispatchers.IO) {
        val bridgeResult = v2Bridge?.let { bridge ->
            runCatching {
                bridge.updateConfig(config)
                bridge.connect(
                    probeOnly = true,
                    refreshProviders = false,
                    runtimeId = RuntimeEnvironments.current(app).id,
                    cwd = providerWorkspaceCwd(),
                )
            }.getOrNull()
        }
        if (bridgeResult != null && bridgeResult.isSuccess) {
            val snap = bridgeResult.getOrNull()
            if (_connectionConfig.value.sameConnectionAs(config)) {
                val ok = snap?.handshakeSuccessful == true && snap.authenticationSuccessful
                _connectionTest.value = PaseoConnectionTest(
                    if (ok) "Paseo 握手与认证成功。" else (snap?.error ?: "Paseo 连接测试失败。"),
                    success = ok,
                )
            }
            return@launch
        }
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

internal fun PaseoChatBackend.consoleWebUrlImpl(): String {
    val ws = _diagnostic.value?.endpoint ?: _connectionConfig.value.endpoint
    val http = when {
        ws.startsWith("wss://", ignoreCase = true) -> "https://" + ws.substring(6)
        ws.startsWith("ws://", ignoreCase = true) -> "http://" + ws.substring(5)
        else -> ws
    }
    return http.removeSuffix("/ws").trimEnd('/') + "/"
}

internal fun PaseoChatBackend.setEnabledImpl(enabled: Boolean) {
    val current = _connectionConfig.value
    if (current.enabled == enabled) return
    val updated = current.copy(enabled = enabled)
    connectionPreferences.save(updated)
    _connectionConfig.value = updated
    v2Bridge?.let { bridge ->
        scope.launch(Dispatchers.IO) {
            runCatching { bridge.updateConfig(updated) }
            if (!enabled) runCatching { bridge.disconnect() }
        }
    }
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

internal fun PaseoChatBackend.setStartupPolicyImpl(policy: PaseoStartupPolicy) {
    val config = _connectionConfig.value.copy(startupPolicy = policy)
    connectionPreferences.save(config)
    _connectionConfig.value = config
    if (config.enabled && policy == PaseoStartupPolicy.MANAGED) startOnAppLaunch()
}

internal fun PaseoChatBackend.startOnAppLaunchImpl() {
    if (_connectionConfig.value.enabled &&
        _connectionConfig.value.startupPolicy == PaseoStartupPolicy.MANAGED &&
        _startupPhase.value != PaseoStartupPhase.READY) launchInitialSync()
}

internal suspend fun PaseoChatBackend.prepareTeamImpl(providerId: String): Boolean = withContext(Dispatchers.IO) {
    check(_connectionConfig.value.enabled) { "Paseo 已禁用，请先在设置 → Paseo 中启用。" }
    if (!client.connected || _startupPhase.value != PaseoStartupPhase.READY) launchInitialSync()
    prepareCore(requiredProvider = providerId)
    val provider = _providers.value.firstOrNull { it.id == providerId && it.available }
    if (provider == null) {
        val detail = _providers.value.firstOrNull { it.id == providerId }?.error
        error(detail?.takeIf(String::isNotBlank) ?: "当前 Paseo 服务未提供可用的 $providerId Provider。")
    }
    check(provider.models.isNotEmpty()) { "$providerId 模型列表尚未就绪，请刷新后重试。" }
    v2Bridge?.prepareTeam(providerId, runtimeId = RuntimeEnvironments.current(app).id, cwd = providerWorkspaceCwd())
        ?.getOrNull()
        ?.let { snap ->
            _toolsInjected.value = snap.toolsInjected
            if (snap.toolsInjected) return@withContext true
        }
    // The core prefetch is valid for this connection; writes update it and first send revalidates.
    if (_toolsInjected.value == true) true else orchestrationEnabled()
}

internal suspend fun PaseoChatBackend.orchestrationEnabledImpl(enabled: Boolean?): Boolean = orchestrationMutex.withLock {
    v2Bridge?.let { bridge ->
        val runtimeId = RuntimeEnvironments.current(app).id
        if (enabled != null) {
            bridge.setOrchestration(enabled, runtimeId = runtimeId).getOrNull()?.let { result ->
                _toolsInjected.value = result
                return@withLock result
            }
        } else {
            bridge.status().getOrNull()?.toolsInjected?.let { result ->
                _toolsInjected.value = result
                return@withLock result
            }
        }
    }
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

internal fun PaseoChatBackend.refreshHostsImpl() {
    scope.launch { loadHosts() }
}

internal fun PaseoChatBackend.refreshProvidersImpl() {
    scope.launch(Dispatchers.IO) {
        try { prepareCore(forceRefresh = true) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) { _error.value = error.message ?: "刷新 Paseo 模型失败" }
    }
}

internal fun PaseoChatBackend.addHostImpl(input: PaseoHostInput) {
    scope.launch {
        runCatching { client.addHost(input) }
            .onSuccess { loadHosts() }
            .onFailure { _error.value = it.message ?: "添加 Paseo Host 失败" }
    }
}

internal fun PaseoChatBackend.updateHostImpl(
    registrationId: String,
    label: String?,
    enabled: Boolean?,
    connection: String?
) {
    scope.launch {
        runCatching { client.updateHost(registrationId, label = label, enabled = enabled, connection = connection) }
            .onSuccess { loadHosts() }
            .onFailure { _error.value = it.message ?: "更新 Paseo Host 失败" }
    }
}

internal fun PaseoChatBackend.removeHostImpl(registrationId: String) {
    scope.launch {
        runCatching { client.removeHost(registrationId) }
            .onSuccess {
                if (selection.hostId == registrationId) selectHost(null)
                loadHosts()
            }
            .onFailure { _error.value = it.message ?: "移除 Paseo Host 失败" }
    }
}

internal fun PaseoChatBackend.createWorkspaceImpl(input: PaseoWorkspaceCreate) {
    scope.launch {
        runCatching { workspaceMutex.withLock { registerWorkspace(input) } }
            .onFailure { _error.value = it.message ?: "创建 Paseo 工作区失败" }
    }
}

internal fun PaseoChatBackend.renameWorkspaceImpl(workspaceId: String, title: String?) {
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

internal fun PaseoChatBackend.archiveWorkspaceImpl(workspaceId: String) {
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

internal fun PaseoChatBackend.refreshIfInUseImpl() {
    if (client.activeConnection != null || currentId != null) launchInitialSync()
}

internal fun PaseoChatBackend.refreshImpl() {
    if (!_connectionConfig.value.enabled) return
    reconnecting = false
    _error.value = null
    scope.launch(Dispatchers.IO) { syncAgents() }
}

/** Serialize only the connection and provider catalogue, not the history/Host directory. */
internal suspend fun PaseoChatBackend.prepareCore(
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

internal suspend fun PaseoChatBackend.syncAgents(reconnect: Boolean = false, startIfMissing: Boolean = true) = syncMutex.withLock {
    _teamDirectoryReady.value = false
    directoryDetailsJob?.cancel()
    val config = _connectionConfig.value
    try {
        val connection = prepareCore(reconnect = reconnect, startIfMissing = startIfMissing)
        if (!_connectionConfig.value.sameConnectionAs(config)) return@withLock
        workspaceMutex.withLock { loadWorkspaces() }
        val serverId = client.serverId
        val directorySocket = client.captureConnectedSocket() ?: error("Paseo WebSocket 不可用")
        val entries = linkedMapOf<String, Conversation>()
        var cursor: String? = null
        var hasMore = true
        var pageCount = 0
        while (hasMore) {
            if (++pageCount > 100) error("Paseo Agent 目录超过 20,000 条，已停止同步以避免卡住")
            val page = JSONObject().put("limit", 200)
            cursor?.let { page.put("cursor", it) }
            val previousPhases = turnPhases.value
            val response = client.request(
                "fetch_agents_request", JSONObject().put("includeBackground", true)
                    .put("filter", JSONObject().put("includeArchived", true)).put("page", page),
                expectedSocket = directorySocket,
            )
            if (!client.ownsSocket(directorySocket) || client.serverId != serverId ||
                !_connectionConfig.value.sameConnectionAs(config)) return@withLock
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
                    val previous = previousPhases[conversation.id]
                    if (previous?.phase == AgentRunPhase.RECONNECTING && agent.opt("status") is String) {
                        val turn = agent.optJSONObject("activeTurn")
                        val startedAtMs = (turn?.opt("startedAt") as? String)?.let {
                            runCatching { Instant.parse(it).toEpochMilli() }.getOrNull()
                        }
                        val recovered = previous.afterPaseoReconnect(
                            paseoReportedRunPhase(conversation.runStatus, conversation.isRunning),
                            turn?.opt("turnId") as? String,
                            startedAtMs,
                        )
                        // A directory snapshot must not replace a newer live event.
                        turnPhases.update { current ->
                            if (current[conversation.id] !== previous || !client.ownsSocket(directorySocket) ||
                                !_connectionConfig.value.sameConnectionAs(config) ||
                                _conversations.value.any { it.id == conversation.id && it.updatedAt > conversation.updatedAt }
                            ) current else current + (conversation.id to recovered)
                        }
                    }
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
            if (!hasMore) turnPhases.update { phases -> phases.filterKeys { it in entries } }
        }
        _sessionControls.update { controls -> controls.filterKeys { it in entries } }
        _teamDirectoryReady.value = true
        val mapped = _conversations.value
        val visibleId = subscribeFocusedTimeline(directorySocket)
        if (!client.ownsSocket(directorySocket)) return@withLock
        visibleId?.let { timelineRefreshes.trySend(it) }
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

internal suspend fun PaseoChatBackend.loadHosts() {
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

internal fun PaseoChatBackend.providerWorkspaceCwd(): String? {
    val conv = store.currentConversation.value?.takeIf { it.paseo }
    val workspace = _workspaces.value.firstOrNull { it.id == (conv?.paseoWorkspaceId ?: selection.workspaceId) }
    val cwd = if (conv != null && !conv.id.startsWith("paseo-draft:")) {
        conv.workspaceUri.removePrefix("file://")
    } else workspace?.let { it.workspaceDirectory.ifBlank { it.projectRootPath } }
    return cwd?.takeIf(String::isNotBlank)
}

internal suspend fun PaseoChatBackend.loadProvidersSnapshot(cwd: String? = providerWorkspaceCwd()): List<PaseoProvider> {
    v2Bridge?.providers(cwd = cwd, refresh = false, runtimeId = RuntimeEnvironments.current(app).id)
        ?.getOrNull()
        ?.takeIf { it.isNotEmpty() }
        ?.let { entries ->
            val mapped = entries.mapNotNull(PaseoProvider::fromSnapshot)
            if (mapped.isNotEmpty()) return mapped
        }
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

internal suspend fun PaseoChatBackend.loadProfiles(directory: String): List<PaseoAgentProfile> {
    val official = runCatching { client.listProfiles() }.getOrNull()
    if (official != null) {
        val payload = official.optJSONObject("payload") ?: official
        val entries = payload.optJSONObject("config")?.optJSONArray("agentProfiles") ?: JSONArray()
        return (0 until entries.length()).mapNotNull { index -> entries.optJSONObject(index)?.let { profileFromJson(it) } }
    }
    return readLegacyProfiles(directory)
}

private fun readLegacyProfiles(directory: String): List<PaseoAgentProfile> {
    if (directory.isBlank()) return emptyList()
    val config = runCatching { JSONObject(File(directory, "config.json").readText()) }.getOrNull() ?: return emptyList()
    val entries = config.optJSONArray("agentProfiles") ?: return emptyList()
    return (0 until entries.length()).mapNotNull { index -> entries.optJSONObject(index)?.let { profileFromJson(it) } }
}

private fun profileFromJson(json: JSONObject) = PaseoAgentProfile(
    id = json.optString("id"),
    name = json.optString("name"),
    provider = json.optString("provider"),
    model = json.optString("model").takeIf(String::isNotBlank),
    modeId = json.optString("modeId").takeIf(String::isNotBlank),
    thinkingOptionId = json.optString("thinkingOptionId").takeIf(String::isNotBlank),
    options = (json.optJSONObject("options") ?: json.optJSONObject("featureValues"))?.let { jsonObjectToMap(it) },
    notes = json.optString("notes").takeIf(String::isNotBlank)
)

internal fun jsonObjectToMap(json: JSONObject): Map<String, Any?> =
    json.keys().asSequence().associateWith { key -> json.opt(key) }

internal suspend fun PaseoChatBackend.loadWorkspaces(): List<PaseoWorkspace> {
    val response = client.listWorkspaces()
    val entries = (response.optJSONObject("payload") ?: response).optJSONArray("entries") ?: JSONArray()
    return (0 until entries.length()).mapNotNull { entries.optJSONObject(it)?.let(PaseoWorkspace::from) }
        .also { _workspaces.value = it }
}

internal suspend fun PaseoChatBackend.registerWorkspace(input: PaseoWorkspaceCreate): PaseoWorkspace {
    val workspace = client.createWorkspace(input)
    _workspaces.update { workspaces -> workspaces.filterNot { it.id == workspace.id } + workspace }
    return workspace
}

internal suspend fun PaseoChatBackend.bindLocalWorkspace(cwd: String): PaseoWorkspace {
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

internal suspend fun PaseoChatBackend.resolveWorkspace(cwd: String, requestedId: String?): PaseoWorkspace = workspaceMutex.withLock {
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
