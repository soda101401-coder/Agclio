package ai.antigem.data.agent.team

import android.app.Application
import ai.antigem.data.agent.acp.AcpTeamAdapter
import ai.antigem.data.agent.agy.AgyHubTeamProvider
import ai.antigem.data.agent.claude.ClaudeTeamProvider
import ai.antigem.data.agent.codex.CodexTeamProvider
import ai.antigem.data.agent.dsh.DshTeamProvider
import ai.antigem.data.agent.opencode.OpenCodeTeamProvider
import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.RuntimeEnvironment
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.RustLocalBridge
import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.localTeamControlEvents
import ai.antigem.data.local.localTeamEvents
import ai.antigem.data.local.localTeamHosts
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.json.JSONObject
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal class TeamRuntimeBinding(
    val runtime: RuntimeEnvironment,
    val workspace: String,
    val cwd: String,
    val profile: String,
    val isLive: () -> Boolean,
)

internal interface NativeTeamChild {
    val id: String
    suspend fun run(prompt: String, update: suspend (TeamSessionStatus) -> Unit): NativeTeamOutcome
    suspend fun message(text: String, mode: TeamDeliveryMode): Boolean
    suspend fun cancel(): Boolean
    suspend fun awaitNextTurn(update: suspend (TeamSessionStatus) -> Unit): NativeTeamOutcome? = null
    suspend fun close() {}
}

internal data class NativeTeamOutcome(val status: TeamSessionStatus, val summary: String = "")

internal interface NativeTeamProvider {
    val kinds: Set<AgentKind>
    val capabilities: TeamProviderCapabilities
        get() = TeamProviderCapabilities()
    fun supports(profile: TeamMemberProfile): Boolean = profile.agentKind in kinds
    suspend fun profiles(binding: TeamRuntimeBinding, filter: AgentKind?): List<TeamMemberProfile>
    suspend fun prepare(binding: TeamRuntimeBinding, request: TeamChildSpawnRequest): NativeTeamChild
}

/** One App-owned dispatcher and orchestration registry, regardless of native protocol. */
class NativeTeamRuntime private constructor(private val app: Application) : TeamProfileDirectory, TeamSessionDriver {
    private val jobScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val ready = MutableStateFlow<RustLocalBridge.Session?>(null)
    private val aliases = ConcurrentHashMap<String, String>()
    private val roots = ConcurrentHashMap<String, Root>()
    private val rootLifecycleMutex = Mutex()
    private val children = ConcurrentHashMap<String, Child>()
    private val inFlightRequests = ConcurrentHashMap.newKeySet<String>()
    private val providers = listOf<NativeTeamProvider>(
        AcpTeamAdapter(app),
        CodexTeamProvider(app),
        ClaudeTeamProvider(app),
        OpenCodeTeamProvider(app),
        DshTeamProvider(app),
        AgyHubTeamProvider(app),
    )
    fun hasEnabledMemberKind(enabled: Set<AgentKind>): Boolean = providers.any { provider -> provider.kinds.any { it in enabled } }

    private val _unconfirmedWakeRoots = MutableStateFlow<Set<String>>(emptySet())
    val unconfirmedWakeRoots: StateFlow<Set<String>> = _unconfirmedWakeRoots.asStateFlow()

    internal fun setWakeUnconfirmed(rootId: String, unconfirmed: Boolean) {
        _unconfirmedWakeRoots.update { current ->
            if (unconfirmed) current + rootId else current - rootId
        }
    }

    private val controlBridge = RustTeamControlBridge(app, jobScope)
    private val _controlHealth = MutableStateFlow<TeamControlHealthState?>(null)
    val controlHealth: StateFlow<TeamControlHealthState?> = _controlHealth.asStateFlow()

    private val _recoveredNodes = MutableStateFlow<List<TeamControlNodeRecord>>(emptyList())
    val recoveredNodes: StateFlow<List<TeamControlNodeRecord>> = _recoveredNodes.asStateFlow()
    private val _isControlPlaneActive = MutableStateFlow(false)
    val isControlPlaneActive: StateFlow<Boolean> = _isControlPlaneActive.asStateFlow()
    private val inFlightWakeRecipients = ConcurrentHashMap.newKeySet<String>()
    private val pendingWakeRecipients = ConcurrentHashMap.newKeySet<String>()

