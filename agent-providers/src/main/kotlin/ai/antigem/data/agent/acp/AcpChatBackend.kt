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

/** Application-owned ACP sessions. UI navigation only changes which session is displayed. */
class AcpChatBackend private constructor(private val app: Application) : AgentChatControlBackend {
    @Serializable
    data class Transcript(
        val conversation: Conversation,
        val provider: AcpProvider,
        val messages: List<ChatMessage> = emptyList(),
        val initialization: JsonObject? = null,
        val setup: JsonObject? = null,
        val authentication: JsonObject? = null,
        val accountIdentity: String? = null,
        val updates: List<JsonObject> = emptyList(),
        val turnResults: List<JsonObject> = emptyList(),
        val runtimeId: String? = null,
        val nativeSessionDirectory: String? = null,
        val previousMessageCount: Int = 0,
        val continuationPending: Boolean = false,
        val selectedMode: String? = null,
        val agyDisabledTools: List<String>? = null,
        val contextUsageAtMs: Long = 0L,
        val nativeChildrenHistory: List<AcpNativeChildSession> = emptyList(),
        val nativeDirectedHistory: List<AcpSessionMessage> = emptyList(),
    )

    data class Approval(val request: JsonObject, val reply: CompletableDeferred<JsonObject>, val id: String = UUID.randomUUID().toString()) {
        val nativeSessionId: String?
            get() = ((request["params"] as? JsonObject)?.get("sessionId") as? JsonPrimitive)
                ?.takeIf { it.isString }?.content
    }
    data class Elicitation(val form: AcpElicitationForm?, val reply: CompletableDeferred<JsonObject>,
        val id: String = UUID.randomUUID().toString(), val nativeSessionId: String? = null,
        val urlRequest: AcpUrlElicitation? = null, val agentName: String = "",
        val requestScopeId: JsonElement? = null, val connectionRevision: Long = 0)
    data class SessionState(
        val transcript: Transcript,
        val busy: Boolean = false,
        val generating: Boolean = false,
        val connecting: Boolean = false,
        val connected: Boolean = false,
        val canSteer: Boolean = false,
        val error: String? = null,
        val approvals: List<Approval> = emptyList(),
        val turnPhase: AgentRunPhase = AgentRunPhase.IDLE,
        val elicitations: List<Elicitation> = emptyList(),
        val nativeChildren: List<AcpNativeChildSession> = transcript.nativeChildrenHistory.map { it.disconnected() },
        val nativeSessionMessages: List<AcpSessionMessage> = transcript.nativeDirectedHistory,
        val nativeHookEvents: List<AgyNativeFeedbackLease.HookEvent> = emptyList(),
        val nativeHooksLive: Boolean = false,
        val nativeMcpCalls: List<AgyNativeMcpCall> = emptyList(),
        val nativeRootTools: Map<String, String> = emptyMap(),
        val nativeActivityAtMs: Long = 0L,
        val openCodeRetry: JsonObject? = null,
        val openCodeCompactionId: String? = null,
        val openCodeCompactionCount: Int = 0,
        val lastOpenCodeCompaction: ContextCompactionRecord? = null,
    ) {
        val approval: Approval? get() = approvals.firstOrNull()

        fun contextSnapshot(): ContextWindowState {
            val controls = mapControls(connected).controls
            val ctx = controls.context
            val native = if (transcript.provider.id == "agy") transcript.updates.asReversed().firstNotNullOfOrNull {
                if (acpEnvelopeHasSession(it, transcript.conversation.sessionId))
                    it.obj("params")?.obj("update")?.takeIf { update -> update.str("sessionUpdate") == "usage_update" }
                else null
            } else null
            val compacting = transcript.provider.id == "opencode" && connected && generating &&
                !turnPhase.isTerminal && openCodeCompactionId != null
            if (ctx == null && native == null && !compacting && openCodeCompactionCount == 0) return ContextWindowState.EMPTY
            fun nativeCount(key: String): Long? = (native?.get(key) as? JsonPrimitive)
                ?.takeUnless { it.isString }?.longOrNull
            val used = (if (native != null) nativeCount("used") else ctx?.used)?.takeIf { it in 0..Int.MAX_VALUE.toLong() }?.toInt()
            val limit = (if (native != null) nativeCount("size") else ctx?.limit)?.takeIf { it in 1..Int.MAX_VALUE.toLong() }?.toInt()
            val source = if (connected) MetricSource.EXACT else MetricSource.LAST_KNOWN
            return ContextWindowState(
                currentTokens = MetricValue(used, if (used == null) MetricSource.UNKNOWN else source, transcript.contextUsageAtMs),
                maxContextTokens = MetricValue(limit, if (limit == null) MetricSource.UNKNOWN else source, transcript.contextUsageAtMs),
                isCompacting = compacting,
                compactionCount = openCodeCompactionCount,
                lastCompaction = lastOpenCodeCompaction,
                modelId = controls.modelId.takeIf { it.isNotBlank() },
                updatedAtMs = transcript.contextUsageAtMs
            )
        }

        fun sessionUsageSnapshot(): SessionUsageSummary {
            // AGY's current prompt reply describes that turn (including its
            // background wake-ups). Other ACP agents can have different scope.
            if (transcript.provider.id != "agy") return SessionUsageSummary.EMPTY
            val replies = transcript.messages.filter { it.role == MessageRole.ASSISTANT &&
                (it.tokenUsage != null || it.nativeReportedTokens != null) }
            val usages = replies.mapNotNull { it.tokenUsage }
            if (usages.isEmpty()) return SessionUsageSummary.EMPTY
            // ACP implementations have differed in whether input includes cache
            // and output includes thought. Only aggregate non-overlapping
            // reported components, never infer missing request counts.
            val valid = usages.filter { u ->
                listOf(u.promptTokens, u.outputTokens, u.reasoningTokens, u.cachedTokens,
                    u.cacheCreationTokens, u.totalTokens).all { it >= 0 } &&
                    u.promptTokens.toLong() + u.outputTokens + u.reasoningTokens +
                        u.cachedTokens + u.cacheCreationTokens == u.totalTokens.toLong()
            }
            if (valid.isEmpty()) return SessionUsageSummary.EMPTY
            return SessionUsageSummary(
                conversationId = transcript.conversation.id,
                totalInputTokens = valid.sumOf { it.promptTokens.toLong() },
                totalOutputTokens = valid.sumOf { it.outputTokens.toLong() },
                totalReasoningTokens = valid.sumOf { it.reasoningTokens.toLong() },
                totalCacheReadTokens = valid.sumOf { it.cachedTokens.toLong() },
                totalCacheWriteTokens = valid.sumOf { it.cacheCreationTokens.toLong() },
                // Even arithmetically additive turns are only the observed subset;
                // prompt replacement/background invocations can have different scope.
                source = MetricSource.LAST_KNOWN,
                updatedAtMs = replies.maxOf { it.createdAt }
            )
        }

        fun runSnapshot(): AgentRunSnapshot {
            val conversation = transcript.conversation
            val agy = transcript.provider.id == "agy"
            val live = agy && connected
            val children = if (live) nativeChildren.filter { it.connected }.distinctBy { it.sessionId } else emptyList()
            val activeChildren = children.count {
                (it.metadata["state"] as? JsonObject)?.str("state") in setOf("running", "requires_action")
            }
            val rootHook = if (live && nativeHooksLive) nativeHookEvents.lastOrNull {
                it.nativeSessionId == conversation.sessionId &&
                    it.event in setOf("PreInvocation", "PostInvocation", "Stop")
            }?.takeIf { it.observedAtMs >= nativeActivityAtMs } else null
            val commands = if (live) nativeRootTools.values.count { it == "execute" } else 0
            val nativeActive = live && (activeChildren > 0 || nativeRootTools.isNotEmpty() ||
                rootHook?.event == "PreInvocation" ||
                (rootHook?.event == "Stop" && rootHook.fullyIdle == false))
            val allIdle = when {
                !live -> null
                generating || approvals.isNotEmpty() || elicitations.isNotEmpty() || nativeActive -> false
                rootHook?.event == "Stop" && rootHook.fullyIdle == true -> true
                else -> null
            }
            val openCodeActivity = if (transcript.provider.id == "opencode" && connected &&
                generating && !turnPhase.isTerminal) openCodeAcpActivityPhase(openCodeRetry, openCodeCompactionId) else null
            val phase = when {
                approval != null && (!agy || connected || connecting) -> AgentRunPhase.WAITING_APPROVAL
                elicitations.isNotEmpty() && (!agy || connected || connecting) -> AgentRunPhase.WAITING_INPUT
                generating && connecting && !turnPhase.isTerminal -> AgentRunPhase.RECONNECTING
                openCodeActivity != null -> openCodeActivity
                agy && generating && turnPhase.isActive -> turnPhase
                live && activeChildren > 0 -> AgentRunPhase.DELEGATING
                live && commands > 0 -> AgentRunPhase.RUNNING_COMMAND
                nativeActive -> AgentRunPhase.GENERATING
                agy && turnPhase.isActive -> if (connected) AgentRunPhase.IDLE else AgentRunPhase.INTERRUPTED
                else -> turnPhase
            }
            val label = when {
                agy && !generating && phase == AgentRunPhase.GENERATING && nativeActive -> "原生后台工作尚未全部空闲"
                else -> ""
            }
            return AgentRunSnapshot(
                conversationId = conversation.id,
                agent = conversation.agent,
                phase = phase,
                label = label,
                updatedAtMs = maxOf(conversation.updatedAt, nativeActivityAtMs, rootHook?.observedAtMs ?: 0L),
                retryAttempt = if (phase == AgentRunPhase.RETRYING || phase == AgentRunPhase.RATE_LIMITED)
                    (openCodeRetry?.get("attempt") as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
                        ?.coerceAtLeast(0) ?: 0 else 0,
                notice = when (phase) {
                    AgentRunPhase.RETRYING, AgentRunPhase.RATE_LIMITED -> openCodeRetry?.let { retry ->
                        listOfNotNull(retry.str("attempt")?.let { "第 ${it} 次重试" },
                            retry.obj("error")?.str("message")).joinToString(" · ").takeIf { it.isNotBlank() }
                    }
                    AgentRunPhase.FAILED -> error
                    else -> null
                },
                activeSubagentCount = activeChildren,
                activeSubagentCountKnown = if (agy) live && activeChildren > 0 else null,
                foregroundActive = if (agy) generating && (connected || connecting) else null,
                allTasksIdle = allIdle,
                pendingApprovalCount = if (live) approvals.size else null,
                pendingInputCount = if (live) elicitations.size else null,
                nativeFeedbackAtMs = if (agy) nativeHookEvents.lastOrNull()?.observedAtMs else null,
            )
        }
    }

    private class Executor {
        var runtime: RuntimeEnvironment? = null
        var steering: Job? = null
        var nativePromptChain: AgyAcpPromptChain? = null
        var sharedAgy: AgyTransport? = null
        var client: AcpClient? = null
        var turn: Job? = null
        var cancel: Job? = null
        var restoring = false
        val replay = mutableListOf<ChatMessage>()
        val replayedPlanRemovals = mutableSetOf<String>()
        var verifiedAgyAccount: String? = null
        var verifiedAgyGeneration = -1L
        var authRevision = 0L
        var connectionRevision = 0L
        var lastCheckpoint = 0L
        var backgroundMessageId: String? = null
        var pendingSessionUpdates: List<JsonObject>? = null
        // Live events after the ordered setup response must not enter LOAD history.
        var pendingLiveSessionUpdates: MutableList<JsonObject>? = null
        var subagents: AcpSubagentProjection? = null
        var cachedChildren: List<AcpNativeChildSession> = emptyList()
        var cachedDirected: List<AcpSessionMessage> = emptyList()
        var childCheckpoint: Job? = null
        var feedbackJob: Job? = null
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val executors = mutableMapOf<String, Executor>()

    // A guest can expose a private host workspace only through its launch-time
    // mount. Ordinary sessions in the same runtime share a single ACP transport.
    private data class AgyTransportKey(val runtimeId: String, val mountedWorkspace: String?)
    private class AgyTransport(val key: AgyTransportKey) {
        var client: AcpClient? = null
        var feedback: AgyNativeFeedbackLease? = null
        var authentication: JsonObject? = null
        val members = linkedMapOf<String, Pair<Executor, Long>>()
        var setupId: String? = null
    }
    private val agyTransports = mutableMapOf<AgyTransportKey, AgyTransport>()
    private val agyTransportLocks = mutableMapOf<AgyTransportKey, Mutex>()
    private var foregroundAcpActive = false
    private var idlePauseJob: Job? = null

    private fun isSessionIdle(state: SessionState): Boolean =
        !state.busy && !state.connecting && !state.generating &&
            state.approvals.isEmpty() && state.elicitations.isEmpty() &&
            !state.runSnapshot().phase.isActive && state.runSnapshot().allTasksIdle != false

    /** Pause idle ACP processes shortly after the user switches away, preserving persisted sessions. */
    fun updateForegroundFocus(active: Boolean) {
        scope.launch {
            foregroundAcpActive = active
            if (active) {
                idlePauseJob?.cancel()
                idlePauseJob = null
            } else {
                scheduleIdlePause()
            }
        }
    }

    private fun scheduleIdlePause(delayMs: Long = 60_000L) {
        if (foregroundAcpActive || idlePauseJob?.isActive == true) return
        if (executors.isEmpty() && agyTransports.isEmpty()) return
        idlePauseJob = scope.launch {
            delay(delayMs)
            idlePauseJob = null
            pauseIdleTransports()
        }
    }

    private fun pauseIdleTransports() {
        if (foregroundAcpActive || agyAuthBusy(null)) return
        executors.keys.toList().forEach { id ->
            val state = stateOrNull(id)
            if (state == null || isSessionIdle(state)) {
                disconnect(id)
            }
        }
        agyTransports.values.toList().forEach { transport ->
            if (transport.setupId == null && transportMembers(transport).isEmpty() &&
                agyTransports[transport.key] === transport
            ) {
                agyTransports.remove(transport.key)
                transport.feedback?.close()
                transport.client?.close()
            }
        }
    }

    private fun agyTransportKey(runtime: RuntimeEnvironment, selection: String): AgyTransportKey {
        val mount = if (RuntimeEnvironments.independentDistro(runtime) != null &&
            RuntimeEnvironments.projectPathForRuntime(app, runtime, selection) == selection)
            hostWorkspace(selection)?.canonicalPath else null
        return AgyTransportKey(runtime.id, mount)
    }

    private fun closeAgyTransports(runtimeId: String? = null) {
        agyTransports.values.filter { runtimeId == null || it.key.runtimeId == runtimeId }.toList().forEach { transport ->
            agyTransports.remove(transport.key)
            transport.feedback?.close()
            transport.client?.close()
        }
    }

    private fun transportMembers(transport: AgyTransport) = transport.members.filter { (id, member) ->
        executors[id] === member.first && member.first.connectionRevision == member.second
    }

    private fun transportOwner(transport: AgyTransport, envelope: JsonObject): Map.Entry<String, Pair<Executor, Long>>? {
        val nativeId = envelope.obj("params")?.str("sessionId") ?: return null
        return transportMembers(transport).entries.singleOrNull { (id, member) ->
            member.first.subagents?.registry?.owns(nativeId) == true ||
                stateOrNull(id)?.transcript?.conversation?.sessionId == nativeId
        }
    }

    private suspend fun routeAgyInteraction(transport: AgyTransport, request: JsonObject,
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
    private fun discardIdleRejectedAgyTransport(transport: AgyTransport, includeUnverified: Boolean = false): Boolean {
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

    private suspend fun getAgyTransport(runtime: RuntimeEnvironment, key: AgyTransportKey,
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

    fun prepareAgyConnection(selection: String = "") {
        val runtime = RuntimeEnvironments.current(app)
        if (executionUnavailable(runtime) == null) warmAgyTransport(runtime, selection)
    }

    private fun warmAgyTransport(runtime: RuntimeEnvironment, selection: String) {
        val key = agyTransportKey(runtime, selection)
        if (agyAuthBusy(runtime.id)) return
        if (agyTransports[key]?.client?.isOpen == true && mutableAgyAcpAccount.value?.runtimeId == runtime.id) return
        scope.launch {
            val lock = agyTransportLocks.getOrPut(key) { Mutex() }
            try {
                lock.withLock {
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
    private fun publishTransportAccount(transport: AgyTransport, client: AcpClient) {
        val auth = transport.authentication
        val runtimeId = transport.key.runtimeId
        val email = auth?.let { accountIdentity(it, legacyEmail = true) }
        val verified = auth?.str("state") == "authenticated" && email != null &&
            transportMembers(transport).keys.any { id ->
                stateOrNull(id)?.let(::sessionAgyAccount)?.let {
                    it.verifiedSession && it.email == email
                } == true
            }
        if (!agyAuthBusy(runtimeId)) publishAgyAccount(
            accountSnapshot(client, runtimeId, auth, auth?.str("state"), verified)
        )
    }

    private val mutableAgyAcpAccount = MutableStateFlow<AgyAcpAccount?>(null)
    val agyAcpAccount = mutableAgyAcpAccount.asStateFlow()
    private val mutableAgyLoginUrl = MutableStateFlow<String?>(null)
    val agyLoginUrl = mutableAgyLoginUrl.asStateFlow()
    // All credential mutations are serialized on Main, including the interactive PTY.
    private val agyAuthOperations = java.util.concurrent.ConcurrentHashMap<String, String>()
    private fun agyAuthBusy(runtimeId: String?): Boolean =
        if (runtimeId == null) agyAuthOperations.isNotEmpty() else agyAuthOperations.containsKey(runtimeId)
    private fun selectedAgyAuthBusy(): Boolean = agyAuthBusy(RuntimeEnvironments.current(app).id)
    data class QuotaState(val loading: Boolean = false, val data: JsonObject? = null, val error: String? = null,
        val runtimeId: String? = null, val accountIdentity: String? = null, val observedAtMs: Long? = null,
        val creditsEnabled: Boolean? = null)

    private val mutableQuota = MutableStateFlow(QuotaState())
    private var quotaJob: Job? = null
    val quota = mutableQuota.asStateFlow()
    // Chat quota is independent of the settings target; one observed account/runtime
    // snapshot is sufficient for the focused chat. No cross-account cache reuse.
    private val sessionQuota = MutableStateFlow(QuotaState())
    private var sessionQuotaJob: Job? = null
    private var sessionQuotaRequest = 0L
    private var sessionQuotaConversation: String? = null

    private fun clearSessionQuota() {
        sessionQuotaRequest++
        sessionQuotaConversation = null
        sessionQuotaJob?.cancel()
        sessionQuotaJob = null
        sessionQuota.value = QuotaState()
    }

    fun refreshAgyQuota() {
        val runtime = RuntimeEnvironments.current(app)
        executionUnavailable(runtime)?.let { message -> mutableQuota.value = QuotaState(error = message); return }
        if (mutableQuota.value.loading || agyAuthBusy(runtime.id)) return
        val account = mutableAgyAcpAccount.value?.takeIf {
            it.runtimeId == runtime.id && it.state == "authenticated"
        }?.email?.takeIf { it.isNotBlank() }
        if (account == null) {
            mutableQuota.value = QuotaState(error = "无法确认 AGY CLI 账号，请先检查登录状态。")
            return
        }
        fun stillBound(): Boolean = !agyAuthBusy(runtime.id) && !AuthPreferences.currentRemoteMode &&
            runtime.id == RuntimeEnvironments.current(app).id &&
            mutableAgyAcpAccount.value?.let {
                it.runtimeId == runtime.id && it.state == "authenticated" && it.email == account
            } == true
        val binding = QuotaState(loading = true, runtimeId = runtime.id, accountIdentity = account)
        mutableQuota.value = binding
        quotaJob = scope.launch {
            try {
                val result = readBoundQuota(runtime, binding, ::stillBound)
                if (stillBound() && mutableQuota.value == binding) mutableQuota.value = result
                else if (mutableQuota.value == binding) mutableQuota.value = QuotaState()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (stillBound() && mutableQuota.value == binding)
                    mutableQuota.value = binding.copy(loading = false, error = failure.message ?: "额度查询失败")
                else if (mutableQuota.value == binding) mutableQuota.value = QuotaState()
            }
        }
    }

    private suspend fun readBoundQuota(runtime: RuntimeEnvironment, binding: QuotaState,
        stillBound: () -> Boolean): QuotaState {
        // Use the standalone usage command on current CLI versions.
        // The older headless slash command is only used on known compatible releases.
        val settings = AgyNativeConfigManager(app).inspectForRuntime(AgyNativeConfigKind.SETTINGS, runtime.id)
        check(settings.runtimeId == runtime.id && stillBound()) { "AGY 账号或运行环境已变化。" }
        val native = validateNativeAgyConfig(AgyNativeConfigKind.SETTINGS, settings.text)
        val executable = runtime.resolveExecutable("agy", runtime.homePath)
        val version = runtime.executeArgv(listOf(executable, "--version"), timeoutSeconds = 5,
            workingDir = runtime.homePath)
        val args = if (version.exitCode == 0) agyUsageArguments(version.output.trim(), native["disableSlashCommands"]) else null
        checkNotNull(args) { "当前 AGY 版本或设置不支持安全的独立额度查询，请使用原生终端 /usage。" }
        check(stillBound() && native["modelProvider"]?.let { it == JsonPrimitive("") } != false) {
            "原生账号或模型提供方无法确认，请使用原生终端 /usage。"
        }
        val profile = runtime.executeArgv(listOf(runtime.resolveExecutable("sh", runtime.homePath), "-c",
            "test -z \"\$GEMINI_HOME\$GEMINI_API_KEY\$AGY_ADC_AUTH\" && test \"\$HOME\" = \"\$1\"",
            "agy-usage-profile", runtime.homePath), timeoutSeconds = 5, workingDir = runtime.homePath)
        check(profile.exitCode == 0 && stillBound()) { "非默认账号或数据目录，请使用原生终端 /usage。" }
        val result = runtime.executeArgv(listOf(executable) + args,
            timeoutSeconds = 20, workingDir = runtime.homePath)
        val response = result.output.lineSequence().mapNotNull { line ->
            runCatching { Json.parseToJsonElement(line) as? JsonObject }.getOrNull()
        }.firstOrNull { it.str("status") == "SUCCESS" && it.obj("command")?.str("name") == "usage" }
        val data = response?.obj("command")?.obj("data")
        require(result.exitCode == 0 && data != null) { "未收到 AGY 结构化额度数据，请使用原生 /usage 核对。" }
        currentCoroutineContext().ensureActive()
        check(stillBound()) { "AGY 账号或运行环境已变化。" }
        return binding.copy(loading = false, data = data, observedAtMs = System.currentTimeMillis(),
            creditsEnabled = (native["useG1Credits"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull)
    }

    private val mutableSessions = MutableStateFlow<Map<String, SessionState>>(emptyMap())
    val sessions = mutableSessions.asStateFlow()
    private val transcriptStore = AcpTranscriptStore(app, scope) { records ->
        val restored = records.associate { record ->
            val interrupted = record.messages.lastOrNull()?.isStreaming == true
            record.conversation.id to SessionState(record.copy(
                conversation = record.conversation.copy(acpProviderName = record.provider.name),
                messages = record.messages.replaceLast { it.copy(isStreaming = false) },
            ), error = if (interrupted) "上次 ACP 回复已中断，已保留本地内容" else null)
        }
        mutableSessions.value = restored + mutableSessions.value
    }

    init {
        scope.launch {
            val currentRuntime = RuntimeEnvironments.current(app)
            var previousId = currentRuntime.id.takeIf { executionUnavailable(currentRuntime) == null }
            combine(RuntimeEnvironments.observeCurrent(app), AuthPreferences.getInstance(app).observeRemoteMode()) { runtime, remote ->
                runtime.id.takeIf { !remote && runtime.supportsStdio && runtime.isInstalled } to remote
            }.distinctUntilChanged().collect { (runtimeId, remote) ->
                if (previousId != runtimeId) {
                    quotaJob?.cancel()
                    mutableQuota.value = QuotaState()
                    mutableAgyAcpAccount.value = null
                    mutableAgyLoginUrl.value = null
                    previousId = runtimeId
                }
                if (remote) {
                    clearSessionQuota()
                    closeAgyTransports()
                    executors.keys.toList().forEach { id -> disconnect(id) }
                }
            }
        }
        scope.launch {
            var previous = localAgyAccount()
            AgyAccounts.state.collect {
                val account = localAgyAccount()
                if (account == previous) return@collect
                if (previous != null) {
                    for ((id, executor) in executors) {
                        val provider = stateOrNull(id)?.transcript?.provider ?: continue
                        if (!provider.usesManagedAgyAccount || provider.id == "agy") continue
                        cancelApprovals(id)
                        executor.client?.close()
                        executor.client = null
                        executor.turn?.cancel()
                        change(id) { it.copy(connected = false, error = "AGY 账号已切换，请重新连接") }
                    }
                }
                previous = account
            }
        }
    }

    private fun localAgyAccount(): String? = if (AuthPreferences.currentRemoteMode) null else
        AgyAccounts.state.value?.current?.takeIf { it.signedIn }?.email?.takeIf { it.isNotBlank() }

    fun executionUnavailable(): String? = executionUnavailable(RuntimeEnvironments.current(app))

    private fun executionUnavailable(runtime: RuntimeEnvironment, record: Transcript? = null): String? = when {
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

    private fun runtimeForSession(id: String): RuntimeEnvironment? {
        executors[id]?.runtime?.let { return it }
        val record = stateOrNull(id)?.transcript ?: return null
        val owner = record.runtimeId ?: return RuntimeEnvironments.appRuntime(app)
        val current = RuntimeEnvironments.current(app)
        if (current.isInstalled &&
            ai.antigem.data.local.AgentPersistentStorage.canAdoptHistoricalSession(owner, current.id)) {
            return current
        }
        return RuntimeEnvironments.byId(app, owner)
    }

    private fun executionUnavailable(id: String): String? {
        val runtime = runtimeForSession(id) ?: return "此 ACP 会话的原运行环境不可用。"
        return executionUnavailable(runtime, stateOrNull(id)?.transcript)
    }

    private data class LaunchConfig(val command: List<String>, val environment: Map<String, String>)


    private suspend fun effectiveMcpServers(
        provider: AcpProvider,
        agent: AgentKind,
        client: AcpClient,
        runtimeId: String,
    ): JsonArray {
        if (provider.id == "agy") return JsonArray(emptyList())
        val withShared = if (AuthPreferences.isRemoteEndpoint()) provider.mcpServers
        else ai.antigem.data.agent.extensions.SharedMcpManager.loadGenericAcpServers(
            context = app,
            runtimeId = runtimeId,
            supportsHttp = client.supportsHttpMcp,
            existingServers = provider.mcpServers
        )
        val shouldAttach = ai.antigem.data.memory.AgentMemory.shouldAutoAttachMcp(
            agent,
            AcpPreferences.get(app).memoryMcpAutoInject,
        )
        if (!shouldAttach || AuthPreferences.isRemoteEndpoint() || !client.supportsHttpMcp) {
            return withShared
        }
        val alreadyPresent = withShared.any { (it as? JsonObject)?.str("name") ==
            ai.antigem.data.agent.extensions.AGCLIO_MEMORY_MCP_NAME }
        if (alreadyPresent) return withShared
        val readOnly = ai.antigem.data.memory.AgentMemory.isMcpReadOnly(agent)
        val endpoint = ai.antigem.data.local.RustPublicServices.localMemoryMcpEndpoint(app, runtimeId, readOnly = readOnly)
            ?: return withShared
        return JsonArray(withShared + ai.antigem.data.agent.extensions.memoryMcpAcpEntry(endpoint))
    }

    private fun launchConfig(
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
            if (provider.id == "codex") {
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

    private suspend fun launch(runtime: RuntimeEnvironment, provider: AcpProvider, selection: String,
        applyPermissionMode: Boolean = true,
        feedbackEnvironment: Map<String, String> = emptyMap(),
        accountMutation: Boolean = false,
        sharedWorkspace: String? = null): AcpConnection.Transport {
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
            val backend = if (provider.id == "opencode") "PRoot" else "Crest"
            throw java.io.IOException("所选独立 Linux 环境无法使用 $backend 启动 ACP。")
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
                try {
                    selected.resolveExecutable(firstCmd, selected.homePath, config.environment)
                } catch (failure: java.io.IOException) {
                    if (provider.id == "opencode") {
                        throw java.io.IOException("OpenCode ACP requires an executable installed inside the selected Linux environment for PRoot.", failure)
                    }
                    throw failure
                }
            }
            listOf(executable) + config.command.drop(1)
        }
        val environment = if ((accountMutation || (provider.id == "agy" && !applyPermissionMode)) &&
            selected.identity.type == RuntimeEnvironmentType.TERMUX) {
            AcpCliAuthProbe.withTermuxBrowserIfAvailable(selected, directory, config.environment)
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

    private fun cliRuntime(runtime: RuntimeEnvironment, selection: String): RuntimeEnvironment {
        if (RuntimeEnvironments.independentDistro(runtime) == null) return runtime
        val translated = RuntimeEnvironments.projectPathForRuntime(app, runtime, selection)
        return RuntimeEnvironments.withWorkspace(runtime, if (translated != selection) null else hostWorkspace(selection))
    }

    private fun hostWorkspace(selection: String): File? {
        if (selection.isEmpty()) return null
        val hostPath = RuntimeEnvironments.hostProjectPath(app, selection)
        return File(hostPath).takeIf { it.isAbsolute && it.isDirectory && it.canExecute() }
    }

    private val discoveredCache = ConcurrentHashMap<String, List<AcpProvider>>()

    private data class PreparedCandidate(
        val provider: AcpProvider,
        val selected: RuntimeEnvironment,
        val directory: String,
        val configuredCommand: List<String>,
        val probeNames: List<String>,
    )

    private data class BatchKey(
        val runtimeId: String,
        val directory: String,
        val env: Map<String, String>,
    )

    data class CatalogResult(
        val catalog: List<AcpCatalogEntry>,
        val registryAvailable: Boolean,
    )

    data class Discovery(
        val providers: List<AcpProvider>,
        val registryAvailable: Boolean,
        val catalog: List<AcpCatalogEntry> = emptyList(),
    )

    fun cachedCatalog(): List<AcpCatalogEntry>? = AcpRegistry.loadCachedCatalog(app)

    fun cachedDiscovered(runtimeId: String = RuntimeEnvironments.current(app).id): List<AcpProvider>? =
        discoveredCache[runtimeId]

    suspend fun fetchCatalog(forceRefresh: Boolean = false): CatalogResult = withContext(Dispatchers.IO) {
        val fetched = runCatching { AcpRegistry.fetchCatalog(app, forceRefresh = forceRefresh) }.getOrNull()
        if (fetched != null) {
            CatalogResult(catalog = fetched, registryAvailable = true)
        } else {
            CatalogResult(
                catalog = AcpRegistry.loadCachedCatalog(app).orEmpty(),
                registryAvailable = false,
            )
        }
    }

    suspend fun scanLocalProviders(catalog: List<AcpCatalogEntry> = emptyList()): List<AcpProvider> =
        withContext(Dispatchers.IO) {
            val runtime = RuntimeEnvironments.current(app)
            executionUnavailable(runtime)?.let { error(it) }
            val registryLocal = catalog.flatMap { entry ->
                entry.localCommands.map { cmd ->
                    AcpProvider("", entry.name, cmd, registryId = entry.id, iconUrl = entry.iconUrl)
                }
            }
            val known = AgentKind.entries.mapNotNull { AcpPreferences.builtIn(it) }
            val presets = AcpRegistry.builtInCliPresets()
            val candidates = (known + registryLocal + presets).distinctBy { it.command }

            val prepared = candidates.mapNotNull { provider ->
                currentCoroutineContext().ensureActive()
                val selected = cliRuntime(runtime, provider.directory)
                if (!selected.supportsStdio) return@mapNotNull null
                val directory = runCatching { resolveDirectory(provider.directory, selected) }
                    .getOrNull() ?: return@mapNotNull null
                val managed = when (provider.id) {
                    "agy", "opencode" -> RuntimeEnvironments.resolveManagedCli(selected, provider.id)
                    else -> null
                }
                val configured = if (provider.id == "agy") {
                    listOf(managed ?: "agy", "acp", "--disable-telemetry")
                } else {
                    provider.command
                }
                val first = configured.firstOrNull().orEmpty()
                val commandForRuntime = if (first.startsWith("/opt/agclio/") &&
                    provider.id == "codex" &&
                    first.substringAfterLast('/') == "codex-acp"
                ) {
                    listOf(first.substringAfterLast('/')) + configured.drop(1)
                } else {
                    configured
                }
                val probeNames = buildList {
                    if (provider.id == "opencode") {
                        if (managed != null) add(managed)
                        else {
                            add("opencode")
                            add("${selected.homePath}/.opencode/bin/opencode")
                        }
                    } else {
                        commandForRuntime.firstOrNull()?.takeIf { it.isNotBlank() }?.let { add(it) }
                    }
                }
                if (probeNames.isEmpty()) return@mapNotNull null
                PreparedCandidate(provider, selected, directory, commandForRuntime, probeNames)
            }

            fun batchKeyOf(item: PreparedCandidate) = BatchKey(
                runtimeId = item.selected.id,
                directory = item.directory,
                env = if (item.provider.id == "agy") emptyMap() else item.provider.environment,
            )

            val resolvedByGroup = mutableMapOf<BatchKey, Map<String, String>>()
            for ((key, items) in prepared.groupBy(::batchKeyOf)) {
                currentCoroutineContext().ensureActive()
                val batchRuntime = items.first().selected
                val names = items.flatMap { it.probeNames }.distinct()
                resolvedByGroup[key] = runCatching {
                    batchRuntime.resolveExecutables(names, key.directory, key.env)
                }.getOrDefault(emptyMap())
            }

            val found = prepared.mapNotNull { item ->
                val resolved = resolvedByGroup[batchKeyOf(item)].orEmpty()
                val executable = item.probeNames.firstNotNullOfOrNull { resolved[it] } ?: return@mapNotNull null
                val args = if (item.provider.id == "opencode") listOf("acp") else item.configuredCommand.drop(1)
                item.provider.copy(
                    command = if (item.provider.id in setOf("codex", "opencode", "agy") && executable.startsWith("/opt/agclio/"))
                        listOf(executable.substringAfterLast('/')) + args
                    else listOf(executable) + args,
                    environment = item.provider.environment,
                    usesAgyAccount = item.provider.usesManagedAgyAccount,
                )
            }.distinctBy { it.command }
            discoveredCache[runtime.id] = found
            found
        }

    suspend fun discover(forceRefresh: Boolean = true): Discovery = coroutineScope {
        val catalogDeferred = async { fetchCatalog(forceRefresh = forceRefresh) }
        val catalogResult = catalogDeferred.await()
        val found = scanLocalProviders(catalogResult.catalog)
        Discovery(found, catalogResult.registryAvailable, catalogResult.catalog)
    }

    /** Authenticates the official CLI in the selected runtime, independently of Hub and Go. */
    data class AgyAcpAccount(
        val runtimeId: String,
        val state: String?,
        val email: String?,
        val offersGoogleLogin: Boolean,
        val canLogout: Boolean,
        val version: String?,
        val verifiedSession: Boolean = false,
        val verificationError: String? = null,
        val offersEnterpriseLogin: Boolean = false,
    )

    /** Account evidence from the owning native session, independent of the settings selection. */
    fun sessionAgyAccount(session: SessionState): AgyAcpAccount? {
        val record = session.transcript
        if (record.provider.id != "agy") return null
        val runtimeId = record.runtimeId ?: RuntimeEnvironments.appRuntime(app).id
        val auth = record.authentication ?: return null
        val state = auth.str("state")
        val email = accountIdentity(auth, legacyEmail = true)
        val verified = session.connected && state == "authenticated" &&
            email != null && email == record.accountIdentity
        return AgyAcpAccount(runtimeId, state.takeIf { session.connected || it == "unauthenticated" },
            email.takeIf { verified }, offersGoogleLogin = false, canLogout = false,
            version = null, verifiedSession = verified)
    }

    private suspend fun activeAgyAccountClient(runtime: RuntimeEnvironment): AcpClient? =
        withContext(Dispatchers.Main.immediate) {
            val key = agyTransportKey(runtime, "")
            val existing = if (agyTransports.containsKey(key) && !agyAuthBusy(runtime.id)) {
                agyTransportLocks.getValue(key).withLock {
                    agyTransports[key]?.client?.takeIf { it.isOpen }
                }
            } else null
            existing ?: agyTransports.values.firstNotNullOfOrNull {
                it.client?.takeIf { client -> it.key.runtimeId == runtime.id && client.isOpen }
            }
        }

    private suspend fun <T> withAgyHistoryClient(
        block: suspend (AcpClient, String) -> T,
    ): T = withContext(Dispatchers.IO) {
        val runtime = RuntimeEnvironments.current(app)
        executionUnavailable(runtime)?.let { error(it) }
        val provider = checkNotNull(AcpPreferences.builtIn(AgentKind.AGY))
        suspend fun useClient(client: AcpClient): T {
            val result = block(client, runtime.id)
            val current = RuntimeEnvironments.current(app)
            check(current.identity == runtime.identity && current.isInstalled &&
                !AuthPreferences.currentRemoteMode && !AuthPreferences.isRemoteEndpoint()) {
                "运行环境已切换，请重新同步 AGY 历史"
            }
            return result
        }
        activeAgyAccountClient(runtime)?.let { return@withContext useClient(it) }
        val process = launch(runtime, provider, "", applyPermissionMode = false)
        AcpConnection(
            process, onNotification = {}, onPermission = { permissionResult(null) },
            onDiagnostic = {},
        ).use { connection ->
            val client = AcpClient.initialize(connection)
            useClient(client)
        }
    }

    data class HistorySync(val imported: Int, val existing: Int, val skipped: Int)

    /** Explicit, read-only discovery. Keep app IDs and Hub IDs in separate namespaces. */
    suspend fun syncAgyNativeHistory(): HistorySync = withContext(Dispatchers.Main.immediate) {
        check(!selectedAgyAuthBusy()) { "AGY 账号操作正在进行" }
        val (runtimeId, account, entries) = withAgyHistoryClient { client, runtimeId ->
            check(client.canListSessions && client.canLoadSession) {
                "当前 AGY CLI 未声明历史列表及加载能力，请更新 CLI 或使用原生终端。"
            }
            suspend fun identity(): String {
                val auth = readAgyAuthStatus(client)
                check(auth?.str("state") == "authenticated") { "请先确认 AGY 登录状态。" }
                return checkNotNull(auth?.let { accountIdentity(it, legacyEmail = true) }) {
                    "无法确认历史会话所属账号，请先验证登录。"
                }
            }
            val account = identity()
            val records = linkedMapOf<String, JsonObject>()
            val cursors = mutableSetOf<String>()
            var cursor: String? = null
            do {
                val page = client.listSessions(cursor = cursor)
                val sessions = page["sessions"] as? JsonArray
                    ?: error("AGY 未返回有效的会话列表")
                for (entry in sessions.filterIsInstance<JsonObject>()) {
                    val sessionId = entry.str("sessionId")?.takeIf { it.isNotBlank() } ?: continue
                    records.putIfAbsent(sessionId, entry)
                }
                cursor = page.str("nextCursor")
                check(cursor == null || cursors.add(cursor)) { "AGY 会话列表返回重复分页标识" }
                check(cursors.size <= 100) { "AGY 历史列表超过单次同步上限，未导入不完整列表。" }
            } while (cursor != null)
            check(identity() == account) { "AGY 账号已切换，请重新同步。" }
            Triple(runtimeId, account, records.values.toList())
        }
        check(!agyAuthBusy(runtimeId) &&
            RuntimeEnvironments.current(app).id == runtimeId && !AuthPreferences.currentRemoteMode) {
            "运行环境或账号已切换，请重新同步。"
        }
        val observed = mutableAgyAcpAccount.value
        check(observed == null || observed.runtimeId != runtimeId || observed.email == null || observed.email == account) {
            "AGY 账号已切换，请重新验证登录。"
        }
        val runtime = RuntimeEnvironments.current(app)
        val provider = checkNotNull(AcpPreferences.builtIn(AgentKind.AGY))
        val existingIds = sessions.value.values.filter {
            it.transcript.provider.id == "agy" &&
                ai.antigem.data.local.AgentPersistentStorage.canAdoptHistoricalSession(it.transcript.runtimeId, runtimeId)
        }.map { it.transcript.conversation.sessionId }.toSet()
        val imported = linkedMapOf<String, SessionState>()
        var existing = 0
        var skipped = 0
        for (entry in entries) {
            val nativeId = entry.str("sessionId") ?: continue
            if (nativeId in existingIds) { existing++; continue }
            val cwd = entry.str("cwd")?.takeIf { it.startsWith("/") }
            if (cwd == null || runCatching { resolveDirectory(cwd, runtime) }.getOrNull() != cwd) {
                skipped++
                continue
            }
            val updated = entry.str("updatedAt")?.let {
                runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull()
            } ?: 0L
            val conversation = Conversation(
                agent = AgentKind.AGY, acpProvider = provider.id, acpProviderName = provider.name,
                sessionId = nativeId, title = entry.str("title")?.takeIf { it.isNotBlank() } ?: "AGY 会话",
                workspaceUri = cwd, workingDirectory = cwd, updatedAt = updated, createdAt = updated
            )
            val directoryIdentity = if (runtime.identity.type == RuntimeEnvironmentType.INDEPENDENT_LINUX)
                hostWorkspace(cwd)?.absolutePath ?: cwd else cwd
            val transcript = Transcript(conversation, provider, accountIdentity = account,
                runtimeId = runtimeId, nativeSessionDirectory = directoryIdentity)
            imported[conversation.id] = SessionState(transcript)
        }
        imported.values.forEach { transcriptStore.save(it.transcript) }
        mutableSessions.value += imported
        HistorySync(imported.size, existing, skipped)
    }

    suspend fun probeAgyAccount(targetRuntimeId: String? = null): AgyAcpAccount {
        val owner = targetRuntimeId ?: RuntimeEnvironments.current(app).id
        val runtime = checkNotNull(RuntimeEnvironments.byId(app, owner)) { "原运行环境不可用。" }
        executionUnavailable(runtime)?.let { error(it) }
        val existing = activeAgyAccountClient(runtime)
        val client = withContext(Dispatchers.Main.immediate) {
            val transport = agyTransports.values.firstOrNull { it.client === existing }
            existing?.takeUnless { transport != null && discardIdleRejectedAgyTransport(transport, includeUnverified = true) }
        } ?: return nativeAgyAccount(owner, "status").also(::publishAgyAccount)
        return withContext(Dispatchers.IO) {
            var verificationError: String? = null
            val auth = try { readAgyAuthStatus(client) } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                verificationError = "无法确认 AGY 账号状态，请刷新或在原生终端检查。"
                null
            }
            checkAgyAccountRuntime(runtime)
            if (auth != null) withContext(Dispatchers.Main.immediate) {
                agyTransports.values.firstOrNull { it.client === client }?.let { transport ->
                    transport.authentication = auth
                    transportMembers(transport).keys.forEach { id -> updateAuth(id, auth) }
                }
            }
            val state = auth?.str("state")
            val email = auth?.let { accountIdentity(it, legacyEmail = true) }
            // Only real connected conversations supply session verification.
            // Account discovery never creates a temporary native conversation.
            val verified = state == "authenticated" && email != null &&
                sessions.value.values.any { session ->
                    sessionAgyAccount(session)?.let {
                        it.runtimeId == owner && it.email == email && it.verifiedSession
                    } == true
                }
            accountSnapshot(client, owner, auth, state, verified).copy(verificationError = verificationError)
        }.also { publishAgyAccount(it) }
    }

    private fun publishAgyAccount(next: AgyAcpAccount) {
        // This flow is the selected environment's settings/account view, not a
        // shared account cache for all live ACP sessions.
        if (AuthPreferences.currentRemoteMode || RuntimeEnvironments.current(app).id != next.runtimeId) return
        val previous = mutableAgyAcpAccount.value
        if (previous?.runtimeId != next.runtimeId || previous?.email != next.email || previous?.state != next.state) {
            quotaJob?.cancel()
            mutableQuota.value = QuotaState()
        }
        mutableAgyAcpAccount.value = next
    }

    private fun agyStopOutcome(event: AgyNativeFeedbackLease.HookEvent): AgyNativeOutcome? {
        val nativeError = event.fields.opt("error")?.takeUnless { it == org.json.JSONObject.NULL }
        val errorValue = when (nativeError) {
            is String -> JsonPrimitive(nativeError)
            null -> null
            else -> runCatching { Json.parseToJsonElement(nativeError.toString()) }.getOrNull()
        }
        return AgyNativeOutcomeReader.stop(event.terminationReason, errorValue, event.observedAtMs)
    }

    private fun agyOutcomePhase(outcome: AgyNativeOutcome): AgentRunPhase = when (outcome.kind) {
        AgyFailureKind.CANCELLED -> AgentRunPhase.CANCELED
        AgyFailureKind.INTERRUPTED, AgyFailureKind.CONTEXT, AgyFailureKind.TOKEN_LIMIT -> AgentRunPhase.INTERRUPTED
        else -> AgentRunPhase.FAILED
    }

    private fun rpcCode(failure: AcpRpcException): Int? =
        ((failure.error as? JsonObject)?.get("code") as? JsonPrimitive)?.intOrNull

    private suspend fun readAgyAuthStatus(client: AcpClient): JsonObject? =
        try { client.authenticationStatus() } catch (failure: AcpRpcException) {
            when (rpcCode(failure)) {
                -32601 -> null
                else -> throw failure
            }
        }

    private fun accountSnapshot(client: AcpClient, runtimeId: String, auth: JsonObject?, state: String?, verified: Boolean = false) =
        accountSnapshot(client.initialization, runtimeId, auth, state, verified)

    // Cold account RPCs and connected ACP sessions expose the same native
    // initialization and authentication results.
    private fun accountSnapshot(init: JsonObject, runtimeId: String, auth: JsonObject?,
        state: String?, verified: Boolean = false): AgyAcpAccount {
        val browserMethods = (init["authMethods"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
            .filter { it["type"] == null || it["type"] == JsonPrimitive("agent") }
        val offersLogin = browserMethods.any { it["id"] == JsonPrimitive("oauth-personal") }
        return AgyAcpAccount(runtimeId, state,
            auth?.takeIf { state != "unauthenticated" }?.let { accountIdentity(it, legacyEmail = true) },
            offersLogin, init.obj("agentCapabilities")?.obj("auth")?.obj("logout") != null,
            init.obj("agentInfo")?.str("version"), verified,
            offersEnterpriseLogin = browserMethods.any { it["id"] == JsonPrimitive("oauth-business") })
    }

    private fun beginAgyAuthentication(): String {
        val runtimeId = RuntimeEnvironments.current(app).id
        check(!agyAuthBusy(runtimeId) && !AgyAccounts.busyForRuntime(runtimeId)) { "AGY 账号操作正在进行" }
        val affected = sessions.value.values.filter {
            it.transcript.provider.usesManagedAgyAccount && it.transcript.runtimeId == runtimeId
        }
        check(!AgyAccounts.replyRunningForRuntime(runtimeId) && affected.none {
            it.busy || it.generating
        }) { "请先结束当前环境正在运行的 AGY 任务" }
        val id = UUID.randomUUID().toString()
        agyAuthOperations[runtimeId] = id
        closeAgyTransports(runtimeId)
        affected.forEach { disconnect(it.transcript.conversation.id) }
        mutableAgyAcpAccount.value = null
        mutableAgyLoginUrl.value = null
        quotaJob?.cancel()
        mutableQuota.value = QuotaState()
        if (sessionQuota.value.runtimeId == runtimeId) clearSessionQuota()
        return id
    }

    suspend fun applySelectedAgyRelease(origin: ai.antigem.data.local.RuntimeEnvironmentIdentity,
        startIfStopped: Boolean = false) =
        withContext(Dispatchers.Main.immediate) {
            check(RuntimeEnvironments.current(app).identity == origin) { "运行环境已切换，请重新检查" }
            val operation = beginAgyAuthentication()
            AgyAccounts.versionChanging = true
            try {
                withContext(NonCancellable) {
                    ai.antigem.data.local.LocalServerManager.applySelectedAgyRelease(app, origin, startIfStopped)
                }
                Unit
            } finally {
                AgyAccounts.versionChanging = false
                finishAgyTerminalLogin(operation)
            }
        }

    fun finishAgyTerminalLogin(id: String) {
        val runtimeId = agyAuthOperations.entries.firstOrNull { it.value == id }?.key ?: return
        if (agyAuthOperations.remove(runtimeId, id) && RuntimeEnvironments.current(app).id == runtimeId)
            mutableAgyLoginUrl.value = null
    }

    /** Account-only operations use the same native ACP connection as chats. */
    private suspend fun nativeAgyAccount(runtimeId: String, action: String,
        authMethod: String = "oauth-personal",
        onDiagnostic: (String) -> Unit = {}): AgyAcpAccount = withContext(Dispatchers.IO) {
        val runtime = checkNotNull(RuntimeEnvironments.byId(app, runtimeId)) { "原运行环境不可用。" }
        executionUnavailable(runtime)?.let { error(it) }
        val provider = checkNotNull(AcpPreferences.builtIn(AgentKind.AGY))
        val result = nativeAccountOperation(runtime, provider, "", action, applyPermissionMode = false,
            authMethod = authMethod, onAuthUrl = onDiagnostic, onDiagnostic = onDiagnostic)
        val init = checkNotNull(result.obj("initialization")) { "AGY 未返回原生初始化结果" }
        val auth = result.obj("authentication")
        val statusError = result["statusError"]?.let {
            (it as? JsonObject)?.str("message") ?: (it as? JsonPrimitive)?.contentOrNull
        }
        val inferredState = auth?.str("state") ?: when {
            statusError != null -> null
            action == "login" -> "authenticated"
            action == "logout" -> "unauthenticated"
            else -> null
        }
        checkAgyAccountRuntime(runtime)
        accountSnapshot(init, runtimeId, auth, inferredState).copy(
            verificationError = statusError)
    }

    private fun checkAgyAccountRuntime(runtime: RuntimeEnvironment) {
        val current = RuntimeEnvironments.byId(app, runtime.id)
        check(current != null && current.identity == runtime.identity && current.isInstalled &&
            !AuthPreferences.currentRemoteMode && !AuthPreferences.isRemoteEndpoint()) {
            "原运行环境不可用"
        }
    }

    private suspend fun nativeAccountOperation(runtime: RuntimeEnvironment, provider: AcpProvider,
        selection: String, action: String, applyPermissionMode: Boolean = true,
        authMethod: String = "oauth-personal",
        onAuthUrl: (String) -> Unit = {},
        onDiagnostic: (String) -> Unit = {}): JsonObject {
        val transport = launch(runtime, provider, selection, applyPermissionMode = applyPermissionMode,
            accountMutation = action == "login" || action == "logout")
        var pushedAuthStatus: JsonObject? = null
        val connection = AcpConnection(
            transport,
            onNotification = { envelope ->
                val method = envelope.str("method")
                if (method == "auth/status_update" || method == "_auth/status_update") {
                    envelope.obj("params")?.let { pushedAuthStatus = it }
                }
                if (action == "login") {
                    extractSignInUrlFromJson(envelope)?.let(onAuthUrl)
                }
            },
            onPermission = { permissionResult(null) },
            onDiagnostic = onDiagnostic,
            onElicitation = if (action == "login") { message ->
                val params = message.obj("params")
                if (params?.str("mode") == "url") {
                    extractSignInUrlFromJson(params)?.let(onAuthUrl)
                    buildJsonObject { put("action", "accept") }
                } else {
                    buildJsonObject { put("action", "decline") }
                }
            } else null,
            urlElicitation = action == "login",
        )
        try {
            val client = AcpClient.initialize(
                connection,
                supportsTerminalAuth = runtime.isInstalled && runtime.capabilities.supportsPty && runtime.supportsStdio,
            )
            val authRpcResult = when (action) {
                "login" -> client.authenticate(authMethod)
                "logout" -> {
                    client.logout()
                    null
                }
                else -> null
            }
            if (action == "login") {
                authRpcResult?.let(::extractSignInUrlFromJson)?.let(onAuthUrl)
                val authObj = authRpcResult as? JsonObject
                if (authObj?.get("success") == JsonPrimitive(false)) {
                    val detail = authObj.str("message")
                        ?: authObj.str("error")
                        ?: authObj.str("reason")
                        ?: "认证未完成，请重试或改用终端登录"
                    throw java.io.IOException("登录失败：$detail")
                }
            }
            var statusError: JsonElement? = null
            val protocolAuth = try {
                client.authenticationStatus() ?: pushedAuthStatus
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: AcpRpcException) {
                if (action != "probe" && rpcCode(failure) != -32601) statusError = failure.error
                pushedAuthStatus
            } catch (failure: Exception) {
                if (action == "probe") throw failure
                statusError = JsonPrimitive(failure.message ?: "ACP 账户状态不可用")
                pushedAuthStatus
            }
            val rawAuth = protocolAuth ?: if (
                AcpCliAuthProbe.identifyCli(provider) == AcpCliAuthProbe.CliFamily.CODEBUDDY
            ) {
                runCatching { client.requestExtension("_codebuddy.ai/getUserInfo") }
                    .getOrNull()
                    ?.let(::parseCodeBuddyUserInfoAuth)
            } else null
            val auth = rawAuth ?: if (action == "login" && statusError == null) {
                val identity = authRpcResult?.let(::extractAcpAuthIdentity)
                val authObj = authRpcResult as? JsonObject
                val explicitSuccess = authObj?.get("success") == JsonPrimitive(true) ||
                    authObj?.get("authenticated") == JsonPrimitive(true)
                // ACP v1 `authenticate` returns `{}` (or user metadata) on success; only `success == false` fails.
                if (identity != null || explicitSuccess || authObj != null) {
                    buildJsonObject {
                        put("state", "authenticated")
                        if (!identity.isNullOrBlank()) put("email", identity)
                    }
                } else null
            } else null
            return buildJsonObject {
                put("initialization", client.initialization)
                put("authentication", auth ?: JsonNull)
                statusError?.let { put("statusError", it) }
            }
        } finally {
            connection.close()
        }
    }

    suspend fun signInAgy(methodId: String = "oauth-personal"): AgyAcpAccount = withContext(Dispatchers.Main.immediate) {
        require(methodId in setOf("oauth-personal", "oauth-business")) { "不支持此 AGY 浏览器登录方式" }
        val runtimeId = RuntimeEnvironments.current(app).id
        val operation = beginAgyAuthentication()
        try {
            nativeAgyAccount(runtimeId, "login", authMethod = methodId) { line ->
                googleSignInUrl(line)?.let { url ->
                    scope.launch {
                        if (agyAuthOperations[runtimeId] == operation && RuntimeEnvironments.current(app).id == runtimeId) {
                            mutableAgyLoginUrl.value = url
                        }
                    }
                }
            }.also(::publishAgyAccount)
        } finally {
            finishAgyTerminalLogin(operation)
        }
    }

    suspend fun signOutAgy(): AgyAcpAccount = withContext(Dispatchers.Main.immediate) {
        val runtimeId = RuntimeEnvironments.current(app).id
        val operation = beginAgyAuthentication()
        try {
            nativeAgyAccount(runtimeId, "logout").also(::publishAgyAccount)
        } finally {
            finishAgyTerminalLogin(operation)
        }
    }

    private fun googleSignInUrl(line: String): String? {
        val pattern = Regex("""https://accounts\.google\.com/[^\s"'<>\u001b]+""")
        return pattern.findAll(line).map { it.value }.firstOrNull { url ->
            val uri = runCatching { java.net.URI(url) }.getOrNull()
            uri?.scheme == "https" && uri.host == "accounts.google.com" && uri.userInfo == null &&
                (uri.port == -1 || uri.port == 443)
        }
    }

    fun prepareAgyTerminalLogin(): String = beginAgyAuthentication()

    data class AuthMethod(
        val id: String,
        val name: String,
        val description: String = "",
        val type: String = "agent",
        val args: List<String> = emptyList(),
        val env: Map<String, String> = emptyMap(),
        val command: List<String> = emptyList(),
    )

    data class Probe(
        val protocol: String,
        val version: String?,
        val authState: String?,
        val offersLogin: Boolean,
        val authMethods: List<AuthMethod> = emptyList(),
        val canLogout: Boolean = false,
        val accountLabel: String? = null,
        val supportsProtocolAuthStatus: Boolean = false,
    )

    private val mutableProviderProbes = MutableStateFlow<Map<String, Probe>>(emptyMap())
    val providerProbes: StateFlow<Map<String, Probe>> = mutableProviderProbes.asStateFlow()

    private fun probeCacheKey(runtimeId: String, providerId: String) = "$runtimeId:$providerId"

    fun cachedProbe(runtimeId: String, providerId: String): Probe? =
        mutableProviderProbes.value[probeCacheKey(runtimeId, providerId)]

    private fun cacheProbe(runtimeId: String, providerId: String, probe: Probe): Probe {
        mutableProviderProbes.update { it + (probeCacheKey(runtimeId, providerId) to probe) }
        return probe
    }

    private fun parseAuthMethodEnv(element: JsonElement?): Map<String, String> = when (element) {
        is JsonObject -> element.entries.mapNotNull { (k, v) ->
            val value = (v as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
            if (k.isBlank()) null else k to value
        }.toMap()
        is JsonArray -> element.mapNotNull { entry ->
            val obj = entry as? JsonObject ?: return@mapNotNull null
            val name = obj.str("name")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val value = obj.str("value") ?: return@mapNotNull null
            name to value
        }.toMap()
        else -> emptyMap()
    }

    private fun parseProbeResult(
        result: JsonObject,
        cliFallback: AcpCliAuthProbe.CliAuthStatus? = null,
    ): Probe {
        val init = checkNotNull(result.obj("initialization")) { "ACP 未返回原生初始化结果" }
        val auth = result.obj("authentication")
        val methods = (init["authMethods"] as? JsonArray).orEmpty().mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val id = obj.str("id")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val metaTerminal = obj.obj("_meta")?.obj("terminal-auth")
            val rawType = obj.str("type")?.takeIf { it.isNotBlank() }
            val type = when {
                rawType == "terminal" || rawType == "terminal-auth" -> "terminal"
                rawType == null && metaTerminal != null -> "terminal"
                else -> rawType ?: "agent"
            }
            val name = obj.str("name")?.takeIf { it.isNotBlank() }
                ?: metaTerminal?.str("label")?.takeIf { it.isNotBlank() }
                ?: id
            val desc = obj.str("description").orEmpty()
            val argsSource = (obj["args"] as? JsonArray) ?: (metaTerminal?.get("args") as? JsonArray)
            val args = argsSource.orEmpty().mapNotNull { item ->
                (item as? JsonPrimitive)?.takeIf { it.isString }?.content
            }
            val env = parseAuthMethodEnv(obj["env"] ?: metaTerminal?.get("env"))
            val command = metaTerminal?.str("command")?.takeIf { it.isNotBlank() }?.let { listOf(it) }.orEmpty()
            AuthMethod(
                id = id,
                name = name,
                description = desc,
                type = type,
                args = args,
                env = env,
                command = command,
            )
        }
        val authCaps = init.obj("agentCapabilities")?.obj("auth")
        val canLogout = authCaps?.obj("logout") != null
        val supportsProtocolAuthStatus = authCaps?.obj("status") != null
        val protocolState = auth?.str("state")
        val effectiveState = protocolState ?: cliFallback?.state
        val effectiveLabel = auth?.let { accountIdentity(it, legacyEmail = true) }
            ?: cliFallback?.accountLabel?.takeIf { effectiveState.equals("authenticated", ignoreCase = true) }
        return Probe(
            protocol = init["protocolVersion"].toString(),
            version = init.obj("agentInfo")?.str("version"),
            authState = effectiveState,
            offersLogin = methods.isNotEmpty(),
            authMethods = methods,
            canLogout = canLogout,
            accountLabel = effectiveLabel,
            supportsProtocolAuthStatus = supportsProtocolAuthStatus,
        )
    }

    private fun extractSignInUrl(line: String): String? = extractAcpSignInUrl(line)

    private fun extractSignInUrlFromJson(element: JsonElement): String? = extractAcpSignInUrl(element)

    private suspend fun resolveCliFallback(
        runtime: RuntimeEnvironment,
        provider: AcpProvider,
        result: JsonObject,
    ): AcpCliAuthProbe.CliAuthStatus? {
        if (result.obj("authentication")?.str("state") != null) return null
        val directory = runCatching { resolveDirectory(provider.directory, runtime) }.getOrDefault(runtime.homePath)
        val mergedEnv = runCatching { launchConfig(runtime, provider, directory, applyPermissionMode = false).environment }
            .getOrDefault(provider.environment)
        return AcpCliAuthProbe.probeStatus(runtime, provider, mergedEnv, context = app)
    }

    /** Recheck CLI credentials cheaply when they can confirm login; otherwise ask the native Agent. */
    suspend fun refreshProviderAuth(provider: AcpProvider): Probe = withContext(Dispatchers.IO) {
        val runtime = RuntimeEnvironments.current(app)
        executionUnavailable(runtime)?.let { error(it) }
        val updated = refreshAcpAuthStatus(
            cached = cachedProbe(runtime.id, provider.id),
            checkCli = { AcpCliAuthProbe.probeStatus(runtime, provider, provider.environment, context = app) },
            checkNative = { nativeProviderProbe(runtime, provider) },
        )
        cacheProbe(runtime.id, provider.id, updated)
    }

    suspend fun probe(provider: AcpProvider): Probe = withContext(Dispatchers.IO) {
        val runtime = RuntimeEnvironments.current(app)
        executionUnavailable(runtime)?.let { error(it) }
        cacheProbe(runtime.id, provider.id, nativeProviderProbe(runtime, provider))
    }

    private suspend fun nativeProviderProbe(runtime: RuntimeEnvironment, provider: AcpProvider): Probe {
        val result = nativeAccountOperation(runtime, provider, provider.directory, "probe")
        return parseProbeResult(result, resolveCliFallback(runtime, provider, result))
    }

    suspend fun signInProvider(
        provider: AcpProvider,
        methodId: String,
        onAuthUrl: (String) -> Unit = {},
    ): Probe = withContext(Dispatchers.IO) {
        val runtime = RuntimeEnvironments.current(app)
        executionUnavailable(runtime)?.let { error(it) }
        val urlLock = Any()
        var lastUrl: String? = null
        fun emitUrl(url: String) {
            val shouldEmit = synchronized(urlLock) {
                if (url != lastUrl) {
                    lastUrl = url
                    true
                } else false
            }
            if (shouldEmit) onAuthUrl(url)
        }
        val result = nativeAccountOperation(
            runtime = runtime,
            provider = provider,
            selection = provider.directory,
            action = "login",
            applyPermissionMode = false,
            authMethod = methodId,
            onAuthUrl = ::emitUrl,
        ) { line ->
            extractSignInUrl(line)?.let(::emitUrl)
        }
        val fallback = resolveCliFallback(runtime, provider, result)
        cacheProbe(runtime.id, provider.id, parseProbeResult(result, fallback))
    }

    suspend fun signOutProvider(provider: AcpProvider): Probe = withContext(Dispatchers.IO) {
        val runtime = RuntimeEnvironments.current(app)
        executionUnavailable(runtime)?.let { error(it) }
        val result = nativeAccountOperation(
            runtime = runtime,
            provider = provider,
            selection = provider.directory,
            action = "logout",
            applyPermissionMode = false,
        )
        val fallback = resolveCliFallback(runtime, provider, result)
        cacheProbe(runtime.id, provider.id, parseProbeResult(result, fallback))
    }

    /**
     * Build the shell command for ACP v1 `auth.terminal` login (or manual interactive login fallback).
     * Per ACP v1 spec, terminal auth runs the configured agent invocation with `method.args` appended
     * and `method.env` overriding same-named base environment variables.
     */
    suspend fun buildTerminalLoginCommand(
        runtime: RuntimeEnvironment,
        provider: AcpProvider,
        method: AuthMethod? = null,
    ): String = withContext(Dispatchers.IO) {
        fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
        val envNameRegex = Regex("^[A-Za-z_][A-Za-z0-9_]*$")
        val workdir = runCatching { resolveDirectory(provider.directory, runtime) }.getOrDefault(runtime.homePath)
        val baseEnv = buildMap {
            provider.environment.forEach { (k, v) -> if (envNameRegex.matches(k)) put(k, v) }
            method?.env?.forEach { (k, v) -> if (envNameRegex.matches(k)) put(k, v) }
        }
        val mergedEnv = AcpCliAuthProbe.withTermuxBrowserIfAvailable(runtime, workdir, baseEnv)
        val exports = mergedEnv.entries.joinToString("; ") { (k, v) -> "export $k=${shellQuote(v)}" }
        fun wrapKeepOpenOnFailure(execCmd: String): String {
            val runCmd = execCmd.removePrefix("exec ")
            val errNotice = shellQuote("\n[Agclio] 登录命令已退出，已保留终端以便查看报错或手动操作。\n\n")
            return "$runCmd; __st=\$?; if [ \"\$__st\" -ne 0 ]; then printf '%s' $errNotice; exec \"\${SHELL:-/bin/sh}\" -i; fi"
        }
        if (method != null && (method.command.isNotEmpty() || provider.command.isNotEmpty())) {
            val targetCommand = if (method.command.isNotEmpty()) method.command else provider.command
            val rawBin = targetCommand.first()
            val resolvedBin = if (runtime.identity.type == RuntimeEnvironmentType.INDEPENDENT_LINUX) {
                // Independent Linux launches via `/bin/sh -c` with full guest PATH already injected;
                // avoid spawning an extra PRoot/Crest container solely for `command -v`.
                rawBin
            } else if (rawBin.startsWith("/") &&
                runCatching { RuntimeEnvironments.guestHostFile(app, runtime, rawBin)?.exists() == true }.getOrDefault(false)
            ) {
                rawBin
            } else {
                runCatching { runtime.resolveExecutable(rawBin, workdir, mergedEnv) }.getOrDefault(rawBin)
            }
            val fullCommand = AcpCliAuthProbe.terminalCommandForAuthMethod(
                providerCommand = provider.command,
                methodCommand = method.command,
                methodArgs = method.args,
                resolvedBin = resolvedBin,
            )
            val execCmd = wrapKeepOpenOnFailure(
                RuntimeEnvironments.nativeCliPtyCommand(runtime, fullCommand.first(), fullCommand.drop(1))
            )
            if (exports.isNotBlank()) "$exports; $execCmd" else execCmd
        } else {
            val loginSpec = AcpCliAuthProbe.resolveTerminalLoginSpec(runtime, provider, workdir, mergedEnv, context = app)
            if (loginSpec != null && loginSpec.command.isNotEmpty()) {
                val execCmd = wrapKeepOpenOnFailure(
                    RuntimeEnvironments.nativeCliPtyCommand(
                        runtime,
                        loginSpec.command.first(),
                        loginSpec.command.drop(1),
                    )
                )
                val banner = loginSpec.hint?.let { "printf '%s' ${shellQuote(it)}" }
                listOfNotNull(exports.takeIf { it.isNotBlank() }, banner, execCmd).joinToString("; ")
            } else {
                val message = AcpCliAuthProbe.manualTerminalHint(provider)
                val banner = "printf '%s' ${shellQuote(message)}"
                listOf(exports, banner, "exec \"\${SHELL:-/bin/sh}\" -i").filter { it.isNotBlank() }.joinToString("; ")
            }
        }
    }
    fun create(agent: AgentKind, provider: AcpProvider, workspace: String): Conversation {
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
        mutableSessions.value += conversation.id to SessionState(Transcript(conversation, provider, runtimeId = runtime.id))
        if (provider.id == "agy") warmAgyTransport(runtime, selectedDirectory(conversation))
        return conversation
    }

    override fun controls(conversationId: String) = stateOrNull(conversationId)?.let { state ->
        // Launch flags are managed in native settings, not session config options.
        state.mapControls(state.connected, allowAgySandboxMode = ai.antigem.data.local.LocalCliSandboxPrefs.isEnabled(app, ai.antigem.data.local.LocalCliSandboxAgent.AGY)).controls
    }?.let { controls ->
        if (executionUnavailable(conversationId) == null) controls else controls.copy(canSend = false)
    }

    /** Settings may show observed calls only for the currently verified account/runtime.
     * Workspace scope is an exact match, not proof of which configuration supplied the tool. */
    fun mcpUseObservations(runtimeId: String, workspace: String?): List<AgyMcpUseObservation> {
        val account = agyAcpAccount.value?.takeIf { it.runtimeId == runtimeId &&
            it.state == "authenticated" && it.verifiedSession }?.email ?: return emptyList()
        if (AuthPreferences.currentRemoteMode || RuntimeEnvironments.current(app).id != runtimeId) return emptyList()
        return sessions.value.values.asSequence().filter { state ->
            val record = state.transcript
            record.provider.id == "agy" && record.runtimeId == runtimeId && record.accountIdentity == account &&
                (workspace == null || selectedDirectory(record.conversation) == workspace ||
                    record.nativeSessionDirectory == workspace)
        }.flatMap { state ->
            val record = state.transcript
            mergeAgyMcpHookCalls(state.nativeMcpCalls, state.nativeHookEvents).asSequence().map {
                AgyMcpUseObservation(record.conversation.sessionId, record.conversation.title, it, state.connected)
            }
        }.sortedByDescending { it.call.observedAtMs }.take(128).toList()
    }

    override fun quotas(conversationId: String): kotlinx.coroutines.flow.Flow<ai.antigem.data.agent.AgentQuotaStatus?> =
        combine(quota, sessionQuota, sessions, agyAcpAccount) { settings, observed, records, account ->
            val session = records[conversationId]
            val transcript = session?.transcript
            val owner = session?.let(::sessionAgyAccount)
            fun matches(snapshot: QuotaState) = owner?.verifiedSession == true &&
                snapshot.runtimeId == owner.runtimeId && snapshot.accountIdentity == owner.email
            when {
                transcript?.provider?.id != "agy" -> null
                session?.connected != true || owner?.verifiedSession != true -> null
                matches(observed) -> observed.toChatQuota()
                matches(settings) && account?.state == "authenticated" &&
                    account.runtimeId == owner.runtimeId && account.email == owner.email -> settings.toChatQuota()
                else -> null
            }
        }.distinctUntilChanged()

    override fun refreshQuotas(conversationId: String) {
        val session = stateOrNull(conversationId) ?: return
        val owner = sessionAgyAccount(session)?.takeIf { it.verifiedSession } ?: return
        val account = owner.email ?: return
        val runtime = runtimeForSession(conversationId) ?: return
        if (runtime.id != owner.runtimeId || executionUnavailable(runtime, session.transcript) != null ||
            agyAuthBusy(runtime.id) || AuthPreferences.isRemoteEndpoint()) return
        fun stillBound(): Boolean {
            val actual = stateOrNull(conversationId)?.let(::sessionAgyAccount)
            return !agyAuthBusy(runtime.id) && !AuthPreferences.isRemoteEndpoint() &&
                actual?.verifiedSession == true && actual.runtimeId == runtime.id && actual.email == account
        }
        val binding = QuotaState(loading = true, runtimeId = runtime.id, accountIdentity = account)
        if (sessionQuotaJob?.isActive == true && sessionQuota.value == binding &&
            sessionQuotaConversation == conversationId) return
        val request = ++sessionQuotaRequest
        sessionQuotaConversation = conversationId
        sessionQuotaJob?.cancel()
        sessionQuota.value = binding
        sessionQuotaJob = scope.launch {
            try {
                suspend fun verifyAccount() {
                    val client = checkNotNull(executors[conversationId]?.client?.takeIf { it.isOpen }) {
                        "原会话的 CLI 连接不可用。"
                    }
                    val actual = readAgyAuthStatus(client)
                    checkAgyAccountRuntime(runtime)
                    check(actual?.str("state") == "authenticated" &&
                        accountIdentity(checkNotNull(actual), legacyEmail = true) == account &&
                        executors[conversationId]?.client === client && client.isOpen && stillBound()) {
                        "原会话的 CLI 账号无法确认。"
                    }
                }
                verifyAccount()
                val result = readBoundQuota(runtime, binding, ::stillBound)
                verifyAccount()
                if (request == sessionQuotaRequest && stillBound()) sessionQuota.value = result
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (request == sessionQuotaRequest) sessionQuota.value = binding.copy(
                    loading = false, error = failure.message ?: "额度查询失败")
            } finally {
                if (request == sessionQuotaRequest && sessionQuota.value.loading) sessionQuota.value = QuotaState()
            }
        }
    }

    override fun connect(conversationId: String) {
        if (executors[conversationId]?.client?.isOpen != true) open(conversationId)
    }

    override fun selectModel(conversationId: String, modelId: String) {
        val mapping = stateOrNull(conversationId)?.mapControls(false, allowAgySandboxMode = ai.antigem.data.local.LocalCliSandboxPrefs.isEnabled(app, ai.antigem.data.local.LocalCliSandboxAgent.AGY)) ?: return
        if (mapping.controls.models.none { it.id == modelId }) return
        val option = mapping.modelOption
        if (option == null) setLegacyOption(conversationId, true, modelId)
        else selectOption(conversationId, option, modelId)
    }

    override fun selectOption(conversationId: String, optionId: String, choiceId: String) {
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

    override fun answerApproval(conversationId: String, requestId: String, choiceId: String?) {
        val approval = stateOrNull(conversationId)?.approval ?: return
        if (approval.id == requestId) resolveApproval(conversationId, approval.request, choiceId)
    }

    override fun sendPrompt(conversationId: String, content: String, attachments: List<ChatAttachment>): Boolean =
        sendPromptWithReceipt(conversationId, content, attachments) {}

    fun sendPromptWithReceipt(conversationId: String, content: String, attachments: List<ChatAttachment>,
        onNotSent: (String) -> Unit): Boolean {
        val session = stateOrNull(conversationId) ?: return false
        if (session.elicitations.isNotEmpty() || (session.transcript.provider.id == "agy" && session.approvals.isNotEmpty()) ||
            executionUnavailable(conversationId) != null || (content.isBlank() && attachments.isEmpty())) return false
        if (session.transcript.provider.usesManagedAgyAccount && agyAuthBusy(session.transcript.runtimeId)) return false
        val executor = executors[conversationId]
        if (executor?.cancel?.isActive == true) return false
        if (session.busy) {
            if (!session.canSteer || attachments.isNotEmpty() || executor?.steering?.isActive == true) return false
            return steer(conversationId, content, onNotSent)
        } else {
            if (executor?.turn?.isActive == true || executor?.steering?.isActive == true) return false
            return send(conversationId, content, attachments, onNotSent)
        }
    }

    fun open(id: String) { run(id, connecting = true) { _, _, _ -> } }

    /** Explicit read-only inspection. Never opens/prompts a child session. */
    suspend fun inspectAgyNativeChildren(id: String, childId: String? = null): AgyNativeChildSnapshot =
        inspectAgyBoundRecord(id) { runtime, root -> AgyNativeChildHistory.inspect(app, runtime, root, childId) }

    suspend fun inspectAgyNativeTasks(id: String): AgyNativeTaskSnapshot =
        inspectAgyBoundRecord(id) { runtime, root -> AgyNativeChildHistory.inspectTasks(app, runtime, root) }

    private suspend fun <T> inspectAgyBoundRecord(id: String, reader: suspend (RuntimeEnvironment, String) -> T): T =
        withContext(Dispatchers.Main.immediate) {
            val before = state(id).transcript
            check(before.provider.id == "agy" && before.conversation.sessionId.isNotBlank()) {
                "请先连接当前 AGY 原生会话。"
            }
            val owner = runtimeForSession(id) ?: error("此 ACP 会话的原运行环境不可用。")
            val runtime = owner
            executionUnavailable(runtime, before)?.let { error(it) }
            val executor = executors[id] ?: error("请先连接当前 AGY 原生会话。")
            val client = executor.client?.takeIf { it.isOpen } ?: error("请先连接当前 AGY 原生会话。")
            val revision = executor.connectionRevision
            val account = before.accountIdentity ?: error("无法确认当前会话的账号归属。")
            val root = before.conversation.sessionId
            fun verify() {
                val current = stateOrNull(id)?.transcript ?: error("会话已关闭。")
                check(executors[id] === executor && executor.connectionRevision == revision &&
                    executor.client === client && client.isOpen && !agyAuthBusy(runtime.id) &&
                    !AuthPreferences.currentRemoteMode && executor.runtime?.id == runtime.id &&
                    current.provider.id == "agy" && current.runtimeId == before.runtimeId &&
                    current.conversation.sessionId == root && current.accountIdentity == account &&
                    current.authentication?.let { it.str("state") == "authenticated" && accountIdentity(it, true) == account } == true) {
                    "AGY 会话、账号或运行环境已变化，请重新连接后查看。"
                }
            }
            refreshAgentAccount(id, executor, client)
            verify()
            val snapshot = reader(runtime, root)
            refreshAgentAccount(id, executor, client)
            verify()
            snapshot
        }

    fun ensureConnected(id: String) {
        val session = stateOrNull(id) ?: return
        if (session.connected || session.connecting || session.busy) return
        val err = session.error.orEmpty()
        if (err.contains("Executable not found", ignoreCase = true) || err.contains("Executable not accessible", ignoreCase = true)) return
        if (executionUnavailable(id) != null) return
        open(id)
    }

    /** Resolve only explicitly requested AGY plugin bindings; ordinary sends need no CLI subprocess. */
    private suspend fun agyWirePrompt(id: String, text: String): String {
        fun nativeCommands() = controls(id)?.commands.orEmpty().map {
            ai.antigem.data.remote.SlashCommandItem(it.label, "/" + it.id.trimStart('/'), it.description,
                "command", argumentHint = it.argumentHint)
        }
        val expansion = ai.antigem.data.agent.agy.AgyPromptExpansion
        val plugins = if (expansion.needsPluginInventory(text, nativeCommands())) {
            val runtime = checkNotNull(runtimeForSession(id)) { "AGY 会话原运行环境不可用。" }
            ai.antigem.data.agent.agy.AgyNativePluginManager(app).inspectForSession(runtime).plugins
        } else null
        return expansion.expand(text, nativeCommands(), plugins)
    }

    fun send(id: String, text: String, attachments: List<ChatAttachment>, onNotSent: (String) -> Unit = {}): Boolean {
        val optimisticUser = ChatMessage(
            conversationId = id,
            role = MessageRole.USER,
            content = text,
            attachments = attachments.map { if (it.path.isBlank()) it else it.copy(base64 = null) }
        )
        val optimisticAssistant = ChatMessage(
            conversationId = id,
            role = MessageRole.ASSISTANT,
            content = "",
            isStreaming = true
        )
        val optimisticIds = setOf(optimisticUser.id, optimisticAssistant.id)
        return run(
            id = id,
            generating = true,
            onNotSent = onNotSent,
            onStarted = {
                change(id, persist = false) {
                    it.copy(
                        busy = true,
                        generating = true,
                        error = null,
                        turnPhase = AgentRunPhase.WAITING_MODEL,
                        transcript = it.transcript.copy(
                            messages = it.transcript.messages + listOf(optimisticUser, optimisticAssistant)
                        )
                    )
                }
            },
            onRollback = {
                change(id, persist = false) {
                    it.copy(
                        transcript = it.transcript.copy(
                            messages = it.transcript.messages.filterNot { msg -> msg.id in optimisticIds }
                        )
                    )
                }
            }
        ) { executor, client, retained ->
        val current = state(id).transcript
        val wireText = if (current.provider.id == "agy") agyWirePrompt(id, text) else text
        val runtime = checkNotNull(runtimeForSession(id)) { "此 ACP 会话的原运行环境不可用。" }
        val prepared = withContext(Dispatchers.IO) { attachments.map { prepareAttachment(runtime, it, client.capabilities) } }
        val embedded = if (client.capabilities.obj("promptCapabilities")?.get("embeddedContext") == JsonPrimitive(true)) {
            withContext(Dispatchers.IO) {
                var remaining = 1024 * 1024
                // Reserve the existing inline budget for pathless inputs first; referenced files
                // can still be read by the CLI if the remaining embedded budget is exhausted.
                val blocks = MutableList<JsonObject?>(prepared.size) { null }
                for (index in prepared.indices.sortedBy { prepared[it].path.isNotBlank() }) {
                    val block = nativeTextResource(runtime, prepared[index], remaining)
                    if (block != null) {
                        remaining -= block.second
                        blocks[index] = block.first
                    }
                }
                blocks
            }
        } else List(prepared.size) { null }
        require(text.isNotBlank() || prepared.isNotEmpty()) { "请输入消息或选择受支持的附件" }
        // Keep slash commands byte-for-byte native. The transcript still stores the user's own text.
        val accountKey = current.accountIdentity?.let {
            java.security.MessageDigest.getInstance("SHA-256").digest(it.toByteArray(Charsets.UTF_8))
                .joinToString("") { byte -> "%02x".format(byte.toInt() and 255) }
        }.orEmpty()
        val contextKey = "acp:${current.runtimeId}:${current.provider.id}:$id:${current.conversation.sessionId}:$accountKey"
        val facts = runtimeForSession(id)?.promptFacts
        val localFacts = facts != null && !AuthPreferences.isRemoteEndpoint()
        val ctxAgent = current.conversation.agent.name
        val ctxModel = controls(id)?.modelId?.takeIf { it.isNotBlank() } ?: current.conversation.modelId.takeIf { it.isNotBlank() }
        val ctxWorkspace = current.conversation.workspaceUri
        val recallAgent = current.conversation.agent
        val allowMemoryWrite = ai.antigem.data.memory.AgentMemory.canWrite(recallAgent)
        val context = if (wireText.isNotBlank() && !wireText.trimStart().startsWith("/")) {
            ai.antigem.data.context.GlobalContext.prepare(
                contextKey,
                !current.continuationPending && current.messages.any { it.role == MessageRole.USER && it.id !in optimisticIds },
                wireText,
                includeBuiltIn = localFacts, facts = facts,
                agent = ctxAgent, modelId = ctxModel, workspaceUri = ctxWorkspace,
                includeMemoryWrite = allowMemoryWrite,
            )
        } else wireText to null
        val recallScope = if (!AuthPreferences.isRemoteEndpoint() &&
            ai.antigem.data.memory.AgentMemory.canRecall(recallAgent)) {
            ai.antigem.data.local.RustPublicServices.sharedMemoryScope()
        } else null
        val memoryBlock = if (recallScope != null && wireText.isNotBlank() && !wireText.trimStart().startsWith("/")) {
            val recalled = ai.antigem.data.memory.MemoryBridgeClient.recall(
                ctxWorkspace, text, recallScope, ai.antigem.data.memory.AgentMemory.listLimit.value
            )
            ai.antigem.data.memory.AgentMemory.recallText(contextKey, recallScope, recalled, force = current.continuationPending)
                .takeIf { ai.antigem.data.memory.AgentMemory.canRecall(recallAgent) }
        } else if (AuthPreferences.isRemoteEndpoint() && wireText.isNotBlank() && !wireText.trimStart().startsWith("/") &&
            ai.antigem.data.memory.AgentMemory.wants(contextKey, current.conversation.agent)
        ) {
            kotlinx.coroutines.withTimeoutOrNull(2_000L) {
                ai.antigem.data.memory.MemoryBridgeClient.context(
                    project = ctxWorkspace,
                    agent = current.conversation.agent.name.lowercase(),
                    message = wireText,
                    limit = ai.antigem.data.memory.AgentMemory.listLimit.value
                ).getOrNull()?.text?.takeIf { it.isNotBlank() }
            }
        } else null
        val promptWithMemory = if (memoryBlock != null && context.first.isNotBlank()) {
            val hiddenMem = ai.antigem.data.remote.PromptExpansion.hidden(memoryBlock)
            if (current.conversation.agent == AgentKind.DSH) "${context.first}\n\n$hiddenMem"
            else "$hiddenMem\n\n${context.first}"
        } else context.first
        val blocks = buildJsonArray {
            if (current.continuationPending && current.provider.id != "agy") {
                val history = current.messages.take(current.previousMessageCount).takeLast(12)
                val context = buildJsonArray {
                    for (message in history) add(buildJsonObject {
                        put("role", message.role.name.lowercase())
                        put("content", message.content.takeLast(1_500))
                    })
                }
                if (context.isNotEmpty()) add(buildJsonObject {
                    put("type", "text")
                    put("text", "$CONTINUATION_PREFIX$context\n")
                })
            }
            if (promptWithMemory.isNotBlank()) add(buildJsonObject { put("type", "text"); put("text", promptWithMemory) })
            val promptCapabilities = client.capabilities.obj("promptCapabilities")
            for ((index, attachment) in prepared.withIndex()) {
                val mime = attachment.mimeType
                val type = when {
                    (attachment.isImage || attachment.mimeType?.startsWith("image/") == true) && promptCapabilities?.get("image") == JsonPrimitive(true) -> "image"
                    (attachment.isAudio || attachment.mimeType?.startsWith("audio/") == true) && promptCapabilities?.get("audio") == JsonPrimitive(true) -> "audio"
                    else -> null
                }
                if (type != null && mime != null && !attachment.base64.isNullOrBlank()) {
                    add(buildJsonObject {
                        put("type", type)
                        put("mimeType", mime)
                        put("data", attachment.base64)
                    })
                } else if (embedded[index] != null) {
                    add(checkNotNull(embedded[index]))
                } else if (attachment.path.isNotBlank()) {
                    val wirePath = RuntimeEnvironments.projectPathForRuntime(app, runtime, attachment.path)
                    // ACP v1 resource links are baseline prompt content.
                    if (wirePath.startsWith("/") && !wirePath.startsWith("/@agclio-guest/")) {
                        add(openCodeAcpFileResource(wirePath, attachment.name,
                            if (attachment.isImage) ai.antigem.data.files.AttachedFiles.mimeOf(attachment.path) else mime))
                    } else {
                        add(buildJsonObject {
                            put("type", "text")
                            put("text", "附件：${attachment.name} ($wirePath)")
                        })
                    }
                } else {
                    error("无法读取附件：${attachment.name}")
                }
            }
        }
        require(blocks.isNotEmpty()) { "请输入消息或选择受支持的附件" }
        checkAccount(id)
        executionUnavailable(id)?.let { error(it) }
        val user = optimisticUser.copy(
            attachments = prepared.map { if (it.path.isBlank()) it else it.copy(base64 = null) }
        )
        val checkpointStorage = ProjectCheckpoints.storageScope(runtimeForSession(id)?.id ?: "unavailable")
        val checkpointEligible = !AuthPreferences.isRemoteEndpoint() &&
            ProjectCheckpoints.mayCheckpoint(current.conversation.workspaceUri, checkpointStorage)
        val checkpointUser = if (checkpointEligible) {
            ProjectCheckpoints.beforeTurn(current.conversation.agent, id, current.conversation.workspaceUri,
                user.id, text, storage = checkpointStorage)
            user.copy(checkpointKey = user.id)
        } else user
        currentCoroutineContext().ensureActive()
        checkAccount(id)
        executionUnavailable(id)?.let { error(it) }
        change(id, persist = true) {
            val conversation = it.transcript.conversation
            val withoutOptimistic = it.transcript.messages.filterNot { message -> message.id in optimisticIds }
            // A native wake may have emitted narration while attachments were prepared.
            // Close that presentation segment without terminating its native tools.
            val history = if (current.provider.id == "agy") withoutOptimistic.map { message ->
                if (message.id == executor.backgroundMessageId) finishAcpMessage(message, terminateUnfinishedWork = false)
                else message
            } else withoutOptimistic
            it.copy(transcript = it.transcript.copy(
                conversation = conversation.copy(
                    title = if (conversation.title == "New Chat") text.take(60).ifBlank { "ACP" } else conversation.title,
                    updatedAt = System.currentTimeMillis(),
                ),
                messages = history + listOf(
                    checkpointUser,
                    optimisticAssistant,
                ),
            ))
        }
        // The original user message is now retained in the transcript. A later
        // transport error must not also resurrect it as an unsent draft.
        retained()
        executor.backgroundMessageId = null
        val promptStartedAt = android.os.SystemClock.elapsedRealtime()
        val result = if (current.provider.id == "agy" && client.supportsAgyPromptSteering) coroutineScope {
            val chain = AgyAcpPromptChain(
                scope = this,
                send = { content, dispatched -> client.prompt(current.conversation.sessionId, content, dispatched) },
                onReady = { ready ->
                    if (executors[id] === executor) change(id) {
                        it.copy(canSteer = ready && executor.cancel?.isActive != true)
                    }
                },
                onSuperseded = { response ->
                    // Preserve native replies for diagnostics, without summing ambiguous usage scopes.
                    transcriptStore.append(id, buildJsonObject {
                        put("method", "session/prompt")
                        put("superseded", true)
                        val result = response.getOrNull()
                        if (result != null) put("result", result)
                        else put("error", (response.exceptionOrNull() as? AcpRpcException)?.error
                            ?: JsonPrimitive("Superseded ACP request failed"))
                    })
                },
            )
            executor.nativePromptChain = chain
            try {
                check(chain.start(blocks))
                chain.awaitFinal()
            } finally {
                executor.nativePromptChain = null
            }
        } else {
            change(id) { it.copy(canSteer = client.supportsSteeringExtension) }
            client.prompt(current.conversation.sessionId, blocks)
        }
        // ACP v1 ends the foreground turn when session/prompt returns.
        // Measure the whole visible turn, including steering and permission waits.
        val responseDurationMs = (android.os.SystemClock.elapsedRealtime() - promptStartedAt)
            .takeIf { it > 0L }
        if (result.str("stopReason") == "end_turn") {
            context.second?.let {
                ai.antigem.data.context.GlobalContext.markAccepted(
                    contextKey, it, includeBuiltIn = localFacts, facts = facts,
                    agent = ctxAgent, modelId = ctxModel, workspaceUri = ctxWorkspace,
                    includeMemoryWrite = allowMemoryWrite,
                )
            }
            if (memoryBlock != null) {
                if (recallScope != null) ai.antigem.data.memory.AgentMemory.markRecall(contextKey, recallScope, memoryBlock)
                else ai.antigem.data.memory.AgentMemory.markSent(contextKey)
            }
        }
        transcriptStore.append(id, buildJsonObject { put("method", "session/prompt"); put("result", result) })
        change(id, persist = true) {
            val transcript = it.transcript
            val usage = result.obj("usage")
            it.copy(transcript = transcript.copy(
                messages = transcript.messages.replaceLast { message ->
                    // AGY may end a prompt while native daemon work is still alive.
                    finishAcpMessage(message, terminateUnfinishedWork =
                        current.provider.id != "agy" || result.str("stopReason") != "end_turn"
                    ).copy(rawPayload = result.toString(),
                        responseDurationMs = responseDurationMs,
                        nativeReportedTokens = if (current.provider.id == "agy") usage?.let { native ->
                            listOf("inputTokens", "outputTokens", "cachedReadTokens", "cachedWriteTokens",
                                "totalTokens", "thoughtTokens").mapNotNull { key ->
                                (native[key] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
                                    ?.takeIf { it >= 0 }?.let { key to it }
                            }.toMap()
                        } else null,
                        tokenUsage = usage?.takeIf { data ->
                        // TokenUsage has non-null integer fields. Never turn omitted AGY
                        // categories into reported zeros or include them in exact totals.
                        current.provider.id != "agy" || listOf("inputTokens", "outputTokens", "cachedReadTokens",
                            "cachedWriteTokens", "totalTokens", "thoughtTokens").all { key ->
                            (data[key] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.let { it >= 0 } == true
                        }
                    }?.let { data ->
                        TokenUsage(
                            promptTokens = data.int("inputTokens"),
                            outputTokens = data.int("outputTokens"),
                            cachedTokens = data.int("cachedReadTokens"),
                            cacheCreationTokens = data.int("cachedWriteTokens"),
                            totalTokens = data.int("totalTokens"),
                            reasoningTokens = data.int("thoughtTokens"),
                        )
                    })
                },
                turnResults = emptyList(),
                continuationPending = false,
            ))
        }
        val explicitOutcome = if (current.provider.id == "agy")
            AgyNativeOutcomeReader.stop(result.str("stopReason"), result["error"], System.currentTimeMillis()) else null
        change(id) {
            val hookOutcome = if (current.provider.id == "agy" && it.nativeHooksLive)
                it.nativeHookEvents.lastOrNull { event ->
                    event.nativeSessionId == it.transcript.conversation.sessionId &&
                        event.event in setOf("PreInvocation", "PostInvocation", "Stop")
                }?.takeIf { event -> event.event == "Stop" && event.observedAtMs >= it.nativeActivityAtMs &&
                    System.currentTimeMillis() - event.observedAtMs in 0L..30_000L }?.let(::agyStopOutcome)
            else null
            val nativeOutcome = if (explicitOutcome == null ||
                explicitOutcome.kind in setOf(AgyFailureKind.UNKNOWN, AgyFailureKind.INTERRUPTED))
                hookOutcome ?: explicitOutcome else explicitOutcome
            it.copy(
            canSteer = false,
            error = nativeOutcome?.takeUnless { outcome -> outcome.kind == AgyFailureKind.CANCELLED }?.notice() ?: it.error,
            turnPhase = nativeOutcome?.let(::agyOutcomePhase) ?: when (result.str("stopReason")) {
                "cancelled" -> AgentRunPhase.CANCELED
                "end_turn" -> AgentRunPhase.COMPLETED
                "max_tokens", "max_turn_requests", "refusal" -> AgentRunPhase.INTERRUPTED
                else -> AgentRunPhase.IDLE
            },
        ) }
        executor.cancel?.cancel()
        }
    }

    fun steer(id: String, text: String, onNotSent: (String) -> Unit = {}): Boolean {
        executionUnavailable(id)?.let { message -> change(id) { it.copy(error = message) }; return false }
        val executor = executors[id] ?: return false
        val client = executor.client?.takeIf { it.isOpen } ?: return false
        val session = stateOrNull(id) ?: return false
        if (!session.canSteer || text.isBlank() || executor.steering?.isActive == true ||
            executor.cancel?.isActive == true || session.elicitations.isNotEmpty() ||
            (session.transcript.provider.id == "agy" && session.approvals.isNotEmpty())) return false
        val turn = executor.turn
        val chain = executor.nativePromptChain
        change(id) { it.copy(canSteer = false) }
        var deliveryAttempted = false
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val conversation = session.transcript.conversation
            try {
                val wireText = if (session.transcript.provider.id == "agy") agyWirePrompt(id, text) else text
                val content = buildJsonArray { add(buildJsonObject { put("type", "text"); put("text", wireText) }) }
                if (session.transcript.provider.id != "agy") checkAccount(id, refreshAgy = true)
                if (session.transcript.provider.id == "agy" || !session.transcript.provider.usesManagedAgyAccount) {
                    refreshAgentAccount(id, executor, client)
                    checkAccount(id)
                }
                executionUnavailable(id)?.let { error(it) }
                check(executors[id] === executor && executor.turn === turn && turn?.isActive == true &&
                    executor.cancel?.isActive != true && state(id).generating) { "当前回合已结束，请重新发送" }
                val user = ChatMessage(conversationId = id, role = MessageRole.USER, content = text, isSupplement = true)
                val checkpointStorage = ProjectCheckpoints.storageScope(runtimeForSession(id)?.id ?: "unavailable")
                val checkpointEligible = !AuthPreferences.isRemoteEndpoint() &&
                    ProjectCheckpoints.mayCheckpoint(conversation.workspaceUri, checkpointStorage)
                if (chain != null) {
                    check(executor.nativePromptChain === chain && chain.start(content)) { "当前回合已结束，请重新发送" }
                    deliveryAttempted = true
                } else {
                    deliveryAttempted = true
                    val result = client.steer(conversation.sessionId, content)
                    when (result.str("outcome")) {
                        "injected" -> Unit
                        "promptRequired" -> {
                            deliveryAttempted = false
                            error("当前回合已结束，请重新发送")
                        }
                        else -> error("Agent 未确认追加指令")
                    }
                }
                val checkpointUser = if (checkpointEligible) {
                    ProjectCheckpoints.beforeTurnInBackground(conversation.agent, id, conversation.workspaceUri,
                        user.id, text, storage = checkpointStorage)
                    user.copy(checkpointKey = user.id)
                } else user
                change(id, persist = true) { current ->
                    val messages = current.transcript.messages
                    val withUser = if (messages.lastOrNull()?.role == MessageRole.ASSISTANT)
                        messages.dropLast(1) + checkpointUser + messages.last() else messages + checkpointUser
                    current.copy(transcript = current.transcript.copy(messages = withUser))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                change(id) { it.copy(error = failure.message ?: "追加指令失败") }
            } finally {
                if (executors[id] === executor && executor.turn === turn && turn?.isActive == true) change(id) {
                    it.copy(canSteer = executor.cancel?.isActive != true && it.generating &&
                        (chain?.canSteer ?: client.supportsSteeringExtension))
                }
            }
        }
        executor.steering = job
        if (!job.start()) return false
        job.invokeOnCompletion { if (!deliveryAttempted) onNotSent(id) }
        return true
    }

    /** Use the live negotiated catalogue, not a remembered model/provider assumption. */
    fun supportsDirectAttachment(id: String?, mime: String): Boolean {
        val prompt = id?.let { executors[it]?.client }?.takeIf { it.isOpen }
            ?.capabilities?.obj("promptCapabilities") ?: return false
        return when {
            mime.startsWith("image/") -> prompt["image"] == JsonPrimitive(true)
            mime.startsWith("audio/") -> prompt["audio"] == JsonPrimitive(true)
            ai.antigem.data.files.AttachedFiles.isInlineTextMime(mime) ->
                prompt["embeddedContext"] == JsonPrimitive(true)
            else -> false
        }
    }

    /** ACP embeddedContext: send user-selected small UTF-8 files as real resources, not synthetic prompts. */
    private fun nativeTextResource(runtime: RuntimeEnvironment, attachment: ChatAttachment, remaining: Int): Pair<JsonObject, Int>? {
        val mime = attachment.mimeType ?: return null
        if (!mime.startsWith("text/") && mime !in setOf("application/json", "application/xml",
                "application/yaml", "application/x-yaml", "application/javascript")) return null
        if (remaining <= 0) return null
        if (attachment.path.isBlank()) {
            val text = ai.antigem.data.files.AttachedFiles.decodeInlineText(attachment) ?: return null
            val size = text.toByteArray(Charsets.UTF_8).size
            if (size > remaining) return null
            return buildJsonObject {
                put("type", "resource")
                put("resource", buildJsonObject {
                    put("uri", "attachment://agclio/${android.net.Uri.encode(attachment.id)}/${android.net.Uri.encode(attachment.name)}")
                    put("mimeType", mime)
                    put("text", text)
                })
            } to size
        }
        val file = readableAttachment(runtime, attachment.path) ?: return null
        if (file.length() > remaining.toLong()) return null
        return runCatching {
            val bytes = file.inputStream().use { input ->
                val output = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    require(output.size() + count <= remaining)
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
            val text = Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()
            require(!text.contains('\u0000'))
            buildJsonObject {
                put("type", "resource")
                put("resource", buildJsonObject {
                    put("uri", File(RuntimeEnvironments.projectPathForRuntime(app, runtime, attachment.path)).toURI().toString())
                    put("mimeType", mime)
                    put("text", text)
                })
            } to bytes.size
        }.getOrNull()
    }

    private fun readableAttachment(runtime: RuntimeEnvironment, path: String): File? =
        ai.antigem.data.local.RustPublicServices.sharedReadableFile(path)
            ?: if (runtime.identity.type != RuntimeEnvironmentType.INDEPENDENT_LINUX)
                File(path).takeIf { it.isFile && it.canRead() } else null

    /** Native prompt content first; existing shared paths remain the compatibility input. */
    private fun prepareAttachment(runtime: RuntimeEnvironment, attachment: ChatAttachment, capabilities: JsonObject): ChatAttachment {
        val prompt = capabilities.obj("promptCapabilities")
        val inline = ((attachment.isImage || attachment.mimeType?.startsWith("image/") == true) && prompt?.get("image") == JsonPrimitive(true)) ||
            ((attachment.isAudio || attachment.mimeType?.startsWith("audio/") == true) && prompt?.get("audio") == JsonPrimitive(true))
        if (inline && !attachment.base64.isNullOrBlank()) return attachment
        if (prompt?.get("embeddedContext") == JsonPrimitive(true) &&
            ai.antigem.data.files.AttachedFiles.decodeInlineText(attachment) != null) return attachment
        require(attachment.path.isNotBlank()) { "无法读取附件：${attachment.name}" }
        val file = if (inline) readableAttachment(runtime, attachment.path) else null
        val encoded = if (file != null && file.length() <= 10 * 1024 * 1024)
            Base64.encodeToString(file.readBytes(), Base64.NO_WRAP) else null
        return attachment.copy(base64 = encoded)
    }

    private fun controlNotice(message: String) {
        android.widget.Toast.makeText(app, message, android.widget.Toast.LENGTH_SHORT).show()
    }

    /** ACP session configuration is independent of the foreground prompt. */
    private fun runControl(id: String, block: suspend (Executor, AcpClient) -> Unit) {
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
                        try { block(owner, connected) }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (failure: Exception) {
                            controlNotice(failure.message ?: "ACP 设置未获确认。")
                            throw failure
                        }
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

    fun setLegacyOption(id: String, model: Boolean, value: String) = runControl(id) { executor, client ->
        val record = state(id).transcript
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

    fun setOption(id: String, configId: String, value: JsonPrimitive) = runControl(id) { executor, client ->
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
                    val options = result["configOptions"] as? JsonArray
                    if (options == null) {
                        controlNotice("ACP 设置已提交，原生配置状态暂未确认。")
                    } else {
                        change(id, persist = true) {
                            val setup = JsonObject(it.transcript.setup.orEmpty() + ("configOptions" to options))
                            it.copy(transcript = it.transcript.copy(setup = setup, selectedMode = setup.nativeMode()))
                        }
                    }
                }
            }
        })
    }

    fun resolveApproval(id: String, request: JsonObject, optionId: String?) {
        val current = stateOrNull(id) ?: return
        val approval = current.approval?.takeIf { it.request === request } ?: return
        if (current.transcript.provider.id == "agy" &&
            (executors[id]?.let { ownsInteraction(it, current, approval.nativeSessionId) } != true ||
                executionUnavailable(id) != null || agyAuthBusy(current.transcript.runtimeId))) {
            approval.reply.complete(permissionResult(null))
            return
        }
        val options = approval.request.obj("params")?.get("options") as? JsonArray
        if (optionId == null || options.orEmpty().filterIsInstance<JsonObject>().any { it.str("optionId") == optionId }) {
            approval.reply.complete(permissionResult(optionId))
        }
    }

    private fun cancelApprovals(id: String, nativeSessionId: String? = null) {
        stateOrNull(id)?.approvals?.filter { nativeSessionId == null || it.nativeSessionId == nativeSessionId }
            ?.forEach { it.reply.complete(permissionResult(null)) }
        stateOrNull(id)?.elicitations?.filter { nativeSessionId == null || it.nativeSessionId == nativeSessionId }
            ?.forEach { it.reply.complete(elicitationResult("cancel")) }
    }

    /** The current native capability grants cancel only; never prompt/load/resume a child. */
    suspend fun cancelNativeChild(id: String, childId: String): Unit = withContext(Dispatchers.Main.immediate) {
        val current = stateOrNull(id) ?: error("ACP 会话已关闭")
        check(current.transcript.provider.id == "agy" && current.connected) { "请先连接 AGY 原生会话" }
        val executor = executors[id] ?: error("ACP 会话已关闭")
        val client = executor.client?.takeIf { it.isOpen } ?: error("ACP 连接已断开")
        val projection = executor.subagents ?: error("未收到原生子会话声明")
        checkAccount(id)
        executionUnavailable(id)?.let { error(it) }
        check(!agyAuthBusy(current.transcript.runtimeId) && executors[id] === executor && executor.client === client &&
            executor.subagents === projection && client.isOpen && projection.registry.canCancel(childId)) {
            "当前子会话未声明取消权限"
        }
        // Resolve pending requests before suspending for the transport write.
        // New requests may belong to subsequent work; a confirmed cancelled
        // update handles any requests still pending for this child.
        cancelApprovals(id, childId)
        client.cancel(childId)
        // A successful write is not confirmation that work has stopped.
    }

    fun cancel(id: String) {
        val executor = executors[id] ?: return
        val current = stateOrNull(id) ?: return
        val turn = executor.turn?.takeIf { it.isActive }
        val nativeAgy = current.transcript.provider.id == "agy"
        val root = current.transcript.conversation.sessionId
        // AGY may still have native background work after a prompt response.
        if (turn == null && (!nativeAgy || !current.connected || root.isBlank() || executor.client?.isOpen != true)) return
        if (executor.cancel?.isActive == true) return
        val cancellation = scope.launch(start = CoroutineStart.LAZY) {
            change(id) { it.copy(canSteer = false) }
            executor.steering?.cancel()
            cancelApprovals(id, root.takeIf { nativeAgy && it.isNotBlank() })
            val client = executor.client
            try {
                if (client != null) {
                    client.cancel(root)
                    if (turn != null) delay(5_000)
                }
            } catch (cancelled: CancellationException) {
                // The prompt already settled, or the executor was disconnected.
                throw cancelled
            } catch (failure: Exception) {
                if (turn == null && executors[id] === executor) {
                    change(id) { it.copy(error = failure.message ?: "ACP 后台取消发送失败") }
                }
                // An active prompt retains the existing connection shutdown fallback.
            }
            if (turn != null && executors[id] === executor && executor.turn === turn && turn.isActive) {
                if (nativeAgy && executor.client?.isOpen == true) {
                    // Closing an AGY process would also kill descendants not
                    // covered by the native foreground cancellation.
                    change(id) { it.copy(error = "已请求 AGY 取消，原生回合尚未结束；仍在等待状态确认。") }
                } else {
                    executor.client?.close()
                    executor.client = null
                    turn.cancel()
                }
            }
        }
        executor.cancel = cancellation
        cancellation.start()
    }

    /** One executor per conversation. Require native close and load so the fork
     * can be released and its actual history loaded by its own executor. */
    fun canFork(id: String): Boolean {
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

    fun fork(id: String, onCreated: (String) -> Unit) {
        if (!canFork(id)) {
            change(id) { it.copy(error = "当前 ACP 未声明可安全使用的原生分叉、关闭及历史加载能力，或会话尚未空闲。") }
            return
        }
        run(id) { executor, client, _ ->
            val source = state(id)
            val record = source.transcript
            val nativeId = record.conversation.sessionId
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
            val mcpServers = effectiveMcpServers(record.provider, record.conversation.agent, client, runtime.id)
            verify()
            val result = client.forkSession(nativeId, cwd, mcpServers)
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

    // This remains an application label; no standardized native rename/rewind
    // RPC is assumed. Native commands are available only via negotiated menu.
    fun rename(id: String, title: String) = editConversation(id) { it.copy(title = title) }
    fun archive(id: String, archived: Boolean) = editConversation(id) { it.copy(archived = archived) }

    /** A workspace is bound by session/new (or the provider's fixed directory). */
    fun canUpdateWorkspace(id: String): Boolean =
        stateOrNull(id)?.let {
            !it.busy && !it.connecting && !it.connected &&
                it.transcript.conversation.sessionId.isBlank() &&
                it.transcript.provider.directory.isBlank() &&
                executors[id]?.turn?.isActive != true
        } == true

    fun updateWorkspace(id: String, workspace: String): Boolean {
        val path = ai.antigem.data.local.RuntimeEnvironments.appWorkspacePath(app, workspace)
        if (path.isNotEmpty() && !path.startsWith("/")) return false
        val current = stateOrNull(id) ?: return false
        val currentPath = ai.antigem.data.local.RuntimeEnvironments.appWorkspacePath(
            app,
            current.transcript.conversation.workspaceUri,
        )
        if (currentPath == path) return true
        if (!canUpdateWorkspace(id)) return false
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

    private fun selectedDirectory(conversation: Conversation): String =
        conversation.workingDirectory?.takeIf { it.isNotBlank() } ?: conversation.workspaceUri.removePrefix("file://")

    private fun resolveDirectory(selection: String, runtime: RuntimeEnvironment = RuntimeEnvironments.current(app)): String {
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

    fun changeWorkingDirectory(id: String, selection: String): String? {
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

    /** Startup preferences are global; native files belong to their own runtime. */
    private fun agySessions(runtimeId: String? = null): List<SessionState> =
        sessions.value.values.filter {
            it.transcript.provider.id == "agy" && (runtimeId == null || it.transcript.runtimeId == runtimeId)
        }

    fun canReloadAgyPermissions(runtimeId: String? = null): Boolean = !agyAuthBusy(runtimeId) &&
        agySessions(runtimeId).none {
            it.busy || it.connecting || it.generating || it.approvals.isNotEmpty() ||
                it.elicitations.isNotEmpty() || it.runSnapshot().phase.isActive ||
                it.runSnapshot().allTasksIdle == false
        }

    fun reloadAgyPermissions(fullAccess: Boolean? = null, runtimeId: String? = null): Boolean {
        val target = if (fullAccess != null) null else runtimeId
        if (!canReloadAgyPermissions(target)) return false
        if (fullAccess != null) AcpPreferences.get(app).agyFullAccess = fullAccess
        val affected = agySessions(target)
        val connected = affected.filter { it.connected }.map { it.transcript.conversation.id }
        closeAgyTransports(target)
        affected.forEach { disconnect(it.transcript.conversation.id) }
        connected.forEach(::ensureConnected)
        if (AcpPreferences.get(app).selection(AgentKind.AGY) == "acp" && connected.isEmpty()) {
            if (target == null) prepareAgyConnection()
            else RuntimeEnvironments.byId(app, target)?.let { runtime ->
                if (executionUnavailable(runtime) == null) warmAgyTransport(runtime, "")
            }
        }
        return true
    }

    fun disconnectProvider(providerId: String) {
        if (providerId == "agy") closeAgyTransports()
        sessions.value.values.filter { it.transcript.provider.id == providerId }
            .forEach { disconnect(it.transcript.conversation.id) }
    }

    fun disconnectAll() {
        closeAgyTransports()
        sessions.value.keys.toList().forEach { disconnect(it) }
    }

    private fun disconnect(id: String, nativeDeleted: Boolean = false) {
        cancelApprovals(id)
        val executor = executors.remove(id) ?: return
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

    fun delete(id: String, onDeleted: () -> Unit = {}) {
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
        job.start()
    }

    private fun removeLocalTranscript(id: String, nativeDeleted: Boolean = false) {
        disconnect(id, nativeDeleted)
        mutableSessions.value -= id
        transcriptStore.delete(id)
        val connection = ai.antigem.data.local.RustPublicServices.editorConnectionScope()
        scope.launch(Dispatchers.IO) {
            File(app.filesDir, "acp-attachments/$id").deleteRecursively()
            ai.antigem.data.files.AttachedFiles.deleteChatCopies(app, id, connection)
        }
    }

    private fun run(
        id: String,
        connecting: Boolean = false,
        generating: Boolean = false,
        onNotSent: ((String) -> Unit)? = null,
        onStarted: (() -> Unit)? = null,
        onRollback: (() -> Unit)? = null,
        block: suspend (Executor, AcpClient, () -> Unit) -> Unit,
    ): Boolean {
        executionUnavailable(id)?.let { message ->
            change(id) { it.copy(error = message) }
            return false
        }
        val state = stateOrNull(id) ?: return false
        if (state.transcript.provider.usesManagedAgyAccount && agyAuthBusy(state.transcript.runtimeId)) {
            change(id) { it.copy(error = "AGY 正在登录或退出，请完成账号操作后重试") }
            return false
        }
        val executor = executors.getOrPut(id) { Executor() }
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
                if (state(id).transcript.provider.usesManagedAgyAccount && state(id).transcript.provider.id != "agy") checkAccount(id, refreshAgy = true)
                resolveDirectory(selectedDirectory(state(id).transcript.conversation),
                    checkNotNull(runtimeForSession(id)) { "此 ACP 会话的原运行环境不可用。" })
                val existing = executor.client?.takeIf { it.isOpen }
                val client = existing ?: connect(id, executor)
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
                        error = if (it.transcript.provider.id == "agy" && failure is AcpRpcException)
                            AgyNativeOutcomeReader.rpc(failure.error, System.currentTimeMillis()).notice()
                            else failure.message ?: "ACP 执行失败",
                        turnPhase = if (generating) AgentRunPhase.FAILED else it.turnPhase,
                    ) }
                }
            } finally {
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
        onStarted?.invoke()
        if (!job.start()) {
            onRollback?.invoke()
            return false
        }
        if (onNotSent != null) job.invokeOnCompletion { if (!retained) onNotSent(id) }
        return true
    }

    private fun finishTurn(id: String, connected: Boolean, preserveNativeWork: Boolean = false) {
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
        if (!foregroundAcpActive && connected) scheduleIdlePause()
    }

    private suspend fun connect(id: String, executor: Executor): AcpClient {
        val record = state(id).transcript
        if (record.provider.id != "agy") return connectSession(id, executor)
        val runtime = checkNotNull(runtimeForSession(id)) { "此 ACP 会话的原运行环境不可用。" }
        val key = agyTransportKey(runtime, selectedDirectory(record.conversation))
        return agyTransportLocks.getOrPut(key) { Mutex() }.withLock {
            suspend fun attempt(includeUnverified: Boolean): AcpClient {
                val transport = getAgyTransport(runtime, key, retryRejected = true, includeUnverified = includeUnverified)
                transport.setupId = id
                return try {
                    connectSession(id, executor, transport)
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

    private suspend fun connectSession(id: String, executor: Executor, shared: AgyTransport? = null): AcpClient {
        val record = state(id).transcript
        val conversation = record.conversation
        if (record.provider.id == "agy" || !record.provider.usesManagedAgyAccount) change(id) { it.copy(transcript = it.transcript.copy(authentication = null)) }
        val revision = ++executor.connectionRevision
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
                val launch = launch(runtime, record.provider, selectedDirectory(conversation))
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
            if (!executor.restoring) {
                executor.cachedChildren = emptyList()
                executor.cachedDirected = emptyList()
            }
            executor.backgroundMessageId = null
            if (newNativeSession || conversation.sessionId.isBlank()) executor.pendingSessionUpdates = emptyList()
            executor.replay.clear()
            executor.replayedPlanRemovals.clear()
            // AGY owns its tools, MCP configuration and permissions. Do not send
            // third-party filter metadata or inject client tools, even on restore.
            val mcpServers = effectiveMcpServers(record.provider, record.conversation.agent, client, runtime.id)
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
                    val returnedId = response.str("sessionId") ?: conversation.sessionId.takeIf { executor.restoring }
                    require(!returnedId.isNullOrBlank()) { "ACP Agent 未返回会话标识" }
                    check(record.provider.id != "agy" || !executor.restoring || returnedId == conversation.sessionId) {
                        "AGY 恢复返回了不同的原生会话标识"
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
            var setup = if (executor.restoring) client.restoreSession(conversation.sessionId, directory, mcpServers,
                onSetupResponse = onSetupResponse)
                else client.newSession(directory, mcpServers, onSetupResponse = onSetupResponse)
            val sessionId = setup.str("sessionId") ?: conversation.sessionId.takeIf { executor.restoring }
            require(!sessionId.isNullOrBlank()) { "ACP Agent 未返回会话标识" }
            check(record.provider.id != "agy" || !executor.restoring || sessionId == conversation.sessionId) {
                "AGY 恢复返回了不同的原生会话标识，已停止连接，不会自动替换会话。"
            }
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
            val pendingUpdates = executor.pendingSessionUpdates.orEmpty()
            val pendingLiveUpdates = executor.pendingLiveSessionUpdates.orEmpty()
            executor.pendingSessionUpdates = null
            executor.pendingLiveSessionUpdates = null
            executor.restoring = false
            executor.client = client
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
            executor.restoring = false
            executor.pendingSessionUpdates = null
            executor.pendingLiveSessionUpdates = null
            executor.replay.clear()
            executor.replayedPlanRemovals.clear()
        }
    }

    private fun JsonObject.modeOption(): JsonObject? =
        (get("configOptions") as? JsonArray)?.filterIsInstance<JsonObject>()
            ?.firstOrNull { it.isAcpModeOption() }

    private fun JsonObject.nativeMode(): String? {
        val config = modeOption()
        return if (config != null) config.str("currentValue") else obj("modes")?.str("currentModeId")
    }

    private suspend fun restoreMode(client: AcpClient, record: Transcript, sessionId: String, setup: JsonObject,
        preferredMode: String? = null): JsonObject {
        val preferred = preferredMode ?: record.selectedMode ?: RustPermissionManager.acpLaunchPermissions(
            context = app,
            providerId = record.provider.id,
            applyPermissionMode = true
        ).getOrNull()?.restoreModeId ?: return setup
        val config = setup.modeOption()
        if (config != null) {
            val supported = config.acpSelectEntries().any { it.str("value") == preferred }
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

    private fun ownsInteraction(executor: Executor, state: SessionState, nativeSessionId: String?): Boolean {
        if (nativeSessionId.isNullOrBlank()) return false
        val projection = executor.subagents
        return if (state.transcript.provider.id == "agy")
            projection?.registry?.owns(nativeSessionId) == true
        else nativeSessionId == state.transcript.conversation.sessionId
    }

    private suspend fun requestApproval(id: String, executor: Executor, revision: Long, request: JsonObject,
        registered: () -> Unit = {}): JsonObject {
        val reply = CompletableDeferred<JsonObject>()
        val approval = Approval(request, reply)
        return try {
            val accepted = withContext(Dispatchers.Main.immediate) {
                val current = stateOrNull(id)
                val accepted = if (executors[id] !== executor || executor.connectionRevision != revision || current == null ||
                    !ownsInteraction(executor, current, approval.nativeSessionId) ||
                    (current.transcript.provider.id == "agy" && (executionUnavailable(id) != null || agyAuthBusy(current.transcript.runtimeId)))
                ) false
                else {
                    // Native launch policy is evaluated by the CLI. Any request it still
                    // emits is a real approval and must remain visible to the user.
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

    private suspend fun requestElicitation(id: String, executor: Executor, revision: Long, request: JsonObject,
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

    fun answerElicitation(conversationId: String, requestId: String, action: String, content: JsonObject? = null): Boolean {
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

    private fun update(id: String, executor: Executor, envelope: JsonObject) {
        if (envelope.str("method") == "elicitation/complete") {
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
        change(id) { state ->
            val transcript = state.transcript
            val sessionId = transcript.conversation.sessionId
            if (envelope.str("method") == "session/update" && !acpEnvelopeHasSession(envelope, sessionId)) return@change state
            val setup = when (update?.str("sessionUpdate")) {
                "config_option_update" -> if (update["configOptions"] is JsonArray)
                    JsonObject(transcript.setup.orEmpty() + ("configOptions" to update.getValue("configOptions")))
                    else transcript.setup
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
                    val target = existing ?: ChatMessage(conversationId = id, role = MessageRole.ASSISTANT, content = "")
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
            if (conversation != transcript.conversation || setup != transcript.setup || selectedMode != transcript.selectedMode ||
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
    private fun startNativeHookObservation(id: String, executor: Executor, revision: Long,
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
                            ?.let(::agyStopOutcome)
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

    private fun newSubagentProjection(id: String, rootId: String, setup: AcpChildSetup) =
        AcpSubagentProjection(rootId, setup, onChildCancelled = { childId -> cancelApprovals(id, childId) },
            resumeChildren = if (setup == AcpChildSetup.RESUME) executors[id]?.cachedChildren.orEmpty() else emptyList(),
            resumeDirected = if (setup == AcpChildSetup.RESUME) executors[id]?.cachedDirected.orEmpty() else emptyList()
        ) { sessionId, history, event, startNew ->
            replay(sessionId, history, event, routeNativeTools = true, providerId = state(id).transcript.provider.id, startNew = startNew,
                knownChild = { childId -> executors[id]?.subagents?.registry?.child(childId) != null })
        }

    private fun publishSubagents(id: String, executor: Executor) {
        val projection = executor.subagents ?: return
        val children = retainAcpChildHistory(executor.cachedChildren, projection.snapshot())
        val directed = retainAcpDirectedHistory(executor.cachedDirected, projection.rootDirectedMessages())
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

    private fun replay(id: String, history: MutableList<ChatMessage>, update: JsonObject, routeNativeTools: Boolean,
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
            history += ChatMessage(conversationId = id, role = role, content = "", isStreaming = role == MessageRole.ASSISTANT)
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

    private fun reduce(messages: List<ChatMessage>, event: JsonObject, knownChild: (String) -> Boolean, providerId: String): List<ChatMessage> =
        messages.replaceLast { message -> reduceMessage(message, event, knownChild, providerId) }

    private fun reduceMessage(message: ChatMessage, event: JsonObject, knownChild: (String) -> Boolean, providerId: String): ChatMessage {
        if (message.role != MessageRole.ASSISTANT || !message.isStreaming) return message
        val text = event.obj("content")?.str("text").orEmpty()
        val updated = when (event.str("sessionUpdate")) {
            "agent_message_chunk" -> if (text.isEmpty()) message else message.copy(content = message.content + text)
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
                val rawOutput = event["rawOutput"]
                val raw = rawOutput as? JsonObject
                val blocks = event["content"] as? JsonArray
                val textOutput = blocks?.mapNotNull { block ->
                    val item = block as? JsonObject ?: return@mapNotNull null
                    when (item.str("type")) {
                        "diff", "session" -> null
                        "terminal" -> item.str("terminalId")?.takeIf { it.isNotBlank() }?.let { "terminal: $it" }
                        else -> item.obj("content")?.str("text") ?: item.str("text")
                    }
                }?.takeIf { it.isNotEmpty() }?.joinToString("\n")
                val nonStructuredBlocks = blocks?.filterNot { block ->
                    (block as? JsonObject)?.str("type") in setOf("diff", "session")
                }?.takeIf { it.isNotEmpty() }
                val output = when {
                    rawOutput is JsonPrimitive && rawOutput.isString -> rawOutput.content
                    raw?.str("output") != null -> raw.str("output")
                    raw?.str("stdout") != null || raw?.str("stderr") != null ->
                        listOfNotNull(raw?.str("stdout"), raw?.str("stderr")).joinToString("\n")
                    textOutput != null -> textOutput
                    rawOutput != null && rawOutput != JsonNull -> rawOutput.toString()
                    nonStructuredBlocks != null -> JsonArray(nonStructuredBlocks).toString()
                    else -> old?.output.orEmpty()
                }.orEmpty()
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

    private suspend fun refreshAgentAccount(id: String, executor: Executor, client: AcpClient) {
        val revision = executor.authRevision
        val connectionRevision = executor.connectionRevision
        val auth = if (state(id).transcript.provider.id == "agy") readAgyAuthStatus(client)
            else try { client.authenticationStatus() } catch (_: AcpRpcException) { null }
        if (executors[id] === executor && executor.connectionRevision == connectionRevision && executor.authRevision == revision) {
            if (auth != null) updateAuth(id, auth)
            else change(id) { it.copy(transcript = it.transcript.copy(authentication = null)) }
        }
    }

    private fun updateAuth(id: String, auth: JsonObject) {
        val record = stateOrNull(id)?.transcript ?: return
        if (record.provider.id == "agy") {
            val runtimeId = runtimeForSession(id)?.id
            val previous = mutableAgyAcpAccount.value?.takeIf { it.runtimeId == runtimeId }
            if (previous != null && !agyAuthBusy(runtimeId) && record.runtimeId == runtimeId) {
                val authState = auth.str("state")
                val email = auth.takeIf { authState != "unauthenticated" }?.let { accountIdentity(it, legacyEmail = true) }
                publishAgyAccount(previous.copy(state = authState, email = email,
                    verifiedSession = previous.verifiedSession && authState == "authenticated" && previous.email == email))
            }
        }
        change(id) { state ->
            val transcript = state.transcript
            state.copy(transcript = transcript.copy(
                authentication = auth,
                accountIdentity = transcript.accountIdentity ?: accountIdentity(auth, transcript.provider.id == "agy"),
            ))
        }
    }

    private suspend fun checkAccount(id: String, refreshAgy: Boolean = false) {
        val transcript = state(id).transcript
        if (transcript.provider.usesManagedAgyAccount) check(!agyAuthBusy(transcript.runtimeId)) { "AGY 账号操作正在进行" }
        if (transcript.provider.usesManagedAgyAccount && transcript.provider.id != "agy") {
            val executor = executors[id] ?: error("ACP 会话已关闭")
            if (refreshAgy) {
                check(!AgyAccounts.busy.value) { "AGY 正在切换账号，请稍后重试" }
                executor.verifiedAgyGeneration = AgyAccounts.executionGeneration
                executor.verifiedAgyAccount = try {
                    AgyAccounts.currentForExecution()?.takeIf { it.signedIn }?.email?.takeIf { it.isNotBlank() }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
            }
            check(!AgyAccounts.busy.value) { "AGY 正在切换账号，请稍后重试" }
            check(executor.verifiedAgyGeneration == AgyAccounts.executionGeneration) { "AGY 账号已切换，请重新确认并连接" }
            val account = executor.verifiedAgyAccount
            check(transcript.accountIdentity == null || transcript.accountIdentity == account) {
                "当前 AGY 账号与该会话绑定的账号不同"
            }
            if (transcript.accountIdentity == null && account != null) change(id, persist = true) {
                it.copy(transcript = it.transcript.copy(accountIdentity = account))
            }
            return
        }
        val auth = transcript.authentication
        check(auth != null || transcript.accountIdentity == null) { "无法确认已绑定的 ACP 账号" }
        if (auth == null) return
        if (auth.str("state") == "unauthenticated") {
            if (transcript.provider.id == "agy") {
                mutableAgyAcpAccount.value?.takeIf { it.runtimeId == runtimeForSession(id)?.id }?.let {
                    publishAgyAccount(it.copy(state = "unauthenticated", email = null, verifiedSession = false))
                }
            }
            error("请先在 Agent 账号管理中登录，再连接 ACP")
        }
        val expected = transcript.accountIdentity
        val current = accountIdentity(auth, transcript.provider.id == "agy")
        check(expected == null || expected == current) { "当前 ACP 账号与该会话绑定的账号不同" }
    }

    private fun accountIdentity(auth: JsonObject, legacyEmail: Boolean = false): String? {
        if (auth.str("state") == "unauthenticated") return null
        val account = (auth["accounts"] as? JsonArray)?.filterIsInstance<JsonObject>()
            ?.firstOrNull { it["active"] == JsonPrimitive(true) }
        if (account != null) {
            val email = account.str("email") ?: return null
            return if (legacyEmail) email else listOf(email, account["organization"]?.toString().orEmpty()).joinToString("|")
        }
        return if (legacyEmail) auth.str("email")?.takeIf { it.isNotBlank() } else null
    }

    private fun editConversation(id: String, edit: (Conversation) -> Conversation) = change(id, persist = true) {
        it.copy(transcript = it.transcript.copy(conversation = edit(it.transcript.conversation)))
    }

    private fun stateOrNull(id: String) = mutableSessions.value[id]
    private fun state(id: String) = mutableSessions.value.getValue(id)

    private fun change(id: String, persist: Boolean = false, transform: (SessionState) -> SessionState) {
        val current = stateOrNull(id) ?: return
        val next = transform(current)
        if (next != current) mutableSessions.value += id to next
        // Persist requests may flush earlier coalesced changes even if this transform is a no-op.
        if (persist) transcriptStore.save(next.transcript)
    }

    private fun permissionResult(option: String?) = buildJsonObject {
        put("outcome", buildJsonObject {
            put("outcome", if (option == null) "cancelled" else "selected")
            if (option != null) put("optionId", option)
        })
    }

    companion object {
        private const val CONTINUATION_PREFIX =
            "Context from the previous native session. Use as conversation history and continue in the current working directory: "

        @Volatile private var instance: AcpChatBackend? = null
        fun get(app: Application): AcpChatBackend = instance ?: synchronized(this) {
            instance ?: AcpChatBackend(app).also { instance = it }
        }

        private fun JsonObject.str(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull
        private fun JsonObject.int(key: String) = (get(key) as? JsonPrimitive)?.intOrNull ?: 0
        private fun <T> List<T>.replaceLast(transform: (T) -> T): List<T> =
            if (isEmpty()) this else transform(last()).let { next ->
                if (next == last()) this else toMutableList().apply { this[lastIndex] = next }
            }
    }
}

private val ACP_AUTH_URL_KEYS = listOf(
    "authUrl",
    "auth_url",
    "loginUrl",
    "login_url",
    "authorizeUrl",
    "authorize_url",
    "verificationUriComplete",
    "verification_uri_complete",
    "verificationUri",
    "verification_uri",
    "url",
    "uri",
    "link",
)

internal fun extractAcpSignInUrl(line: String): String? {
    val pattern = Regex("""https?://[^\s"'<>\u001b\])}]+""")
    return pattern.findAll(line).map { it.value.trimEnd('.', ',', ';') }.firstOrNull { url ->
        val uri = runCatching { java.net.URI(url) }.getOrNull()
        val scheme = uri?.scheme
        val host = uri?.host
        uri != null && uri.userInfo == null && !host.isNullOrBlank() &&
            (scheme == "https" || (scheme == "http" && host in setOf("127.0.0.1", "localhost")))
    }
}

internal fun extractAcpSignInUrl(element: JsonElement, depth: Int = 0): String? {
    if (depth > 8) return null
    return when (element) {
        is JsonPrimitive -> if (element.isString) extractAcpSignInUrl(element.content) else null
        is JsonObject -> {
            for (key in ACP_AUTH_URL_KEYS) {
                element[key]?.let { value ->
                    extractAcpSignInUrl(value, depth + 1)?.let { return it }
                }
            }
            for ((key, value) in element) {
                if (key == "jsonrpc" || key == "method" || key == "id" || key in ACP_AUTH_URL_KEYS) continue
                extractAcpSignInUrl(value, depth + 1)?.let { return it }
            }
            null
        }
        is JsonArray -> {
            for (item in element) {
                extractAcpSignInUrl(item, depth + 1)?.let { return it }
            }
            null
        }
        else -> null
    }
}

private val ACP_AUTH_IDENTITY_KEYS = listOf(
    "userNickname",
    "nickname",
    "userName",
    "username",
    "displayName",
    "email",
    "account",
    "login",
    "uid",
    "userId",
    "name",
)

internal fun extractAcpAuthIdentity(element: JsonElement, depth: Int = 0): String? {
    if (depth > 4) return null
    val obj = element as? JsonObject ?: return null
    for (key in ACP_AUTH_IDENTITY_KEYS) {
        val value = (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
        if (!value.isNullOrBlank()) return value
    }
    for (nestedKey in listOf("user", "userInfo", "account", "data", "profile")) {
        obj[nestedKey]?.let { nested ->
            extractAcpAuthIdentity(nested, depth + 1)?.let { return it }
        }
    }
    return null
}

internal fun parseCodeBuddyUserInfoAuth(element: JsonElement): JsonObject? {
    val obj = element as? JsonObject ?: return null
    val loggedInFlag = (obj["isLoggedIn"] as? JsonPrimitive)?.booleanOrNull
        ?: (obj["loggedIn"] as? JsonPrimitive)?.booleanOrNull
        ?: (obj["authenticated"] as? JsonPrimitive)?.booleanOrNull
    val hasToken = listOf("token", "accessToken", "access_token").any { key ->
        val top = (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.isNotBlank() == true
        val nested = (obj["data"] as? JsonObject)?.get(key)?.let {
            (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content?.isNotBlank() == true
        } == true
        top || nested
    }
    val identity = extractAcpAuthIdentity(obj)
    val authenticated = when {
        loggedInFlag == false -> false
        loggedInFlag == true -> true
        hasToken || identity != null -> true
        else -> false
    }
    return buildJsonObject {
        put("state", if (authenticated) "authenticated" else "unauthenticated")
        if (authenticated && !identity.isNullOrBlank()) put("email", identity)
    }
}
