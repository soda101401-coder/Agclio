package ai.antigem.ui.designsystem

import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.getValue
import ai.antigem.theme.AppMotion
import ai.antigem.theme.LocalReducedMotion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.runtime.remember
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.zIndex
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.foundation.selection.selectable

/** 悬浮菜单与选择器内的标准选项行（柔和灰选中高亮 + 右侧勾选）。 */
@Composable
fun DsChoiceRow(
    title: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    icon: ImageVector? = null,
    leading: (@Composable () -> Unit)? = null,
    badge: String? = null,
    enabled: Boolean = true,
    titleFontWeight: FontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
    shape: Shape = RoundedCornerShape(AgclioDesign.radii.md),
    verticalPadding: Dp = AgclioDesign.spacing.sm,
    titleMaxLines: Int = 1,
    subtitleMaxLines: Int = 2,
) {
    val bg by dsAnimatedSelectionFill(selected)
    val scheme = MaterialTheme.colorScheme
    val minimum = if (enabled) 4.5f else 3f
    val titleColor = dsReadableForeground(bg, if (enabled) scheme.onSurface
        else scheme.onSurface.copy(alpha = AgclioDesign.alpha.disabled), minimum)
    val subtitleColor = dsReadableForeground(bg, scheme.onSurfaceVariant, minimum)
    val iconColor = dsReadableForeground(bg, if (selected) scheme.onSurface else scheme.onSurfaceVariant, 3f)

    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(bg)
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick)
            .defaultMinSize(minHeight = AgclioDesign.sizes.touchTarget)
            .padding(horizontal = AgclioDesign.spacing.md, vertical = verticalPadding),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (leading != null) {
            Box(modifier = Modifier.size(20.dp), contentAlignment = Alignment.Center) { leading() }
            Spacer(Modifier.width(AgclioDesign.spacing.md))
        } else if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = iconColor,
                modifier = Modifier.size(20.dp)
            )
            Spacer(Modifier.width(AgclioDesign.spacing.md))
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = title,
                    modifier = Modifier.weight(1f, fill = false),
                    style = AgclioDesign.typography.rowTitle,
                    fontWeight = titleFontWeight,
                    color = titleColor,
                    maxLines = titleMaxLines,
                    overflow = TextOverflow.Ellipsis
                )
                if (!badge.isNullOrBlank()) {
                    val badgeFill = dsSoftSelectedFill()
                    Surface(
                        shape = RoundedCornerShape(AgclioDesign.radii.pill),
                        color = badgeFill
                    ) {
                        Text(
                            text = badge,
                            style = MaterialTheme.typography.labelMedium,
                            color = dsReadableForeground(badgeFill, scheme.onSurfaceVariant),
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                        )
                    }
                }
            }
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = AgclioDesign.typography.rowSubtitle,
                    color = subtitleColor,
                    maxLines = subtitleMaxLines,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Spacer(Modifier.width(8.dp))
        Box(Modifier.size(AgclioDesign.iconSizes.md), contentAlignment = Alignment.Center) {
            DsAnimatedSelectionCheck(selected, enabled)
        }
    }
}

