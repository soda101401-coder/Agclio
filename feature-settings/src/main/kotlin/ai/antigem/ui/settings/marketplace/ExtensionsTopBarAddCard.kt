package ai.antigem.ui.settings.marketplace

import ai.antigem.ui.settings.rememberSharedMcpActivation
import ai.antigem.ui.settings.SharedMcpScopePicker
import ai.antigem.ui.settings.requiresExplicitDeviceTargets
import ai.antigem.ui.settings.receiptSummary
import ai.antigem.ui.settings.hasUnconfirmedTargets

import ai.antigem.core.resources.R
import ai.antigem.data.agent.claude.ClaudeConfigManager
import ai.antigem.data.agent.extensions.SharedMcpDefinition
import ai.antigem.data.agent.extensions.SharedMcpManager
import ai.antigem.data.agent.extensions.marketplace.McpPlazaCatalog
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector
import ai.antigem.ui.designsystem.DsFormFieldRow
import ai.antigem.ui.designsystem.DsFormGroup
import ai.antigem.ui.designsystem.DsPasswordFormFieldRow
import ai.antigem.ui.designsystem.DsPresetChip
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTopBarExpandButton
import ai.antigem.ui.designsystem.DsTopBarExpandCard
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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

/**
 * 扩展页顶栏右上角 40dp 玻璃胶囊「+」按钮：点击后旋转 45° 并切换高对比态，触发展开顶部外部添加大卡片。
 */
@Composable
internal fun ExtensionsTopBarAddButton(
    open: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier
) {
    DsTopBarExpandButton(
        expanded = open,
        onToggle = onToggle,
        contentDescription = stringResource(R.string.ext_plaza_add_external_title),
        modifier = modifier
    )
}

/**
 * 顶部弹簧展开大卡片：支持手动导入外部远程 MCP、GitHub Skill 仓库或插件市场源。
 */
