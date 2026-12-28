package ai.antigem.ui.checkpoint

import ai.antigem.ui.designsystem.DsSheetFooterNote
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsEmptyStateKind
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsActivityIndicator
import ai.antigem.ui.designsystem.DsOptionRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSegmentOption

import ai.antigem.core.resources.R
import ai.antigem.ui.settings.SettingsSwitch
import ai.antigem.ui.settings.SettingsDesign
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.History
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
import ai.antigem.ui.components.label
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsTopBar
import ai.antigem.ui.designsystem.DsTopBarActionCapsule
import ai.antigem.ui.designsystem.DsTopBarCapsuleAction
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsAction
import ai.antigem.ui.designsystem.DsJoinedActionPair
import ai.antigem.ui.designsystem.DsPageFrame
import ai.antigem.ui.designsystem.LocalPageHeaderHeight
import ai.antigem.ui.designsystem.dsGroupedCanvasColor
import ai.antigem.ui.designsystem.DsSectionHeader
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.semantics.selected

internal fun toastError(e: Throwable) {
    AppToastHelper.showToast(e.message ?: "出错了", ChatToastType.ERROR)
}

@Composable
internal fun SectionLabel(text: String) {
    Spacer(Modifier.height(SettingsDesign.GroupSpacing))
    DsSectionHeader(title = text)
    Spacer(Modifier.height(AgclioDesign.spacing.sm))
}

@Composable
internal fun ProjectCard(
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
internal fun CleanOldDialog(p: CheckpointProjectInfo, onDismiss: () -> Unit, onPick: (Int) -> Unit) {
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
        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            DsOptionRow(
                title = stringResource(R.string.settings_checkpoint_duration),
                options = listOf(1, 3, 7, 30).map { d ->
                    DsSegmentOption(d, pluralStringResource(R.plurals.project_checkpoints_days, d, d))
                },
                selected = days,
                onSelect = { days = it }
            )
            Text(stringResource(R.string.project_checkpoints_screen_newer_checkpoints_stay_and_keep_working), style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** One project's checkpoints, newest first: tap one to see what it would change and restore it (files only). */
@Composable
internal fun CheckpointHistory(project: CheckpointProjectInfo, storage: String, onBack: () -> Unit, onClean: () -> Unit, onDeleteAll: () -> Unit) {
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
                Box(Modifier.padding(AgclioDesign.spacing.screenHorizontal)) {
                    DsHintBanner(
                        text = error!!,
                        tone = DsStatusTone.DANGER,
                        actionLabel = stringResource(R.string.browser_screen_reload),
                        onAction = { refresh++ }
                    )
                }
            }
        } else if (list != null && list.isEmpty()) {
            Column(
                Modifier.fillMaxSize().padding(top = headerHeight).padding(horizontal = AgclioDesign.spacing.screenHorizontal),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
            ) {
                error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
                DsEmptyState(
                    icon = DsRoundedIcons.History,
                    title = stringResource(R.string.project_checkpoints_screen_no_checkpoints_left),
                    kind = DsEmptyStateKind.INLINE
                )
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
    DsBottomSheet(
        onDismiss = { onAnswer(null) },
        title = stringResource(R.string.project_checkpoints_screen_keep_checkpoints_for, name.toString()),
        skipPartiallyExpanded = true,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AgclioDesign.spacing.screenHorizontal)
                .padding(bottom = AgclioDesign.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
        ) {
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
            DsSheetFooterNote(stringResource(R.string.project_checkpoints_screen_you_can_change_this_any_time_in))
            DsActionPair(
                secondaryLabel = stringResource(R.string.project_checkpoints_screen_not_for_this_project),
                primaryLabel = stringResource(R.string.project_checkpoints_screen_keep_checkpoints),
                onSecondary = { onAnswer("off") },
                onPrimary = { onAnswer("on") }
            )
        }
    }
}