/** 轻量胶囊预设/筛选芯片（对标设置页风格预设芯片）。 */
@Composable
fun DsPresetChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    leadingIcon: ImageVector? = null,
    enabled: Boolean = true
) {
    val interaction = remember { MutableInteractionSource() }
    val unselectedFill = dsTonalActionFill(
        dsGroupedCardColor(),
        MaterialTheme.colorScheme.onSurface,
        lightweight = true,
    )
    val fill by dsAnimatedSelectionFill(selected, unselectedColor = unselectedFill)
    val baseContent = dsReadableForeground(fill, MaterialTheme.colorScheme.onSurface)
    val baseIconTint = dsReadableForeground(fill, MaterialTheme.colorScheme.onSurfaceVariant, 3f)
    val content = if (enabled) baseContent else baseContent.copy(alpha = AgclioDesign.alpha.disabled)
    val iconTint = if (enabled) baseIconTint else baseIconTint.copy(alpha = AgclioDesign.alpha.disabled)
    val chipShape = RoundedCornerShape(AgclioDesign.radii.pill)
    val tactileEnabled = enabled && !LocalReducedMotion.current
    val tactileState = rememberDsTactileState(DsTactilePreset.BUTTON)
    Box(
        modifier = modifier
            .zIndex(if (tactileEnabled && tactileState.isActive) 1f else 0f)
            .dsTactilePointer(tactileState, enabled = tactileEnabled),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            shape = chipShape,
            color = fill,
            contentColor = content,
            border = null,
            modifier = Modifier
                .matchParentSize()
                .dsTactileShell(tactileState, chipShape, enabled = tactileEnabled),
            content = {}
        )
        CompositionLocalProvider(LocalContentColor provides content) {
            Row(
                modifier = Modifier
                    .clip(chipShape)
                    .semantics { this.selected = selected }
                    .clickable(
                        interactionSource = interaction,
                        indication = null,
                        enabled = enabled,
                        role = Role.Button,
                        onClick = onClick
                    )
                    .dsTactileContent(tactileState, enabled = tactileEnabled)
                    .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.sm),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
            ) {
                if (leadingIcon != null) {
                    Icon(leadingIcon, contentDescription = null, tint = iconTint,
                        modifier = Modifier.size(AgclioDesign.iconSizes.sm))
                }
                Text(
                    text = label,
                    style = AgclioDesign.typography.sectionTitle.copy(fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium),
                    color = content
                )
            }
        }
    }
}

/**
 * Grok 式集中状态语义等级：常态信息使用 [NEUTRAL]，仅真实成功/警告/危险或错误使用语义色。
 */
enum class DsStatusTone {
    NEUTRAL,
    SUCCESS,
    WARNING,
    DANGER
}

@Composable
fun dsStatusContentColor(tone: DsStatusTone): Color = when (tone) {
    DsStatusTone.NEUTRAL -> MaterialTheme.colorScheme.onSurfaceVariant
    DsStatusTone.SUCCESS -> AppColors.current.success
    DsStatusTone.WARNING -> AppColors.current.warning
    DsStatusTone.DANGER -> AppColors.current.danger
}

/** One shared set of rounded feedback icons; a specific neutral DS icon may retain its meaning. */
internal fun dsFeedbackIcon(tone: DsStatusTone, icon: ImageVector? = null): ImageVector = when (tone) {
    DsStatusTone.NEUTRAL -> icon?.takeIf { DsRoundedIcons.contains(it) } ?: DsRoundedIcons.About
    DsStatusTone.SUCCESS -> DsRoundedIcons.Success
    DsStatusTone.WARNING -> DsRoundedIcons.Warning
    DsStatusTone.DANGER -> DsRoundedIcons.Error
}

@Composable
fun DsStatusPill(
    label: String,
    tone: DsStatusTone = DsStatusTone.NEUTRAL,
    icon: ImageVector? = null,
    modifier: Modifier = Modifier,
    lifecycleDot: Boolean = false,
    numeric: Boolean = false,
    preserveIcon: Boolean = false
) {
    val bgColor = dsTonalActionFill(dsGroupedCardColor(), MaterialTheme.colorScheme.onSurface, lightweight = true)
    val contentColor = dsReadableForeground(bgColor, MaterialTheme.colorScheme.onSurface)
    val semanticColor = dsStatusContentColor(tone)
    // Preserve semantic status hues (e.g. green SUCCESS dot on light neutral pills) instead of
    // clamping slightly-below-3:1 greens/ambers to black.
    val iconColor = if (tone == DsStatusTone.NEUTRAL) {
        dsReadableForeground(bgColor, semanticColor, 3f)
    } else {
        semanticColor
    }
    val statusIcon = if (preserveIcon && icon != null) icon
        else if (tone != DsStatusTone.NEUTRAL || icon != null) dsFeedbackIcon(tone, icon) else null
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(AgclioDesign.radii.pill),
        color = bgColor
    ) {
        Row(
            modifier = Modifier.padding(horizontal = AgclioDesign.spacing.sm, vertical = AgclioDesign.spacing.xs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            if (lifecycleDot) {
                Box(Modifier.size(7.dp).background(iconColor, CircleShape))
            } else if (statusIcon != null) {
                Icon(
                    imageVector = statusIcon,
                    contentDescription = null,
                    tint = iconColor,
                    modifier = Modifier.size(14.dp)
                )
            }
            Text(
                text = label,
                style = if (numeric) MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum") else MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium,
                color = contentColor,
                maxLines = 1,
                softWrap = false
            )
        }
    }
}

