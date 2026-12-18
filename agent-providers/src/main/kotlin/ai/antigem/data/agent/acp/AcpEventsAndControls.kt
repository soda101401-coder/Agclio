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
import ai.antigem.data.local.RustPermissionManager
import ai.antigem.data.agent.agy.AgyNativeConfigKind
import ai.antigem.data.agent.agy.AgyNativeConfigManager
import ai.antigem.data.agent.agy.validateNativeAgyConfig
import ai.antigem.data.agent.opencode.OpenCodePreferences
import ai.antigem.data.agent.AgentChatControlBackend
import ai.antigem.data.agent.AgentCoalescingTask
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
import ai.antigem.data.agent.acp.AcpChatBackend.Companion.replaceLast

internal fun AcpChatBackend.agyStopOutcome(event: AgyNativeFeedbackLease.HookEvent): AgyNativeOutcome? {
    val nativeError = event.fields.opt("error")?.takeUnless { it == org.json.JSONObject.NULL }
    val errorValue = when (nativeError) {
        is String -> JsonPrimitive(nativeError)
        null -> null
        else -> runCatching { Json.parseToJsonElement(nativeError.toString()) }.getOrNull()
    }
    return AgyNativeOutcomeReader.stop(event.terminationReason, errorValue, event.observedAtMs)
}

internal fun AcpChatBackend.agyOutcomePhase(outcome: AgyNativeOutcome): AgentRunPhase = when (outcome.kind) {
    AgyFailureKind.CANCELLED -> AgentRunPhase.CANCELED
    AgyFailureKind.INTERRUPTED, AgyFailureKind.CONTEXT, AgyFailureKind.TOKEN_LIMIT -> AgentRunPhase.INTERRUPTED
    else -> AgentRunPhase.FAILED
}

internal fun AcpChatBackend.controlsImpl(conversationId: String) = stateOrNull(conversationId)?.let { state ->
    // Launch flags are managed in native settings, not session config options.
    state.mapControls(state.connected, allowAgySandboxMode = ai.antigem.data.local.LocalCliSandboxPrefs.isEnabled(app, ai.antigem.data.local.LocalCliSandboxAgent.AGY)).controls
}?.let { controls ->
    if (executionUnavailable(conversationId) == null) controls else controls.copy(canSend = false)
}

internal fun AcpChatBackend.selectModelImpl(conversationId: String, modelId: String) {
    val mapping = stateOrNull(conversationId)?.mapControls(false, allowAgySandboxMode = ai.antigem.data.local.LocalCliSandboxPrefs.isEnabled(app, ai.antigem.data.local.LocalCliSandboxAgent.AGY)) ?: return
    if (mapping.controls.models.none { it.id == modelId }) return
    val option = mapping.modelOption
    if (option == null) setLegacyOption(conversationId, true, modelId)
    else selectOption(conversationId, option, modelId)
}

internal fun AcpChatBackend.selectOptionImpl(conversationId: String, optionId: String, choiceId: String) {
    val state = stateOrNull(conversationId) ?: return
    val mapping = state.mapControls(false, allowAgySandboxMode = ai.antigem.data.local.LocalCliSandboxPrefs.isEnabled(app, ai.antigem.data.local.LocalCliSandboxAgent.AGY))
    if (optionId == LEGACY_MODE) {
        if (mapping.controls.options.any { it.id == optionId && it.choices.any { item -> item.id == choiceId } }) {
            setLegacyOption(conversationId, false, choiceId)
        }
        return
    }
    val value = mapping.values[optionId]?.get(choiceId) ?: return
    setOption(conversationId, optionId, value)
}

internal fun AcpChatBackend.answerApprovalImpl(conversationId: String, requestId: String, choiceId: String?) {
    val approval = stateOrNull(conversationId)?.approval ?: return
    if (approval.id == requestId) resolveApproval(conversationId, approval.request, choiceId)
}

internal fun AcpChatBackend.controlNotice(message: String) {
    ai.antigem.data.remote.DataUiBridge.showToast(message, true, false)
}

/** ACP session configuration is independent of the foreground prompt. */
internal fun AcpChatBackend.runControl(id: String, block: suspend (Executor, AcpClient) -> Unit) {
    scope.launch {
        val state = stateOrNull(id) ?: return@launch
        executionUnavailable(id)?.let { controlNotice(it); return@launch }
        if (state.transcript.provider.usesManagedAgyAccount && agyAuthBusy(state.transcript.runtimeId)) {
            controlNotice("AGY 正在登录或退出，请稍后重试。")
            return@launch
        }
        val executor = executors[id]
        val client = executor?.client?.takeIf { it.isOpen }
        if (executor == null || client == null || state.connecting || executor.restoring ||
            state.transcript.conversation.sessionId.isBlank()) {
            if (state.busy || state.connecting || executor?.turn?.isActive == true || executor?.steering?.isActive == true) {
                controlNotice("会话尚未准备好，请稍后修改设置。")
            } else {
                run(id) { owner, connected, _ ->
                    block(owner, connected)
                }
            }
            return@launch
        }
        val nativeId = state.transcript.conversation.sessionId
        try {
            checkAccount(id)
            if (executors[id] !== executor || executor.client !== client ||
                stateOrNull(id)?.transcript?.conversation?.sessionId != nativeId) {
                controlNotice("会话已变化，请重新选择设置。")
                return@launch
            }
            block(executor, client)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            controlNotice(failure.message ?: "ACP 设置未获确认。")
        }
    }
}

