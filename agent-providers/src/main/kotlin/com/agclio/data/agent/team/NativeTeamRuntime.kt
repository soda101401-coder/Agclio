package com.agclio.data.agent.team

import android.app.Application
import com.agclio.data.agent.agy.AgyHubTeamProvider
import com.agclio.data.agent.claude.ClaudeTeamProvider
import com.agclio.data.agent.codex.CodexTeamProvider
import com.agclio.data.agent.dsh.DshTeamProvider
import com.agclio.data.agent.opencode.OpenCodeTeamProvider
import com.agclio.data.local.TeamControlNodeStatus
import com.agclio.data.local.AgentPersistentStorage
import com.agclio.data.local.RuntimeEnvironment
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.local.RustLocalBridge
import com.agclio.data.local.RustPublicServices
import com.agclio.data.local.TeamControlChannel
import com.agclio.data.local.TeamControlHealthState
import com.agclio.data.local.TeamControlNode
import com.agclio.data.local.TeamControlSnapshot
import com.agclio.data.local.forTeamProfile
import com.agclio.data.local.localTeamEvents
import com.agclio.data.local.localTeamHosts
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.files.AttachedFiles
import com.agclio.domain.model.AgentKind
import com.agclio.data.session.AgclioSessionClient
import com.agclio.data.session.ProviderId
import com.agclio.data.session.SessionKey
import com.agclio.data.session.toProviderId
import com.agclio.domain.model.ChatAttachment
import com.agclio.domain.model.Conversation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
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
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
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
    val nativeOwner:TeamNativeOwner? get()=null
    val nativeCapabilities: TeamProviderCapabilities? get() = null
    /** Retain only an already-admitted native conversation handle, not a running observer/process. */
    fun retainCompletedBinding(): Boolean = false
    suspend fun run(
        prompt: String,
        update: suspend (TeamSessionStatus) -> Unit,
        onText: suspend (String) -> Unit = {},
    ): NativeTeamOutcome
    suspend fun message(text: String, mode: TeamDeliveryMode): Boolean
    suspend fun cancel(): Boolean
    suspend fun awaitNextTurn(
        update: suspend (TeamSessionStatus) -> Unit,
        onText: suspend (String) -> Unit = {},
    ): NativeTeamOutcome? = null
    suspend fun queueAndObserveTurn(
        text: String,
        onText: suspend (String) -> Unit,
    ): NativeTeamOutcome? = coroutineScope {
        val observer = async(start = CoroutineStart.UNDISPATCHED) {
            awaitNextTurn(update = {}, onText = onText)
        }
        try {
            if (!observer.isCompleted && message(text, TeamDeliveryMode.QUEUE)) observer.await()
            else null
        } finally {
            observer.cancel()
        }
    }

    suspend fun runWithAttachments(
        prompt: String,
        attachments: List<ChatAttachment>,
        update: suspend (TeamSessionStatus) -> Unit,
        onText: suspend (String) -> Unit = {},
    ): NativeTeamOutcome = run(formatTeamPromptWithAttachments(prompt, attachments), update, onText)

    suspend fun messageWithAttachments(
        text: String,
        attachments: List<ChatAttachment>,
        mode: TeamDeliveryMode,
    ): Boolean = message(formatTeamPromptWithAttachments(text, attachments), mode)

    suspend fun queueAndObserveTurnWithAttachments(
        text: String,
        attachments: List<ChatAttachment>,
        onText: suspend (String) -> Unit,
    ): NativeTeamOutcome? = coroutineScope {
        val observer = async(start = CoroutineStart.UNDISPATCHED) {
            awaitNextTurn(update = {}, onText = onText)
        }
        try {
            if (!observer.isCompleted && messageWithAttachments(text, attachments, TeamDeliveryMode.QUEUE)) observer.await()
            else null
        } finally {
            observer.cancel()
        }
    }

    suspend fun close() {}
}

