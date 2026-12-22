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
import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.checkpoint.ProjectCheckpoints
import ai.antigem.data.remote.AgyAccounts
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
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
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import ai.antigem.data.agent.acp.AcpChatBackend.*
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

/** A workspace is bound by the first prompt (or the provider's fixed directory). */
internal fun AcpChatBackend.canUpdateWorkspaceImpl(id: String): Boolean =
    stateOrNull(id)?.let {
        val unsentDraft = it.transcript.awaitingFirstPrompt && it.transcript.messages.isEmpty()
        !it.busy &&
            (!it.connecting && !it.connected && it.transcript.conversation.sessionId.isBlank() || unsentDraft) &&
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
    val reconnect = current.connected || current.connecting || current.transcript.conversation.sessionId.isNotBlank()
    draftModels.discard(id)
    if (reconnect) disconnect(id)
    change(id, persist = !current.transcript.awaitingFirstPrompt) { state ->
        val record = state.transcript
        val conversation = record.conversation.copy(
            sessionId = if (reconnect) "" else record.conversation.sessionId,
            workspaceUri = path,
            workingDirectory = path.takeIf { it.isNotEmpty() },
        )
        state.copy(
            transcript = if (reconnect) {
                record.copy(
                    conversation = conversation,
                    setup = null,
                    selectedMode = null,
                    nativeSessionDirectory = null,
                    updates = emptyList(),
                    contextUsageAtMs = 0L,
                )
            } else {
                record.copy(conversation = conversation)
            },
        )
    }
    if (reconnect) open(id)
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
    val unsentDraft = session.transcript.awaitingFirstPrompt && session.transcript.messages.isEmpty()
    val preparingDraft = (session.transcript.conversation.sessionId.isBlank() || unsentDraft) && session.connecting && !session.generating
    if (!preparingDraft && (session.busy || executor?.turn?.isActive == true || executor?.steering?.isActive == true)) {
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
        if (session.transcript.provider.id == "agy" && session.transcript.conversation.sessionId.isNotBlank() && !unsentDraft) {
            return "AGY 原生会话绑定原工作目录。请使用官方 /add-dir（如当前 CLI 支持）或新建会话。"
        }
        draftModels.discard(id)
        disconnect(id)
        change(id, persist = !unsentDraft) {
            val record = it.transcript
            if (unsentDraft) {
                it.copy(transcript = record.copy(
                    conversation = record.conversation.copy(sessionId = "", workingDirectory = selection),
                    setup = null,
                    selectedMode = null,
                    nativeSessionDirectory = null,
                    updates = emptyList(),
                    contextUsageAtMs = 0L,
                ))
            } else {
                it.copy(transcript = record.copy(
                    conversation = record.conversation.copy(workingDirectory = selection),
                    nativeSessionDirectory = record.nativeSessionDirectory ?: record.conversation
                        .takeIf { conversation -> conversation.sessionId.isNotBlank() }?.let { conversation ->
                            selectedDirectory(conversation).ifEmpty { runtime.homePath }
                        },
                ))
            }
        }
    }
    open(id)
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

internal fun AcpChatBackend.disconnect(id: String, nativeDeleted: Boolean = false, preserveDraftModel: Boolean = false) {
    if (!preserveDraftModel) draftModels.discard(id)
    cancelApprovals(id)
    val executor = executors.remove(id) ?: return
    retireTeamConnection(id, executor)
    executor.feedbackJob?.cancel()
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
    if (!connecting && !generating && state.transcript.conversation.sessionId.isBlank()) return false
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
            val needsNativeSession = (connecting || generating) && state(id).transcript.conversation.sessionId.isBlank()
            val client = existing?.takeUnless { needsNativeSession }
                ?: connect(id, executor, forPrompt = generating, requiredClient = requiredClient)
                ?: return@launch
            if (existing != null && !needsNativeSession && executor.sharedAgy == null &&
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
                change(id) {
                    val errorText = if (it.transcript.provider.id == "agy" && failure is AcpRpcException) {
                        AgyNativeOutcomeReader.rpc(failure.error, System.currentTimeMillis()).notice()
                    } else if (failure is AcpRpcException) {
                        (failure.error as? JsonObject)?.get("message")?.jsonPrimitive?.contentOrNull
                            ?.takeIf { msg -> msg.isNotBlank() } ?: failure.message ?: "ACP 执行失败"
                    } else {
                        failure.message ?: "ACP 执行失败"
                    }
                    it.copy(
                        error = errorText,
                        turnPhase = if (generating) AgentRunPhase.FAILED else it.turnPhase,
                        transcript = if (generating) {
                            appendAcpTurnError(it.transcript, errorText, turnId = it.promptTurnId)
                        } else it.transcript,
                    )
                }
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
    executors[id]?.let { if (connected) drainTeamDeliveries(id, it) else retireTeamDeliveries(id, it) }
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
    ownsRoot: () -> Boolean,
): Boolean = withContext(Dispatchers.Main.immediate) {
    val state = stateOrNull(id) ?: return@withContext false
    val executor = executors[id] ?: return@withContext false
    if (!ownsRoot() || executor.client?.isOpen != true || executionUnavailable(id) != null) return@withContext false
    when (mode) {
        TeamDeliveryMode.STEER -> steerImpl(id, message)
        TeamDeliveryMode.QUEUE -> {
            if (state.busy && state.canSteer && steerImpl(id, message)) {
                true
            } else {
                enqueueTeamDelivery(id, message)
            }
        }
        TeamDeliveryMode.INTERRUPT -> false
    }
}
