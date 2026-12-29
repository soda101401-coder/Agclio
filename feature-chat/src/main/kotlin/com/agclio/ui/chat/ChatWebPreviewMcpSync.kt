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
import kotlinx.coroutines.delay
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
        var dshKey: Pair<SharedMcpReadOwner, Int?>? = null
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
            if (AuthPreferences.isRemoteEndpoint() || AuthPreferences.currentRemoteMode ||
                !RustPublicServices.hasActiveCapability("shared-mcp-credentials-v1")) {
                browserKey = null
                dshKey = null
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
            val port = bridge.listeningPort()
            if (port == null) bridge.start(app)

            val nextBrowser = port?.let { Triple(owner, ready, it) }
            if (nextBrowser != browserKey) {
                browserKey = nextBrowser
                if (nextBrowser != null) reconcileOnEvent {
                    if (!manager.syncWebPreviewMcp(app, ready)) {
                        android.util.Log.w("WebPreviewMcp", "Built-in browser MCP registration not confirmed for one or more targets")
                    }
                }
            }

            // DSH's attached worker is not a disk MCP target; retain its native path.
            val nextDsh = owner.takeIf { AgentKind.DSH in enabled && dshBackend.connected.value }
            val dshAttachment = nextDsh?.let { it to port }
            if (dshAttachment != dshKey) {
                dshKey = dshAttachment
                if (nextDsh != null && port != null) reconcileOnEvent { dshBackend.ensureWebPreviewMcpAttached() }
            }
        }
    }
    // Keep the older novel/video path intact until its already-installed records
    // have a proven migration identity. It no longer controls browser retries.
    viewModelScope.launch {
        merge(
            enabledAgents.map { Unit },
            dshBackend.connected.map { Unit },
            openCodeBackend.state.map { Unit },
            agyBackend.systemConnectionState.map { Unit },
            claudeAccount.state.map { Unit },
        ).conflate().collect {
            for (attempt in 0 until 6) {
                if (AuthPreferences.isRemoteEndpoint() || AuthPreferences.currentRemoteMode) break
                val targets = enabledAgents.value
                val manager = SharedMcpManager(app, mcpManager, claudeConfig, codexBackend, openCodeBackend, targets, dshBackend)
                var attached = true
                if (AgentKind.DSH in targets && dshBackend.connected.value) {
                    attached = false
                    reconcileOnEvent {
                        val novel = dshBackend.ensureNovelMemoryMcpAttached().isSuccess
                        val video = dshBackend.ensureVideoMcpAttached().isSuccess
                        attached = novel && video
                    }
                }
                var shared = false
                reconcileOnEvent {
                    val novel = manager.syncNovelMemoryMcp(app, targets)
                    val video = manager.syncVideoMcp(app, targets)
                    shared = novel && video
                }
                if (attached && shared) break
                delay(1_000L * (attempt + 1))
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
