package com.agclio.ui.designsystem

import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.runtime.getValue
import com.agclio.core.resources.R
import com.agclio.theme.AppMotion
import com.agclio.theme.ThemeColorStyle
import com.agclio.theme.ThemeManager
import androidx.compose.ui.graphics.lerp
import androidx.compose.animation.animateColorAsState
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.key
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.zIndex
import android.graphics.BlurMaskFilter
import android.graphics.Paint
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppColors
import com.agclio.theme.isAppInDarkTheme
import com.agclio.theme.DsSurfaceLevel
import com.agclio.theme.LocalDarkWorkspaceUi
import com.agclio.theme.LocalSurfaceLevel

/**
 * 公共设计系统纯视觉基础原语（0 业务依赖）。
 * 统一全应用的现代极简、高对比度、柔和分组卡片与悬浮式交互规范。
 */

/** 分组设置页与二级页使用当前主题的画布色。 */
@Composable
fun dsGroupedCanvasColor(): Color = MaterialTheme.colorScheme.surfaceContainerLow

/** Elevated floating chrome surface (popovers, top-bar pills and buttons): bright white in light themes, lifted surface in dark themes. */
@Composable
fun dsElevatedFloatingSurfaceColor(): Color =
    if (isAppInDarkTheme()) MaterialTheme.colorScheme.surfaceContainerHigh
    else MaterialTheme.colorScheme.surfaceContainerLowest

/** Current host surface color at [LocalSurfaceLevel] for tonal controls and disabled fills. */
@Composable
fun dsCurrentSurfaceColor(): Color {
    val level = LocalSurfaceLevel.current
    val isDark = isAppInDarkTheme() || LocalDarkWorkspaceUi.current
    return level.colorOf(MaterialTheme.colorScheme, isDark)
}

/** 分组卡片使用当前层级的下一级表面色，保证嵌套卡片/弹窗在深浅模式下自动分层。 */
@Composable
fun dsGroupedCardColor(): Color {
    val level = LocalSurfaceLevel.current
    val isDark = isAppInDarkTheme() || LocalDarkWorkspaceUi.current
    return when (level) {
        DsSurfaceLevel.Page -> if (LocalDarkWorkspaceUi.current) MaterialTheme.colorScheme.surfaceContainer else AppColors.current.card
        else -> level.next().colorOf(MaterialTheme.colorScheme, isDark)
    }
}

/** 主操作使用当前主题的配对语义色；内置主题保持黑白高对比度。 */
@Composable
fun dsHighContrastFill(): Color = MaterialTheme.colorScheme.primary

/** 与主操作填充色配对的文字与图标色。 */
@Composable
fun dsOnHighContrastFill(): Color = MaterialTheme.colorScheme.onPrimary

/** 柔和选中高亮底色。 */
@Composable
fun dsSoftSelectedFill(): Color = if (LocalDarkWorkspaceUi.current) MaterialTheme.colorScheme.surfaceContainerHighest else AppColors.current.selectedSurface

/** M02: shared selected-surface transition; caller owns its unselected surface. */
@Composable
fun dsAnimatedSelectionFill(
    selected: Boolean,
    unselectedColor: Color = Color.Transparent
): androidx.compose.runtime.State<Color> = animateColorAsState(
    targetValue = if (selected) dsSoftSelectedFill() else unselectedColor,
    animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, AgclioDesign.reducedMotion),
    label = "selection_fill"
)

fun dsGroupedRowShape(
    index: Int,
    count: Int,
    outside: Dp,
    inside: Dp = 0.dp
): DsSquircleShape {
    val top = if (index == 0) outside else inside
    val bottom = if (index == count - 1) outside else inside
    return DsSquircleShape(topStart = top, topEnd = top, bottomStart = bottom, bottomEnd = bottom)
}

/** Single source of truth for static card elevation across grouped cards and rows. */
internal fun dsStaticCardShadow(
    @Suppress("UNUSED_PARAMETER") isDark: Boolean,
    @Suppress("UNUSED_PARAMETER") containerColor: Color,
    @Suppress("UNUSED_PARAMETER") flat: Boolean = false
): Dp = 0.dp

