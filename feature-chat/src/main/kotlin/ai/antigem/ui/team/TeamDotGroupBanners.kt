package ai.antigem.ui.team

import ai.antigem.core.resources.R
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.ui.components.AgentBrandLogo
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.dsElevatedFloatingSurfaceColor
import ai.antigem.ui.designsystem.dsSoftSelectedFill
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Reusable circular avatar for a Dot group member or owner.
 * Renders user-configured custom symbol/text when present, otherwise falls back to [AgentBrandLogo].
 */
@Composable
internal fun TeamDotAvatarBadge(
    avatarText: String,
    agentKind: AgentKind? = null,
    size: Dp = 44.dp,
    modifier: Modifier = Modifier,
) {
    val clean = avatarText.trim()
    val shape = CircleShape
    val bg = MaterialTheme.colorScheme.surfaceContainerHighest
    Box(
        modifier = modifier
            .size(size)
            .clip(shape)
            .background(bg)
            .border(
                width = AgclioDesign.borders.hairline,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f),
                shape = shape,
            ),
        contentAlignment = Alignment.Center,
    ) {
        when {
            clean.isNotEmpty() -> Text(
                text = clean.take(2),
                style = MaterialTheme.typography.titleMedium.copy(
                    fontSize = (size.value * 0.44f).sp,
                    fontWeight = FontWeight.SemiBold,
                ),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                softWrap = false,
            )
            agentKind != null -> AgentBrandLogo(
                agent = agentKind,
                size = size * 0.62f,
            )
            else -> Icon(
                imageVector = DsRoundedIcons.Account,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(size * 0.52f),
)
        }
    }
}

/**
 * Compact role title pill rendered next to a member's name (WeChat/QQ/Telegram style).
 */
@Composable
internal fun TeamDotRoleBadge(
    roleTitle: String,
    modifier: Modifier = Modifier,
) {
    val clean = roleTitle.trim()
    if (clean.isEmpty()) return
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(AgclioDesign.radii.xs))
            .background(dsSoftSelectedFill())
            .padding(horizontal = 6.dp, vertical = 1.5.dp),
    ) {
        Text(
            text = clean,
            style = MaterialTheme.typography.labelSmall.copy(
                fontSize = 10.5.sp,
                fontWeight = FontWeight.Medium,
            ),
            color = MaterialTheme.colorScheme.primary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Collapsible top banners docked under the group header:
 * 1) Group Announcement (global context).
 * 2) Pinned Messages (Telegram-style cycling bar for multiple pinned items).
 */
@Composable
internal fun TeamDotGroupBanners(
    announcement: String,
    pinnedMessages: List<TeamDotPinnedMessage>,
    onOpenAnnouncementEditor: () -> Unit,
    onUnpinMessage: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val hasAnnouncement = announcement.isNotBlank()
    val hasPins = pinnedMessages.isNotEmpty()
    if (!hasAnnouncement && !hasPins) return

    val reduced = AgclioDesign.reducedMotion
    var announcementExpanded by remember { mutableStateOf(false) }
    var pinIndex by remember { mutableIntStateOf(0) }
    var pinExpanded by remember { mutableStateOf(false) }
    val safePinIndex = if (pinnedMessages.isEmpty()) 0 else pinIndex.coerceIn(0, pinnedMessages.lastIndex)
    val activePin = pinnedMessages.getOrNull(safePinIndex)

    val bannerShape = RoundedCornerShape(AgclioDesign.radii.md)
    val bannerBg = dsElevatedFloatingSurfaceColor()
    val bannerBorder = BorderStroke(
        width = AgclioDesign.borders.hairline,
        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f),
    )

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = AgclioDesign.spacing.screenHorizontal, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (hasAnnouncement) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(bannerShape)
                    .background(bannerBg)
                    .border(bannerBorder, bannerShape)
                    .clickable { announcementExpanded = !announcementExpanded }
                    .animateContentSize(AppMotion.Springs.disclosureSize(reduced))
                    .padding(horizontal = 12.dp, vertical = 9.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = DsRoundedIcons.Notifications,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp),
)
                    Text(
                        text = stringResource(R.string.team_dot_group_announcement_label),
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.primary,
                    )
                    if (!announcementExpanded) {
                        Text(
                            text = announcement.replace('\n', ' ').trim(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    } else {
                        Box(modifier = Modifier.weight(1f))
                        Text(
                            text = stringResource(R.string.team_dot_action_edit),
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium),
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier
                                .clip(RoundedCornerShape(AgclioDesign.radii.xs))
                                .clickable(onClick = onOpenAnnouncementEditor)
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }
                if (announcementExpanded) {
                    Text(
                        text = announcement.trim(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 6,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        if (activePin != null) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(bannerShape)
                    .background(bannerBg)
                    .border(bannerBorder, bannerShape)
                    .clickable {
                        if (pinnedMessages.size > 1 && !pinExpanded) {
                            pinIndex = (safePinIndex + 1) % pinnedMessages.size
                        } else {
                            pinExpanded = !pinExpanded
                        }
                    }
                    .animateContentSize(AppMotion.Springs.disclosureSize(reduced))
                    .padding(horizontal = 12.dp, vertical = 9.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = DsRoundedIcons.Pin,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.size(15.dp),
)
                    Text(
                        text = activePin.senderName,
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = activePin.content.replace('\n', ' ').trim(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = if (pinExpanded) 4 else 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (pinnedMessages.size > 1) {
                        DsStatusPill(
                            label = "${safePinIndex + 1}/${pinnedMessages.size}",
                            tone = DsStatusTone.NEUTRAL,
                            numeric = true,
                        )
                    }
                    Text(
                        text = stringResource(R.string.team_dot_action_unpin),
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .clip(RoundedCornerShape(AgclioDesign.radii.xs))
                            .clickable { onUnpinMessage(activePin.id) }
                            .padding(horizontal = 4.dp, vertical = 2.dp),
                    )
                }
            }
        }
    }
}

/**
 * Centered subtle gray WeChat/Telegram-style system notice pill (join, leave, rename, nudge, pin).
 */
@Composable
internal fun TeamDotSystemNoticeRow(
    item: TeamDotThreadItem.SystemNotice,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp, horizontal = 24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.055f))
                .padding(horizontal = 10.dp, vertical = 4.dp),
        ) {
            Text(
                text = item.text,
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.5.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