internal fun AcpChatBackend.setLegacyOptionImpl(id: String, model: Boolean, value: String) = runControl(id) { executor, client ->
    val current = state(id)
    val record = current.transcript
    val live = current.mapControls(false, allowAgySandboxMode = ai.antigem.data.local.LocalCliSandboxPrefs.isEnabled(app, ai.antigem.data.local.LocalCliSandboxAgent.AGY))
    val offered = if (model) live.modelOption == null && live.controls.models.any { it.id == value }
        else live.controls.options.any { it.id == LEGACY_MODE && it.choices.any { choice -> choice.id == value } }
    if (!offered) {
        controlNotice("原生配置已变化，请重新选择。")
        return@runControl
    }
    check(model || record.provider.id != "agy" || value != "auto" || ai.antigem.data.local.LocalCliSandboxPrefs.isEnabled(app, ai.antigem.data.local.LocalCliSandboxAgent.AGY)) {
        "AGY 自动模式需要终端沙箱，请在 AGY 权限设置中开启终端沙箱后再切换。"
    }
    val sessionId = record.conversation.sessionId
    val key = if (model) "models" else "modes"
    val selection = if (model) "currentModelId" else "currentModeId"
    if (model) client.setModel(sessionId, value) else client.setMode(sessionId, value)
    if (executors[id] !== executor || executor.client !== client) return@runControl
    change(id, persist = true) { state ->
        val transcript = state.transcript
        if (transcript.conversation.sessionId != sessionId) return@change state
        val setup = transcript.setup ?: return@change state
        val options = setup.obj(key) ?: return@change state
        val next = JsonObject(setup + (key to JsonObject(options + (selection to JsonPrimitive(value)))))
        state.copy(transcript = transcript.copy(setup = next, selectedMode = if (model) transcript.selectedMode else value))
    }
}

internal fun AcpChatBackend.setOptionImpl(id: String, configId: String, value: JsonPrimitive) = runControl(id) { executor, client ->
    val current = state(id)
    // Connection recovery and account checks can suspend. Reuse the current native mapping,
    // not an option that may have disappeared or changed type while the operation was queued.
    val nativeValue = current.mapControls(false, allowAgySandboxMode = ai.antigem.data.local.LocalCliSandboxPrefs.isEnabled(app, ai.antigem.data.local.LocalCliSandboxAgent.AGY)).values[configId]?.get(value.content)
    if (nativeValue != value) {
        controlNotice("原生配置已变化，请重新选择。")
        return@runControl
    }
    val sessionId = current.transcript.conversation.sessionId
    client.setConfigOption(sessionId, configId, value, onResponse = { result ->
        // Apply the native snapshot before subsequent session/update notifications.
        withContext(Dispatchers.Main.immediate) {
            if (executors[id] === executor && executor.client === client &&
                stateOrNull(id)?.transcript?.conversation?.sessionId == sessionId) {
                val setup = state(id).transcript.setup.updatedAcpConfigOptions(result)
                if (setup == null) {
                    controlNotice("ACP 设置已提交，原生配置状态暂未确认。")
                } else {
                    change(id, persist = true) {
                        it.copy(transcript = it.transcript.copy(setup = setup, selectedMode = setup.nativeMode()))
                    }
                }
            }
        }
    })
}

internal fun AcpChatBackend.resolveApprovalImpl(id: String, request: JsonObject, optionId: String?) {
    val current = stateOrNull(id) ?: return
    val approval = current.approval?.takeIf { it.request === request } ?: return
    if (localTeamOwner(id)?.active?.invoke() == false) {
        approval.reply.complete(permissionResult(null))
        return
    }
    if (current.transcript.provider.id == "agy" &&
        (executors[id]?.let { ownsInteraction(it, current, approval.nativeSessionId) } != true ||
            executionUnavailable(id) != null || agyAuthBusy(current.transcript.runtimeId))) {
        approval.reply.complete(permissionResult(null))
        return
    }
    val options = approval.request.obj("params")?.get("options") as? JsonArray
    if (optionId == null || options.orEmpty().filterIsInstance<JsonObject>().any { it.str("optionId") == optionId }) {
        approval.reply.complete(permissionResult(optionId)).let { accepted ->
            if (accepted && (optionId == null || options.orEmpty().filterIsInstance<JsonObject>().any {
                it.str("optionId") == optionId && it.str("kind").orEmpty().startsWith("reject_")
            })) localTeamOwner(id)?.permissionRejected = true
        }
    }
}

internal fun AcpChatBackend.cancelApprovals(id: String, nativeSessionId: String? = null) {
    stateOrNull(id)?.approvals?.filter { nativeSessionId == null || it.nativeSessionId == nativeSessionId }
        ?.forEach { it.reply.complete(permissionResult(null)) }
    stateOrNull(id)?.elicitations?.filter { nativeSessionId == null || it.nativeSessionId == nativeSessionId }
        ?.forEach { it.reply.complete(elicitationResult("cancel")) }
}

/** Startup preferences are global; native files belong to their own runtime. */
internal fun AcpChatBackend.agySessions(runtimeId: String? = null): List<SessionState> =
    sessions.value.values.filter {
        it.transcript.provider.id == "agy" && (runtimeId == null || it.transcript.runtimeId == runtimeId)
    }

