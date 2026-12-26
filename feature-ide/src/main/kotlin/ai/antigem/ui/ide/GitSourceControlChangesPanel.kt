package ai.antigem.ui.ide

import ai.antigem.core.resources.R
import ai.antigem.data.daemon.GitApiClient
import ai.antigem.data.daemon.GitCommitLog
import ai.antigem.data.daemon.GitFileStatus
import ai.antigem.data.daemon.GitStatusResponse
import ai.antigem.data.daemon.IdeDaemonManager
import ai.antigem.data.daemon.ProjectItem
import ai.antigem.data.local.RustPublicServices
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsDisclosureHeader
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsGroupedListRow
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import java.io.File

@Composable
internal fun ColumnScope.GitSourceControlChangesPanel(
    activeProject: ProjectItem?,
    status: GitStatusResponse?,
    statusDisplay: GitStatusDisplay,
    isLoadingStatus: Boolean,
    commitLogs: List<GitCommitLog>,
    isOperating: Boolean,
    commitMessage: String,
    onCommitMessageChange: (String) -> Unit,
    onCommitClick: () -> Unit,
    onOpenFileDiff: (filePath: String, isStaged: Boolean) -> Unit,
    onRefreshGitData: () -> Unit,
    onCommitLogsLoaded: (List<GitCommitLog>) -> Unit,
    onRequestUnstageAll: () -> Unit,
    onRequestDiscardAll: () -> Unit,
    onRequestDiscardAllUntracked: () -> Unit,
    onRequestDiscardFile: (String) -> Unit
) {
    val scope = rememberCoroutineScope()
    var selectedCommit by remember(activeProject?.path) { mutableStateOf<IdeDaemonManager.CommitReference?>(null) }
    selectedCommit?.let { reference ->
        CommitReferenceDialog(reference, fromProjectHistory = true) { selectedCommit = null }
    }

    var stagedExpanded by remember { mutableStateOf(true) }
    var changesExpanded by remember { mutableStateOf(true) }
    var untrackedExpanded by remember { mutableStateOf(true) }
    var historyExpanded by remember { mutableStateOf(true) }

    // --- 2. Commit Message Card ---
    DsGroupedCard {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            DsTextField(
                value = commitMessage,
                onValueChange = onCommitMessageChange,
                placeholder = stringResource(R.string.git_source_control_view_commit_message),
                modifier = Modifier.fillMaxWidth(),
                singleLine = false,
                minLines = 2,
                maxLines = 4
            )
            DsButton(
                text = stringResource(R.string.git_source_control_view_commit),
                onClick = onCommitClick,
                enabled = !isOperating && (status?.hasChanges == true || commitMessage.isNotBlank()),
                loading = isOperating,
                leadingIcon = DsRoundedIcons.Check,
                minHeight = 38.dp,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }

    Spacer(modifier = Modifier.height(12.dp))

    // --- 3. Changes / Staged Lists & History (Scrollable) ---
    LazyColumn(
        modifier = Modifier
            .fillMaxWidth()
            .weight(1f),
        contentPadding = PaddingValues(bottom = 24.dp)
    ) {
        val staged = status?.stagedFiles.orEmpty()
        val unstaged = status?.unstagedFiles.orEmpty()
        val untracked = status?.untrackedFiles.orEmpty()

        // STAGED CHANGES SECTION
        if (staged.isNotEmpty()) {
            gitSectionItem("staged_header", precedingItem = false) {
                SectionHeader(
                    title = stringResource(R.string.workspace_git_staged_changes),
                    count = staged.size,
                    isExpanded = stagedExpanded,
                    onToggle = { stagedExpanded = !stagedExpanded },
                    actions = {
                        DsIconButton(
                            icon = DsRoundedIcons.Remove,
                            label = stringResource(R.string.git_source_control_view_unstage_all),
                            onClick = onRequestUnstageAll,
                            modifier = Modifier.size(32.dp),
                            tint = MaterialTheme.colorScheme.onSurface,
                            iconSize = DsRoundedIcons.fileTreeSize
                        )
                    }
                )
            }

            if (stagedExpanded) {
                gitFileRows("staged", staged) { file ->
                    GitFileRow(
                        file = file,
                        onClick = { onOpenFileDiff(file.path, true) },
                        onAction = {
                            val projPath = activeProject?.path ?: return@GitFileRow
                            scope.launch {
                                GitApiClient.unstage(projPath, listOf(file.path))
                                onRefreshGitData()
                            }
                        },
                        actionIcon = DsRoundedIcons.Remove,
                        actionDesc = "Unstage"
                    )
                }
            }
        }

        // UNSTAGED CHANGES SECTION
        if (unstaged.isNotEmpty()) {
            gitSectionItem("unstaged_header", precedingItem = staged.isNotEmpty()) {
                SectionHeader(
                    title = stringResource(R.string.workspace_git_changes),
                    count = unstaged.size,
                    isExpanded = changesExpanded,
                    onToggle = { changesExpanded = !changesExpanded },
                    actions = {
                        Row {
                            DsIconButton(
                                icon = DsRoundedIcons.Undo,
                                label = stringResource(R.string.git_source_control_view_discard_all),
                                onClick = onRequestDiscardAll,
                                modifier = Modifier.size(32.dp),
                                tint = ai.antigem.theme.AppColors.current.danger,
                                iconSize = DsRoundedIcons.fileTreeSize
                            )
                            DsIconButton(
                                icon = DsRoundedIcons.Add,
                                label = stringResource(R.string.git_source_control_view_stage_all),
                                onClick = {
                                    val projPath = activeProject?.path ?: return@DsIconButton
                                    scope.launch {
                                        GitApiClient.stage(projPath, emptyList())
                                        onRefreshGitData()
                                    }
                                },
                                modifier = Modifier.size(32.dp),
                                tint = ai.antigem.theme.AppColors.current.success,
                                iconSize = DsRoundedIcons.fileTreeSize
                            )
                        }
                    }
                )
            }

            if (changesExpanded) {
                gitFileRows("unstaged", unstaged) { file ->
                    GitFileRow(
                        file = file,
                        onClick = { onOpenFileDiff(file.path, false) },
                        onAction = {
                            val projPath = activeProject?.path ?: return@GitFileRow
                            scope.launch {
                                GitApiClient.stage(projPath, listOf(file.path))
                                onRefreshGitData()
                            }
                        },
                        actionIcon = DsRoundedIcons.Add,
                        actionDesc = "Stage",
                        onDiscard = {
                            onRequestDiscardFile(file.path)
                        }
                    )
                }
            }
        }

        // UNTRACKED FILES SECTION
        if (untracked.isNotEmpty()) {
            gitSectionItem("untracked_header", precedingItem = staged.isNotEmpty() || unstaged.isNotEmpty()) {
                SectionHeader(
                    title = stringResource(R.string.workspace_git_untracked),
                    count = untracked.size,
                    isExpanded = untrackedExpanded,
                    onToggle = { untrackedExpanded = !untrackedExpanded },
                    actions = {
                        Row {
                            DsIconButton(
                                icon = DsRoundedIcons.Undo,
                                label = stringResource(R.string.git_source_control_view_discard_all_untracked),
                                onClick = onRequestDiscardAllUntracked,
                                modifier = Modifier.size(32.dp),
                                tint = ai.antigem.theme.AppColors.current.danger,
                                iconSize = DsRoundedIcons.fileTreeSize
                            )
                            DsIconButton(
                                icon = DsRoundedIcons.Add,
                                label = stringResource(R.string.git_source_control_view_stage_all_untracked),
                                onClick = {
                                    val projPath = activeProject?.path ?: return@DsIconButton
                                    scope.launch {
                                        GitApiClient.stage(projPath, untracked.map { it.path })
                                        onRefreshGitData()
                                    }
                                },
                                modifier = Modifier.size(32.dp),
                                tint = ai.antigem.theme.AppColors.current.success,
                                iconSize = DsRoundedIcons.fileTreeSize
                            )
                        }
                    }
                )
            }

            if (untrackedExpanded) {
                gitFileRows("untracked", untracked) { file ->
                    GitFileRow(
                        file = file,
                        onClick = { onOpenFileDiff(file.path, false) },
                        onAction = {
                            val projPath = activeProject?.path ?: return@GitFileRow
                            scope.launch {
                                GitApiClient.stage(projPath, listOf(file.path))
                                onRefreshGitData()
                            }
                        },
                        actionIcon = DsRoundedIcons.Add,
                        actionDesc = "Stage",
                        onDiscard = {
                            onRequestDiscardFile(file.path)
                        }
                    )
                }
            }
        }

        val hasFileSections = staged.isNotEmpty() || unstaged.isNotEmpty() || untracked.isNotEmpty()
        when (statusDisplay) {
            GitStatusDisplay.FAILED -> gitSectionItem("status", precedingItem = hasFileSections) {
                val canRetry = !isLoadingStatus && !isOperating
                DsHintBanner(
                    text = stringResource(R.string.ide_git_status_failed),
                    tone = DsStatusTone.DANGER,
                    actionLabel = if (canRetry) stringResource(R.string.shared_tools_retry) else null,
                    onAction = if (canRetry) onRefreshGitData else null
                )
            }
            GitStatusDisplay.CLEAN -> gitSectionItem("status", precedingItem = hasFileSections) {
                DsEmptyState(
                    icon = DsRoundedIcons.Success,
                    title = stringResource(R.string.git_source_control_view_working_tree_is_clean)
                )
            }
            else -> Unit
        }

        // COMMIT HISTORY SECTION
        val hasStatus = statusDisplay == GitStatusDisplay.FAILED || statusDisplay == GitStatusDisplay.CLEAN
        gitSectionItem("history_header", precedingItem = hasFileSections || hasStatus) {
            SectionHeader(
                title = stringResource(R.string.workspace_git_commit_history),
                count = commitLogs.size,
                isExpanded = historyExpanded,
                onToggle = {
                    historyExpanded = !historyExpanded
                    if (historyExpanded && commitLogs.isEmpty()) {
                        val projPath = activeProject?.path ?: return@SectionHeader
                        scope.launch { onCommitLogsLoaded(GitApiClient.getLog(projPath, 20)) }
                    }
                }
            )
        }

        if (historyExpanded && commitLogs.isNotEmpty()) {
            itemsIndexed(commitLogs, key = { _, commit -> "history:${commit.hash}" }) { index, commit ->
                if (index == 0) Spacer(Modifier.height(GitSectionSpacing))
                DsGroupedListRow(index = index, count = commitLogs.size) {
                    CommitLogRow(commit) {
                        val projectPath = activeProject?.path ?: return@CommitLogRow
                        selectedCommit = IdeDaemonManager.CommitReference(
                            projectPath = projectPath,
                            hash = commit.hash,
                            connectionScope = RustPublicServices.gitConnectionScope(),
                        )
                    }
                }
            }
        }
    }
}

private val GitSectionSpacing = 12.dp

private fun LazyListScope.gitSectionItem(
    key: String,
    precedingItem: Boolean,
    content: @Composable () -> Unit
) = item(key = key) {
    if (precedingItem) Spacer(Modifier.height(GitSectionSpacing))
    content()
}

private fun LazyListScope.gitFileRows(
    group: String,
    files: List<GitFileStatus>,
    content: @Composable (GitFileStatus) -> Unit
) = itemsIndexed(files, key = { _, file -> "$group:${file.path}" }) { index, file ->
    if (index == 0) Spacer(Modifier.height(GitSectionSpacing))
    DsGroupedListRow(index = index, count = files.size, showDivider = false) {
        Column(Modifier.fillMaxWidth()) {
            // Match the original card's full-width separator, not the settings-row inset.
            if (index > 0) DsHairlineDivider()
            content(file)
        }
    }
}

@Composable
private fun SectionHeader(
    title: String,
    count: Int,
    isExpanded: Boolean,
    onToggle: () -> Unit,
    actions: @Composable (() -> Unit)? = null
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        DsDisclosureHeader(
            title = title,
            expanded = isExpanded,
            onToggle = onToggle,
            summary = count.toString(),
            compact = true,
            modifier = Modifier.weight(1f)
        )
        actions?.invoke()
    }
}

