package ai.antigem.ui.settings

import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsAnchoredChoiceRow
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSlidingSelector
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle

import ai.antigem.core.resources.R
import ai.antigem.data.agent.ChatCompletionMonitor
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.ModelGroupPrefs
import ai.antigem.domain.model.QuotaAgent
import ai.antigem.domain.model.QuotaPillWindow
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.QuotaGreen
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsChoiceRow
import ai.antigem.ui.designsystem.DsFloatingPopover
import ai.antigem.ui.designsystem.DsSwitch
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Backup
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.Cable
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.ui.window.Dialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.launch

/** Settings → 聊天：显示偏好、历史组织、全局上下文、记忆与扩展。 */
@Composable
internal fun ChatSettingsScreen(
    authPrefs: AuthPreferences,
    cardBg: Color,
    onNavigate: (SettingsSection) -> Unit
) {
    val context = LocalContext.current
    remember { ModelGroupPrefs.init(context) }
    val showModelQuota by authPrefs.showModelQuota.collectAsState(initial = true)
    val showContextUsage by authPrefs.showContextUsage.collectAsState(initial = true)
    val pillWindow by ModelGroupPrefs.pillWindow(QuotaAgent.AGY).collectAsState()
    val completedToolFoldMinimum by authPrefs.completedToolFoldMinimum.collectAsState(initial = 0)
    val groupChatsByWorkspace by authPrefs.groupChatsByWorkspace.collectAsState(initial = false)
    remember { ai.antigem.data.render.RenderBundle.init(context) }
    val stemInstalled by ai.antigem.data.render.RenderBundle.installed.collectAsState()
    val colors = MaterialTheme.colorScheme
    val neutralIcon = colors.onSurface.copy(alpha = 0.86f)

    Column(
        Modifier
            .fillMaxSize()
            .bouncyVerticalScroll(rememberScrollState())
            .padding(horizontal = SettingsDesign.PageGutter, vertical = SettingsDesign.PageGutter),
        verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)
    ) {
        DsSectionHeader(stringResource(R.string.agclio_chat_display))
        DsSettingsGroup(if (showModelQuota) 4 else 3, containerColor = cardBg) { index ->
            val item = if (!showModelQuota && index > 0) index + 1 else index
            when (item) {
                0 -> DsSettingsRow(
                    title = stringResource(R.string.agclio_chat_show_quota),
                    trailing = { DsSwitch(showModelQuota, { enabled ->
                        settingsWriteScope.launch { authPrefs.saveShowModelQuota(enabled) }
                    }) }
                )
                1 -> DsSettingsRow(
                    title = stringResource(R.string.agclio_chat_quota_window),
                    trailing = {
                        Box(Modifier.width(148.dp)) {
                            DsSlidingSelector(
                                options = listOf(
                                    DsSegmentOption(QuotaPillWindow.FIVE_HOUR, stringResource(R.string.agclio_chat_quota_5h)),
                                    DsSegmentOption(QuotaPillWindow.WEEKLY, stringResource(R.string.agclio_chat_quota_7d))
                                ),
                                selected = pillWindow,
                                onSelect = { win ->
                                    ModelGroupPrefs.setPillWindow(QuotaAgent.AGY, win)
                                    ModelGroupPrefs.setPillWindow(QuotaAgent.CLAUDE, win)
                                },
                                equalWidth = true,
                                style = DsSlidingSelectorStyle.HighContrast
                            )
                        }
                    }
                )
                2 -> DsSettingsRow(
                    title = stringResource(R.string.agclio_chat_show_context_usage),
                    trailing = { DsSwitch(showContextUsage, { enabled ->
                        settingsWriteScope.launch { authPrefs.saveShowContextUsage(enabled) }
                    }) }
                )
                else -> DsAnchoredChoiceRow(
                    title = stringResource(R.string.agclio_ui_fold_tool_steps),
                    options = (listOf(0) + (2..10)).map {
                        DsSegmentOption(it, if (it == 0) stringResource(R.string.agclio_ui_off)
                            else stringResource(R.string.agclio_ui_fold_from_steps, it))
                    },
                    selected = completedToolFoldMinimum,
                    onSelect = { min -> settingsWriteScope.launch { authPrefs.saveCompletedToolFoldMinimum(min) } }
                )
            }
        }

        DsSectionHeader(stringResource(R.string.agclio_chat_history))
        DsSettingsGroup(1, containerColor = cardBg) {
            DsSettingsRow(
                title = stringResource(R.string.agclio_chat_group_workspace),
                trailing = { DsSwitch(groupChatsByWorkspace, { enabled ->
                    settingsWriteScope.launch { authPrefs.saveGroupChatsByWorkspace(enabled) }
                }) }
            )
        }

        DsSectionHeader(stringResource(R.string.agclio_chat_context_extensions))
        DsSettingsGroup(4, containerColor = cardBg) { index ->
            when (index) {
                0 -> DsSettingsRow(stringResource(SettingsSection.GLOBAL_CONTEXT.titleRes),
                    icon = Icons.Outlined.Psychology, showChevron = true,
                    onClick = { onNavigate(SettingsSection.GLOBAL_CONTEXT) })
                1 -> DsSettingsRow(stringResource(SettingsSection.AGENT_MEMORY.titleRes),
                    icon = Icons.Outlined.Storage, showChevron = true,
                    onClick = { onNavigate(SettingsSection.AGENT_MEMORY) })
                2 -> DsSettingsRow(stringResource(SettingsSection.SLASH_COMMANDS.titleRes),
                    icon = Icons.Outlined.Bolt, showChevron = true,
                    onClick = { onNavigate(SettingsSection.SLASH_COMMANDS) })
                3 -> DsSettingsRow(stringResource(SettingsSection.STEM_RENDERING.titleRes),
                    icon = Icons.Outlined.Code, showChevron = true,
                    trailingText = if (stemInstalled) stringResource(R.string.claude_settings_screen_installed) else null,
                    onClick = { onNavigate(SettingsSection.STEM_RENDERING) })
            }
        }
    }
}

