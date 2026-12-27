package ai.antigem.ui.checkpoint

import ai.antigem.ui.designsystem.DsOptionRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSegmentOption

import ai.antigem.core.resources.R
import ai.antigem.ui.settings.GroupedSettingsSurface
import ai.antigem.ui.settings.SettingsSectionFooter
import ai.antigem.ui.settings.SettingsTopBar
import ai.antigem.ui.settings.SettingsDesign
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.checkpoint.CheckpointProjectInfo
import ai.antigem.data.checkpoint.CheckpointSettings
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
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsCheckbox
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsLoadingRow
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsEmptyStateKind
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsPageFrame
import ai.antigem.ui.designsystem.LocalPageHeaderHeight
import ai.antigem.ui.designsystem.dsGroupedCanvasColor
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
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
