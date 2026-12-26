package ai.antigem.ui.chat

import ai.antigem.data.agent.team.NativeTeamRuntime
import ai.antigem.data.agent.team.TeamSessionStatus
import ai.antigem.data.local.LinuxEnvironmentManager
import ai.antigem.data.local.LocalAgentLifecycleSignal as Signal
import ai.antigem.data.local.LocalProviderWakeCoordinator
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.LocalServerStatus
import ai.antigem.data.local.ProviderFocusLeaseStore
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.session.RustBridgeControlStore
import ai.antigem.domain.model.AgentKind
import android.app.Application
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

private const val CHAT_FOCUS_LEASE_TOKEN = "chat-focus"

/**
 * Publishes UI-bound operations and active chat focus/lease to [LocalAgentLifecycleSignal]
 * and [ProviderFocusLeaseStore], and provides a unified non-blocking wake entry for
 * model switches and typing in a sleeping CLI's composer.
 */
internal fun ChatViewModel.observeAgentResidency() {
    val app = getApplication<Application>()
    viewModelScope.launch {
        val team = NativeTeamRuntime.get(app)
        try {
            val codexLogin = combine(codexBackend.startingLoginState, codexBackend.login) { starting, login ->
                starting || login != null
            }
            val currentUiWork = combine(isAuthBusy, isUploadingAttachment, codexLogin) { auth, upload, login ->
                auth || upload || login
            }
            combine(currentUiWork, team.sessions, team.dotGroup.activeTurnCount) { active, sessions, turns ->
                active || sessions.any { !it.status.isTerminal && it.status != TeamSessionStatus.IDLE } || turns > 0
            }.distinctUntilChanged().collect(Signal::publishUiOperation)
        } finally {
            Signal.publishUiOperation(false)
        }
    }
    viewModelScope.launch {
        try {
            combine(
                store.currentConversation,
                newChatAgent,
                dshRemoteBaseUrl,
                LinuxEnvironmentManager.states,
            ) { conv, fallbackAgent, dshRemote, _ ->
                val agent = conv?.agent ?: fallbackAgent
                val runtimeId = conv?.let(::workspaceRuntimeId) ?: RuntimeEnvironments.current(app).id
                val isRemote = AuthPreferences.isRemoteEndpoint() ||
                    conv?.isCloud == true ||
                    (agent == AgentKind.DSH && dshRemote.isNotBlank())
                val leaseProvider = when {
                    conv?.paseo == true -> "paseo"
                    conv?.acpProvider != null -> "acp"
                    else -> ProviderFocusLeaseStore.providerWireId(agent)
                }
                ChatFocusSnapshot(agent, runtimeId, conv?.id, isRemote, leaseProvider)
            }.distinctUntilChanged().collect { snap ->
                val previousAgent = Signal.focus.value?.agent
                Signal.select(app, snap.agent, snap.runtimeId, snap.conversationId, snap.isRemote)
                if (!snap.isRemote) {
                    ProviderFocusLeaseStore.acquire(
                        token = CHAT_FOCUS_LEASE_TOKEN,
                        provider = snap.leaseProvider,
                        runtimeId = snap.runtimeId,
                        reason = "chat",
                    )
                    if (previousAgent != null && previousAgent != snap.agent) {
                        Signal.commitModelSelection()
                        viewModelScope.launch {
                            wakeActiveProviderForIntent(reason = "agentSwitch", onlyIfSleeping = true)
                        }
                    }
                } else {
                    ProviderFocusLeaseStore.release(CHAT_FOCUS_LEASE_TOKEN)
                }
            }
        } finally {
            ProviderFocusLeaseStore.release(CHAT_FOCUS_LEASE_TOKEN)
        }
    }
}

private data class ChatFocusSnapshot(
    val agent: AgentKind,
    val runtimeId: String,
    val conversationId: String?,
    val isRemote: Boolean,
    val leaseProvider: String,
)

/**
 * Non-blocking on-demand wake for explicit user intent (model switch or typing in a
 * sleeping CLI's composer). No-op when the target CLI is already warm or remote.
 */
internal suspend fun ChatViewModel.wakeActiveProviderForIntent(
    reason: String,
    onlyIfSleeping: Boolean = true,
) {
    val app = getApplication<Application>()
    if (AuthPreferences.isRemoteEndpoint()) return
    if (LocalServerManager.rustHostStatus.value !is LocalServerStatus.Running) return
    val conv = store.currentConversation.value
    if (conv?.readOnly == true || conv?.isCloud == true || conv?.paseo == true || conv?.acpProvider != null) return
    val agent = conv?.agent ?: newChatAgent.value
    if (agent == AgentKind.CLAUDE) return
    if (agent == AgentKind.DSH && dshRemoteBaseUrl.value.isNotBlank()) return
    if (hasChosenAgents.value && agent !in enabledAgents.value) return
    val runtimeId = conv?.let(::workspaceRuntimeId) ?: RuntimeEnvironments.current(app).id
    val wire = ProviderFocusLeaseStore.providerWireId(agent)
    ProviderFocusLeaseStore.acquire(CHAT_FOCUS_LEASE_TOKEN, wire, runtimeId, reason)
    if (onlyIfSleeping && RustBridgeControlStore.runtimeSlots.value[wire]?.isWarm == true) return
    runCatching {
        LocalProviderWakeCoordinator.ensureReady(
            context = app,
            provider = wire,
            profile = rustSessionHub.chatStorageProfile(),
            runtimeId = runtimeId,
            cwd = conv?.let { it.workingDirectory ?: it.workspaceUri?.removePrefix("file://") }
                ?.takeIf(String::isNotBlank),
        )
    }
}
