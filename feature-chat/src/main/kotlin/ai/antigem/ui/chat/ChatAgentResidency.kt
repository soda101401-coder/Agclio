package ai.antigem.ui.chat

import ai.antigem.data.agent.BackgroundChatTurn
import ai.antigem.data.agent.BackgroundTurnPhase
import ai.antigem.data.agent.acp.AcpPreferences
import ai.antigem.data.agent.acp.AcpRuntimeIdleCandidate
import ai.antigem.data.agent.acp.reclaimRuntimeIdle
import ai.antigem.data.agent.acp.runtimeIdleCandidates
import ai.antigem.data.agent.dsh.ensureLocalRpcReady
import ai.antigem.data.agent.team.DotGroupRuntime
import ai.antigem.data.agent.team.NativeTeamRuntime
import ai.antigem.data.agent.team.TeamSessionStatus
import ai.antigem.data.automation.LocalAutomationScheduler
import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.LinuxEnvironmentManager
import ai.antigem.data.local.LocalAgentLifecycleSignal as Signal
import ai.antigem.data.local.LocalAgentStartup
import ai.antigem.data.local.LocalCliJobs
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.LocalServerStatus
import ai.antigem.data.local.LocalTerminalManager
import ai.antigem.data.local.RuntimeBindingInventory
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.RustCodexRuntime
import ai.antigem.data.local.RustOpenCodeRuntime
import ai.antigem.data.preferences.AppRuntimeStrategyPreferences
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.AgentResidency
import ai.antigem.domain.AppRuntimeStrategy
import ai.antigem.domain.model.AgentKind
import android.app.Application
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private data class Selection(
    val displayed: AgentKind?,
    val conversation: String?,
    val runtimeId: String,
    val remote: Boolean,
    val executorRevision: Long,
)

private data class WarmState(
    val focus: Signal.Focus?,
    val window: Signal.Window,
    val mode: AppRuntimeStrategy,
    val revision: Long,
    val executorRevision: Long,
)

/** The VM owns the real chat, so background workers starting Application never warm an arbitrary CLI. */
internal fun ChatViewModel.observeAgentResidency() {
    val app = getApplication<Application>()
    val strategy = AppRuntimeStrategyPreferences.strategy(app)
    val registry = AcpPreferences.get(app)
    viewModelScope.launch {
        combine(store.currentConversation, newChatAgent, runtimeSelection, LinuxEnvironmentManager.executorChanges) {
                chat, draft, runtime, revision ->
            val remote = AuthPreferences.isRemoteEndpoint() || chat?.isCloud == true
            val agent = when {
                remote -> null
                chat != null -> backendRegistry.nativeAgentOf(chat)
                registry.selection(draft).isEmpty() -> draft
                else -> null
            }
            Selection(agent, chat?.id, chat?.let { workspaceRuntimeIdImpl(it) } ?: runtime.id, remote, revision)
        }.distinctUntilChanged().collect { selection ->
            Signal.select(app, selection.displayed, selection.runtimeId, selection.conversation, selection.remote)
        }
    }

    viewModelScope.launch {
        // A foreground return is also a focus event when Android froze a due timer.
        combine(Signal.focus, Signal.window, Signal.admission) { focus, window, revision ->
            focus?.takeIf { window.foreground } to revision
        }.distinctUntilChanged().collect { (focus, _) ->
            if (focus?.agent == AgentKind.DSH && isDshEnabled && Signal.isFocused(AgentKind.DSH, focus.runtimeId) &&
                focus.runtimeId == RuntimeEnvironments.current(app).id && !dshBackend.connected.value) {
                dshBackend.start(autoInstallIfMissing = false, userInitiated = false)
            }
            if (focus != null) store.currentConversation.value?.takeIf {
                it.id == focus.conversation && it.acpProvider != null
            }?.id?.let(acpBackend::ensureConnected)
        }
    }

    viewModelScope.launch {
        val snapshots = combine(Signal.focus, Signal.window, strategy, Signal.admission,
            LinuxEnvironmentManager.executorChanges, ::WarmState)
        combine(snapshots, enabledAgents, LocalServerManager.rustHostStatus) { state, enabled, host ->
            val focus = state.focus
            if (!state.window.foreground || focus == null || host !is LocalServerStatus.Running) null
            else state to enabled.filterTo(mutableSetOf()) {
                focus.agent == it || registry.selection(it).isEmpty()
            }
        }.distinctUntilChanged().collectLatest { request ->
            val (state, native) = request ?: return@collectLatest
            try {
                LocalAgentStartup.warm(
                    context = app,
                    focus = checkNotNull(state.focus),
                    native = native,
                    mode = state.mode,
                    window = state.window,
                    revision = state.revision,
                    executorRevision = state.executorRevision,
                    onWarmDsh = { dshBackend.service.ensureLocalRpcReady(allowOnDemandWake = true) },
                )
            } catch (failure: CancellationException) {
                if (!isActive) throw failure
            } catch (failure: Exception) {
                Log.w("AgentResidency", "Skipped a stale warmup: ${failure.javaClass.simpleName}")
            }
        }
    }
    superviseIdleAgents(app)
}