@Composable
private fun GitFileRow(
    file: GitFileStatus,
    onClick: () -> Unit,
    onAction: () -> Unit,
    actionIcon: androidx.compose.ui.graphics.vector.ImageVector,
    actionDesc: String,
    onDiscard: (() -> Unit)? = null
) {
    val fileName = remember(file.path) { File(file.path).name }
    val parentDir = remember(file.path) { File(file.path).parent ?: "" }

    val statusFg = when (file.status) {
        "M" -> AppColors.current.warning
        "A", "U", "?" -> AppColors.current.success
        "D" -> AppColors.current.danger
        "R" -> AppColors.current.info
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // Status badge (M, A, D, U)
        Box(
            modifier = Modifier
                .size(22.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(statusFg.copy(alpha = 0.16f)),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = file.status,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                color = statusFg
            )
        }

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = fileName,
                style = AgclioDesign.typography.rowTitle,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (parentDir.isNotBlank()) {
                Text(
                    text = parentDir,
                    style = AgclioDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        if (onDiscard != null) {
            DsIconButton(
                icon = DsRoundedIcons.Undo,
                label = stringResource(R.string.git_source_control_view_discard),
                onClick = onDiscard,
                modifier = Modifier.size(32.dp),
                tint = ai.antigem.theme.AppColors.current.danger,
                iconSize = DsRoundedIcons.fileTreeSize
            )
        }

        DsIconButton(
            icon = actionIcon,
            label = actionDesc,
            onClick = onAction,
            modifier = Modifier.size(32.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            iconSize = DsRoundedIcons.fileTreeSize
        )
    }
}

@Composable
private fun CommitLogRow(commit: GitCommitLog, onOpen: () -> Unit) {
    DsSettingsRow(
        title = commit.message,
        subtitle = listOf(commit.shortHash, commit.author, commit.date)
            .filter(String::isNotBlank)
            .joinToString(" · "),
        showChevron = true,
        trailing = if (commit.isUnpushed) {
            {
                DsStatusPill(
                    label = stringResource(R.string.git_source_control_view_not_pushed),
                    tone = DsStatusTone.WARNING,
                    icon = DsRoundedIcons.Disconnected,
                )
            }
        } else null,
        onClick = onOpen,
    )
}
