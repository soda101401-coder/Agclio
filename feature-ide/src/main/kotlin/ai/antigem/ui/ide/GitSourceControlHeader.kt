package ai.antigem.ui.ide

import ai.antigem.core.resources.R
import ai.antigem.data.daemon.GitBranchInfo
import ai.antigem.data.daemon.GitStatusResponse
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.designsystem.DsAnchoredChoiceMenu
import ai.antigem.ui.designsystem.DsChoiceMenuOption
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSelectionSheet
import ai.antigem.ui.designsystem.dsGroupedCardColor
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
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

@Composable
internal fun GitSourceControlHeader(
    status: GitStatusResponse?,
    branches: List<GitBranchInfo>,
    onOpenNewBranchDialog: () -> Unit,
    onCheckoutBranch: (String) -> Unit,
    onOpenPullDialog: () -> Unit,
    onOpenPushDialog: () -> Unit,
    onOpenStashDialog: () -> Unit,
    onPopStash: () -> Unit,
    onOpenConfig: () -> Unit
) {
    var showBranchMenu by remember { mutableStateOf(false) }
    val createBranchLabel = stringResource(R.string.git_source_control_view_create_new_branch)
    // An empty id is reserved for the create action; it cannot be a Git branch name.
    val options = listOf(DsChoiceMenuOption("", createBranchLabel)) +
        branches.map { DsChoiceMenuOption(it.name, it.name) }
    val currentBranch = branches.firstOrNull { it.isCurrent }?.name
    val selected = options.firstOrNull { it.id == currentBranch }
    val chooseBranch: (String) -> Unit = { id ->
        showBranchMenu = false
        if (id.isEmpty()) onOpenNewBranchDialog() else onCheckoutBranch(id)
    }
    val useSearchableList = options.size >= 6

    DsGroupedCard {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (status?.isGitRepo != false) {
                Box(modifier = Modifier.weight(1f, fill = false)) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                            .background(dsGroupedCardColor())
                            .border(
                                AgclioDesign.borders.hairline,
                                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
                                RoundedCornerShape(AgclioDesign.radii.sm)
                            )
                            .clickable { showBranchMenu = true }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = DsRoundedIcons.Branch,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.size(14.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = status?.branch ?: "HEAD",
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false)
                            )
                            Icon(
                                imageVector = DsRoundedIcons.Down,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }

                    if (!useSearchableList) {
                        DsAnchoredChoiceMenu(
                            expanded = showBranchMenu,
                            options = options,
                            selectedId = selected?.id,
                            onSelect = chooseBranch,
                            onDismissRequest = { showBranchMenu = false },
                        )
                    }
                }
            } else {
                Text(
                    text = stringResource(R.string.git_source_control_view_git_control),
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Spacer(modifier = Modifier.widthIn(min = 4.dp).weight(0.001f))

            if (status?.isGitRepo != false) {
                // Pull Button
                DsIconButton(
                    icon = DsRoundedIcons.Download,
                    label = stringResource(R.string.git_source_control_view_pull),
                    onClick = onOpenPullDialog,
                    modifier = Modifier.size(32.dp),
                    tint = MaterialTheme.colorScheme.onSurface,
                    iconSize = DsRoundedIcons.fileTreeSize
                )

                // Push Button with Unpushed Commit Count Badge
                val unpushedCount = status?.unpushedCount ?: status?.ahead ?: 0
                Box {
                    DsIconButton(
                        icon = DsRoundedIcons.Upload,
                        label = stringResource(R.string.git_source_control_view_push),
                        onClick = onOpenPushDialog,
                        modifier = Modifier.size(32.dp),
                        tint = if (unpushedCount > 0) AppColors.current.primary else MaterialTheme.colorScheme.onSurface,
                        iconSize = DsRoundedIcons.fileTreeSize
                    )
                    if (unpushedCount > 0) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .offset(x = 2.dp, y = (-2).dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(AppColors.current.primary)
                        ) {
                            Text(
                                text = if (unpushedCount > 99) "99+" else "$unpushedCount",
                                color = MaterialTheme.colorScheme.onPrimary,
                                fontSize = 8.5.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 3.5.dp, vertical = 0.5.dp)
                            )
                        }
                    }
                }

            }
        }
    }
    if (showBranchMenu && useSearchableList && status?.isGitRepo != false) {
        DsSelectionSheet(
            title = stringResource(R.string.git_source_control_view_git_control),
            items = options,
            selectedItem = selected,
            itemLabel = { it.label },
            itemKey = { it.id },
            onSelect = { chooseBranch(it.id) },
            onDismiss = { showBranchMenu = false },
            searchMinItemCount = 6,
            searchPlaceholder = stringResource(R.string.agclio_settings_picker_search),
            clearSearchDescription = stringResource(R.string.terminal_find_clear),
            emptyTitle = stringResource(R.string.agclio_settings_picker_empty),
        )
    }
}

@Composable
internal fun ColumnScope.GitNonRepoEmptyState(
    onInitRepo: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .weight(1f)
            .padding(16.dp),
        contentAlignment = Alignment.Center
    ) {
        DsEmptyState(
            icon = DsRoundedIcons.FolderOff,
            title = stringResource(R.string.git_source_control_view_not_a_git_repository),
            subtitle = stringResource(R.string.git_source_control_view_initialize_this_workspace_to_track_changes_create),
            actionLabel = stringResource(R.string.git_source_control_view_initialize_git_repository),
            onAction = onInitRepo
        )
    }
}
