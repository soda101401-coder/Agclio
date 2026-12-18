package ai.antigem.data.agent.acp

import ai.antigem.core.resources.R
import android.app.Application
import android.util.Base64
import ai.antigem.data.local.RuntimeEnvironment
import ai.antigem.data.local.AgyNativeFeedbackLease
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.promptFacts
import ai.antigem.data.local.RuntimeEnvironmentType
import ai.antigem.data.local.RuntimeLaunchRequest
import ai.antigem.data.local.RustAcpSocket
import ai.antigem.data.agent.agy.AgyNativeConfigKind
import ai.antigem.data.agent.agy.AgyNativeConfigManager
import ai.antigem.data.agent.agy.validateNativeAgyConfig
import ai.antigem.data.agent.opencode.OpenCodePreferences
import ai.antigem.data.agent.AgentChatControlBackend
import ai.antigem.data.agent.team.NativeTeamRuntime
import ai.antigem.data.agent.team.TeamDeliveryMode
import ai.antigem.data.agent.team.TeamRuntimeBinding
import ai.antigem.data.agent.team.teamWorkspace
import ai.antigem.data.local.AgentPersistentStorage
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
import ai.antigem.data.agent.acp.AcpChatBackend.Companion.CONTINUATION_PREFIX
import ai.antigem.data.agent.acp.AcpChatBackend.Companion.str
import ai.antigem.data.agent.acp.AcpChatBackend.Companion.replaceLast

internal fun AcpChatBackend.createImpl(agent: AgentKind, provider: AcpProvider, workspace: String): Conversation {
    require(provider.id == "agy" || (agent != AgentKind.AGY && !provider.usesManagedAgyAccount)) {
        "AGY 请使用官方 ACP 或 Hub。"
    }
    val current = RuntimeEnvironments.current(app)
    val runtime = current
    executionUnavailable(runtime)?.let { error(it) }
    val project = workspace.removePrefix("file://").takeIf { it.startsWith("/") }.orEmpty()
    val conversation = Conversation(
        agent = agent,
        acpProvider = provider.id,
        acpProviderName = provider.name,
        workspaceUri = project,
        sessionId = "",
        workingDirectory = provider.directory.ifBlank { project },
    )
    mutableSessions.value += conversation.id to SessionState(
        Transcript(conversation, provider, runtimeId = runtime.id, awaitingFirstPrompt = true)
    )
    if (provider.id == "agy") warmAgyTransport(runtime, selectedDirectory(conversation))
    return conversation
}

internal fun AcpChatBackend.connectImpl(conversationId: String) {
    ensureConnectedImpl(conversationId)
}

internal fun AcpChatBackend.ensureConnectedImpl(id: String) {
    val session = stateOrNull(id) ?: return
    if (session.connected || session.connecting || session.busy) return
    val err = session.error.orEmpty()
    if (err.contains("Executable not found", ignoreCase = true) || err.contains("Executable not accessible", ignoreCase = true)) return
    val runtime = runtimeForSession(id) ?: return
    if (providerStopped(session.transcript.provider.id, runtime.id) || executionUnavailable(id) != null) return
    open(id)
}

/** One executor per conversation. Require native close and load so the fork
 * can be released and its actual history loaded by its own executor. */
internal fun AcpChatBackend.canForkImpl(id: String): Boolean {
    val state = stateOrNull(id) ?: return false
    val client = executors[id]?.client ?: return false
    return state.connected && !state.busy && !state.generating && client.isOpen &&
        client.canForkSession && client.canCloseSession && client.canLoadSession &&
        state.transcript.conversation.sessionId.isNotBlank() &&
        !state.transcript.conversation.readOnly &&
        state.approvals.isEmpty() && state.elicitations.isEmpty() &&
        executionUnavailable(id) == null &&
        (state.transcript.provider.id != "agy" || (state.runSnapshot().allTasksIdle == true &&
            state.transcript.accountIdentity != null))
}

