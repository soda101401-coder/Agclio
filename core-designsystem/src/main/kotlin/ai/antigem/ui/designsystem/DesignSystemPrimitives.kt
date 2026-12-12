package ai.antigem.ui.designsystem

import androidx.compose.ui.draw.rotate
import androidx.compose.runtime.getValue
import ai.antigem.theme.pressScaleFeedback
import ai.antigem.theme.AppMotion
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.animateContentSize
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
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.theme.LocalDarkWorkspaceUi
import androidx.compose.foundation.LocalIndication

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
    cornerRadius: Dp = AgclioDesign.radii.cardGroup,
    contentPadding: PaddingValues = PaddingValues(AgclioDesign.spacing.cardPadding),
    flat: Boolean = false,
    content: @Composable ColumnScope.() -> Unit
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(cornerRadius),
        color = containerColor,
        contentColor = dsReadableForeground(containerColor, MaterialTheme.colorScheme.onSurface),
        border = BorderStroke(AgclioDesign.borders.hairline, borderColor),
        tonalElevation = AgclioDesign.elevation.flat,
        shadowElevation = if (flat || isAppInDarkTheme() || containerColor.alpha < 1f) 0.dp else 1.dp
    ) {
        Column(
            modifier = Modifier.padding(contentPadding),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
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
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(AgclioDesign.radii.cardGroup),
        color = containerColor,
        contentColor = dsReadableForeground(containerColor, MaterialTheme.colorScheme.onSurface),
        border = if (isDark) BorderStroke(AgclioDesign.borders.hairline, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)) else null,
        tonalElevation = 0.dp,
        shadowElevation = if (isDark || containerColor.alpha < 1f) 0.dp else 0.5.dp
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
    val outer = AgclioDesign.radii.cardGroup
    val inner = AgclioDesign.spacing.xs
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xxs)
    ) {
        repeat(count) { index ->
            Box(
                Modifier.fillMaxWidth()
                    .clip(dsGroupedRowShape(index, count, outside = outer, inside = inner))
                    .background(containerColor)
            ) { item(index) }
        }
    }
}

