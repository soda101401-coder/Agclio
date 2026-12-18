package ai.antigem.ui.settings

import ai.antigem.ui.designsystem.LocalPageHeaderHeight
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.runtime.collectAsState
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
import ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsHairlineDivider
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
import ai.antigem.theme.SettingsGlyphTone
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
import androidx.compose.runtime.saveable.rememberSaveable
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
import ai.antigem.ui.designsystem.DsSegmentedContent

/** Settings → 聊天：消息显示、上下文指示器位置、工作区分组与通知反馈。 */
@Composable
internal fun ChatSettingsScreen(
    authPrefs: AuthPreferences,
    cardBg: Color
) {
    val context = LocalContext.current
    remember { ModelGroupPrefs.init(context) }
    LaunchedEffect(context) {
        ai.antigem.data.preferences.ChatNavStylePrefs.ensureInit(context)
    }
    val contextPosition by ai.antigem.data.preferences.ChatNavStylePrefs.contextPosition.collectAsStateWithLifecycle()
    val capsuleLongPress by ai.antigem.data.preferences.ChatNavStylePrefs.longPressAction.collectAsStateWithLifecycle()
    val workspaceLayoutMode by ai.antigem.data.preferences.ChatNavStylePrefs.workspaceLayoutMode.collectAsStateWithLifecycle()
    val showModelQuota by authPrefs.showModelQuota.collectAsStateWithLifecycle(initialValue = true)
    val showContextUsage by authPrefs.showContextUsage.collectAsStateWithLifecycle(initialValue = true)
    val pillWindow by ModelGroupPrefs.pillWindow(QuotaAgent.AGY).collectAsStateWithLifecycle()
    val completedToolFoldMinimum by authPrefs.completedToolFoldMinimum.collectAsStateWithLifecycle(initialValue = 0)
    val groupChatsByWorkspace by authPrefs.groupChatsByWorkspace.collectAsStateWithLifecycle(initialValue = false)

    var expandedSelector by rememberSaveable { mutableStateOf<String?>(null) }
    fun toggleSelector(id: String) {
        expandedSelector = if (expandedSelector == id) null else id
    }

    val quotaWindowOptions = listOf(
        DsSegmentOption(QuotaPillWindow.FIVE_HOUR, stringResource(R.string.agclio_chat_quota_5h)),
        DsSegmentOption(QuotaPillWindow.WEEKLY, stringResource(R.string.agclio_chat_quota_7d))
    )
    val contextPositionOptions = listOf(
        DsSegmentOption(ai.antigem.data.preferences.ContextIndicatorPosition.TOP_CAPSULE, stringResource(R.string.agclio_context_position_capsule)),
        DsSegmentOption(ai.antigem.data.preferences.ContextIndicatorPosition.COMPOSER_TOP, stringResource(R.string.agclio_context_position_upper)),
        DsSegmentOption(ai.antigem.data.preferences.ContextIndicatorPosition.COMPOSER_BOTTOM, stringResource(R.string.agclio_context_position_bottom))
    )
    val capsuleLongPressOptions = listOf(
        DsSegmentOption(ai.antigem.data.preferences.CapsuleLongPressAction.CONTEXT, stringResource(R.string.agclio_capsule_action_context)),
        DsSegmentOption(ai.antigem.data.preferences.CapsuleLongPressAction.MODEL, stringResource(R.string.agclio_capsule_action_model))
    )
    val workspaceLayoutOptions = listOf(
        DsSegmentOption(ai.antigem.data.preferences.ChatWorkspaceLayoutMode.BOTTOM_CAPSULES_WITH_ISLAND, stringResource(R.string.agclio_workspace_layout_island)),
        DsSegmentOption(ai.antigem.data.preferences.ChatWorkspaceLayoutMode.TOP_WORKSPACE_WITH_COMPOSER_CARD, stringResource(R.string.agclio_workspace_layout_top_card))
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
                        1 -> ChatExpandableSelectorRow(
                            title = stringResource(R.string.agclio_chat_quota_window),
                            options = quotaWindowOptions,
                            selected = pillWindow,
                            expanded = expandedSelector == "quotaWindow",
                            onToggle = { toggleSelector("quotaWindow") },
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
                        else -> DsAnchoredChoiceRow(
                            title = stringResource(R.string.agclio_ui_fold_tool_steps),
                            options = (listOf(0) + (2..10)).map {
                                DsSegmentOption(
                                    it,
                                    if (it == 0) stringResource(R.string.agclio_ui_off)
                                    else stringResource(R.string.agclio_ui_fold_from_steps, it)
                                )
                            },
                            selected = completedToolFoldMinimum,
                            onSelect = { min -> settingsWriteScope.launch { authPrefs.saveCompletedToolFoldMinimum(min) } }
                        )
                    }
                }

                DsSettingsGroup(3, containerColor = cardBg) { index ->
                    when (index) {
                        0 -> ChatExpandableSelectorRow(
                            title = stringResource(R.string.agclio_context_position),
                            options = contextPositionOptions,
                            selected = contextPosition,
                            expanded = expandedSelector == "contextPosition",
                            onToggle = { toggleSelector("contextPosition") },
                            onSelect = { ai.antigem.data.preferences.ChatNavStylePrefs.setContextPosition(context, it) }
                        )
                        1 -> {
                            val showDoubleTapHint =
                                capsuleLongPress == ai.antigem.data.preferences.CapsuleLongPressAction.MODEL &&
                                    contextPosition == ai.antigem.data.preferences.ContextIndicatorPosition.TOP_CAPSULE
                            ChatExpandableSelectorRow(
                                title = stringResource(R.string.agclio_capsule_long_press),
                                subtitle = if (showDoubleTapHint) stringResource(R.string.agclio_capsule_double_tap_hint) else null,
                                options = capsuleLongPressOptions,
                                selected = capsuleLongPress,
                                expanded = expandedSelector == "capsuleLongPress",
                                onToggle = { toggleSelector("capsuleLongPress") },
                                onSelect = { ai.antigem.data.preferences.ChatNavStylePrefs.setLongPressAction(context, it) }
                            )
                        }
                        else -> ChatExpandableSelectorRow(
                            title = stringResource(R.string.agclio_workspace_layout_mode),
                            options = workspaceLayoutOptions,
                            selected = workspaceLayoutMode,
                            expanded = expandedSelector == "workspaceLayoutMode",
                            onToggle = { toggleSelector("workspaceLayoutMode") },
                            onSelect = { ai.antigem.data.preferences.ChatNavStylePrefs.setWorkspaceLayoutMode(context, it) }
                        )
                    }
                }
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
}