internal fun AcpChatBackend.forkImpl(id: String, agyReplyId: String? = null, onCreated: (String) -> Unit) {
    if (!canFork(id)) {
        change(id) { it.copy(error = "当前 ACP 未声明可安全使用的原生分叉、关闭及历史加载能力，或会话尚未空闲。") }
        return
    }
    run(id) { executor, client, _ ->
        val source = state(id)
        val record = source.transcript
        val nativeId = record.conversation.sessionId
        val forkStep = agyReplyId?.let {
            agyForkStepForReply(id, it, client) ?: error(app.getString(ai.antigem.core.resources.R.string.agy_reply_fork_unavailable))
        }
        val revision = executor.connectionRevision
        val runtime = runtimeForSession(id) ?: error("此 ACP 会话的原运行环境不可用。")
        val cwd = resolveDirectory(selectedDirectory(record.conversation), runtime)
        val directoryIdentity = if (runtime.identity.type == RuntimeEnvironmentType.INDEPENDENT_LINUX)
            hostWorkspace(selectedDirectory(record.conversation))?.absolutePath ?: cwd else cwd
        check(record.nativeSessionDirectory == directoryIdentity) { "原生会话目录未确认。" }
        fun verify() {
            val current = state(id)
            check(executors[id] === executor && executor.connectionRevision == revision && executor.client === client &&
                client.isOpen && client.canForkSession && client.canCloseSession && client.canLoadSession &&
                current.transcript.conversation.sessionId == nativeId &&
                current.transcript.accountIdentity == record.accountIdentity &&
                current.transcript.runtimeId == record.runtimeId &&
                executor.runtime?.id == runtime.id && executionUnavailable(id) == null &&
                current.approvals.isEmpty() && current.elicitations.isEmpty() &&
                (record.provider.id != "agy" || current.runSnapshot().allTasksIdle == true)) {
                "原生会话归属或空闲状态已变化。"
            }
        }
        verify()
        val mcpServers = effectiveMcpServers(
            record.provider, record.conversation.agent, client, runtime.id,
            teamMcpEndpoint = localTeamOwner(id)?.teamMcpEndpoint ?: executor.teamEnrollment?.endpoint,
            readOnly = record.conversation.readOnly,
            phoneWorkspace = cwd.takeUnless { record.conversation.readOnly || record.conversation.isCloud ||
                record.conversation.paseo || hasLocalTeamOwner(id) },
        )
        verify()
        if (agyReplyId != null && agyForkStepForReply(id, agyReplyId, client) != forkStep) {
            error(app.getString(ai.antigem.core.resources.R.string.agy_reply_fork_unavailable))
        }
        val result = client.forkSession(nativeId, cwd, mcpServers, agyForkStep = forkStep)
        val forkId = result.str("sessionId")?.takeIf { it.isNotBlank() && it != nativeId }
            ?: error("ACP 未返回独立原生分叉标识。")
        check(mutableSessions.value.values.none { it.transcript.provider.id == record.provider.id &&
            it.transcript.runtimeId == record.runtimeId && it.transcript.conversation.sessionId == forkId }) {
            "返回的原生分叉标识已存在，未接管。"
        }
        // No prompts, local history copying or automatic retry. Source
        // executor never owns the fork's interactions or updates.
        verify()
        try { client.closeSessionIfSupported(forkId) }
        catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            error("原生分叉已返回，但无法确认释放控制权；请使用原生历史核对，不自动重试。")
        }
        verify()
        val conversation = Conversation(agent = record.conversation.agent, acpProvider = record.provider.id,
            acpProviderName = record.provider.name, sessionId = forkId,
            title = result.obj("sessionInfo")?.str("title")?.takeIf { it.isNotBlank() } ?: "原生分叉",
            workspaceUri = record.conversation.workspaceUri, workingDirectory = record.conversation.workingDirectory)
        val transcript = Transcript(conversation, record.provider, accountIdentity = record.accountIdentity,
            runtimeId = record.runtimeId, nativeSessionDirectory = directoryIdentity)
        transcriptStore.save(transcript)
        ai.antigem.data.files.AttachedFiles.shareCopies(app, id, conversation.id)
        mutableSessions.value += conversation.id to SessionState(transcript)
        onCreated(conversation.id)
    }
}

/** A workspace is bound by session/new (or the provider's fixed directory). */
internal fun AcpChatBackend.canUpdateWorkspaceImpl(id: String): Boolean =
    stateOrNull(id)?.let {
        !it.busy && !it.connecting && !it.connected &&
            it.transcript.conversation.sessionId.isBlank() &&
            it.transcript.provider.directory.isBlank() &&
            executors[id]?.turn?.isActive != true
    } == true

internal fun AcpChatBackend.updateWorkspaceImpl(id: String, workspace: String): Boolean {
    val path = ai.antigem.data.local.RuntimeEnvironments.appWorkspacePath(app, workspace)
    if (path.isNotEmpty() && !path.startsWith("/")) return false
    val current = stateOrNull(id) ?: return false
    val currentPath = ai.antigem.data.local.RuntimeEnvironments.appWorkspacePath(
        app,
        current.transcript.conversation.workspaceUri,
    )
    if (currentPath == path) return true
    if (!canUpdateWorkspace(id)) return false
    draftModels.discard(id)
    editConversation(id) { conversation ->
        conversation.copy(
            workspaceUri = path,
            workingDirectory = path.takeIf { it.isNotEmpty() },
        )
    }
    return ai.antigem.data.local.RuntimeEnvironments.appWorkspacePath(
        app,
        stateOrNull(id)?.transcript?.conversation?.workspaceUri.orEmpty(),
    ) == path
}

internal fun AcpChatBackend.selectedDirectory(conversation: Conversation): String =
    conversation.workingDirectory?.takeIf { it.isNotBlank() } ?: conversation.workspaceUri.removePrefix("file://")

internal fun AcpChatBackend.resolveDirectory(selection: String, runtime: RuntimeEnvironment = RuntimeEnvironments.current(app)): String {
    val path = selection.ifEmpty { runtime.homePath }
    val translated = RuntimeEnvironments.projectPathForRuntime(app, runtime, path)
    if (runtime.identity.type == RuntimeEnvironmentType.INDEPENDENT_LINUX) {
        val guestPath = when {
            translated != path -> translated
            hostWorkspace(selection) != null -> runtime.projectsPath
            else -> {
                require(path.startsWith("/")) {
                    "${app.getString(R.string.agent_working_directory_unavailable)} $path"
                }
                path
            }
        }
        require(RuntimeEnvironments.isGuestDirectoryAccessible(app, runtime, guestPath)) {
            "${app.getString(R.string.agent_working_directory_unavailable)} $guestPath"
        }
        return guestPath
    }
    if (translated != path) return translated
    if (runtime.id == RuntimeEnvironments.appRuntime(app).id) {
        val directory = File(path)
        require(directory.isAbsolute && directory.isDirectory && directory.canExecute()) {
            "${app.getString(R.string.agent_working_directory_unavailable)} ${directory.path}"
        }
        return directory.absolutePath
    }
    require(path.startsWith("/")) {
        "${app.getString(R.string.agent_working_directory_unavailable)} $path"
    }
    return path
}

