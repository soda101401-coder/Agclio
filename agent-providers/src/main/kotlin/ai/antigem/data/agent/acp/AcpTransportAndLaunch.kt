package ai.antigem.data.agent.acp

import ai.antigem.core.resources.R
import android.app.Application
import android.util.Base64
import ai.antigem.data.local.DshLocalRuntime
import ai.antigem.data.local.RuntimeEnvironment
import ai.antigem.data.local.AgyNativeFeedbackLease
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.promptFacts
import ai.antigem.data.local.RuntimeEnvironmentType
import ai.antigem.data.local.RuntimeLaunchRequest
import ai.antigem.data.local.RustAcpSocket
import ai.antigem.data.local.RustPermissionManager
import ai.antigem.data.agent.agy.AgyNativeConfigKind
import ai.antigem.data.agent.agy.AgyNativeConfigManager
import ai.antigem.data.agent.agy.validateNativeAgyConfig
import ai.antigem.data.agent.opencode.OpenCodePreferences
import ai.antigem.data.agent.AgentChatControlBackend
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.checkpoint.ProjectCheckpoints
import ai.antigem.data.remote.AgyAccounts
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.TokenUsage
import ai.antigem.domain.model.SessionUsageSummary
import ai.antigem.domain.model.MetricSource
import ai.antigem.domain.model.ContextCompactionRecord
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.MetricValue
import ai.antigem.domain.model.ToolCall
import ai.antigem.domain.model.ToolType
import ai.antigem.protocol.acp.AcpClient
import ai.antigem.protocol.acp.AcpConnection
import ai.antigem.protocol.acp.AcpRpcException
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import ai.antigem.data.agent.acp.AcpChatBackend.*
import ai.antigem.data.agent.acp.AcpChatBackend.Companion.str

internal fun AcpChatBackend.isSessionIdle(state: SessionState): Boolean =
    !state.busy && !state.connecting && !state.generating &&
        state.approvals.isEmpty() && state.elicitations.isEmpty() &&
        !state.runSnapshot().phase.isActive && state.runSnapshot().allTasksIdle != false

internal fun AcpChatBackend.agyTransportKey(runtime: RuntimeEnvironment, selection: String): AgyTransportKey {
    val mount = if (RuntimeEnvironments.independentDistro(runtime) != null &&
        RuntimeEnvironments.projectPathForRuntime(app, runtime, selection) == selection)
        hostWorkspace(selection)?.canonicalPath else null
    return AgyTransportKey(runtime.id, mount)
}

internal fun AcpChatBackend.closeAgyTransports(runtimeId: String? = null) {
    agyTransports.values.filter { runtimeId == null || it.key.runtimeId == runtimeId }.toList().forEach { transport ->
        agyTransports.remove(transport.key)
        transport.feedback?.close()
        transport.client?.close()
    }
}

internal fun AcpChatBackend.transportMembers(transport: AgyTransport) = transport.members.filter { (id, member) ->
    executors[id] === member.first && member.first.connectionRevision == member.second
}

internal fun AcpChatBackend.transportOwner(transport: AgyTransport, envelope: JsonObject): Map.Entry<String, Pair<Executor, Long>>? {
    val nativeId = envelope.obj("params")?.str("sessionId") ?: return null
    return transportMembers(transport).entries.singleOrNull { (id, member) ->
        member.first.subagents?.registry?.owns(nativeId) == true ||
            stateOrNull(id)?.transcript?.conversation?.sessionId == nativeId
    }
}

internal suspend fun AcpChatBackend.routeAgyInteraction(transport: AgyTransport, request: JsonObject,
    registered: () -> Unit = {}): JsonObject {
    val owner = withContext(Dispatchers.Main.immediate) {
        if (agyTransports[transport.key] !== transport) null
        else if (request.str("method") == "elicitation/create" && request.obj("params")?.containsKey("requestId") == true) {
            val requestScope = transport.client?.pendingRequestScope(request.obj("params")?.get("requestId"))
            val nativeId = requestScope?.second
            val members = transportMembers(transport)
            if (nativeId != null) members.entries.singleOrNull { (id, member) ->
                member.first.subagents?.registry?.owns(nativeId) == true ||
                    stateOrNull(id)?.transcript?.conversation?.sessionId == nativeId
            } else if (requestScope?.first == "session/new") {
                members.entries.singleOrNull { it.key == transport.setupId }
            } else null
        } else transportOwner(transport, request)
    }
    val elicitation = request.str("method") == "elicitation/create"
    if (owner == null) {
        registered()
        return if (elicitation) elicitationResult("cancel") else permissionResult(null)
    }
    val (id, member) = owner
    return if (elicitation) requestElicitation(id, member.first, member.second, request, registered)
        else requestApproval(id, member.first, member.second, request, registered)
}

