package ai.antigem.data.agent.team

import android.app.Application
import ai.antigem.data.agent.codex.CodexTeamProvider
import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.LocalAgentLifecycleSignal
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatAttachment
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
    data class Aborted(override val sessionId: String?, val partialText: String = "") : DotGroupTurnResult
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
        var session: MemberSession? = null
        // Includes callers waiting for lock; changed only inside members.compute.
        var reservedTurns: Int = 0
    }

    private data class MemberSession(
        val child: NativeTeamChild,
        val runtimeId: String,
        val profileId: String,
        val modelId: String,
        val effort: String?,
        val pureChat: Boolean,
        val cwd: String,
        val nativeRoot: Boolean,
        val personalConversation: Boolean,
        var lastActiveMs: Long = System.currentTimeMillis(),
        var turnCount: Int = 0,
        var estimatedChars: Int = 0,
        var lastPersonalRecall: String? = null,
    )

    private val members = ConcurrentHashMap<MemberKey, MemberSlot>()
    private val _activeTurnCount = MutableStateFlow(0)
    val activeTurnCount: StateFlow<Int> = _activeTurnCount.asStateFlow()

    fun supports(kind: AgentKind): Boolean =
        !AuthPreferences.isRemoteEndpoint() && providers.any { kind in it.kinds }

    fun closeRoom(roomId: String) {
        members.entries.filter { it.key.roomId == roomId }.forEach { (key, slot) -> retire(key, slot) }
    }

    fun closeMember(roomId: String, memberId: String) {
        val key = MemberKey(roomId, memberId)
        members[key]?.let { retire(key, it) }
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
        if (automatic && session.nativeRoot && (child.nativeOwner?.let { team.retireIdleDotRoot(it) } != true)) return false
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
                    } else if (session == null || (now - session.lastActiveMs > SESSION_IDLE_MS &&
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
        personalMemory: DotPersonalMemoryInput? = null,
        personalConversation: Boolean = personalMemory != null,
        onSession: suspend (String) -> Unit,
        onText: suspend (String) -> Unit,
        onTeamRoot:suspend(String)->Unit={},
        onExecution: (suspend (DotGroupExecutionUpdate) -> Unit)? = null,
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
        val requested = TeamMemberProfile("$kind:$modelId", displayName, kind, modelId)
        val provider = providers.firstOrNull { it.supports(requested) }
            ?: return@withContext DotGroupTurnResult.Failed(null, "${kind.name} provider is unavailable")
        // A work-mode group member can use the same verified Codex root contract as Solo.
        // Other adapters retain their direct native tools; do not grant delegation to a provider
        // that has no authoritative root permission receipt.
        val nativeRoot = !pureChat && (soloWork || useFixedGroupWorkspace) && provider is CodexTeamProvider
        val cwd = if (pureChat || nativeRoot || useFixedGroupWorkspace) {
            try {
                AgentPersistentStorage.dotGroupWorkspace(app, runtime, profileId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return@withContext DotGroupTurnResult.Failed(null, "Dot group workspace is unavailable")
            }
        } else runtime.homePath
        val binding = TeamRuntimeBinding(runtime, cwd, cwd, profileId) {
            !AuthPreferences.isRemoteEndpoint() && RuntimeEnvironments.current(app).id == runtime.id &&
                AgentPersistentStorage.activeProfile(app) == profileId
        }
        evictSessions(System.currentTimeMillis(), runtime.id, profileId)
        val effort = reasoningEffort.takeIf { kind == AgentKind.CLAUDE || kind == AgentKind.CODEX }

        withMemberTurn(key) { slot ->
            fun ownsSlot() = members[key] === slot && binding.isLive()
            if (!ownsSlot()) return@withMemberTurn DotGroupTurnResult.Aborted(null)
            var sessionId: String? = null
            var streamedText = ""
            val stream: suspend (String) -> Unit = { partial ->
                val visible = dotVisibleReply(partial, streaming = true)
                if (ownsSlot() && visible.isNotBlank() && visible != streamedText) {
                    streamedText = visible
                    onText(visible)
                }
            }
            LocalAgentLifecycleSignal.commitModelSelection()
            _activeTurnCount.update { it + 1 }
            try {
                val cached = slot.session
                val sameConfig = cached != null && cached.runtimeId == runtime.id && cached.profileId == profileId &&
                    cached.modelId == modelId && cached.effort == effort && cached.pureChat == pureChat &&
                    cached.cwd == cwd && cached.nativeRoot == nativeRoot &&
                    cached.personalConversation == personalConversation
                if (!sameConfig && !closeSession(slot, automatic = true)) {
                    return@withMemberTurn DotGroupTurnResult.Failed(cached?.child?.id,
                        "The current team is still working or its state is unconfirmed. Try the new settings after it finishes.")
                }
                if (sameConfig && cached != null && (cached.turnCount >= MAX_TURNS ||
                        cached.estimatedChars + roomPrompt.length > MAX_CONTEXT_CHARS)) {
                    closeSession(slot, automatic = true)
                }
                val existing = slot.session
                val personal = personalMemory?.takeIf { personalConversation && ai.antigem.data.memory.AgentMemory.enabled.value && it.userText.isNotBlank() && it.turnId.isNotBlank() }
                    ?.let { DotPersonalMemoryTurn(it, kind, binding) }
                val recalled = personal?.recall()?.takeUnless { it == existing?.lastPersonalRecall }
                fun withRecall(prompt: String) = if (recalled == null) prompt else "Dot personal memory:\n$recalled\n\n$prompt"
                suspend fun <T> sendPersonal(child: NativeTeamChild, send: suspend () -> T): T =
                    if (personal == null) send() else personal.dispatch(child, send)
                val session: MemberSession
                val promptSize: Int
                val outcome: NativeTeamOutcome?
                if (existing != null) {
                    session = existing
                    sessionId = session.child.id
                    DotIsolatedSessionRegistry.get(app).register(session.child.id)
                    val prompt = withRecall(roomPrompt)
                    promptSize = prompt.length
                    onSession(session.child.id)
                    if(session.nativeRoot)session.child.nativeOwner?.let{team.scopedRootFor(it)}?.let{onTeamRoot(it)}
                    // Delivery and observation are separate provider operations. Once delivery is
                    // attempted, a missing receipt or result cannot authorize another launch.
                    outcome = session.child.observeDotExecution(::ownsSlot, onExecution) {
                        sendPersonal(session.child) {
                            if (attachments.isEmpty()) session.child.queueAndObserveTurn(prompt, stream)
                            else session.child.queueAndObserveTurnWithAttachments(prompt, attachments, stream)
                        }
                    }
                } else {
                    val available = provider.profiles(binding, kind).filter { it.available }
                    val resolved = resolveGroupProfile(available, modelId, displayName)
                        ?: return@withMemberTurn DotGroupTurnResult.Failed(null, "Model ${modelId.ifBlank { displayName }} is unavailable on ${kind.name}")
                    val prompt = withRecall(initialPrompt())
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
                    )
                    val child = if (nativeRoot && provider is CodexTeamProvider) {
                        provider.prepareDotRoot(binding, request, team, requireEnrollment = !useFixedGroupWorkspace)
                    } else provider.prepare(binding, request)
                    sessionId = child.id
                    DotIsolatedSessionRegistry.get(app).register(child.id)
                    session = MemberSession(child, runtime.id, profileId, modelId, effort, pureChat, cwd, nativeRoot, personalConversation)
                    slot.session = session
                    if (!ownsSlot()) return@withMemberTurn DotGroupTurnResult.Aborted(child.id)
                    promptSize = prompt.length
                    onSession(child.id)
                    if(nativeRoot)child.nativeOwner?.let{team.scopedRootFor(it)}?.let{onTeamRoot(it)}
                    outcome = child.observeDotExecution(::ownsSlot, onExecution) {
                        sendPersonal(child) {
                            if (attachments.isEmpty()) child.run(prompt, update = {}, onText = stream)
                            else child.runWithAttachments(prompt, attachments, update = {}, onText = stream)
                        }
                    }
                }
                val result = if (outcome == null) {
                    DotGroupTurnResult.Failed(sessionId, "The member turn could not be confirmed")
                } else {
                    mapDotOutcome(session.child.id, outcome, ownsSlot(), streamedText)
                }
                if (result is DotGroupTurnResult.Completed) {
                    session.lastActiveMs = System.currentTimeMillis()
                    if (recalled != null) session.lastPersonalRecall = recalled
                    session.turnCount += 1
                    session.estimatedChars += promptSize + maxOf(result.text.length, streamedText.length)
                } else closeSession(slot)
                result
            } catch (e: CancellationException) {
                closeSession(slot)
                throw e
            } catch (e: Exception) {
                closeSession(slot)
                DotGroupTurnResult.Failed(sessionId, e.message?.takeIf { it.isNotBlank() } ?: "Failed to run $displayName")
            } finally {
                _activeTurnCount.update { (it - 1).coerceAtLeast(0) }
                if (!binding.isLive()) {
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
    ): TeamMemberProfile? {
        if (available.isEmpty()) return null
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
        fallbackPartialText: String = "",
    ): DotGroupTurnResult = when {
        !stillLive -> DotGroupTurnResult.Aborted(sessionId, dotVisibleReply(outcome.summary).ifBlank { fallbackPartialText })
        outcome.status == TeamSessionStatus.COMPLETED ->
            DotGroupTurnResult.Completed(sessionId, dotVisibleReply(outcome.summary).ifBlank { fallbackPartialText })
        outcome.status == TeamSessionStatus.CANCELLED ||
            outcome.status == TeamSessionStatus.CANCEL_REQUESTED ->
            DotGroupTurnResult.Aborted(sessionId, dotVisibleReply(outcome.summary).ifBlank { fallbackPartialText })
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