internal fun AcpChatBackend.changeWorkingDirectoryImpl(id: String, selection: String): String? {
    val session = stateOrNull(id) ?: return null
    val executor = executors[id]
    if (session.busy || executor?.turn?.isActive == true || executor?.steering?.isActive == true) {
        return app.getString(R.string.agent_working_directory_busy)
    }
    val runtime = runtimeForSession(id) ?: return "此 ACP 会话的原运行环境不可用。"
    executionUnavailable(runtime, session.transcript)?.let { return it }
    try {
        resolveDirectory(selection, runtime)
    } catch (failure: IllegalArgumentException) {
        return failure.message
    }
    if (selectedDirectory(session.transcript.conversation) != selection) {
        if (session.transcript.provider.id == "agy" && session.transcript.conversation.sessionId.isNotBlank()) {
            return "AGY 原生会话绑定原工作目录。请使用官方 /add-dir（如当前 CLI 支持）或新建会话。"
        }
        draftModels.discard(id)
        disconnect(id)
        change(id, persist = true) {
            val record = it.transcript
            it.copy(transcript = record.copy(
                conversation = record.conversation.copy(workingDirectory = selection),
                nativeSessionDirectory = record.nativeSessionDirectory ?: record.conversation
                    .takeIf { conversation -> conversation.sessionId.isNotBlank() }?.let { conversation ->
                        selectedDirectory(conversation).ifEmpty { runtime.homePath }
                    },
            ))
        }
    }
    if (session.transcript.provider.id == "agy" && session.transcript.conversation.sessionId.isBlank()) {
        warmAgyTransport(runtime, selection)
    } else open(id)
    return null
}

internal fun AcpChatBackend.disconnectProviderImpl(providerId: String) {
    val affected = sessions.value.values.filter { it.transcript.provider.id == providerId }
    val runtimeIds = affected.mapNotNull { it.transcript.runtimeId }.toSet() + RuntimeEnvironments.current(app).id
    for (runtimeId in runtimeIds) setProviderStopped(providerId, runtimeId, true)
    if (providerId == "agy") closeAgyTransports()
    affected.forEach { disconnect(it.transcript.conversation.id) }
}

internal fun AcpChatBackend.disconnectAllImpl() {
    closeAgyTransports()
    sessions.value.keys.toList().forEach { disconnect(it) }
}

internal fun AcpChatBackend.disconnect(id: String, nativeDeleted: Boolean = false) {
    NativeTeamRuntime.get(app).stopRoot(id)
    draftModels.discard(id)
    cancelApprovals(id)
    val executor = executors.remove(id) ?: return
    executor.teamEnrollment = null
    executor.pendingTeamDeliveries.clear()
    executor.feedbackJob?.cancel()
    if (executor.teamEnrollment != null) {
        NativeTeamRuntime.get(app).stopRoot(id)
        executor.teamEnrollment = null
    }
    val shared = executor.sharedAgy
    shared?.members?.remove(id)
    executor.sharedAgy = null
    executor.subagents = null
    executor.childCheckpoint?.cancel()
    // finishTurn below flushes the current transcript, including pending child history.
    change(id) { it.copy(nativeHooksLive = false, nativeRootTools = emptyMap(),
        nativeChildren = it.nativeChildren.map { child -> child.disconnected() }) }
    executor.steering?.cancel()
    val wasRunning = executor.turn?.isActive == true || stateOrNull(id)?.runSnapshot()?.phase?.isActive == true
    executor.turn?.cancel()
    executor.cancel?.cancel()
    val client = executor.client
    val nativeId = stateOrNull(id)?.transcript?.conversation?.sessionId.orEmpty()
    if (shared == null) client?.close()
    else if (!nativeDeleted && client?.isOpen == true && nativeId.isNotBlank()) {
        scope.launch {
            if (wasRunning) runCatching { client.cancel(nativeId) }
            if (client.canCloseSession) runCatching { client.closeSessionIfSupported(nativeId) }
        }
    }
    executor.client = null
    finishTurn(id, connected = false)
}

internal fun AcpChatBackend.deleteImpl(id: String, onDeleted: () -> Unit = {}) {
    val current = stateOrNull(id) ?: return
    val record = current.transcript
    val nativeId = record.conversation.sessionId
    val existing = executors[id]?.client?.takeIf { it.isOpen }
    val supported = existing?.canDeleteSession ?: record.initialization?.let {
        it.obj("agentCapabilities")?.obj("sessionCapabilities")?.get("delete") is JsonObject
    }
    val activeExecutor = executors[id]
    if (current.busy || current.generating || current.runSnapshot().phase.isActive ||
        current.approvals.isNotEmpty() || current.elicitations.isNotEmpty() ||
        activeExecutor?.turn?.isActive == true || activeExecutor?.steering?.isActive == true ||
        activeExecutor?.cancel?.isActive == true) {
        controlNotice("请先停止当前会话的运行，再删除。")
        return
    }
    if (nativeId.isBlank() || supported == false) {
        removeLocalTranscript(id)
        if (nativeId.isNotBlank()) controlNotice("当前 Agent 不支持原生删除，仅删除本地记录。")
        onDeleted()
        return
    }
    val executor = executors.getOrPut(id) { Executor() }
    val job = scope.launch(start = CoroutineStart.LAZY) {
        change(id) { it.copy(busy = true, error = null) }
        try {
            val runtime = checkNotNull(runtimeForSession(id)) { "此 ACP 会话的原运行环境不可用。" }
            fun verify() {
                val latest = stateOrNull(id)?.transcript
                check(executors[id] === executor && latest != null && latest.conversation.sessionId == nativeId &&
                    latest.runtimeId == record.runtimeId && latest.accountIdentity == record.accountIdentity &&
                    (!record.provider.usesManagedAgyAccount || !agyAuthBusy(record.runtimeId))) {
                    "ACP 会话归属已变化，请重新操作。"
                }
                executionUnavailable(id)?.let { error(it) }
            }
            suspend fun deleteNative(client: AcpClient): Boolean {
                if (!client.canDeleteSession) return false
                val auth = if (record.provider.id == "agy") readAgyAuthStatus(client)
                    else client.authenticationStatus()
                check(auth?.str("state") != "unauthenticated" &&
                    (record.accountIdentity == null ||
                        auth?.let { accountIdentity(it, record.provider.id == "agy") } == record.accountIdentity)) {
                    "无法确认原生会话所属账号，未删除。"
                }
                if (record.provider.id == "agy") {
                    check(record.accountIdentity != null) { "无法确认 AGY 历史所属账号，未删除。" }
                }
                verify()
                client.deleteSession(nativeId)
                return true
            }
            verify()
            // Native deletion is history management, not session restoration.
            val nativeDeleted = if (existing?.isOpen == true) deleteNative(existing) else {
                val transport = withContext(Dispatchers.IO) {
                    launch(runtime, record.provider, selectedDirectory(record.conversation), applyPermissionMode = false)
                }
                AcpConnection(transport, onNotification = {}, onPermission = { permissionResult(null) },
                    onDiagnostic = {}).use { connection ->
                    deleteNative(AcpClient.initialize(connection))
                }
            }
            verify()
            // Do not cancel this operation when disconnecting its own executor.
            executor.turn = null
            removeLocalTranscript(id, nativeDeleted)
            if (!nativeDeleted) controlNotice("当前 Agent 不支持原生删除，仅删除本地记录。")
            onDeleted()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            controlNotice(failure.message ?: "ACP 会话删除未获确认，已保留本地记录。")
        } finally {
            if (executors[id] === executor) change(id) { it.copy(busy = false) }
        }
    }
    executor.turn = job
    job.invokeOnCompletion { ai.antigem.data.local.LocalAgentLifecycleSignal.changed() }
    job.start()
}