private sealed interface Instance {
    data class OpenCode(val connection: RustOpenCodeRuntime.Connection) : Instance
    data class Codex(val binding: RustCodexRuntime.Binding) : Instance
    data class Acp(val conversationId: String, val provider: String, val runtimeId: String,
        val reference: Any, val revision: Long) : Instance
}

private fun AcpRuntimeIdleCandidate.handle() =
    Instance.Acp(conversationId, providerId, runtimeId, instance, connectionRevision)

private fun ChatViewModel.codexBusy() =
    codexBackend.conversations.value.any { it.isRunning } || codexBackend.isCurrentChatActivelyRunning.value ||
        codexBackend.isLoadingConversation.value || codexBackend.pendingApprovals.value.isNotEmpty() ||
        codexBackend.queuedMessages.value.isNotEmpty() || codexBackend.startingLoginState.value ||
        codexBackend.login.value != null || codexBackend.goalBusy.value

private fun ChatViewModel.openCodeBusy() =
    openCodeBackend.conversations.value.any { it.isRunning } || openCodeBackend.isCurrentChatActivelyRunning.value ||
        openCodeBackend.isLoadingConversation.value || openCodeBackend.pendingPermissions.value.isNotEmpty() ||
        openCodeBackend.pendingForms.value.isNotEmpty() || openCodeBackend.queuedMessages.value.isNotEmpty() ||
        openCodeBackend.childInteractions.value.any { it.needsApproval || it.needsInput }

private fun ChatViewModel.sharedWork(app: Application): Boolean =
    AuthPreferences.isRemoteEndpoint() || isAuthBusy.value || isUploadingAttachment.value ||
        pendingAcpFirstSend.value != null || LocalAutomationScheduler.runningTaskId.value != null ||
        LocalCliJobs.hasActiveOperations() || LinuxEnvironmentManager.states.value.values.any { it.phase.busy } ||
        LocalTerminalManager.sessions.value.any { !it.isExited.value } ||
        RuntimeBindingInventory.hasActiveOpenCodePty() ||
        NativeTeamRuntime.get(app).sessions.value.any { !it.status.isTerminal && it.status != TeamSessionStatus.IDLE } ||
        DotGroupRuntime.get(app).hasActiveTurns ||
        BackgroundChatTurn.receipt.value?.phase in setOf(BackgroundTurnPhase.RETAINING, BackgroundTurnPhase.STOP_REQUESTED,
            BackgroundTurnPhase.NATIVE_RUNNING, BackgroundTurnPhase.NATIVE_WAITING)

