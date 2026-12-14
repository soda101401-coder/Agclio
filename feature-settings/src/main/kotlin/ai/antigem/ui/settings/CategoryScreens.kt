package ai.antigem.ui.settings

import ai.antigem.ui.designsystem.LocalPageHeaderHeight
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.lifecycle.compose.collectAsStateWithLifecycle

import ai.antigem.ui.designsystem.SettingsRowItem
import ai.antigem.ui.designsystem.SettingsRowList
import ai.antigem.ui.designsystem.SettingsRowGroup

import ai.antigem.ui.designsystem.DsRoundedIcons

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
import ai.antigem.theme.AgclioDesign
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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material3.Icon
import androidx.compose.ui.window.Dialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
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
import ai.antigem.ui.designsystem.DsSegmentedContent

/** Settings → 聊天：消息显示、工作区分组、通知反馈与内容渲染。 */
@Composable
internal fun ChatSettingsScreen(
    authPrefs: AuthPreferences,
    cardBg: Color,
    onNavigate: (SettingsSection) -> Unit
) {
    val context = LocalContext.current
    remember { ModelGroupPrefs.init(context) }
    val showModelQuota by authPrefs.showModelQuota.collectAsStateWithLifecycle(initialValue = true)
    val showContextUsage by authPrefs.showContextUsage.collectAsStateWithLifecycle(initialValue = true)
    val pillWindow by ModelGroupPrefs.pillWindow(QuotaAgent.AGY).collectAsStateWithLifecycle()
    val completedToolFoldMinimum by authPrefs.completedToolFoldMinimum.collectAsStateWithLifecycle(initialValue = 0)
    val groupChatsByWorkspace by authPrefs.groupChatsByWorkspace.collectAsStateWithLifecycle(initialValue = false)

    Column(
        Modifier
            .fillMaxSize()
            .bouncyVerticalScroll(rememberScrollState()).navigationBarsPadding()
            .padding(top = LocalPageHeaderHeight.current)
            .padding(horizontal = SettingsDesign.PageGutter, vertical = SettingsDesign.PageGutter),
        verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)
    ) {
        DsSectionHeader(stringResource(R.string.agclio_chat_display))
        ChatMessageDisplaySettings(cardBg)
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

        DsSectionHeader(stringResource(R.string.settings_section_notifications_title))
        NotificationsSettingsGroup(cardBg)

        DsSettingsGroup(1, containerColor = cardBg) {
            DsSettingsRow(
                title = stringResource(SettingsSection.STEM_RENDERING.titleRes),
                icon = DsRoundedIcons.Code,
                showChevron = true,
                onClick = { onNavigate(SettingsSection.STEM_RENDERING) }
            )
        }
    }
}