@Composable
fun DsCard(
    modifier: Modifier = Modifier,
    containerColor: Color = dsGroupedCardColor(),
    borderColor: Color? = null,
    cornerRadius: Dp = AgclioDesign.radii.cardGroup,
    contentPadding: PaddingValues = PaddingValues(AgclioDesign.spacing.cardPadding),
    flat: Boolean = false,
    content: @Composable ColumnScope.() -> Unit
) {
    val isDark = isAppInDarkTheme()
    val cardShape = DsSquircleShape(cornerRadius)
    val rimEnabled = borderColor == null && containerColor.alpha > 0.01f
    val cardModifier = modifier
        .fillMaxWidth()
        .dsSurfaceInnerRim(shape = cardShape, tier = DsSurfaceRimTier.TACTILE, enabled = rimEnabled)
    Surface(
        modifier = cardModifier.dsBorder(borderColor?.let { BorderStroke(AgclioDesign.borders.hairline, it) }, cardShape),
        shape = cardShape,
        color = containerColor,
        contentColor = dsReadableForeground(containerColor, MaterialTheme.colorScheme.onSurface),
        border = null,
        tonalElevation = AgclioDesign.elevation.flat,
        shadowElevation = dsStaticCardShadow(isDark, containerColor, flat)
    ) {
        CompositionLocalProvider(LocalSurfaceLevel provides LocalSurfaceLevel.current.next()) {
            DsSpacedColumn(
                modifier = Modifier.padding(contentPadding),
                verticalSpacing = AgclioDesign.spacing.sm,
                content = content
            )
        }
    }
}

/**
 * 柔和分组卡片（使用公共分组圆角；默认无内部 padding，供 [DsSettingsRow] + [DsInsetDivider] 形成连续表面；
 * 也可传入 [contentPadding] 与 [verticalArrangement] 承载表单或内容块）。
 */
@Composable
fun DsGroupedCard(
    modifier: Modifier = Modifier,
    containerColor: Color = dsGroupedCardColor(),
    contentPadding: PaddingValues = PaddingValues(0.dp),
    verticalArrangement: Arrangement.Vertical = Arrangement.Top,
    tactile: Boolean = false,
    content: @Composable ColumnScope.() -> Unit
) {
    val isDark = isAppInDarkTheme()
    val groupShape = DsSquircleShape(AgclioDesign.radii.cardGroup)
    val contentColor = dsReadableForeground(containerColor, MaterialTheme.colorScheme.onSurface)
    val tactilePreset = if (tactile) tactileCardPreset(ThemeManager.popupMotionStyle) else null
    val cardRimEnabled = containerColor.alpha > 0.01f
    if (tactilePreset == null) {
        Surface(
            modifier = modifier
                .fillMaxWidth()
                .dsSurfaceInnerRim(
                    shape = groupShape,
                    tier = DsSurfaceRimTier.TACTILE,
                    enabled = cardRimEnabled,
                ),
            shape = groupShape,
            color = containerColor,
            contentColor = contentColor,
            border = null,
            tonalElevation = AgclioDesign.elevation.flat,
            shadowElevation = dsStaticCardShadow(isDark, containerColor)
        ) {
            CompositionLocalProvider(LocalSurfaceLevel provides LocalSurfaceLevel.current.next()) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(contentPadding),
                    verticalArrangement = verticalArrangement,
                    content = content
                )
            }
        }
        return
    }
    val tactileState = rememberDsTactileState(tactilePreset)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .zIndex(if (tactileState.isActive) 1f else 0f)
            .dsTactilePointer(tactileState, enabled = true),
    ) {
        Surface(
            modifier = Modifier
                .matchParentSize()
                .dsTactileShell(tactileState, groupShape, enabled = true)
                .dsSurfaceInnerRim(
                    shape = groupShape,
                    tier = DsSurfaceRimTier.TACTILE,
                    enabled = cardRimEnabled,
                ),
            shape = groupShape,
            color = containerColor,
            contentColor = contentColor,
            border = null,
            tonalElevation = AgclioDesign.elevation.flat,
            shadowElevation = dsStaticCardShadow(isDark, containerColor),
            content = {}
        )
        CompositionLocalProvider(
            LocalContentColor provides contentColor,
            LocalSurfaceLevel provides LocalSurfaceLevel.current.next()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .dsTactileContent(tactileState, enabled = true)
                    .clip(groupShape)
                    .padding(contentPadding),
                verticalArrangement = verticalArrangement,
                content = content
            )
        }
    }
}