internal fun AcpChatBackend.canReloadAgyPermissionsImpl(runtimeId: String? = null): Boolean = !agyAuthBusy(runtimeId) &&
    agySessions(runtimeId).none {
        it.busy || it.connecting || it.generating || it.approvals.isNotEmpty() ||
            it.elicitations.isNotEmpty() || it.runSnapshot().phase.isActive ||
            it.runSnapshot().allTasksIdle == false
    }

internal fun AcpChatBackend.reloadAgyPermissionsImpl(fullAccess: Boolean? = null, runtimeId: String? = null): Boolean {
    val target = if (fullAccess != null) null else runtimeId
    if (!canReloadAgyPermissions(target)) return false
    if (fullAccess != null) AcpPreferences.get(app).agyFullAccess = fullAccess
    val affected = agySessions(target)
    val connected = affected.filter { it.connected }.map { it.transcript.conversation.id }
    closeAgyTransports(target)
    affected.forEach { disconnect(it.transcript.conversation.id) }
    connected.forEach { ensureConnected(it) }
    if (AcpPreferences.get(app).selection(AgentKind.AGY) == "acp" && connected.isEmpty()) {
        if (target == null) prepareAgyConnection()
        else RuntimeEnvironments.byId(app, target)?.let { runtime ->
            if (executionUnavailable(runtime) == null) warmAgyTransport(runtime, "")
        }
    }
    return true
}

internal fun AcpChatBackend.ownsInteraction(executor: Executor, state: SessionState, nativeSessionId: String?): Boolean {
    if (nativeSessionId.isNullOrBlank()) return false
    val projection = executor.subagents
    return if (state.transcript.provider.id == "agy")
        projection?.registry?.owns(nativeSessionId) == true
    else nativeSessionId == state.transcript.conversation.sessionId
}

internal suspend fun AcpChatBackend.requestApproval(id: String, executor: Executor, revision: Long, request: JsonObject,
    registered: () -> Unit = {}): JsonObject {
    val reply = CompletableDeferred<JsonObject>()
    val approval = Approval(request, reply)
    return try {
        val accepted = withContext(Dispatchers.Main.immediate) {
            val current = stateOrNull(id)
            val accepted = if (executors[id] !== executor || executor.connectionRevision != revision || current == null ||
                localTeamOwner(id)?.active?.invoke() == false ||
                !ownsInteraction(executor, current, approval.nativeSessionId) ||
                (current.transcript.provider.id == "agy" && (executionUnavailable(id) != null || agyAuthBusy(current.transcript.runtimeId)))
            ) false
            else {
                // Native launch policy is evaluated by the CLI. Any request it still
                // emits is a real approval and must remain visible to the user.
                flushBufferedAcpChunks(id, executor, resetWindow = true)
                change(id) { it.copy(approvals = it.approvals + approval) }
                true
            }
            registered()
            accepted
        }
        if (!accepted) permissionResult(null) else reply.await()
    } finally {
        withContext(Dispatchers.Main.immediate + kotlinx.coroutines.NonCancellable) {
            change(id) { it.copy(approvals = it.approvals.filterNot { pending -> pending === approval }) }
        }
    }
}