@Composable
fun DsSectionHeader(
    title: String,
    subtitle: String? = null,
    modifier: Modifier = Modifier,
    trailing: (@Composable RowScope.() -> Unit)? = null
) {
    val labelColumn: @Composable (Modifier) -> Unit = { colMod ->
        Column(
            modifier = colMod,
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xxs)
        ) {
            Text(
                text = title,
                style = AgclioDesign.typography.sectionTitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = AgclioDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f)
                )
            }
        }
    }
    if (trailing == null) {
        labelColumn(modifier.padding(horizontal = 4.dp))
    } else {
        Row(
            modifier = modifier.fillMaxWidth().padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
        ) {
            labelColumn(Modifier.weight(1f))
            trailing()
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
        !enabled -> MaterialTheme.colorScheme.onSurface.copy(alpha = AgclioDesign.alpha.disabled)
        else -> MaterialTheme.colorScheme.onSurface
    }
    val roundedIcon = icon != null && DsRoundedIcons.contains(icon)
    val iconTint = when {
        destructive -> AppColors.danger
        !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = AgclioDesign.alpha.disabled)
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = AgclioDesign.sizes.settingsRowMinHeight)
            .then(if (onClick != null) Modifier.clickable(enabled = enabled, onClick = onClick) else Modifier)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (leading != null || icon != null) {
            Box(modifier = Modifier.size(24.dp), contentAlignment = Alignment.Center) {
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
                    maxLines = 2,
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
            val rotation by AppMotion.disclosureRotation(expanded == true)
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
    size: Dp = AgclioDesign.sizes.topBarCircleButton,
    iconSize: Dp = 20.dp,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerHigh,
    contentColor: Color = MaterialTheme.colorScheme.onSurface,
    shadowElevation: Dp = if (isAppInDarkTheme()) 0.dp else 1.dp,
    border: BorderStroke? = if (isAppInDarkTheme()) BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)) else null,
    onLongClick: (() -> Unit)? = null,
    longClickLabel: String? = null,
    separatedSurface: Boolean = false,
    animatePress: Boolean = true
) {
    val isDark = isAppInDarkTheme()
    val foreground = dsReadableForeground(containerColor, contentColor, 3f)
    val glass = separatedSurface && dsMaterialHasBackdrop() && containerColor.alpha > 0f
    val fill = if (separatedSurface) dsMaterialCardColor(containerColor) else containerColor
    val surfaceColor = if (glass) Color.Transparent else fill
    val resolvedShadow = if (glass || fill.alpha >= 0.85f) shadowElevation else 0.dp
    val shadowMod = if (resolvedShadow > 0.dp) {
        val shadowColor = Color.Black.copy(alpha = if (isDark) 0.48f else 0.14f)
        Modifier.shadow(
            elevation = resolvedShadow,
            shape = CircleShape,
            clip = false,
            ambientColor = shadowColor,
            spotColor = shadowColor
        )
    } else Modifier
    val backdropMod = if (glass) {
        Modifier.clip(CircleShape).background(containerColor.copy(alpha = 1f)).dsMaterialBackdrop(CircleShape, containerColor)
    } else Modifier
    val interaction = remember { MutableInteractionSource() }
    val pressModifier = if (animatePress) Modifier.pressScaleFeedback(interaction) else Modifier
    if (onLongClick != null) {
        Surface(
            shape = CircleShape, color = surfaceColor, shadowElevation = 0.dp, border = border,
            modifier = modifier.size(size).then(pressModifier).then(shadowMod).then(backdropMod)
        ) {
            Box(Modifier.fillMaxSize().combinedClickable(
                interactionSource = interaction, indication = LocalIndication.current, role = Role.Button,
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
        color = surfaceColor,
        shadowElevation = 0.dp,
        border = border,
        modifier = modifier.size(size).then(pressModifier).then(shadowMod).then(backdropMod)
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
        minHeight = AgclioDesign.sizes.primaryPillHeight
    )
}

/** Workspace/chat/editor header: shared slots keep compact content and native system insets. */
@OptIn(ExperimentalMaterial3Api::class)
/** Painted layer for compact top-bar controls; callers retain input, backdrop, and motion. */
@Composable
fun DsTopBarCapsuleSurface(
    color: Color,
    border: BorderStroke,
    modifier: Modifier = Modifier,
    shadowElevation: Dp = AgclioDesign.elevation.flat,
    backdropBase: Color? = null,
    content: @Composable () -> Unit = {},
) {
    val isDark = isAppInDarkTheme()
    val glass = backdropBase != null && dsMaterialHasBackdrop() && backdropBase.alpha > 0f
    val shadowMod = if (shadowElevation > 0.dp && (glass || color.alpha >= 0.85f)) {
        val shadowColor = Color.Black.copy(alpha = if (isDark) 0.48f else 0.14f)
        Modifier.shadow(
            elevation = shadowElevation,
            shape = CircleShape,
            clip = false,
            ambientColor = shadowColor,
            spotColor = shadowColor
        )
    } else Modifier
    val backdropMod = if (glass && backdropBase != null) {
        Modifier.clip(CircleShape).background(backdropBase.copy(alpha = 1f)).dsMaterialBackdrop(CircleShape, backdropBase)
    } else Modifier
    Surface(
        modifier = modifier.then(shadowMod).then(backdropMod),
        shape = CircleShape,
        color = if (glass) Color.Transparent else color,
        border = border,
        shadowElevation = AgclioDesign.elevation.flat,
        content = content,
    )
}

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
    titleLeading: (@Composable () -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {}
) {
    DsTopBarLayout(title, navigationIcon, navigationDescription, onNavigateBack, modifier, scrolled, actions, titleLeading)
}

@Composable
private fun DsTopBarLayout(
    title: String,
    navigationIcon: ImageVector,
    navigationDescription: String?,
    onNavigateBack: () -> Unit,
    modifier: Modifier,
    scrolled: Boolean,
    actions: @Composable RowScope.() -> Unit,
    titleLeading: (@Composable () -> Unit)? = null
) {
    val reduced = AgclioDesign.reducedMotion
    val canvas = dsGroupedCanvasColor()
    val buttonFill = dsMaterialCardColor(dsGroupedCardColor())
    val buttonBorder = BorderStroke(
        AgclioDesign.borders.hairline,
        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
    )
    // 顶部用共享渐隐代替实色分隔：内容滚到顶栏下方时自然淡出，不再出现硬边。
    Column(modifier = modifier.dsTopEdgeMaterial(base = canvas, backdrop = false).fillMaxWidth()) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = AgclioDesign.sizes.listRow)
                .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.xs)
        ) {
            Row(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 56.dp)
                    .semantics { heading() },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
            ) {
                titleLeading?.invoke()
                AnimatedContent(
                    targetState = title,
                    transitionSpec = { AppMotion.Transitions.pageSwitch(reduced) },
                    label = "top_bar_title"
                ) { currentTitle ->
                    Text(
                        text = currentTitle,
                        style = AgclioDesign.typography.pageTitle,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center
                    )
                }
            }
            IconButton(
                onClick = onNavigateBack,
                modifier = Modifier.align(Alignment.CenterStart).size(AgclioDesign.sizes.touchTarget)
            ) {
                DsTopBarCapsuleSurface(
                    color = buttonFill,
                    border = buttonBorder,
                    backdropBase = dsGroupedCardColor(),
                    modifier = Modifier.size(40.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            navigationIcon,
                            contentDescription = navigationDescription,
                            tint = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(AgclioDesign.iconSizes.md)
                        )
                    }
                }
            }
            Row(
                modifier = Modifier.align(Alignment.CenterEnd),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                content = actions
            )
        }
    }
}