/**
 * Settings navigation/control group: a single unified borderless grouped card (shared group radius)
 * with subtle inset horizontal dividers between adjacent rows.
 */
@Composable
fun DsSettingsGroup(
    count: Int,
    modifier: Modifier = Modifier,
    containerColor: Color = dsGroupedCardColor(),
    dividerStartIndent: Dp = 16.dp,
    item: @Composable (Int) -> Unit
) = DsSettingsGroup(count, modifier, containerColor, dividerStartIndent, itemKey = { it }, item = item)

/** For dynamic groups, the row and its remembered controls follow the actual item identity. */
@Composable
fun DsSettingsGroup(
    count: Int,
    modifier: Modifier = Modifier,
    containerColor: Color = dsGroupedCardColor(),
    dividerStartIndent: Dp = 16.dp,
    itemKey: (Int) -> Any,
    item: @Composable (Int) -> Unit
) {
    if (count <= 0) return
    val isDark = isAppInDarkTheme()
    val shadow = dsStaticCardShadow(isDark, containerColor)
    val groupShape = DsSquircleShape(AgclioDesign.radii.cardGroup)
    val rimEnabled = containerColor.alpha > 0.01f
    val contentColor = dsReadableForeground(containerColor, MaterialTheme.colorScheme.onSurface)
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .dsSurfaceInnerRim(shape = groupShape, tier = DsSurfaceRimTier.TACTILE, enabled = rimEnabled),
        shape = groupShape,
        color = containerColor,
        contentColor = contentColor,
        border = null,
        tonalElevation = AgclioDesign.elevation.flat,
        shadowElevation = shadow
    ) {
        CompositionLocalProvider(LocalSurfaceLevel provides LocalSurfaceLevel.current.next()) {
            Column(modifier = Modifier.fillMaxWidth().clip(groupShape)) {
                DsSettingsGroupRows(count, itemKey) { index ->
                    Box(Modifier.fillMaxWidth()) { item(index) }
                    if (index < count - 1) {
                        DsInsetDivider(startIndent = dividerStartIndent)
                    }
                }
            }
        }
    }
}

/** Keep identity keys at the sibling level so moving a row retains only its own state. */
@Composable
internal fun DsSettingsGroupRows(
    count: Int,
    itemKey: (Int) -> Any,
    item: @Composable (Int) -> Unit,
) {
    repeat(count) { index -> key(itemKey(index)) { item(index) } }
}

@Composable
fun DsSectionHeader(
    title: String,
    subtitle: String? = null,
    modifier: Modifier = Modifier,
    leadingIcon: ImageVector? = null,
    trailingAction: (@Composable () -> Unit)? = null,
    trailing: (@Composable RowScope.() -> Unit)? = null
) {
    val titleStyle = AgclioDesign.typography.sectionTitle
    val labelColumn: @Composable (Modifier) -> Unit = { colMod ->
        Column(
            modifier = colMod,
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xxs)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (leadingIcon != null) {
                    Icon(
                        imageVector = leadingIcon,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(14.dp)
                    )
                }
                Text(
                    text = title,
                    modifier = Modifier.semantics { heading() },
                    style = titleStyle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = AgclioDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f)
                )
            }
        }
    }
    if (trailing == null && trailingAction == null) {
        labelColumn(modifier.padding(horizontal = 6.dp))
    } else {
        Row(
            modifier = modifier.fillMaxWidth().padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
        ) {
            labelColumn(Modifier.weight(1f))
            trailingAction?.invoke()
            trailing?.invoke(this)
        }
    }
}

/**
 * Telegram-style below-card section footer caption rendered on the page canvas.
 * Use for static explanations, scope notes, defaults, and non-blocking neutral hints
 * instead of wrapping neutral prose in a card or [DsHintBanner].
 */
@Composable
fun DsSectionFooter(
    text: String,
    modifier: Modifier = Modifier
) {
    Text(
        text = text,
        style = AgclioDesign.typography.rowSubtitle,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.xs)
    )
}

/**
 * 标准设置项行（54dp 最小行高，支持图标/自定义前导、主副标题、右侧值或箭头、以及危险操作红字模式）。
 */
