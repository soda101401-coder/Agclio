package ai.antigem.ui.designsystem

import androidx.compose.ui.draw.rotate
import androidx.compose.runtime.getValue
import ai.antigem.theme.pressScaleFeedback
import ai.antigem.theme.AppMotion
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.AnimatedContent
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.material3.IconButton
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.remember

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.ripple
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.GeminiTheme
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.theme.LocalDarkWorkspaceUi

/**
 * 公共设计系统纯视觉基础原语（0 业务依赖）。
 * 统一全应用的现代极简、高对比度、柔和分组卡片与悬浮式交互规范。
 */

/** 分组设置页与二级页使用当前主题的画布色。 */
@Composable
fun dsGroupedCanvasColor(): Color = MaterialTheme.colorScheme.surfaceContainerLow

/** 分组卡片使用当前主题的前景表面色。 */
@Composable
fun dsGroupedCardColor(): Color = if (LocalDarkWorkspaceUi.current) MaterialTheme.colorScheme.surfaceContainer else AppColors.card

/** 主操作使用当前主题的配对语义色；内置主题保持黑白高对比度。 */
@Composable
fun dsHighContrastFill(): Color = MaterialTheme.colorScheme.primary

/** 与主操作填充色配对的文字与图标色。 */
@Composable
fun dsOnHighContrastFill(): Color = MaterialTheme.colorScheme.onPrimary

/** 柔和选中高亮底色。 */
@Composable
fun dsSoftSelectedFill(): Color = if (LocalDarkWorkspaceUi.current) MaterialTheme.colorScheme.surfaceContainerHighest else AppColors.selectedSurface

fun dsGroupedRowShape(
    index: Int,
    count: Int,
    outside: Dp,
    inside: Dp = 4.dp
): RoundedCornerShape {
    val top = if (index == 0) outside else inside
    val bottom = if (index == count - 1) outside else inside
    return RoundedCornerShape(topStart = top, topEnd = top, bottomStart = bottom, bottomEnd = bottom)
}

@Composable
fun DsCard(
    modifier: Modifier = Modifier,
    containerColor: Color = dsGroupedCardColor(),
    borderColor: Color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
    cornerRadius: Dp = AntiGemDesign.radii.cardGroup,
    contentPadding: PaddingValues = PaddingValues(AntiGemDesign.spacing.cardPadding),
    content: @Composable ColumnScope.() -> Unit
) {
    val materialColor = dsMaterialCardColor(containerColor)
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(cornerRadius),
        color = materialColor,
        contentColor = dsReadableForeground(containerColor, MaterialTheme.colorScheme.onSurface),
        border = BorderStroke(AntiGemDesign.borders.hairline, borderColor),
        tonalElevation = AntiGemDesign.elevation.flat,
        shadowElevation = if (isAppInDarkTheme() || materialColor.alpha < 1f) 0.dp else 1.dp
    ) {
        Column(
            modifier = Modifier.padding(contentPadding),
            verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm),
            content = content
        )
    }
}

/**
 * 柔和分组卡片（22dp 圆角，无内部 padding，组内使用 [DsSettingsRow] + [DsInsetDivider] 形成连续表面）。
 */
@Composable
fun DsGroupedCard(
    modifier: Modifier = Modifier,
    containerColor: Color = dsGroupedCardColor(),
    content: @Composable ColumnScope.() -> Unit
) {
    val isDark = isAppInDarkTheme()
    val materialColor = dsMaterialCardColor(containerColor)
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(AntiGemDesign.radii.cardGroup),
        color = materialColor,
        contentColor = dsReadableForeground(containerColor, MaterialTheme.colorScheme.onSurface),
        border = if (isDark) BorderStroke(AntiGemDesign.borders.hairline, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)) else null,
        tonalElevation = 0.dp,
        shadowElevation = if (isDark || materialColor.alpha < 1f) 0.dp else 0.5.dp
    ) {
        Column(modifier = Modifier.fillMaxWidth(), content = content)
    }
}

/**
 * Settings navigation/control group: large outer corners, small inner corners,
 * and a narrow canvas-colored gap between rows. Use DsGroupedCard for uninterrupted
 * forms, previews and other free-form content.
 */