internal suspend fun AcpChatBackend.requestElicitation(id: String, executor: Executor, revision: Long, request: JsonObject,
    registered: () -> Unit = {}): JsonObject {
    val params = request.obj("params") ?: return elicitationResult("cancel")
    val form = AcpElicitationForm.parse(params)
    val urlRequest = AcpUrlElicitation.parse(params)
    if (form == null && urlRequest == null) return elicitationResult("decline")
    val requestScopeId = params["requestId"]
    val pending = withContext(Dispatchers.Main.immediate) {
        val record = stateOrNull(id)?.transcript
        val scopeSession = if (requestScopeId != null) {
            val client = executor.client ?: executor.sharedAgy?.client
            client?.pendingRequestScope(requestScopeId)?.second ?: record?.conversation?.sessionId
        } else null
        Elicitation(form, CompletableDeferred(), nativeSessionId =
            (params["sessionId"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: scopeSession,
            urlRequest = urlRequest, agentName = record?.provider?.name.orEmpty(),
            requestScopeId = requestScopeId, connectionRevision = revision)
    }
    return try {
        val accepted = withContext(Dispatchers.Main.immediate) {
            val current = stateOrNull(id)
            val accepted = if (executors[id] !== executor || executor.connectionRevision != revision ||
                current == null ||
                (pending.requestScopeId == null && !ownsInteraction(executor, current, pending.nativeSessionId)) ||
                executionUnavailable(id) != null ||
                (current.transcript.provider.usesManagedAgyAccount && agyAuthBusy(current.transcript.runtimeId)) ||
                current.elicitations.size >= 16) false
            else {
                flushBufferedAcpChunks(id, executor, resetWindow = true)
                change(id) { it.copy(elicitations = it.elicitations + pending) }
                true
            }
            registered()
            accepted
        }
        if (!accepted) elicitationResult("cancel") else pending.reply.await()
    } finally {
        withContext(Dispatchers.Main.immediate + NonCancellable) {
            change(id) { it.copy(elicitations = it.elicitations.filterNot { item -> item === pending }) }
        }
    }
}

internal fun AcpChatBackend.answerElicitationImpl(conversationId: String, requestId: String, action: String, content: JsonObject? = null): Boolean {
    val current = stateOrNull(conversationId) ?: return false
    val pending = current.elicitations.firstOrNull()?.takeIf { it.id == requestId } ?: return false
    val executor = executors[conversationId]
    val ownsRequest = executor != null && executor.connectionRevision == pending.connectionRevision &&
        if (pending.requestScopeId != null) {
            // Before initialization has returned, the dedicated connection has
            // already checked the RPC scope at admission.
            (executor.client ?: executor.sharedAgy?.client)?.let {
                it.pendingRequestScope(pending.requestScopeId) != null
            } ?: true
        } else ownsInteraction(executor, current, pending.nativeSessionId)
    if (executionUnavailable(conversationId) != null ||
        (current.transcript.provider.usesManagedAgyAccount && agyAuthBusy(current.transcript.runtimeId)) ||
        !ownsRequest || pending.reply.isCompleted) {
        pending.reply.complete(elicitationResult("cancel"))
        return false
    }
    if (action !in setOf("accept", "decline", "cancel")) return false
    if (action == "accept") {
        val url = pending.urlRequest
        if (url != null) {
            if (content != null) return false
            try {
                // Only the user's explicit consent reaches this branch.
                // Never load authorization pages inside the app.
                app.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,
                    android.net.Uri.parse(url.url))
                    .addCategory(android.content.Intent.CATEGORY_BROWSABLE)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: Exception) {
                controlNotice("无法打开外部浏览器，请重试或取消。")
                return false
            }
        } else if (content == null || pending.form?.accepts(content) != true) return false
    }
    return pending.reply.complete(elicitationResult(action, content))
}

private const val ACP_CHUNK_COALESCE_MS = 50L

private data class BufferedAcpChunk(
    val envelope: JsonObject,
    val update: JsonObject,
    val targetMessageId: String,
    val kind: String,
)

private class AcpChunkCoalescer(
    backend: AcpChatBackend,
    id: String,
    executor: Executor,
) {
    val pending = ArrayList<BufferedAcpChunk>()
    var lastMessageId: String? = null
    var lastChunkKind: String? = null
    val task = AgentCoalescingTask(
        scope = backend.scope,
        context = Dispatchers.Main.immediate,
        intervalMs = ACP_CHUNK_COALESCE_MS,
        action = { backend.flushBufferedAcpChunks(id, executor) },
    )
}

private val acpChunkCoalescers = java.util.WeakHashMap<Executor, AcpChunkCoalescer>()

internal fun AcpChatBackend.flushBufferedAcpChunks(id: String, executor: Executor, resetWindow: Boolean = false) {
    val coalescer = acpChunkCoalescers[executor] ?: return
    if (resetWindow) {
        coalescer.task.cancel()
        coalescer.lastChunkKind = null
    }
    if (coalescer.pending.isEmpty()) return
    val batch = coalescer.pending.toList()
    coalescer.pending.clear()
    val knownChild: (String) -> Boolean = { childId -> executor.subagents?.registry?.child(childId) != null }
    change(id) { state ->
        val transcript = state.transcript
        val sessionId = transcript.conversation.sessionId
        val matching = batch.filter { acpEnvelopeHasSession(it.envelope, sessionId) }
        if (matching.isEmpty()) return@change state
        var mutableMessages: MutableList<ChatMessage>? = null
        var finalizedTargetTouched = false
        for (item in matching) {
            val currentMessages = mutableMessages ?: transcript.messages
            val idx = currentMessages.indexOfLast { it.id == item.targetMessageId && it.role == MessageRole.ASSISTANT }
            if (idx >= 0) {
                val original = currentMessages[idx]
                if (!original.isStreaming) finalizedTargetTouched = true
                val reduced = reduceMessage(original.copy(isStreaming = true), item.update, knownChild, transcript.provider.id)
                    .copy(isStreaming = original.isStreaming)
                if (reduced != original) {
                    val list = mutableMessages ?: transcript.messages.toMutableList().also { mutableMessages = it }
                    list[idx] = reduced
                }
            }
        }
        val messages = mutableMessages ?: transcript.messages
        val next = transcript.copy(
            messages = messages,
            updates = recentAcpUpdates(transcript.updates + matching.map { it.envelope }),
        )
        val now = android.os.SystemClock.elapsedRealtime()
        if (messages !== transcript.messages && (finalizedTargetTouched || !state.generating || now - executor.lastCheckpoint >= 3_000)) {
            executor.lastCheckpoint = now
            transcriptStore.save(next)
        }
        val lastKind = matching.last().kind
        val foreground = state.generating && (transcript.provider.id != "agy" || acpHasForegroundAssistant(messages))
        val phase = if (foreground && !executor.restoring && !state.turnPhase.isTerminal) {
            when (lastKind) {
                "agent_thought_chunk" -> AgentRunPhase.THINKING
                "agent_message_chunk" -> AgentRunPhase.GENERATING
                else -> state.turnPhase
            }
        } else state.turnPhase
        val liveRootUpdate = transcript.provider.id == "agy" && !executor.restoring
        state.copy(
            transcript = next,
            turnPhase = phase,
            nativeActivityAtMs = if (liveRootUpdate) System.currentTimeMillis() else state.nativeActivityAtMs,
        )
    }
}

internal fun AcpChatBackend.update(id: String, executor: Executor, envelope: JsonObject) {
    if (envelope.str("method") == "elicitation/complete") {
        flushBufferedAcpChunks(id, executor, resetWindow = true)
        controlNotice("外部网页交互已完成。")
        return
    }
    if (envelope.str("method") == "auth/status_update") {
        executor.authRevision++
        envelope.obj("params")?.let { updateAuth(id, it) }
        val record = stateOrNull(id)?.transcript
        val observed = record?.authentication
        if (record?.accountIdentity != null && observed != null &&
            (observed.str("state") == "unauthenticated" ||
                accountIdentity(observed, record.provider.id == "agy")?.let { it != record.accountIdentity } == true)
        ) {
            executor.client?.close()
            executor.client = null
        }
    }
    val params = envelope.obj("params")
    val update = params?.obj("update")
    val nativeSession = params?.str("sessionId")
    if (envelope.str("method") == "session/update" && update != null && nativeSession != null &&
        (update.str("sessionUpdate") == "tool_call" || update.str("sessionUpdate") == "tool_call_update") &&
        executor.client?.isOpen == true && !executor.restoring &&
        executor.pendingLiveSessionUpdates == null && executor.pendingSessionUpdates == null) {
        change(id) { state ->
            val record = state.transcript
            if (record.provider.id != "agy" || record.accountIdentity == null ||
                record.authentication?.let { accountIdentity(it, true) } != record.accountIdentity ||
                record.runtimeId != executor.runtime?.id || AuthPreferences.currentRemoteMode ||
                (nativeSession != record.conversation.sessionId && executor.subagents?.registry?.child(nativeSession) == null)) state
            else state.copy(nativeMcpCalls = observeAgyMcpUpdate(state.nativeMcpCalls, nativeSession, update, System.currentTimeMillis()))
        }
    }
    // Child identity and messages must be reduced on arrival, before the
    // root setup buffer; announcements must precede later child requests.
    if (executor.subagents?.accept(envelope) == true) {
        if (executor.pendingLiveSessionUpdates == null && !executor.restoring) publishSubagents(id, executor)
        return
    }
    if (envelope.str("method") == "session/update" && executor.pendingLiveSessionUpdates != null) {
        executor.pendingLiveSessionUpdates?.add(envelope)
        return
    }
    if (envelope.str("method") == "session/update" && executor.pendingSessionUpdates != null) {
        // Session setup may emit usage/config updates before returning its ID.
        // Keep them separate until the replacement session actually succeeds.
        executor.pendingSessionUpdates = stageAcpSetupUpdate(executor.pendingSessionUpdates.orEmpty(), envelope)
        return
    }
    val incomingKind = update?.str("sessionUpdate")
    if (envelope.str("method") == "session/update" && update != null && !executor.restoring &&
        (incomingKind == "agent_message_chunk" || incomingKind == "agent_thought_chunk")) {
        val currentState = stateOrNull(id)
        if (currentState != null) {
            val transcript = currentState.transcript
            val sessionId = transcript.conversation.sessionId
            if (!acpEnvelopeHasSession(envelope, sessionId)) return
            val toolOwner = if (transcript.provider.id == "agy")
                acpToolUpdateOwnerIndex(transcript.messages, update, transcript.previousMessageCount) else -1
            val foreground = currentState.generating && (transcript.provider.id != "agy" ||
                acpHasForegroundAssistant(transcript.messages))
            val target = transcript.messages.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT && it.isStreaming }
            if (foreground && toolOwner < 0 && target != null) {
                transcriptStore.append(id, envelope)
                val coalescer = acpChunkCoalescers.getOrPut(executor) { AcpChunkCoalescer(this, id, executor) }
                val desiredPhase = if (incomingKind == "agent_thought_chunk") AgentRunPhase.THINKING else AgentRunPhase.GENERATING
                val isFirstOrPhaseChange = coalescer.lastMessageId != target.id ||
                    coalescer.lastChunkKind != incomingKind ||
                    (!currentState.turnPhase.isTerminal && currentState.turnPhase != desiredPhase)
                coalescer.lastMessageId = target.id
                coalescer.lastChunkKind = incomingKind
                coalescer.pending.add(BufferedAcpChunk(envelope, update, target.id, incomingKind))
                if (isFirstOrPhaseChange) {
                    coalescer.task.cancel()
                    flushBufferedAcpChunks(id, executor)
                } else {
                    coalescer.task.schedule()
                }
                return
            }
        }
    }
    flushBufferedAcpChunks(id, executor, resetWindow = true)
    change(id) { state ->
        val transcript = state.transcript
        val sessionId = transcript.conversation.sessionId
        if (envelope.str("method") == "session/update" && !acpEnvelopeHasSession(envelope, sessionId)) return@change state
        val setup = when (update?.str("sessionUpdate")) {
            "config_option_update" -> transcript.setup.updatedAcpConfigOptions(update) ?: transcript.setup
            "current_mode_update" -> {
                val mode = update.str("currentModeId")
                val modes = transcript.setup?.obj("modes")
                if (mode != null && modes != null) JsonObject(transcript.setup.orEmpty() +
                    ("modes" to JsonObject(modes + ("currentModeId" to JsonPrimitive(mode)))))
                else transcript.setup
            }
            else -> transcript.setup
        }
        val conversation = if (update?.str("sessionUpdate") == "session_info_update") {
            transcript.conversation.copy(
                title = update.str("title")?.takeIf { it.isNotBlank() } ?: transcript.conversation.title,
                updatedAt = update.str("updatedAt")?.let {
                    runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull()
                } ?: transcript.conversation.updatedAt
            )
        } else transcript.conversation
        val knownChild: (String) -> Boolean = { childId -> executor.subagents?.registry?.child(childId) != null }
        val planRemoval = update?.acpRemovedPlanId()
        if (executor.restoring && update != null) {
            planRemoval?.let { executor.replayedPlanRemovals.add(it) }
            replay(id, executor.replay, update, transcript.provider.id == "agy", transcript.provider.id, knownChild = knownChild)
        }
        val toolOwner = if (!executor.restoring && transcript.provider.id == "agy" && update != null)
            acpToolUpdateOwnerIndex(transcript.messages, update, transcript.previousMessageCount) else -1
        // The run job also includes account checks and attachment preparation.
        // Only an actual streaming assistant message owns a foreground AGY update.
        val foreground = state.generating && (transcript.provider.id != "agy" ||
            acpHasForegroundAssistant(transcript.messages))
        val messages = when {
            executor.restoring || update == null -> transcript.messages
            update.str("sessionUpdate") == "plan_removed" -> if (planRemoval == null) transcript.messages
                else removeAcpSessionPlans(transcript.messages, setOf(planRemoval), transcript.previousMessageCount)
            toolOwner >= 0 -> transcript.messages.toMutableList().apply {
                val original = this[toolOwner]
                this[toolOwner] = reduceMessage(original.copy(isStreaming = true), update, knownChild, transcript.provider.id)
                    .copy(isStreaming = original.isStreaming)
            }
            foreground -> reduce(transcript.messages, update, knownChild, transcript.provider.id)
            transcript.provider.id == "agy" && (!state.connecting || executor.client?.isOpen == true) &&
                update.str("sessionUpdate") in setOf("agent_message_chunk", "agent_thought_chunk", "tool_call", "tool_call_update", "plan", "plan_update") -> {
                // AGY can report background work after the foreground prompt has ended.
                // Do not reopen or overwrite its completed prompt/usage.
                val last = transcript.messages.lastOrNull()
                val existing = last?.takeIf { it.role == MessageRole.ASSISTANT && it.id == executor.backgroundMessageId }
                val target = existing ?: ChatMessage(
                    conversationId = id,
                    role = MessageRole.ASSISTANT,
                    content = "",
                    nativeTurnId = acpNextAssistantTurnId(id, transcript.messages),
                )
                executor.backgroundMessageId = target.id
                val next = reduceMessage(target.copy(isStreaming = true), update, knownChild, transcript.provider.id).copy(isStreaming = false)
                if (existing == null) transcript.messages + next else transcript.messages.dropLast(1) + next
            }
            else -> transcript.messages
        }
        transcriptStore.append(id, envelope)
        val selectedMode = when (update?.str("sessionUpdate")) {
            "config_option_update" -> if (update["configOptions"] is JsonArray) setup?.nativeMode() else transcript.selectedMode
            "current_mode_update" -> if (update.str("currentModeId") != null) setup?.nativeMode() else transcript.selectedMode
            else -> transcript.selectedMode
        }
        val next = transcript.copy(conversation = conversation, setup = setup, selectedMode = selectedMode,
            messages = messages, updates = recentAcpUpdates(transcript.updates + envelope),
            contextUsageAtMs = if (update?.str("sessionUpdate") == "usage_update") System.currentTimeMillis() else transcript.contextUsageAtMs)
        val now = android.os.SystemClock.elapsedRealtime()
        val updateType = update?.str("sessionUpdate")
        if (conversation != transcript.conversation || setup != transcript.setup || selectedMode != transcript.selectedMode ||
            updateType == "available_commands_update" || updateType == "usage_update" ||
            (messages !== transcript.messages && (!state.generating || now - executor.lastCheckpoint >= 3_000))) {
            executor.lastCheckpoint = now
            transcriptStore.save(next)
        }
        val phase = if (foreground && !executor.restoring && !state.turnPhase.isTerminal) {
            when (update?.str("sessionUpdate")) {
                "agent_thought_chunk" -> AgentRunPhase.THINKING
                "agent_message_chunk" -> AgentRunPhase.GENERATING
                "tool_call", "tool_call_update" -> when (update?.str("kind")) {
                    "read" -> AgentRunPhase.READING
                    "edit", "delete", "move" -> AgentRunPhase.EDITING
                    "search", "fetch" -> AgentRunPhase.SEARCHING
                    "execute" -> AgentRunPhase.RUNNING_COMMAND
                    else -> AgentRunPhase.GENERATING
                }
                else -> state.turnPhase
            }
        } else state.turnPhase
        val liveRootUpdate = transcript.provider.id == "agy" && !executor.restoring &&
            envelope.str("method") == "session/update"
        val updateKind = update?.str("sessionUpdate")
        val nativeTools = if (liveRootUpdate && updateKind in setOf("tool_call", "tool_call_update")) {
            val toolId = update?.str("toolCallId")
            if (toolId == null) state.nativeRootTools else when (update?.str("status")) {
                "in_progress" -> state.nativeRootTools + (toolId to
                    (update.str("kind") ?: state.nativeRootTools[toolId]
                        ?: messages.asReversed().firstNotNullOfOrNull { msg ->
                            msg.toolCalls.firstOrNull { it.id == toolId }?.let {
                                if (it.toolType == ToolType.BASH) "execute" else "unknown"
                            }
                        } ?: "unknown"))
                "completed", "failed", "cancelled", "canceled" -> state.nativeRootTools - toolId
                else -> state.nativeRootTools
            }
        } else state.nativeRootTools
        val (retry, compaction) = if (transcript.provider.id == "opencode" && foreground &&
            !executor.restoring && !state.turnPhase.isTerminal && acpHasForegroundAssistant(transcript.messages))
            projectOpenCodeAcpActivity(state.openCodeRetry, state.openCodeCompactionId, update)
        else state.openCodeRetry to state.openCodeCompactionId
        val compactionCompleted = state.openCodeCompactionId != null && compaction == null &&
            update?.obj("_meta")?.obj("opencode/compaction")?.text("status") == "completed"
        state.copy(transcript = next, turnPhase = phase, nativeRootTools = nativeTools,
            openCodeRetry = retry, openCodeCompactionId = compaction,
            openCodeCompactionCount = if (compactionCompleted) state.openCodeCompactionCount + 1 else state.openCodeCompactionCount,
            lastOpenCodeCompaction = if (compactionCompleted) ContextCompactionRecord(timestampMs = System.currentTimeMillis()) else state.lastOpenCodeCompaction,
            nativeActivityAtMs = if (liveRootUpdate && updateKind in setOf(
                "agent_message_chunk", "agent_thought_chunk", "tool_call", "tool_call_update", "plan", "plan_update", "plan_removed"))
                System.currentTimeMillis() else state.nativeActivityAtMs)
    }
}

