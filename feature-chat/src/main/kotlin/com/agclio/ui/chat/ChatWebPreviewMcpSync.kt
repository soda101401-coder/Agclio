package com.agclio.ui.chat

import android.app.Application
import androidx.lifecycle.viewModelScope
import com.agclio.data.agent.claude.ClaudeStatus
import com.agclio.data.agent.extensions.SharedMcpManager
import com.agclio.data.agent.extensions.SharedMcpReadOwner
import com.agclio.data.agent.extensions.syncNovelMemoryMcp
import com.agclio.data.agent.extensions.syncVideoMcp
import com.agclio.data.agent.extensions.syncWebPreviewMcp
import com.agclio.data.agent.opencode.OpenCodeState
import com.agclio.data.local.LocalServerManager
import com.agclio.data.local.RustPublicServices
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.remote.AndroidLocalBridgeServer
import com.agclio.domain.model.AgentKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch

/** Reconcile only on real local owner, listener and provider readiness events. */
internal fun ChatViewModel.installWebPreviewMcpSync() {
    val app = getApplication<Application>()
    val bridge = AndroidLocalBridgeServer.instance
    viewModelScope.launch {
        var browserKey: Triple<SharedMcpReadOwner, Set<AgentKind>, Int>? = null
        var workflowKey: Triple<SharedMcpReadOwner, Set<AgentKind>, String?>? = null
        var dshWorkflowKey: Pair<SharedMcpReadOwner, String?>? = null
        var dshBrowserKey: Pair<SharedMcpReadOwner, Int>? = null
        merge(
            enabledAgents.map { Unit },
            dshBackend.connected.map { Unit },
            openCodeBackend.state.map { it == OpenCodeState.READY }.distinctUntilChanged().map { Unit },
            agyBackend.systemConnectionState.map { it.canSend }.distinctUntilChanged().map { Unit },
            claudeAccount.state.map { it == ClaudeStatus.READY }.distinctUntilChanged().map { Unit },
            runtimeSelection.map { Unit },
            endpointChanges.map { Unit },
            localHistoryOwner.map { Unit },
            LocalServerManager.rustHostStatus.map { Unit },
            bridge.listeningPortState.map { Unit },
        ).conflate().collect {
            if (AuthPreferences.isRemoteEndpoint() || AuthPreferences.currentRemoteMode) {
                browserKey = null
                workflowKey = null
                dshWorkflowKey = null
                dshBrowserKey = null
                return@collect
            }
            val enabled = enabledAgents.value
            val ready = buildSet {
                if (AgentKind.CLAUDE in enabled && claudeAccount.state.value == ClaudeStatus.READY) add(AgentKind.CLAUDE)
                if (AgentKind.OPENCODE in enabled && openCodeBackend.state.value == OpenCodeState.READY) add(AgentKind.OPENCODE)
                if (AgentKind.AGY in enabled && agyBackend.systemConnectionState.value.canSend) add(AgentKind.AGY)
            }
            val manager = SharedMcpManager(app, mcpManager, claudeConfig, codexBackend,
                openCodeBackend, enabled, dshBackend)
            val owner = manager.readOwner().copy(enabledAgents = emptySet())
            // Video and novel live on the Rust listener. Its identity changes even
            // when Android's independent preview server keeps the same port.
            val host = LocalServerManager.rustHostConnection()
            val shared = RustPublicServices.hasActiveCapability("shared-mcp-credentials-v1")
            val workflowTargets = ready + enabled.filter { it == AgentKind.OPENCODE }
            val nextWorkflow = if (shared) Triple(owner.copy(enabledAgents = ready), workflowTargets, host.generation) else null
            if (nextWorkflow != workflowKey) {
                workflowKey = nextWorkflow
                if (nextWorkflow != null) {
                    reconcileOnEvent {
                        if (!manager.syncVideoMcp(app, workflowTargets))
                            android.util.Log.w("WorkflowMcp", "Video MCP registration not confirmed")
                    }
                    reconcileOnEvent {
                        if (!manager.syncNovelMemoryMcp(app, workflowTargets))
                            android.util.Log.w("WorkflowMcp", "Novel Memory MCP registration not confirmed")
                    }
                }
            }

            // DSH uses its attached worker. Codex receives its transport on
            // native thread launch, including first send before any UI event.
            val dsh = owner.takeIf { AgentKind.DSH in enabled && dshBackend.connected.value }
            val nextDshWorkflow = dsh?.takeIf {
                RustPublicServices.hasActiveCapability("video-studio-v1") ||
                    RustPublicServices.hasActiveCapability("novel-memory-v1")
            }?.let { it to host.generation }
            if (nextDshWorkflow != dshWorkflowKey) {
                dshWorkflowKey = nextDshWorkflow
                if (nextDshWorkflow != null) {
                    reconcileOnEvent { dshBackend.ensureVideoMcpAttached().getOrThrow() }
                    reconcileOnEvent { dshBackend.ensureNovelMemoryMcpAttached().getOrThrow() }
                }
            }

            val port = bridge.listeningPort()
            if (port == null && shared) reconcileOnEvent { bridge.start(app) }
            val nextBrowser = port?.takeIf { shared }?.let { Triple(owner, ready, it) }
            if (nextBrowser != browserKey) {
                browserKey = nextBrowser
                if (nextBrowser != null) reconcileOnEvent {
                    if (!manager.syncWebPreviewMcp(app, ready)) {
                        android.util.Log.w("WebPreviewMcp", "Built-in browser MCP registration not confirmed for one or more targets")
                    }
                }
            }
            val nextDshBrowser = port?.let { value -> dsh?.let { it to value } }
            if (nextDshBrowser != dshBrowserKey) {
                dshBrowserKey = nextDshBrowser
                if (nextDshBrowser != null) reconcileOnEvent { dshBackend.ensureWebPreviewMcpAttached() }
            }
        }
    }

}

private suspend fun reconcileOnEvent(block: suspend () -> Unit) {
    try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // One failed definition never replays other native writes. A new owner,
        // endpoint or readiness event can request its next real observation.
    }
}
