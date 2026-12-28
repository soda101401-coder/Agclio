package com.agclio.ui.chat

import android.app.Application
import androidx.lifecycle.viewModelScope
import com.agclio.data.agent.extensions.SharedMcpManager
import com.agclio.data.agent.extensions.syncNovelMemoryMcp
import com.agclio.data.agent.extensions.syncVideoMcp
import com.agclio.data.agent.extensions.syncWebPreviewMcp
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.remote.AndroidLocalBridgeServer
import com.agclio.domain.model.AgentKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch

private const val WEB_PREVIEW_SYNC_ATTEMPTS = 6

/**
 * Automatically reconciles Agclio's built-in `/web-preview` controllable browser MCP across
 * all enabled local agents (DSH, Claude, OpenCode, AGY, and generic ACP; Codex manages its
 * own local attachment during thread creation). Always enabled locally with zero manual toggle.
 */
internal fun ChatViewModel.installWebPreviewMcpSync() {
    val app = getApplication<Application>()
    viewModelScope.launch {
        merge(
            enabledAgents.map { Unit },
            dshBackend.connected.map { Unit },
            openCodeBackend.state.map { Unit },
            agyBackend.systemConnectionState.map { Unit },
            claudeAccount.state.map { Unit },
        ).conflate().collect {
            reconcileWebPreviewMcp(app)
        }
    }
}

private suspend fun ChatViewModel.reconcileWebPreviewMcp(app: Application) {
    if (AuthPreferences.isRemoteEndpoint() || AuthPreferences.currentRemoteMode) return
    val bridge = AndroidLocalBridgeServer.instance
    bridge.start(app)

    repeat(WEB_PREVIEW_SYNC_ATTEMPTS) { attempt ->
        if (AuthPreferences.isRemoteEndpoint() || AuthPreferences.currentRemoteMode) return
        val targets = enabledAgents.value
        val manager = SharedMcpManager(
            app,
            mcpManager,
            claudeConfig,
            codexBackend,
            openCodeBackend,
            targets,
            dshBackend,
        )
        val dshOk = if (AgentKind.DSH in targets && dshBackend.connected.value) {
            try {
                val previewOk = dshBackend.ensureWebPreviewMcpAttached().isSuccess
                val novelOk = dshBackend.ensureNovelMemoryMcpAttached().isSuccess
                val videoOk = dshBackend.ensureVideoMcpAttached().isSuccess
                previewOk && novelOk && videoOk
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
        } else {
            true
        }

        val sharedOk = try {
            val previewOk = manager.syncWebPreviewMcp(app, targets)
            val novelOk = manager.syncNovelMemoryMcp(app, targets)
            val videoOk = manager.syncVideoMcp(app, targets)
            previewOk && novelOk && videoOk
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }

        if (dshOk && sharedOk) return
        delay(1_000L * (attempt + 1))
    }
}
