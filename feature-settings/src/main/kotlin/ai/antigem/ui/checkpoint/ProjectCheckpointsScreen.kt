package ai.antigem.ui.checkpoint

import ai.antigem.ui.designsystem.DsActivityIndicator
import ai.antigem.ui.designsystem.DsOptionRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSegmentOption

import ai.antigem.core.resources.R
import ai.antigem.ui.settings.GroupedSettingsSurface
import ai.antigem.ui.settings.SettingsSectionFooter
import ai.antigem.ui.settings.SettingsTopBar
import ai.antigem.ui.settings.SettingsSwitch
import ai.antigem.ui.settings.SettingsDesign
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.History
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.checkpoint.CheckpointProjectInfo
import ai.antigem.data.checkpoint.CheckpointProjectState
import ai.antigem.data.checkpoint.CheckpointSettings
import ai.antigem.data.checkpoint.CheckpointSummary
import ai.antigem.data.checkpoint.ProjectCheckpoints
import ai.antigem.theme.AppColors
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.ui.components.label
import ai.antigem.ui.components.observedCheckpointStorageScope
import ai.antigem.ui.designsystem.DsMetricTileData
import ai.antigem.ui.designsystem.DsMetricTileRow
import ai.antigem.ui.designsystem.DsStatusHeroCard
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsCheckbox
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsTopBar
import ai.antigem.ui.designsystem.DsTopBarActionCapsule
import ai.antigem.ui.designsystem.DsTopBarCapsuleAction
import ai.antigem.ui.designsystem.DsLoadingRow
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsEmptyStateKind
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsAction
import ai.antigem.ui.designsystem.DsJoinedActionPair
import ai.antigem.ui.designsystem.DsPageFrame
import ai.antigem.ui.designsystem.LocalPageHeaderHeight
import ai.antigem.ui.designsystem.dsGroupedCanvasColor
import ai.antigem.ui.designsystem.DsChoiceRow
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSectionHeader
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ai.antigem.ui.designsystem.DsSelectionCheck
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected

/**
 * Settings → Project checkpoints: on / off / per project, how long checkpoints are kept, and every project's
 * checkpoints (space used, history with restore, clean up, delete).
 */
@Composable
fun ProjectCheckpointsScreen(onBack: () -> Unit, showHeader: Boolean = true) {
    var refresh by remember { mutableIntStateOf(0) }
    // A retry must recapture HOME even when the selected distro has not changed.
    val storage = key(refresh) { observedCheckpointStorageScope() }
    key(storage) {
        ProjectCheckpointsScopedScreen(storage, refresh, onRetry = { refresh++ }, onBack = onBack, showHeader = showHeader)
    }
}