internal fun AcpChatBackend.removeLocalTranscript(id: String, nativeDeleted: Boolean = false) {
    disconnect(id, nativeDeleted)
    mutableSessions.value -= id
    transcriptStore.delete(id)
    val connection = ai.antigem.data.local.RustPublicServices.editorConnectionScope()
    scope.launch(Dispatchers.IO) {
        File(app.filesDir, "acp-attachments/$id").deleteRecursively()
        ai.antigem.data.files.AttachedFiles.deleteChatCopies(app, id, connection)
    }
}

internal fun AcpChatBackend.run(
    id: String,
    connecting: Boolean = false,
    generating: Boolean = false,
    allowCreateSession: Boolean = connecting || generating,
    onNotSent: ((String) -> Unit)? = null,
    onStarted: (() -> Unit)? = null,
    onRollback: (() -> Unit)? = null,
    requiredClient: AcpClient? = null,
    block: suspend (Executor, AcpClient, () -> Unit) -> Unit,
): Boolean {
    executionUnavailable(id)?.let { message ->
        change(id) { it.copy(error = message) }
        return false
    }
    val state = stateOrNull(id) ?: return false
    if (!allowCreateSession && state.transcript.conversation.sessionId.isBlank()) return false
    if (state.transcript.provider.usesManagedAgyAccount && agyAuthBusy(state.transcript.runtimeId)) {
        change(id) { it.copy(error = "AGY 正在登录或退出，请完成账号操作后重试") }
        return false
    }
    val executor = executors.getOrPut(id) { Executor() }
    if (executor.ownerProfile == null) {
        executor.ownerProfile = ai.antigem.data.local.AgentPersistentStorage.activeProfile(app)
    }
    if (executor.turn?.isActive == true) return false
    if (executor.steering?.isActive == true) return false
    var retained = false
    val job = scope.launch(start = CoroutineStart.LAZY) {
        change(id) { it.copy(
            busy = true, generating = generating, connecting = connecting, error = null,
            turnPhase = if (generating) AgentRunPhase.WAITING_MODEL else it.turnPhase,
            openCodeRetry = null, openCodeCompactionId = null,
            nativeActivityAtMs = if (generating && it.transcript.provider.id == "agy") System.currentTimeMillis() else it.nativeActivityAtMs,
        ) }
        executor.lastCheckpoint = android.os.SystemClock.elapsedRealtime()
        var completedNormally = false
        try {
            executionUnavailable(id)?.let { error(it) }
            if (state(id).transcript.provider.usesManagedAgyAccount && state(id).transcript.provider.id != "agy") checkAccount(id, refreshAgy = true)
            resolveDirectory(selectedDirectory(state(id).transcript.conversation),
                checkNotNull(runtimeForSession(id)) { "此 ACP 会话的原运行环境不可用。" })
            val existing = executor.client?.takeIf { it.isOpen }
            if (requiredClient != null && existing !== requiredClient) return@launch
            val client = existing ?: connect(id, executor, forPrompt = allowCreateSession) ?: return@launch
            if (existing != null && executor.sharedAgy == null &&
                !state(id).transcript.provider.usesManagedAgyAccount &&
                state(id).transcript.authentication == null) {
                refreshAgentAccount(id, executor, client)
            }
            checkAccount(id)
            executionUnavailable(id)?.let { error(it) }
            block(executor, client) { retained = true }
            completedNormally = true
        } catch (cancelled: CancellationException) {
            if (generating && executors[id] === executor) {
                change(id) { it.copy(turnPhase = AgentRunPhase.CANCELED) }
            }
            throw cancelled
        } catch (failure: Exception) {
            if (stateOrNull(id)?.transcript?.provider?.id == "agy" &&
                failure is AcpRpcException && rpcCode(failure) == -32000) {
                val runtimeId = runtimeForSession(id)?.id
                val observed = mutableAgyAcpAccount.value?.takeIf { it.runtimeId == runtimeId }
                if (observed != null) {
                    publishAgyAccount(observed.copy(state = "unauthenticated", email = null, verifiedSession = false))
                }
            }
            if (failure !is AcpRpcException && executor.sharedAgy == null) {
                executor.client?.close()
                executor.client = null
            }
            if (executors[id] === executor) {
                change(id) { it.copy(
                    error = if (it.transcript.provider.id == "agy" && failure is AcpRpcException) {
                        AgyNativeOutcomeReader.rpc(failure.error, System.currentTimeMillis()).notice()
                    } else if (failure is AcpRpcException) {
                        (failure.error as? JsonObject)?.get("message")?.jsonPrimitive?.contentOrNull
                            ?.takeIf { msg -> msg.isNotBlank() } ?: failure.message ?: "ACP 执行失败"
                    } else {
                        failure.message ?: "ACP 执行失败"
                    },
                    turnPhase = if (generating) AgentRunPhase.FAILED else it.turnPhase,
                ) }
            }
        } finally {
            if (executor.backgroundPrompt?.job === currentCoroutineContext()[Job]) {
                executor.backgroundPrompt = null
                signalBackgroundReadinessChanged()
            }
            if (!retained) onRollback?.invoke()
            if (executors[id] === executor) {
                val connected = executor.client?.isOpen == true
                val current = state(id)
                val preserveNativeWork = completedNormally && connected && current.transcript.provider.id == "agy" &&
                    current.turnPhase !in setOf(AgentRunPhase.CANCELED, AgentRunPhase.FAILED, AgentRunPhase.INTERRUPTED)
                if (!preserveNativeWork) cancelApprovals(id,
                    current.transcript.conversation.sessionId.takeIf {
                        connected && current.transcript.provider.id == "agy" && it.isNotBlank()
                    })
                finishTurn(id, connected = connected, preserveNativeWork = preserveNativeWork)
            }
        }
    }
    executor.turn = job
    job.invokeOnCompletion { ai.antigem.data.local.LocalAgentLifecycleSignal.changed() }
    onStarted?.invoke()
    if (!job.start()) {
        onRollback?.invoke()
        return false
    }
    if (onNotSent != null) job.invokeOnCompletion { if (!retained) onNotSent(id) }
    return true
}