/** Read-only, connection-local observations. Never register a child from a hook. */
internal fun AcpChatBackend.startNativeHookObservation(id: String, executor: Executor, revision: Long,
    root: String, runtimeId: String) {
    val lease = executor.sharedAgy?.feedback ?: return
    val account = stateOrNull(id)?.transcript?.accountIdentity ?: return
    executor.feedbackJob = scope.launch {
        try {
            while (executors[id] === executor && executor.connectionRevision == revision &&
                executor.client?.isOpen == true) {
                val events = lease.readHooks()
                val current = stateOrNull(id) ?: break
                val record = current.transcript
                if (executors[id] !== executor || executor.connectionRevision != revision ||
                    record.conversation.sessionId != root || record.accountIdentity != account ||
                    record.authentication?.let { accountIdentity(it, true) } != account ||
                    AuthPreferences.currentRemoteMode || executor.runtime?.id != runtimeId ||
                    record.runtimeId != runtimeId || !AgyNativeFeedbackLease.hooksEnabled(app, runtimeId)) break
                val known = current.nativeChildren.filter { it.connected }.map { it.sessionId }.toSet() + root
                val accepted = events.filter { it.nativeSessionId in known &&
                    (it.fields.opt("rootConversationId") as? String)?.let { value -> value == root } != false }
                val merged = (current.nativeHookEvents + accepted).distinctBy { it.sequence }
                    .sortedBy { it.sequence }.takeLast(48)
                val fresh = accepted.lastOrNull()?.observedAtMs?.let {
                    System.currentTimeMillis() - it in 0L..30_000L
                } == true
                if (merged.map { it.sequence } != current.nativeHookEvents.map { it.sequence } ||
                    fresh != current.nativeHooksLive) {
                    val seen = current.nativeHookEvents.map { it.sequence }.toSet()
                    val latestRoot = merged.lastOrNull { it.nativeSessionId == root &&
                        it.event in setOf("PreInvocation", "PostInvocation", "Stop") }
                    val outcome = latestRoot?.takeIf { fresh && it.event == "Stop" && it.sequence !in seen &&
                        it.observedAtMs >= current.nativeActivityAtMs && System.currentTimeMillis() - it.observedAtMs in 0L..30_000L }
                        ?.let { agyStopOutcome(it) }
                    flushBufferedAcpChunks(id, executor, resetWindow = true)
                    change(id) { state -> state.copy(nativeHookEvents = merged, nativeHooksLive = fresh,
                        error = outcome?.takeUnless { it.kind == AgyFailureKind.CANCELLED }?.notice() ?: state.error,
                        turnPhase = if (outcome == null || state.generating) state.turnPhase
                            else agyOutcomePhase(outcome)) }
                }
                delay(750)
            }
        } finally {
            if (executors[id] === executor && executor.connectionRevision == revision) {
                change(id) { it.copy(nativeHooksLive = false) }
            }
        }
    }
}