@Composable
private fun ProjectCheckpointsScopedScreen(
    storage: String,
    refresh: Int,
    onRetry: () -> Unit,
    onBack: () -> Unit,
    showHeader: Boolean = true
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val settings by ProjectCheckpoints.settings.collectAsStateWithLifecycle()
    val changes by ProjectCheckpoints.changes.collectAsStateWithLifecycle()
    var projects by remember { mutableStateOf<List<CheckpointProjectInfo>?>(null) }
    var settingsError by remember { mutableStateOf<String?>(null) }
    var projectsError by remember { mutableStateOf<String?>(null) }
    var settingsLoading by remember { mutableStateOf(true) }
    var managing by remember { mutableStateOf(false) }
    var historyFor by remember { mutableStateOf<CheckpointProjectInfo?>(null) }
    var cleanFor by remember { mutableStateOf<CheckpointProjectInfo?>(null) }
    var deleteAllFor by remember { mutableStateOf<CheckpointProjectInfo?>(null) }

    LaunchedEffect(storage, refresh) {
        settingsLoading = true
        settingsError = null
        val result = ProjectCheckpoints.refreshSettings(storage)
        ensureActive()
        result.onFailure { settingsError = it.message ?: "无法读取检查点设置" }
        settingsLoading = false
    }
    LaunchedEffect(storage, changes, refresh) {
        projects = null
        projectsError = null
        val result = ProjectCheckpoints.projects(storage)
        ensureActive()
        result.fold({ projects = it }, { projectsError = it.message ?: "桥接服务没有响应" })
    }

    val overviewScroll = rememberScrollState()
    val manageScroll = rememberScrollState()
    val openHistory = historyFor
    if (openHistory != null) {
        BackHandler { historyFor = null }
        CheckpointHistory(project = openHistory, storage = storage, onBack = { historyFor = null }, onClean = { cleanFor = openHistory }, onDeleteAll = { deleteAllFor = openHistory })
    } else {
        val s = settings.takeIf { !settingsLoading && settingsError == null && storage == ProjectCheckpoints.storageScope() }
        val muted = MaterialTheme.colorScheme.onSurfaceVariant
        val leavePage: () -> Unit = {
            if (managing) managing = false else onBack()
        }
        BackHandler(enabled = managing, onBack = leavePage)
        val activeScroll = if (managing) manageScroll else overviewScroll
        val content: @Composable () -> Unit = {
            Column(
                Modifier.fillMaxSize()
                    .bouncyVerticalScroll(activeScroll)
                    .navigationBarsPadding()
                    .padding(top = if (showHeader) LocalPageHeaderHeight.current else 0.dp)
                    .padding(SettingsDesign.PageGutter)
            ) {
                if (!showHeader && managing) {
                    Row(
                        Modifier.fillMaxWidth().padding(bottom = AgclioDesign.spacing.sm),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                    ) {
                        DsIconButton(
                            icon = DsRoundedIcons.Back,
                            label = stringResource(R.string.agent_approval_panel_back),
                            onClick = { managing = false }
                        )
                        Text(
                            text = stringResource(R.string.settings_checkpoint_manage),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
                val mode = s?.mode ?: CheckpointSettings.MODE_OFF
                if (!managing) {
                    Column(
                        Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 4.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Box(
                            Modifier.clip(RoundedCornerShape(AgclioDesign.radii.lg))
                                .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
                        ) {
                            Icon(DsRoundedIcons.History, null, Modifier.padding(14.dp).size(28.dp))
                        }
                        Text(stringResource(R.string.settings_checkpoint_restore_title), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                        Text(stringResource(R.string.workspace_checkpoint_intro), style = MaterialTheme.typography.bodyMedium,
                            color = muted, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                    }

                    if (s != null || projects != null) {
                        val projectList = projects.orEmpty()
                        val totalCount = projectList.sumOf { it.count }
                        val totalBytes = projectList.sumOf { it.sizeBytes }
                        val enabledProjectsCount = projectList.count { it.tracked }
                        val modeLabel = when (mode) {
                            CheckpointSettings.MODE_ALL -> stringResource(R.string.workspace_checkpoint_all)
                            CheckpointSettings.MODE_SELECTED -> stringResource(R.string.workspace_checkpoint_selected)
                            else -> stringResource(R.string.workspace_checkpoint_off)
                        }
                        val checkpointTone = when {
                            mode == CheckpointSettings.MODE_OFF -> DsStatusTone.NEUTRAL
                            enabledProjectsCount > 0 || mode == CheckpointSettings.MODE_ALL -> DsStatusTone.SUCCESS
                            else -> DsStatusTone.WARNING
                        }
                        val unlimitedLabel = stringResource(R.string.status_card_checkpoint_unlimited)
                        val limitsText = s?.let {
                            val projCap = if (it.maxProjectMb <= 0) unlimitedLabel else "${it.maxProjectMb} MB"
                            "$projCap / ${it.maxFileMb} MB"
                        } ?: "—"
                        val checkpointMetrics = listOf(
                            DsMetricTileData(
                                label = stringResource(R.string.status_card_checkpoint_count),
                                value = if (projects != null) totalCount.toString() else "—"
                            ),
                            DsMetricTileData(
                                label = stringResource(R.string.status_card_checkpoint_storage_used),
                                value = if (projects != null) formatBytes(totalBytes) else "—"
                            ),
                            DsMetricTileData(
                                label = stringResource(R.string.status_card_checkpoint_enabled_projects),
                                value = if (projects != null) "$enabledProjectsCount/${projectList.size}" else "—",
                                tone = if (enabledProjectsCount > 0) DsStatusTone.SUCCESS else DsStatusTone.NEUTRAL
                            ),
                            DsMetricTileData(
                                label = stringResource(R.string.status_card_checkpoint_limits),
                                value = limitsText
                            )
                        )
                        Spacer(Modifier.height(AgclioDesign.spacing.lg))
                        DsStatusHeroCard(
                            title = modeLabel,
                            statusLabel = if (projects != null && mode != CheckpointSettings.MODE_OFF) {
                                stringResource(R.string.status_card_checkpoint_enabled_badge, enabledProjectsCount)
                            } else null,
                            tone = checkpointTone,
                            lifecycleDot = mode != CheckpointSettings.MODE_OFF
                        ) {
                            DsMetricTileRow(items = checkpointMetrics)
                        }
                    }

                    SectionLabel(stringResource(R.string.workspace_checkpoint_heading))
                    val policies = listOf(
                        Triple(CheckpointSettings.MODE_OFF, stringResource(R.string.workspace_checkpoint_off), stringResource(R.string.workspace_checkpoint_off_summary)),
                        Triple(CheckpointSettings.MODE_SELECTED, stringResource(R.string.workspace_checkpoint_selected), stringResource(R.string.workspace_checkpoint_selected_summary)),
                        Triple(CheckpointSettings.MODE_ALL, stringResource(R.string.workspace_checkpoint_all), stringResource(R.string.workspace_checkpoint_all_summary))
                    )
                    if (s != null) {
                        val currentPolicy = policies.firstOrNull { it.first == mode } ?: policies.first()
                        DsSettingsGroup(
                            count = policies.size,
                            modifier = Modifier.selectableGroup(),
                            dividerStartIndent = 54.dp
                        ) { index ->
                            val option = policies[index]
                            val isSelected = option == currentPolicy
                            DsSettingsRow(
                                title = option.second,
                                icon = when (option.first) {
                                    CheckpointSettings.MODE_OFF -> DsRoundedIcons.Power
                                    CheckpointSettings.MODE_SELECTED -> DsRoundedIcons.Plan
                                    else -> DsRoundedIcons.BackupRestore
                                },
                                modifier = Modifier.semantics {
                                    role = Role.RadioButton
                                    selected = isSelected
                                },
                                trailing = {
                                    if (isSelected) DsSelectionCheck() else Spacer(Modifier.size(AgclioDesign.iconSizes.md))
                                },
                                onClick = {
                                    if (option.first != mode) scope.launch {
                                        ProjectCheckpoints.updateSettings(mode = option.first, storage = storage).onFailure(::toastError)
                                    }
                                }
                            )
                        }
                        SettingsSectionFooter(
                            "${currentPolicy.third}\n${stringResource(R.string.project_checkpoints_screen_checkpoints_work_in_git_projects_only_a)}"
                        )
                    } else {
                        SettingsSectionFooter(
                            stringResource(R.string.project_checkpoints_screen_checkpoints_work_in_git_projects_only_a)
                        )
                    }
                }
                if (settingsLoading && !managing) DsLoadingRow("正在读取检查点设置…")
                val visibleErrors = listOfNotNull(settingsError, projectsError.takeIf { managing })
                if (visibleErrors.isNotEmpty()) {
                    Spacer(Modifier.height(12.dp))
                    visibleErrors.distinct().forEach { Notice(DsRoundedIcons.Warning, AppColors.danger, it) }
                    DsButton(
                        text = stringResource(R.string.browser_screen_reload),
                        onClick = onRetry,
                        kind = DsButtonKind.TEXT
                    )
                }

                if (!managing && s != null) {
                    SectionLabel(stringResource(R.string.settings_checkpoint_retention))
                    val durationOptions = listOf(7, 30, 90).map { days ->
                        DsSegmentOption(days, pluralStringResource(R.plurals.project_checkpoints_days, days, days))
                    } + DsSegmentOption(0, stringResource(R.string.project_checkpoints_keep_indefinitely))
                    val unlimitedLabel = stringResource(R.string.status_card_checkpoint_unlimited)
                    val perChatOptions = listOf(
                        DsSegmentOption(50, "50"),
                        DsSegmentOption(100, "100"),
                        DsSegmentOption(200, "200"),
                        DsSegmentOption(0, unlimitedLabel)
                    )
                    val projectLimitOptions = listOf(
                        DsSegmentOption(200, "200 MB"),
                        DsSegmentOption(500, "500 MB"),
                        DsSegmentOption(1024, "1 GB"),
                        DsSegmentOption(2048, "2 GB"),
                        DsSegmentOption(0, unlimitedLabel)
                    )
                    val fileLimitOptions = listOf(
                        DsSegmentOption(5, "5 MB"),
                        DsSegmentOption(20, "20 MB"),
                        DsSegmentOption(50, "50 MB"),
                        DsSegmentOption(100, "100 MB")
                    )
                    val maxProjectLabel = projectLimitOptions.firstOrNull { it.value == s.maxProjectMb }?.label
                        ?: if (s.maxProjectMb <= 0) unlimitedLabel else "${s.maxProjectMb} MB"
                    val maxFileLabel = fileLimitOptions.firstOrNull { it.value == s.maxFileMb }?.label
                        ?: "${s.maxFileMb} MB"
                    DsGroupedCard {
                        Column(Modifier.padding(vertical = 2.dp)) {
                            DsOptionRow(
                                title = stringResource(R.string.settings_checkpoint_duration),
                                options = durationOptions,
                                selected = s.retentionDays,
                                onSelect = { if (it != s.retentionDays) scope.launch { ProjectCheckpoints.updateSettings(retentionDays = it, storage = storage).onFailure(::toastError) } }
                            )
                            DsHairlineDivider(Modifier.padding(horizontal = 16.dp))
                            DsOptionRow(
                                title = stringResource(R.string.settings_checkpoint_per_chat),
                                options = perChatOptions,
                                selected = s.maxPerChat,
                                onSelect = { if (it != s.maxPerChat) scope.launch { ProjectCheckpoints.updateSettings(maxPerChat = it, storage = storage).onFailure(::toastError) } }
                            )
                        }
                    }
                    SectionLabel(stringResource(R.string.settings_checkpoint_storage))
                    DsGroupedCard {
                        Column(Modifier.padding(vertical = 2.dp)) {
                            DsOptionRow(
                                title = stringResource(R.string.project_checkpoints_project_storage_limit),
                                options = projectLimitOptions,
                                selected = s.maxProjectMb,
                                selectedLabel = maxProjectLabel,
                                onSelect = { if (it != s.maxProjectMb) scope.launch { ProjectCheckpoints.updateSettings(maxProjectMb = it, storage = storage).onFailure(::toastError) } }
                            )
                            DsHairlineDivider(Modifier.padding(horizontal = 16.dp))
                            DsOptionRow(
                                title = stringResource(R.string.project_checkpoints_file_size_limit),
                                options = fileLimitOptions,
                                selected = s.maxFileMb,
                                selectedLabel = maxFileLabel,
                                onSelect = { if (it != s.maxFileMb) scope.launch { ProjectCheckpoints.updateSettings(maxFileMb = it, storage = storage).onFailure(::toastError) } }
                            )
                        }
                    }
                }

                if (!managing) {
                    Spacer(Modifier.height(SettingsDesign.GroupSpacing))
                    GroupedSettingsSurface(1) {
                        DsSettingsRow(
                            title = stringResource(R.string.settings_checkpoint_manage),
                            icon = DsRoundedIcons.Folder,
                            onClick = { managing = true }
                        )
                    }
                }

                if (managing) {
                    SectionLabel(stringResource(R.string.project_checkpoints_screen_projects_heading))
                    val list = projects
                    when {
                        projectsError != null -> Unit
                        list == null -> DsLoadingRow(stringResource(R.string.project_checkpoints_screen_loading), Modifier.padding(vertical = 12.dp))
                        list.isEmpty() -> DsEmptyState(icon = DsRoundedIcons.History, title = stringResource(R.string.project_checkpoints_screen_no_project_checkpoints),
                            subtitle = if (s == null) stringResource(R.string.project_checkpoints_screen_settings_unconfirmed)
                                else if (mode == CheckpointSettings.MODE_OFF) stringResource(R.string.project_checkpoints_screen_turn_checkpoints_on_above_then_start_a)
                                else stringResource(R.string.project_checkpoints_screen_no_project_has_checkpoints_yet_they_appear),
                            kind = DsEmptyStateKind.INLINE)
                        else -> GroupedSettingsSurface(list.size) { index ->
                            val p = list[index]
                            ProjectCard(
                                p = p,
                                mode = s?.mode,
                                onToggle = { on -> if (s != null) scope.launch { ProjectCheckpoints.setDecision(p.path, if (on) "on" else "off", storage).onFailure(::toastError) } },
                                onHistory = { historyFor = p },
                                onClean = { cleanFor = p },
                                onDeleteAll = { deleteAllFor = p }
                            )
                        }
                    }
                }

                if (!managing) {
                    var showNotes by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
                    Spacer(Modifier.height(SettingsDesign.GroupSpacing))
                    DsGroupedCard {
                        ai.antigem.ui.designsystem.DsDisclosureHeader(
                            title = stringResource(R.string.settings_checkpoint_how_it_works),
                            expanded = showNotes,
                            onToggle = { showNotes = !showNotes },
                        )
                        ai.antigem.ui.designsystem.DsExpandableContent(expanded = showNotes) {
                            Text(
                                text = stringResource(R.string.settings_checkpoint_notes_body),
                                style = AgclioDesign.typography.rowSubtitle,
                                color = muted,
                                modifier = Modifier.padding(
                                    start = AgclioDesign.spacing.lg,
                                    end = AgclioDesign.spacing.lg,
                                    bottom = AgclioDesign.spacing.md
                                )
                            )
                        }
                    }
                }
                Spacer(Modifier.height(24.dp))
            }
        }
        if (showHeader) {
            DsPageFrame(
                overlayHeader = true,
                containerColor = dsGroupedCanvasColor(),
                insets = WindowInsets.statusBars,
                header = {
                    SettingsTopBar(
                        stringResource(
                            if (managing) R.string.settings_checkpoint_manage
                            else R.string.settings_section_project_checkpoints_title
                        ),
                        onBack = leavePage
                    )
                }
            ) {
                content()
            }
        } else {
            content()
        }
    }

    cleanFor?.let { p ->
        CleanOldDialog(p, onDismiss = { cleanFor = null }) { days ->
            cleanFor = null
            scope.launch {
                ProjectCheckpoints.delete(p.path, olderThanDays = days, storage = storage).fold(
                    { r ->
                        val freed = formatBytes((r.sizeBefore - r.sizeAfter).coerceAtLeast(0))
                        AppToastHelper.showToast(context.resources.getQuantityString(
                            R.plurals.project_checkpoints_deleted, r.deleted, r.deleted, freed
                        ), ChatToastType.SUCCESS)
                    },
                    ::toastError
                )
            }
        }
    }
    deleteAllFor?.let { p ->
        var forget by remember(p.path) { mutableStateOf(false) }
        DsConfirmDialog(
            title = stringResource(R.string.project_checkpoints_screen_delete_all_checkpoints),
            message = stringResource(R.string.project_checkpoints_delete_all_body, p.name, formatBytes(p.sizeBytes)),
            confirmLabel = stringResource(R.string.browser_screen_delete_all),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onDismiss = { deleteAllFor = null },
            onConfirm = {
                deleteAllFor = null
                if (historyFor?.path == p.path) historyFor = null
                scope.launch {
                    ProjectCheckpoints.delete(p.path, all = true, forget = forget, storage = storage).fold(
                        { AppToastHelper.showToast(context.getString(
                            R.string.project_checkpoints_deleted_all, p.name
                        ), ChatToastType.SUCCESS) }, ::toastError
                    )
                }
            }
        ) {
            Row(
                Modifier.toggleable(value = forget, role = Role.Checkbox, onValueChange = { forget = it }),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                DsCheckbox(
                    checked = forget,
                    onCheckedChange = { forget = it },
                    modifier = Modifier
                        .focusProperties { canFocus = false }
                        .semantics { hideFromAccessibility() },
                )
                Text(stringResource(R.string.project_checkpoints_screen_also_forget_my_answer_for_this_project), fontSize = 13.5.sp)
            }
        }
    }
}

private fun toastError(e: Throwable) {
    AppToastHelper.showToast(e.message ?: "出错了", ChatToastType.ERROR)
}

@Composable
private fun SectionLabel(text: String) {
    Spacer(Modifier.height(SettingsDesign.GroupSpacing))
    DsSectionHeader(title = text)
    Spacer(Modifier.height(10.dp))
}

@Composable
private fun ProjectCard(
    p: CheckpointProjectInfo, mode: String?,
    onToggle: (Boolean) -> Unit, onHistory: () -> Unit, onClean: () -> Unit, onDeleteAll: () -> Unit
) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val color = when {
        !p.exists -> AppColors.danger
        mode == null || !p.isGit -> AppColors.warning
        p.tracked -> AppColors.success
        else -> muted
    }
    val issueStatus = when {
        !p.exists -> "找不到文件夹" to DsStatusTone.DANGER
        mode == null -> "检查点设置未确认" to DsStatusTone.WARNING
        !p.isGit -> "不是 git 仓库" to DsStatusTone.WARNING
        else -> null
    }
    val switchOn = when (mode) {
        CheckpointSettings.MODE_ALL -> p.decision != "off"
        else -> p.decision == "on"
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(AgclioDesign.spacing.cardPadding),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(color.copy(alpha = 0.13f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(DsRoundedIcons.Folder, null, tint = color, modifier = Modifier.size(18.dp))
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    p.name,
                    style = AgclioDesign.typography.rowTitle,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    p.path,
                    style = AgclioDesign.typography.rowSubtitle,
                    color = muted,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (mode != null) SettingsSwitch(checked = switchOn, enabled = mode != CheckpointSettings.MODE_OFF && p.exists, onCheckedChange = onToggle)
        }
        if (issueStatus != null || p.hasData) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)) {
                issueStatus?.let { (label, tone) ->
                    DsStatusPill(label = label, tone = tone)
                }
                if (p.hasData) Text(
                    "${p.count} 个检查点 · ${formatBytes(p.sizeBytes)}" +
                        if (p.lastTime > 0) " · ${formatCheckpointTime(p.lastTime)}" else "",
                    style = AgclioDesign.typography.rowSubtitle,
                    color = muted,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        if (!p.isGit && p.exists && mode != null && mode != CheckpointSettings.MODE_OFF) {
            Text(
                stringResource(R.string.project_checkpoints_screen_run_git_init_in_this_folder_to),
                style = AgclioDesign.typography.rowSubtitle,
                color = muted,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (p.hasData) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
            ) {
                DsJoinedActionPair(
                    first = DsAction(
                        label = stringResource(R.string.project_checkpoints_screen_history),
                        leadingIcon = DsRoundedIcons.History,
                        onClick = onHistory
                    ),
                    second = DsAction(
                        label = stringResource(R.string.project_checkpoints_screen_clean_old),
                        leadingIcon = DsRoundedIcons.ClearList,
                        onClick = onClean
                    ),
                    modifier = Modifier.weight(1f)
                )
                DsIconButton(
                    icon = DsRoundedIcons.Delete,
                    label = stringResource(R.string.browser_screen_delete_all),
                    tint = AppColors.danger,
                    onClick = onDeleteAll
                )
            }
        }
    }
}

@Composable
private fun CleanOldDialog(p: CheckpointProjectInfo, onDismiss: () -> Unit, onPick: (Int) -> Unit) {
    var days by remember { mutableIntStateOf(7) }
    DsConfirmDialog(
        title = stringResource(R.string.project_checkpoints_screen_clean_old_checkpoints),
        message = stringResource(R.string.project_checkpoints_screen_delete_the_checkpoints_of_older_than, p.name.toString()),
        confirmLabel = stringResource(R.string.browser_screen_delete),
        dismissLabel = stringResource(R.string.accounts_ui_cancel),
        destructive = true,
        onConfirm = { onPick(days) },
        onDismiss = onDismiss
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            DsOptionRow(
                title = stringResource(R.string.settings_checkpoint_duration),
                options = listOf(1, 3, 7, 30).map { d ->
                    DsSegmentOption(d, pluralStringResource(R.plurals.project_checkpoints_days, d, d))
                },
                selected = days,
                onSelect = { days = it }
            )
            Text(stringResource(R.string.project_checkpoints_screen_newer_checkpoints_stay_and_keep_working), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** One project's checkpoints, newest first: tap one to see what it would change and restore it (files only). */
@Composable
private fun CheckpointHistory(project: CheckpointProjectInfo, storage: String, onBack: () -> Unit, onClean: () -> Unit, onDeleteAll: () -> Unit) {
    val scope = rememberCoroutineScope()
    val changes by ProjectCheckpoints.changes.collectAsStateWithLifecycle()
    var items by remember { mutableStateOf<List<CheckpointSummary>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var open by remember { mutableStateOf<CheckpointSummary?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    LaunchedEffect(storage, project.path, changes, refresh) {
        error = null
        val result = ProjectCheckpoints.history(project.path, storage = storage)
        ensureActive()
        result.fold({ items = it }, { items = null; error = it.message ?: "无法读取检查点历史" })
    }
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    DsPageFrame(
        overlayHeader = true,
        containerColor = dsGroupedCanvasColor(),
        insets = WindowInsets.statusBars,
        header = {
            DsTopBar(
                title = project.name,
                navigationIcon = DsRoundedIcons.Back,
                navigationDescription = stringResource(R.string.agent_approval_panel_back),
                onNavigateBack = onBack,
                centerContent = {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(project.name, style = AgclioDesign.typography.pageTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            stringResource(R.string.project_checkpoints_screen_checkpoints, (items?.size ?: project.count).toString(), formatBytes(project.sizeBytes).toString()),
                            style = AgclioDesign.typography.rowSubtitle,
                            color = muted
                        )
                    }
                }
            ) {
                DsTopBarActionCapsule(
                    actions = listOf(
                        DsTopBarCapsuleAction(DsRoundedIcons.ClearList, stringResource(R.string.project_checkpoints_screen_clean_old), onClean),
                        DsTopBarCapsuleAction(DsRoundedIcons.Delete, stringResource(R.string.browser_screen_delete_all), onDeleteAll, tint = AppColors.danger)
                    )
                )
            }
        }
    ) {
        val headerHeight = LocalPageHeaderHeight.current
        val list = items
        if (list == null && error == null) {
            Column(Modifier.fillMaxSize().padding(top = headerHeight)) {
                Box(Modifier.fillMaxWidth().padding(30.dp), contentAlignment = Alignment.Center) { DsActivityIndicator(Modifier.size(22.dp), strokeWidth = 2.dp) }
            }
        } else if (error != null && list == null) {
            Column(Modifier.fillMaxSize().padding(top = headerHeight)) {
                Column(Modifier.padding(16.dp)) {
                    Notice(DsRoundedIcons.Warning, AppColors.danger, error!!)
                    DsButton(
                        text = stringResource(R.string.browser_screen_reload),
                        onClick = { refresh++ },
                        kind = DsButtonKind.TEXT
                    )
                }
            }
        } else if (list != null && list.isEmpty()) {
            Column(Modifier.fillMaxSize().padding(top = headerHeight)) {
                error?.let { Box(Modifier.padding(16.dp)) { Notice(DsRoundedIcons.Warning, AppColors.danger, it) } }
                Text(stringResource(R.string.project_checkpoints_screen_no_checkpoints_left), fontSize = 13.sp, color = muted, modifier = Modifier.padding(20.dp))
            }
        } else if (list != null) {
            val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
            LazyColumn(contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = headerHeight + 8.dp, bottom = 8.dp + navBottom), verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                items(list, key = { it.id }) { cp -> HistoryRow(cp) { open = cp } }
            }
        }
    }
    open?.let { cp ->
        CheckpointRestoreSheet(
            projectPath = project.path,
            checkpoint = cp,
            storage = storage,
            onDismiss = { open = null },
            onDelete = {
                open = null
                scope.launch { ProjectCheckpoints.delete(project.path, ids = listOf(cp.id), storage = storage).onFailure(::toastError) }
            }
        )
    }
}

@Composable
private fun HistoryRow(cp: CheckpointSummary, onClick: () -> Unit) {
    val agent = agentOf(cp.agent)
    val color = if (cp.isPreRestore) AppColors.info else MaterialTheme.colorScheme.primary
    DsGroupedCard(tactile = true) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .padding(AgclioDesign.spacing.cardPadding),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(color.copy(alpha = 0.13f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(if (cp.isPreRestore) DsRoundedIcons.Undo else DsRoundedIcons.History, null, tint = color, modifier = Modifier.size(18.dp))
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    cp.title?.takeIf { it.isNotBlank() } ?: if (cp.isPreRestore) stringResource(R.string.project_checkpoints_screen_before_a_restore) else stringResource(R.string.project_checkpoints_screen_message),
                    style = AgclioDesign.typography.rowTitle,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                val flags = listOfNotNull(
                    if (cp.isPreRestore) "撤销点" else agent?.label(),
                    formatCheckpointTime(cp.time),
                    if (cp.midTurn) "工作中发送" else null,
                    if (cp.late) "延迟" else null,
                    if (cp.repos > 1) "${cp.repos} 个仓库" else null
                )
                Text(
                    flags.joinToString(" · "),
                    style = AgclioDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

/**
 * Asked once per project when checkpoints are on for chosen projects: keep checkpoints for [state]'s project?
 * Dismissing without an answer asks again later.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TrackProjectDialog(state: CheckpointProjectState, onAnswer: (String?) -> Unit) {
    val name = state.path.trimEnd('/').substringAfterLast('/').ifBlank { state.path }
    DsBottomSheet(onDismiss = { onAnswer(null) }, skipPartiallyExpanded = true) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(AgclioDesign.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
        ) {
            Text(
                text = stringResource(R.string.project_checkpoints_screen_keep_checkpoints_for, name.toString()),
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = "每条消息发送前，Agclio 都会保存一份该项目文件的隐藏副本。这样每条消息都有一个还原" +
                    "点：可以回到它之前的状态，并预览每个发生变化的文件。你的 git 历史、分支和暂存区不受影响。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (!state.isGit) {
                Notice(
                    DsRoundedIcons.Warning,
                    AppColors.warning,
                    "此文件夹不是 git 仓库。检查点仅适用于 git 项目：在此运行 git init 后才会开始工作。"
                )
            }
            Text(
                text = stringResource(R.string.project_checkpoints_screen_you_can_change_this_any_time_in),
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            DsActionPair(
                secondaryLabel = stringResource(R.string.project_checkpoints_screen_not_for_this_project),
                primaryLabel = stringResource(R.string.project_checkpoints_screen_keep_checkpoints),
                onSecondary = { onAnswer("off") },
                onPrimary = { onAnswer("on") }
            )
        }
    }
}