// The CLI may have been authenticated outside this prewarmed ACP process.
// Retire only a rejected (or unverified, when refreshing) unused transport; never interrupt attached sessions.
internal fun AcpChatBackend.discardIdleRejectedAgyTransport(transport: AgyTransport, includeUnverified: Boolean = false): Boolean {
    val authState = transport.authentication?.str("state")
    val stale = authState == "unauthenticated" || (includeUnverified && authState != "authenticated")
    if (!stale ||
        transport.setupId != null || transportMembers(transport).isNotEmpty() ||
        agyTransports[transport.key] !== transport) return false
    agyTransports.remove(transport.key)
    transport.feedback?.close()
    transport.client?.close()
    return true
}

internal suspend fun AcpChatBackend.getAgyTransport(runtime: RuntimeEnvironment, key: AgyTransportKey,
    retryRejected: Boolean = false, includeUnverified: Boolean = false): AgyTransport {
    agyTransports[key]?.takeIf { it.client?.isOpen == true }?.let {
        if (!retryRejected || !discardIdleRejectedAgyTransport(it, includeUnverified)) return it
    }
    check(!agyAuthBusy(runtime.id)) { "AGY 账号操作正在进行" }
    executionUnavailable(runtime)?.let { error(it) }
    val transport = AgyTransport(key)
    agyTransports[key] = transport
    val provider = checkNotNull(AcpPreferences.builtIn(AgentKind.AGY))
    var connection: AcpConnection? = null
    try {
        connection = withContext(NonCancellable + Dispatchers.IO) {
            AgyAcpCredentialReuse.reuseIfMissing(app, runtime)
            val feedback = AgyNativeFeedbackLease.open(app, runtime, requireHooks = true)
            transport.feedback = feedback
            val process = try {
                val workspace = key.mountedWorkspace.orEmpty()
                launch(runtime, provider, workspace, feedbackEnvironment = feedback?.environment().orEmpty(),
                    sharedWorkspace = workspace)
            } catch (failure: Throwable) {
                feedback?.close()
                throw failure
            }
            AcpConnection(
                process,
                onNotification = { envelope -> withContext(Dispatchers.Main.immediate) {
                    if (agyTransports[key] !== transport) return@withContext
                    if (envelope.str("method") == "elicitation/complete") {
                        controlNotice("外部网页交互已完成。")
                    } else if (envelope.str("method") == "auth/status_update") {
                        transport.authentication = envelope.obj("params")
                        transportMembers(transport).forEach { (id, member) -> update(id, member.first, envelope) }
                        transport.client?.let { publishTransportAccount(transport, it) }
                    } else {
                        val owner = transportOwner(transport, envelope)
                        if (owner != null) update(owner.key, owner.value.first, envelope)
                        else if (envelope.str("method") == "session/update") {
                            val id = transport.setupId
                            val member = id?.let { transportMembers(transport)[it] }
                            if (id != null && member != null) update(id, member.first, envelope)
                        }
                    }
                } },
                onPermission = { request -> routeAgyInteraction(transport, request) },
                onElicitation = { request -> routeAgyInteraction(transport, request) },
                urlElicitation = true,
                onOrderedInteraction = { request, registered -> routeAgyInteraction(transport, request, registered) },
                onDiagnostic = {},
                onClosed = { scope.launch {
                    feedback?.close()
                    if (agyTransports[key] === transport) agyTransports.remove(key)
                    transportMembers(transport).forEach { (id, member) ->
                        val executor = member.first
                        executor.feedbackJob?.cancel()
                        executor.client = null
                        executor.sharedAgy = null
                        ++executor.connectionRevision
                        retireTeamConnection(id, executor)
                        cancelApprovals(id)
                        executor.subagents = null
                        executor.childCheckpoint?.cancel()
                        executor.childCheckpoint = null
                        change(id, persist = true) { it.copy(connected = false, canSteer = false,
                            nativeHooksLive = false, nativeRootTools = emptyMap(),
                            nativeChildren = it.nativeChildren.map { child -> child.disconnected() }) }
                    }
                    transport.members.clear()
                } },
            )
        }
        currentCoroutineContext().ensureActive()
        val client = AcpClient.initialize(checkNotNull(connection), supportsSubagents = true, supportsTerminalAuth = runtime.capabilities.supportsPty)
        check(agyTransports[key] === transport && client.isOpen && !agyAuthBusy(runtime.id) &&
            !AuthPreferences.currentRemoteMode) { "AGY ACP 连接已失效" }
        transport.client = client
        return transport
    } catch (failure: Throwable) {
        connection?.close()
        transport.feedback?.close()
        if (agyTransports[key] === transport) agyTransports.remove(key)
        throw failure
    }
}