internal fun AcpChatBackend.newSubagentProjection(id: String, rootId: String, setup: AcpChildSetup) =
    AcpSubagentProjection(rootId, setup, onChildCancelled = { childId -> cancelApprovals(id, childId) },
        resumeChildren = if (setup == AcpChildSetup.RESUME) executors[id]?.cachedChildren.orEmpty() else emptyList(),
        resumeDirected = if (setup == AcpChildSetup.RESUME) executors[id]?.cachedDirected.orEmpty() else emptyList()
    ) { sessionId, history, event, startNew ->
        replay(sessionId, history, event, routeNativeTools = true, providerId = state(id).transcript.provider.id, startNew = startNew,
            knownChild = { childId -> executors[id]?.subagents?.registry?.child(childId) != null })
    }

internal fun AcpChatBackend.publishSubagents(id: String, executor: Executor) {
    val projection = executor.subagents ?: return
    val children = retainAcpChildHistory(executor.cachedChildren, projection.snapshot())
    val directed = retainAcpDirectedHistory(executor.cachedDirected, projection.rootDirectedMessages())
    flushBufferedAcpChunks(id, executor, resetWindow = true)
    change(id) { state ->
        state.copy(nativeChildren = children, nativeSessionMessages = directed,
            transcript = state.transcript.copy(
                nativeChildrenHistory = children.map { it.disconnected() },
                nativeDirectedHistory = directed,
            ))
    }
    // Coalesce bursty stream updates using the existing atomic transcript
    // store. Normal disconnect/turn completion also flushes the snapshot.
    if (executor.childCheckpoint?.isActive != true) {
        executor.childCheckpoint = scope.launch {
            delay(1_000)
            if (executors[id] === executor) stateOrNull(id)?.transcript?.let(transcriptStore::save)
        }
    }
}

