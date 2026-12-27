package ai.antigem.ui.team

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private sealed interface GridCell {
    data object Owner : GridCell
    data class Member(val member: GroupMemberConfig) : GridCell
    data object Add : GridCell
    data object Remove : GridCell
}

@Composable
internal fun TeamDotMemberAvatarGrid(
    ownerName: String,
    ownerAvatarEmoji: String,
    members: List<GroupMemberConfig>,
    removeMode: Boolean,
    onClickOwner: () -> Unit,
    onClickMember: (GroupMemberConfig) -> Unit,
    onClickAdd: () -> Unit,
    onToggleRemoveMode: () -> Unit,
) {
    val cells = buildList<GridCell> {
        add(GridCell.Owner)
        members.forEach { add(GridCell.Member(it)) }
        if (members.size < TeamDotPreferences.MAX_GROUP_MEMBERS) add(GridCell.Add)
        if (members.size > TeamDotPreferences.MIN_GROUP_MEMBERS) add(GridCell.Remove)
    }
    val rows = cells.chunked(5)
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        rows.forEach { rowCells ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                rowCells.forEach { cell ->
                    Box(
                        modifier = Modifier.weight(1f),
                        contentAlignment = Alignment.TopCenter,
                    ) {
                        when (cell) {
                            GridCell.Owner -> Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                                    .clickable(onClick = onClickOwner)
                                    .padding(vertical = 2.dp),
                            ) {
                                Box(contentAlignment = Alignment.BottomCenter) {
                                    TeamDotAvatarBadge(
                                        avatarText = ownerAvatarEmoji,
                                        agentKind = null,
                                        size = 46.dp,
                                    )
                                    DsStatusPill(
                                        label = stringResource(R.string.team_dot_owner_badge),
                                        tone = DsStatusTone.NEUTRAL,
                                        modifier = Modifier.offset(y = 4.dp),
                                    )
                                }
                                Text(
                                    text = ownerName,
                                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.padding(top = 2.dp),
                                )
                            }

                            is GridCell.Member -> {
                                val m = cell.member
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                                        .clickable { onClickMember(m) }
                                        .padding(vertical = 2.dp),
                                ) {
                                    Box {
                                        TeamDotAvatarBadge(
                                            avatarText = m.avatarEmoji,
                                            agentKind = m.agentKind,
                                            size = 46.dp,
                                        )
                                        if (removeMode) {
                                            Box(
                                                modifier = Modifier
                                                    .align(Alignment.TopEnd)
                                                    .size(18.dp)
                                                    .clip(CircleShape)
                                                    .background(MaterialTheme.colorScheme.error),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Icon(
                                                    imageVector = DsRoundedIcons.Remove,
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.onError,
                                                    modifier = Modifier.size(12.dp),
)
                                            }
                                        } else if (m.isLurker) {
                                            Box(
                                                modifier = Modifier
                                                    .align(Alignment.BottomEnd)
                                                    .size(17.dp)
                                                    .clip(CircleShape)
                                                    .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Icon(
                                                    imageVector = DsRoundedIcons.NotificationsOff,
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    modifier = Modifier.size(11.dp),
)
                                            }
                                        }
                                    }
                                    Text(
                                        text = m.displayName,
                                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        textAlign = TextAlign.Center,
                                    )
                                    if (m.roleTitle.isNotBlank()) {
                                        Text(
                                            text = m.roleTitle,
                                            style = MaterialTheme.typography.labelSmall.copy(
                                                fontSize = 9.5.sp,
                                                fontWeight = FontWeight.Medium,
                                            ),
                                            color = MaterialTheme.colorScheme.primary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }

                            GridCell.Add -> TeamDotGridActionTile(
                                icon = DsRoundedIcons.Add,
                                label = stringResource(R.string.team_dot_grid_invite),
                                active = false,
                                onClick = onClickAdd,
                            )

                            GridCell.Remove -> TeamDotGridActionTile(
                                icon = DsRoundedIcons.Remove,
                                label = stringResource(
                                    if (removeMode) R.string.team_dot_grid_done else R.string.team_dot_grid_remove,
                                ),
                                active = removeMode,
                                onClick = onToggleRemoveMode,
                            )
                        }
                    }
                }
                repeat(5 - rowCells.size) {
                    Spacer(modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun TeamDotGridActionTile(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    active: Boolean,
    onClick: () -> Unit,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier
            .clip(RoundedCornerShape(AgclioDesign.radii.sm))
            .clickable(onClick = onClick)
            .padding(vertical = 2.dp),
    ) {
        Box(
            modifier = Modifier
                .size(46.dp)
                .clip(CircleShape)
                .background(
                    if (active) MaterialTheme.colorScheme.errorContainer
                    else MaterialTheme.colorScheme.surfaceContainerHighest,
                )
                .border(
                    width = AgclioDesign.borders.hairline,
                    color = if (active) MaterialTheme.colorScheme.error.copy(alpha = 0.5f)
                    else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.14f),
                    shape = CircleShape,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = if (active) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
            color = if (active) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
