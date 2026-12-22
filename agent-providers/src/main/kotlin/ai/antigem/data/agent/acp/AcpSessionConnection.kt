package ai.antigem.data.agent.acp

import ai.antigem.core.resources.R
import ai.antigem.data.agent.acp.AcpChatBackend.AgyTransport
import ai.antigem.data.agent.acp.AcpChatBackend.Executor
import ai.antigem.data.agent.acp.AcpChatBackend.Companion.CONTINUATION_PREFIX
import ai.antigem.data.agent.acp.AcpChatBackend.Companion.str
import ai.antigem.data.agent.team.NativeTeamRuntime
import ai.antigem.data.agent.team.TeamRuntimeBinding
import ai.antigem.data.agent.team.teamWorkspace
import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.RuntimeEnvironmentType
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.MessageRole
import ai.antigem.protocol.acp.AcpClient
import ai.antigem.protocol.acp.AcpConnection
import ai.antigem.protocol.acp.AcpRpcException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal suspend fun AcpChatBackend.connect(
    id: String, executor: Executor, forPrompt: Boolean, requiredClient: AcpClient? = null,
): AcpClient? {
    val record = state(id).transcript
    if (record.provider.id != "agy") return connectSession(id, executor, forPrompt, requiredClient = requiredClient)
    val runtime = checkNotNull(runtimeForSession(id)) { "此 ACP 会话的原运行环境不可用。" }
    val key = agyTransportKey(runtime, selectedDirectory(record.conversation)).copy(localTeamChild = id.takeIf(::hasLocalTeamOwner))
    return agyTransportLocks.getOrPut(key) { Mutex() }.withLock {
        suspend fun attempt(includeUnverified: Boolean): AcpClient? {
            if (requiredClient != null && agyTransports[key]?.client !== requiredClient) return null
            val transport = getAgyTransport(runtime, key, retryRejected = true, includeUnverified = includeUnverified)
            transport.setupId = id
            return try {
                connectSession(id, executor, forPrompt, transport, requiredClient)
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
            if (requiredClient != null || rpcCode(failure) != -32000) throw failure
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
    requiredClient: AcpClient? = null,
): AcpClient? {
    val record = state(id).transcript
    val conversation = record.conversation
    val prepared = executor.client?.takeIf {
        it.isOpen && conversation.sessionId.isBlank() && executor.sharedAgy === shared &&
            (shared == null || shared.client === it)
    }
    if (requiredClient != null && prepared !== requiredClient) return null
    if (prepared == null && (record.provider.id == "agy" || !record.provider.usesManagedAgyAccount)) {
        change(id) { it.copy(transcript = it.transcript.copy(authentication = null)) }
    }
    val revision = if (prepared != null) executor.connectionRevision else ++executor.connectionRevision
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
    val client = prepared ?: if (shared != null) checkNotNull(shared.client).also { check(it.isOpen) } else {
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
                        retireTeamConnection(id, executor)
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
        } else if (prepared == null && !record.provider.usesManagedAgyAccount) refreshAgentAccount(id, executor, client)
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
        // A directory change can also require NEW. A reconnect may restore, never replace, an existing session.
        if (newNativeSession && !forPrompt) {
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
                // The complete setup snapshot follows any queued config from before the reply.
                // Only the same session's superseded config is dropped; newer pushes remain live.
                if (response["configOptions"] is JsonArray) {
                    executor.pendingSessionUpdates = executor.pendingSessionUpdates?.filterNot {
                        acpEnvelopeHasSession(it, returnedId) &&
                            it.obj("params")?.obj("update")?.text("sessionUpdate") == "config_option_update"
                    }
                }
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
            it.copy(
                connected = true,
                connecting = false,
                transcript = transcript.copy(
                conversation = transcript.conversation.copy(sessionId = sessionId),
                messages = transcript.retainTeamRows(transcript.messages.take(previousCount) + reconcileAcpHistory(
                    removeAcpSessionPlans(transcript.messages.drop(previousCount).filterNot { transcript.pendingTeamRows[it.id] == false }, executor.replayedPlanRemovals),
                    replay
                )),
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
                    deliver = { msg, mode -> acpDeliverTeamMessage(id, msg, mode) { binding.isLive() } },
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
        if (shared == null) {
            client.close()
            if (executor.client === client) executor.client = null
        }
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