internal fun formatTeamPromptWithAttachments(
    prompt: String,
    attachments: List<ChatAttachment>,
): String {
    if (attachments.isEmpty()) return prompt
    val parts = ArrayList<String>(3)
    if (prompt.isNotBlank()) parts.add(prompt)
    val inlineBlocks = attachments.mapNotNull { att ->
        val decoded = AttachedFiles.decodeInlineText(att) ?: return@mapNotNull null
        "Attached file: ${att.name}\n```\n$decoded\n```"
    }
    if (inlineBlocks.isNotEmpty()) parts.add(inlineBlocks.joinToString("\n\n"))
    val refs = AttachedFiles.refsOf(attachments)
    if (refs.isNotEmpty()) parts.add(AttachedFiles.block(refs))
    return if (parts.isEmpty()) prompt else parts.joinToString("\n\n")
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
        RustAcpTeamProvider(app) { ready.value },
        CodexTeamProvider(app),
        ClaudeTeamProvider(app) { ready.value },
        OpenCodeTeamProvider(app),
        DshTeamProvider(app) { ready.value },
        AgyHubTeamProvider(app) { ready.value },
    )
    val dotGroup = DotGroupRuntime(app, providers, jobScope, this)
    fun hasEnabledMemberKind(enabled: Set<AgentKind>): Boolean = providers.any { provider -> provider.kinds.any { it in enabled } }

    private val _unconfirmedWakeRoots = MutableStateFlow<Set<String>>(emptySet())
    val unconfirmedWakeRoots: StateFlow<Set<String>> = _unconfirmedWakeRoots.asStateFlow()

    internal fun setWakeUnconfirmed(rootId:String,unconfirmed:Boolean,provider:String){
        val scoped=nativeRootId(rootId,provider) ?: return
        _unconfirmedWakeRoots.update{current->if(unconfirmed)current+scoped else current-scoped}
    }

    private val selectedProfile=AgentPersistentStorage.observeActiveProfile(app).stateIn(jobScope,SharingStarted.Eagerly,null)
    val controlChannel: TeamControlChannel = TeamControlChannel.get(app)
    private val controlBridge = RustTeamControlBridge(controlChannel.client) { ready.value }
    val controlHealth: StateFlow<TeamControlHealthState?> = controlChannel.health
    val isControlPlaneActive: StateFlow<Boolean> = controlChannel.connected
    val graphSnapshot: StateFlow<TeamControlSnapshot?> =
        combine(controlChannel.liveSnapshot, RustPublicServices.localTeamHosts, selectedProfile) { live, host, profile ->
            live?.forHost(host)?.let { snap -> profile?.let(snap::forTeamProfile) }
        }.stateIn(jobScope, SharingStarted.Eagerly, null)

    val recoveredNodes: StateFlow<List<TeamControlNode>> = graphSnapshot
        .map { snap -> snap?.nodes.orEmpty().filter { it.parentSessionId != null && it.isInterrupted } }
        .stateIn(jobScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val inFlightWakeRecipients = ConcurrentHashMap.newKeySet<String>()
    private val pendingWakeRecipients = ConcurrentHashMap.newKeySet<String>()

    suspend fun dismissRecoveredNode(sessionId: String): Boolean {
        val authority = controlChannel.liveSnapshot.value ?: return false
        val row = graphSnapshot.value?.nodes?.firstOrNull { it.sessionId == sessionId && it.isInterrupted } ?: return false
        if (authority.forHost(RustPublicServices.localTeamHosts.value)?.nodes?.contains(row) != true ||
            row.nativeOwner?.profile != AgentPersistentStorage.activeProfile(app)) return false
        val ok = controlChannel.client.dismissNode(sessionId, expectedHost = authority.host)
        if (ok) {
            controlChannel.refreshNow()
        }
        return ok
    }

    private val orchestrator = TeamOrchestrator(
        directory = this,
        driver = this,
        controlPlane = controlBridge,
    )
    fun receiptScope(conversation: Conversation, runtimeId: String = RuntimeEnvironments.current(app).id): String? {
        if (AuthPreferences.isRemoteEndpoint() || conversation.readOnly || conversation.isCloud) return null
        val workspace = teamWorkspace(conversation)?.takeIf { it.startsWith('/') } ?: return null
        return teamReceiptScope(AgentPersistentStorage.activeProfile(app), runtimeId,
            workspace, conversation.toProviderId().wire+":"+conversation.id)
    }

    fun matchesNativeConversation(node: TeamSessionNode, conversation: Conversation, runtimeId: String?): Boolean {
        val owner = node.nativeOwner ?: return false
        return runtimeId != null && owner.runtimeId == runtimeId && !AuthPreferences.isRemoteEndpoint() &&
            owner.profile == AgentPersistentStorage.activeProfile(app) &&
            owner.provider == conversation.toProviderId().wire && owner.conversationId == conversation.id
    }

    fun receiptBelongsTo(node: TeamSessionNode, scope: String?): Boolean =
        scope != null && node.receiptScope == scope

    val sessions: StateFlow<List<TeamSessionNode>> = graphSnapshot.map { snapshot ->
        snapshot?.nodes.orEmpty().mapNotNull { row ->
            val owner = row.nativeOwner ?: return@mapNotNull null
            val kind = AgentKind.entries.firstOrNull { it.name.equals(row.agentKind, ignoreCase = true) }
                ?: return@mapNotNull null
            TeamSessionNode(
                sessionId = row.sessionId, parentSessionId = row.parentSessionId, rootSessionId = row.rootSessionId,
                depth = row.depth, profileId = row.profileId, agentKind = kind, modelId = row.modelId, title = row.title,
                worktreePath = row.worktreePath, readOnly = row.readOnly, status = row.status.toSessionStatus(),
                lastSummary = row.lastSummary, turnCount = row.turnCount, createdAtMs = row.createdAtMs,
                updatedAtMs = row.updatedAtMs, receiptScope = snapshot?.rootReceiptScopes?.get(row.rootSessionId),
                bindingEpoch = row.bindingEpoch,
                capabilities = TeamProviderCapabilities(row.capabilities.readOnly, row.capabilities.worktree,
                    row.capabilities.steer, row.capabilities.queue, row.capabilities.interrupt, row.capabilities.multiHop),
                nativeOwner = TeamNativeOwner(owner.profile, owner.provider, owner.conversationId, owner.runtimeId,
                    owner.generation, owner.executionId),
            )
        }.sortedBy { it.createdAtMs }
    }.stateIn(jobScope, SharingStarted.Eagerly, emptyList())
    val statusFeedReady = ready.map { it != null }
        .stateIn(jobScope, SharingStarted.WhileSubscribed(5_000), ready.value != null)

    internal data class Enrollment(
        val actor: String,
        val host: RustLocalBridge.Session,
        val endpoint: RustPublicServices.TeamMcpEndpoint,
        val releaseNative: (suspend () -> Unit)? = null,
    )

    private class Root(
        val enrollment: Enrollment,
        val binding: TeamRuntimeBinding,
        val bindingEpoch: String,
        val nativeOwner:TeamNativeOwner,
        val canDispatch: () -> Boolean,
        val deliver: suspend (String, TeamDeliveryMode) -> Boolean,
        val isIdleForRetirement: (suspend () -> Boolean)?,
    )

    private data class Child(
        val rootId: String,
        val native: NativeTeamChild,
        val enrollment: Enrollment? = null,
        val phoneWork: Boolean,
        val workspaceBinding: TeamRuntimeBinding,
    )
    private fun ownsNativeChild(rootProvider: String, rootConversation: String, profile: String,
        matches: (Child) -> Boolean): Boolean = roots.entries.any { (id, root) ->
        root.nativeOwner.profile == profile && root.nativeOwner.provider == rootProvider &&
            root.nativeOwner.conversationId == rootConversation && root.binding.isLive() && children.values.any { child ->
                child.rootId == id && matches(child)
            }
    }
    // Native phone focus retains its own writable-work policy; browser presentation does not inherit it.
    fun ownsPhoneChild(rootProvider:String, rootConversation:String, owner: com.agclio.data.local.RuntimeBridgeHooks.PhoneFocusScope):Boolean =
        ownsNativeChild(rootProvider, rootConversation, owner.profile) { child ->
            child.phoneWork && child.native.nativeOwner?.matchesPhoneScope(owner) == true
        }
    fun ownsBrowserChild(rootProvider: String, rootConversation: String, owner: com.agclio.data.local.RuntimeBridgeHooks.BrowserSessionOwner): Boolean =
        ownsNativeChild(rootProvider, rootConversation, owner.profile) { child ->
            child.native.nativeOwner?.matchesBrowserScope(owner) == true
        }
    private val tokens = SecureRandom()

    init {
        jobScope.launch {
            RustPublicServices.localTeamHosts.collectLatest { host ->
                for ((id, root) in roots.entries) {
                    if (root.enrollment.host !== host) retireRoot(id, root)
                }
                if (host == null) return@collectLatest
                var reconnectAttempt = 0
                while (host.isAlive && !AuthPreferences.isRemoteEndpoint()) {
                    try {
                        RustPublicServices.localTeamEvents(host).collect { event ->
                            when (event.optString("type")) {
                                "connected" -> {
                                    reconnectAttempt = 0
                                    ready.value = host
                                    launch { drainPendingRequests(host) }
                                }
                                "team_mcp_request" -> launch { respond(host, event) }
                            }
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { /* reconnect; never repeat old events */ }
                    finally { ready.compareAndSet(host, null) }
                    val ceilingMs = (500L shl reconnectAttempt.coerceAtMost(5)).coerceAtMost(15_000L)
                    reconnectAttempt = (reconnectAttempt + 1).coerceAtMost(10)
                    delay(kotlin.random.Random.nextLong(100L, ceilingMs + 1L))
                }
            }
        }
        jobScope.launch {
            controlChannel.events.collect { event ->
                val nativeReceipt = when (event.kind) {
                    "node_phase_changed" -> event.payload
                    "node_turn_finished" -> event.payload.optJSONObject("node")
                    else -> null
                }
                nativeReceipt?.let { orchestrator.observeControlReceipt(TeamControlNode.fromJson(it)) }
                // Rust may already hold the exclusive dispatch claim. Only wake the
                // Android host for mail still queued (including a safe fallback).
                if (event.kind == "wakeup_batch_flushed" ||
                    (event.kind == "mailbox_enqueued" && event.payload.optString("status") != "DISPATCHING")) {
                    val recipientId = event.payload.optString("recipient_session_id").takeIf { it.isNotBlank() }
                    if (recipientId != null) {
                        jobScope.launch { drainMailboxForRecipient(recipientId) }
                    }
                }
                dotGroup.retryPendingMemberRetirements()
            }
        }
        jobScope.launch {
            controlChannel.resyncEvents.collect { snap ->
                snap.nodes.forEach { orchestrator.observeControlReceipt(it) }
                // After reconnect/resync, drain any wakeups that flushed while WS was disconnected.
                val activeRecipients = (roots.keys + children.keys).distinct()
                for (recipientId in activeRecipients) {
                    jobScope.launch { drainMailboxForRecipient(recipientId) }
                }
                dotGroup.retryPendingMemberRetirements()
            }
        }
    }

    private suspend fun drainMailboxForRecipient(recipientSessionId: String) {
        if (recipientSessionId.isBlank()) return
        val host=ready.value ?: return
        pendingWakeRecipients.add(recipientSessionId)
        if (!inFlightWakeRecipients.add(recipientSessionId)) return
        var abortedOnDeliveryFailure = false
        try {
            while (pendingWakeRecipients.remove(recipientSessionId) && ready.value===host && controlChannel.client.isActive(host)) {
                while (ready.value===host && controlChannel.client.isActive(host)) {
                    val message=controlChannel.client.claimNextMailboxMessage(recipientSessionId, expectedHost=host) ?: break
                    // Legacy direct mirrors without a native receipt are unknown, not delivered.
                    val delivered=try {
                        ready.value===host && if(message.fromSubscription)orchestrator.deliverCoalescedWakeup(recipientSessionId,message.body)
                        else children.containsKey(recipientSessionId)&&deliverMessage(recipientSessionId,message.body,TeamDeliveryMode.valueOf(message.effectiveMode.name))
                    }
                    catch(cancelled:CancellationException){withContext(NonCancellable){runCatching{controlChannel.client.ackMailboxMessage(message.messageId,false,expectedHost=host)}};throw cancelled}
                    catch(_:Exception){false}
                    val acknowledged=withContext(NonCancellable){runCatching{controlChannel.client.ackMailboxMessage(message.messageId,delivered,expectedHost=host)}.getOrDefault(false)}
                    if (!delivered || !acknowledged) {
                        abortedOnDeliveryFailure = true
                        break
                    }
                }
                if (abortedOnDeliveryFailure) break
            }
        } finally {
            inFlightWakeRecipients.remove(recipientSessionId)
            dotGroup.retryPendingMemberRetirements()
            if (!abortedOnDeliveryFailure &&
                pendingWakeRecipients.contains(recipientSessionId) &&
                ready.value===host && controlChannel.client.isActive(host)
            ) {
                jobScope.launch { drainMailboxForRecipient(recipientSessionId) }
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
            dotGroup.retryPendingMemberRetirements()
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
        try {
            enrollment.releaseNative?.invoke()
        } finally {
            RustPublicServices.revokeTeamMcpToken(app, enrollment.actor, expectedHost = enrollment.host)
        }
    }

    internal suspend fun registerRoot(
        id: String,
        kind: AgentKind,
        model: String,
        title: String,
        enrollment: Enrollment,
        binding: TeamRuntimeBinding,
        canDispatch: () -> Boolean,
        isIdleForRetirement: (suspend () -> Boolean)? = null,
        nativeOwner:TeamNativeOwner?=null,
        deliver: suspend (String, TeamDeliveryMode) -> Boolean,
    ) = rootLifecycleMutex.withLock {
        check(binding.live() && ready.value === enrollment.host) { "Team runtime changed during native setup" }
        val owner=checkNotNull(nativeOwner){"Native Team root has no exact owner"}
        check(owner.profile==binding.profile && owner.runtimeId==binding.runtime.id && owner.conversationId==id){"Native Team root scope changed"}
        check(roots.values.none { it.nativeOwner.profile==owner.profile && it.nativeOwner.provider==owner.provider && it.nativeOwner.conversationId==owner.conversationId }){"Team root already registered"}
        val bindingEpoch=UUID.randomUUID().toString();val scopedId=teamNodeId(owner,bindingEpoch)
        val record=Root(enrollment,binding,bindingEpoch,owner,canDispatch,deliver,isIdleForRetirement)
        try {
            orchestrator.registerRootSession(
                scopedId, kind, model, title,
                receiptScope = teamReceiptScope(binding.profile, binding.runtime.id, binding.workspace, owner.provider + ":" + id),
                bindingEpoch = bindingEpoch,
                nativeOwner = owner,
                ownerIsCurrent = { binding.live() && ready.value === enrollment.host && enrollment.host.isAlive },
            )
        } catch (failure: Throwable) {
            // The reply could have been lost after Rust committed. Retire only this epoch on the
            // original host, never re-register or remove a replacement binding.
            withContext(NonCancellable) {
                if (RustPublicServices.localTeamHosts.value === enrollment.host) {
                    runCatching { controlChannel.client.closeRoot(scopedId, expectedHost = enrollment.host) }
                }
            }
            throw failure
        }
        check(roots.putIfAbsent(scopedId, record) == null)
        aliases[enrollment.actor] = scopedId
    }

    internal fun scopedRootFor(owner: TeamNativeOwner): String? = roots.entries.singleOrNull { (_, root) ->
        val pinned = root.nativeOwner
        root.binding.live() && root.enrollment.host === RustPublicServices.localTeamHosts.value &&
            owner.runtimeId != null && pinned.runtimeId == owner.runtimeId && pinned.profile == owner.profile &&
            pinned.provider == owner.provider && pinned.conversationId == owner.conversationId &&
            (owner.generation == null || pinned.generation == owner.generation) &&
            (owner.executionId == null || pinned.executionId == owner.executionId)
    }?.key
    private fun nativeRootId(id:String,provider:String,profile:String=AgentPersistentStorage.activeProfile(app)):String? = roots.entries.singleOrNull{(_,root)->root.nativeOwner.profile==profile&&root.nativeOwner.provider==provider&&root.nativeOwner.conversationId==id}?.key
    fun stopRoot(id:String,provider:String){
        val scoped=nativeRootId(id,provider) ?: return
        val root=roots[scoped] ?: return
        jobScope.launch { retireRoot(scoped,root,hostExited=false) }
    }

    internal fun stopRoot(id: String, enrollment: Enrollment): Boolean {
        val scoped=aliases[enrollment.actor] ?: return false
        val root=roots[scoped]?.takeIf { it.enrollment===enrollment&&it.nativeOwner.conversationId==id } ?: return false
        jobScope.launch { retireRoot(scoped,root,hostExited=false) }
        return true
    }

    internal fun retireUnavailableBindings() {
        dotGroup.retireUnavailableBindings()
        if (roots.isEmpty()) return
        jobScope.launch {
            for ((id, root) in roots.entries) {
                if (!root.binding.live()) retireRoot(id, root, hostExited = !root.enrollment.host.isAlive)
            }
        }
    }

    private suspend fun mayRetire(id: String, root: Root): Boolean {
        if (ready.value !== root.enrollment.host || !root.binding.live() ||
            id in _unconfirmedWakeRoots.value || id in pendingWakeRecipients ||
            id in inFlightWakeRecipients || orchestrator.hasActiveDescendants(id)
        ) return false
        val snapshot = controlChannel.snapshot.value
        if (snapshot.nodes.any {
                it.rootSessionId == id && it.parentSessionId != null && it.bindingEpoch == root.bindingEpoch &&
                    it.status == TeamControlNodeStatus.INTERRUPTED
            }) return false
        return !snapshot.pendingWakeups.any { it.parentSessionId == id } &&
            !snapshot.mailbox.any { it.recipientSessionId == id &&
                it.status != com.agclio.data.local.TeamControlMailboxStatus.DELIVERED &&
                it.status != com.agclio.data.local.TeamControlMailboxStatus.CANCELLED }
    }

    internal suspend fun retireIdleDotRoot(owner:TeamNativeOwner):Boolean {
        // Dot slot carries its actual native identity; no bare conversation ID lookup.
        val id = scopedRootFor(owner) ?: return true
        val root=roots[id] ?: return true
        if (!mayRetire(id, root) || root.isIdleForRetirement?.invoke() != true) return false
        return retireRoot(id, root, hostExited = false, automatic = true)
    }

    private suspend fun retireRoot(id: String, root: Root, hostExited: Boolean = true, automatic: Boolean = false): Boolean =
        rootLifecycleMutex.withLock {
            if (automatic && !mayRetire(id, root)) return@withLock false
            // A delayed shutdown cannot take down a replacement binding for the same chat.
            if (!roots.remove(id, root)) return@withLock false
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
                    // A graceful Android unbind also ends this Team graph's authority. Rust
                    // retains the interrupted row and can reconcile a later native final receipt.
                    if (!hostExited && RustPublicServices.localTeamHosts.value === root.enrollment.host) {
                        runCatching { controlChannel.client.closeRoot(id, expectedHost = root.enrollment.host) }
                    }
                }
            }
            true
        }

    suspend fun cancelChild(rootId: String, childId: String): Boolean = withContext(Dispatchers.IO) {
        val root = roots[rootId]?.takeIf { it.binding.live() } ?: return@withContext false
        orchestrator.handleMcpToolCall(rootId, "cancel_agent",
            Json.parseToJsonElement(JSONObject().put("target_session_id", childId).toString()) as JsonObject,
            root.bindingEpoch).ok
    }

    suspend fun retryChild(rootId: String, child: TeamControlNode): Boolean = withContext(Dispatchers.IO) {
        val root = roots[rootId]?.takeIf { it.binding.live() } ?: return@withContext false
        val args = JSONObject().apply {
            put("profile_id", child.profileId)
            put("prompt", child.title.ifBlank { child.profileId })
            if (child.title.isNotBlank()) put("title", child.title)
            put("read_only", child.readOnly)
            child.worktreePath?.takeIf { it.isNotBlank() }?.let { put("worktree_path", it) }
        }
        orchestrator.handleMcpToolCall(
            rootId,
            TeamOrchestrator.TOOL_CREATE_CHILD_AGENT,
            Json.parseToJsonElement(args.toString()) as JsonObject,
            root.bindingEpoch,
        ).ok
    }

    suspend fun dispatchDirectMention(
        callerSessionId: String,
        profileId: String,
        prompt: String,
        worktreePath: String? = null,
    ): TeamToolResult = withContext(Dispatchers.IO) {
        val root = rootFor(callerSessionId)?.takeIf { it.binding.live() }
            ?: return@withContext TeamToolResult(false, "Team runtime unavailable")
        val args = JSONObject().apply {
            put("profile_id", profileId)
            put("prompt", prompt)
            worktreePath?.takeIf { it.isNotBlank() }?.let { put("worktree_path", it) }
        }
        orchestrator.handleMcpToolCall(
            callerSessionId,
            TeamOrchestrator.TOOL_CREATE_CHILD_AGENT,
            Json.parseToJsonElement(args.toString()) as JsonObject,
            root.bindingEpoch,
        )
    }

    suspend fun respondChildApproval(child: TeamControlNode, allow: Boolean): Boolean = withContext(Dispatchers.IO) {
        val ownerWire = child.nativeOwner ?: return@withContext false
        val host = RustPublicServices.localTeamHosts.value?.takeIf { it.isAlive } ?: return@withContext false
        val provider = ProviderId.entries.firstOrNull { it.wire == ownerWire.provider } ?: return@withContext false
        val owner = TeamNativeOwner(
            ownerWire.profile,
            ownerWire.provider,
            ownerWire.conversationId,
            ownerWire.runtimeId,
            ownerWire.generation,
            ownerWire.executionId,
        )
        val key = SessionKey(owner.profile, provider, owner.conversationId)
        val headers = owner.dotHeaders()
        val client = AgclioSessionClient({ host.baseUrl }, { mapOf(host.authHeaderName to "1") })
        val snapshot = client.snapshot(key, headers).getOrNull() ?: return@withContext false
        val pending = snapshot.pendingApprovals.firstOrNull { item ->
            !item.kind.contains("question", ignoreCase = true) &&
                !item.kind.contains("elicitation", ignoreCase = true)
        } ?: return@withContext false
        val resultPayload = if (allow) {
            val choiceId = pending.options.firstOrNull { opt ->
                opt.kind?.startsWith("allow", ignoreCase = true) == true ||
                    opt.id.equals("accept", ignoreCase = true) ||
                    opt.id.equals("allow", ignoreCase = true) ||
                    opt.id.equals("approve", ignoreCase = true) ||
                    opt.id.equals("once", ignoreCase = true)
            }?.id ?: pending.options.firstOrNull { opt ->
                opt.kind?.startsWith("reject", ignoreCase = true) != true &&
                    !opt.id.contains("reject", ignoreCase = true) &&
                    !opt.id.contains("deny", ignoreCase = true) &&
                    !opt.id.contains("decline", ignoreCase = true) &&
                    !opt.id.contains("cancel", ignoreCase = true)
            }?.id ?: "accept"
            buildJsonObject {
                put("choiceId", choiceId)
                put("decision", choiceId)
            }
        } else {
            pending.options.firstOrNull { opt ->
                opt.kind?.startsWith("reject", ignoreCase = true) == true ||
                    opt.id.contains("reject", ignoreCase = true) ||
                    opt.id.contains("deny", ignoreCase = true) ||
                    opt.id.contains("decline", ignoreCase = true)
            }?.id?.let { denyId ->
                buildJsonObject {
                    put("choiceId", denyId)
                    put("decision", denyId)
                }
            }
        }
        val errorPayload = if (!allow && resultPayload == null) {
            buildJsonObject { put("cancelled", true) }
        } else null
        client.respondApproval(
            key = key,
            requestId = pending.requestId,
            result = resultPayload,
            error = errorPayload,
            extraHeaders = headers,
        ).isSuccess
    }

    private fun rootIdFor(sessionId: String): String? =
        if (roots.containsKey(sessionId)) sessionId else children[sessionId]?.rootId

    private fun rootFor(sessionId: String): Root? = roots[sessionId] ?: children[sessionId]?.let { roots[it.rootId] }
    private fun TeamRuntimeBinding.live(): Boolean = isLive() && !AuthPreferences.isRemoteEndpoint() &&
        AgentPersistentStorage.activeProfile(app) == profile

    private suspend fun nativeRoleDepth(sessionId: String): Int? {
        val root = rootFor(sessionId)?.takeIf { it.binding.live() } ?: return null
        val depth = try {
            AgentTeamRepository.forProfile(root.binding.profile, app).nativeMaxDepth(root.enrollment.host)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return null
        }
        return depth.takeIf { rootFor(sessionId) === root && root.binding.live() }
    }

    // An App/runtime-bound caller is required to enumerate anything.
    override suspend fun listProfiles(providerFilter: AgentKind?): List<TeamMemberProfile> = emptyList()
    override suspend fun forSession(sessionId: String, provider: AgentKind?): List<TeamMemberProfile> {
        val root = rootFor(sessionId)?.takeIf { it.binding.live() } ?: return emptyList()
        val binding = root.binding
        val live = providers
            .filter { provider == null || provider in it.kinds }
            .flatMap { nativeProvider ->
                try {
                    nativeProvider.profiles(binding, provider).map { profile ->
                        profile.copy(capabilities = nativeProvider.capabilities)
                    }
                } catch(cancelled:CancellationException){throw cancelled}
                catch(_:Exception){emptyList()}
            }
        if (live.isEmpty() || !binding.live()) return emptyList()
        val managed = try {
            AgentTeamRepository.forProfile(binding.profile, app).nativeProfiles(provider, root.enrollment.host)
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
        val pinned = if (isRootCaller) root.binding else children[request.parentSessionId]?.workspaceBinding
            ?: error("Team parent workspace unavailable")
        val parentBinding = TeamRuntimeBinding(pinned.runtime, pinned.workspace, pinned.cwd, pinned.profile) {
            roots[request.rootSessionId] === root && pinned.live()
        }
        val maxDepth = nativeRoleDepth(request.parentSessionId) ?: error("Team settings unavailable")
        check(parentBinding.isLive() && request.depth <= maxDepth) { "Team delegation depth changed" }
        val placement = prepareTeamWorkspace(app, parentBinding, request) { path ->
            controlBridge.admission(JSONObject().put("action", "record_workspace")
                .put("attempt_id", request.attemptId).put("epoch", request.bindingEpoch).put("workspace_path", path)) != null
        }
        val binding = placement.binding
        val childEnrollment = enroll(
            host = root.enrollment.host,
            depth = request.depth,
            allowSpawn = request.depth < maxDepth,
        )
        val enrichedRequest = request.copy(teamMcpEndpoint = childEnrollment?.endpoint, worktreePath = placement.path)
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
        val owner=native.nativeOwner ?: run {
            withContext(NonCancellable){runCatching{native.close()};childEnrollment?.let{revoke(it)}}
            throw TeamDispatchRefused("Native provider did not publish a Team owner")
        }
        val scopedId=teamNodeId(owner,root.bindingEpoch)
        val child = Child(request.rootSessionId, native, childEnrollment, phoneWork = !request.readOnly && !request.dotImMode, workspaceBinding = binding)
        return TeamSpawnedSession(scopedId, worktreePath = placement.path, nativeOwner=owner, initialStatus = TeamSessionStatus.PENDING, capabilities = native.nativeCapabilities, abandon = {
            try { native.close() } finally { childEnrollment?.let { revoke(it) } }
        }, start = {
            jobScope.launch {
                val started = rootLifecycleMutex.withLock {
                    if (binding.isLive() && children.putIfAbsent(scopedId, child) == null) {
                        childEnrollment?.let { aliases[it.actor] = scopedId }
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
                    orchestrator.markChildNotStarted(scopedId, request.attemptId)
                    return@launch
                }
                var retainCompleted = false
                try {
                    val updatePhase: suspend (TeamSessionStatus) -> Unit = { phase ->
                        orchestrator.markChildPhase(scopedId, phase, request.attemptId)
                    }
                    var outcome = try {
                        native.run(request.prompt, updatePhase)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        NativeTeamOutcome(TeamSessionStatus.FAILED)
                    }
                    while (true) {
                        val observed = orchestrator.onChildTurnFinished(scopedId, outcome.status, outcome.summary, request.attemptId)
                        if (outcome.status != TeamSessionStatus.COMPLETED || !orchestrator.hasActiveDescendants(scopedId)) {
                            retainCompleted = outcome.status == TeamSessionStatus.COMPLETED && observed in setOf(TeamSessionStatus.COMPLETED, TeamSessionStatus.PENDING, TeamSessionStatus.RUNNING, TeamSessionStatus.IDLE, TeamSessionStatus.WAITING_APPROVAL, TeamSessionStatus.WAITING_INPUT) &&
                                binding.isLive() && native.nativeOwner == owner && native.retainCompletedBinding()
                            break
                        }
                        val nextOutcome = try {
                            native.awaitNextTurn(update = { phase ->
                                if (phase == TeamSessionStatus.RUNNING) {
                                    orchestrator.markChildRunning(scopedId, request.attemptId)
                                } else {
                                    orchestrator.markChildPhase(scopedId, phase, request.attemptId)
                                }
                            })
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
                        // A recoverable, completed child retains the exact scoped actor and tiny
                        // native handle only until the owning root retires. No observer stays alive.
                        val retained = retainCompleted && rootLifecycleMutex.withLock {
                            roots[request.rootSessionId] === root && children[scopedId] === child &&
                                binding.isLive() && native.nativeOwner == owner
                        }
                        if (!retained) {
                            runCatching { native.close() }
                            children.remove(scopedId, child)
                            childEnrollment?.let { revoke(it) }
                        }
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
