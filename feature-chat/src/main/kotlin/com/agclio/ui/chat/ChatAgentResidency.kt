package com.agclio.ui.chat

import com.agclio.data.agent.team.NativeTeamRuntime
import com.agclio.data.agent.team.TeamSessionStatus
import com.agclio.data.local.LinuxEnvironmentManager
import com.agclio.data.local.LocalAgentLifecycleSignal as Signal
import com.agclio.data.local.LocalProviderWakeCoordinator
import com.agclio.data.local.LocalServerManager
import com.agclio.data.local.LocalServerStatus
import com.agclio.data.local.ProviderFocusLeaseStore
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.session.RustBridgeControlStore
import com.agclio.domain.model.AgentKind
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
    if (conv?.readOnly == true || conv?.isCloud == true || conv?.acpProvider != null) return
    val agent = conv?.agent ?: newChatAgent.value
    if (agent == AgentKind.CLAUDE) return
    if (agent == AgentKind.DSH && dshRemoteBaseUrl.value.isNotBlank()) return
    if (hasChosenAgents.value && agent !in enabledAgents.value) return
    val runtimeId = conv?.let(::workspaceRuntimeId) ?: RuntimeEnvironments.current(app).id
    val wire = ProviderFocusLeaseStore.providerWireId(agent)
    val profile = rustSessionHub.chatStorageProfile()
    val conversationId = conv?.id
    // A queued/retried UI wake belongs only to the visible local conversation.
    // The provider-wide single-flight still permits real work in its original owner.
    fun stillFocused(): Boolean {
        if (AuthPreferences.isRemoteEndpoint() || !Signal.isFocused(agent, runtimeId)) return false
        val current = store.currentConversation.value
        return current?.id == conversationId && (current?.agent ?: newChatAgent.value) == agent &&
            (current?.let(::workspaceRuntimeId) ?: RuntimeEnvironments.current(app).id) == runtimeId &&
            rustSessionHub.chatStorageProfile() == profile &&
            Signal.focus.value?.let { it.profile == profile && it.conversation == conversationId } == true &&
            current?.readOnly != true && current?.isCloud != true && current?.acpProvider == null &&
            (agent != AgentKind.DSH || dshRemoteBaseUrl.value.isBlank()) &&
            (!hasChosenAgents.value || agent in enabledAgents.value)
    }
    if (!stillFocused()) return
    ProviderFocusLeaseStore.acquire(CHAT_FOCUS_LEASE_TOKEN, wire, runtimeId, reason)
    if (onlyIfSleeping && RustBridgeControlStore.runtimeSlots.value[wire]?.isWarm == true) return
    runCatching {
        LocalProviderWakeCoordinator.ensureReady(
            context = app,
            provider = wire,
            profile = profile,
            runtimeId = runtimeId,
            cwd = conv?.let { it.workingDirectory ?: it.workspaceUri?.removePrefix("file://") }
                ?.takeIf(String::isNotBlank),
            stillValid = ::stillFocused,
        )
    }
}