internal fun AcpChatBackend.replay(id: String, history: MutableList<ChatMessage>, update: JsonObject, routeNativeTools: Boolean,
    providerId: String, startNew: Boolean = false, knownChild: (String) -> Boolean = { false }) {
    if (routeNativeTools) {
        val owner = acpToolUpdateOwnerIndex(history, update, 0)
        if (owner >= 0) {
            val original = history[owner]
            history[owner] = reduceMessage(original.copy(isStreaming = true), update, knownChild, providerId)
                .copy(isStreaming = original.isStreaming)
            return
        }
    }
    val type = update.str("sessionUpdate")
    if (type == "plan_removed") {
        val planId = update.acpRemovedPlanId() ?: return
        val filtered = removeAcpSessionPlans(history, setOf(planId))
        if (filtered !== history) {
            history.clear()
            history.addAll(filtered)
        }
        return
    }
    val role = when (type) {
        "user_message_chunk" -> MessageRole.USER
        "agent_message_chunk", "agent_thought_chunk", "tool_call", "tool_call_update", "plan", "plan_update" -> MessageRole.ASSISTANT
        else -> return
    }
    if (startNew || history.lastOrNull()?.role != role) {
        val turnId = if (role == MessageRole.ASSISTANT) acpNextAssistantTurnId(id, history) else null
        history += ChatMessage(
            conversationId = id,
            role = role,
            content = "",
            isStreaming = role == MessageRole.ASSISTANT,
            nativeTurnId = turnId,
        )
    }
    if (role == MessageRole.USER) {
        val last = history.last()
        val text = update.obj("content")?.str("text").orEmpty()
        history[history.lastIndex] = last.copy(content = last.content + text)
    } else {
        // A verified resume may update an already stored assistant message.
        history[history.lastIndex] = reduceMessage(history.last().copy(isStreaming = true), update, knownChild, providerId)
    }
}

