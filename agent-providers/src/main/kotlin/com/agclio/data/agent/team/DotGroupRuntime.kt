package com.agclio.data.agent.team

import android.app.Application
import com.agclio.data.agent.acp.AcpPreferences
import com.agclio.data.agent.agy.AgyHubTeamProvider
import com.agclio.data.agent.codex.CodexTeamProvider
import com.agclio.data.agent.claude.ClaudeTeamProvider
import com.agclio.data.local.AgentPersistentStorage
import com.agclio.data.local.LocalAgentLifecycleSignal
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.local.RuntimeBridgeHooks.BrowserSessionOwner
import com.agclio.data.local.RustPublicServices
import com.agclio.data.session.AgclioSessionClient
import com.agclio.data.session.ProviderId
import com.agclio.data.session.SessionKey
import com.agclio.data.session.RunPhase
import com.agclio.data.local.localTeamHosts
import com.agclio.data.preferences.AuthPreferences
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.ChatAttachment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

sealed interface DotGroupTurnResult {
    val sessionId: String?

    data class Completed(override val sessionId: String, val text: String) : DotGroupTurnResult
    data class SupplementAccepted(override val sessionId: String, val peerOwner: TeamNativeOwner? = null) : DotGroupTurnResult
    data class Aborted(override val sessionId: String?) : DotGroupTurnResult
    data class Failed(override val sessionId: String?, val reason: String) : DotGroupTurnResult
}

