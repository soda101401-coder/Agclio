package com.agclio.ui.team

import com.agclio.core.resources.R
import com.agclio.domain.model.AgentKind
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppMotion
import com.agclio.ui.components.AgentBrandLogo
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsButtonSize
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSquircleShape
import com.agclio.ui.designsystem.DsStatusPill
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.designsystem.dsElevatedFloatingSurfaceColor
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import com.agclio.ui.designsystem.dsBorder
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import java.io.File

/**
 * Reusable circular avatar for Dot solo/group/owner/member identities.
 * Supports cropped local photos (`img:`), Google Noto static SVG (`noto:`), Google Noto animated WebP
 * (`noto_anim:`), custom short symbols/text, and falls back to [AgentBrandLogo] or default account icon.
 */
@Composable
internal fun TeamDotAvatarBadge(
    avatarText: String,
    agentKind: AgentKind? = null,
    size: Dp = 44.dp,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val spec = remember(avatarText) { DotAvatarSpec.parse(avatarText) }
    val shape = CircleShape
    val bg = MaterialTheme.colorScheme.surfaceContainerHighest
    Box(
        modifier = modifier
            .size(size)
            .clip(shape)
            .background(bg)
            .dsBorder(
                width = AgclioDesign.borders.hairline,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f),
                shape = shape,
            ),
        contentAlignment = Alignment.Center,
    ) {
        when (spec) {
            is DotAvatarSpec.LocalPhoto -> {
                val file = remember(spec.id) { TeamDotAvatarStorage.avatarFile(context, spec.id) }
                if (file.isFile) {
                    AsyncImage(
                        model = remember(file.absolutePath) {
                            ImageRequest.Builder(context)
                                .data(file)
                                .crossfade(false)
                                .build()
                        },
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.size(size).clip(shape),
                    )
                } else {
                    TeamDotFallbackAvatarContent(agentKind = agentKind, size = size)
                }
            }
            is DotAvatarSpec.NotoStatic -> {
                TeamDotNotoAvatarImage(
                    codepoint = spec.codepoint,
                    animated = false,
                    size = size,
                )
            }
            is DotAvatarSpec.NotoAnimated -> {
                // Keep tiny inline feed avatars static SVG for 120fps scroll smoothness; play animated WebP on larger avatars.
                TeamDotNotoAvatarImage(
                    codepoint = spec.codepoint,
                    animated = size > 22.dp,
                    size = size,
                )
            }
            is DotAvatarSpec.SymbolText -> Text(
                text = spec.text.take(2),
                style = MaterialTheme.typography.titleMedium.copy(
                    fontSize = (size.value * 0.44f).sp,
                    fontWeight = FontWeight.SemiBold,
                ),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                softWrap = false,
            )
            DotAvatarSpec.None -> TeamDotFallbackAvatarContent(agentKind = agentKind, size = size)
        }
    }
}

@Composable
private fun TeamDotNotoAvatarImage(
    codepoint: String,
    animated: Boolean,
    size: Dp,
) {
    val context = LocalContext.current
    var assetFile by remember(codepoint, animated) {
        mutableStateOf<File?>(TeamDotNotoAvatarCatalog.cachedFileIfReady(context, codepoint, animated))
    }
    LaunchedEffect(codepoint, animated) {
        val current = assetFile
        val needDownload = current == null || (animated && !current.name.endsWith(".webp"))
        if (needDownload) {
            val resolved = TeamDotNotoAvatarCatalog.ensureAsset(context, codepoint, animated)
            if (resolved != null) assetFile = resolved
        }
    }
    val file = assetFile
    if (file != null) {
        AsyncImage(
            model = remember(file.absolutePath) {
                ImageRequest.Builder(context)
                    .data(file)
                    .crossfade(false)
                    .build()
            },
            contentDescription = null,
            contentScale = ContentScale.Fit,
            modifier = Modifier.size(size * 0.74f),
        )
    } else {
        val glyph = remember(codepoint) { TeamDotNotoAvatarCatalog.codepointToUnicode(codepoint) }
        Text(
            text = glyph,
            style = MaterialTheme.typography.titleMedium.copy(
                fontSize = (size.value * 0.54f).sp,
            ),
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun TeamDotFallbackAvatarContent(
    agentKind: AgentKind?,
    size: Dp,
) {
    if (agentKind != null) {
        AgentBrandLogo(
            agent = agentKind,
            size = size * 0.62f,
        )
    } else {
        Icon(
            imageVector = DsRoundedIcons.Account,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(size * 0.52f),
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

    val bannerShape = DsSquircleShape(AgclioDesign.radii.cardGroup)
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
                    .dsBorder(bannerBorder, bannerShape)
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
                        DsButton(
                            text = stringResource(R.string.team_dot_action_edit),
                            onClick = onOpenAnnouncementEditor,
                            kind = DsButtonKind.TEXT,
                            size = DsButtonSize.COMPACT,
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
                    .dsBorder(bannerBorder, bannerShape)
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
                    DsButton(
                        text = stringResource(R.string.team_dot_action_unpin),
                        onClick = { onUnpinMessage(activePin.id) },
                        kind = DsButtonKind.TEXT,
                        size = DsButtonSize.COMPACT,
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
