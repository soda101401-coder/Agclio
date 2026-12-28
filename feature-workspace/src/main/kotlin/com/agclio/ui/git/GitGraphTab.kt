package com.agclio.ui.git

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.agclio.core.resources.R
import com.agclio.data.daemon.GitApiClient
import com.agclio.data.daemon.GitCommitDetails
import com.agclio.data.daemon.GitCommitLog
import com.agclio.data.git.WorkspaceGitRepository
import com.agclio.feature.workspace.R as WorkspaceR
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppColors
import com.agclio.ui.designsystem.DsActionPair
import com.agclio.ui.designsystem.DsBottomSheet
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsEmptyState
import com.agclio.ui.designsystem.DsEmptyStateKind
import com.agclio.ui.designsystem.DsGroupedListRow
import com.agclio.ui.designsystem.DsLoadingRow
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSearchField
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.designsystem.DsTextField
import com.agclio.ui.designsystem.dsReadableForeground
import com.agclio.ui.designsystem.dsSheetContainerColor
import com.agclio.ui.designsystem.dsStatusContentColor

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GitGraphTabContent(
    repoRoot: String,
    commits: List<GitCommitLog>,
    loading: Boolean,
    hasMore: Boolean,
    showAllBranches: Boolean,
    busy: Boolean,
    onToggleAllBranches: () -> Unit,
    onLoadMore: () -> Unit,
    onCreateBranchFromCommit: (branchName: String, commitHash: String) -> Unit,
    onCreateTagFromCommit: (tagName: String, message: String, commitHash: String) -> Unit,
    onOpenCommitFileDiff: (commitHash: String, filePath: String) -> Unit,
) {
    var query by remember(repoRoot) { mutableStateOf("") }
    var selectedCommit by remember(repoRoot) { mutableStateOf<GitCommitLog?>(null) }
    var branchFromHash by remember(repoRoot) { mutableStateOf<String?>(null) }
    var tagFromHash by remember(repoRoot) { mutableStateOf<String?>(null) }

    val filtered = remember(commits, query) {
        val needle = query.trim().lowercase()
        if (needle.isEmpty()) commits
        else commits.filter {
            it.message.lowercase().contains(needle) ||
                it.shortHash.lowercase().contains(needle) ||
                it.author.lowercase().contains(needle)
        }
    }
    val graphRows = remember(filtered) { computeGitCommitGraphRows(filtered) }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            DsSearchField(
                value = query,
                onValueChange = { query = it },
                placeholder = stringResource(WorkspaceR.string.workspace_git_graph_search_hint),
                clearDescription = stringResource(R.string.accounts_ui_cancel),
                modifier = Modifier.weight(1f),
            )
            val pillBg = if (showAllBranches) {
                MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
            } else {
                MaterialTheme.colorScheme.surfaceVariant
            }
            val pillFg = if (showAllBranches) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            }
            Text(
                text = stringResource(
                    if (showAllBranches) WorkspaceR.string.workspace_git_graph_all_branches
                    else WorkspaceR.string.workspace_git_graph_current_branch,
                ),
                style = AgclioDesign.typography.rowSubtitle.copy(fontWeight = FontWeight.Medium),
                color = pillFg,
                maxLines = 1,
                modifier = Modifier
                    .clip(RoundedCornerShape(AgclioDesign.radii.pill))
                    .background(pillBg)
                    .clickable(enabled = !busy) { onToggleAllBranches() }
                    .padding(horizontal = 12.dp, vertical = 9.dp),
            )
        }

        when {
            loading && graphRows.isEmpty() -> {
                DsLoadingRow(stringResource(R.string.agclio_git_workbench_loading_status))
            }
            graphRows.isEmpty() -> {
                DsEmptyState(
                    icon = DsRoundedIcons.Code,
                    title = stringResource(WorkspaceR.string.workspace_git_graph_empty),
                    kind = DsEmptyStateKind.INLINE,
                )
            }
            else -> {
                val cardFill = dsSheetContainerColor()
                Column(Modifier.fillMaxWidth()) {
                    graphRows.forEachIndexed { idx, row ->
                        val commit = row.commit
                        val badges = remember(commit.refs) { parseGitRefBadges(commit.refs) }
                        val isHead = badges.any { it.kind == GitRefBadgeKind.HEAD }
                        DsGroupedListRow(index = idx, count = graphRows.size) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 56.dp)
                                    .clickable { selectedCommit = commit }
                                    .padding(end = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                GitCommitLaneCanvas(row = row, isHead = isHead, rowHeight = 56.dp)
                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .padding(vertical = 8.dp),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Text(
                                            text = commit.message,
                                            style = AgclioDesign.typography.rowTitle,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f),
                                        )
                                        badges.take(2).forEach { badge ->
                                            GitRefBadgePill(badge = badge, cardFill = cardFill)
                                        }
                                    }
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Text(
                                            text = commit.shortHash,
                                            style = AgclioDesign.typography.rowSubtitle.copy(fontFamily = FontFamily.Monospace),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        if (commit.isUnpushed) {
                                            Text(
                                                text = "↑",
                                                style = AgclioDesign.typography.rowSubtitle.copy(fontWeight = FontWeight.SemiBold),
                                                color = MaterialTheme.colorScheme.primary,
                                            )
                                        }
                                        Text(
                                            text = "· ${formatCompactCommitDate(commit.date)}",
                                            style = AgclioDesign.typography.rowSubtitle,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                if (hasMore && query.isBlank()) {
                    DsButton(
                        text = stringResource(WorkspaceR.string.workspace_git_graph_load_more),
                        kind = DsButtonKind.SECONDARY,
                        enabled = !loading && !busy,
                        onClick = onLoadMore,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }

    selectedCommit?.let { commit ->
        GitCommitDetailSheet(
            repoRoot = repoRoot,
            commit = commit,
            busy = busy,
            onOpenFileDiff = { filePath ->
                selectedCommit = null
                onOpenCommitFileDiff(commit.hash, filePath)
            },
            onCreateBranch = {
                selectedCommit = null
                branchFromHash = commit.hash
            },
            onCreateTag = {
                selectedCommit = null
                tagFromHash = commit.hash
            },
            onDismiss = { selectedCommit = null },
        )
    }

    branchFromHash?.let { targetHash ->
        var name by remember(targetHash) { mutableStateOf("") }
        DsBottomSheet(onDismiss = { branchFromHash = null }, animateContentSize = true) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = "${stringResource(WorkspaceR.string.workspace_git_graph_create_branch)} · ${targetHash.take(7)}",
                    style = AgclioDesign.typography.pageTitle,
                )
                DsTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = stringResource(R.string.agclio_git_workbench_branch),
                    placeholder = stringResource(WorkspaceR.string.workspace_git_refs_new_branch_hint),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                DsButton(
                    text = stringResource(WorkspaceR.string.workspace_git_refs_create),
                    kind = DsButtonKind.PRIMARY,
                    enabled = !busy && WorkspaceGitRepository.isValidBranchName(name),
                    onClick = {
                        val trimmed = name.trim()
                        branchFromHash = null
                        onCreateBranchFromCommit(trimmed, targetHash)
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }

    tagFromHash?.let { targetHash ->
        var tagName by remember(targetHash) { mutableStateOf("") }
        var tagMsg by remember(targetHash) { mutableStateOf("") }
        DsBottomSheet(onDismiss = { tagFromHash = null }, animateContentSize = true) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "${stringResource(WorkspaceR.string.workspace_git_graph_create_tag)} · ${targetHash.take(7)}",
                    style = AgclioDesign.typography.pageTitle,
                )
                DsTextField(
                    value = tagName,
                    onValueChange = { tagName = it },
                    label = stringResource(WorkspaceR.string.workspace_git_refs_new_tag_name),
                    placeholder = stringResource(WorkspaceR.string.workspace_git_refs_new_tag_hint),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                DsTextField(
                    value = tagMsg,
                    onValueChange = { tagMsg = it },
                    label = stringResource(WorkspaceR.string.workspace_git_refs_new_tag_msg),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                DsButton(
                    text = stringResource(WorkspaceR.string.workspace_git_refs_create),
                    kind = DsButtonKind.PRIMARY,
                    enabled = !busy && WorkspaceGitRepository.isValidBranchName(tagName),
                    onClick = {
                        val trimmedName = tagName.trim()
                        val trimmedMsg = tagMsg.trim()
                        tagFromHash = null
                        onCreateTagFromCommit(trimmedName, trimmedMsg, targetHash)
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GitCommitDetailSheet(
    repoRoot: String,
    commit: GitCommitLog,
    busy: Boolean,
    onOpenFileDiff: (String) -> Unit,
    onCreateBranch: () -> Unit,
    onCreateTag: () -> Unit,
    onDismiss: () -> Unit,
) {
    var details by remember(commit.hash) { mutableStateOf<GitCommitDetails?>(null) }
    var loadingDetails by remember(commit.hash) { mutableStateOf(true) }

    LaunchedEffect(repoRoot, commit.hash) {
        loadingDetails = true
        details = GitApiClient.getCommitDetails(repoRoot, commit.hash)
        loadingDetails = false
    }

    DsBottomSheet(onDismiss = onDismiss, animateContentSize = true) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = commit.shortHash,
                style = AgclioDesign.typography.pageTitle.copy(fontFamily = FontFamily.Monospace),
            )
            Text(text = commit.message, style = AgclioDesign.typography.rowTitle)
            Text(
                text = "${commit.author} · ${formatCompactCommitDate(commit.date)}",
                style = AgclioDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            when {
                loadingDetails -> DsLoadingRow(stringResource(WorkspaceR.string.workspace_git_graph_loading_details))
                details != null && details!!.changedFiles.isNotEmpty() -> {
                    val files = details!!.changedFiles.take(12)
                    Column(Modifier.fillMaxWidth()) {
                        files.forEachIndexed { idx, file ->
                            val statusColor = when (file.status) {
                                "A" -> AppColors.current.success
                                "D" -> AppColors.current.danger
                                else -> AppColors.current.warning
                            }
                            DsGroupedListRow(index = idx, count = files.size) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { onOpenFileDiff(file.path) }
                                        .padding(horizontal = 14.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Text(
                                        text = file.status,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = statusColor,
                                    )
                                    Text(
                                        text = file.path,
                                        style = AgclioDesign.typography.rowSubtitle.copy(fontFamily = FontFamily.Monospace),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                        }
                    }
                }
            }
            DsActionPair(
                secondaryLabel = stringResource(WorkspaceR.string.workspace_git_graph_create_branch),
                primaryLabel = stringResource(WorkspaceR.string.workspace_git_graph_create_tag),
                secondaryEnabled = !busy,
                primaryEnabled = !busy,
                onSecondary = onCreateBranch,
                onPrimary = onCreateTag,
            )
        }
    }
}

@Composable
private fun GitRefBadgePill(badge: GitRefBadge, cardFill: androidx.compose.ui.graphics.Color) {
    val (bg, fg) = when (badge.kind) {
        GitRefBadgeKind.HEAD -> {
            val tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
            tint to dsReadableForeground(tint.compositeOver(cardFill), MaterialTheme.colorScheme.primary)
        }
        GitRefBadgeKind.TAG -> {
            val color = dsStatusContentColor(DsStatusTone.WARNING)
            val tint = color.copy(alpha = 0.14f)
            tint to dsReadableForeground(tint.compositeOver(cardFill), color)
        }
        else -> MaterialTheme.colorScheme.surfaceVariant to MaterialTheme.colorScheme.onSurfaceVariant
    }
    Text(
        text = badge.label,
        style = AgclioDesign.typography.monoBadge,
        color = fg,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier
            .clip(RoundedCornerShape(AgclioDesign.radii.pill))
            .background(bg)
            .padding(horizontal = 6.dp, vertical = 1.dp),
    )
}

internal fun formatCompactCommitDate(rawIso: String): String {
    val trimmed = rawIso.trim()
    val tIdx = trimmed.indexOf('T')
    return if (tIdx > 0 && trimmed.length >= tIdx + 6) {
        "${trimmed.substring(0, tIdx)} ${trimmed.substring(tIdx + 1, tIdx + 6)}"
    } else {
        trimmed.take(16)
    }
}