@Composable
fun DsSettingsGroup(
    count: Int,
    modifier: Modifier = Modifier,
    containerColor: Color = dsGroupedCardColor(),
    item: @Composable (Int) -> Unit
) {
    val outer = AntiGemDesign.radii.cardGroup
    val inner = AntiGemDesign.spacing.xs
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.xxs)
    ) {
        repeat(count) { index ->
            Box(
                Modifier.fillMaxWidth()
                    .clip(dsGroupedRowShape(index, count, outside = outer, inside = inner))
                    .background(dsMaterialCardColor(containerColor))
            ) { item(index) }
        }
    }
}

@Composable
fun DsSectionHeader(
    title: String,
    subtitle: String? = null,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier.padding(horizontal = 4.dp),
        verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.xxs)
    ) {
        Text(
            text = title,
            style = AntiGemDesign.typography.sectionTitle,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (!subtitle.isNullOrBlank()) {
            Text(
                text = subtitle,
                style = AntiGemDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f)
            )
        }
    }
}

/**
 * 标准设置项行（58dp 最小行高，支持图标/自定义前导、主副标题、右侧值或箭头、以及危险操作红字模式）。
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
    onClick: (() -> Unit)? = null
) {
    val contentColor = when {
        destructive -> AppColors.danger
        !enabled -> MaterialTheme.colorScheme.onSurface.copy(alpha = AntiGemDesign.alpha.disabled)
        else -> MaterialTheme.colorScheme.onSurface
    }
    val roundedIcon = icon != null && DsRoundedIcons.contains(icon)
    val iconTint = when {
        destructive -> AppColors.danger
        !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = AntiGemDesign.alpha.disabled)
        roundedIcon -> DsRoundedIcons.foreground()
        else -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.86f)
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = AntiGemDesign.sizes.settingsRowMinHeight)
            .then(if (onClick != null) Modifier.clickable(enabled = enabled, onClick = onClick) else Modifier)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (leading != null) {
            Box(modifier = Modifier.size(24.dp), contentAlignment = Alignment.Center) { leading() }
            Spacer(Modifier.width(14.dp))
        } else if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(if (roundedIcon) DsRoundedIcons.settingsSize else 22.dp)
            )
            Spacer(Modifier.width(14.dp))
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = AntiGemDesign.typography.rowTitle,
                color = contentColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = AntiGemDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        if (!trailingText.isNullOrBlank()) {
            Spacer(Modifier.width(8.dp))
            Text(
                text = trailingText,
                style = AntiGemDesign.typography.rowSubtitle,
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
            val rotation by androidx.compose.animation.core.animateFloatAsState(
                targetValue = if (expanded == true) 90f else 0f,
                animationSpec = ai.antigem.theme.AppMotion.standardTween(ai.antigem.theme.AppMotion.Durations.FAST, AntiGemDesign.reducedMotion),
                label = "settings_disclosure"
            )
            Spacer(Modifier.width(4.dp))
            Icon(
                imageVector = DsRoundedIcons.Right,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
                modifier = Modifier.size(20.dp).rotate(rotation)
            )
        }
    }
}

/** 组内细分隔线（对齐文字左边界，保持柔和连续表面）。 */
@Composable
fun DsInsetDivider(
    modifier: Modifier = Modifier,
    startIndent: Dp = 54.dp
) {
    HorizontalDivider(
        modifier = modifier.padding(start = startIndent, end = 16.dp),
        thickness = 0.5.dp,
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
    )
}

/** 悬浮圆形图标按钮（44dp，用于聊天首页顶栏、极简操作入口）。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun DsCircleIconButton(
    icon: ImageVector,
    contentDescription: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = AntiGemDesign.sizes.topBarCircleButton,
    iconSize: Dp = 20.dp,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerHigh,
    contentColor: Color = MaterialTheme.colorScheme.onSurface,
    shadowElevation: Dp = if (isAppInDarkTheme()) 0.dp else 1.dp,
    border: BorderStroke? = if (isAppInDarkTheme()) BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)) else null,
    onLongClick: (() -> Unit)? = null,
    longClickLabel: String? = null
) {
    val foreground = dsReadableForeground(containerColor, contentColor, 3f)
    val interaction = remember { MutableInteractionSource() }
    if (onLongClick != null) {
        Surface(
            shape = CircleShape, color = containerColor, shadowElevation = shadowElevation, border = border,
            modifier = modifier.size(size).pressScaleFeedback(interaction)
        ) {
            Box(Modifier.fillMaxSize().combinedClickable(
                interactionSource = interaction, indication = ripple(), role = Role.Button,
                onClick = onClick, onLongClick = onLongClick, onLongClickLabel = longClickLabel
            ), contentAlignment = Alignment.Center) {
                Icon(icon, contentDescription, tint = foreground, modifier = Modifier.size(iconSize))
            }
        }
        return
    }
    Surface(
        onClick = onClick,
        interactionSource = interaction,
        shape = CircleShape,
        color = containerColor,
        shadowElevation = shadowElevation,
        border = border,
        modifier = modifier.size(size).pressScaleFeedback(interaction)
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = foreground,
                modifier = Modifier.size(iconSize)
            )
        }
    }
}

/** 高对比度胶囊主按钮（浅色黑底白字，深色白底黑字，用于保存、升级、确认等主要操作）。 */
@Composable
fun DsPrimaryPillButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    leadingIcon: ImageVector? = null,
    containerColor: Color = dsHighContrastFill(),
    contentColor: Color = dsOnHighContrastFill()
) {
    DsButton(
        text = text, onClick = onClick, modifier = modifier, enabled = enabled,
        leadingIcon = leadingIcon, containerColor = containerColor, contentColor = contentColor,
        minHeight = AntiGemDesign.sizes.primaryPillHeight
    )
}

