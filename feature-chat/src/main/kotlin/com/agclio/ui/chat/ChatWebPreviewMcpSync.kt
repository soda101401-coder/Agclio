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
    viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
        var browserKey: Pair<Triple<SharedMcpReadOwner, Set<AgentKind>, Int>, List<BrowserLiveCatalogRow>>? = null
        var workflowKey: Triple<SharedMcpReadOwner, Set<AgentKind>, String?>? = null
        var dshWorkflowKey: Pair<SharedMcpReadOwner, String?>? = null
        var dshBrowserKey: Pair<SharedMcpReadOwner, Int>? = null
        merge(
            enabledAgents.map { Unit },
            dshBackend.connected.map { Unit },
            openCodeBackend.state.map { it == OpenCodeState.READY }.distinctUntilChanged().map { Unit },
            agyBackend.systemConnectionState.map { it.canSend }.distinctUntilChanged().map { Unit },
            claudeAccount.state.map { it == ClaudeStatus.READY }.distinctUntilChanged().map { Unit },
            LocalServerManager.agyHubPreviewStatus.map { listOf(it.phase,it.hostGeneration,it.generation,it.accountRevision) }
                .distinctUntilChanged().map { Unit },
            mcpManager.mcpServers.map { rows ->
                rows.map { row -> listOf(row.name, row.status, row.isEnabled, row.tools.size) }
            }.distinctUntilChanged().map { Unit },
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
            val baseOwner = manager.readOwner().copy(enabledAgents = emptySet())
            val agyEpoch = LocalServerManager.agyHubPreviewStatus.value.let { Triple(it.hostGeneration,it.generation,it.accountRevision) }
            val owner = if (AgentKind.AGY in ready) baseOwner.copy(scope = baseOwner.scope + "\u0000" + agyEpoch) else baseOwner
            // Video and novel live on the Rust listener. Its identity changes even
            // when Android's independent preview server keeps the same port.
            val host = LocalServerManager.rustHostConnection()
            val shared = RustPublicServices.hasActiveCapability("shared-mcp-credentials-v1")
            val workflowTargets = ready + enabled.filter { it == AgentKind.OPENCODE }
            val nextWorkflow = if (shared) Triple(owner.copy(enabledAgents = ready), workflowTargets, host.generation) else null
            if (nextWorkflow != workflowKey) {
                workflowKey = null
                if (nextWorkflow != null) {
                    val video = reconcileOnEvent { manager.syncVideoMcp(app, workflowTargets) }
                    val novel = reconcileOnEvent { manager.syncNovelMemoryMcp(app, workflowTargets) }
                    if (video && novel) workflowKey = nextWorkflow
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
                dshWorkflowKey = null
                if (nextDshWorkflow != null) {
                    val video = reconcileOnEvent { dshBackend.ensureVideoMcpAttached().getOrThrow(); true }
                    val novel = reconcileOnEvent { dshBackend.ensureNovelMemoryMcpAttached().getOrThrow(); true }
                    if (video && novel) dshWorkflowKey = nextDshWorkflow
                }
            }

            val port = bridge.listeningPort()
            if (port == null && shared) reconcileOnEvent { bridge.start(app); true }
            val nextBrowser = port?.takeIf { shared }?.let { value ->
                val liveRows = if (AgentKind.AGY in ready) {
                    val url = "http://127.0.0.1:$value/web-preview"
                    mcpManager.mcpServers.value.filter { it.spec?.serverUrl == url }
                        .map { BrowserLiveCatalogRow(it.name, it.status, it.isEnabled, it.tools.size) }
                        .sortedBy { it.name }
                } else emptyList()
                // A native catalog loss or renewed publication must invalidate the old success,
                // even when the listener port, runtime, and Hub generation have not changed.
                Triple(owner, ready, value) to liveRows
            }
            if (nextBrowser != browserKey) {
                browserKey = null
                if (nextBrowser != null && reconcileOnEvent { manager.syncWebPreviewMcp(app, ready) }) browserKey = nextBrowser
            }
            val nextDshBrowser = port?.let { value -> dsh?.let { it to value } }
            if (nextDshBrowser != dshBrowserKey) {
                dshBrowserKey = null
                if (nextDshBrowser != null && reconcileOnEvent { dshBackend.ensureWebPreviewMcpAttached().getOrThrow(); true }) dshBrowserKey = nextDshBrowser
            }
        }
    }

}

private data class BrowserLiveCatalogRow(val name: String, val status: String, val enabled: Boolean, val toolCount: Int)

private suspend fun reconcileOnEvent(block: suspend () -> Boolean): Boolean {
    return try {
        block().also { if (!it) android.util.Log.w("BuiltInMcp", "Native registration not confirmed") }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // No successful-key cache for failed registration: retry on the next real event.
        android.util.Log.w("BuiltInMcp", "Native registration failed")
        false
    }
}