internal fun AcpChatBackend.finishTurn(id: String, connected: Boolean, preserveNativeWork: Boolean = false) {
    change(id, persist = true) { state ->
        val retainedChildren = if (connected && state.transcript.provider.id == "agy")
            state.nativeChildren.map { it.sessionId }.toSet() else emptySet()
        state.copy(
            busy = false, generating = false, connecting = false, connected = connected, canSteer = false,
            openCodeRetry = null, openCodeCompactionId = null,
            nativeRootTools = if (connected) state.nativeRootTools else emptyMap(),
            nativeHooksLive = connected && state.nativeHooksLive,
            approvals = if (preserveNativeWork) state.approvals else state.approvals.filter { it.nativeSessionId?.let { nativeId -> nativeId in retainedChildren } == true },
            elicitations = if (preserveNativeWork) state.elicitations else state.elicitations.filter { it.nativeSessionId?.let { nativeId -> nativeId in retainedChildren } == true },
            turnPhase = if (!preserveNativeWork && state.turnPhase.isActive) AgentRunPhase.INTERRUPTED else state.turnPhase,
            transcript = state.transcript.copy(messages = state.transcript.messages.replaceLast { message ->
                if (message.isStreaming) finishAcpMessage(message, terminateUnfinishedWork = !preserveNativeWork) else message
            }),
        )
    }
    if (connected) {
        val executor = executors[id]
        val current = stateOrNull(id)
        if (executor != null && current != null && !current.busy && executor.pendingTeamDeliveries.isNotEmpty()) {
            val finishing = executor.turn
            scope.launch {
                finishing?.join()
                val latest = stateOrNull(id)
                if (executors[id] === executor && latest != null && latest.connected && !latest.busy &&
                    executor.pendingTeamDeliveries.isNotEmpty()
                ) {
                    val next = executor.pendingTeamDeliveries.removeFirst()
                    if (!sendImpl(id, next, emptyList())) {
                        executor.pendingTeamDeliveries.addFirst(next)
                    }
                }
            }
        }
    }
}

internal suspend fun AcpChatBackend.connect(id: String, executor: Executor, forPrompt: Boolean): AcpClient? {
    val record = state(id).transcript
    if (record.provider.id != "agy") return connectSession(id, executor, forPrompt)
    val runtime = checkNotNull(runtimeForSession(id)) { "此 ACP 会话的原运行环境不可用。" }
    val key = agyTransportKey(runtime, selectedDirectory(record.conversation)).copy(localTeamChild = id.takeIf(::hasLocalTeamOwner))
    return agyTransportLocks.getOrPut(key) { Mutex() }.withLock {
        suspend fun attempt(includeUnverified: Boolean): AcpClient? {
            val transport = getAgyTransport(runtime, key, retryRejected = true, includeUnverified = includeUnverified)
            transport.setupId = id
            return try {
                connectSession(id, executor, forPrompt, transport)
            } finally {
                transport.setupId = null
                if (executor.client?.isOpen != true && executor.sharedAgy === transport) {
                    transport.members.remove(id)
                    executor.sharedAgy = null
                }
            }
        }
        try {
            attempt(includeUnverified = false)
        } catch (failure: AcpRpcException) {
            if (rpcCode(failure) != -32000) throw failure
            val reused = withContext(Dispatchers.IO) {
                AgyAcpCredentialReuse.reuseDifferent(app, runtime)
            }
            if (!reused) throw failure
            attempt(includeUnverified = true)
        }
    }
}