internal fun AcpChatBackend.prepareAgyConnectionImpl(selection: String = "") {
    val runtime = RuntimeEnvironments.current(app)
    if (executionUnavailable(runtime) == null) warmAgyTransport(runtime, selection)
}

internal fun AcpChatBackend.warmAgyTransport(runtime: RuntimeEnvironment, selection: String) {
    val key = agyTransportKey(runtime, selection)
    if (agyAuthBusy(runtime.id) || providerStopped("agy", runtime.id)) return
    if (agyTransports[key]?.client?.isOpen == true && mutableAgyAcpAccount.value?.runtimeId == runtime.id) return
    scope.launch {
        val lock = agyTransportLocks.getOrPut(key) { Mutex() }
        try {
            lock.withLock {
                if (providerStopped("agy", runtime.id)) return@withLock
                val transport = getAgyTransport(runtime, key)
                val client = checkNotNull(transport.client)
                if (transport.authentication == null) transport.authentication = readAgyAuthStatus(client)
                publishTransportAccount(transport, client)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // An actual chat connection reports a launch failure to its owner.
        }
    }
}
internal fun AcpChatBackend.publishTransportAccount(transport: AgyTransport, client: AcpClient) {
    val auth = transport.authentication
    val runtimeId = transport.key.runtimeId
    val email = auth?.let { accountIdentity(it, legacyEmail = true) }
    val verified = auth?.str("state") == "authenticated" && email != null &&
        transportMembers(transport).keys.any { id ->
            stateOrNull(id)?.let { sessionAgyAccount(it) }?.let {
                it.verifiedSession && it.email == email
            } == true
        }
    if (!agyAuthBusy(runtimeId)) publishAgyAccount(
        accountSnapshot(client, runtimeId, auth, auth?.str("state"), verified)
    )
}

internal fun AcpChatBackend.executionUnavailable(runtime: RuntimeEnvironment, record: Transcript? = null): String? = when {
    AuthPreferences.currentRemoteMode -> "当前远程连接无法提供 ACP 所需的独立标准输入输出及进程清理。"
    record != null && record.provider.id != "agy" &&
        (record.conversation.agent == AgentKind.AGY || record.provider.usesManagedAgyAccount) ->
        "此自定义 AGY 会话仅保留历史，请通过官方 ACP 新建会话。"
    !runtime.isInstalled -> "当前运行环境尚未安装。"
    record?.provider?.id == "agy" && !runtime.supportsStdio ->
        "AGY ACP 需要当前运行环境支持 Rust 执行引擎，请检查 Rust 组件和 CLI 安装。"
    record?.provider?.id != "agy" && !runtime.supportsStdio -> "当前运行环境不支持 ACP 所需的独立标准输入输出及进程清理。"
    record != null && !ai.antigem.data.local.AgentPersistentStorage.canAdoptHistoricalSession(
        record.runtimeId ?: RuntimeEnvironments.appRuntime(app).id,
        runtime.id,
    ) ->
        "此 ACP 会话属于其他运行环境，请切换回原环境后重试。"
    else -> null
}

internal fun AcpChatBackend.runtimeForSession(id: String): RuntimeEnvironment? {
    localTeamOwner(id)?.let { return it.runtime.takeIf { _ -> it.active() } }
    val executor = executors[id]
    executor?.runtime?.let { bound ->
        // A live transport owns its launch plan. Reconnect to the same distro with its new executor.
        return if (bound.identity.type == RuntimeEnvironmentType.INDEPENDENT_LINUX && executor.client?.isOpen != true)
            RuntimeEnvironments.byId(app, bound.id) else bound
    }
    val record = stateOrNull(id)?.transcript ?: return null
    val owner = record.runtimeId ?: return RuntimeEnvironments.appRuntime(app)
    val current = RuntimeEnvironments.current(app)
    if (current.isInstalled &&
        ai.antigem.data.local.AgentPersistentStorage.canAdoptHistoricalSession(owner, current.id)) {
        return current
    }
    return RuntimeEnvironments.byId(app, owner)
}

internal fun AcpChatBackend.executionUnavailable(id: String): String? {
    val ownerProfile = executors[id]?.ownerProfile
    if (ownerProfile != null && ownerProfile != ai.antigem.data.local.AgentPersistentStorage.activeProfile(app)) {
        return "此 ACP 连接属于其他配置，请切换回原配置后重试。"
    }
    val runtime = runtimeForSession(id) ?: return "此 ACP 会话的原运行环境不可用。"
    return executionUnavailable(runtime, stateOrNull(id)?.transcript)
}

internal suspend fun AcpChatBackend.effectiveMcpServers(
    provider: AcpProvider,
    agent: AgentKind,
    client: AcpClient,
    runtimeId: String,
    teamMcpEndpoint: ai.antigem.data.local.RustPublicServices.TeamMcpEndpoint? = null,
    readOnly: Boolean = false,
    phoneWorkspace: String? = null,
): JsonArray {
    if (provider.id == "agy") {
        val native = agyHttpMcpServers(provider, agent, client, runtimeId, readOnly, teamMcpEndpoint)
        return attachPhoneMcp(provider, agent, client, runtimeId, phoneWorkspace, native)
    }
    val withShared = if (AuthPreferences.isRemoteEndpoint()) provider.mcpServers
    else ai.antigem.data.agent.extensions.SharedMcpManager.loadGenericAcpServers(
        context = app,
        runtimeId = runtimeId,
        supportsHttp = client.supportsHttpMcp,
        supportsSse = client.supportsSseMcp,
        existingServers = provider.mcpServers
    )
    val entries = withShared.toMutableList()
    val shouldAttach = ai.antigem.data.memory.AgentMemory.shouldAutoAttachMcp(
        agent,
        AcpPreferences.get(app).memoryMcpAutoInject,
    )
    if (shouldAttach && !AuthPreferences.isRemoteEndpoint() && client.supportsHttpMcp) {
        val alreadyPresent = entries.any { (it as? JsonObject)?.str("name") ==
            ai.antigem.data.agent.extensions.AGCLIO_MEMORY_MCP_NAME }
        if (!alreadyPresent) {
            val readOnly = ai.antigem.data.memory.AgentMemory.isMcpReadOnly(agent)
            val endpoint = ai.antigem.data.local.RustPublicServices.localMemoryMcpEndpoint(app, runtimeId, readOnly = readOnly)
            if (endpoint != null) {
                entries.add(ai.antigem.data.agent.extensions.memoryMcpAcpEntry(endpoint))
            }
        }
    }
    if (teamMcpEndpoint != null && client.supportsHttpMcp) {
        val teamAlreadyPresent = entries.any { (it as? JsonObject)?.str("name") ==
            ai.antigem.data.agent.extensions.AGCLIO_TEAM_MCP_NAME }
        if (!teamAlreadyPresent) {
            entries.add(ai.antigem.data.agent.extensions.teamMcpAcpEntry(teamMcpEndpoint))
        }
    }
    if (!readOnly && client.supportsHttpMcp &&
        ai.antigem.data.agent.extensions.shouldAttachLocalWebPreviewMcp(app)) {
        val previewAlreadyPresent = entries.any { (it as? JsonObject)?.str("name") ==
            ai.antigem.data.agent.extensions.WEB_PREVIEW_MCP_NAME }
        if (!previewAlreadyPresent) {
            ai.antigem.data.agent.extensions.resolveLocalWebPreviewMcpEndpoint(app)?.let {
                entries.add(ai.antigem.data.agent.extensions.webPreviewMcpAcpEntry(it))
            }
        }
    }
    return attachPhoneMcp(provider, agent, client, runtimeId, phoneWorkspace, JsonArray(entries))
}

internal fun AcpChatBackend.launchConfig(
    runtime: RuntimeEnvironment,
    provider: AcpProvider,
    lookupDirectory: String,
    applyPermissionMode: Boolean = false,
): LaunchConfig {
    val home = runtime.homePath
    fun find(name: String): String? = runCatching {
        runtime.resolveExecutable(name, lookupDirectory, provider.environment)
    }.getOrNull()

    // Old discovery records may contain the previous managed release's
    // private absolute path. Resolve built-in managed commands on each launch.
    val managed = when (provider.id) {
        "agy", "opencode" -> RuntimeEnvironments.resolveManagedCli(runtime, provider.id)
        else -> null
    }
    val configured = if (provider.id == "agy") listOf(managed ?: "agy", "acp", "--disable-telemetry") else provider.command
    val first = configured.firstOrNull().orEmpty()
    val commandForRuntime = if (first.startsWith("/opt/agclio/") &&
        provider.id == "codex" &&
        first.substringAfterLast('/') == if (provider.id == "codex") "codex-acp" else "agy") {
        listOf(first.substringAfterLast('/')) + configured.drop(1)
    } else configured
    val rustPerms = if (applyPermissionMode) {
        RustPermissionManager.acpLaunchPermissionsBlocking(
            context = app,
            providerId = provider.id,
            applyPermissionMode = true,
            agyFullAccess = if (provider.id == "agy") AcpPreferences.get(app).agyFullAccess else false,
            openCodeMode = if (provider.id == "opencode") OpenCodePreferences(app).permissionMode.value else null
        ).getOrElse { err ->
            throw java.io.IOException("无法通过 Rust 解析 ACP 权限参数：${err.message}", err)
        }
    } else null
    val command = when {
        provider.id == "opencode" -> (managed ?: find("opencode") ?: find("$home/.opencode/bin/opencode"))?.let { listOf(it, "acp") } ?: provider.command
        !rustPerms?.extraArgs.isNullOrEmpty() -> commandForRuntime + rustPerms!!.extraArgs
        else -> commandForRuntime
    }
    val environment = buildMap {
        if (provider.id == "codex" && "CODEX_PATH" !in provider.environment) {
            find("codex")?.let { put("CODEX_PATH", it) }
        }
        if (provider.id == "opencode") {
            put("OPENCODE_DISABLE_AUTOUPDATE", "1")
            val persistentConfig = ai.antigem.data.local.AgentPersistentStorage.guestOpenCodeConfigFile(app, runtime)
            val legacyConfig = "$home/.antigem_bridge/opencode/opencode.json"
            when {
                runtime.isRegularFile(persistentConfig) -> put("OPENCODE_CONFIG", persistentConfig)
                runtime.isRegularFile(legacyConfig) -> put("OPENCODE_CONFIG", legacyConfig)
            }
        }
        rustPerms?.extraEnv?.let { putAll(it) }
        if (provider.id != "agy") putAll(provider.environment)
        if (provider.id == "codex" && provider.environment["CODEX_PATH"]?.startsWith("/opt/agclio/") == true) {
            remove("CODEX_PATH")
            find("codex")?.let { put("CODEX_PATH", it) }
        }
    }
    return LaunchConfig(command, environment)
}

internal suspend fun AcpChatBackend.launch(runtime: RuntimeEnvironment, provider: AcpProvider, selection: String,
    applyPermissionMode: Boolean = true,
    feedbackEnvironment: Map<String, String> = emptyMap(),
    accountMutation: Boolean = false,
    sharedWorkspace: String? = null): AcpConnection.Transport {
    require(provider.detectedRuntimeId == null || provider.detectedRuntimeId == runtime.id) {
        app.getString(ai.antigem.core.resources.R.string.agclio_acp_detected_wrong_runtime)
    }
    require(provider.id == "agy" || !provider.usesManagedAgyAccount) {
        "AGY 账号仅使用官方内置 ACP Provider。"
    }
    val independent = RuntimeEnvironments.independentDistro(runtime) != null
    val selected = if (sharedWorkspace.isNullOrEmpty()) cliRuntime(runtime, selection) else {
        val workspace = checkNotNull(hostWorkspace(sharedWorkspace)) { "AGY ACP 工作区不可用。" }
        RuntimeEnvironments.withWorkspace(runtime, workspace)
    }
    val directory = resolveDirectory(selection, selected)
    if (provider.id == "agy" && !selected.supportsStdio) {
        throw java.io.IOException("AGY ACP 需要当前运行环境支持 Rust 执行引擎；不会回退到旧执行器。")
    }
    if (independent && !selected.supportsStdio) {
        throw java.io.IOException("当前 Linux 执行器不支持 ACP 所需的标准输入输出，请检查运行环境。")
    }
    if (provider.id == "agy" && applyPermissionMode) {
        withContext(Dispatchers.IO) { ai.antigem.data.local.AgyLocalSandbox.apply(app, selected) }
    }
    val lookupDirectory = if (independent) selected.homePath else directory
    val config = launchConfig(selected, provider, lookupDirectory, applyPermissionMode = applyPermissionMode)
    val command = if (!independent) config.command else {
        val firstCmd = config.command.first()
        val hostBinary = if (firstCmd.startsWith("/")) {
            runCatching { RuntimeEnvironments.guestHostFile(app, selected, firstCmd) }.getOrNull()
        } else null
        val executable = if (hostBinary != null && hostBinary.isFile && hostBinary.canExecute()) {
            firstCmd
        } else {
            selected.resolveExecutable(firstCmd, selected.homePath, config.environment)
        }
        if (executable.substringAfterLast('/') == "dsh") {
            DshLocalRuntime.requireSupportedBinary(selected, executable)
        }
        listOf(executable) + config.command.drop(1)
    }
    val environment = if (accountMutation || (provider.id == "agy" && !applyPermissionMode)) {
        when (selected.identity.type) {
            RuntimeEnvironmentType.TERMUX ->
                AcpCliAuthProbe.withTermuxBrowserIfAvailable(selected, directory, config.environment)
            RuntimeEnvironmentType.INDEPENDENT_LINUX ->
                if (config.environment.containsKey("DISPLAY") || config.environment.containsKey("WAYLAND_DISPLAY")) {
                    config.environment
                } else {
                    // Expose a virtual DISPLAY during interactive auth so Linux CLIs invoke $BROWSER/xdg-open
                    // (routed to LinuxBrowserBridge) instead of short-circuiting as headless Linux.
                    config.environment + ("DISPLAY" to ":0")
                }
            else -> config.environment
        }
    } else config.environment
    val socket = RustAcpSocket.open(app, selected, RuntimeLaunchRequest(command, directory,
        environment + if (provider.id == "agy") feedbackEnvironment else emptyMap()), accountMutation, sharedWorkspace)
    return object : AcpConnection.Transport {
        override val isOpen: Boolean get() = socket.isOpen
        override fun send(message: String) = socket.send(message)
        override suspend fun receive(onMessage: suspend (String) -> Unit, onDiagnostic: (String) -> Unit): String? =
            socket.receive(onMessage, onDiagnostic)
        override fun close(force: Boolean) = socket.close(force)
    }
}

internal fun AcpChatBackend.cliRuntime(runtime: RuntimeEnvironment, selection: String): RuntimeEnvironment {
    if (RuntimeEnvironments.independentDistro(runtime) == null) return runtime
    val translated = RuntimeEnvironments.projectPathForRuntime(app, runtime, selection)
    return RuntimeEnvironments.withWorkspace(runtime, if (translated != selection) null else hostWorkspace(selection))
}

internal fun AcpChatBackend.hostWorkspace(selection: String): File? {
    if (selection.isEmpty()) return null
    val hostPath = RuntimeEnvironments.hostProjectPath(app, selection)
    return File(hostPath).takeIf { it.isAbsolute && it.isDirectory && it.canExecute() }
}