/** Workspace/chat/editor header: shared slots keep compact content and native system insets. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DsWorkspaceTopBar(
    title: @Composable () -> Unit,
    navigationIcon: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    expandedHeight: Dp = 64.dp,
    containerColor: Color = MaterialTheme.colorScheme.background,
    actions: @Composable RowScope.() -> Unit = {}
) {
    TopAppBar(
        title = title,
        navigationIcon = navigationIcon,
        actions = actions,
        modifier = modifier,
        expandedHeight = expandedHeight,
        colors = TopAppBarDefaults.topAppBarColors(containerColor = containerColor)
    )
}

/** 统一二级页与设置页顶栏（左侧关闭/返回 + 21sp 粗标题 + 右侧主操作插槽）。 */
@Composable
fun DsTopBar(
    title: String,
    navigationIcon: ImageVector,
    navigationDescription: String?,
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier,
    actions: @Composable RowScope.() -> Unit = {}
) {
    DsTopBarLayout(title, navigationIcon, navigationDescription, onNavigateBack, modifier, false, actions)
}

/** Scroll-aware variant; caller supplies scroll state from its existing list. */
@Composable
fun DsTopBar(
    title: String,
    navigationIcon: ImageVector,
    navigationDescription: String?,
    onNavigateBack: () -> Unit,
    scrolled: Boolean,
    modifier: Modifier = Modifier,
    actions: @Composable RowScope.() -> Unit = {}
) {
    DsTopBarLayout(title, navigationIcon, navigationDescription, onNavigateBack, modifier, scrolled, actions)
}

@Composable
private fun DsTopBarLayout(
    title: String,
    navigationIcon: ImageVector,
    navigationDescription: String?,
    onNavigateBack: () -> Unit,
    modifier: Modifier,
    scrolled: Boolean,
    actions: @Composable RowScope.() -> Unit
) {
    val reduced = AntiGemDesign.reducedMotion
    val background = animateColorAsState(
        targetValue = if (scrolled) dsGroupedCardColor() else dsGroupedCanvasColor(),
        animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, reduced),
        label = "top_bar_surface"
    ).value
    Row(
        modifier = modifier
            .background(background)
            .fillMaxWidth()
            .defaultMinSize(minHeight = AntiGemDesign.sizes.listRow)
            .padding(horizontal = AntiGemDesign.spacing.md, vertical = AntiGemDesign.spacing.xxs),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(
            onClick = onNavigateBack,
            modifier = Modifier.size(AntiGemDesign.sizes.touchTarget)
        ) {
            Icon(navigationIcon, contentDescription = navigationDescription,
                tint = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.size(AntiGemDesign.iconSizes.lg))
        }
        Spacer(Modifier.width(AntiGemDesign.spacing.xs))
        AnimatedContent(
            targetState = title,
            modifier = Modifier.weight(1f).semantics { heading() },
            transitionSpec = { AppMotion.Transitions.pageSwitch(reduced) },
            label = "top_bar_title"
        ) { currentTitle ->
            Text(
                text = currentTitle,
                style = AntiGemDesign.typography.pageTitle,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.xs),
            content = actions
        )
    }
}