    fun refreshControlHealth() {
        jobScope.launch {
            val host = RustPublicServices.localTeamHosts.value
            if (host == null || AuthPreferences.isRemoteEndpoint() ||
                RustTeamControlBridge.CAPABILITY_TEAM_CONTROL !in host.capabilities
            ) {
                _controlHealth.value = null
                return@launch
            }
            val updated = controlBridge.fetchHealth(expectedHost = host, previous = _controlHealth.value)
            if (updated != null) {
                _controlHealth.value = updated
            }
        }
    }

    private val attemptJournal = TeamAttemptJournal(app.noBackupFilesDir)
    val attemptReceiptChanges = attemptJournal.changes
    private val orchestrator = TeamOrchestrator(
        directory = this,
        driver = this,
        journal = attemptJournal,
        maxDepthProvider = {
            AgentTeamRepository.forProfile(AgentPersistentStorage.activeProfile(app), app)
                .teamSettings.value.maxDepth
        },
        controlPlane = controlBridge,
    )
    fun receiptScope(conversation: Conversation): String? {
        if (AuthPreferences.isRemoteEndpoint() || conversation.readOnly || conversation.isCloud || conversation.paseo) return null
        val workspace = teamWorkspace(conversation)?.takeIf { it.startsWith('/') } ?: return null
        return teamReceiptScope(AgentPersistentStorage.activeProfile(app), RuntimeEnvironments.current(app).id,
            workspace, conversation.id)
    }

    fun receiptBelongsTo(node: TeamSessionNode, scope: String?): Boolean =
        scope != null && node.receiptScope == scope

    suspend fun recoveredAttempts(scope: String): List<TeamAttemptReceipt> = withContext(Dispatchers.IO) {
        if (controlBridge.isActive()) emptyList() else attemptJournal.read(scope)
    }
    val sessions = orchestrator.sessions
    val statusFeedReady = ready.map { it != null }
        .stateIn(jobScope, SharingStarted.Eagerly, ready.value != null)

    internal data class Enrollment(
        val actor: String,
        val host: RustLocalBridge.Session,
        val endpoint: RustPublicServices.TeamMcpEndpoint,
    )

    private class Root(
        val enrollment: Enrollment,
        val binding: TeamRuntimeBinding,
        val bindingEpoch: String,
        val canDispatch: () -> Boolean,
        val deliver: suspend (String, TeamDeliveryMode) -> Boolean,
    )

    private data class Child(
        val rootId: String,
        val native: NativeTeamChild,
        val enrollment: Enrollment? = null,
    )
    private val tokens = SecureRandom()