internal fun AcpChatBackend.reduce(messages: List<ChatMessage>, event: JsonObject, knownChild: (String) -> Boolean, providerId: String): List<ChatMessage> =
    messages.replaceLast { message -> reduceMessage(message, event, knownChild, providerId) }

internal fun AcpChatBackend.reduceMessage(message: ChatMessage, event: JsonObject, knownChild: (String) -> Boolean, providerId: String): ChatMessage {
    if (message.role != MessageRole.ASSISTANT || !message.isStreaming) return message
    val text = event.obj("content")?.str("text").orEmpty()
    val updated = when (event.str("sessionUpdate")) {
        "agent_message_chunk" -> if (text.isEmpty()) message else message.copy(
            content = message.content + text,
            nativeEventId = event.string("messageId")?.takeIf {
                providerId == "agy" && ai.antigem.protocol.acp.isAgyForkStepId(it)
            } ?: message.nativeEventId,
        )
        "agent_thought_chunk" -> if (text.isEmpty()) message else message.copy(thoughtText = message.thoughtText.orEmpty() + text)
        "tool_call", "tool_call_update" -> {
            val id = event.str("toolCallId") ?: return message
            val old = message.toolCalls.find { it.id == id }
            val title = event.str("title") ?: old?.actionTitle ?: old?.name ?: "ACP"
            val status = when (event.str("status")) {
                "completed" -> "SUCCESS"
                "failed" -> "FAILED"
                "pending" -> "QUEUED"
                "in_progress" -> "RUNNING"
                null -> old?.status ?: "QUEUED"
                else -> "UNKNOWN"
            }
            val input = event["rawInput"]?.takeUnless { it == JsonNull }
            val raw = event.obj("rawOutput")
            val output = acpToolDisplayOutput(event, old?.output)
            val type = when (event.str("kind")) {
                "execute" -> ToolType.BASH
                "read" -> ToolType.VIEW_FILE
                "edit", "delete", "move" -> ToolType.EDIT_FILE
                "search" -> ToolType.GREP_SEARCH
                "fetch" -> ToolType.READ_URL
                else -> old?.toolType ?: ToolType.UNKNOWN
            }
            val args = input as? JsonObject
            val command = args?.str("command") ?: args?.str("CommandLine").takeIf { providerId == "agy" }
            val tool = projectAcpToolMetadata(ToolCall(id = id, name = old?.name ?: title, toolType = type,
                command = command ?: input?.toString() ?: old?.command ?: title,
                status = status, output = output,
                exitCode = (raw?.get("exitCode") as? JsonPrimitive)?.content?.toIntOrNull() ?: old?.exitCode,
                inputRaw = input?.toString() ?: old?.inputRaw,
                interactionType = "acp"), old, event, providerId)
            if (old == tool) message else message.copy(toolCalls = if (old == null) message.toolCalls + tool
                else message.toolCalls.map { if (it.id == id) tool else it })
        }
        else -> message
    }
    return projectAcpBlocks(message, updated, event, knownChild, providerId)
}