/** 锚定悬浮菜单容器（24dp 圆角 + 独立表面 + 轻量阴影）。 */
@Composable
fun DsFloatingPopover(
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(8.dp),
    containerColor: Color? = null,
    cornerRadius: Dp = AntiGemDesign.radii.popover,
    shadowElevation: Dp? = null,
    backdrop: Boolean = false,
    content: @Composable ColumnScope.() -> Unit
) {
    val isDark = isAppInDarkTheme()
    val shape = RoundedCornerShape(cornerRadius)
    val base = containerColor ?: dsGroupedCanvasColor()
    val fixedDark = LocalDarkWorkspaceUi.current
    val glass = !fixedDark && backdrop && dsMaterialHasBackdrop() && base.alpha > 0f
    val materialColor = if (fixedDark) base.copy(alpha = 1f) else dsMaterialCardColor(base)
    Surface(
        modifier = if (glass) modifier.clip(shape).background(base.copy(alpha = 1f)).dsMaterialBackdrop(shape, base) else modifier,
        shape = shape,
        color = if (glass) Color.Transparent else materialColor,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(
            AntiGemDesign.borders.hairline,
            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
        ),
        shadowElevation = if (glass || materialColor.alpha < 1f) 0.dp else shadowElevation ?: if (isDark) 0.dp else 2.dp,
        tonalElevation = 0.dp
    ) {
        Column(
            modifier = Modifier.padding(contentPadding),
            verticalArrangement = Arrangement.spacedBy(2.dp),
            content = content
        )
    }
}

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
    titleFontWeight: FontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium
) {
    val bg by animateColorAsState(
        targetValue = if (selected) dsSoftSelectedFill() else Color.Transparent,
        animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, AntiGemDesign.reducedMotion),
        label = "choice_selection"
    )
    val scheme = MaterialTheme.colorScheme
    val minimum = if (enabled) 4.5f else 3f
    val titleColor = dsReadableForeground(bg, if (enabled) scheme.onSurface
        else scheme.onSurface.copy(alpha = AntiGemDesign.alpha.disabled), minimum)
    val subtitleColor = dsReadableForeground(bg, scheme.onSurfaceVariant, minimum)
    val iconColor = dsReadableForeground(bg, if (selected) scheme.onSurface else scheme.onSurfaceVariant, 3f)

    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(bg)
            .clickable(enabled = enabled, onClick = onClick)
            .defaultMinSize(minHeight = AntiGemDesign.sizes.touchTarget)
            .padding(horizontal = AntiGemDesign.spacing.md, vertical = AntiGemDesign.spacing.xs),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (leading != null) {
            Box(modifier = Modifier.size(20.dp), contentAlignment = Alignment.Center) { leading() }
            Spacer(Modifier.width(AntiGemDesign.spacing.md))
        } else if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = iconColor,
                modifier = Modifier.size(20.dp)
            )
            Spacer(Modifier.width(AntiGemDesign.spacing.md))
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = title,
                    style = AntiGemDesign.typography.rowTitle,
                    fontWeight = titleFontWeight,
                    color = titleColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (!badge.isNullOrBlank()) {
                    val badgeFill = dsSoftSelectedFill()
                    Surface(
                        shape = RoundedCornerShape(AntiGemDesign.radii.pill),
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
                    style = AntiGemDesign.typography.rowSubtitle,
                    color = subtitleColor,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Spacer(Modifier.width(8.dp))
        Box(Modifier.size(AntiGemDesign.iconSizes.md), contentAlignment = Alignment.Center) {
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
    leadingIcon: ImageVector? = null
) {
    val interaction = remember { MutableInteractionSource() }
    val fill by animateColorAsState(
        targetValue = if (selected) dsSoftSelectedFill() else dsGroupedCardColor(),
        animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, AntiGemDesign.reducedMotion),
        label = "preset_selection"
    )
    val content = dsReadableForeground(fill, MaterialTheme.colorScheme.onSurface)
    val iconTint = dsReadableForeground(fill, MaterialTheme.colorScheme.onSurfaceVariant, 3f)
    Surface(
        onClick = onClick,
        interactionSource = interaction,
        shape = RoundedCornerShape(AntiGemDesign.radii.pill),
        color = fill,
        contentColor = content,
        border = BorderStroke(
            width = if (selected) AntiGemDesign.borders.thin else AntiGemDesign.borders.hairline,
            color = if (selected) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.25f)
            else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)
        ),
        modifier = modifier.semantics { this.selected = selected }.pressScaleFeedback(interaction)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = AntiGemDesign.spacing.lg, vertical = AntiGemDesign.spacing.sm),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.xs)
        ) {
            if (leadingIcon != null) {
                Icon(leadingIcon, contentDescription = null, tint = iconTint,
                    modifier = Modifier.size(AntiGemDesign.iconSizes.sm))
            }
            Text(
                text = label,
                style = AntiGemDesign.typography.sectionTitle.copy(fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium),
                color = content
            )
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
    DsStatusTone.SUCCESS -> AppColors.success
    DsStatusTone.WARNING -> AppColors.warning
    DsStatusTone.DANGER -> AppColors.danger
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
    val iconColor = dsReadableForeground(bgColor, dsStatusContentColor(tone), 3f)
    val statusIcon = if (preserveIcon && icon != null) icon
        else if (tone != DsStatusTone.NEUTRAL || icon != null) dsFeedbackIcon(tone, icon) else null
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(AntiGemDesign.radii.pill),
        color = bgColor
    ) {
        Row(
            modifier = Modifier.padding(horizontal = AntiGemDesign.spacing.sm, vertical = AntiGemDesign.spacing.xs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            if (lifecycleDot && tone in listOf(DsStatusTone.NEUTRAL, DsStatusTone.SUCCESS)) {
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
                color = contentColor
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
        AppColors.danger -> DsStatusTone.DANGER
        AppColors.warning -> DsStatusTone.WARNING
        AppColors.success -> DsStatusTone.SUCCESS
        else -> DsStatusTone.NEUTRAL
    }
    DsStatusPill(label = label, tone = tone, modifier = modifier, lifecycleDot = true)
}

@Composable
fun DsHairlineDivider(
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
) {
    HorizontalDivider(
        modifier = modifier,
        thickness = AntiGemDesign.borders.hairline,
        color = color
    )
}

/** A quiet timeline separator for dates, model changes and other conversation boundaries. */
@Composable
fun DsLabeledDivider(
    label: String,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    tint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    onClick: (() -> Unit)? = null
) {
    Row(
        modifier = modifier.fillMaxWidth()
            .padding(horizontal = AntiGemDesign.spacing.lg, vertical = AntiGemDesign.spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)
    ) {
        DsHairlineDivider(Modifier.weight(1f))
        Row(
            modifier = Modifier.widthIn(max = 260.dp)
                .clip(RoundedCornerShape(AntiGemDesign.radii.pill))
                .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
                .padding(horizontal = AntiGemDesign.spacing.xs, vertical = AntiGemDesign.spacing.xxs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.xs)
        ) {
            if (icon != null) {
                Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(13.dp))
            }
            Text(
                label,
                style = MaterialTheme.typography.labelMedium,
                color = tint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        DsHairlineDivider(Modifier.weight(1f))
    }
}

/**
 * Plain floating Dialog window. Compose owns the surface, shadow and motion;
 * the platform window must not introduce a second background, shadow, or animation.
 */
@Composable
fun ApplyPlainPopoverWindow(
    gravity: Int = android.view.Gravity.CENTER,
    yOffsetDp: Dp = 0.dp,
    matchParentWidth: Boolean = false,
    xOffsetDp: Dp = 0.dp
) {
    val view = androidx.compose.ui.platform.LocalView.current
    val window = (view.parent as? androidx.compose.ui.window.DialogWindowProvider)?.window
    val density = androidx.compose.ui.platform.LocalDensity.current
    val xPx = with(density) { xOffsetDp.roundToPx() }
    val yPx = with(density) { yOffsetDp.roundToPx() }
    androidx.compose.runtime.DisposableEffect(window, gravity, xPx, yPx, matchParentWidth) {
        window?.apply {
            clearFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND or
                android.view.WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
            setDimAmount(0f)
            setWindowAnimations(0)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                setBackgroundBlurRadius(0)
            }
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
            decorView.elevation = 0f
            setGravity(gravity)
            attributes = attributes.apply { x = xPx; y = yPx }
            setLayout(
                if (matchParentWidth) android.view.WindowManager.LayoutParams.MATCH_PARENT
                else android.view.WindowManager.LayoutParams.WRAP_CONTENT,
                android.view.WindowManager.LayoutParams.WRAP_CONTENT
            )
        }
        onDispose { }
    }
}

/**
 * Applies Android 12+ (API 31-37+) native **card-local** frosted glass blur (`setBackgroundBlurRadius`)
 * to a compact `WRAP_CONTENT` Dialog popover without blurring or dimming the rest of the screen.
 */
@Composable
fun ApplyPopoverWindowBlur(
    blurRadiusPx: Int = 40,
    gravity: Int = android.view.Gravity.CENTER,
    xOffsetDp: Dp = 0.dp,
    yOffsetDp: Dp = 0.dp,
    cornerRadiusDp: Dp = AntiGemDesign.radii.popover
) {
    val view = androidx.compose.ui.platform.LocalView.current
    val density = androidx.compose.ui.platform.LocalDensity.current
    val isDark = isAppInDarkTheme()
    val xPx = with(density) { xOffsetDp.roundToPx() }
    val yPx = with(density) { yOffsetDp.roundToPx() }
    val cornerPx = with(density) { cornerRadiusDp.toPx() }
    androidx.compose.runtime.SideEffect {
        val window = (view.parent as? androidx.compose.ui.window.DialogWindowProvider)?.window ?: return@SideEffect
        window.setDimAmount(0f)
        window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
        window.setLayout(
            android.view.WindowManager.LayoutParams.WRAP_CONTENT,
            android.view.WindowManager.LayoutParams.WRAP_CONTENT
        )
        window.setGravity(gravity)
        window.attributes = window.attributes.apply {
            x = xPx
            y = yPx
        }
        val bg = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = cornerPx
            setColor(
                if (isDark) android.graphics.Color.argb(180, 27, 27, 30)
                else android.graphics.Color.argb(205, 255, 255, 255)
            )
        }
        window.setBackgroundDrawable(bg)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            runCatching {
                window.setBackgroundBlurRadius(blurRadiusPx)
            }
        }
    }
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

/** Inline feedback uses a neutral card; semantic color is confined to the leading icon. */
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
    val hasAction = actionLabel != null && onAction != null
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(AntiGemDesign.radii.md),
        color = fill,
        contentColor = readableText
    ) {
        BoxWithConstraints(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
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
                    text = text,
                    style = MaterialTheme.typography.bodyMedium,
                    color = readableText,
                    modifier = Modifier.weight(1f)
                )
            }
            if (hasAction && stackAction) {
                Column(verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.md), content = message)
                    DsButton(actionLabel!!, onAction!!, modifier = Modifier.align(Alignment.End), kind = DsButtonKind.SECONDARY)
                }
            } else {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
                    message()
                    if (hasAction) {
                        DsButton(actionLabel!!, onAction!!, modifier = Modifier.widthIn(max = bannerMaxWidth * 0.44f),
                            kind = DsButtonKind.SECONDARY, minHeight = 36.dp)
                    }
                }
            }
        }
    }
}

