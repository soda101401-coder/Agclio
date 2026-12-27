package ai.antigem.ui.onboarding

import ai.antigem.core.resources.R
import ai.antigem.data.local.LinuxExecutorPreference
import ai.antigem.data.local.LinuxImageSourcePreference
import ai.antigem.data.local.LocalCliJobs
import ai.antigem.data.local.OnboardingBootstrapStage
import ai.antigem.data.local.OnboardingBootstrapState
import ai.antigem.data.local.SharedTool
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AppColors
import ai.antigem.ui.components.AgentBrandLogo
import ai.antigem.ui.components.BrandLogo
import ai.antigem.ui.components.BrandLogoSizes
import ai.antigem.ui.components.BrandLogoTone
import ai.antigem.ui.components.BrandMarks
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsCheckbox
import ai.antigem.ui.designsystem.DsChoiceRow
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsInsetDivider
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSlidingSelector
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.settings.linuxImageSourceLabel
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.OpenableColumns
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.foundation.selection.selectableGroup

@Composable
internal fun OnboardingBootstrapPill(state: OnboardingBootstrapState, modifier: Modifier = Modifier) {
    val isReady = state.stage == OnboardingBootstrapStage.READY
    val isFailed = state.stage == OnboardingBootstrapStage.FAILED
    val title = when (state.stage) {
        OnboardingBootstrapStage.READY -> stringResource(R.string.onboarding_progress_ready)
        OnboardingBootstrapStage.FAILED -> state.error ?: stringResource(R.string.onboarding_progress_failed)
        OnboardingBootstrapStage.BASE_TOOLS -> state.message.ifBlank { stringResource(R.string.onboarding_progress_tools) }
        else -> state.message.ifBlank { stringResource(R.string.onboarding_progress_linux) }
    }
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = dsGroupedCardColor(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelLarge,
                    color = if (isFailed) AppColors.danger else MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = if (isReady) stringResource(R.string.onboarding_progress_done) else "${state.percent}%",
                    style = MaterialTheme.typography.labelMedium,
                    color = if (isReady) AppColors.success else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(6.dp))
            LinearProgressIndicator(
                progress = { (if (isReady) 100 else state.percent).coerceIn(0, 100) / 100f },
                modifier = Modifier.fillMaxWidth().height(3.dp).clip(CircleShape),
                color = if (isReady) AppColors.success else MaterialTheme.colorScheme.onSurface,
                trackColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            )
        }
    }
}

