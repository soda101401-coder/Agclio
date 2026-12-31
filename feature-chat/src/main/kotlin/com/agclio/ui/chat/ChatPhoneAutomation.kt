package com.agclio.ui.chat

import com.agclio.data.agent.extensions.SharedMcpManager
import com.agclio.data.agent.extensions.syncPhoneAutomation
import com.agclio.data.automation.AutomationControl
import com.agclio.data.local.AgentPersistentStorage
import com.agclio.data.local.LocalServerManager
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.remote.AndroidLocalBridgeServer
import com.agclio.domain.model.AgentKind
import android.app.Application
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch

/** Legacy compatibility only; native phone calls use the Rust owner broker. */
internal fun ChatViewModel.installPhoneAutomationSync() {
    val app = getApplication<Application>()
    AutomationControl.initialize(app)
    val bridge = AndroidLocalBridgeServer.instance
    val prefs = AuthPreferences.getInstance(app)
    viewModelScope.launch {
        merge(
            enabledAgents.map { Unit },
            dshBackend.connected.map { Unit },
            openCodeBackend.state.map { Unit },
            agyBackend.systemConnectionState.map { it.status }.distinctUntilChanged().map { Unit },
            LocalServerManager.agyHubPreviewStatus.map { listOf(it.phase, it.hostGeneration, it.generation, it.accountRevision) }
                .distinctUntilChanged().map { Unit },
            claudeAccount.state.map { Unit },
            bridge.listeningPortState.map { Unit },
            AgentPersistentStorage.observeActiveProfile(app).map { Unit },
            RuntimeEnvironments.observeCurrent(app).map { it.id }.distinctUntilChanged().map { Unit },
            prefs.observeRemoteMode().map { Unit },
            prefs.observeBridgeEndpoints().map { Unit },
        ).conflate().collect {
            reconcileLegacyPhoneAutomation(app, bridge)
        }
    }
}

private suspend fun ChatViewModel.reconcileLegacyPhoneAutomation(app: Application, bridge: AndroidLocalBridgeServer) {
    if (AuthPreferences.isRemoteEndpoint() || AuthPreferences.currentRemoteMode) return
    // Registration remains valid across accessibility/lock changes; the
    // actual tool call checks Android readiness. Listener identity alone
    // selects the address, never an optimistic fixed port.
    bridge.start(app)
    val preset = bridge.androidAutomationPreset() ?: return
    val manager = SharedMcpManager(
        app, mcpManager, claudeConfig, codexBackend, openCodeBackend,
        AgentKind.entries.toSet(), dshBackend,
    )
    try {
        if (!manager.syncPhoneAutomation(true, preset, enabledAgents.value)) {
            android.util.Log.w("PhoneMcp", "Native phone tool registration not confirmed")
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // A real owner, backend readiness or listener event can refresh the fallback.
        // Never replay a possibly completed native write on a timer.
    }
}