internal suspend fun AcpChatBackend.connectSession(
    id: String, executor: Executor, forPrompt: Boolean, shared: AgyTransport? = null,
): AcpClient? {
    val record = state(id).transcript
    val conversation = record.conversation
    if (record.provider.id == "agy" || !record.provider.usesManagedAgyAccount) change(id) { it.copy(transcript = it.transcript.copy(authentication = null)) }
    val revision = ++executor.connectionRevision
    // Drop only the previous connection's command catalog, before any NEW/LOAD/RESUME events.
    change(id) { it.copy(connected = false, transcript = it.transcript.withoutCommandCatalog()) }
    executor.feedbackJob?.cancel()
    executor.sharedAgy = shared
    shared?.members?.set(id, executor to revision)
    change(id) { it.copy(nativeHooksLive = false, nativeHookEvents = emptyList(), nativeMcpCalls = emptyList(),
        nativeRootTools = emptyMap(), nativeActivityAtMs = 0L) }
    executor.subagents = null
    executor.childCheckpoint?.cancel()
    executor.childCheckpoint = null
    executor.cachedChildren = record.nativeChildrenHistory
    executor.cachedDirected = record.nativeDirectedHistory
    change(id) { it.copy(nativeChildren = it.nativeChildren.map { child -> child.disconnected() }) }
    val runtime = checkNotNull(runtimeForSession(id)) { "此 ACP 会话的原运行环境不可用。" }
    executor.runtime = runtime
    val directory = resolveDirectory(selectedDirectory(conversation), runtime)
    val client = if (shared != null) checkNotNull(shared.client).also { check(it.isOpen) } else {
        val connection = withContext(NonCancellable + Dispatchers.IO) {
            executionUnavailable(runtime, record)?.let { error(it) }
            val teamOpenCode = record.provider.id == "opencode" && hasLocalTeamOwner(id)
            // Use the normal provider policy, but never add the App's global full-auto override for a delegated worker.
            val launch = launch(runtime, record.provider, selectedDirectory(conversation), applyPermissionMode = !teamOpenCode)
            AcpConnection(
                launch,
                onNotification = { envelope -> withContext(Dispatchers.Main.immediate) {
                    if (executors[id] === executor && executor.connectionRevision == revision) update(id, executor, envelope)
                } },
                onPermission = { request -> requestApproval(id, executor, revision, request) },
                onElicitation = { request -> requestElicitation(id, executor, revision, request) },
                urlElicitation = true,
                onOrderedInteraction = { request, registered ->
                    if (request.str("method") == "elicitation/create")
                        requestElicitation(id, executor, revision, request, registered)
                    else requestApproval(id, executor, revision, request, registered)
                },
                onDiagnostic = {},
                onClosed = { scope.launch {
                    if (executors[id] === executor && executor.connectionRevision == revision) {
                        ++executor.connectionRevision
                        NativeTeamRuntime.get(app).stopRoot(id)
                        executor.teamEnrollment = null
                        executor.pendingTeamDeliveries.clear()
                        cancelApprovals(id)
                        executor.subagents = null
                        executor.childCheckpoint?.cancel()
                        executor.childCheckpoint = null
                        change(id, persist = true) { it.copy(connected = false, canSteer = false,
                            nativeHooksLive = false, nativeRootTools = emptyMap(),
                            nativeChildren = it.nativeChildren.map { child -> child.disconnected() }) }
                    }
                } },
            )
        }
        try {
            currentCoroutineContext().ensureActive()
            AcpClient.initialize(connection)
        } catch (failure: Exception) {
            connection.close()
            throw failure
        }
    }
    var teamRegistered = false
    try {
        if (shared != null) {
            val auth = shared.authentication ?: readAgyAuthStatus(client).also { shared.authentication = it }
            if (auth != null) updateAuth(id, auth)
        } else if (!record.provider.usesManagedAgyAccount) refreshAgentAccount(id, executor, client)
        if ((record.provider.id == "agy" || !record.provider.usesManagedAgyAccount) && record.accountIdentity != null &&
            state(id).transcript.authentication?.let { accountIdentity(it, record.provider.id == "agy") } == null
        ) {
            withTimeoutOrNull(3_000) { sessions.first { sessions ->
                val observed = sessions[id]?.transcript?.authentication
                observed == null && id !in sessions || observed?.str("state") == "unauthenticated" ||
                    observed?.let { accountIdentity(it, record.provider.id == "agy") } != null
            } }
        }
        checkAccount(id)
        executionUnavailable(id)?.let { error(it) }
        val directoryIdentity = if (runtime.identity.type == RuntimeEnvironmentType.INDEPENDENT_LINUX)
            hostWorkspace(selectedDirectory(conversation))?.absolutePath ?: directory else directory
        val directoryChanged = record.nativeSessionDirectory?.let { it != directoryIdentity } == true
        // AGY accepts session/load with a different cwd but still runs commands in the original workspace.
        // OpenCode requires the original directory when loading or resuming.
        check(record.provider.id != "agy" || !directoryChanged || conversation.sessionId.isBlank()) {
            "AGY 原生会话工作目录已变化，请恢复原目录或新建会话。不会自动创建替代会话。"
        }
        val newNativeSession = directoryChanged && (
            record.provider.usesManagedAgyAccount || record.provider.id == "opencode" || !client.canRestoreSession
        )
        executor.restoring = conversation.sessionId.isNotBlank() && !newNativeSession
        // A directory change can also require NEW. A reconnect may restore, never replace, a session.
        if (!executor.restoring && !forPrompt) {
            if (shared == null) client.close()
            return null
        }
        if (!executor.restoring) {
            executor.cachedChildren = emptyList()
            executor.cachedDirected = emptyList()
        }
        executor.backgroundMessageId = null
        if (newNativeSession || conversation.sessionId.isBlank()) executor.pendingSessionUpdates = emptyList()
        executor.replay.clear()
        executor.replayedPlanRemovals.clear()
        if (!hasLocalTeamOwner(id) && !conversation.readOnly && !conversation.isCloud &&
            !conversation.paseo && client.supportsHttpMcp
        ) {
            executor.teamEnrollment = NativeTeamRuntime.get(app).enrollLocal(depth = 0, allowSpawn = true)
        }
        val mcpServers = effectiveMcpServers(
            record.provider, record.conversation.agent, client, runtime.id,
            teamMcpEndpoint = localTeamOwner(id)?.teamMcpEndpoint ?: executor.teamEnrollment?.endpoint,
            readOnly = conversation.readOnly,
            phoneWorkspace = directory.takeUnless { conversation.readOnly || conversation.isCloud ||
                conversation.paseo || hasLocalTeamOwner(id) },
        )
        // RESUME does not replay history. Keep its early events for the live reducer.
        // LOAD replays until its successful response, which is observed on the
        // transport reader before any following notification.
        if (record.provider.id == "agy") {
            if (executor.restoring) {
                executor.subagents = newSubagentProjection(id, conversation.sessionId,
                    if (client.canLoadSession) AcpChildSetup.LOAD else AcpChildSetup.RESUME)
                if (!client.canLoadSession) executor.pendingLiveSessionUpdates = mutableListOf()
            } else {
                // Until NEW returns its root identity, retain the ordered
                // notifications without granting any session ownership.
                executor.pendingLiveSessionUpdates = mutableListOf()
            }
        }
        val onSetupResponse: suspend (JsonObject) -> Unit = { response ->
            withContext(Dispatchers.Main.immediate) {
                check(executors[id] === executor && executor.connectionRevision == revision) {
                    "ACP 会话连接已失效"
                }
                val returnedId = resolveAcpSessionIdentity(response.str("sessionId"),
                    conversation.sessionId.takeIf { executor.restoring })
                if (record.provider.id == "agy") {
                    val projection = executor.subagents ?: newSubagentProjection(id, returnedId, AcpChildSetup.NEW)
                        .also { executor.subagents = it }
                    projection.completeSetup()
                    if (!executor.restoring) {
                        // Register only descendants of the returned root.
                        // Keep ordinary root notifications for the reducer
                        // after the application's conversation ID is bound.
                        val staged = executor.pendingLiveSessionUpdates.orEmpty().toList()
                        executor.pendingLiveSessionUpdates = staged.filterNot(projection::accept).toMutableList()
                    }
                }
                if (executor.pendingLiveSessionUpdates == null) executor.pendingLiveSessionUpdates = mutableListOf()
            }
        }
        val initialModel = if (executor.restoring) null else draftModels.forNewSession(id, client, directory)
        var setup = if (executor.restoring) client.restoreSession(conversation.sessionId, directory, mcpServers,
            onSetupResponse = onSetupResponse)
            else client.newSession(directory, mcpServers, initialConfig = listOfNotNull(initialModel?.configuration),
                beforeWrite = initialModel?.let { request -> { draftModels.requireCurrent(request) } },
                onSetupResponse = onSetupResponse)
        // Do not bind an unconfirmed startup model: an explicit retry must validate the same choice.
        check(initialModel?.confirmedBy(setup) != false) { app.getString(R.string.acp_start_model_unconfirmed) }
        val sessionId = resolveAcpSessionIdentity(setup.str("sessionId"),
            conversation.sessionId.takeIf { executor.restoring })
        // Restored sessions use the Agent's current configuration.
        // Apply launch preferences only when creating a new native session.
        if (record.provider.id == "agy" && setup.nativeMode() == "auto" && !ai.antigem.data.local.LocalCliSandboxPrefs.isEnabled(app, ai.antigem.data.local.LocalCliSandboxAgent.AGY)) {
            // A resumed native session may have persisted Auto despite the
            // local settings change. Only use an advertised standard mode.
            val preferred = setup.agyNonSandboxMode()
                ?: error("AGY 原生会话仍使用沙箱自动模式，未返回可用的默认模式。")
            setup = restoreMode(client, record, sessionId, setup, preferred)
            check(setup.nativeMode() == preferred) { "AGY 未确认关闭沙箱自动模式。" }
        } else if (!executor.restoring && record.provider.id != "agy") {
            setup = restoreMode(client, record, sessionId, setup)
        }
        check(client.isOpen && executors[id] === executor && executor.connectionRevision == revision) {
            "ACP 会话连接已失效"
        }
        if (record.provider.id == "agy") {
            publishAgyAccount(accountSnapshot(client, runtime.id,
                state(id).transcript.authentication, "authenticated", verified = true))
        }
        change(id, persist = true) {
            val transcript = it.transcript
            val previousCount = if (newNativeSession) transcript.messages.size else transcript.previousMessageCount
            val replay = executor.replay.mapNotNull { message ->
                val content = message.content
                if (message.role == MessageRole.USER && content.startsWith(CONTINUATION_PREFIX)) {
                    content.substringAfter('\n', "").trimStart().takeIf(String::isNotEmpty)
                        ?.let { message.copy(content = it, isStreaming = false) }
                } else finishAcpMessage(message, terminateUnfinishedWork = record.provider.id != "agy")
            }
            it.copy(transcript = transcript.copy(
                conversation = transcript.conversation.copy(sessionId = sessionId),
                messages = transcript.messages.take(previousCount) + reconcileAcpHistory(
                    removeAcpSessionPlans(transcript.messages.drop(previousCount), executor.replayedPlanRemovals),
                    replay
                ),
                initialization = client.initialization,
                setup = setup,
                selectedMode = setup.nativeMode(),
                nativeSessionDirectory = directoryIdentity,
                previousMessageCount = previousCount,
                continuationPending = newNativeSession || transcript.continuationPending,
                updates = if (newNativeSession) emptyList() else transcript.updates,
                contextUsageAtMs = if (newNativeSession) 0L else transcript.contextUsageAtMs,
            ))
        }
        draftModels.discard(id)
        val pendingUpdates = executor.pendingSessionUpdates.orEmpty()
        val pendingLiveUpdates = executor.pendingLiveSessionUpdates.orEmpty()
        executor.pendingSessionUpdates = null
        executor.pendingLiveSessionUpdates = null
        executor.restoring = false
        executor.client = client
        val rootEnrollment = executor.teamEnrollment
        if (rootEnrollment != null && !hasLocalTeamOwner(id)) {
            val currentState = state(id)
            val boundWorkspace = teamWorkspace(currentState.transcript.conversation)
                ?.takeIf { it.startsWith('/') }
                ?: directory
            val profile = executor.ownerProfile ?: AgentPersistentStorage.activeProfile(app)
            val binding = TeamRuntimeBinding(
                runtime = runtime,
                workspace = boundWorkspace,
                cwd = directory,
                profile = profile,
                isLive = {
                    executors[id] === executor &&
                        executor.connectionRevision == revision &&
                        executor.client === client &&
                        client.isOpen &&
                        executionUnavailable(id) == null
                },
            )
            try {
                NativeTeamRuntime.get(app).registerRoot(
                    id = id,
                    kind = currentState.transcript.conversation.agent,
                    model = currentState.mapControls(true).controls.modelId.orEmpty(),
                    title = currentState.transcript.conversation.title,
                    enrollment = rootEnrollment,
                    binding = binding,
                    canDispatch = {
                        executors[id] === executor &&
                            executor.connectionRevision == revision &&
                            executor.client === client &&
                            client.isOpen &&
                            stateOrNull(id)?.transcript?.conversation?.readOnly != true
                    },
                    deliver = { msg, mode -> acpDeliverTeamMessage(id, msg, mode) },
                )
                teamRegistered = true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Revoked in finally when !teamRegistered
            }
        }
        publishSubagents(id, executor)
        // Publish the native identity and reconcile history first. The live
        // queue then goes through the ordinary reducer in transport order.
        for (envelope in pendingUpdates + pendingLiveUpdates) {
            if (acpEnvelopeHasSession(envelope, sessionId)) update(id, executor, envelope)
        }
        startNativeHookObservation(id, executor, revision, sessionId, runtime.id)
        return client
    } catch (failure: Exception) {
        if (record.provider.id == "agy" && RuntimeEnvironments.current(app).id == runtime.id &&
            !AuthPreferences.currentRemoteMode && failure !is CancellationException) {
            val auth = stateOrNull(id)?.transcript?.authentication
            val needsLogin = auth?.str("state") == "unauthenticated" ||
                (failure is AcpRpcException && rpcCode(failure) == -32000)
            if (needsLogin) {
                shared?.authentication = buildJsonObject { put("state", "unauthenticated") }
                publishAgyAccount(accountSnapshot(client, runtime.id, null, "unauthenticated"))
            }
        }
        executor.subagents?.failSetup()
        executor.subagents = null
        if (shared == null) client.close()
        else {
            shared.members.remove(id)
            executor.sharedAgy = null
            executor.client = null
        }
        throw failure
    } finally {
        if (!teamRegistered) {
            executor.teamEnrollment?.let { pending ->
                executor.teamEnrollment = null
                withContext(NonCancellable) {
                    runCatching { NativeTeamRuntime.get(app).revoke(pending) }
                }
            }
        }
        executor.restoring = false
        executor.pendingSessionUpdates = null
        executor.pendingLiveSessionUpdates = null
        executor.replay.clear()
        executor.replayedPlanRemovals.clear()
    }
}

