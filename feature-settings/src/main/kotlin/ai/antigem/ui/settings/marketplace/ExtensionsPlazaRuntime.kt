package ai.antigem.ui.settings.marketplace

import ai.antigem.core.resources.R
import ai.antigem.data.agent.claude.ClaudeConfigManager
import ai.antigem.data.agent.claude.ClaudePluginAction
import ai.antigem.data.agent.codex.CodexChatBackend
import ai.antigem.data.agent.opencode.OpenCodeChatBackend
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.skills.AgentSkillsClient
import ai.antigem.domain.model.AgentKind
import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.ui.designsystem.DsConfirmDialog

internal fun checkPlazaOrigin(context: Context, target: AgentSkillsClient.Target) {
    val same = if (target.remoteUrl != null) {
        AuthPreferences.isRemoteEndpoint() && AuthPreferences.currentBridgeHttpUrl.trimEnd('/') == target.remoteUrl
    } else {
        !AuthPreferences.isRemoteEndpoint() && RuntimeEnvironments.current(context).id == target.runtimeId
    }
    check(same) { context.getString(R.string.agclio_codex_plugins_runtime_changed) }
}

internal suspend fun addPlazaSource(
    context: Context, target: AgentSkillsClient.Target, agent: AgentKind, repo: String,
    claude: ClaudeConfigManager?, codex: CodexChatBackend?
) {
    checkPlazaOrigin(context, target)
    when (agent) {
        AgentKind.CLAUDE -> checkNotNull(claude).installFromPlaza(ClaudePluginAction(source = repo))
        AgentKind.CODEX -> {
            val backend = checkNotNull(codex)
            val binding = backend.client.captureLocalBinding()
            check(binding?.runtime?.id?.let { it == target.runtimeId } != false)
            backend.client.rpc("marketplace/add", buildJsonObject { put("source", repo) },
                timeoutMs = 300_000L, binding = binding).getOrThrow()
        }
        else -> error(context.getString(R.string.ext_plaza_action_failed))
    }
    checkPlazaOrigin(context, target)
}

@Composable
internal fun ConfirmPlazaNpm(
    backend: OpenCodeChatBackend, target: AgentSkillsClient.Target, spec: String,
    onDismiss: () -> Unit, onConfigured: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember(spec) { mutableStateOf(false) }
    val valid = target.remoteUrl == null && ai.antigem.data.agent.extensions.marketplace.validPlazaNpm(spec)
    DsConfirmDialog(
        title = stringResource(R.string.agclio_opencode_native_plugin_add_title),
        message = spec + "\n" + stringResource(R.string.agclio_opencode_native_plugin_add_warning),
        confirmLabel = stringResource(R.string.agclio_opencode_native_plugin_install),
        dismissLabel = stringResource(R.string.accounts_ui_cancel),
        confirmEnabled = valid && !busy,
        onDismiss = { if (!busy) onDismiss() },
        onConfirm = {
            if (!busy && valid) {
                busy = true
                scope.launch {
                    try {
                        checkPlazaOrigin(context, target)
                        val before = backend.readNativePlugins().getOrThrow()
                        checkPlazaOrigin(context, target)
                        backend.installNativePlugin(before, spec).getOrThrow()
                        checkPlazaOrigin(context, target)
                        plazaToast(context.getString(R.string.agclio_opencode_native_plugin_added), ok = true)
                        onConfigured()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (e: Exception) {
                        plazaToast(e.message ?: context.getString(R.string.ext_plaza_action_failed), ok = false)
                    } finally {
                        busy = false
                    }
                }
            }
        }
    )
}
