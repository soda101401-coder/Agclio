package ai.antigem.ui.settings.marketplace


import ai.antigem.core.resources.R
import ai.antigem.data.agent.claude.ClaudeConfigManager
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsFormFieldRow
import ai.antigem.ui.designsystem.DsPresetChip
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsTopBarExpandCard
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** The only manual marketplace-source form. MCP and skills have their own library entrypoints. */
@Composable
internal fun ExternalPluginSourceAddCard(
    visible: Boolean,
    skillsTarget: ai.antigem.data.skills.AgentSkillsClient.Target,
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
    var selectedAgent by remember(visible, targets) { mutableStateOf(targets.singleOrNull()) }
    var targetInput by remember(visible) { mutableStateOf("") }
    var submitting by remember { mutableStateOf(false) }
    androidx.compose.runtime.DisposableEffect(Unit) { onDispose { onBusyChanged(false) } }
    DsTopBarExpandCard(
        expanded = visible,
        title = stringResource(R.string.ext_plaza_plugins_add_source),
        label = "external_extension_add_card"
    ) {
        val chooseAgent = targets.size > 1
        DsSettingsGroup(if (chooseAgent) 2 else 1) { index ->
            if (chooseAgent && index == 0) {
                Row(
                    Modifier.padding(AgclioDesign.spacing.cardPadding),
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                ) {
                    targets.forEach { agent ->
                        DsPresetChip(plazaAgentLabel(agent), selectedAgent == agent, {
                            if (!submitting) selectedAgent = agent
                        })
                    }
                }
            } else {
                DsFormFieldRow(
                    label = stringResource(R.string.ext_plaza_add_marketplace_repo),
                    value = targetInput,
                    onValueChange = { targetInput = it },
                    placeholder = stringResource(R.string.ext_plaza_add_repo_example, "wshobson/agents"),
                    enabled = !submitting,
                    imeAction = ImeAction.Done,
                    required = true,
                    showDivider = false,
                )
            }
        }
        val targetTrimmed = targetInput.trim()
        val canSubmit = !submitting && targetTrimmed.isNotEmpty() && selectedAgent?.let(targets::contains) == true
        DsActionPair(
            secondaryLabel = stringResource(R.string.ext_plaza_cancel),
            primaryLabel = stringResource(if (selectedAgent == AgentKind.CODEX) R.string.ext_plaza_open_in_codex
                else R.string.ext_plaza_plugins_add_source),
            onSecondary = onDismiss,
            secondaryEnabled = !submitting,
            primaryEnabled = canSubmit,
            primaryLoading = submitting,
            onPrimary = submit@{
                if (!canSubmit) return@submit
                if (selectedAgent == AgentKind.CODEX) {
                    onDismiss()
                    onOpenCodexSource(targetTrimmed)
                    return@submit
                }
                submitting = true
                onBusyChanged(true)
                scope.launch {
                    try {
                        addClaudePlazaSource(context, skillsTarget, targetTrimmed, claude)
                        plazaToast(context.getString(R.string.ext_plaza_plugins_source_added_toast, targetTrimmed), ok = true)
                        targetInput = ""
                        onDismiss()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (e: Exception) {
                        plazaToast(context.getString(R.string.ext_plaza_action_failed), ok = false)
                    } finally {
                        submitting = false
                        onBusyChanged(false)
                    }
                }
            }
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
    runCatching {
        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }.onFailure {
        plazaToast(context.getString(R.string.ext_plaza_action_failed), ok = false)
    }
}

internal fun formatCompactCount(count: Long): String = when {
    count >= 1_000_000L -> String.format("%.1fM", count / 1_000_000.0)
    count >= 1_000L -> String.format("%.1fk", count / 1_000.0)
    else -> count.toString()
}