@Preview(name = "DsPrimitives - Light", showBackground = true)
@Composable
private fun DsPrimitivesLightPreview() {
    GeminiTheme(darkTheme = false) {
        Column(
            Modifier
                .background(dsGroupedCanvasColor())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            DsSectionHeader("基础原语预览", "独立设计系统组件，0 业务依赖")
            DsGroupedCard {
                DsSettingsRow(title = "标准设置项", subtitle = "58dp 行高与柔和分组表面", showChevron = true, onClick = {})
                DsInsetDivider()
                DsSettingsRow(title = "退出登录", destructive = true, onClick = {})
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DsStatusPill("运行中", AppColors.success)
                DsPrimaryPillButton("保存", onClick = {})
            }
        }
    }
}

@Preview(name = "DsPrimitives - Dark", showBackground = true)
@Composable
private fun DsPrimitivesDarkPreview() {
    GeminiTheme(darkTheme = true) {
        DsPrimitivesLightPreview()
    }
}

/** An icon-only action with the app's shared press feedback. */
@Composable
fun DsIconButton(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    iconSize: Dp = AntiGemDesign.iconSizes.md,
    enabled: Boolean = true,
    loading: Boolean = false,
    loadingIndicatorSize: Dp = iconSize
) {
    val interactionSource = remember { MutableInteractionSource() }
    val canClick = enabled && !loading
    IconButton(
        onClick = onClick,
        modifier = modifier.semantics { contentDescription = label }.pressScaleFeedback(interactionSource),
        enabled = canClick,
        interactionSource = interactionSource
    ) {
        if (loading) {
            DsActivityIndicator(modifier = Modifier.size(loadingIndicatorSize), color = tint)
        } else {
            Icon(icon, contentDescription = null, tint = if (canClick || loading) tint else tint.copy(alpha = minOf(tint.alpha, AntiGemDesign.alpha.disabled)), modifier = Modifier.size(iconSize))
        }
    }
}