@Composable
internal fun ExternalExtensionAddCard(
    visible: Boolean,
    skillsTarget: ai.antigem.data.skills.AgentSkillsClient.Target,
    mcpManager: SharedMcpManager,
    claude: ClaudeConfigManager?,
    codexAvailable: Boolean,
    enabledAgents: Set<AgentKind>,
    onOpenCodexSource: (String) -> Unit,
    onDismiss: () -> Unit,
    onMcpAdded: () -> Unit,
    onInspectSkillRepo: (title: String, repo: String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var selectedAgent by remember(visible, enabledAgents) { mutableStateOf<AgentKind?>(null) }
    var addType by remember { mutableIntStateOf(0) } // 0=MCP, 1=Skill, 2=Plugin Source
    var nameInput by remember { mutableStateOf("") }
    var targetInput by remember { mutableStateOf("") }
    var keyInput by remember { mutableStateOf("") }
    var submitting by remember { mutableStateOf(false) }
    val activation=if(visible&&addType==0)rememberSharedMcpActivation(mcpManager,true,reset=visible,
        explicitDevice=requiresExplicitDeviceTargets(targetInput))else null

    DsTopBarExpandCard(
        expanded = visible,
        title = stringResource(R.string.ext_plaza_add_external_title),
        subtitle = stringResource(R.string.ext_plaza_add_external_desc),
        badge = {
            DsStatusPill(
                label = stringResource(R.string.ext_plaza_tab_title),
                tone = DsStatusTone.NEUTRAL
            )
        },
        label = "external_extension_add_card"
    ) {
        DsAdaptiveSlidingSelector(
            options = listOf(
                DsSegmentOption(0, stringResource(R.string.ext_plaza_add_type_mcp)),
                DsSegmentOption(1, stringResource(R.string.ext_plaza_add_type_skill)),
                DsSegmentOption(2, stringResource(R.string.ext_plaza_add_type_plugin))
            ),
            selected = addType,
            onSelect = {
                addType = it
                targetInput = ""
                nameInput = ""
                keyInput = ""
            },
            style = DsSlidingSelectorStyle.HighContrast,
            enabled = !submitting,
            modifier = Modifier.fillMaxWidth()
        )

        when (addType) {
            0 -> {
                DsFormGroup {
                    DsFormFieldRow(
                        label = stringResource(R.string.ext_plaza_add_name),
                        value = nameInput,
                        onValueChange = { nameInput = it },
                        placeholder = "my-remote-mcp",
                        enabled = !submitting,
                        imeAction = ImeAction.Next
                    )
                    DsFormFieldRow(
                        label = stringResource(R.string.ext_plaza_add_mcp_url),
                        value = targetInput,
                        onValueChange = { targetInput = it },
                        placeholder = "https://example.com/mcp",
                        supportingText = stringResource(R.string.ext_plaza_add_mcp_transport_help),
                        enabled = !submitting,
                        isUrl = true,
                        imeAction = ImeAction.Next,
                        required = true
                    )
                    DsPasswordFormFieldRow(
                        label = stringResource(R.string.ext_plaza_api_key_label),
                        value = keyInput,
                        onValueChange = { keyInput = it },
                        showDescription = stringResource(R.string.agclio_dsh_models_show_key),
                        hideDescription = stringResource(R.string.agclio_dsh_models_hide_key),
                        supportingText = stringResource(R.string.ext_plaza_api_key_optional_hint),
                        enabled = !submitting,
                        imeAction = ImeAction.Done,
                        showDivider = false
                    )
                }
            }
            1 -> {
                DsFormGroup {
                    DsFormFieldRow(
                        label = stringResource(R.string.ext_plaza_add_github_repo),
                        value = targetInput,
                        onValueChange = { targetInput = it },
                        placeholder = stringResource(R.string.ext_plaza_add_repo_example, "vercel-labs/agent-skills"),
                        enabled = !submitting,
                        imeAction = ImeAction.Next,
                        required = true
                    )
                    DsFormFieldRow(
                        label = stringResource(R.string.ext_plaza_add_display_name_optional),
                        value = nameInput,
                        onValueChange = { nameInput = it },
                        placeholder = stringResource(R.string.ext_plaza_add_display_name_help),
                        enabled = !submitting,
                        imeAction = ImeAction.Done,
                        showDivider = false
                    )
                }
            }
            else -> {
                DsSettingsGroup(2) { index ->
                    if (index == 0) {
                        Box(Modifier.padding(AgclioDesign.spacing.cardPadding)) {
                            Row(horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                                enabledAgents.filter {
                                    (it == AgentKind.CLAUDE && claude != null) || (it == AgentKind.CODEX && codexAvailable)
                                }.forEach { agent ->
                                    DsPresetChip(plazaAgentLabel(agent), selectedAgent == agent, {
                                        if (!submitting) selectedAgent = agent
                                    })
                                }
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
                            showDivider = false
                        )
                    }
                }
            }
        }

        activation?.let{SharedMcpScopePicker(it,!submitting)}
        val targetTrimmed = targetInput.trim()
        val canSubmit = !submitting && when (addType) {
            0 -> activation?.ready==true && (targetTrimmed.startsWith("https://") || targetTrimmed.startsWith("http://"))
            2 -> targetTrimmed.isNotEmpty() && selectedAgent != null
            else -> targetTrimmed.isNotEmpty()
        }

        DsActionPair(
            secondaryLabel = stringResource(R.string.ext_plaza_cancel),
            primaryLabel = stringResource(when {
                addType == 2 && selectedAgent == AgentKind.CODEX -> R.string.ext_plaza_open_in_codex
                addType == 2 -> R.string.ext_plaza_plugins_add_source
                addType == 0 -> R.string.shared_mcp_add_enable
                else -> R.string.ext_plaza_add_to_library
            }),
            onSecondary = onDismiss,
            secondaryEnabled = !submitting,
            primaryEnabled = canSubmit,
            primaryLoading = submitting,
            onPrimary = submit@{
                if (!canSubmit) return@submit
                when (addType) {
                    0 -> {
                        val selected=activation?:return@submit
                        val captured=selected.scope?:return@submit
                        val targets=selected.selected.toList()
                        if(targets.isEmpty())return@submit
                        submitting = true
                        scope.launch {
                            try {
                                val slug = McpPlazaCatalog.sanitizeSlug(
                                    nameInput.trim().ifBlank {
                                        targetTrimmed.removePrefix("https://").removePrefix("http://")
                                            .substringBefore('/').ifBlank { "custom-mcp" }
                                    }
                                )
                                val token = keyInput.trim()
                                val headers = if (token.isNotEmpty()) {
                                    mapOf("Authorization" to if (token.startsWith("Bearer ", ignoreCase = true)) token else "Bearer $token")
                                } else emptyMap()
                                val def = SharedMcpDefinition(
                                    name = slug,
                                    url = targetTrimmed,
                                    headers = headers
                                )
                                val result=mcpManager.addAndEnable(def,captured,targets)
                                plazaToast(result.receiptSummary(context),ok=!result.hasUnconfirmedTargets())
                                nameInput = ""
                                targetInput = ""
                                keyInput = ""
                                onDismiss()
                                onMcpAdded()
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (e: Exception) {
                                plazaToast(context.getString(R.string.ext_plaza_action_failed), ok = false)
                            } finally {
                                submitting = false
                            }
                        }
                    }
                    1 -> {
                        val display = nameInput.trim().ifBlank { targetTrimmed }
                        onDismiss()
                        onInspectSkillRepo(display, targetTrimmed)
                    }
                    else -> {
                        if (selectedAgent == AgentKind.CODEX) {
                            onDismiss()
                            onOpenCodexSource(targetTrimmed)
                            return@submit
                        }
                        submitting = true
                        scope.launch {
                            try {
                                addClaudePlazaSource(context, skillsTarget, targetTrimmed, claude)
                                plazaToast(
                                    context.getString(R.string.ext_plaza_plugins_source_added_toast, targetTrimmed),
                                    ok = true
                                )
                                targetInput = ""
                                onDismiss()
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (e: Exception) {
                                plazaToast(context.getString(R.string.ext_plaza_action_failed), ok = false)
                            } finally {
                                submitting = false
                            }
                        }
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
