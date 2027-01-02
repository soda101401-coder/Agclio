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
import androidx.compose.foundation.text.TextAutoSize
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
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.request.CachePolicy
import coil.request.ImageRequest
import com.agclio.ui.components.AGCLIO_ANIMATED_REPEAT_COUNT_PARAM
import java.io.File

/**
 * Single visual avatar for Dot solo/group/owner/member identities. Only defaults have a placeholder surface.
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
    Box(
        modifier = modifier.size(size),
        contentAlignment = Alignment.Center,
    ) {
        when (spec) {
            is DotAvatarSpec.LocalPhoto -> {
                val file = remember(spec.id) { TeamDotAvatarStorage.avatarFile(context, spec.id) }
                var failed by remember(file.absolutePath) { mutableStateOf(false) }
                if (file.isFile && !failed) {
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
                        onError = { failed = true },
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
            is DotAvatarSpec.SymbolText -> TeamDotAvatarGlyph(spec.text, size)
            DotAvatarSpec.None -> TeamDotFallbackAvatarContent(agentKind = agentKind, size = size)
        }
    }
}

@Composable
internal fun TeamDotNotoAvatarImage(
    codepoint: String,
    animated: Boolean,
    size: Dp,
    modifier: Modifier = Modifier,
    repeatCount: Int? = null,
    playbackNonce: Int = 0,
) {
    val context = LocalContext.current
    var assetFile by remember(codepoint, animated) {
        mutableStateOf<File?>(null)
    }
    LaunchedEffect(codepoint, animated) {
        // Keep disk reads and validation off the UI thread; the Noto glyph is
        // immediate while a cached asset is resolved.
        val current = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            TeamDotNotoAvatarCatalog.cachedFileIfReady(context, codepoint, animated)
        }
        assetFile = current
        val needDownload = current == null || (animated && !current.name.endsWith(".webp"))
        if (needDownload) {
            val resolved = TeamDotNotoAvatarCatalog.ensureAsset(context, codepoint, animated)
            if (resolved != null) assetFile = resolved
        }
    }
    val file = assetFile
    var failed by remember(file?.absolutePath) { mutableStateOf(false) }
    LaunchedEffect(file?.absolutePath, failed) {
        // Corrupt/unsupported animated decoding still falls back to the real SVG.
        if (failed && animated && file?.name?.endsWith(".webp") == true) {
            TeamDotNotoAvatarCatalog.ensureAsset(context, codepoint, animated = false)?.let {
                assetFile = it
            }
        }
    }
    if (file != null && !failed) {
        AsyncImage(
            model = remember(file.absolutePath, repeatCount, playbackNonce) {
                ImageRequest.Builder(context)
                    .data(file)
                    .crossfade(false)
                    .apply {
                        if (repeatCount != null) {
                            setParameter(AGCLIO_ANIMATED_REPEAT_COUNT_PARAM, repeatCount)
                            // Avoid sharing a stateful once-played AnimatedImageDrawable across instances.
                            memoryCachePolicy(CachePolicy.DISABLED)
                        }
                        if (playbackNonce != 0) {
                            setParameter("agclio#playback_nonce", playbackNonce, memoryCacheKey = null)
                        }
                    }
                    .build()
            },
            contentDescription = null,
            contentScale = ContentScale.Fit,
            modifier = modifier.size(size),
            onError = { failed = true },
        )
    } else {
        val glyph = remember(codepoint) { TeamDotNotoAvatarCatalog.codepointToUnicode(codepoint) }
        Box(
            modifier = modifier.size(size),
            contentAlignment = Alignment.Center,
        ) {
            TeamDotAvatarGlyph(glyph, size)
        }
    }
}

@Composable
private fun TeamDotAvatarGlyph(text: String, size: Dp) {
    val symbol = remember(text) { completeDotAvatarSymbol(text) }
    if (symbol.isEmpty()) return
    // Measure the whole grapheme(s) into the existing slot, rather than shrinking a badge
    // inside another circle or chopping a multi-codepoint emoji into invalid fragments.
    Text(
        text = symbol,
        style = MaterialTheme.typography.titleMedium.copy(
            fontWeight = FontWeight.SemiBold,
            lineHeight = TextUnit.Unspecified,
            platformStyle = PlatformTextStyle(includeFontPadding = false),
        ),
        autoSize = TextAutoSize.StepBased(
            minFontSize = (size.value * 0.24f).sp,
            maxFontSize = (size.value * 0.91f).sp,
            stepSize = 0.5.sp,
        ),
        color = MaterialTheme.colorScheme.onSurface,
        textAlign = TextAlign.Center,
        maxLines = 1,
        softWrap = false,
    )
}

@Composable
private fun TeamDotFallbackAvatarContent(
    agentKind: AgentKind?,
    size: Dp,
) {
    Box(
        modifier = Modifier.size(size)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .dsBorder(
                width = AgclioDesign.borders.hairline,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f),
                shape = CircleShape,
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (agentKind != null) {
            AgentBrandLogo(agent = agentKind, size = size * 0.62f)
        } else {
            Icon(
                imageVector = DsRoundedIcons.Account,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(size * 0.52f),
            )
        }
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
