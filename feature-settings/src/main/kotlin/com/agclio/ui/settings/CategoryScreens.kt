package com.agclio.ui.settings

import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.lifecycle.compose.collectAsStateWithLifecycle


import com.agclio.ui.designsystem.DsRoundedIcons

import com.agclio.ui.designsystem.DsSettingsGroup
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsOptionRow
import com.agclio.ui.designsystem.DsSegmentOption
import com.agclio.ui.designsystem.DsSelectionSheet

import com.agclio.core.resources.R
import com.agclio.data.agent.ChatCompletionMonitor
import com.agclio.data.preferences.AuthPreferences
import com.agclio.domain.model.ModelGroupPrefs
import com.agclio.domain.model.QuotaAgent
import com.agclio.domain.model.QuotaPillWindow
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppColors
import com.agclio.theme.QuotaGreen
import com.agclio.ui.components.bouncyVerticalScroll
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsSwitch
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.launch

/** Settings → 聊天：消息显示、上下文指示器位置、工作区分组与通知反馈。 */
@Composable
internal fun ChatSettingsScreen(
    authPrefs: AuthPreferences,
    cardBg: Color
) {
    val context = LocalContext.current
    remember { ModelGroupPrefs.init(context) }
    LaunchedEffect(context) {
        com.agclio.data.preferences.ChatNavStylePrefs.ensureInit(context)
    }
    val contextPosition by com.agclio.data.preferences.ChatNavStylePrefs.contextPosition.collectAsStateWithLifecycle()
    val capsuleLongPress by com.agclio.data.preferences.ChatNavStylePrefs.longPressAction.collectAsStateWithLifecycle()
    val workspaceLayoutMode by com.agclio.data.preferences.ChatNavStylePrefs.workspaceLayoutMode.collectAsStateWithLifecycle()
    val showModelQuota by authPrefs.showModelQuota.collectAsStateWithLifecycle(initialValue = true)
    val showContextUsage by authPrefs.showContextUsage.collectAsStateWithLifecycle(initialValue = true)
    val pillWindow by ModelGroupPrefs.pillWindow(QuotaAgent.AGY).collectAsStateWithLifecycle()
    val completedToolFoldMinimum by authPrefs.completedToolFoldMinimum.collectAsStateWithLifecycle(initialValue = 0)
    val groupChatsByWorkspace by authPrefs.groupChatsByWorkspace.collectAsStateWithLifecycle(initialValue = false)
    var showToolFoldPicker by remember { mutableStateOf(false) }
    val toolFoldTitle = stringResource(R.string.agclio_ui_fold_tool_steps)
    val toolFoldOptions = (listOf(0) + (2..10)).map {
        DsSegmentOption(
            it,
            if (it == 0) stringResource(R.string.agclio_ui_off)
            else stringResource(R.string.agclio_ui_fold_from_steps, it)
        )
    }
    val selectedToolFoldOption = toolFoldOptions.firstOrNull { it.value == completedToolFoldMinimum }

    val quotaWindowOptions = listOf(
        DsSegmentOption(QuotaPillWindow.FIVE_HOUR, stringResource(R.string.agclio_chat_quota_5h)),
        DsSegmentOption(QuotaPillWindow.WEEKLY, stringResource(R.string.agclio_chat_quota_7d))
    )
    val contextPositionOptions = listOf(
        DsSegmentOption(com.agclio.data.preferences.ContextIndicatorPosition.TOP_CAPSULE, stringResource(R.string.agclio_context_position_capsule)),
        DsSegmentOption(com.agclio.data.preferences.ContextIndicatorPosition.COMPOSER_TOP, stringResource(R.string.agclio_context_position_upper)),
        DsSegmentOption(com.agclio.data.preferences.ContextIndicatorPosition.COMPOSER_BOTTOM, stringResource(R.string.agclio_context_position_bottom))
    )
    val capsuleLongPressOptions = listOf(
        DsSegmentOption(com.agclio.data.preferences.CapsuleLongPressAction.CONTEXT, stringResource(R.string.agclio_capsule_action_context)),
        DsSegmentOption(com.agclio.data.preferences.CapsuleLongPressAction.MODEL, stringResource(R.string.agclio_capsule_action_model))
    )
    val workspaceLayoutOptions = listOf(
        DsSegmentOption(com.agclio.data.preferences.ChatWorkspaceLayoutMode.BOTTOM_CAPSULES_WITH_ISLAND, stringResource(R.string.agclio_workspace_layout_island)),
        DsSegmentOption(com.agclio.data.preferences.ChatWorkspaceLayoutMode.TOP_WORKSPACE_WITH_COMPOSER_CARD, stringResource(R.string.agclio_workspace_layout_top_card))
    )
    val quickControlPersistence by com.agclio.data.preferences.ChatDisplayPrefs.quickControlPersistence.collectAsStateWithLifecycle()
    val quickControlPersistenceOptions = listOf(
        DsSegmentOption(
            com.agclio.data.preferences.QuickControlPersistenceMode.PERSIST_DEFAULTS,
            stringResource(R.string.agclio_quick_control_persist_default),
        ),
        DsSegmentOption(
            com.agclio.data.preferences.QuickControlPersistenceMode.SESSION_ONLY,
            stringResource(R.string.agclio_quick_control_session_only),
        ),
    )

    SettingsPageBody {
        SettingsSection(title = stringResource(R.string.agclio_chat_display)) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
            ) {
                ChatMessageDisplaySettings(cardBg)
                DsSettingsGroup(if (showModelQuota) 4 else 3, containerColor = cardBg) { index ->
                    val item = if (!showModelQuota && index > 0) index + 1 else index
                    when (item) {
                        0 -> DsSettingsRow(
                            title = stringResource(R.string.agclio_chat_show_quota),
                            trailing = {
                                DsSwitch(showModelQuota, { enabled ->
                                    settingsWriteScope.launch { authPrefs.saveShowModelQuota(enabled) }
                                })
                            }
                        )
                        1 -> ChatInlineSelectorRow(
                            title = stringResource(R.string.agclio_chat_quota_window),
                            options = quotaWindowOptions,
                            selected = pillWindow,
                            onSelect = { win ->
                                ModelGroupPrefs.setPillWindow(QuotaAgent.AGY, win)
                                ModelGroupPrefs.setPillWindow(QuotaAgent.CLAUDE, win)
                            }
                        )
                        2 -> DsSettingsRow(
                            title = stringResource(R.string.agclio_chat_show_context_usage),
                            trailing = {
                                DsSwitch(showContextUsage, { enabled ->
                                    settingsWriteScope.launch { authPrefs.saveShowContextUsage(enabled) }
                                })
                            }
                        )
                        else -> DsSettingsRow(
                            title = toolFoldTitle,
                            trailingText = selectedToolFoldOption?.label,
                            showChevron = true,
                            onClick = { showToolFoldPicker = true },
                        )
                    }
                }

                DsSettingsGroup(3, containerColor = cardBg) { index ->
                    when (index) {
                        0 -> ChatInlineSelectorRow(
                            title = stringResource(R.string.agclio_context_position),
                            options = contextPositionOptions,
                            selected = contextPosition,
                            onSelect = { com.agclio.data.preferences.ChatNavStylePrefs.setContextPosition(context, it) }
                        )
                        1 -> {
                            val showDoubleTapHint =
                                capsuleLongPress == com.agclio.data.preferences.CapsuleLongPressAction.MODEL &&
                                    contextPosition == com.agclio.data.preferences.ContextIndicatorPosition.TOP_CAPSULE
                            ChatInlineSelectorRow(
                                title = stringResource(R.string.agclio_capsule_long_press),
                                subtitle = if (showDoubleTapHint) stringResource(R.string.agclio_capsule_double_tap_hint) else null,
                                options = capsuleLongPressOptions,
                                selected = capsuleLongPress,
                                onSelect = { com.agclio.data.preferences.ChatNavStylePrefs.setLongPressAction(context, it) }
                            )
                        }
                        else -> ChatInlineSelectorRow(
                            title = stringResource(R.string.agclio_workspace_layout_mode),
                            options = workspaceLayoutOptions,
                            selected = workspaceLayoutMode,
                            onSelect = { com.agclio.data.preferences.ChatNavStylePrefs.setWorkspaceLayoutMode(context, it) }
                        )
                    }
                }
            }
        }

        SettingsSection(
            title = stringResource(R.string.agclio_quick_control_scope_section),
            footer = stringResource(
                if (quickControlPersistence == com.agclio.data.preferences.QuickControlPersistenceMode.PERSIST_DEFAULTS)
                    R.string.agclio_quick_control_persist_default_summary
                else
                    R.string.agclio_quick_control_session_only_summary
            ),
        ) {
            DsSettingsGroup(1, containerColor = cardBg) {
                ChatInlineSelectorRow(
                    title = stringResource(R.string.agclio_quick_control_scope_title),
                    options = quickControlPersistenceOptions,
                    selected = quickControlPersistence,
                    onSelect = com.agclio.data.preferences.ChatDisplayPrefs::setQuickControlPersistence,
                )
            }
        }

        SettingsSection(title = stringResource(R.string.agclio_chat_history)) {
            DsSettingsGroup(1, containerColor = cardBg) {
                DsSettingsRow(
                    title = stringResource(R.string.agclio_chat_group_workspace),
                    trailing = {
                        DsSwitch(groupChatsByWorkspace, { enabled ->
                            settingsWriteScope.launch { authPrefs.saveGroupChatsByWorkspace(enabled) }
                        })
                    }
                )
            }
        }

        SettingsSection(title = stringResource(R.string.settings_section_notifications_title)) {
            NotificationsSettingsGroup(cardBg)
        }
    }
    if (showToolFoldPicker) {
        DsSelectionSheet(
            title = toolFoldTitle,
            items = toolFoldOptions,
            selectedItem = selectedToolFoldOption,
            itemLabel = { it.label },
            itemKey = { it.value },
            onSelect = { option ->
                settingsWriteScope.launch { authPrefs.saveCompletedToolFoldMinimum(option.value) }
            },
            onDismiss = { showToolFoldPicker = false },
            searchPlaceholder = stringResource(R.string.agclio_settings_picker_search),
            clearSearchDescription = stringResource(R.string.custom_system_prompt_dialog_clear),
            emptyTitle = stringResource(R.string.agclio_settings_picker_empty),
        )
    }
}

@Composable
private fun <T> ChatInlineSelectorRow(
    title: String,
    options: List<DsSegmentOption<T>>,
    selected: T,
    onSelect: (T) -> Unit,
    subtitle: String? = null
) {
    DsOptionRow(
        title = title,
        options = options,
        selected = selected,
        onSelect = onSelect,
        subtitle = subtitle
    )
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
    DsSettingsGroup(rowCount, containerColor = cardBg, dividerStartIndent = 54.dp) { index ->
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
                    title = "澎湃灵动岛",
                    subtitle = if (xiaomiFocusAuthorized) {
                        "已获得权限，开启后使用澎湃自定义卡片，失败时自动回退原生"
                    } else {
                        "需系统焦点权限或授权 Shizuku 通道；未授权或阻断失败时自动回退安卓原生"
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
                        runCatching { context.startActivity(intent) }
                    }
                )
            }
        }
    }

    if (showXiaomiFocusHint) {
        com.agclio.ui.designsystem.DsConfirmDialog(
            title = "开启焦点通知",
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
