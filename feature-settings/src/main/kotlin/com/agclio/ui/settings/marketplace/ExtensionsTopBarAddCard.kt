package com.agclio.ui.settings.marketplace

import com.agclio.core.resources.R
import com.agclio.data.agent.claude.ClaudeConfigManager
import com.agclio.domain.model.AgentKind
import com.agclio.ui.components.AppToastHelper
import com.agclio.ui.components.ChatToastType
import com.agclio.ui.designsystem.DsTextField
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsIconButton
import com.agclio.ui.designsystem.DsOptionRow
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSegmentOption
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.settings.SettingsSheet
import android.content.Context
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import com.agclio.ui.components.openExternalUrl as launchExternalUrl
import java.util.Locale

/** The only manual marketplace-source form. MCP and skills have their own library entrypoints. */
@Composable
internal fun ExternalPluginSourceSheet(
    skillsTarget: com.agclio.data.skills.AgentSkillsClient.Target,
    claude: ClaudeConfigManager?,
    codexAvailable: Boolean,
    enabledAgents: Set<AgentKind>,
    onOpenCodexSource: (String) -> Unit,
    onDismiss: () -> Unit,
    onBusyChanged: (Boolean) -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val targets = enabledAgents.filter {
        (it == AgentKind.CLAUDE && claude != null) || (it == AgentKind.CODEX && codexAvailable)
    }
    var selectedAgent by remember(targets) { mutableStateOf(targets.singleOrNull()) }
    var targetInput by remember { mutableStateOf("") }
    var submitting by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    DisposableEffect(Unit) { onDispose { onBusyChanged(false) } }

    val targetTrimmed = targetInput.trim()
    val canSubmit = !submitting && targetTrimmed.isNotEmpty() && selectedAgent?.let(targets::contains) == true
    val actionLabel = stringResource(
        if (selectedAgent == AgentKind.CODEX) R.string.ext_plaza_open_in_codex
        else R.string.ext_plaza_plugins_add_source
    )

    fun submit() {
        if (submitting || !canSubmit) return
        if (selectedAgent == AgentKind.CODEX) {
            onDismiss()
            onOpenCodexSource(targetTrimmed)
            return
        }
        submitting = true
        failed = false
        onBusyChanged(true)
        scope.launch {
            try {
                addClaudePlazaSource(context, skillsTarget, targetTrimmed, claude)
                plazaToast(context.getString(R.string.ext_plaza_plugins_source_added_toast, targetTrimmed), ok = true)
                onDismiss()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failed = true
            } finally {
                submitting = false
                onBusyChanged(false)
            }
        }
    }

    SettingsSheet(
        title = stringResource(R.string.ext_plaza_plugins_add_source),
        onDismiss = { if (!submitting) onDismiss() },
        dismissible = !submitting,
        headerActions = {
            DsIconButton(
                icon = DsRoundedIcons.Check,
                label = actionLabel,
                onClick = ::submit,
                enabled = canSubmit,
                loading = submitting,
            )
        }
    ) {
        if (failed) {
            DsHintBanner(text = stringResource(R.string.ext_plaza_action_failed), tone = DsStatusTone.DANGER)
        }
        if (targets.size > 1) {
            DsOptionRow(
                title = stringResource(R.string.ext_plaza_detail_agent),
                options = targets.map { DsSegmentOption<AgentKind?>(it, plazaAgentLabel(it)) },
                selected = selectedAgent,
                selectedLabel = selectedAgent?.let(::plazaAgentLabel) ?: "—",
                onSelect = { if (!submitting) { selectedAgent = it; failed = false } },
                enabled = !submitting,
            )
        }
        DsTextField(
            value = targetInput,
            onValueChange = { targetInput = it; failed = false },
            label = stringResource(R.string.ext_plaza_add_marketplace_repo),
            placeholder = stringResource(R.string.ext_plaza_add_repo_example, "wshobson/agents"),
            enabled = !submitting,
            singleLine = true,
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Uri,
                imeAction = ImeAction.Done,
            ),
            keyboardActions = KeyboardActions(onDone = { submit() }),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

internal fun plazaToast(message: String, ok: Boolean = true) {
    AppToastHelper.showToast(message, if (ok) ChatToastType.SUCCESS else ChatToastType.ERROR)
}

internal fun plazaAgentLabel(agent: AgentKind): String = when (agent) {
    AgentKind.AGY -> "Antigravity"
    AgentKind.CLAUDE -> "Claude Code"
    AgentKind.CODEX -> "Codex"
    AgentKind.OPENCODE -> "OpenCode"
    AgentKind.DSH -> "DeepSeek DSH"
}

internal fun openExternalUrl(context: Context, url: String) {
    val trimmed = url.trim()
    val uri = Uri.parse(trimmed)
    if (uri.scheme !in setOf("https", "http") || uri.host.isNullOrBlank() || uri.userInfo != null) {
        plazaToast(context.getString(R.string.ext_plaza_action_failed), ok = false)
        return
    }
    launchExternalUrl(context, trimmed).onFailure {
        plazaToast(context.getString(R.string.ext_plaza_action_failed), ok = false)
    }
}

internal fun formatCompactCount(count: Long): String = when {
    count >= 1_000_000L -> String.format(Locale.US, "%.1fM", count / 1_000_000.0)
    count >= 1_000L -> String.format(Locale.US, "%.1fk", count / 1_000.0)
    else -> count.toString()
}
