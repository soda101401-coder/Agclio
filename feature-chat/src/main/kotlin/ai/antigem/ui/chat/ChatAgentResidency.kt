package ai.antigem.ui.chat

import ai.antigem.data.agent.team.NativeTeamRuntime
import ai.antigem.data.agent.team.TeamSessionStatus
import ai.antigem.data.local.LocalAgentLifecycleSignal as Signal
import android.app.Application
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/** Report actual UI-bound operations; no focus-driven residency, strategy, lease or stop decision in the ViewModel. */
internal fun ChatViewModel.observeAgentResidency() {
    val app = getApplication<Application>()
    viewModelScope.launch {
        val team=NativeTeamRuntime.get(app)
        try {
            val codexLogin=combine(codexBackend.startingLoginState,codexBackend.login){starting,login->starting||login!=null}
            val currentUiWork=combine(isAuthBusy,isUploadingAttachment,codexLogin){auth,upload,login->auth||upload||login}
            combine(currentUiWork,team.sessions,team.dotGroup.activeTurnCount){active,sessions,turns->
                active||sessions.any{!it.status.isTerminal&&it.status!=TeamSessionStatus.IDLE}||turns>0
            }.distinctUntilChanged().collect(Signal::publishUiOperation)
        } finally { Signal.publishUiOperation(false) }
    }
}
