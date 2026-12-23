package ai.antigem.data.agent.acp

import ai.antigem.data.session.AgclioV2ServicesClient

import ai.antigem.data.session.AgclioSessionClient

import ai.antigem.data.session.AcpProviderConfigDto
import ai.antigem.data.session.AcpProviderSource

import ai.antigem.data.local.hasSharedBridgeCapability

import ai.antigem.data.local.RustPublicServices

import ai.antigem.core.resources.R
import android.app.Application
import android.content.ComponentCallbacks2
import android.util.Base64
import ai.antigem.data.local.LocalAgentLifecycleSignal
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
import ai.antigem.data.agent.team.NativeTeamRuntime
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
import ai.antigem.domain.model.ModelUsageRecord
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
class AcpChatBackend private constructor(internal val app: Application) : AgentChatControlBackend {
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
        // ChatMessage.supplementDelivery is transient; a restart must never turn a pending send into a receipt.
        val unconfirmedSupplementIds: Set<String> = emptySet(),
        // Local Team result rows: false before any wire attempt, true from the last pre-write check.
        val pendingTeamRows: Map<String, Boolean> = emptyMap(),
        @kotlinx.serialization.Transient val awaitingFirstPrompt: Boolean = false,
    ) {
        val hasHistory: Boolean
            get() = !awaitingFirstPrompt && (conversation.sessionId.isNotBlank() || messages.isNotEmpty())
    }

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
        val promptTurnId: String? = null,
        val promptOutcome: AgentRunPhase? = null,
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

        val historyConversation: Conversation? get() =
            transcript.conversation.takeIf { transcript.hasHistory }?.let {
                if (it.isRunning == busy) it else it.copy(isRunning = busy)
            }

        fun contextSnapshot(): ContextWindowState {
            val controls = mapControls(connected).controls
            val ctx = controls.context
            val usageUpdate = transcript.updates.asReversed().firstNotNullOfOrNull {
                if (acpEnvelopeHasSession(it, transcript.conversation.sessionId))
                    it.obj("params")?.obj("update")?.takeIf { update -> update.str("sessionUpdate") == "usage_update" }
                else null
            }
            val compacting = transcript.provider.id == "opencode" && connected && generating &&
                !turnPhase.isTerminal && openCodeCompactionId != null
            if (ctx == null && usageUpdate == null && !compacting && openCodeCompactionCount == 0) return ContextWindowState.EMPTY
            fun updateCount(key: String): Long? = (usageUpdate?.get(key) as? JsonPrimitive)
                ?.takeUnless { it.isString }?.longOrNull
            val used = (updateCount("used") ?: ctx?.used)?.takeIf { it in 0..Int.MAX_VALUE.toLong() }?.toInt()
            val limit = (updateCount("size") ?: ctx?.limit)?.takeIf { it in 1..Int.MAX_VALUE.toLong() }?.toInt()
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
            val usageUpdate = transcript.updates.asReversed().firstNotNullOfOrNull {
                if (acpEnvelopeHasSession(it, transcript.conversation.sessionId))
                    it.obj("params")?.obj("update")?.takeIf { update -> update.str("sessionUpdate") == "usage_update" }
                else null
            }
            val costObj = usageUpdate?.obj("cost")
            val costAmount = (costObj?.get("amount") as? JsonPrimitive)?.doubleOrNull?.takeIf { it >= 0.0 }
            val costCurrency = costObj?.str("currency")?.takeIf { it.isNotBlank() }

            val replies = transcript.messages.filter { it.role == MessageRole.ASSISTANT &&
                (it.tokenUsage != null || it.nativeReportedTokens != null) }
            val usages = replies.mapNotNull { it.tokenUsage }
            val isAgy = transcript.provider.id == "agy"
            val normalized = usages.mapNotNull { u ->
                val components = listOf(u.promptTokens, u.outputTokens, u.reasoningTokens, u.cachedTokens,
                    u.cacheCreationTokens, u.totalTokens)
                if (components.any { it < 0 }) return@mapNotNull null
                val componentSum = u.promptTokens.toLong() + u.outputTokens + u.reasoningTokens +
                    u.cachedTokens + u.cacheCreationTokens
                if (isAgy) {
                    // AGY: preserve exact non-overlapping component invariant.
                    if (componentSum != u.totalTokens.toLong()) return@mapNotNull null
                    u
                } else {
                    if (componentSum == 0L && u.totalTokens <= 0) return@mapNotNull null
                    // Some ACP agents report inputTokens inclusive of cachedReadTokens; avoid double-counting.
                    val input = if (u.totalTokens > 0 && componentSum > u.totalTokens.toLong() && u.promptTokens >= u.cachedTokens) {
                        u.promptTokens - u.cachedTokens
                    } else u.promptTokens
                    u.copy(promptTokens = input)
                }
            }
            if (normalized.isEmpty() && costAmount == null) return SessionUsageSummary.EMPTY
            val totalDurationMs = transcript.messages.filter { it.role == MessageRole.ASSISTANT }
                .sumOf { it.responseDurationMs ?: 0L }
            val updatedAt = maxOf(
                replies.maxOfOrNull { it.createdAt } ?: 0L,
                transcript.contextUsageAtMs,
            )
            val fallbackModelId = mapControls(connected).controls.modelId.trim().ifBlank { "unknown" }
            val byModel = LinkedHashMap<String, ModelUsageRecord>()
            for (u in normalized) {
                val modelId = u.model?.trim()?.takeIf { it.isNotBlank() } ?: fallbackModelId
                val prev = byModel[modelId]
                byModel[modelId] = ModelUsageRecord(
                    modelId = modelId,
                    requestCount = (prev?.requestCount ?: 0) + u.requestCount.coerceAtLeast(1),
                    inputTokens = ((prev?.inputTokens?.toLong() ?: 0L) + u.promptTokens.toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                    outputTokens = ((prev?.outputTokens?.toLong() ?: 0L) + u.outputTokens.toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                    reasoningTokens = ((prev?.reasoningTokens?.toLong() ?: 0L) + u.reasoningTokens.toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                    cacheReadTokens = ((prev?.cacheReadTokens?.toLong() ?: 0L) + u.cachedTokens.toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                    cacheWriteTokens = ((prev?.cacheWriteTokens?.toLong() ?: 0L) + u.cacheCreationTokens.toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                    costUsd = if (prev?.costUsd != null || u.costUsd != null) (prev?.costUsd ?: 0.0) + (u.costUsd ?: 0.0) else null,
                )
            }
            if (byModel.isEmpty() && costAmount != null) {
                byModel[fallbackModelId] = ModelUsageRecord(modelId = fallbackModelId, costUsd = costAmount)
            }
            return SessionUsageSummary(
                conversationId = transcript.conversation.id,
                totalInputTokens = normalized.sumOf { it.promptTokens.toLong() },
                totalOutputTokens = normalized.sumOf { it.outputTokens.toLong() },
                totalReasoningTokens = normalized.sumOf { it.reasoningTokens.toLong() },
                totalCacheReadTokens = normalized.sumOf { it.cachedTokens.toLong() },
                totalCacheWriteTokens = normalized.sumOf { it.cacheCreationTokens.toLong() },
                totalRequests = normalized.size,
                totalDurationMs = totalDurationMs,
                totalCostUsd = costAmount,
                costCurrency = costCurrency,
                source = if (connected) MetricSource.EXACT else MetricSource.LAST_KNOWN,
                modelRecords = byModel.values.toList(),
                updatedAtMs = updatedAt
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
            val lastAssistantTool = transcript.messages.lastOrNull { it.role == MessageRole.ASSISTANT }
                ?.toolCalls?.lastOrNull { it.status == "RUNNING" }
            val passiveWait = (live && nativeRootTools.values.any(::isPassiveWaitToolName)) ||
                (generating && !phase.isTerminal && isPassiveWaitToolName(lastAssistantTool?.name))
            val label = when {
                passiveWait -> "后台观察中"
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
                turnId = promptTurnId,
                terminalConfirmed = phase.isTerminal && phase == promptOutcome,

            )
        }
    }

    internal class Executor {
        var runtime: RuntimeEnvironment? = null
        var ownerProfile: String? = null
        var steering: Job? = null
        var nativePromptChain: AgyAcpPromptChain? = null
        var sharedAgy: AgyTransport? = null
        var client: AcpClient? = null
        var turn: Job? = null
        @Volatile var backgroundPrompt: AcpBackgroundPrompt? = null
        var cancel: Job? = null
        var restoring = false
        val replay = mutableListOf<ChatMessage>()
        val replayedPlanRemovals = mutableSetOf<String>()
        var verifiedAgyAccount: String? = null
        var verifiedAgyGeneration = -1L
        var authRevision = 0L
        var connectionRevision = 0L
        val controlWrites = kotlinx.coroutines.sync.Mutex()
        val legacyModeOrder = AcpLegacyModeOrder()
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
        var teamEnrollment: NativeTeamRuntime.Enrollment? = null
        val pendingTeamDeliveries = ArrayDeque<AcpTeamDelivery>()
    }

    internal val acpWorker = Dispatchers.Default.limitedParallelism(1)
    internal val scope = CoroutineScope(SupervisorJob() + acpWorker)
    internal val v2Services: AgclioV2ServicesClient by lazy { AgclioV2ServicesClient.forSharedBridge() }

    /** Best-effort sync of custom/managed ACP provider mutations to Rust `/api/v2/acp/registry`. */
    fun syncRegistryUpsert(provider: AcpProvider) {
        if (provider.name.isBlank() || provider.command.firstOrNull().isNullOrBlank()) return
        if (!RustPublicServices.hasSharedBridgeCapability(AgclioSessionClient.CAPABILITY)) return
        val dto = AcpProviderConfigDto(
            id = provider.id,
            name = provider.name,
            command = provider.command,
            directory = provider.directory,
            environment = provider.environment,
            enabled = provider.enabled,
            registryId = provider.registryId,
            usesAgyAccount = provider.usesAgyAccount,
            iconUrl = provider.iconUrl,
            version = provider.version,
            managedInstallDir = provider.managedInstallDir,
            detectedRuntimeId = provider.detectedRuntimeId,
            source = if (!provider.managedInstallDir.isNullOrBlank()) AcpProviderSource.MANAGED else AcpProviderSource.MANUAL,
        )
        scope.launch(Dispatchers.IO) {
            runCatching { v2Services.upsertAcpProvider(dto) }
        }
    }

    /** Best-effort removal of a deleted ACP provider from Rust `/api/v2/acp/registry`. */
    fun syncRegistryDelete(id: String) {
        if (id.isBlank()) return
        if (!RustPublicServices.hasSharedBridgeCapability(AgclioSessionClient.CAPABILITY)) return
        scope.launch(Dispatchers.IO) {
            runCatching { v2Services.deleteAcpProvider(id) }
        }
    }
    private val backgroundRevision = MutableStateFlow(0L)
    val backgroundReadinessChanges = backgroundRevision.asStateFlow()

    internal fun signalBackgroundReadinessChanged() { backgroundRevision.update { it + 1 } }

    internal val executors = mutableMapOf<String, Executor>()

    internal fun changeLocalTeamSessions(conversation: Conversation, provider: AcpProvider, runtimeId: String) {
        mutableSessions.value += conversation.id to SessionState(Transcript(conversation, provider, runtimeId = runtimeId))
    }

    // A guest can expose a private host workspace only through its launch-time
    // mount. Ordinary sessions in the same runtime share a single ACP transport.
    internal data class AgyTransportKey(val runtimeId: String, val mountedWorkspace: String?, val localTeamChild: String? = null)
    internal class AgyTransport(val key: AgyTransportKey) {
        var client: AcpClient? = null
        var feedback: AgyNativeFeedbackLease? = null
        var authentication: JsonObject? = null
        val members = linkedMapOf<String, Pair<Executor, Long>>()
        var setupId: String? = null
    }
    internal val agyTransports = mutableMapOf<AgyTransportKey, AgyTransport>()
    internal val agyTransportLocks = mutableMapOf<AgyTransportKey, Mutex>()

    internal val mutableAgyAcpAccount = MutableStateFlow<AgyAcpAccount?>(null)
    val agyAcpAccount = mutableAgyAcpAccount.asStateFlow()
    internal val mutableAgyLoginUrl = MutableStateFlow<String?>(null)
    val agyLoginUrl = mutableAgyLoginUrl.asStateFlow()
    // All credential mutations are serialized on Main, including the interactive PTY.
    internal val agyAuthOperations = java.util.concurrent.ConcurrentHashMap<String, String>()
    internal fun agyAuthBusy(runtimeId: String?): Boolean =
        if (runtimeId == null) agyAuthOperations.isNotEmpty() else agyAuthOperations.containsKey(runtimeId)
    internal fun selectedAgyAuthBusy(): Boolean = agyAuthBusy(RuntimeEnvironments.current(app).id)
    data class QuotaState(val loading: Boolean = false, val data: JsonObject? = null, val error: String? = null,
        val runtimeId: String? = null, val accountIdentity: String? = null, val observedAtMs: Long? = null,
        val creditsEnabled: Boolean? = null)

    internal val mutableQuota = MutableStateFlow(QuotaState())
    internal var quotaJob: Job? = null
    val quota = mutableQuota.asStateFlow()
    // Chat quota is independent of the settings target; one observed account/runtime
    // snapshot is sufficient for the focused chat. No cross-account cache reuse.
    internal val sessionQuota = MutableStateFlow(QuotaState())
    internal var sessionQuotaJob: Job? = null
    internal var sessionQuotaRequest = 0L
    internal var sessionQuotaConversation: String? = null

    internal val mutableSessions = MutableStateFlow<Map<String, SessionState>>(emptyMap())
    val sessions = mutableSessions.asStateFlow()
    val draftModels = AcpDraftModels(this)
    internal val transcriptStore = AcpTranscriptStore(app, scope) { records ->
        val restored = records.associate { record ->
            val interrupted = record.messages.lastOrNull()?.isStreaming == true
            record.conversation.id to SessionState(record.copy(
                conversation = record.conversation.copy(acpProviderName = record.provider.name),
                messages = record.restoredMessages().replaceLast { it.copy(isStreaming = false) },
            ), error = if (interrupted) "上次 ACP 回复已中断，已保留本地内容" else null)
        }
        withContext(acpWorker) {
            val current = mutableSessions.value
            mutableSessions.value = if (current.isEmpty()) restored else restored + current
        }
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
        scope.launch {
            LocalAgentLifecycleSignal.trimMemoryEvents.collect { level ->
                if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
                    level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
                    level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
                ) {
                    trimInactiveSessionCaches()
                }
            }
        }
    }

    /**
     * Releases transient protocol payloads and caches for disconnected, idle ACP sessions under
     * memory pressure. Keeps `transcript.conversation`, `transcript.messages`, and control-relevant
     * `usage_update` / `available_commands_update` envelopes intact because `AcpTranscriptStore`
     * loads snapshots at startup and does not expose a per-session disk reload path.
     */
    internal fun trimInactiveSessionCaches() {
        discoveredCache.clear()
        for ((id, executor) in executors) {
            val state = mutableSessions.value[id]
            if (state != null && !state.busy && !state.generating && !state.connected && !state.connecting && !executor.restoring) {
                executor.replay.clear()
                executor.replayedPlanRemovals.clear()
                executor.pendingSessionUpdates = null
                executor.pendingLiveSessionUpdates = null
            }
        }
        val current = mutableSessions.value
        var changed = false
        val trimmed = LinkedHashMap<String, SessionState>(current.size)
        for ((id, state) in current) {
            if (state.busy || state.generating || state.connected || state.connecting ||
                state.approvals.isNotEmpty() || state.elicitations.isNotEmpty()
            ) {
                trimmed[id] = state
                continue
            }
            val prunedUpdates = pruneInactiveUpdates(state.transcript.updates)
            val nextTranscript = if (prunedUpdates.size != state.transcript.updates.size ||
                state.transcript.turnResults.isNotEmpty()
            ) {
                state.transcript.copy(
                    updates = prunedUpdates,
                    turnResults = emptyList(),
                )
            } else {
                state.transcript
            }
            val nextState = if (nextTranscript !== state.transcript || state.nativeHookEvents.isNotEmpty()) {
                changed = true
                state.copy(
                    transcript = nextTranscript,
                    nativeHookEvents = emptyList(),
                )
            } else {
                state
            }
            trimmed[id] = nextState
        }
        if (changed) mutableSessions.value = trimmed
    }

    private fun pruneInactiveUpdates(updates: List<JsonObject>): List<JsonObject> {
        if (updates.isEmpty()) return updates
        return updates.filter { envelope ->
            val type = ((envelope["params"] as? JsonObject)?.get("update") as? JsonObject)?.str("sessionUpdate")
            type == "usage_update" || type == "available_commands_update"
        }
    }

    internal fun localAgyAccount(): String? = if (AuthPreferences.currentRemoteMode) null else
        AgyAccounts.state.value?.current?.takeIf { it.signedIn }?.email?.takeIf { it.isNotBlank() }

    fun executionUnavailable(): String? = executionUnavailable(RuntimeEnvironments.current(app))

    internal data class LaunchConfig(val command: List<String>, val environment: Map<String, String>)

    internal val discoveredCache = ConcurrentHashMap<String, List<AcpProvider>>()

    internal data class PreparedCandidate(
        val provider: AcpProvider,
        val selected: RuntimeEnvironment,
        val directory: String,
        val configuredCommand: List<String>,
        val probeNames: List<String>,
    )

    internal data class BatchKey(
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

    data class HistorySync(val imported: Int, val existing: Int, val skipped: Int)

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

    internal val mutableProviderProbes = MutableStateFlow<Map<String, Probe>>(emptyMap())
    val providerProbes: StateFlow<Map<String, Probe>> = mutableProviderProbes.asStateFlow()

    fun cachedProbe(runtimeId: String, providerId: String): Probe? =
        mutableProviderProbes.value[probeCacheKey(runtimeId, providerId)]

    override fun sendPrompt(conversationId: String, content: String, attachments: List<ChatAttachment>): Boolean =
        sendPromptWithReceipt(conversationId, content, attachments) {}

    fun open(id: String) { run(id, connecting = true) { _, _, _ -> } }

    // This remains an application label; no standardized native rename/rewind
    // RPC is assumed. Native commands are available only via negotiated menu.
    fun rename(id: String, title: String) = editConversation(id) { it.copy(title = title) }
    fun archive(id: String, archived: Boolean) = editConversation(id) { it.copy(archived = archived) }


    fun prepareAgyConnection(selection: String = "") = prepareAgyConnectionImpl(selection)

    suspend fun fetchCatalog(forceRefresh: Boolean = false): CatalogResult = fetchCatalogImpl(forceRefresh)

    suspend fun scanLocalProviders(catalog: List<AcpCatalogEntry> = emptyList()): List<AcpProvider> =
        scanLocalProvidersImpl(catalog)

    suspend fun discover(forceRefresh: Boolean = true): Discovery = discoverImpl(forceRefresh)

    /** Account evidence from the owning native session, independent of the settings selection. */
    fun sessionAgyAccount(session: SessionState): AgyAcpAccount? = sessionAgyAccountImpl(session)

    /** Explicit, read-only discovery. Keep app IDs and Hub IDs in separate namespaces. */
    suspend fun syncAgyNativeHistory(): HistorySync = syncAgyNativeHistoryImpl()

    suspend fun probeAgyAccount(targetRuntimeId: String? = null): AgyAcpAccount =
        probeAgyAccountImpl(targetRuntimeId)

    suspend fun applySelectedAgyRelease(
        origin: ai.antigem.data.local.RuntimeEnvironmentIdentity,
        startIfStopped: Boolean = false,
    ) = applySelectedAgyReleaseImpl(origin, startIfStopped)

    fun finishAgyTerminalLogin(id: String) = finishAgyTerminalLoginImpl(id)

    suspend fun signInAgy(methodId: String = "oauth-personal"): AgyAcpAccount = signInAgyImpl(methodId)

    suspend fun signOutAgy(): AgyAcpAccount = signOutAgyImpl()

    suspend fun refreshProviderAuth(provider: AcpProvider): Probe = refreshProviderAuthImpl(provider)

    suspend fun probe(provider: AcpProvider): Probe = probeImpl(provider)

    suspend fun signInProvider(
        provider: AcpProvider,
        methodId: String,
        onAuthUrl: (String) -> Unit = {},
    ): Probe = signInProviderImpl(provider, methodId, onAuthUrl)

    suspend fun signOutProvider(provider: AcpProvider): Probe = signOutProviderImpl(provider)

    suspend fun buildTerminalLoginCommand(
        runtime: RuntimeEnvironment,
        provider: AcpProvider,
        method: AuthMethod? = null,
    ): String = buildTerminalLoginCommandImpl(runtime, provider, method)

    fun create(agent: AgentKind, provider: AcpProvider, workspace: String): Conversation =
        createImpl(agent, provider, workspace)

    override fun controls(conversationId: String) = controlsImpl(conversationId)

    /** Settings may show observed calls only for the currently verified account/runtime.
     * Workspace scope is an exact match, not proof of which configuration supplied the tool. */
    fun mcpUseObservations(runtimeId: String, workspace: String?): List<AgyMcpUseObservation> =
        mcpUseObservationsImpl(runtimeId, workspace)

    override fun quotas(conversationId: String): kotlinx.coroutines.flow.Flow<ai.antigem.data.agent.AgentQuotaStatus?> =
        quotasImpl(conversationId)

    override fun refreshQuotas(conversationId: String) = refreshQuotasImpl(conversationId)

    override fun connect(conversationId: String) = connectImpl(conversationId)

    override fun selectModel(conversationId: String, modelId: String) = selectModelImpl(conversationId, modelId)

    override fun controlBinding(conversationId: String, option: ai.antigem.data.agent.AgentControl) =
        acpControlBinding(conversationId, option.scope)

    override fun selectOption(
        request: ai.antigem.data.agent.AgentControlRequest,
        onComplete: (ai.antigem.data.agent.AgentControlWriteState) -> Unit,
    ) = submitAcpControl(request, onComplete)

    override fun selectOption(conversationId: String, optionId: String, choiceId: String) =
        selectOptionImpl(conversationId, optionId, choiceId)

    override fun answerApproval(conversationId: String, requestId: String, choiceId: String?) =
        answerApprovalImpl(conversationId, requestId, choiceId)

    fun sendPromptWithReceipt(
        conversationId: String,
        content: String,
        attachments: List<ChatAttachment>,
        onNotSent: (String) -> Unit,
    ): Boolean = sendPromptWithReceiptImpl(conversationId, content, attachments, onNotSent)

    fun sendPromptWithReceipt(
        conversationId: String, content: String, attachments: List<ChatAttachment>,
        onNotSent: (String) -> Unit, firstPrompt: AcpFirstPrompt?, onDispatched: (() -> Unit)?,
    ): Boolean = sendPromptWithReceiptImpl(conversationId, content, attachments, onNotSent, firstPrompt, onDispatched)

    /** ACP v1: invoke the advertised command in this live root session, never as a steer or resumed draft. */
    fun requestContextCompaction(id: String, nativeId: String, onNotSent: (String) -> Unit): Boolean {
        val state = stateOrNull(id) ?: return false
        val executor = executors[id] ?: return false
        val client = executor.client?.takeIf { it.isOpen } ?: return false
        val command = state.transcript.compactCommand(nativeId) ?: return false
        if (!state.connected || state.connecting || state.busy || state.generating || state.approvals.isNotEmpty() ||
            state.elicitations.isNotEmpty() || executor.cancel?.isActive == true || controls(id)?.canSend != true ||
            state.transcript.messages.none { it.role == MessageRole.USER }) return false
        return sendImpl(id, command, emptyList(), onNotSent, client, nativeId)
    }

    /** Explicit read-only inspection. Never opens/prompts a child session. */
    suspend fun inspectAgyNativeChildren(id: String, childId: String? = null): AgyNativeChildSnapshot =
        inspectAgyNativeChildrenImpl(id, childId)

    suspend fun inspectAgyNativeTasks(id: String): AgyNativeTaskSnapshot = inspectAgyNativeTasksImpl(id)

    fun ensureConnected(id: String) = ensureConnectedImpl(id)

    fun reconnectByUser(id: String) {
        if (executionUnavailable(id) != null) return
        allowExplicitProviderUse(id)
        val session = stateOrNull(id) ?: return
        if (session.connected || session.connecting || session.busy) return
        this.open(id)
    }

    fun send(
        id: String,
        text: String,
        attachments: List<ChatAttachment>,
        onNotSent: (String) -> Unit = {},
    ): Boolean = sendImpl(id, text, attachments, onNotSent)

    fun steer(
        id: String,
        text: String,
        onNotSent: (String) -> Unit = {},
        attachments: List<ChatAttachment> = emptyList(),
    ): Boolean = steerImpl(id, text, onNotSent, attachments)

    fun supportsDirectAttachment(id: String?, mime: String): Boolean = supportsDirectAttachmentImpl(id, mime)

    fun resolveApproval(id: String, request: JsonObject, optionId: String?) =
        resolveApprovalImpl(id, request, optionId)

    /** The current native capability grants cancel only; never prompt/load/resume a child. */
    suspend fun cancelNativeChild(id: String, childId: String): Unit = cancelNativeChildImpl(id, childId)

    fun cancel(id: String) = cancelImpl(id)

    /** One executor per conversation. Require native close and load so the fork
     * can be released and its actual history loaded by its own executor. */
    fun canFork(id: String): Boolean = canForkImpl(id)

    fun fork(id: String, onCreated: (String) -> Unit) = forkImpl(id, onCreated = onCreated)

    fun canForkFromAgyReply(id: String): Boolean = canForkFromAgyReplyImpl(id)

    fun forkFromAgyReply(id: String, messageId: String, onCreated: (String) -> Unit) =
        forkImpl(id, messageId, onCreated)

    /** A workspace is bound by session/new (or the provider's fixed directory). */
    fun canUpdateWorkspace(id: String): Boolean = canUpdateWorkspaceImpl(id)

    fun updateWorkspace(id: String, workspace: String): Boolean = updateWorkspaceImpl(id, workspace)

    fun changeWorkingDirectory(id: String, selection: String): String? = changeWorkingDirectoryImpl(id, selection)

    fun canReloadAgyPermissions(runtimeId: String? = null): Boolean = canReloadAgyPermissionsImpl(runtimeId)

    fun reloadAgyPermissions(fullAccess: Boolean? = null, runtimeId: String? = null): Boolean =
        reloadAgyPermissionsImpl(fullAccess, runtimeId)

    fun disconnectProvider(providerId: String) = disconnectProviderImpl(providerId)

    fun disconnectAll() = disconnectAllImpl()

    fun delete(id: String, onDeleted: () -> Unit = {}) = deleteImpl(id, onDeleted)

    fun answerElicitation(
        conversationId: String,
        requestId: String,
        action: String,
        content: JsonObject? = null,
    ): Boolean = answerElicitationImpl(conversationId, requestId, action, content)

    internal fun editConversation(id: String, edit: (Conversation) -> Conversation) = change(id, persist = true) {
        it.copy(transcript = it.transcript.copy(conversation = edit(it.transcript.conversation)))
    }

    internal fun stateOrNull(id: String) = mutableSessions.value[id]
    internal fun state(id: String) = mutableSessions.value.getValue(id)

    internal fun change(id: String, persist: Boolean = false, transform: (SessionState) -> SessionState) {
        val current = stateOrNull(id) ?: return
        val next = transform(current)
        if (next != current) {
            mutableSessions.value += id to next
            if (next.busy != current.busy || next.connected != current.connected ||
                next.connecting != current.connecting || next.generating != current.generating ||
                next.approvals.size != current.approvals.size || next.elicitations.size != current.elicitations.size ||
                next.turnPhase != current.turnPhase
            ) ai.antigem.data.local.LocalAgentLifecycleSignal.changed()
        }
        // Persist requests may flush earlier coalesced changes even if this transform is a no-op.
        if (persist) transcriptStore.save(next.transcript)
        val waiting = executors[id]?.takeIf { it.pendingTeamDeliveries.isNotEmpty() }
        if (waiting != null && next !== current && next.connected && !next.busy &&
            (current.busy || current.runSnapshot().phase.isActive) && !next.runSnapshot().phase.isActive
        ) drainTeamDeliveries(id, waiting)
    }

    internal fun permissionResult(option: String?) = buildJsonObject {
        put("outcome", buildJsonObject {
            put("outcome", if (option == null) "cancelled" else "selected")
            if (option != null) put("optionId", option)
        })
    }

    companion object {
        internal const val CONTINUATION_PREFIX =
            "Context from the previous native session. Use as conversation history and continue in the current working directory: "

        @Volatile private var instance: AcpChatBackend? = null
        fun get(app: Application): AcpChatBackend = instance ?: synchronized(this) {
            instance ?: AcpChatBackend(app).also { instance = it }
        }

        internal fun JsonObject.str(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull
        internal fun JsonObject.int(key: String) = (get(key) as? JsonPrimitive)?.intOrNull ?: 0
        internal fun <T> List<T>.replaceLast(transform: (T) -> T): List<T> =
            if (isEmpty()) this else transform(last()).let { next ->
                if (next == last()) this else toMutableList().apply { this[lastIndex] = next }
            }
    }
}
