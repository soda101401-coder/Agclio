package com.agclio.ui.chat

import com.agclio.data.agent.extensions.SharedMcpManager
import com.agclio.data.agent.extensions.syncPhoneAutomation
import com.agclio.data.automation.AutomationControl
import com.agclio.data.local.RuntimeBridgeHooks
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.remote.AndroidLocalBridgeServer
import com.agclio.domain.model.AgentKind
import android.app.Application
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private const val PHONE_SYNC_ATTEMPTS = 6

/**
 * Codex uses Rust dynamic tools. Reconcile the shared preset for the other local agents.
 * It runs after share-toggle, agent-selection and backend-ready changes, retrying transient
 * backend startup failures instead of silently leaving one model behind.
 */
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
    viewModelScope.launch {
        merge(
            AutomationControl.accessibilityRunning.map { Unit },
            enabledAgents.map { Unit },
            dshBackend.connected.map { Unit },
            openCodeBackend.state.map { Unit },
            agyBackend.systemConnectionState.map { Unit },
            claudeAccount.state.map { Unit },
        ).conflate().collect {
            reconcilePhoneAutomation(app)
        }
    }
}

private suspend fun ChatViewModel.reconcilePhoneAutomation(app: Application) {
    val manager = SharedMcpManager(
        app,
        mcpManager,
        claudeConfig,
        codexBackend,
        openCodeBackend,
        AgentKind.entries.toSet(),
        dshBackend,
    )
    if (!AutomationControl.accessibilityRunning.value) {
        repeat(PHONE_SYNC_ATTEMPTS) { attempt ->
            val done = try {
                manager.syncPhoneAutomation(false, null, AgentKind.entries.toSet())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
            if (done) return
            if (AutomationControl.accessibilityRunning.value) return
            delay(1_000L * (attempt + 1))
        }
        return
    }
    if (AuthPreferences.isRemoteEndpoint() || AuthPreferences.currentRemoteMode) return
    val bridge = AndroidLocalBridgeServer.instance
    bridge.start(app)
    val preset = withTimeoutOrNull(3_000L) {
        while (bridge.listeningPort() == null) delay(50)
        bridge.androidAutomationPreset()
    } ?: return
    repeat(PHONE_SYNC_ATTEMPTS) { attempt ->
        val done = try {
            manager.syncPhoneAutomation(true, preset, enabledAgents.value)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
        if (done) return
        if (!AutomationControl.accessibilityRunning.value) return
        delay(1_000L * (attempt + 1))
    }
}