@Composable
fun DsStatusPill(
    label: String,
    dotColor: Color,
    modifier: Modifier = Modifier
) {
    val tone = when (dotColor) {
        AppColors.current.danger -> DsStatusTone.DANGER
        AppColors.current.warning -> DsStatusTone.WARNING
        AppColors.current.success -> DsStatusTone.SUCCESS
        else -> DsStatusTone.NEUTRAL
    }
    DsStatusPill(label = label, tone = tone, modifier = modifier, lifecycleDot = true)
}

enum class DsEmptyStateKind { PAGE, SEARCH, INLINE }

/**
 * Grok-inspired monochrome empty state: clean line icon + bold near-black title + muted gray subtitle
 * + optional solid high-contrast pill CTA button. No colored background blobs.
 */
@Composable
fun DsEmptyState(
    icon: ImageVector,
    title: String,
    subtitle: String? = null,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    kind: DsEmptyStateKind = DsEmptyStateKind.PAGE
) {
    if (kind == DsEmptyStateKind.INLINE) {
        Row(modifier.fillMaxWidth().padding(vertical = 8.dp, horizontal = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (!subtitle.isNullOrBlank()) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (!actionLabel.isNullOrBlank() && onAction != null) DsButton(actionLabel, onAction)
        }
        return
    }
    val search = kind == DsEmptyStateKind.SEARCH
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = if (search) 20.dp else 32.dp, vertical = if (search) 16.dp else 36.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.size(if (search) 24.dp else 32.dp)
        )
        Spacer(Modifier.height(if (search) 8.dp else 14.dp))
        Text(
            text = title,
            fontSize = if (search) 14.sp else 17.sp,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center
        )
        if (!subtitle.isNullOrBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = subtitle,
                fontSize = 14.sp,
                lineHeight = 20.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center
            )
        }
        if (!actionLabel.isNullOrBlank() && onAction != null) {
            Spacer(Modifier.height(20.dp))
            DsPrimaryPillButton(
                text = actionLabel,
                onClick = onAction
            )
        }
    }
}

/** Non-interactive guidance inside an existing group. Keep the full message visible. */
@Composable
fun DsInlineHint(
    text: String,
    tone: DsStatusTone,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
    ) {
        Icon(
            imageVector = dsFeedbackIcon(tone),
            contentDescription = null,
            tint = dsStatusContentColor(tone),
            modifier = Modifier.size(AgclioDesign.iconSizes.md),
        )
        Text(
            text = text,
            style = AgclioDesign.typography.rowSubtitle,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
    }
}

