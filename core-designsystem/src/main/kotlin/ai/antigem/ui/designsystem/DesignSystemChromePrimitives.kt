package ai.antigem.ui.designsystem

import ai.antigem.theme.AppMotion
import ai.antigem.theme.LocalReducedMotion
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.AnimatedContent
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.zIndex
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.theme.LocalDarkWorkspaceUi

/**
 * Transparent placeholder border for floating glass controls; edge definition is owned by the
 * unified 45° bipolar specular rim in [dsSubtleSpecularHighlight] so no uniform gray box sits
 * over the tapered glass waist.
 */
@Composable
fun dsFloatingControlBorder(): BorderStroke = BorderStroke(0.dp, Color.Transparent)

/** Native GPU micro-elevation lifting floating glass controls cleanly off light and dark canvases. */
fun Modifier.dsFloatingControlElevation(
    shape: Shape = CircleShape,
    isDark: Boolean = false,
    enabled: Boolean = true,
): Modifier = if (!enabled) this else shadow(
    elevation = if (isDark) 2.dp else 3.dp,
    shape = shape,
    clip = false,
    ambientColor = Color(0xFF0F172A).copy(alpha = if (isDark) 0.36f else 0.10f),
    spotColor = Color(0xFF0F172A).copy(alpha = if (isDark) 0.44f else 0.14f),
)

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
    @Suppress("UNUSED_PARAMETER") shadowElevation: Dp = 0.dp,
    border: BorderStroke? = dsFloatingControlBorder(),
    onLongClick: (() -> Unit)? = null,
    longClickLabel: String? = null,
    separatedSurface: Boolean = false,
    animatePress: Boolean = true
) {
    val foreground = dsReadableForeground(containerColor, contentColor, 3f)
    val glass = separatedSurface && dsMaterialHasBackdrop() && containerColor.alpha > 0f
    val fill = if (separatedSurface) dsMaterialCardColor(containerColor) else containerColor
    val surfaceColor = if (glass) Color.Transparent else fill
    val isDark = isAppInDarkTheme()
    val useLiquidCapsulePress = separatedSurface && containerColor.alpha > 0f
    val elevationMod = Modifier.dsFloatingControlElevation(
        shape = CircleShape,
        isDark = isDark,
        enabled = useLiquidCapsulePress,
    )
    val backdropMod = when {
        glass -> Modifier.dsMaterialBackdrop(CircleShape, containerColor, pressedScale = if (animatePress) 1.10f else 1f)
        useLiquidCapsulePress -> Modifier.dsSubtleSpecularHighlight(CircleShape)
        else -> Modifier
    }
    val interaction = remember { MutableInteractionSource() }
    val reducedMotion = LocalReducedMotion.current
    val tactileCapsule = useLiquidCapsulePress && !glass && animatePress && !reducedMotion
    val tactileState = rememberDsTactileState(DsTactilePreset.CAPSULE)
    val opacityPressMod = if (!useLiquidCapsulePress && animatePress) {
        Modifier.dsOpacityPressFeedback(enabled = true)
    } else {
        Modifier
    }
    val clickMod = if (onLongClick != null) {
        Modifier.combinedClickable(
            interactionSource = interaction,
            indication = null,
            role = Role.Button,
            onClick = onClick,
            onLongClick = onLongClick,
            onLongClickLabel = longClickLabel,
        )
    } else {
        Modifier.clickable(
            interactionSource = interaction,
            indication = null,
            role = Role.Button,
            onClick = onClick,
        )
    }
    if (tactileCapsule) {
        Box(
            modifier = modifier
                .size(size)
                .zIndex(if (tactileState.isActive) 1f else 0f)
                .dsTactilePointer(tactileState, enabled = true),
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                shape = CircleShape,
                color = surfaceColor,
                shadowElevation = 0.dp,
                border = border,
                modifier = Modifier
                    .matchParentSize()
                    .dsTactileShell(tactileState, CircleShape, enabled = true)
                    .then(elevationMod)
                    .then(backdropMod),
                content = {},
            )
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clip(CircleShape)
                    .then(clickMod)
                    .dsTactileContent(tactileState, enabled = true),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = contentDescription,
                    tint = foreground,
                    modifier = Modifier.size(iconSize),
                )
            }
        }
        return
    }
    Surface(
        shape = CircleShape,
        color = surfaceColor,
        shadowElevation = 0.dp,
        border = border,
        modifier = modifier.size(size).then(opacityPressMod).then(elevationMod).then(backdropMod)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .then(clickMod),
            contentAlignment = Alignment.Center
        ) {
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
    @Suppress("UNUSED_PARAMETER") shadowElevation: Dp = AgclioDesign.elevation.flat,
    backdropBase: Color? = null,
    content: @Composable () -> Unit = {},
) {
    val isDark = isAppInDarkTheme()
    val hasFloatingSurface = backdropBase != null && backdropBase.alpha > 0f
    val glass = hasFloatingSurface && dsMaterialHasBackdrop()
    val elevationMod = Modifier.dsFloatingControlElevation(
        shape = CircleShape,
        isDark = isDark,
        enabled = hasFloatingSurface,
    )
    val backdropMod = when {
        glass && backdropBase != null -> Modifier.dsMaterialBackdrop(CircleShape, backdropBase, pressedScale = 1.06f)
        hasFloatingSurface -> Modifier.dsSubtleSpecularHighlight(CircleShape)
        else -> Modifier
    }
    Surface(
        modifier = modifier.then(elevationMod).then(backdropMod),
        shape = CircleShape,
        color = if (glass) Color.Transparent else color,
        border = border,
        shadowElevation = AgclioDesign.elevation.flat,
        content = content,
    )
}