@Composable
internal fun OnboardingStep1Runtime(
    mode: OnboardingMode,
    onModeChange: (OnboardingMode) -> Unit,
    rootAvailable: Boolean,
    selectedExecutor: LinuxExecutorPreference,
    onSelectExecutor: (LinuxExecutorPreference) -> Unit,
    selectedMirror: LinuxImageSourcePreference,
    onOpenMirrorSheet: () -> Unit,
    localArchiveName: String?,
    onPickArchive: () -> Unit,
    includePython: Boolean,
    onTogglePython: () -> Unit,
    remoteUrl: String,
    onRemoteUrlChange: (String) -> Unit,
    remoteToken: String,
    onRemoteTokenChange: (String) -> Unit,
) {
    val cardBg = dsGroupedCardColor()
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = stringResource(R.string.onboarding_brand_eyebrow),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = stringResource(R.string.onboarding_step1_title),
            fontSize = 24.sp,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = stringResource(R.string.onboarding_step1_subtitle),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
        Spacer(Modifier.height(14.dp))

        DsSlidingSelector(
            options = listOf(
                DsSegmentOption(OnboardingMode.LOCAL, stringResource(R.string.onboarding_mode_local)),
                DsSegmentOption(OnboardingMode.REMOTE, stringResource(R.string.onboarding_mode_remote)),
            ),
            selected = mode,
            onSelect = onModeChange,
            equalWidth = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(16.dp))

        if (mode == OnboardingMode.LOCAL) {
            DsSectionHeader(stringResource(R.string.onboarding_executor_section))
            Spacer(Modifier.height(6.dp))
            DsGroupedCard(
                modifier = Modifier.selectableGroup(),
                containerColor = cardBg,
                contentPadding = PaddingValues(10.dp)
            ) {
                val execChoices = buildList {
                    if (rootAvailable) {
                        add(Triple(LinuxExecutorPreference.ROOT, "Root", R.string.onboarding_executor_root_desc))
                    }
                    add(Triple(LinuxExecutorPreference.CREST, "Crest", R.string.onboarding_executor_crest_desc))
                    add(Triple(LinuxExecutorPreference.BURROW, "Burrow", R.string.onboarding_executor_burrow_desc))
                    add(Triple(LinuxExecutorPreference.AUTO, stringResource(R.string.settings_terminal_shell_auto), R.string.onboarding_executor_auto_desc))
                }
                execChoices.forEach { (pref, title, descRes) ->
                    val recommended = (rootAvailable && pref == LinuxExecutorPreference.ROOT) ||
                        (!rootAvailable && pref == LinuxExecutorPreference.CREST)
                    DsChoiceRow(
                        title = title,
                        subtitle = stringResource(descRes),
                        subtitleMaxLines = 1,
                        badge = if (recommended) stringResource(R.string.onboarding_executor_recommended) else null,
                        selected = selectedExecutor == pref,
                        onClick = { onSelectExecutor(pref) },
                    )
                }
            }

            Spacer(Modifier.height(14.dp))
            DsSectionHeader(stringResource(R.string.onboarding_mirror_section))
            Spacer(Modifier.height(6.dp))
            DsGroupedCard(containerColor = cardBg) {
                DsSettingsRow(
                    title = stringResource(R.string.onboarding_mirror_row_title),
                    subtitle = stringResource(R.string.onboarding_mirror_row_subtitle),
                    trailingText = linuxImageSourceLabel(selectedMirror),
                    showChevron = true,
                    onClick = onOpenMirrorSheet,
                )
                DsInsetDivider()
                DsSettingsRow(
                    title = stringResource(R.string.onboarding_import_archive_title),
                    subtitle = localArchiveName?.let {
                        stringResource(R.string.onboarding_import_archive_selected, it)
                    } ?: stringResource(R.string.onboarding_import_archive_subtitle),
                    trailing = {
                        DsButton(
                            text = stringResource(
                                if (localArchiveName != null) R.string.onboarding_import_archive_repick
                                else R.string.onboarding_import_archive_pick
                            ),
                            onClick = onPickArchive,
                            kind = DsButtonKind.SECONDARY,
                            size = DsButtonSize.COMPACT,
                        )
                    },
                    onClick = onPickArchive,
                )
            }

            Spacer(Modifier.height(14.dp))
            DsSectionHeader(stringResource(R.string.onboarding_tools_section))
            Spacer(Modifier.height(6.dp))
            DsGroupedCard(containerColor = cardBg) {
                DsSettingsRow(
                    title = SharedTool.NODE.title,
                    subtitle = stringResource(R.string.onboarding_tool_node_desc),
                    trailingText = stringResource(R.string.onboarding_tools_required_badge),
                    trailing = { DsCheckbox(checked = true, onCheckedChange = null, enabled = false) },
                )
                DsInsetDivider()
                DsSettingsRow(
                    title = SharedTool.GIT.title,
                    subtitle = stringResource(R.string.onboarding_tool_git_desc),
                    trailingText = stringResource(R.string.onboarding_tools_required_badge),
                    trailing = { DsCheckbox(checked = true, onCheckedChange = null, enabled = false) },
                )
                DsInsetDivider()
                DsSettingsRow(
                    title = SharedTool.PYTHON.title,
                    subtitle = stringResource(R.string.onboarding_tool_python_desc),
                    trailing = { DsCheckbox(checked = includePython, onCheckedChange = { onTogglePython() }) },
                    onClick = onTogglePython,
                )
            }
        } else {
            DsGroupedCard(containerColor = cardBg, contentPadding = PaddingValues(16.dp)) {
                DsTextField(
                    value = remoteUrl,
                    onValueChange = onRemoteUrlChange,
                    label = stringResource(R.string.onboarding_remote_url_label),
                    placeholder = stringResource(R.string.onboarding_remote_url_placeholder),
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(12.dp))
                DsTextField(
                    value = remoteToken,
                    onValueChange = onRemoteTokenChange,
                    label = stringResource(R.string.onboarding_remote_token_label),
                    placeholder = stringResource(R.string.onboarding_remote_token_placeholder),
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    text = stringResource(R.string.onboarding_remote_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
internal fun OnboardingStep2Permissions(
    hasNotification: Boolean,
    hasStorage: Boolean,
    hasBattery: Boolean,
    autoStartVisited: Boolean,
    onRequestNotification: () -> Unit,
    onRequestStorage: () -> Unit,
    onRequestBattery: () -> Unit,
    onRequestAutoStart: () -> Unit,
) {
    val cardBg = dsGroupedCardColor()
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = stringResource(R.string.onboarding_step2_title),
            fontSize = 22.sp,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = stringResource(R.string.onboarding_step2_subtitle),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
        Spacer(Modifier.height(16.dp))

        DsSectionHeader(stringResource(R.string.onboarding_perms_basic_section))
        Spacer(Modifier.height(6.dp))
        DsGroupedCard(containerColor = cardBg) {
            PermissionActionRow(
                title = stringResource(R.string.onboarding_perm_notification_title),
                subtitle = stringResource(R.string.onboarding_perm_notification_desc),
                granted = hasNotification,
                actionLabel = stringResource(R.string.onboarding_perm_grant),
                onAction = onRequestNotification,
            )
            DsInsetDivider()
            PermissionActionRow(
                title = stringResource(R.string.onboarding_perm_storage_title),
                subtitle = stringResource(R.string.onboarding_perm_storage_desc),
                granted = hasStorage,
                actionLabel = stringResource(R.string.onboarding_perm_grant),
                onAction = onRequestStorage,
            )
        }

        Spacer(Modifier.height(16.dp))
        DsSectionHeader(stringResource(R.string.onboarding_perms_keepalive_section))
        Spacer(Modifier.height(6.dp))
        DsGroupedCard(containerColor = cardBg) {
            PermissionActionRow(
                title = stringResource(R.string.onboarding_perm_battery_title),
                subtitle = stringResource(R.string.onboarding_perm_battery_desc),
                granted = hasBattery,
                actionLabel = stringResource(R.string.onboarding_perm_grant),
                onAction = onRequestBattery,
            )
            DsInsetDivider()
            PermissionActionRow(
                title = stringResource(R.string.onboarding_perm_autostart_title),
                subtitle = stringResource(R.string.onboarding_perm_autostart_desc),
                granted = autoStartVisited,
                actionLabel = stringResource(R.string.onboarding_perm_open_settings),
                onAction = onRequestAutoStart,
            )
        }
    }
}

@Composable
private fun PermissionActionRow(
    title: String,
    subtitle: String,
    granted: Boolean,
    actionLabel: String,
    onAction: () -> Unit,
) {
    DsSettingsRow(
        title = title,
        subtitle = subtitle,
        trailing = {
            if (granted) {
                Text(
                    text = stringResource(R.string.onboarding_perm_granted),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = AppColors.success,
                )
            } else {
                DsButton(
                    text = actionLabel,
                    onClick = onAction,
                    kind = DsButtonKind.SECONDARY,
                    size = DsButtonSize.COMPACT,
                )
            }
        },
        onClick = if (!granted) onAction else null,
    )
}

@Composable
internal fun OnboardingStep3Models(
    isRemote: Boolean,
    runtimeReady: Boolean,
    enabledAgents: Set<AgentKind>,
    installedCliMap: Map<String, Boolean>,
    cliJobs: Map<String, LocalCliJobs.JobState>,
    dshInstalling: Boolean,
    queuedClis: Set<String>,
    paseo: ai.antigem.data.agent.paseo.PaseoV2Controller?,
    onDownloadCli: (String) -> Unit,
    onToggleAgent: (AgentKind, Boolean) -> Unit,
) {
    val cardBg = dsGroupedCardColor()
    val paseoState = paseo?.connectionConfig?.collectAsStateWithLifecycle()
    val paseoEnabled = paseoState?.value?.enabled == true

    val rows = listOf(
        Triple(AgentKind.AGY, "Antigravity", R.string.onboarding_cli_agy_desc),
        Triple(AgentKind.CLAUDE, "Claude Code", R.string.onboarding_cli_claude_desc),
        Triple(AgentKind.CODEX, "Codex", R.string.onboarding_cli_codex_desc),
        Triple(AgentKind.OPENCODE, "OpenCode", R.string.onboarding_cli_opencode_desc),
        Triple(AgentKind.DSH, "DeepSeek Harness", R.string.onboarding_cli_dsh_desc),
    )

    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = stringResource(R.string.onboarding_step3_title),
            fontSize = 22.sp,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = stringResource(R.string.onboarding_step3_subtitle),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
        Spacer(Modifier.height(16.dp))

        DsGroupedCard(containerColor = cardBg) {
            rows.forEachIndexed { idx, (kind, title, descRes) ->
                if (idx > 0) DsInsetDivider()
                val toolId = agentToolId(kind) ?: return@forEachIndexed
                val installed = isRemote || installedCliMap[toolId] == true
                val installing = (toolId == "dsh" && dshInstalling) || cliJobs[toolId]?.running == true
                val queued = !isRemote && !runtimeReady && toolId in queuedClis

                DsSettingsRow(
                    title = title,
                    subtitle = stringResource(descRes),
                    subtitleMaxLines = 1,
                    leading = {
                        AgentBrandLogo(
                            agent = kind,
                            size = BrandLogoSizes.Settings,
                            tone = BrandLogoTone.BrandColor,
                        )
                    },
                    trailing = {
                        when {
                            installing -> Text(
                                text = stringResource(R.string.onboarding_cli_installing),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            queued -> DsButton(
                                text = stringResource(R.string.onboarding_cli_queued),
                                onClick = { onDownloadCli(toolId) },
                                kind = DsButtonKind.SECONDARY,
                                size = DsButtonSize.COMPACT,
                            )
                            !installed -> DsButton(
                                text = stringResource(R.string.onboarding_cli_download),
                                onClick = { onDownloadCli(toolId) },
                                kind = DsButtonKind.PRIMARY,
                                size = DsButtonSize.COMPACT,
                            )
                            else -> DsSwitch(
                                checked = kind in enabledAgents,
                                onCheckedChange = { onToggleAgent(kind, it) },
                            )
                        }
                    },
                )
            }
            if (paseo != null) {
                DsInsetDivider()
                DsSettingsRow(
                    title = "Paseo",
                    subtitle = stringResource(R.string.onboarding_cli_paseo_desc),
                    subtitleMaxLines = 1,
                    leading = { BrandLogo(BrandMarks.PASEO, size = 24.dp) },
                    trailing = {
                        DsSwitch(
                            checked = paseoEnabled,
                            onCheckedChange = { paseo.setEnabled(it) },
                            enabled = runtimeReady,
                        )
                    },
                )
            }
        }
    }
}

internal fun agentToolId(kind: AgentKind): String? = when (kind) {
    AgentKind.AGY -> "agy"
    AgentKind.CLAUDE -> "claude"
    AgentKind.CODEX -> "codex"
    AgentKind.OPENCODE -> "opencode"
    AgentKind.DSH -> "dsh"
    else -> null
}

internal fun queryDisplayName(context: android.content.Context, uri: Uri): String {
    return runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull().orEmpty().ifBlank { uri.lastPathSegment ?: "archive.tar.xz" }
}

internal fun isIgnoringBatteryOpt(context: android.content.Context): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
    val pm = context.getSystemService(android.content.Context.POWER_SERVICE) as? PowerManager
    return pm?.isIgnoringBatteryOptimizations(context.packageName) == true
}