/** 通知与反馈分组：可在聊天设置内联展示，也兼容直接深链到通知页。 */
@Composable
internal fun NotificationsSettingsGroup(cardBg: Color) {
    val context = LocalContext.current
    val island by ChatCompletionMonitor.island.collectAsStateWithLifecycle()
    val vibrateOnDone by ChatCompletionMonitor.vibrate.collectAsStateWithLifecycle()
    val xiaomiCustomIsland by ChatCompletionMonitor.xiaomiCustomIsland.collectAsStateWithLifecycle()
    val isXiaomi = remember { ChatCompletionMonitor.isXiaomiDevice() }
    var xiaomiFocusAuthorized by remember {
        mutableStateOf(if (isXiaomi) ChatCompletionMonitor.isXiaomiFocusAuthorized(context) else false)
    }
    var showXiaomiFocusHint by remember { mutableStateOf(false) }
    var notificationsEnabled by remember {
        mutableStateOf(NotificationManagerCompat.from(context).areNotificationsEnabled())
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                notificationsEnabled = NotificationManagerCompat.from(context).areNotificationsEnabled()
                if (isXiaomi) {
                    xiaomiFocusAuthorized = ChatCompletionMonitor.isXiaomiFocusAuthorized(context)
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val rowCount = if (isXiaomi) 4 else 3
    DsSettingsGroup(rowCount, containerColor = cardBg) { index ->
        when {
            index == 0 -> {
                DsSettingsRow(
                    title = stringResource(R.string.task_island_title),
                    subtitle = stringResource(if (notificationsEnabled) R.string.task_island_summary else R.string.task_island_blocked),
                    icon = DsRoundedIcons.Notifications,
                    trailing = { DsSwitch(island, ChatCompletionMonitor::setIsland) }
                )
            }
            isXiaomi && index == 1 -> {
                DsSettingsRow(
                    title = "小米澎湃自定义灵动岛",
                    subtitle = if (xiaomiFocusAuthorized) {
                        "已获得系统焦点权限，开启后使用自定义液态玻璃卡片（默认走安卓原生）"
                    } else {
                        "需额外安装并启用焦点通知解锁模块获取系统权限；未授权时自动回退安卓原生"
                    },
                    icon = DsRoundedIcons.Notifications,
                    enabled = island,
                    trailing = {
                        DsSwitch(
                            checked = xiaomiCustomIsland,
                            enabled = island,
                            onCheckedChange = { wantEnable ->
                                if (wantEnable && !xiaomiFocusAuthorized) {
                                    showXiaomiFocusHint = true
                                } else {
                                    ChatCompletionMonitor.setXiaomiCustomIsland(wantEnable)
                                }
                            },
                        )
                    }
                )
            }
            (isXiaomi && index == 2) || (!isXiaomi && index == 1) -> {
                DsSettingsRow(
                    title = stringResource(R.string.agclio_notify_vibrate),
                    icon = DsRoundedIcons.Vibrate,
                    trailing = { DsSwitch(vibrateOnDone, { ChatCompletionMonitor.setVibrate(it) }) }
                )
            }
            else -> {
                DsSettingsRow(
                    title = stringResource(R.string.agclio_notify_permission),
                    icon = DsRoundedIcons.Notifications,
                    trailing = {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Box(Modifier.size(7.dp).background(
                                if (notificationsEnabled) QuotaGreen else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                                CircleShape))
                            Text(stringResource(if (notificationsEnabled) R.string.agclio_agent_enabled else R.string.agclio_agent_disabled),
                                style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    },
                    onClick = {
                        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        context.startActivity(intent)
                    }
                )
            }
        }
    }

    if (showXiaomiFocusHint) {
        ai.antigem.ui.designsystem.DsConfirmDialog(
            title = "需要系统焦点通知权限",
            message = "小米澎湃自定义灵动岛受系统白名单限制，需额外下载并启用对应的焦点通知解锁模块（如 LSPosed 焦点通知模块）授权后才会生效。\n\n当前系统未检测到该权限；即使开启也会自动回退为安卓原生实时通知。",
            confirmLabel = "仍要开启",
            dismissLabel = "取消",
            onDismiss = { showXiaomiFocusHint = false },
            onConfirm = {
                showXiaomiFocusHint = false
                ChatCompletionMonitor.setXiaomiCustomIsland(true)
            },
        )
    }
}

/** Settings → 扩展：单页分段切换共享 MCP 与共享 Skills，避免二次弹窗嵌套与斜杠命令重复入口。 */
@Composable
internal fun ExtensionsMenuScreen(
    mcpManager: ai.antigem.data.agent.agy.AgyMcpManager,
    cardBg: Color,
    claude: ai.antigem.data.agent.claude.ClaudeConfigManager?,
    codex: ai.antigem.data.agent.codex.CodexChatBackend?,
    openCode: ai.antigem.data.agent.opencode.OpenCodeChatBackend?,
    enabledAgents: Set<ai.antigem.domain.model.AgentKind>,
    dsh: ai.antigem.data.agent.dsh.DshChatBackend? = null
) {
    var selectedTab by remember { mutableStateOf(0) }
    val c = AppColors

    SettingsPageBody {
        DsSlidingSelector(
            options = listOf(
                DsSegmentOption(0, stringResource(R.string.shared_mcp_title)),
                DsSegmentOption(1, stringResource(R.string.settings_shared_skills_title))
            ),
            selected = selectedTab,
            onSelect = { selectedTab = it },
            equalWidth = true,
            style = DsSlidingSelectorStyle.HighContrast
        )
        SettingsSectionFooter(stringResource(R.string.agclio_extensions_scope))
        DsSegmentedContent(
            selected = selectedTab,
            indexOf = { it },
            modifier = Modifier.fillMaxWidth(),
            label = "extensions_menu_tab"
        ) { activeTab ->
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)
            ) {
                if (activeTab == 0) {
                    SharedMcpContent(mcpManager, claude, codex, openCode, enabledAgents, dsh)
                } else {
                    AgentSkillsContent(null, c.primary, showAdd = true, showInstalled = true)
                }
            }
        }
    }
}

/** Settings → 数据与安全：备份恢复、项目检查点、旧版聊天副本及数据保护。 */
@Composable
internal fun DataAndSecurityMenuScreen(
    isLocalToolsInstalled: Boolean,
    cardBg: Color,
    onNavigate: (SettingsSection) -> Unit
) {
    val checkpointSettings by ai.antigem.data.checkpoint.ProjectCheckpoints.settings.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { ai.antigem.data.checkpoint.ProjectCheckpoints.refreshSettings() }
    val storageScope = ai.antigem.ui.components.observedPersistenceStorageScope()
    val historyChanges by ai.antigem.data.memory.AgentMemory.changes.collectAsStateWithLifecycle()
    var hasLegacyHistory by remember(storageScope) { mutableStateOf(false) }
    LaunchedEffect(storageScope, historyChanges) {
        hasLegacyHistory = ai.antigem.data.memory.MemoryBridgeClient.historyList(storageScope)
            .getOrNull()
            ?.isNotEmpty() == true
    }
    val c = AppColors

    val groupLabels = buildList {
        add(stringResource(R.string.settings_group_backup))
        if (hasLegacyHistory) add(stringResource(R.string.settings_group_legacy_archive))
        add(stringResource(R.string.settings_group_protection))
    }
    val groups = buildList {
        add(
            listOfNotNull(
                if (isLocalToolsInstalled && !AuthPreferences.currentRemoteMode) {
                    SettingsRowItem(
                        DsRoundedIcons.BackupRestore,
                        c.info,
                        stringResource(SettingsSection.BACKUPS.titleRes)
                    ) { onNavigate(SettingsSection.BACKUPS) }
                } else null,
                SettingsRowItem(
                    DsRoundedIcons.History,
                    c.info,
                    stringResource(SettingsSection.PROJECT_CHECKPOINTS.titleRes),
                    value = when (checkpointSettings?.mode) {
                        ai.antigem.data.checkpoint.CheckpointSettings.MODE_SELECTED -> stringResource(R.string.settings_chosen_projects)
                        ai.antigem.data.checkpoint.CheckpointSettings.MODE_ALL -> stringResource(R.string.claude_settings_screen_all_projects)
                        null -> null
                        else -> stringResource(R.string.settings_off)
                    },
                    valueColor = if (checkpointSettings?.isOn == true) QuotaGreen else null
                ) { onNavigate(SettingsSection.PROJECT_CHECKPOINTS) }
            )
        )
        if (hasLegacyHistory) {
            add(
                listOf(
                    SettingsRowItem(
                        DsRoundedIcons.History,
                        c.accentAlt,
                        stringResource(SettingsSection.AGENT_HISTORY.titleRes)
                    ) { onNavigate(SettingsSection.AGENT_HISTORY) }
                )
            )
        }
        add(
            listOf(
                SettingsRowItem(
                    DsRoundedIcons.Storage,
                    c.info,
                    stringResource(SettingsSection.STORAGE_MANAGEMENT.titleRes)
                ) { onNavigate(SettingsSection.STORAGE_MANAGEMENT) },
                SettingsRowItem(
                    DsRoundedIcons.Security,
                    c.success,
                    stringResource(SettingsSection.DATA_PROTECTION.titleRes)
                ) { onNavigate(SettingsSection.DATA_PROTECTION) }
            )
        )
    }
    val headerHeight = LocalPageHeaderHeight.current
    val groupSpacing = AgclioDesign.spacing.xxl
    SettingsRowList(
        cardBg = cardBg,
        groupLabels = groupLabels,
        groups = groups,
        header = if (headerHeight > 0.dp) {
            { Spacer(Modifier.height((headerHeight - groupSpacing).coerceAtLeast(0.dp))) }
        } else null
    )
}
