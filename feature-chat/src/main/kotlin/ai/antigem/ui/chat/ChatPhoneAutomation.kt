package ai.antigem.ui.chat

import ai.antigem.data.agent.extensions.SharedMcpManager
import ai.antigem.data.agent.extensions.syncPhoneAutomation
import ai.antigem.data.automation.AutomationControl
import ai.antigem.data.local.RuntimeBridgeHooks
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.AndroidLocalBridgeServer
import ai.antigem.domain.model.AgentKind
import android.app.Application
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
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
    val owner: suspend (String, String, String, Long) -> (() -> Boolean)? = { thread, runtime, turn, generation ->
        // The runtime service can own the CLI without a Kotlin binding in this process.
        val snapshot = codexBackend.rustBackend.observeFocusedSnapshot(thread).first()
        val native = (snapshot?.nativeExt as? JsonObject)?.get("codexOwner") as? JsonObject
        if ((native?.get("generation") as? JsonPrimitive)?.longOrNull != generation ||
            (native?.get("runtimeId") as? JsonPrimitive)?.content != runtime) null
        else {
            val verify = {
                val run = codexBackend.runState.value
                store.currentConversation.value?.let {
                    it.id == thread && it.agent == AgentKind.CODEX && !it.readOnly && !it.isCloud &&
                        it.acpProvider == null && codexBackend.nativeRuntimeId(thread) == runtime &&
                        run.conversationId == thread && run.turnId == turn && !run.isCanceling && !run.terminalConfirmed
                } == true
            }
            verify
        }
    }
    RuntimeBridgeHooks.phoneOwner = owner
    viewModelScope.coroutineContext[kotlinx.coroutines.Job]?.invokeOnCompletion {
        if (RuntimeBridgeHooks.phoneOwner === owner) RuntimeBridgeHooks.phoneOwner = null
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
