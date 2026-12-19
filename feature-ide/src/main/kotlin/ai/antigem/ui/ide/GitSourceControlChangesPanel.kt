package ai.antigem.ui.ide

import ai.antigem.core.resources.R
import ai.antigem.data.daemon.GitApiClient
import ai.antigem.data.daemon.GitCommitDetails
import ai.antigem.data.daemon.GitCommitLog
import ai.antigem.data.daemon.GitFileStatus
import ai.antigem.data.daemon.GitStatusResponse
import ai.antigem.data.daemon.IdeDaemonManager
import ai.antigem.data.daemon.ProjectItem
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.AppMotion
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.designsystem.DsActivityIndicator
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsDisclosureHeader
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsGroupedListRow
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.dsSoftSelectedFill
import androidx.compose.animation.animateContentSize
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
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
    val diffLoadFailed = stringResource(R.string.ide_git_commit_diff_failed)

    var commitDetailsCache by remember { mutableStateOf<Map<String, GitCommitDetails>>(emptyMap()) }
    var expandedCommitHash by remember { mutableStateOf<String?>(null) }
    var loadingCommitHash by remember { mutableStateOf<String?>(null) }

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
            gitSectionItem("history_card", precedingItem = true) {
                DsGroupedCard {
                    commitLogs.forEachIndexed { idx, commit ->
                        if (idx > 0) DsHairlineDivider()
                        val isExpanded = expandedCommitHash == commit.hash
                        val details = commitDetailsCache[commit.hash]
                        val isLoadingDetails = loadingCommitHash == commit.hash

                        CommitLogRow(
                            commit = commit,
                            isExpanded = isExpanded,
                            details = details,
                            isLoadingDetails = isLoadingDetails,
                            onToggle = {
                                if (isExpanded) {
                                    expandedCommitHash = null
                                } else {
                                    expandedCommitHash = commit.hash
                                    if (details == null && activeProject != null) {
                                        loadingCommitHash = commit.hash
                                        scope.launch {
                                            val d = GitApiClient.getCommitDetails(activeProject.path, commit.hash)
                                            if (d != null) {
                                                commitDetailsCache = commitDetailsCache + (commit.hash to d)
                                            }
                                            loadingCommitHash = null
                                        }
                                    }
                                }
                            },
                            onOpenFileDiff = { filePath ->
                                val projPath = activeProject?.path ?: return@CommitLogRow
                                scope.launch {
                                    val diffText = GitApiClient.getCommitFileDiff(projPath, commit.hash, filePath)
                                    if (diffText == null) {
                                        AppToastHelper.showToast(diffLoadFailed, ChatToastType.ERROR)
                                        return@launch
                                    }
                                    IdeDaemonManager.openDiffTab(filePath, diffText, false, commit.hash, diffReviewWorkspace = projPath)
                                }
                            }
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
private fun CommitLogRow(
    commit: GitCommitLog,
    isExpanded: Boolean = false,
    details: GitCommitDetails? = null,
    isLoadingDetails: Boolean = false,
    onToggle: () -> Unit = {},
    onOpenFileDiff: (filePath: String) -> Unit = {}
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(if (isExpanded) dsSoftSelectedFill() else Color.Transparent)
            .clickable { onToggle() }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = commit.message,
                    style = AgclioDesign.typography.rowTitle,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = if (isExpanded) 4 else 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .animateContentSize(AppMotion.Springs.disclosureSize(AgclioDesign.reducedMotion))
                )
                val chevronRotation by AppMotion.disclosureRotation(isExpanded)
                Icon(
                    imageVector = DsRoundedIcons.Right,
                    contentDescription = null,
                    modifier = Modifier
                        .size(16.dp)
                        .graphicsLayer { rotationZ = chevronRotation },
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                ) {
                    Text(
                        text = commit.shortHash,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = AppColors.current.primary,
                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                    )
                }
                if (commit.isUnpushed) {
                    DsStatusPill(
                        label = stringResource(R.string.git_source_control_view_not_pushed),
                        tone = DsStatusTone.WARNING,
                        icon = DsRoundedIcons.Disconnected
                    )
                }
                Text(
                    text = commit.author,
                    style = AgclioDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                Spacer(modifier = Modifier.weight(1f))
                Text(
                    text = commit.date,
                    style = AgclioDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f)
                )
            }

            // Expanded Commit Details
            DsExpandableContent(expanded = isExpanded) {
                Column {
                    Spacer(modifier = Modifier.height(6.dp))
                    DsHairlineDivider()
                    Spacer(modifier = Modifier.height(6.dp))

                    val detailState = when {
                        isLoadingDetails -> 0
                        details != null -> 1
                        else -> 2
                    }
                    DsMorphingContent(
                        targetState = detailState,
                        modifier = Modifier.fillMaxWidth(),
                        label = "commit_log_details"
                    ) { state ->
                        when (state) {
                            0 -> {
                                Box(modifier = Modifier.fillMaxWidth().padding(8.dp), contentAlignment = Alignment.Center) {
                                    DsActivityIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                }
                            }
                            1 -> {
                                val loadedDetails = details ?: return@DsMorphingContent
                                Column(modifier = Modifier.fillMaxWidth()) {
                                    if (loadedDetails.body.isNotBlank()) {
                                        Text(
                                            text = loadedDetails.body,
                                            fontSize = 11.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.padding(vertical = 4.dp)
                                        )
                                    }

                                    if (loadedDetails.changedFiles.isNotEmpty()) {
                                        Text(
                                            text = stringResource(R.string.git_source_control_view_changed_files, loadedDetails.changedFiles.size.toString()),
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.padding(top = 4.dp, bottom = 2.dp)
                                        )

                                        loadedDetails.changedFiles.forEach { fileChange ->
                                val (badgeBg, badgeFg) = when (fileChange.status) {
                                    "M" -> Pair(ai.antigem.theme.AppColors.current.warningContainer, ai.antigem.theme.AppColors.current.warning)
                                    "A" -> Pair(ai.antigem.theme.AppColors.current.successContainer, ai.antigem.theme.AppColors.current.success)
                                    "D" -> Pair(ai.antigem.theme.AppColors.current.dangerContainer, ai.antigem.theme.AppColors.current.danger)
                                    else -> Pair(ai.antigem.theme.AppColors.current.fill, ai.antigem.theme.AppColors.current.textSecondary)
                                }

                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(4.dp))
                                        .clickable { onOpenFileDiff(fileChange.path) }
                                        .padding(vertical = 3.dp, horizontal = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Box(Modifier.clip(RoundedCornerShape(3.dp)).background(badgeBg)) {
                                        Text(
                                            text = fileChange.status,
                                            fontSize = 9.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = badgeFg,
                                            modifier = Modifier.padding(horizontal = 3.dp, vertical = 0.5.dp)
                                        )
                                    }
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(
                                        text = fileChange.path,
                                        fontSize = 11.5.sp,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        } else {
                                        Text(
                                            text = stringResource(R.string.git_source_control_view_no_changed_files_in_this_commit),
                                            fontSize = 11.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                                        )
                                    }
                                }
                            }
                            else -> Spacer(modifier = Modifier.fillMaxWidth())
                        }
                    }
                }
            }

        }
    }
}