/** One clickable icon slot inside [DsTopBarActionCapsule]. */
@Immutable
data class DsTopBarCapsuleAction(
    val icon: ImageVector,
    val contentDescription: String?,
    val onClick: () -> Unit,
    val enabled: Boolean = true,
    val tint: Color? = null,
    val menuContent: (@Composable () -> Unit)? = null,
)

/**
 * Shared 40dp glass pill grouping 2–3 peer top-bar icon actions (e.g. `+` and `⚙`) inside a
 * single capsule surface instead of splitting them into separate pills. Inherits liquid-glass
 * refraction, frosted blur, finger-following glow, and Q-弹 bounce from [DsTopBarCapsuleSurface],
 * while each slot keeps its own hit target, semantics, and finger-anchored press feedback.
 */
@Composable
fun DsTopBarActionCapsule(
    actions: List<DsTopBarCapsuleAction>,
    modifier: Modifier = Modifier,
    height: Dp = 40.dp,
    containerColor: Color = dsMaterialCardColor(dsGroupedCardColor()),
    backdropBase: Color? = dsGroupedCardColor(),
    border: BorderStroke = dsFloatingControlBorder(),
    shadowElevation: Dp = AgclioDesign.elevation.flat,
) {
    if (actions.isEmpty()) return
    val slotSize = (height - 4.dp).coerceAtLeast(32.dp)
    val defaultTint = MaterialTheme.colorScheme.onSurface
    DsTopBarCapsuleSurface(
        color = containerColor,
        border = border,
        modifier = modifier,
        shadowElevation = shadowElevation,
        backdropBase = backdropBase,
    ) {
        Row(
            modifier = Modifier
                .height(height)
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            actions.forEach { action ->
                val baseTint = action.tint ?: defaultTint
                val resolvedTint = if (action.enabled) {
                    baseTint
                } else {
                    baseTint.copy(alpha = minOf(baseTint.alpha, AgclioDesign.alpha.disabled))
                }
                val slotInteraction = remember { MutableInteractionSource() }
                Box(
                    modifier = Modifier
                        .size(slotSize)
                        .clip(CircleShape)
                        .dsOpacityPressFeedback(enabled = action.enabled)
                        .clickable(
                            interactionSource = slotInteraction,
                            indication = null,
                            enabled = action.enabled,
                            role = Role.Button,
                            onClick = action.onClick,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = action.icon,
                        contentDescription = action.contentDescription,
                        tint = resolvedTint,
                        modifier = Modifier.size(AgclioDesign.iconSizes.md),
                    )
                    action.menuContent?.invoke()
                }
            }
        }
    }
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
    containerColor: Color = dsGroupedCanvasColor(),
    applyEdgeMaterial: Boolean = true,
    centerContent: (@Composable () -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {}
) {
    DsTopBarLayout(
        title = title,
        navigationIcon = navigationIcon,
        navigationDescription = navigationDescription,
        onNavigateBack = onNavigateBack,
        modifier = modifier,
        scrolled = false,
        actions = actions,
        centerContent = centerContent,
        containerColor = containerColor,
        applyEdgeMaterial = applyEdgeMaterial
    )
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
    titleTrailing: (@Composable () -> Unit)? = null,
    onTitleClick: (() -> Unit)? = null,
    titleClickDescription: String? = null,
    titleHorizontalPadding: Dp = 56.dp,
    containerColor: Color = dsGroupedCanvasColor(),
    applyEdgeMaterial: Boolean = true,
    centerContent: (@Composable () -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {}
) {
    DsTopBarLayout(
        title = title,
        navigationIcon = navigationIcon,
        navigationDescription = navigationDescription,
        onNavigateBack = onNavigateBack,
        modifier = modifier,
        scrolled = scrolled,
        actions = actions,
        titleLeading = titleLeading,
        titleTrailing = titleTrailing,
        centerContent = centerContent,
        onTitleClick = onTitleClick,
        titleClickDescription = titleClickDescription,
        titleHorizontalPadding = titleHorizontalPadding,
        containerColor = containerColor,
        applyEdgeMaterial = applyEdgeMaterial
    )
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
    titleLeading: (@Composable () -> Unit)? = null,
    titleTrailing: (@Composable () -> Unit)? = null,
    centerContent: (@Composable () -> Unit)? = null,
    onTitleClick: (() -> Unit)? = null,
    titleClickDescription: String? = null,
    titleHorizontalPadding: Dp = 56.dp,
    containerColor: Color = dsGroupedCanvasColor(),
    applyEdgeMaterial: Boolean = true
) {
    val reduced = AgclioDesign.reducedMotion
    val hostProvidedScrim = LocalDsTopBarEdgeMaterialProvided.current
    val buttonFill = dsMaterialCardColor(dsGroupedCardColor())
    val buttonBorder = dsFloatingControlBorder()
    // 顶部用共享 Telegram 式渐进模糊与柔边渐隐代替实色分隔；当由 DsPageFrame(overlayHeader=true) 统一承载时不再重复叠加。
    val scrimModifier = if (applyEdgeMaterial && !hostProvidedScrim) {
        Modifier.dsTopEdgeMaterial(base = containerColor, backdrop = true)
    } else {
        Modifier
    }
    Column(modifier = modifier.then(scrimModifier).fillMaxWidth()) {
        val minRowHeight = AgclioDesign.sizes.listRow
        val slotGap = AgclioDesign.spacing.sm
        Layout(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.xs),
            content = {
                val navInteraction = remember { MutableInteractionSource() }
                Box(
                    modifier = Modifier
                        .layoutId("nav")
                        .size(AgclioDesign.sizes.touchTarget)
                        .clickable(
                            interactionSource = navInteraction,
                            indication = null,
                            role = Role.Button,
                            onClick = onNavigateBack
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    val navTactileEnabled = !dsMaterialHasBackdrop() && !reduced
                    val navTactile = rememberDsTactileState(DsTactilePreset.CAPSULE)
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .zIndex(if (navTactileEnabled && navTactile.isActive) 1f else 0f)
                            .dsTactilePointer(navTactile, enabled = navTactileEnabled),
                        contentAlignment = Alignment.Center,
                    ) {
                        DsTopBarCapsuleSurface(
                            color = buttonFill,
                            border = buttonBorder,
                            backdropBase = dsGroupedCardColor(),
                            modifier = Modifier
                                .matchParentSize()
                                .dsTactileShell(navTactile, CircleShape, enabled = navTactileEnabled)
                        )
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .clip(CircleShape)
                                .dsTactileContent(navTactile, enabled = navTactileEnabled),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                navigationIcon,
                                contentDescription = navigationDescription,
                                tint = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.size(AgclioDesign.iconSizes.md)
                            )
                        }
                    }
                }

                Box(
                    modifier = Modifier.layoutId("center"),
                    contentAlignment = Alignment.Center
                ) {
                    if (centerContent != null) {
                        centerContent()
                    } else {
                        val titleBody: @Composable (Modifier) -> Unit = { rowMod ->
                            Row(
                                modifier = rowMod,
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
                            ) {
                                titleLeading?.invoke()
                                AnimatedContent(
                                    targetState = title,
                                    transitionSpec = { AppMotion.Transitions.pageSwitch(reduced) },
                                    modifier = Modifier.weight(1f, fill = false),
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
                                titleTrailing?.invoke()
                            }
                        }
                        if (onTitleClick != null) {
                            val titleInteraction = remember { MutableInteractionSource() }
                            val glassTitleCapsule = dsMaterialHasBackdrop()
                            val titleTactileEnabled = !glassTitleCapsule && !reduced
                            val titleTactile = rememberDsTactileState(DsTactilePreset.CAPSULE)
                            Box(
                                modifier = Modifier
                                    .then(
                                        if (glassTitleCapsule) Modifier
                                        else Modifier.animateContentSize(AppMotion.Springs.snappy(reduced))
                                    )
                                    .zIndex(if (titleTactileEnabled && titleTactile.isActive) 1f else 0f)
                                    .dsTactilePointer(titleTactile, enabled = titleTactileEnabled),
                                contentAlignment = Alignment.Center,
                            ) {
                                DsTopBarCapsuleSurface(
                                    color = buttonFill,
                                    border = buttonBorder,
                                    backdropBase = dsGroupedCardColor(),
                                    modifier = Modifier
                                        .matchParentSize()
                                        .dsTactileShell(titleTactile, CircleShape, enabled = titleTactileEnabled)
                                )
                                Box(
                                    modifier = Modifier
                                        .clip(CircleShape)
                                        .clickable(
                                            interactionSource = titleInteraction,
                                            indication = null,
                                            role = Role.Button,
                                            onClick = onTitleClick
                                        )
                                        .dsTactileContent(titleTactile, enabled = titleTactileEnabled)
                                        .semantics {
                                            heading()
                                            titleClickDescription?.let { contentDescription = it }
                                        }
                                ) {
                                    titleBody(
                                        Modifier.padding(
                                            start = AgclioDesign.spacing.md,
                                            end = if (titleTrailing != null) AgclioDesign.spacing.sm else AgclioDesign.spacing.md,
                                            top = AgclioDesign.spacing.xs,
                                            bottom = AgclioDesign.spacing.xs
                                        )
                                    )
                                }
                            }
                        } else {
                            titleBody(Modifier.semantics { heading() })
                        }
                    }
                }

                Row(
                    modifier = Modifier.layoutId("actions"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                    content = actions
                )
            }
        ) { measurables, constraints ->
            val loose = constraints.copy(minWidth = 0, minHeight = 0)
            val navPlaceable = measurables.first { it.layoutId == "nav" }.measure(loose)
            val actionsPlaceable = measurables.first { it.layoutId == "actions" }.measure(loose)
            val gapPx = slotGap.roundToPx()
            val minPadPx = titleHorizontalPadding.roundToPx()
            val totalWidth = constraints.maxWidth
            val availStart = maxOf(navPlaceable.width + gapPx, minPadPx).coerceAtMost(totalWidth)
            val availEnd = (totalWidth - maxOf(actionsPlaceable.width + gapPx, if (actionsPlaceable.width > 0) 0 else minPadPx))
                .coerceAtLeast(availStart)
            val centerMaxWidth = (availEnd - availStart).coerceAtLeast(0)
            val centerPlaceable = measurables.first { it.layoutId == "center" }
                .measure(loose.copy(maxWidth = centerMaxWidth))
            val height = maxOf(
                minRowHeight.roundToPx(),
                navPlaceable.height,
                centerPlaceable.height,
                actionsPlaceable.height
            )
            val idealCenterX = (totalWidth - centerPlaceable.width) / 2
            val maxCenterX = (availEnd - centerPlaceable.width).coerceAtLeast(availStart)
            val centerX = idealCenterX.coerceIn(availStart, maxCenterX)
            layout(totalWidth, height) {
                navPlaceable.placeRelative(0, (height - navPlaceable.height) / 2)
                centerPlaceable.placeRelative(centerX, (height - centerPlaceable.height) / 2)
                actionsPlaceable.placeRelative(
                    (totalWidth - actionsPlaceable.width).coerceAtLeast(0),
                    (height - actionsPlaceable.height) / 2
                )
            }
        }
    }
}

/**
 * Zero-blur vector drop shadow bound directly to the popover's draw layer.
 * Uses two lightweight stacked rounded rects with no BlurMaskFilter and no clipOutPath,
 * eliminating offscreen Skia blur passes during 120Hz expand, drag, and fade animations.
 */
private fun Modifier.dsSoftPopoverShadow(
    elevation: Dp,
    cornerRadius: Dp,
    isDark: Boolean,
    alphaScale: Float = 1f,
    dualPass: Boolean = true
): Modifier = drawWithCache {
    val clampedScale = alphaScale.coerceIn(0f, 1f)
    val elevationPx = elevation.toPx()
    if (elevationPx <= 0f || clampedScale <= 0.001f || size.width <= 0f || size.height <= 0f) {
        onDrawBehind {}
    } else {
        val strength = (elevation / 16.dp).coerceIn(0.4f, 1f)
        val radiusPx = cornerRadius.toPx().coerceIn(0f, minOf(size.width, size.height) / 2f)
        val nearSpreadX = 0.5.dp.toPx() * strength
        val nearOffsetY = 1.5.dp.toPx() * strength
        val nearColor = Color.Black.copy(alpha = (if (isDark) 0.16f else 0.065f) * clampedScale)
        val nearRadius = CornerRadius(radiusPx + nearSpreadX * 0.5f)
        val farSpreadX = 1.5.dp.toPx() * strength
        val farOffsetY = 3.5.dp.toPx() * strength
        val farColor = Color.Black.copy(alpha = (if (isDark) 0.09f else 0.032f) * clampedScale)
        val farRadius = CornerRadius(radiusPx + farSpreadX * 0.5f)
        onDrawBehind {
            if (dualPass) {
                drawRoundRect(
                    color = farColor,
                    topLeft = Offset(-farSpreadX, farOffsetY),
                    size = Size(size.width + farSpreadX * 2f, size.height),
                    cornerRadius = farRadius
                )
            }
            drawRoundRect(
                color = nearColor,
                topLeft = Offset(-nearSpreadX, nearOffsetY),
                size = Size(size.width + nearSpreadX * 2f, size.height),
                cornerRadius = nearRadius
            )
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
    // Popovers and floating menus stay on crisp elevated surfaces (no cross-window Haze/Backdrop
    // sampling) so text underneath never bleeds through and liquid/frosted glass stays scoped to
    // buttons and floating capsules.
    val materialColor = if (fixedDark) {
        base.copy(alpha = 1f)
    } else {
        val minReadableAlpha = if (isDark) 0.92f else 0.96f
        val tinted = dsMaterialCardColor(base)
        tinted.copy(alpha = tinted.alpha.coerceAtLeast(minReadableAlpha))
    }
    val resolvedShadow = shadowElevation ?: if (isDark) 14.dp else 16.dp
    val shadowAlphaScale = materialColor.alpha.coerceIn(0f, 1f)
    val shadowMod = if (resolvedShadow > 0.dp && shadowAlphaScale > 0.001f) {
        Modifier.dsSoftPopoverShadow(
            elevation = resolvedShadow,
            cornerRadius = cornerRadius,
            isDark = isDark,
            alphaScale = shadowAlphaScale,
            dualPass = false
        )
    } else Modifier
    val useSpecularRim = !fixedDark && backdrop && base.alpha > 0f
    val surfaceModifier = if (useSpecularRim) {
        modifier.then(shadowMod).dsSubtleSpecularHighlight(shape, enabled = true)
    } else {
        modifier.then(shadowMod)
    }
    Surface(
        modifier = surfaceModifier,
        shape = shape,
        color = materialColor,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = if (useSpecularRim) null else BorderStroke(
            AgclioDesign.borders.hairline,
            Brush.linearGradient(
                colors = if (isDark) {
                    listOf(
                        Color.White.copy(alpha = 0.24f),
                        Color.White.copy(alpha = 0.04f),
                        Color.White.copy(alpha = 0.16f)
                    )
                } else {
                    listOf(
                        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f),
                        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.11f),
                        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.07f)
                    )
                }
            )
        ),
        shadowElevation = 0.dp,
        tonalElevation = 0.dp
    ) {
        // Animate the measured content inside Surface so its shape, border and shadow resize together.
        val sizeModifier = if (animateSizeChanges) {
            Modifier.animateContentSize(
                animationSpec = AppMotion.Springs.disclosureSize(AgclioDesign.reducedMotion),
                alignment = Alignment.TopStart
            )
        } else Modifier
        DsSpacedColumn(
            modifier = sizeModifier.padding(contentPadding),
            verticalSpacing = 2.dp,
            content = content
        )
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
    Box(
        modifier = modifier
            .defaultMinSize(minWidth = AgclioDesign.sizes.touchTarget, minHeight = AgclioDesign.sizes.touchTarget)
            .semantics { contentDescription = label }
            .dsOpacityPressFeedback(enabled = canClick)
            .clip(CircleShape)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = canClick,
                role = Role.Button,
                onClick = onClick
            ),
        contentAlignment = Alignment.Center
    ) {
        if (loading) {
            DsActivityIndicator(modifier = Modifier.size(loadingIndicatorSize), color = tint)
        } else {
            Icon(icon, contentDescription = null, tint = if (canClick || loading) tint else tint.copy(alpha = minOf(tint.alpha, AgclioDesign.alpha.disabled)), modifier = Modifier.size(iconSize))
        }
    }
}