/** Inline feedback uses a neutral card; semantic color is confined to the leading icon. Long logs fold by default. */
@Composable
fun DsHintBanner(
    text: String,
    icon: ImageVector? = null,
    modifier: Modifier = Modifier,
    tone: DsStatusTone = DsStatusTone.NEUTRAL,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    preserveIcon: Boolean = false
) {
    val fill = dsGroupedCardColor()
    val readableTone = dsReadableForeground(fill, dsStatusContentColor(tone), 3f)
    val readableText = dsReadableForeground(fill, MaterialTheme.colorScheme.onSurface)
    val readableMuted = dsReadableForeground(fill, MaterialTheme.colorScheme.onSurfaceVariant)
    val hasAction = actionLabel != null && onAction != null
    val isCollapsibleLog = remember(text) { dsNotificationHasExpandableDetail(text) }
    val summaryText = remember(text, isCollapsibleLog) {
        if (!isCollapsibleLog) text
        else text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: text
    }
    var detailExpanded by remember(text) { mutableStateOf(false) }
    val disclosureRotation by AppMotion.disclosureRotation(detailExpanded)
    val shape = DsSquircleShape(AgclioDesign.radii.cardGroup)
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .dsSurfaceInnerRim(
                shape = shape,
                tier = DsSurfaceRimTier.TACTILE,
                enabled = fill.alpha > 0.01f,
            ),
        shape = shape,
        color = fill,
        contentColor = readableText
    ) {
        Column(Modifier.fillMaxWidth()) {
            DisableSelection {
                BoxWithConstraints(
                    Modifier
                        .fillMaxWidth()
                        .then(
                            if (isCollapsibleLog) {
                                Modifier
                                    .clip(shape)
                                    .clickable { detailExpanded = !detailExpanded }
                            } else {
                                Modifier
                            }
                        )
                        .padding(horizontal = 14.dp, vertical = 12.dp)
                ) {
                    val bannerMaxWidth = maxWidth
                    val stackAction = bannerMaxWidth < 240.dp ||
                        androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.3f
                    val message: @Composable RowScope.() -> Unit = {
                        Icon(
                            imageVector = if (preserveIcon && icon != null) icon else dsFeedbackIcon(tone, icon),
                            contentDescription = null,
                            tint = readableTone,
                            modifier = Modifier.size(22.dp)
                        )
                        Text(
                            text = summaryText,
                            style = MaterialTheme.typography.bodyMedium,
                            color = readableText,
                            maxLines = if (isCollapsibleLog) 1 else Int.MAX_VALUE,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        if (isCollapsibleLog) {
                            val toggleInteraction = remember { MutableInteractionSource() }
                            Box(
                                modifier = Modifier
                                    .size(32.dp)
                                    .dsOpacityPressFeedback(enabled = true)
                                    .clip(CircleShape)
                                    .clickable(
                                        interactionSource = toggleInteraction,
                                        indication = null,
                                        onClick = { detailExpanded = !detailExpanded }
                                    ),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = DsRoundedIcons.Right,
                                    contentDescription = stringResource(if (detailExpanded) R.string.notice_collapse_details else R.string.notice_expand_details),
                                    tint = readableMuted,
                                    modifier = Modifier
                                        .size(DsRoundedIcons.popoverSize)
                                        .graphicsLayer { rotationZ = disclosureRotation }
                                )
                            }
                        }
                    }
                    if (hasAction && stackAction) {
                        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md), content = message)
                            DsButton(actionLabel!!, onAction!!, modifier = Modifier.align(Alignment.End), kind = DsButtonKind.SECONDARY)
                        }
                    } else {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                            message()
                            if (hasAction) {
                                DsButton(actionLabel!!, onAction!!, modifier = Modifier.widthIn(max = bannerMaxWidth * 0.44f),
                                    kind = DsButtonKind.SECONDARY, minHeight = 36.dp)
                            }
                        }
                    }
                }
            }
            if (isCollapsibleLog) {
                DsExpandableContent(expanded = detailExpanded) {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 14.dp, end = 14.dp, bottom = 12.dp),
                        shape = RoundedCornerShape(AgclioDesign.radii.sm),
                        color = dsGroupedCanvasColor(),
                        tonalElevation = AgclioDesign.elevation.flat
                    ) {
                        SelectionContainer {
                            Text(
                                text = text,
                                style = MaterialTheme.typography.bodySmall,
                                color = readableMuted,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 140.dp)
                                    .verticalScroll(rememberScrollState())
                                    .padding(horizontal = AgclioDesign.spacing.sm, vertical = AgclioDesign.spacing.xs)
                            )
                        }
                    }
                }
            }
        }
    }
}