/**
 * 2D canvas soft shadow drawn behind floating popovers.
 * Unlike 3D RenderNode [Modifier.shadow], this renders inside offscreen alpha/scale layers
 * so popup shadows fade and scale smoothly from frame 1 instead of popping in at alpha == 1f.
 */
private fun Modifier.dsSoftPopoverShadow(
    elevation: Dp,
    cornerRadius: Dp,
    isDark: Boolean
): Modifier = drawWithCache {
    val elevationPx = elevation.toPx()
    if (elevationPx <= 0f || size.width <= 0f || size.height <= 0f) {
        onDrawBehind {}
    } else {
        val radiusPx = cornerRadius.toPx().coerceAtMost(minOf(size.width, size.height) / 2f)
        val keyBlur = (elevationPx * 0.62f).coerceAtLeast(1f)
        val keyOffsetY = elevationPx * 0.25f
        val ambientBlur = (elevationPx * 0.30f).coerceAtLeast(1f)
        val ambientOffsetY = elevationPx * 0.06f
        val clipPath = android.graphics.Path().apply {
            addRoundRect(0f, 0f, size.width, size.height, radiusPx, radiusPx, android.graphics.Path.Direction.CW)
        }
        val keyPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.FILL
            color = Color.Black.copy(alpha = if (isDark) 0.36f else 0.12f).toArgb()
            maskFilter = android.graphics.BlurMaskFilter(keyBlur, android.graphics.BlurMaskFilter.Blur.NORMAL)
        }
        val ambientPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.FILL
            color = Color.Black.copy(alpha = if (isDark) 0.20f else 0.06f).toArgb()
            maskFilter = android.graphics.BlurMaskFilter(ambientBlur, android.graphics.BlurMaskFilter.Blur.NORMAL)
        }
        onDrawBehind {
            drawIntoCanvas { canvas ->
                val native = canvas.nativeCanvas
                native.save()
                native.clipOutPath(clipPath)
                native.drawRoundRect(0f, keyOffsetY, size.width, size.height + keyOffsetY, radiusPx, radiusPx, keyPaint)
                native.drawRoundRect(0f, ambientOffsetY, size.width, size.height + ambientOffsetY, radiusPx, radiusPx, ambientPaint)
                native.restore()
            }
        }
    }
}