/** Settings → 通知与反馈：任务完成振动与系统通知权限。 */
@Composable
internal fun NotificationsSettingsScreen(cardBg: Color) {
    val context = LocalContext.current
    val vibrateOnDone by ChatCompletionMonitor.vibrate.collectAsState()
    var notificationsEnabled by remember {
        mutableStateOf(NotificationManagerCompat.from(context).areNotificationsEnabled())
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                notificationsEnabled = NotificationManagerCompat.from(context).areNotificationsEnabled()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Column(
        Modifier
            .fillMaxSize()
            .bouncyVerticalScroll(rememberScrollState())
            .padding(AntiGemDesign.spacing.md),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = cardBg,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        stringResource(R.string.agents_setup_ui_vibrate_when_a_chat_finishes),
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        stringResource(R.string.agents_setup_ui_one_light_buzz_when_a_chat_stops),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(Modifier.width(12.dp))
                DsSwitch(
                    checked = vibrateOnDone,
                    onCheckedChange = { ChatCompletionMonitor.setVibrate(it) }
                )
            }
        }

        Surface(
            shape = RoundedCornerShape(16.dp),
            color = cardBg,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                androidx.compose.material3.Icon(
                    Icons.Outlined.NotificationsActive,
                    contentDescription = null,
                    tint = if (notificationsEnabled) QuotaGreen else AppColors.warning
                )
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        "系统通知权限",
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        if (notificationsEnabled) "已开启" else "未开启",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(Modifier.width(8.dp))
                DsButton(
                    text = if (notificationsEnabled) "系统设置" else "去开启",
                    onClick = {
                        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        context.startActivity(intent)
                    },
                    kind = DsButtonKind.OUTLINE,
                    minHeight = 36.dp
                )
            }
        }
    }
}

/** Settings → 扩展：全局插件、MCP 与 Skills/Plugins，明确全局与 Agent 专属作用域。 */
@Composable
internal fun ExtensionsMenuScreen(
    mcpManager: ai.antigem.data.agent.agy.AgyMcpManager,
    cardBg: Color,
    onNavigate: (SettingsSection) -> Unit
) {
    val mcpServers by mcpManager.mcpServers.collectAsState()
    val activeMcp = mcpServers.count { it.isEnabled }
    val c = AppColors
    val (mcpValue, mcpColor) = when {
        mcpServers.isEmpty() -> null to null
        activeMcp > 0 -> stringResource(R.string.settings_active_count, activeMcp) to QuotaGreen
        else -> stringResource(R.string.open_code_providers_page_all_off) to c.warning
    }

    Column(
        Modifier
            .fillMaxSize()
            .bouncyVerticalScroll(rememberScrollState())
            .padding(AntiGemDesign.spacing.md),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        SettingsRowGroup(
            items = listOf(
                SettingsRowItem(
                    Icons.Outlined.Extension,
                    c.accentAlt,
                    stringResource(SettingsSection.WEBVIEW_EXTENSIONS.titleRes)
                ) { onNavigate(SettingsSection.WEBVIEW_EXTENSIONS) },
                SettingsRowItem(
                    Icons.Outlined.Hub,
                    c.info,
                    stringResource(SettingsSection.MCP.titleRes),
                    value = mcpValue,
                    valueColor = mcpColor
                ) { onNavigate(SettingsSection.MCP) },
                SettingsRowItem(
                    Icons.Outlined.AutoAwesome,
                    c.accentPink,
                    stringResource(SettingsSection.SKILLS_PLUGINS.titleRes)
                ) { onNavigate(SettingsSection.SKILLS_PLUGINS) }
            ),
            cardBg = cardBg
        )
        Text(
            "此处管理全局/AGY 扩展；Claude Code、OpenCode、Codex 的专属 MCP 与技能请在对应 Agent 设置内配置。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp)
        )
    }
}