private fun ChatViewModel.focusedNative(agent: AgentKind, runtimeId: String): Boolean {
    val chat = store.currentConversation.value
    if (chat == null) return Signal.focus.value?.let { it.agent == agent && it.runtimeId == runtimeId } == true
    if (chat.isCloud || backendRegistry.nativeAgentOf(chat) != agent) return false
    val nativeId = when (agent) {
        AgentKind.CODEX -> codexBackend.nativeRuntimeId(chat.id)
        AgentKind.OPENCODE -> openCodeBackend.nativeRuntimeId(chat.id)
        else -> null
    }
    return (nativeId ?: RuntimeEnvironments.current(getApplication()).id) == runtimeId
}

private fun Flow<*>.signal(): Flow<Unit> = map { Unit }

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
private fun ChatViewModel.superviseIdleAgents(app: Application) {
    val prefs = AppRuntimeStrategyPreferences.strategy(app)
    val sessions = NativeTeamRuntime.get(app).sessions
    val terminals = LocalTerminalManager.sessions.flatMapLatest { list ->
        if (list.isEmpty()) flowOf(false)
        else combine(list.map { it.isExited }) { exited -> exited.any { !it } }
    }
    val events = listOf<Flow<*>>(
        Signal.focus, Signal.window, Signal.revision, Signal.admission, Signal.startupWindowUntilMs, prefs,
        LocalServerManager.rustHostStatus, RustCodexRuntime.bindingRevision, LinuxEnvironmentManager.executorChanges,
        runtimeSelection.map { it.id }.distinctUntilChanged(), endpointChanges,
        store.currentConversation.map { it?.id }.distinctUntilChanged(),
        terminals, RuntimeBindingInventory.openCodePtyActive, RuntimeBindingInventory.activeAgentWork,
        RuntimeBindingInventory.pendingApprovalsActive, LocalAutomationScheduler.runningTaskId,
        sessions.map { all -> all.map { it.status } }.distinctUntilChanged(),
        DotGroupRuntime.get(app).activeTurnCount,
        BackgroundChatTurn.receipt, LocalCliJobs.busy, isAuthBusy, isUploadingAttachment, pendingAcpFirstSend,
        LinuxEnvironmentManager.states.map { all -> all.values.any { it.phase.busy } }.distinctUntilChanged(),
        codexBackend.conversations.map { chats -> chats.any { it.isRunning } }.distinctUntilChanged(),
        codexBackend.isCurrentChatActivelyRunning, codexBackend.isLoadingConversation,
        codexBackend.pendingApprovals, codexBackend.queuedMessages, codexBackend.login,
        codexBackend.startingLoginState, codexBackend.goalBusy,
        RustOpenCodeRuntime.bindingRevision,
        openCodeBackend.conversations.map { chats -> chats.any { it.isRunning } }.distinctUntilChanged(),
        openCodeBackend.isCurrentChatActivelyRunning, openCodeBackend.isLoadingConversation,
        openCodeBackend.pendingPermissions, openCodeBackend.pendingForms, openCodeBackend.queuedMessages,
        openCodeBackend.childInteractions.map { items -> items.any { it.needsApproval || it.needsInput } }.distinctUntilChanged(),
    )
    viewModelScope.launch {
        // One conflated event mailbox and one cancellable next deadline. Never cancel an in-flight
        // native stop halfway through acknowledgement; re-snapshot immediately after it returns.
        val mailbox = Channel<Unit>(Channel.CONFLATED)
        launch { events.map { it.signal() }.merge().collect { mailbox.trySend(Unit) } }
        val leases = AgentResidency<Instance>()
        while (isActive) {
            // A previously used external endpoint may outlive its chat. A positive native
            // exclusion is permanent for that generation; a read failure is never permission.
            // A known busy instance keeps its lease, but cannot use an idle slot or be stopped.
            val openCodeBusyAtAdmission = sharedWork(app) || openCodeBusy() || RuntimeBindingInventory.isEvictionProtected()
            val openCode = RustOpenCodeRuntime.activeConnections(app).filterNot {
                !openCodeBusyAtAdmission && RustOpenCodeRuntime.isPolicyProtected(it)
            }
            val now = SystemClock.elapsedRealtime()
            Signal.sampleMemoryOnEvent(app, now)
            val window = Signal.window.value
            val mode = prefs.value
            val guard = sharedWork(app)
            val revision = LinuxEnvironmentManager.executorChanges.value
            val profile = AgentPersistentStorage.activeProfile(app)
            val acp = acpBackend.runtimeIdleCandidates().associateBy { it.handle() }
            val candidates = buildList<AgentResidency.Candidate<Instance>> {
                for (binding in RustCodexRuntime.activeBindings(app)) {
                    if (binding.sharedServerUrl != null) continue
                    add(AgentResidency.Candidate(Instance.Codex(binding), focusedNative(AgentKind.CODEX, binding.runtime.id),
                        guard || codexBusy() || RuntimeBindingInventory.isEvictionProtected()))
                }
                for (connection in openCode) {
                    add(AgentResidency.Candidate(Instance.OpenCode(connection),
                        focusedNative(AgentKind.OPENCODE, connection.runtimeId),
                        openCodeBusyAtAdmission || guard || openCodeBusy() ||
                            RuntimeBindingInventory.isEvictionProtected()))
                }
                for ((key, item) in acp) {
                    add(AgentResidency.Candidate(key, store.currentConversation.value?.id == key.conversationId,
                        guard || !item.isIdle))
                }
            }
            val plan = leases.recheck(now, mode, window.backgroundSince, window.pressure, candidates, Signal.startupWindowUntilMs.value)
            fun stillValid() = isActive && mode == prefs.value && window == Signal.window.value &&
                revision == LinuxEnvironmentManager.executorChanges.value && profile == AgentPersistentStorage.activeProfile(app) &&
                !sharedWork(app)
            for (key in plan.due) {
                if (!stillValid()) break
                val released = try {
                    when (key) {
                        is Instance.Acp -> {
                            val candidate = acp[key]
                            candidate != null && (!window.foreground || store.currentConversation.value?.id != key.conversationId) &&
                                acpBackend.reclaimRuntimeIdle(candidate)
                        }
                        is Instance.OpenCode -> {
                            val target = key.connection
                            RustOpenCodeRuntime.stopPolicyIdle(target) {
                                stillValid() && !openCodeBusy() && !RuntimeBindingInventory.isEvictionProtected() &&
                                    (!window.foreground || !focusedNative(AgentKind.OPENCODE, target.runtimeId))
                            }.also { if (it) openCodeBackend.markInactiveIfIdle() }
                        }
                        is Instance.Codex -> {
                            val target = key.binding
                            val id = target.runtime.id
                            RustCodexRuntime.stopIdleGeneration(id, target.generation) {
                                stillValid() && !codexBusy() && (!window.foreground || !focusedNative(AgentKind.CODEX, id)) &&
                                    RustCodexRuntime.isActiveBinding(app, target)
                            }.also { if (it) codexBackend.markInactiveIfIdle() }
                        }
                    }
                } catch (cancelled: CancellationException) {
                    if (!isActive) throw cancelled
                    false
                } catch (failure: Exception) {
                    Log.w("AgentResidency", "Idle release deferred: ${failure.javaClass.simpleName}")
                    false
                }
                if (!released) leases.deferred(key, SystemClock.elapsedRealtime())
            }
            if (plan.due.isNotEmpty()) {
                kotlinx.coroutines.yield()
                continue
            }
            val next = plan.nextAtMs
            if (next == null) mailbox.receive()
            else withTimeoutOrNull((next - SystemClock.elapsedRealtime()).coerceAtLeast(1L)) { mailbox.receive() }
        }
    }
}