/** 锚定悬浮菜单容器（24dp 圆角 + 独立表面 + 轻量阴影）。 */
@Composable
fun DsFloatingPopover(
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(8.dp),
    containerColor: Color? = null,
    cornerRadius: Dp = AgclioDesign.radii.popover,
    shadowElevation: Dp? = null,
    backdrop: Boolean = false,
    animateSizeChanges: Boolean = false,
    content: @Composable ColumnScope.() -> Unit
) {
    val isDark = isAppInDarkTheme()
    val shape = RoundedCornerShape(cornerRadius)
    val base = containerColor ?: dsElevatedFloatingSurfaceColor()
    val fixedDark = LocalDarkWorkspaceUi.current
    val glass = !fixedDark && backdrop && dsMaterialHasBackdrop() && base.alpha > 0f
    val materialColor = if (fixedDark) base.copy(alpha = 1f) else dsMaterialCardColor(base)
    val resolvedShadow = shadowElevation ?: if (isDark) 14.dp else 16.dp
    val shadowMod = if (resolvedShadow > 0.dp && (glass || materialColor.alpha >= 0.85f)) {
        Modifier.dsSoftPopoverShadow(
            elevation = resolvedShadow,
            cornerRadius = cornerRadius,
            isDark = isDark
        )
    } else Modifier
    val surfaceModifier = if (glass) {
        modifier.then(shadowMod).clip(shape).background(base.copy(alpha = 1f)).dsMaterialBackdrop(shape, base)
    } else {
        modifier.then(shadowMod)
    }
    Surface(
        modifier = surfaceModifier,
        shape = shape,
        color = if (glass) Color.Transparent else materialColor,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(
            AgclioDesign.borders.hairline,
            MaterialTheme.colorScheme.onSurface.copy(alpha = if (isDark) 0.12f else 0.08f)
        ),
        shadowElevation = 0.dp,
        tonalElevation = 0.dp
    ) {
        // Animate the measured content inside Surface so its shape, border and shadow resize together.
        val sizeModifier = if (animateSizeChanges) {
            Modifier.animateContentSize(
                animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, AgclioDesign.reducedMotion),
                alignment = Alignment.TopStart
            )
        } else Modifier
        Column(
            modifier = sizeModifier.padding(contentPadding),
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
            .clip(RoundedCornerShape(14.dp))
            .background(bg)
            .clickable(enabled = enabled, onClick = onClick)
            .defaultMinSize(minHeight = AgclioDesign.sizes.touchTarget)
            .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.xs),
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
                    style = AgclioDesign.typography.rowTitle,
                    fontWeight = titleFontWeight,
                    color = titleColor,
                    maxLines = 1,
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
                    maxLines = 2,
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
    val fill by dsAnimatedSelectionFill(selected, unselectedColor = dsGroupedCardColor())
    val content = dsReadableForeground(fill, MaterialTheme.colorScheme.onSurface)
    val iconTint = dsReadableForeground(fill, MaterialTheme.colorScheme.onSurfaceVariant, 3f)
    Surface(
        onClick = onClick,
        enabled = enabled,
        interactionSource = interaction,
        shape = RoundedCornerShape(AgclioDesign.radii.pill),
        color = fill,
        contentColor = content,
        border = BorderStroke(
            width = if (selected) AgclioDesign.borders.thin else AgclioDesign.borders.hairline,
            color = if (selected) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.25f)
            else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)
        ),
        modifier = modifier.semantics { this.selected = selected }.pressScaleFeedback(interaction)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.sm),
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
        thickness = AgclioDesign.borders.hairline,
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
            .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
    ) {
        DsHairlineDivider(Modifier.weight(1f))
        Row(
            modifier = Modifier.widthIn(max = 260.dp)
                .clip(RoundedCornerShape(AgclioDesign.radii.pill))
                .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
                .padding(horizontal = AgclioDesign.spacing.xs, vertical = AgclioDesign.spacing.xxs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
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
            setBackgroundBlurRadius(0)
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
        shape = RoundedCornerShape(AgclioDesign.radii.md),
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
}

/** An icon-only action with the app's shared press feedback. */
@Composable
fun DsIconButton(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    iconSize: Dp = AgclioDesign.iconSizes.md,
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
            Icon(icon, contentDescription = null, tint = if (canClick || loading) tint else tint.copy(alpha = minOf(tint.alpha, AgclioDesign.alpha.disabled)), modifier = Modifier.size(iconSize))
        }
    }
}