/** Settings → 开发工具：GitHub、ADB、Android 自动化、REA、Android 开发与 Termux:API。 */
@Composable
internal fun DevToolsMenuScreen(
    cardBg: Color,
    onNavigate: (SettingsSection) -> Unit
) {
    val context = LocalContext.current
    val deviceTools = rememberDeviceToolRows(onNavigate)
    val githubRow = rememberGitHubRow(onNavigate)
    val reaRow = rememberReaRow(onNavigate)
    val androidDevRow = rememberAndroidDevRow(onNavigate)
    val apiMode = if (ai.antigem.data.local.LocalEnvironmentManager.getTermuxApiProvider(context) ==
        ai.antigem.data.local.LocalEnvironmentManager.TERMUX_API_PROVIDER_EXTERNAL
    ) stringResource(R.string.settings_termux_api_app) else stringResource(R.string.custom_slash_commands_screen_built_in)

    SettingsRowList(
        cardBg = cardBg,
        groups = listOf(
            listOfNotNull(
                githubRow,
                deviceTools.adb,
                deviceTools.automation,
                reaRow,
                androidDevRow,
                if (!chrootRunsPhone()) {
                    SettingsRowItem(
                        Icons.Outlined.Cable,
                        AppColors.accentTeal,
                        stringResource(SettingsSection.TERMUX_API.titleRes),
                        value = apiMode
                    ) { onNavigate(SettingsSection.TERMUX_API) }
                } else null
            )
        )
    )
}

/** Settings → 数据与安全：备份恢复、项目检查点与数据保护。 */
@Composable
internal fun DataAndSecurityMenuScreen(
    isLocalToolsInstalled: Boolean,
    cardBg: Color,
    onNavigate: (SettingsSection) -> Unit
) {
    val checkpointSettings by ai.antigem.data.checkpoint.ProjectCheckpoints.settings.collectAsState()
    LaunchedEffect(Unit) { ai.antigem.data.checkpoint.ProjectCheckpoints.refreshSettings() }
    val c = AppColors

    SettingsRowList(
        cardBg = cardBg,
        groups = listOf(
            listOfNotNull(
                if (isLocalToolsInstalled && !AuthPreferences.currentRemoteMode) {
                    SettingsRowItem(
                        Icons.Outlined.Backup,
                        c.info,
                        stringResource(SettingsSection.BACKUPS.titleRes)
                    ) { onNavigate(SettingsSection.BACKUPS) }
                } else null,
                SettingsRowItem(
                    Icons.Outlined.History,
                    c.info,
                    stringResource(SettingsSection.PROJECT_CHECKPOINTS.titleRes),
                    value = when (checkpointSettings?.mode) {
                        ai.antigem.data.checkpoint.CheckpointSettings.MODE_SELECTED -> stringResource(R.string.settings_chosen_projects)
                        ai.antigem.data.checkpoint.CheckpointSettings.MODE_ALL -> stringResource(R.string.claude_settings_screen_all_projects)
                        null -> null
                        else -> stringResource(R.string.settings_off)
                    },
                    valueColor = if (checkpointSettings?.isOn == true) QuotaGreen else null
                ) { onNavigate(SettingsSection.PROJECT_CHECKPOINTS) },
                SettingsRowItem(
                    Icons.Outlined.Security,
                    c.success,
                    stringResource(SettingsSection.DATA_PROTECTION.titleRes)
                ) { onNavigate(SettingsSection.DATA_PROTECTION) }
            )
        )
    )
}