/** Owns the native session and serializes turns for each room member. */
class DotGroupRuntime internal constructor(
    private val app: Application,
    private val providers: List<NativeTeamProvider>,
    private val scope: CoroutineScope,
    private val team: NativeTeamRuntime,
) {
    private data class MemberKey(val roomId: String, val memberId: String)

    private class MemberSlot {
        val lock = Mutex()
        @Volatile var session: MemberSession? = null
        @Volatile var active: MemberSession? = null
        val supplementLock = Mutex()
        @Volatile var retireWhenIdle = false
        // Includes callers waiting for lock; changed only inside members.compute.
        var reservedTurns: Int = 0
    }

    private data class MemberSession(
        val child: NativeTeamChild,
        val kind: AgentKind,
        val runtimeId: String,
        val profileId: String,
        val modelId: String,
        val acpProviderId: String?,
        val effort: String?,
        val pureChat: Boolean,
        val cwd: String,
        val nativeRoot: Boolean,
        val personalConversation: Boolean,
        val workSurface: TeamWorkSurface?,
        val browserBridgeGeneration: String?,
        var lastActiveMs: Long = System.currentTimeMillis(),
        var turnCount: Int = 0,
        var estimatedChars: Int = 0,
        val contextDelivery: DotGroupContextDelivery = DotGroupContextDelivery(),
    )

    private val members = ConcurrentHashMap<MemberKey, MemberSlot>()
    private val _activeTurnCount = MutableStateFlow(0)
    val activeTurnCount: StateFlow<Int> = _activeTurnCount.asStateFlow()

    private fun ownsNativeSession(roomId: String, matches: (TeamNativeOwner) -> Boolean,
        matchesChild: (TeamNativeOwner) -> Boolean): Boolean = members.entries.any { (key, slot) ->
        if (key.roomId != roomId) return@any false
        val session = slot.session?.takeUnless { it.pureChat } ?: return@any false
        val native = session.child.nativeOwner ?: return@any false
        matches(native) || (session.nativeRoot && matchesChild(native))
    }
    /** Screen focus grants phone use only to actual native work members and descendants. */
    fun ownsPhoneSession(roomId: String, owner: com.agclio.data.local.RuntimeBridgeHooks.PhoneFocusScope): Boolean =
        ownsNativeSession(roomId, { it.matchesPhoneScope(owner) }) {
            team.ownsPhoneChild(it.provider, it.conversationId, owner)
        }
    /** The room may use only current native work bindings, including real descendants. */
    private fun currentBrowserOwner(slot: MemberSlot, model: String?): Pair<MemberSession, BrowserSessionOwner>? {
        if (slot.retireWhenIdle || AuthPreferences.isRemoteEndpoint()) return null
        val session = slot.session?.takeUnless { it.pureChat } ?: return null
        if (model != null && session.modelId != model) return null
        val host = RustPublicServices.localTeamHosts.value?.takeIf { it.isAlive } ?: return null
        if (session.browserBridgeGeneration != host.generation ||
            session.runtimeId != RuntimeEnvironments.current(app).id ||
            session.profileId != AgentPersistentStorage.activeProfile(app)) return null
        val native = session.child.nativeOwner ?: return null
        val owner = native.browserOwner(host.generation) ?: return null
        if (owner.runtimeId != session.runtimeId || owner.profile != session.profileId) return null
        return session to owner
    }

    fun ownsBrowserSession(roomId: String, owner: BrowserSessionOwner, roomMembers: Map<String, String>? = null): Boolean =
        members.entries.any { (key, slot) ->
            if (key.roomId != roomId || roomMembers != null && key.memberId !in roomMembers) return@any false
            val (session, native) = currentBrowserOwner(slot, roomMembers?.get(key.memberId)) ?: return@any false
            members[key] === slot && (native == owner ||
                (native.bridgeGeneration == owner.bridgeGeneration && session.nativeRoot &&
                    session.child.nativeOwner?.let { team.ownsBrowserChild(it, owner) } == true))
        }

    fun primaryBrowserOwner(roomId: String, roomMembers: Map<String, String>, preferredMember: String?): BrowserSessionOwner? =
        chooseDotBrowserOwner(members.entries.mapNotNull { (key, slot) ->
            if (key.roomId != roomId || key.memberId !in roomMembers) return@mapNotNull null
            val (session, owner) = currentBrowserOwner(slot, roomMembers[key.memberId]) ?: return@mapNotNull null
            if (members[key] !== slot) return@mapNotNull null
            DotBrowserCandidate(key.memberId, owner, slot.active === session)
        }, preferredMember)

    /** Read the existing, pinned native receipt only on a user-requested browser open. */
    suspend fun confirmPrimaryBrowserOwner(roomId: String, roomMembers: Map<String, String>,
        preferredMember: String?, owner: BrowserSessionOwner): Boolean {
        val host = RustPublicServices.localTeamHosts.value?.takeIf { it.isAlive && it.generation == owner.bridgeGeneration } ?: return false
        val native = TeamNativeOwner(owner.profile, owner.provider, owner.conversationId, owner.runtimeId,
            generation = owner.generation.takeUnless { owner.provider == "acp" },
            executionId = owner.generation.takeIf { owner.provider == "acp" })
        val provider = ProviderId.entries.firstOrNull { it.wire == native.provider } ?: return false
        val client = AgclioSessionClient({ host.baseUrl }, { mapOf(host.authHeaderName to "1") })
        val result = client.snapshot(SessionKey(native.profile, provider, native.conversationId), native.dotHeaders(), historyWindow = true)
        result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        val snapshot = result.getOrNull()?.takeIf { native.dotSnapshotBelongs(it) } ?: return false
        if (preferredMember == null && snapshot.runState.phase !in setOf(RunPhase.RUNNING, RunPhase.WAITING_APPROVAL)) return false
        return RustPublicServices.localTeamHosts.value === host && host.isAlive &&
            primaryBrowserOwner(roomId, roomMembers, preferredMember) == owner
    }

    fun supports(kind: AgentKind): Boolean =
        !AuthPreferences.isRemoteEndpoint() && providers.any { kind in it.kinds }

    fun closeRoom(roomId: String) {
        members.entries.filter { it.key.roomId == roomId }.forEach { (key, slot) -> retire(key, slot) }
    }

    fun closeMember(roomId: String, memberId: String) {
        val key = MemberKey(roomId, memberId)
        members[key]?.let { retire(key, it) }
    }

    /** Release this member's admission, but let its actual native Team root finish accepted work. */
    fun retireMemberWhenIdle(roomId: String, memberId: String) {
        val key = MemberKey(roomId, memberId)
        val slot = members[key] ?: return
        slot.retireWhenIdle = true
        scope.launch {
            slot.lock.withLock { finishRetirement(key, slot) }
        }
    }

    /** Called on actual Team work/receipt changes, not a new idle polling timer. */
    internal fun retryPendingMemberRetirements() {
        members.entries.forEach { (key, slot) ->
            if (slot.retireWhenIdle) scope.launch {
                if (!slot.lock.tryLock()) return@launch
                try { finishRetirement(key, slot) } finally { slot.lock.unlock() }
            }
        }
    }

    private suspend fun finishRetirement(key: MemberKey, slot: MemberSlot) {
        if (members[key] !== slot || !slot.retireWhenIdle) return
        if (closeSession(slot, automatic = true)) members.remove(key, slot)
    }

    private fun retire(key: MemberKey, slot: MemberSlot) {
        if (members.remove(key, slot)) {
            scope.launch { slot.lock.withLock { closeSession(slot) } }
        }
    }

    private suspend inline fun withMemberTurn(
        key: MemberKey,
        action: (MemberSlot) -> DotGroupTurnResult,
    ): DotGroupTurnResult {
        val slot = checkNotNull(members.compute(key) { _, current ->
            (current ?: MemberSlot()).also { it.reservedTurns++ }
        })
        try {
            return slot.lock.withLock { action(slot) }
        } finally {
            members.computeIfPresent(key) { _, current ->
                if (current !== slot) return@computeIfPresent current
                current.reservedTurns--
                if (current.reservedTurns != 0 || !current.lock.tryLock()) return@computeIfPresent current
                try {
                    current.takeIf { it.session != null }
                } finally {
                    current.lock.unlock()
                }
            }
        }
    }

    private suspend fun closeSession(slot: MemberSlot, automatic: Boolean = false): Boolean {
        val session = slot.session ?: return true
        val child = session.child
        if (automatic && session.nativeRoot) {
            val retired = try { child.nativeOwner?.let { team.retireIdleDotRoot(it) } == true }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { false }
            if (!retired) return false
        }
        slot.session = null
        withContext(NonCancellable) {
            runCatching { withTimeoutOrNull(4_000L) { child.cancel() } }
            runCatching { withTimeoutOrNull(4_000L) { child.close() } }
        }
        return true
    }

    internal fun retireUnavailableBindings() {
        if (members.isEmpty()) return
        scope.launch {
            evictSessions(
                System.currentTimeMillis(),
                RuntimeEnvironments.current(app).id,
                AgentPersistentStorage.activeProfile(app),
                remote = AuthPreferences.isRemoteEndpoint(),
            )
        }
    }

    private suspend fun evictSessions(now: Long, runtimeId: String, profileId: String, remote: Boolean = false) {
        members.forEach { (key, slot) ->
            if (slot.lock.tryLock()) {
                try {
                    val session = slot.session
                    if (session != null && (remote || session.runtimeId != runtimeId || session.profileId != profileId)) {
                        retire(key, slot)
                    } else if (session == null || ((slot.retireWhenIdle || now - session.lastActiveMs > SESSION_IDLE_MS) &&
                            closeSession(slot, automatic = true))) {
                        // Cleanup can suspend while a fresh turn is already waiting for this slot.
                        members.computeIfPresent(key) { _, current ->
                            current.takeUnless { it === slot && it.reservedTurns == 0 }
                        }
                    }
                } finally {
                    slot.lock.unlock()
                }
            }
        }
    }

    /** Send a user's interjection on the already active exact room/member.
     * A null result means no send was attempted: the normal serialized turn can proceed.
     * Once a native request has been attempted, an unknown result must not be replayed.
     */
    /** Actual active child selection only; Rust still resolves explicit mentions and reserves delivery. */
    fun activePeerTargets(roomId: String): Set<String> = members.entries.mapNotNullTo(linkedSetOf()) { (key, slot) ->
        if (key.roomId == roomId && !slot.retireWhenIdle &&
            slot.active?.child?.let { it.supportsExactPeerSteering && it.nativeOwner != null } == true)
            key.memberId else null
    }

    suspend fun supplementActiveMember(
        roomId: String, memberId: String, text: String,
        attachments: List<ChatAttachment> = emptyList(),
        groupHistory: DotGroupHistory? = null,
        peerMessage: Boolean = false,
    ): DotGroupTurnResult? = withContext(Dispatchers.IO) {
        val key = MemberKey(roomId, memberId)
        val slot = members[key] ?: return@withContext null
        val active = slot.active ?: return@withContext null
        val provider = providers.firstOrNull { it.supports(TeamMemberProfile(
            id = active.acpProviderId?.let { "acp:$it" } ?: active.modelId,
            displayName = "", agentKind = active.kind, modelId = active.modelId,
            acpProviderId = active.acpProviderId,
        )) } ?: return@withContext null
        if (peerMessage) {
            if (!active.child.supportsExactPeerSteering) return@withContext null
        } else if (!(active.child.nativeCapabilities ?: provider.capabilities).supportsSteer &&
            !active.child.supportsCooperativeUserPriority) return@withContext null
        suspend fun dispatch(): DotGroupTurnResult? {
            if (members[key] !== slot || slot.active !== active || slot.retireWhenIdle ||
                AuthPreferences.isRemoteEndpoint() || RuntimeEnvironments.current(app).id != active.runtimeId ||
                AgentPersistentStorage.activeProfile(app) != active.profileId) return null
            try {
                // The slot can exist before its first prompt is admitted. Use the
                // existing exact native projection to distinguish that from an active turn.
                val owner = active.child.nativeOwner ?: return null
                val host = com.agclio.data.local.RustPublicServices.localTeamHosts.value ?: return null
                val providerId = com.agclio.data.session.ProviderId.entries.firstOrNull { it.wire == owner.provider }
                    ?: return null
                val nativeClient = com.agclio.data.session.AgclioSessionClient({ host.baseUrl }, { mapOf(host.authHeaderName to "1") })
                val observed = nativeClient.snapshot(com.agclio.data.session.SessionKey(owner.profile, providerId, owner.conversationId), owner.dotHeaders())
                observed.exceptionOrNull()?.let { if (it is CancellationException) throw it }
                val snapshot = observed.getOrNull()?.takeIf { owner.dotSnapshotBelongs(it) } ?: return null
                if (snapshot.runState.phase !in setOf(com.agclio.data.session.RunPhase.RUNNING, com.agclio.data.session.RunPhase.WAITING_APPROVAL)) return null
                val media = com.agclio.data.files.AttachedFiles.nativeMediaForSend(app, attachments)
                if (slot.active !== active || active.child.nativeOwner != owner ||
                    com.agclio.data.local.RustPublicServices.localTeamHosts.value !== host) return null
                val prompt = active.contextDelivery.prepare(groupHistory, text, owner).prompt
                val turn = snapshot.runState.activeTurnId?.takeIf(String::isNotBlank)
                val accepted = if (peerMessage) {
                    if (turn == null || snapshot.runState.phase != com.agclio.data.session.RunPhase.RUNNING) return null
                    active.child.steerPeerMessage(prompt, turn)
                } else active.child.prioritizeUserMessage(
                    "[Latest user instruction — address this before continuing prior work]\n$prompt", media,
                    expectedTurnId = turn,
                )
                return if (accepted)
                    DotGroupTurnResult.SupplementAccepted(active.child.id, owner.takeIf { peerMessage })
                else DotGroupTurnResult.Failed(active.child.id, "Supplement delivery was not confirmed; not automatically replayed.")
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                return DotGroupTurnResult.Failed(active.child.id, "Supplement delivery was not confirmed; not automatically replayed.")
            }
        }
        // A peer must not sit ahead of an already admitted user interjection.
        if (peerMessage) {
            if (!slot.supplementLock.tryLock()) return@withContext null
            try { dispatch() } finally { slot.supplementLock.unlock() }
        } else slot.supplementLock.withLock { dispatch() }
    }

    /** Only an exact current room/member owner may contribute confirmed projection keys.
     * The dispatch revalidates this snapshot under the member slot and falls back to the
     * original full bounded prompt if the native owner or receipt set changed.
     */
    fun confirmedContext(roomId: String, memberId: String): DotGroupConfirmedContext? {
        val session = members[MemberKey(roomId, memberId)]?.session ?: return null
        return session.contextDelivery.confirmed(session.child.nativeOwner)
    }

    /** Only a verified Rust peer-delivery receipt advances the public history cursor. */
    fun confirmPeerContext(roomId: String, memberId: String, owner: TeamNativeOwner, key: String) {
        val session = members[MemberKey(roomId, memberId)]?.session ?: return
        if (key.isNotBlank() && session.child.nativeOwner == owner) {
            session.contextDelivery.completed(DotGroupContextDelivery.Payload("", setOf(key), owner), owner)
        }
    }

    suspend fun runMemberTurn(
        roomId: String,
        memberId: String,
        kind: AgentKind,
        modelId: String,
        displayName: String,
        initialPrompt: suspend () -> String,
        roomPrompt: String,
        reasoningEffort: String,
        pureChat: Boolean,
        attachments: List<ChatAttachment> = emptyList(),
        useFixedGroupWorkspace: Boolean = false,
        soloWork: Boolean = false,
        workSurface: TeamWorkSurface? = null,
        personalMemory: DotPersonalMemoryInput? = null,
        personalConversation: Boolean = personalMemory != null,
        onSession: suspend (String) -> Unit,
        onTeamRoot:suspend(String)->Unit={},
        onExecution: (suspend (DotGroupExecutionUpdate) -> Unit)? = null,
        onReplyObserved: suspend (String) -> Unit = {},
        onNativeAssistant: (suspend (DotNativeAssistantMessage) -> Unit)? = null,
        nativeAssistantObservationOnly: Boolean = false,
        allowSupplement: Boolean = false,
        groupHistory: DotGroupHistory? = null,
    ): DotGroupTurnResult = withContext(Dispatchers.IO) {
        if (!supports(kind)) {
            return@withContext DotGroupTurnResult.Failed(null, "${kind.name} is unavailable for Dot group chat")
        }
        val runtime = RuntimeEnvironments.current(app)
        if (!runtime.isInstalled) {
            return@withContext DotGroupTurnResult.Failed(null, "Local runtime is not installed")
        }
        val profileId = AgentPersistentStorage.activeProfile(app)
        val key = MemberKey(roomId, memberId)
        val selection = AcpPreferences.get(app).selection(kind)
        val acpProviderId = dotAcpProviderId(selection, AcpPreferences.builtIn(kind)?.id)
        val requested = TeamMemberProfile(
            id = acpProviderId?.let { "acp:$it" } ?: "$kind:$modelId",
            displayName = displayName,
            agentKind = kind,
            modelId = modelId,
            acpProviderId = acpProviderId,
        )
        val provider = providers.firstOrNull { it.supports(requested) }
            ?: return@withContext DotGroupTurnResult.Failed(null, "${kind.name} provider is unavailable")
        // A work-mode group member can use the same verified Codex root contract as Solo.
        // Other adapters retain their direct native tools; do not grant delegation to a provider
        // that has no authoritative root permission receipt.
        val activeWorkSurface = workSurface.takeUnless { pureChat }
        val nativeRoot = !pureChat && (soloWork || useFixedGroupWorkspace) &&
            (provider is CodexTeamProvider || (provider is ClaudeTeamProvider && activeWorkSurface == TeamWorkSurface.NOVEL))
        val routeLive = {
            !AuthPreferences.isRemoteEndpoint() && RuntimeEnvironments.current(app).id == runtime.id &&
                AgentPersistentStorage.activeProfile(app) == profileId
        }
        evictSessions(System.currentTimeMillis(), runtime.id, profileId)
        val effort = nativeTeamReasoningEffort(reasoningEffort)
        if (allowSupplement) supplementActiveMember(roomId, memberId, roomPrompt, attachments, groupHistory)?.let { return@withContext it }

        withMemberTurn(key) { slot ->
            fun ownsSlot() = members[key] === slot && !slot.retireWhenIdle && routeLive()
            suspend fun publishReply(text: String) {
                if (ownsSlot()) onReplyObserved(text)
            }
            suspend fun <T> withNativeAssistant(run: suspend () -> T): T =
                if ((pureChat && !nativeAssistantObservationOnly) || onNativeAssistant == null) run()
                else withContext(DotNativeAssistantUpdates(nativeAssistantObservationOnly) { item ->
                    if (ownsSlot()) onNativeAssistant(item)
                }) { run() }
            if (!ownsSlot()) return@withMemberTurn DotGroupTurnResult.Aborted(null)
            var sessionId: String? = null
            LocalAgentLifecycleSignal.commitModelSelection()
            _activeTurnCount.update { it + 1 }
            try {
                val cached = slot.session
                val sameConfig = cached != null && cached.runtimeId == runtime.id && cached.profileId == profileId &&
                    cached.kind == kind && cached.modelId == modelId && cached.acpProviderId == acpProviderId &&
                    cached.effort == effort && cached.pureChat == pureChat &&
                    cached.nativeRoot == nativeRoot &&
                    cached.personalConversation == personalConversation && cached.workSurface == activeWorkSurface
                if (!sameConfig && !closeSession(slot, automatic = true)) {
                    return@withMemberTurn DotGroupTurnResult.Failed(cached?.child?.id,
                        "The current team is still working or its state is unconfirmed. Try the new settings after it finishes.")
                }
                if (sameConfig && cached != null) {
                    val prepared = cached.contextDelivery.prepare(groupHistory, roomPrompt, cached.child.nativeOwner)
                    if (cached.turnCount >= MAX_TURNS ||
                        prepared.exceedsContextBudget(cached.estimatedChars, pureChat, MAX_CONTEXT_CHARS)) {
                        closeSession(slot, automatic = true)
                    }
                }
                val existing = slot.session
                // Reuse the confirmed native cwd throughout an existing session. The shared
                // default only takes effect for the next truly new WORK session.
                val cwd = try {
                    resolveDotMemberCwd(existing?.cwd, pureChat,
                        RuntimeEnvironments.userWorkDirectory(app, runtime)) {
                        AgentPersistentStorage.dotGroupWorkspace(app, runtime, profileId)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    return@withMemberTurn DotGroupTurnResult.Failed(existing?.child?.id,
                        failure.message?.takeIf { it.isNotBlank() } ?: "Dot group workspace is unavailable")
                }
                val binding = TeamRuntimeBinding(runtime, cwd, cwd, profileId, routeLive)
                val personal = personalMemory?.takeIf { personalConversation && com.agclio.data.memory.AgentMemory.enabled.value && it.userText.isNotBlank() && it.turnId.isNotBlank() }
                    ?.let { DotPersonalMemoryTurn(it, kind, binding) }
                suspend fun <T> sendPersonal(child: NativeTeamChild, send: suspend () -> T): T =
                    if (personal == null) send() else personal.dispatch(child, send)
                val nativeAttachments = com.agclio.data.files.AttachedFiles.nativeMediaForSend(app, attachments)
                val session: MemberSession
                val promptSize: Int
                val outcome: NativeTeamOutcome?
                val deliveredContext: DotGroupContextDelivery.Payload
                if (existing != null) {
                    session = existing
                    sessionId = session.child.id
                    DotIsolatedSessionRegistry.get(app).register(session.child.id)
                    deliveredContext = session.contextDelivery.prepare(groupHistory, roomPrompt, session.child.nativeOwner)
                    val prompt = dotWorkConversationPrompt(deliveredContext.prompt, pureChat)
                    promptSize = prompt.length
                    onSession(session.child.id)
                    if(session.nativeRoot)session.child.nativeOwner?.let{team.scopedRootFor(it)}?.let{onTeamRoot(it)}
                    // Delivery and observation are separate provider operations. Once delivery is
                    // attempted, a missing receipt or result cannot authorize another launch.
                    slot.active = session
                    outcome = withNativeAssistant { session.child.observeDotExecution(::ownsSlot, onExecution) {
                        sendPersonal(session.child) {
                            // The slot serializes user turns. A provider without a native queue
                            // must receive a fresh prompt on its current session, not fake QUEUE.
                            session.child.runSerializedDotTurn(prompt, nativeAttachments, provider.capabilities, ::publishReply)
                        }
                    } }
                } else {
                    // ACP preparation resolves the exact selected registry provider on Rust.
                    // Do not enumerate other providers or substitute a cached model/identity.
                    val resolved = if (acpProviderId != null) requested.copy(capabilities = provider.capabilities)
                    else resolveGroupProfile((if (provider is AgyHubTeamProvider) provider.profilesForDot(binding, modelId)
                        else provider.profiles(binding, kind)).filter { it.available }, modelId, displayName,
                        exactNativeAgy = kind == AgentKind.AGY)
                        ?: return@withMemberTurn DotGroupTurnResult.Failed(null, "Model ${modelId.ifBlank { displayName }} is unavailable on ${kind.name}")
                    val prompt = dotWorkConversationPrompt(initialPrompt(), pureChat, firstNativeTurn = true)
                    if (!ownsSlot()) return@withMemberTurn DotGroupTurnResult.Aborted(null)
                    val request = TeamChildSpawnRequest(
                        parentSessionId = roomId,
                        rootSessionId = roomId,
                        depth = if (nativeRoot) 0 else 1,
                        profile = resolved,
                        title = displayName,
                        prompt = prompt,
                        dotImMode = pureChat,
                        isolatedDotBranch = true,
                        readOnly = false,
                        reasoningEffort = effort,
                        workSurface = activeWorkSurface,
                    )
                    val child = if (nativeRoot && provider is CodexTeamProvider) {
                        provider.prepareDotRoot(binding, request, team, requireEnrollment = !useFixedGroupWorkspace || activeWorkSurface == TeamWorkSurface.NOVEL)
                    } else if (nativeRoot && provider is ClaudeTeamProvider) {
                        provider.prepareDotRoot(binding, request, team)
                    } else provider.prepare(binding, request)
                    sessionId = child.id
                    DotIsolatedSessionRegistry.get(app).register(child.id)
                    session = MemberSession(child, kind, runtime.id, profileId, modelId, acpProviderId, effort, pureChat, cwd, nativeRoot, personalConversation, activeWorkSurface,
                        RustPublicServices.localTeamHosts.value?.takeIf { it.isAlive }?.generation)
                    slot.session = session
                    deliveredContext = session.contextDelivery.prepare(groupHistory, roomPrompt, child.nativeOwner)
                    if (!ownsSlot()) return@withMemberTurn DotGroupTurnResult.Aborted(child.id)
                    promptSize = prompt.length
                    onSession(child.id)
                    if(nativeRoot)child.nativeOwner?.let{team.scopedRootFor(it)}?.let{onTeamRoot(it)}
                    slot.active = session
                    outcome = withNativeAssistant { child.observeDotExecution(::ownsSlot, onExecution) {
                        sendPersonal(child) {
                            if (nativeAttachments.isEmpty()) child.run(prompt, update = {}, onText = ::publishReply)
                            else child.runWithAttachments(prompt, nativeAttachments, update = {}, onText = ::publishReply)
                        }
                    } }
                }
                val result = if (outcome == null) {
                    DotGroupTurnResult.Failed(sessionId, "The member turn could not be confirmed")
                } else {
                    mapDotOutcome(session.child.id, outcome, ownsSlot())
                }
                if (result is DotGroupTurnResult.Completed) {
                    session.contextDelivery.completed(deliveredContext, session.child.nativeOwner)
                    session.lastActiveMs = System.currentTimeMillis()
                    session.turnCount += 1
                    session.estimatedChars += promptSize + result.text.length
                } else closeSession(slot, automatic = slot.retireWhenIdle)
                result
            } catch (e: CancellationException) {
                withContext(NonCancellable) { closeSession(slot, automatic = slot.retireWhenIdle) }
                throw e
            } catch (e: Exception) {
                closeSession(slot, automatic = slot.retireWhenIdle)
                DotGroupTurnResult.Failed(sessionId, e.message?.takeIf { it.isNotBlank() } ?: "Failed to run $displayName")
            } finally {
                slot.active = null
                _activeTurnCount.update { (it - 1).coerceAtLeast(0) }
                if (!routeLive()) {
                    closeSession(slot)
                    members.remove(key, slot)
                }
            }
        }
    }

    private fun resolveGroupProfile(
        available: List<TeamMemberProfile>,
        modelId: String,
        displayName: String,
        exactNativeAgy: Boolean = false,
    ): TeamMemberProfile? {
        if (available.isEmpty()) return null
        if (exactNativeAgy && modelId.isNotBlank()) return resolveExplicitNativeAgyGroupProfile(available, modelId)
        val target = modelId.trim()
        if (target.isEmpty()) {
            return available.firstOrNull { it.acpProviderId == null } ?: available.first()
        }
        return available.firstOrNull { it.acpProviderId == null && it.modelId.equals(target, ignoreCase = true) }
            ?: available.firstOrNull { it.modelId.equals(target, ignoreCase = true) }
            ?: (available.firstOrNull { it.acpProviderId == null } ?: available.first()).copy(
                modelId = target,
                displayName = displayName.ifBlank { target },
            )
    }

    private fun mapDotOutcome(
        sessionId: String,
        outcome: NativeTeamOutcome,
        stillLive: Boolean,
    ): DotGroupTurnResult = when {
        !stillLive -> DotGroupTurnResult.Aborted(sessionId)
        outcome.status == TeamSessionStatus.COMPLETED ->
            DotGroupTurnResult.Completed(sessionId, dotVisibleReply(outcome.summary))
        outcome.status == TeamSessionStatus.CANCELLED ||
            outcome.status == TeamSessionStatus.CANCEL_REQUESTED ->
            DotGroupTurnResult.Aborted(sessionId)
        else -> DotGroupTurnResult.Failed(
            sessionId,
            dotVisibleReply(outcome.summary).ifBlank { "Turn finished with status ${outcome.status.name}" },
        )
    }

    private companion object {
        const val SESSION_IDLE_MS = 15L * 60L * 1000L
        const val MAX_TURNS = 20
        const val MAX_CONTEXT_CHARS = 120_000
    }
}

/** Preserve protocol intent; registry/provider validity is decided by the native launch. */
internal fun dotAcpProviderId(selection: String, builtInId: String?): String? = when (selection) {
    "" -> null
    "acp" -> builtInId
    else -> selection
}

/** A completed member slot is safe to prompt directly if its native protocol has no queue. */
internal suspend fun NativeTeamChild.runSerializedDotTurn(
    prompt: String,
    attachments: List<ChatAttachment>,
    providerCapabilities: TeamProviderCapabilities,
    onText: suspend (String) -> Unit = {},
): NativeTeamOutcome? {
    val supportsQueue = nativeCapabilities?.supportsQueue ?: providerCapabilities.supportsQueue
    return if (supportsQueue) {
        if (attachments.isEmpty()) queueAndObserveTurn(prompt, onText)
        else queueAndObserveTurnWithAttachments(prompt, attachments, onText)
    } else {
        if (attachments.isEmpty()) run(prompt, update = {}, onText = onText)
        else runWithAttachments(prompt, attachments, update = {}, onText = onText)
    }
}

/** Native providers decide whether an explicitly selected effort/variant is supported. */
internal fun nativeTeamReasoningEffort(value: String?): String? = value?.trim()?.takeIf(String::isNotEmpty)

/** Native AGY model IDs are opaque, including MODEL_PLACEHOLDER values. */
internal fun resolveExplicitNativeAgyGroupProfile(available: List<TeamMemberProfile>, modelId: String): TeamMemberProfile? =
    available.firstOrNull { it.available && it.agentKind == AgentKind.AGY && it.acpProviderId == null && it.modelId == modelId.trim() }
