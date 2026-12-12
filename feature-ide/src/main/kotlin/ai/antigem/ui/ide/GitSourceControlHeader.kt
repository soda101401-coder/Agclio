package ai.antigem.ui.ide

import ai.antigem.core.resources.R
import ai.antigem.data.daemon.GitBranchInfo
import ai.antigem.data.daemon.GitStatusResponse
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsSoftSelectedFill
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
    var showStashMenu by remember { mutableStateOf(false) }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(AgclioDesign.radii.md))
            .background(dsSoftSelectedFill())
            .border(
                AgclioDesign.borders.hairline,
                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                RoundedCornerShape(AgclioDesign.radii.md)
            )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 6.dp),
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

                    DsAnchoredPopup(
                        expanded = showBranchMenu,
                        onDismissRequest = { showBranchMenu = false }
                    ) {
                        DsActionItem(
                            text = {
                                Text(
                                    stringResource(R.string.git_source_control_view_create_new_branch),
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            },
                            onClick = {
                                showBranchMenu = false
                                onOpenNewBranchDialog()
                            }
                        )
                        DsHairlineDivider()
                        branches.forEach { b ->
                            DsActionItem(
                                text = {
                                    Text(
                                        text = b.name,
                                        fontWeight = if (b.isCurrent) FontWeight.Bold else FontWeight.Normal,
                                        color = if (b.isCurrent) AppColors.primary else MaterialTheme.colorScheme.onSurface
                                    )
                                },
                                selected = b.isCurrent,
                                onClick = {
                                    showBranchMenu = false
                                    onCheckoutBranch(b.name)
                                }
                            )
                        }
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
                        tint = if (unpushedCount > 0) AppColors.primary else MaterialTheme.colorScheme.onSurface,
                        iconSize = DsRoundedIcons.fileTreeSize
                    )
                    if (unpushedCount > 0) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .offset(x = 2.dp, y = (-2).dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(AppColors.primary)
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

                // Stash Menu
                Box {
                    DsIconButton(
                        icon = DsRoundedIcons.Archive,
                        label = stringResource(R.string.git_source_control_view_stash),
                        onClick = { showStashMenu = true },
                        modifier = Modifier.size(32.dp),
                        tint = MaterialTheme.colorScheme.onSurface,
                        iconSize = DsRoundedIcons.fileTreeSize
                    )

                    DsAnchoredPopup(
                        expanded = showStashMenu,
                        onDismissRequest = { showStashMenu = false }
                    ) {
                        DsActionItem(
                            text = { Text(stringResource(R.string.git_source_control_view_stash_changes)) },
                            onClick = {
                                showStashMenu = false
                                onOpenStashDialog()
                            }
                        )
                        if (status?.hasStash == true) {
                            DsActionItem(
                                text = { Text(stringResource(R.string.git_source_control_view_pop_stash_apply_drop)) },
                                onClick = {
                                    showStashMenu = false
                                    onPopStash()
                                }
                            )
                        }
                    }
                }
            }

            // Config / Settings Button
            DsIconButton(
                icon = DsRoundedIcons.Settings,
                label = stringResource(R.string.git_source_control_view_git_config),
                onClick = onOpenConfig,
                modifier = Modifier.size(32.dp),
                tint = MaterialTheme.colorScheme.onSurface,
                iconSize = DsRoundedIcons.fileTreeSize
            )
        }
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
