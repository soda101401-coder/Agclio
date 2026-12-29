package com.agclio.ui.chat

import com.agclio.data.agent.extensions.SharedMcpManager
import com.agclio.data.agent.extensions.syncPhoneAutomation
import com.agclio.data.automation.AutomationControl
import com.agclio.data.local.RuntimeBridgeHooks
import com.agclio.data.local.AgentPersistentStorage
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

/** Host focus and legacy compatibility only; native phone calls use the Rust owner broker. */
internal fun ChatViewModel.installPhoneAutomationSync() {
    val app = getApplication<Application>()
    AutomationControl.initialize(app)
    // Runtime/turn/generation ownership is established on the authenticated Rust
    // tool socket. The focused conversation is a host intent, not a turn projection.
    val focus: (RuntimeBridgeHooks.PhoneFocusScope) -> Boolean = { owner ->
        store.currentConversation.value?.let {
            val provider = if (it.acpProvider != null) "acp" else it.agent.name.lowercase()
            !it.readOnly && !it.isCloud && (it.acpProvider != null || it.agent in enabledAgents.value) &&
                ((it.id == owner.thread && provider == owner.provider) ||
                    teamRuntime.ownsPhoneChild(provider, it.id, owner))
        } == true
    }
    RuntimeBridgeHooks.phoneFocus = focus
    viewModelScope.coroutineContext[kotlinx.coroutines.Job]?.invokeOnCompletion {
        if (RuntimeBridgeHooks.phoneFocus === focus) RuntimeBridgeHooks.phoneFocus = null
    }
    val bridge = AndroidLocalBridgeServer.instance
    val prefs = AuthPreferences.getInstance(app)
    viewModelScope.launch {
        merge(
            AutomationControl.accessibilityRunning.map { Unit },
            enabledAgents.map { Unit },
            dshBackend.connected.map { Unit },
            openCodeBackend.state.map { Unit },
            agyBackend.systemConnectionState.map { it.status }.distinctUntilChanged().map { Unit },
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
    val enabled = AutomationControl.accessibilityRunning.value
    // Binding publishes the actual port. No fixed retries or wait-for-port polling.
    val preset = if (enabled) {
        bridge.start(app)
        bridge.androidAutomationPreset() ?: return
    } else null
    val manager = SharedMcpManager(
        app, mcpManager, claudeConfig, codexBackend, openCodeBackend,
        AgentKind.entries.toSet(), dshBackend,
    )
    try {
        manager.syncPhoneAutomation(enabled, preset, enabledAgents.value)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // A real owner, backend readiness or listener event can refresh the fallback.
        // Never replay a possibly completed native write on a timer.
    }
}