@Composable
fun DsSettingsRow(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    icon: ImageVector? = null,
    leading: (@Composable () -> Unit)? = null,
    trailingText: String? = null,
    trailing: (@Composable () -> Unit)? = null,
    showChevron: Boolean = false,
    destructive: Boolean = false,
    enabled: Boolean = true,
    expanded: Boolean? = null,
    subtitleMaxLines: Int = 2,
    onClick: (() -> Unit)? = null
) {
    val contentColor = when {
        destructive -> AppColors.current.danger
        !enabled -> MaterialTheme.colorScheme.onSurface.copy(alpha = AgclioDesign.alpha.disabled)
        else -> MaterialTheme.colorScheme.onSurface
    }
    val roundedIcon = icon != null && DsRoundedIcons.contains(icon)
    val iconTint = when {
        destructive -> AppColors.current.danger
        !enabled -> MaterialTheme.colorScheme.onSurface.copy(alpha = AgclioDesign.alpha.disabled)
        else -> MaterialTheme.colorScheme.onSurface
    }
    val rowInteraction = remember { MutableInteractionSource() }
    val rowClickable = onClick != null && enabled
    Row(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = AgclioDesign.sizes.settingsRowMinHeight)
            .then(
                if (onClick != null) {
                    Modifier.clickable(
                        interactionSource = rowInteraction,
                        indication = null,
                        enabled = enabled,
                        onClickLabel = when (expanded) {
                            true -> stringResource(R.string.notice_collapse_details)
                            false -> stringResource(R.string.notice_expand_details)
                            null -> null
                        },
                        onClick = onClick,
                    )
                } else {
                    Modifier
                }
            )
            .dsRowPressHighlight(enabled = rowClickable)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (leading != null || icon != null) {
            Box(modifier = Modifier.defaultMinSize(minWidth = 24.dp, minHeight = 24.dp), contentAlignment = Alignment.Center) {
                if (leading != null) leading()
                else if (icon != null) Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = iconTint,
                    modifier = Modifier.size(if (roundedIcon) DsRoundedIcons.settingsSize else 22.dp)
                )
            }
            Spacer(Modifier.width(14.dp))
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = AgclioDesign.typography.rowTitle,
                color = contentColor,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = AgclioDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = subtitleMaxLines,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        if (!trailingText.isNullOrBlank()) {
            Spacer(Modifier.width(8.dp))
            Text(
                text = trailingText,
                style = AgclioDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (trailing != null) {
            Spacer(Modifier.width(8.dp))
            trailing()
        }
        if (showChevron || expanded != null) {
            val rotation = AppMotion.disclosureRotation(expanded == true)
            Spacer(Modifier.width(4.dp))
            Icon(
                imageVector = DsRoundedIcons.Right,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
                modifier = Modifier
                    .size(20.dp)
                    .graphicsLayer { rotationZ = rotation.value }
            )
        }
    }
}

/** 组内细分隔线（对齐文字左边界，保持柔和连续表面）。 */
@Composable
fun DsInsetDivider(
    modifier: Modifier = Modifier,
    startIndent: Dp = 54.dp,
    endIndent: Dp = AgclioDesign.spacing.lg
) {
    val isDark = isAppInDarkTheme()
    HorizontalDivider(
        modifier = modifier.padding(start = startIndent, end = endIndent),
        thickness = AgclioDesign.borders.hairline,
        color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (isDark) 0.12f else 0.09f)
    )
}

@Composable
fun DsHairlineDivider(
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (isAppInDarkTheme()) 0.12f else 0.09f)
) {
    HorizontalDivider(
        modifier = modifier,
        thickness = AgclioDesign.borders.hairline,
        color = color
    )
}

/** Gemini-style clean centered muted timestamp / boundary label without a capsule background. */
@Composable
fun DsLabeledDivider(
    label: String,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    tint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    onClick: (() -> Unit)? = null
) {
    val labelColor = tint.copy(alpha = 0.78f)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
        contentAlignment = Alignment.Center
    ) {
        Row(
            modifier = Modifier
                .widthIn(max = 280.dp)
                .then(
                    if (onClick != null) {
                        Modifier
                            .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                            .clickable(role = Role.Button, onClick = onClick)
                            .padding(horizontal = AgclioDesign.spacing.sm, vertical = AgclioDesign.spacing.xs)
                    } else {
                        Modifier
                    }
                ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
        ) {
            if (icon != null) {
                Icon(icon, contentDescription = null, tint = labelColor, modifier = Modifier.size(13.dp))
            }
            Text(
                label,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = androidx.compose.ui.text.font.FontWeight.Normal,
                color = labelColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