internal fun JsonObject.nativeMode(): String? {
    val config = modeOption()
    return if (config != null) config.string("currentValue") else obj("modes")?.string("currentModeId")
}

internal suspend fun AcpChatBackend.restoreMode(client: AcpClient, record: Transcript, sessionId: String, setup: JsonObject,
    preferredMode: String? = null): JsonObject {
    // The launch permission lookup only supplies a mode for an explicit Codex mode,
    // which ACP does not pass here. Apply only a real saved or caller-selected mode.
    val preferred = preferredMode ?: record.selectedMode ?: return setup
    val config = setup.modeOption()
    if (config != null) {
        val supported = config.acpSelectEntries().any { it.string("value") == preferred }
        if (supported && config.str("currentValue") != preferred) {
            val configId = config.str("id") ?: return setup
            return JsonObject(setup + client.setConfigOption(sessionId, configId, JsonPrimitive(preferred)))
        }
        return setup
    }
    val modes = setup.obj("modes") ?: return setup
    val supported = (modes["availableModes"] as? JsonArray)?.filterIsInstance<JsonObject>()
        ?.any { it.str("id") == preferred } == true
    if (!supported || modes.str("currentModeId") == preferred) return setup
    client.setMode(sessionId, preferred)
    return JsonObject(setup + ("modes" to JsonObject(modes + ("currentModeId" to JsonPrimitive(preferred)))))
}

internal suspend fun AcpChatBackend.acpDeliverTeamMessage(
    id: String,
    message: String,
    mode: TeamDeliveryMode,
): Boolean = withContext(Dispatchers.Main.immediate) {
    val state = stateOrNull(id) ?: return@withContext false
    val executor = executors[id] ?: return@withContext false
    if (executor.client?.isOpen != true || executionUnavailable(id) != null) return@withContext false
    when (mode) {
        TeamDeliveryMode.STEER -> steerImpl(id, message)
        TeamDeliveryMode.QUEUE -> {
            if (!state.busy && !state.runSnapshot().phase.isActive) {
                sendImpl(id, message, emptyList())
            } else if (state.canSteer && steerImpl(id, message)) {
                true
            } else {
                enqueueTeamDelivery(id, message)
            }
        }
        TeamDeliveryMode.INTERRUPT -> false
    }
}