@Composable
private fun <T> ChatExpandableSelectorRow(
    title: String,
    options: List<DsSegmentOption<T>>,
    selected: T,
    expanded: Boolean,
    onToggle: () -> Unit,
    onSelect: (T) -> Unit,
    subtitle: String? = null
) {
    val selectedLabel = options.firstOrNull { it.value == selected }?.label.orEmpty()
    Column(modifier = Modifier.fillMaxWidth()) {
        DsSettingsRow(
            title = title,
            subtitle = subtitle,
            trailingText = selectedLabel,
            expanded = expanded,
            onClick = onToggle
        )
        DsExpandableContent(expanded = expanded) {
            DsHairlineDivider(modifier = Modifier.padding(horizontal = AgclioDesign.spacing.lg))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        start = AgclioDesign.spacing.lg,
                        end = AgclioDesign.spacing.lg,
                        top = AgclioDesign.spacing.md,
                        bottom = AgclioDesign.spacing.lg
                    ),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
            ) {
                DsAdaptiveSlidingSelector(
                    options = options,
                    selected = selected,
                    onSelect = onSelect,
                    modifier = Modifier.fillMaxWidth(),
                    style = DsSlidingSelectorStyle.HighContrast
                )
            }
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
                        "已获得焦点权限或 Shizuku 通道，开启后使用澎湃自定义卡片（失败自动回退安卓原生）"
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

/** Settings → 扩展：整体「发现广场」与「已安装 · 设置」双分段，顶栏「+」展开外部添加大卡片。 */
@Composable
internal fun ExtensionsMenuScreen(
    mcpManager: ai.antigem.data.agent.agy.AgyMcpManager,
    cardBg: Color,
    claude: ai.antigem.data.agent.claude.ClaudeConfigManager?,
    codex: ai.antigem.data.agent.codex.CodexChatBackend?,
    openCode: ai.antigem.data.agent.opencode.OpenCodeChatBackend?,
    enabledAgents: Set<ai.antigem.domain.model.AgentKind>,
    dsh: ai.antigem.data.agent.dsh.DshChatBackend? = null,
    onOpenPlugins: (ai.antigem.domain.model.AgentKind) -> Unit,
    onOpenCodexSource: (ai.antigem.ui.codex.CodexPluginEntry.Source) -> Unit,
    openInstalled: Boolean = false
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var selectedTab by rememberSaveable { mutableStateOf(if (openInstalled) 1 else 0) }
    val runtime by remember(context) { ai.antigem.data.local.RuntimeEnvironments.observeCurrent(context) }
        .collectAsState(initial = ai.antigem.data.local.RuntimeEnvironments.current(context))
    val auth = remember(context) { ai.antigem.data.preferences.AuthPreferences.getInstance(context) }
    val remote by remember(auth) { auth.observeRemoteMode() }
        .collectAsState(initial = ai.antigem.data.preferences.AuthPreferences.currentRemoteMode)
    val endpoint by auth.agyBridgeHttpUrl
        .collectAsState(initial = ai.antigem.data.preferences.AuthPreferences.currentBridgeHttpUrl)
    val hubUrl by auth.agyHubUrl
        .collectAsState(initial = ai.antigem.data.preferences.AuthPreferences.currentHubUrl)
    val codexRemote = ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint(remote, endpoint, hubUrl)
    val openCodexSource = { source: String ->
        onOpenCodexSource(ai.antigem.ui.codex.CodexPluginEntry.Source(source, runtime.id, codexRemote, endpoint))
    }
    val skillsTarget = remember(runtime.id, remote, endpoint) {
        ai.antigem.data.skills.AgentSkillsClient.Target(
            runtimeId = if (remote) null else runtime.id,
            remoteUrl = if (remote) endpoint.trimEnd('/') else null
        )
    }
    androidx.compose.runtime.key(skillsTarget, enabledAgents) {
        var mcpRevision by remember { androidx.compose.runtime.mutableIntStateOf(0) }
        var skillsRevision by remember { androidx.compose.runtime.mutableIntStateOf(0) }
        var skillInstallSheet by remember {
            mutableStateOf<ai.antigem.ui.settings.marketplace.SkillsInstallSheetRequest?>(null)
        }
        val sharedMcpManager = remember(context, mcpManager, claude, codex, openCode, enabledAgents, dsh) {
            ai.antigem.data.agent.extensions.SharedMcpManager(
                context, mcpManager, claude, codex, openCode, enabledAgents, dsh
            )
        }
        val c = AppColors
        var addCardOpen by rememberSaveable { mutableStateOf(false) }
        SettingsTopBarActions {
            ai.antigem.ui.settings.marketplace.ExtensionsTopBarAddButton(
                open = addCardOpen,
                onToggle = { addCardOpen = !addCardOpen }
            )
        }

        SettingsPageBody {
            ai.antigem.ui.settings.marketplace.ExternalExtensionAddCard(
                visible = addCardOpen,
                skillsTarget = skillsTarget,
                mcpManager = sharedMcpManager,
                claude = claude,
                codexAvailable = codex != null,
                enabledAgents = enabledAgents,
                onOpenCodexSource = openCodexSource,
                onDismiss = { addCardOpen = false },
                onMcpAdded = { mcpRevision++; selectedTab = 1 },
                onInspectSkillRepo = { title, repo ->
                    skillInstallSheet = ai.antigem.ui.settings.marketplace.SkillsInstallSheetRequest(title, repo)
                }
            )
            DsAdaptiveSlidingSelector(
                options = listOf(
                    DsSegmentOption(0, stringResource(R.string.ext_plaza_tab_title)),
                    DsSegmentOption(1, stringResource(R.string.ext_plaza_installed_tab_title))
                ),
                selected = selectedTab,
                onSelect = { selectedTab = it },
                style = DsSlidingSelectorStyle.HighContrast
            )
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
                        ai.antigem.ui.settings.marketplace.UnifiedExtensionsPlaza(
                            mcpManager = sharedMcpManager,
                            claude = claude,
                            codexAvailable = codex != null,
                            openCode = openCode,
                            enabledAgents = enabledAgents,
                            dsh = dsh,
                            skillsTarget = skillsTarget,
                            onInspectSkillRepo = { skillInstallSheet = it },
                            onOpenPlugins = onOpenPlugins,
                            onOpenCodexSource = openCodexSource,
                            onNavigateToInstalled = { selectedTab = 1 }
                        )
                    } else {
                        SettingsSectionFooter(stringResource(R.string.agclio_extensions_scope))
                        SharedMcpContent(mcpManager, claude, codex, openCode, enabledAgents, dsh, mcpRevision)
                        SettingsSection(
                            title = stringResource(R.string.settings_shared_skills_title)
                        ) {
                            AgentSkillsContent(null, c.primary, showAdd = false, showInstalled = true, inventoryRevision = skillsRevision)
                        }
                    }
                }
            }
        }

        skillInstallSheet?.let { req ->
            ai.antigem.ui.settings.marketplace.SkillsRepoInstallBottomSheet(
                request = req,
                skillsTarget = skillsTarget,
                onDismiss = { skillInstallSheet = null },
                onInstalled = { count ->
                    ai.antigem.ui.settings.marketplace.plazaToast(
                        context.getString(R.string.ext_plaza_skills_installed_toast, count),
                        ok = true
                    )
                    skillInstallSheet = null
                    skillsRevision++
                    selectedTab = 1
                }
            )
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
                        stringResource(SettingsSection.BACKUPS.titleRes),
                        glyphTone = SettingsGlyphTone.DATA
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
                    valueColor = if (checkpointSettings?.isOn == true) QuotaGreen else null,
                    glyphTone = SettingsGlyphTone.DATA
                ) { onNavigate(SettingsSection.PROJECT_CHECKPOINTS) }
            )
        )
        if (hasLegacyHistory) {
            add(
                listOf(
                    SettingsRowItem(
                        DsRoundedIcons.History,
                        c.accentAlt,
                        stringResource(SettingsSection.AGENT_HISTORY.titleRes),
                        glyphTone = SettingsGlyphTone.DATA
                    ) { onNavigate(SettingsSection.AGENT_HISTORY) }
                )
            )
        }
        add(
            listOf(
                SettingsRowItem(
                    DsRoundedIcons.Storage,
                    c.info,
                    stringResource(SettingsSection.STORAGE_MANAGEMENT.titleRes),
                    glyphTone = SettingsGlyphTone.DATA
                ) { onNavigate(SettingsSection.STORAGE_MANAGEMENT) },
                SettingsRowItem(
                    DsRoundedIcons.Security,
                    c.success,
                    stringResource(SettingsSection.DATA_PROTECTION.titleRes),
                    glyphTone = SettingsGlyphTone.SYSTEM
                ) { onNavigate(SettingsSection.DATA_PROTECTION) }
            )
        )
    }
    val headerHeight = LocalPageHeaderHeight.current
    val groupSpacing = SettingsDesign.GroupSpacing
    SettingsRowList(
        cardBg = cardBg,
        horizontalPadding = AgclioDesign.spacing.screenHorizontal,
        verticalPadding = AgclioDesign.spacing.md,
        groupSpacing = groupSpacing,
        groupLabels = groupLabels,
        groups = groups,
        header = if (headerHeight > 0.dp) {
            { Spacer(Modifier.height((headerHeight - groupSpacing).coerceAtLeast(0.dp))) }
        } else null
    )
}
