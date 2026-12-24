package ai.antigem.ui.chat

import ai.antigem.data.agent.acp.AcpPreferences
import ai.antigem.data.agent.team.NativeTeamRuntime
import ai.antigem.data.agent.team.TeamSessionStatus
import ai.antigem.data.local.LinuxEnvironmentManager
import ai.antigem.data.local.LocalAgentLifecycleSignal as Signal
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.AgentKind
import android.app.Application
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

private data class Selection(
    val displayed: AgentKind?,
    val conversation: String?,
    val runtimeId: String,
    val remote: Boolean,
    val executorRevision: Long,
)

/** The VM owns the real chat, so background workers starting Application never warm an arbitrary CLI. */
internal fun ChatViewModel.observeAgentResidency() {
    val app = getApplication<Application>()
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

    // Report actual UI-bound operations; no strategy, lease or stop decision in the ViewModel.
    viewModelScope.launch {
        val team=NativeTeamRuntime.get(app)
        try {
            val codexLogin=combine(codexBackend.startingLoginState,codexBackend.login){starting,login->starting||login!=null}
            val currentUiWork=combine(isAuthBusy,isUploadingAttachment,pendingAcpFirstSend,codexLogin){auth,upload,acp,login->auth||upload||acp!=null||login}
            combine(currentUiWork,team.sessions,team.dotGroup.activeTurnCount){active,sessions,turns->
                active||sessions.any{!it.status.isTerminal&&it.status!=TeamSessionStatus.IDLE}||turns>0
            }.distinctUntilChanged().collect(Signal::publishUiOperation)
        } finally { Signal.publishUiOperation(false) }
    }
}