    init {
        jobScope.launch {
            RustPublicServices.localTeamHosts.collectLatest { host ->
                for ((id, root) in roots.entries) {
                    if (root.enrollment.host !== host) retireRoot(id, root)
                }
                if (host == null) return@collectLatest
                while (host.isAlive && !AuthPreferences.isRemoteEndpoint()) {
                    try {
                        RustPublicServices.localTeamEvents(host).collect { event ->
                            when (event.optString("type")) {
                                "connected" -> {
                                    ready.value = host
                                    launch { drainPendingRequests(host) }
                                }
                                "team_mcp_request" -> launch { respond(host, event) }
                            }
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { /* reconnect; never repeat old events */ }
                    finally { ready.compareAndSet(host, null) }
                    delay(500)
                }
            }
        }
        jobScope.launch {
            RustPublicServices.localTeamHosts.collectLatest { host ->
                if (host == null || AuthPreferences.isRemoteEndpoint() ||
                    RustTeamControlBridge.CAPABILITY_TEAM_CONTROL !in host.capabilities
                ) {
                    _isControlPlaneActive.value = false
                    _controlHealth.value = null
                    _recoveredNodes.value = emptyList()
                    return@collectLatest
                }
                _isControlPlaneActive.value = true
                val syncMutex = Mutex()
                var cursorEpoch: String? = null
                var cursorSeq: Long? = null

                suspend fun drainMailboxForRecipient(recipientSessionId: String) {
                    if (recipientSessionId.isBlank()) return
                    pendingWakeRecipients.add(recipientSessionId)
                    if (!inFlightWakeRecipients.add(recipientSessionId)) return
                    var abortedOnDeliveryFailure = false
                    try {
                        while (pendingWakeRecipients.remove(recipientSessionId) &&
                            host.isAlive && !AuthPreferences.isRemoteEndpoint()
                        ) {
                            while (host.isAlive && !AuthPreferences.isRemoteEndpoint()) {
                                val message = controlBridge.claimNextMailboxMessage(
                                    recipientSessionId = recipientSessionId,
                                    expectedHost = host,
                                ) ?: break
                                // Only subscription/wakeup batches need live delivery here; direct send_to_agent
                                // mirrors are already delivered synchronously by TeamOrchestrator.
                                val delivered = if (message.fromSubscription) {
                                    orchestrator.deliverCoalescedWakeup(recipientSessionId, message.body)
                                } else {
                                    true
                                }
                                controlBridge.ackMailboxMessage(
                                    messageId = message.messageId,
                                    delivered = delivered,
                                    expectedHost = host,
                                )
                                if (!delivered) {
                                    abortedOnDeliveryFailure = true
                                    break
                                }
                            }
                            if (abortedOnDeliveryFailure) break
                        }
                    } finally {
                        inFlightWakeRecipients.remove(recipientSessionId)
                        if (!abortedOnDeliveryFailure &&
                            pendingWakeRecipients.contains(recipientSessionId) &&
                            host.isAlive && !AuthPreferences.isRemoteEndpoint()
                        ) {
                            jobScope.launch { drainMailboxForRecipient(recipientSessionId) }
                        }
                    }
                }

                suspend fun syncFullSnapshotLocked() {
                    val snapshot = controlBridge.fetchSnapshot(expectedHost = host)
                    if (snapshot != null) {
                        cursorEpoch = snapshot.epoch.takeIf { it.isNotBlank() }
                        cursorSeq = snapshot.seq
                        _recoveredNodes.value = snapshot.nodes.filter { it.parentSessionId != null && it.isInterrupted }
                    }
                    controlBridge.fetchHealth(expectedHost = host, previous = _controlHealth.value)?.let {
                        _controlHealth.value = it
                    }
                }

                suspend fun syncControlPlane() {
                    var resynced = false
                    syncMutex.withLock {
                        val epoch = cursorEpoch
                        val seq = cursorSeq
                        if (epoch == null || seq == null) {
                            syncFullSnapshotLocked()
                            resynced = true
                            return@withLock
                        }
                        val replay = controlBridge.fetchEventsSince(epoch = epoch, afterSeq = seq, expectedHost = host)
                        when (replay?.optString("status")) {
                            "current" -> {
                                cursorEpoch = replay.optString("epoch").takeIf { it.isNotBlank() } ?: epoch
                                cursorSeq = replay.optLong("seq", seq)
                                controlBridge.fetchHealth(expectedHost = host, previous = _controlHealth.value)?.let {
                                    _controlHealth.value = it
                                }
                            }
                            "replay" -> {
                                cursorEpoch = replay.optString("epoch").takeIf { it.isNotBlank() } ?: epoch
                                cursorSeq = replay.optLong("seq", seq)
                                val events = replay.optJSONArray("events")
                                if (events != null && events.length() > 0) {
                                    syncFullSnapshotLocked()
                                    resynced = true
                                } else {
                                    controlBridge.fetchHealth(expectedHost = host, previous = _controlHealth.value)?.let {
                                        _controlHealth.value = it
                                    }
                                }
                            }
                            else -> {
                                syncFullSnapshotLocked()
                                resynced = true
                            }
                        }
                    }
                    // After reconnect/resync, drain any wakeups that flushed while WS was disconnected.
                    if (resynced) {
                        val activeRecipients = (roots.keys + children.keys).distinct()
                        for (recipientId in activeRecipients) {
                            jobScope.launch { drainMailboxForRecipient(recipientId) }
                        }
                    }
                }

                while (host.isAlive && !AuthPreferences.isRemoteEndpoint()) {
                    try {
                        RustPublicServices.localTeamControlEvents(host).collect { event ->
                            when (event.optString("type")) {
                                "connected" -> launch { syncControlPlane() }
                                "team_control_event" -> launch {
                                    val evEpoch = event.optString("epoch").takeIf { it.isNotBlank() }
                                    val evSeq = event.optLong("seq", -1L)
                                    val evKind = event.optString("kind")
                                    val needsResync = syncMutex.withLock {
                                        val prevEpoch = cursorEpoch
                                        val prevSeq = cursorSeq
                                        val gap = prevEpoch == null || prevSeq == null ||
                                            (evEpoch != null && evEpoch != prevEpoch) ||
                                            (evSeq >= 0L && evSeq > prevSeq + 1L)
                                        if (!gap) {
                                            if (evEpoch != null) cursorEpoch = evEpoch
                                            if (evSeq >= 0L) cursorSeq = evSeq
                                        }
                                        gap
                                    }
                                    if (evKind == "wakeup_batch_flushed") {
                                        val recipientId = event.optJSONObject("payload")
                                            ?.optString("recipient_session_id")
                                            ?.takeIf { it.isNotBlank() }
                                        if (recipientId != null) {
                                            launch { drainMailboxForRecipient(recipientId) }
                                        }
                                    }
                                    if (needsResync) {
                                        syncControlPlane()
                                    } else {
                                        controlBridge.fetchHealth(expectedHost = host, previous = _controlHealth.value)?.let {
                                            _controlHealth.value = it
                                        }
                                    }
                                }
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Reconnect loop; cursor replay/snapshot will reconcile on next connect.
                    }
                    delay(500)
                }
                _isControlPlaneActive.value = false
            }
        }
    }

    private suspend fun drainPendingRequests(host: RustLocalBridge.Session) {
        val pending = RustPublicServices.listPendingTeamMcpRequests(app, expectedHost = host)
        for (item in pending) {
            if (!host.isAlive || AuthPreferences.isRemoteEndpoint()) break
            jobScope.launch { respond(host, item) }
        }
    }

    private suspend fun respond(host: RustLocalBridge.Session, event: JSONObject) {
        val requestId = event.optString("request_id").takeIf { it.isNotBlank() } ?: return
        if (!inFlightRequests.add(requestId)) return
        try {
            respondTracked(host, requestId, event)
        } finally {
            inFlightRequests.remove(requestId)
        }
    }

    private suspend fun respondTracked(host: RustLocalBridge.Session, requestId: String, event: JSONObject) {
        val sessionId = aliases[event.optString("caller_session_id")]
        val rootId = sessionId?.let(::rootIdFor)
        val root = rootId?.let(roots::get)
        val args = event.optJSONObject("arguments")?.let { Json.parseToJsonElement(it.toString()) as? JsonObject }
            ?: JsonObject(emptyMap())
        val tool = event.optString("tool")
        val response = if (root != null && root.enrollment.host === host && root.binding.live() && sessionId != null) {
            try {
                val isChildCaller = sessionId != rootId
                val allowed = when {
                    tool !in setOf("create_child_agent", "send_to_agent") -> true
                    isChildCaller -> children.containsKey(sessionId) && root.binding.isLive()
                    else -> root.canDispatch()
                }
                if (!allowed) {
                    TeamToolResult(false, "Team dispatch requires an active execution turn with verified write permissions.")
                } else orchestrator.handleMcpToolCall(sessionId, tool, args, root.bindingEpoch)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { TeamToolResult(false, "Native team operation failed.") }
        } else TeamToolResult(false, "Team session or runtime is unavailable.")
        RustPublicServices.respondTeamMcpRequest(app, requestId, response.ok, response.text,
            response.structured?.let { JSONObject(it.toString()) }, expectedHost = host)
    }

    internal suspend fun enroll(
        host: RustLocalBridge.Session,
        depth: Int = 0,
        allowSpawn: Boolean = true,
    ): Enrollment? {
        if (AuthPreferences.isRemoteEndpoint() || "mcp-team" !in host.capabilities) return null
        withTimeoutOrNull(3_000) { ready.first { it === host } } ?: return null
        val actor = UUID.randomUUID().toString()
        val token = ByteArray(32).also(tokens::nextBytes).joinToString("") {
            (it.toInt() and 0xff).toString(16).padStart(2, '0')
        }
        val endpoint = RustPublicServices.localTeamMcpEndpoint(app, actor, token, expectedHost = host) ?: return null
        if (!RustPublicServices.registerTeamMcpToken(app, actor, token, depth = depth, allowSpawn = allowSpawn, expectedHost = host)) return null
        return Enrollment(actor, host, endpoint)
    }

    internal suspend fun enrollLocal(
        depth: Int = 0,
        allowSpawn: Boolean = true,
    ): Enrollment? {
        val host = RustPublicServices.localTeamHosts.value
            ?: withTimeoutOrNull(3_000) { RustPublicServices.localTeamHosts.first { it != null } }
            ?: return null
        return enroll(host, depth = depth, allowSpawn = allowSpawn)
    }

    internal suspend fun revoke(enrollment: Enrollment) {
        aliases.remove(enrollment.actor)
        RustPublicServices.revokeTeamMcpToken(app, enrollment.actor, expectedHost = enrollment.host)
    }

    internal suspend fun registerRoot(
        id: String,
        kind: AgentKind,
        model: String,
        title: String,
        enrollment: Enrollment,
        binding: TeamRuntimeBinding,
        canDispatch: () -> Boolean,
        deliver: suspend (String, TeamDeliveryMode) -> Boolean,
    ) = rootLifecycleMutex.withLock {
        check(binding.live() && ready.value === enrollment.host) { "Team runtime changed during native setup" }
        val bindingEpoch = UUID.randomUUID().toString()
        check(roots.putIfAbsent(id, Root(enrollment, binding, bindingEpoch, canDispatch, deliver)) == null) { "Team root already registered" }
        orchestrator.registerRootSession(id, kind, model, title,
            receiptScope = teamReceiptScope(binding.profile, binding.runtime.id, binding.workspace, id),
            bindingEpoch = bindingEpoch)
        aliases[enrollment.actor] = id
    }

    fun stopRoot(id: String) {
        val root = roots[id] ?: return
        jobScope.launch { retireRoot(id, root, hostExited = false) }
    }

    internal fun stopRoot(id: String, enrollment: Enrollment): Boolean {
        val root = roots[id]?.takeIf { it.enrollment === enrollment } ?: return false
        jobScope.launch { retireRoot(id, root, hostExited = false) }
        return true
    }

    internal fun retireUnavailableBindings() {
        if (roots.isEmpty()) return
        jobScope.launch {
            for ((id, root) in roots.entries) {
                if (!root.binding.live()) retireRoot(id, root, hostExited = !root.enrollment.host.isAlive)
            }
        }
    }

    private suspend fun retireRoot(id: String, root: Root, hostExited: Boolean = true) =
        rootLifecycleMutex.withLock {
            // A delayed shutdown cannot take down a replacement binding for the same chat.
            if (!roots.remove(id, root)) return@withLock
            try {
                revoke(root.enrollment)
                for ((childId, child) in children.entries) {
                    if (child.rootId == id) {
                        child.enrollment?.let { revoke(it) }
                        if (child.native.cancel() && !hostExited) {
                            orchestrator.markChildPhase(childId, TeamSessionStatus.CANCEL_REQUESTED)
                        }
                    }
                }
            } finally {
                // This is only in-memory retirement; it must complete even if the host event collector is replaced.
                withContext(NonCancellable) {
                    children.entries.removeIf { it.value.rootId == id }
                    _unconfirmedWakeRoots.update { it - id }
                    orchestrator.closeRoot(id, includeChildren = hostExited)
                }
            }
        }

    suspend fun cancelChild(rootId: String, childId: String): Boolean = withContext(Dispatchers.IO) {
        val root = roots[rootId]?.takeIf { it.binding.live() } ?: return@withContext false
        orchestrator.handleMcpToolCall(rootId, "cancel_agent",
            Json.parseToJsonElement(JSONObject().put("target_session_id", childId).toString()) as JsonObject,
            root.bindingEpoch).ok
    }

    private fun rootIdFor(sessionId: String): String? =
        if (roots.containsKey(sessionId)) sessionId else children[sessionId]?.rootId

    private fun rootFor(sessionId: String): Root? = roots[sessionId] ?: children[sessionId]?.let { roots[it.rootId] }
    private fun TeamRuntimeBinding.live(): Boolean = isLive() && !AuthPreferences.isRemoteEndpoint() &&
        AgentPersistentStorage.activeProfile(app) == profile

    // An App/runtime-bound caller is required to enumerate anything.
    override suspend fun listProfiles(providerFilter: AgentKind?): List<TeamMemberProfile> = emptyList()
    override suspend fun forSession(sessionId: String, provider: AgentKind?): List<TeamMemberProfile> {
        val binding = rootFor(sessionId)?.binding?.takeIf { it.live() } ?: return emptyList()
        val live = providers
            .filter { provider == null || provider in it.kinds }
            .flatMap { nativeProvider ->
                nativeProvider.profiles(binding, provider).map { profile ->
                    profile.copy(capabilities = nativeProvider.capabilities)
                }
            }
        if (live.isEmpty() || !binding.live()) return emptyList()
        val managed = try {
            AgentTeamRepository.forProfile(binding.profile, app).listProfiles(provider)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
        if (rootFor(sessionId)?.binding !== binding || !binding.live()) return emptyList()
        // Only offer roles backed by the same verified session adapter. Never shadow a native profile.
        return live + managed.mapNotNull { role ->
            if (live.any { it.id == role.id }) return@mapNotNull null
            val matching = live.filter { candidate ->
                if (!candidate.available) return@filter false
                if (!role.acpProviderId.isNullOrBlank()) {
                    candidate.acpProviderId == role.acpProviderId
                } else {
                    candidate.agentKind == role.agentKind && candidate.acpProviderId.isNullOrBlank()
                }
            }
            val launch = matching.firstOrNull { role.modelId.isBlank() || it.modelId == role.modelId }
                ?: matching.firstOrNull { it.modelId.isBlank() }
            launch?.let {
                val resolvedModelId = if (role.agentKind == AgentKind.OPENCODE && role.modelId.isBlank()) {
                    it.modelId
                } else {
                    role.modelId
                }
                role.copy(
                    agentKind = it.agentKind,
                    modelId = resolvedModelId,
                    capabilities = it.capabilities,
                )
            }
        }
    }

    override suspend fun spawnChild(request: TeamChildSpawnRequest): TeamSpawnedSession {
        val root = roots[request.rootSessionId]?.takeIf {
            it.bindingEpoch == request.bindingEpoch && it.binding.live()
        } ?: error("Team runtime unavailable")
        val isRootCaller = request.parentSessionId == request.rootSessionId
        if (isRootCaller) {
            check(root.canDispatch()) { "Team runtime unavailable" }
        } else {
            check(children.containsKey(request.parentSessionId)) { "Team child caller unavailable" }
        }
        val adapter = providers.firstOrNull { it.supports(request.profile) } ?: error("Native provider unavailable")
        val binding = root.binding.let { pinned ->
            TeamRuntimeBinding(pinned.runtime, pinned.workspace, pinned.cwd, pinned.profile) {
                roots[request.rootSessionId] === root && pinned.live()
            }
        }
        val childEnrollment = enroll(
            host = root.enrollment.host,
            depth = request.depth,
            allowSpawn = request.depth < orchestrator.currentMaxDepth(),
        )
        val enrichedRequest = request.copy(teamMcpEndpoint = childEnrollment?.endpoint)
        val native = try {
            adapter.prepare(binding, enrichedRequest)
        } catch (t: Throwable) {
            if (childEnrollment != null) {
                withContext(NonCancellable) { revoke(childEnrollment) }
            }
            throw t
        }
        if (!binding.isLive()) {
            withContext(NonCancellable) {
                runCatching { native.close() }
                childEnrollment?.let { revoke(it) }
            }
            error("Team runtime unavailable")
        }
        val child = Child(request.rootSessionId, native, childEnrollment)
        return TeamSpawnedSession(native.id, initialStatus = TeamSessionStatus.PENDING, start = {
            jobScope.launch {
                val started = rootLifecycleMutex.withLock {
                    if (binding.isLive() && children.putIfAbsent(native.id, child) == null) {
                        childEnrollment?.let { aliases[it.actor] = native.id }
                        true
                    } else {
                        false
                    }
                }
                if (!started) {
                    withContext(NonCancellable) {
                        runCatching { native.close() }
                        childEnrollment?.let { revoke(it) }
                    }
                    orchestrator.markChildNotStarted(native.id, request.attemptId)
                    return@launch
                }
                try {
                    val updatePhase: suspend (TeamSessionStatus) -> Unit = { phase ->
                        orchestrator.markChildPhase(native.id, phase, request.attemptId)
                    }
                    var outcome = try {
                        native.run(request.prompt, updatePhase)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        NativeTeamOutcome(TeamSessionStatus.FAILED)
                    }
                    while (true) {
                        orchestrator.onChildTurnFinished(native.id, outcome.status, outcome.summary, request.attemptId)
                        if (outcome.status != TeamSessionStatus.COMPLETED || !orchestrator.hasActiveDescendants(native.id)) {
                            break
                        }
                        val nextOutcome = try {
                            native.awaitNextTurn { phase ->
                                if (phase == TeamSessionStatus.RUNNING) {
                                    orchestrator.markChildRunning(native.id, request.attemptId)
                                } else {
                                    orchestrator.markChildPhase(native.id, phase, request.attemptId)
                                }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            NativeTeamOutcome(TeamSessionStatus.FAILED)
                        }
                        if (nextOutcome == null) break
                        outcome = nextOutcome
                    }
                } finally {
                    withContext(NonCancellable) {
                        runCatching { native.close() }
                        children.remove(native.id, child)
                        childEnrollment?.let { revoke(it) }
                    }
                }
            }
        })
    }

    override suspend fun deliverMessage(sessionId: String, message: String, mode: TeamDeliveryMode): Boolean {
        val binding = rootFor(sessionId)?.binding?.takeIf { it.live() } ?: return false
        return roots[sessionId]?.takeIf { it.binding === binding }?.deliver?.invoke(message, mode)
            ?: children[sessionId]?.native?.message(message, mode) ?: false
    }

    override suspend fun deliverResult(sessionId: String, message: String, bindingEpoch: String?): Boolean {
        val target: (suspend (String, TeamDeliveryMode) -> Boolean)? = rootLifecycleMutex.withLock {
            val root = rootFor(sessionId)?.takeIf { it.bindingEpoch == bindingEpoch && it.binding.live() }
                ?: return@withLock null
            if (roots[sessionId] === root) {
                root.deliver
            } else {
                val native = children[sessionId]?.native ?: return@withLock null
                native::message
            }
        }
        return target?.invoke(message, TeamDeliveryMode.QUEUE) ?: false
    }

    override suspend fun cancelSession(sessionId: String, reason: String?): Boolean =
        children[sessionId]?.native?.cancel() ?: false

    companion object {
        @Volatile private var instance: NativeTeamRuntime? = null
        fun get(app: Application): NativeTeamRuntime = instance ?: synchronized(this) {
            instance ?: NativeTeamRuntime(app).also { instance = it }
        }
    }
}

internal fun teamWorkspace(conversation: Conversation): String? =
    conversation.workingDirectory?.takeIf { it.isNotBlank() }
        ?: conversation.workspaceUri.removePrefix("file://").takeIf { it.isNotBlank() }

/**
 * Validates and lexically normalizes a child's requested `worktree_path` against the parent
 * binding's workspace/cwd without touching the Android host filesystem (works for both Termux
 * and IndependentLinux guest paths).
 */
internal fun resolveValidatedTeamCwd(binding: TeamRuntimeBinding, requestedPath: String?): String {
    val raw = requestedPath?.trim()?.takeIf { it.isNotBlank() } ?: return binding.cwd
    if (!raw.startsWith('/') || raw.any { it == '\u0000' || it == '\n' || it == '\r' }) {
        throw TeamDispatchRefused("Invalid worktree_path: must be an absolute path inside the parent workspace.")
    }
    val normalized = normalizeUnixPath(raw)
    val allowedRoots = listOf(binding.cwd, binding.workspace)
        .map { it.trim().removePrefix("file://") }
        .filter { it.startsWith('/') }
        .map(::normalizeUnixPath)
        .filter { it != "/" }
        .distinct()
    val withinWorkspace = allowedRoots.any { root ->
        normalized == root || normalized.startsWith("$root/")
    }
    if (!withinWorkspace) {
        throw TeamDispatchRefused("worktree_path must stay inside the parent workspace: $normalized")
    }
    return normalized
}

internal fun normalizeUnixPath(path: String): String {
    val stack = ArrayDeque<String>()
    for (segment in path.split('/')) {
        when (segment) {
            "", "." -> continue
            ".." -> if (stack.isNotEmpty()) stack.removeLast()
            else -> stack.addLast(segment)
        }
    }
    return "/" + stack.joinToString("/")
}
