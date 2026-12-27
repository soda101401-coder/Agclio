package ai.antigem.ui.designsystem

import androidx.compose.runtime.CompositionLocalProvider
import ai.antigem.theme.rememberDsPopupTriggerState
import ai.antigem.theme.AppMotion
import ai.antigem.theme.LocalReducedMotion
import ai.antigem.theme.PopupMotionStyle
import ai.antigem.theme.ThemeManager
import ai.antigem.theme.dsCollapseRebound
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.layout.onGloballyPositioned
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
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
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
    border: BorderStroke? = null,
    onLongClick: (() -> Unit)? = null,
    longClickLabel: String? = null,
    separatedSurface: Boolean = false,
    animatePress: Boolean = true
) {
    val foreground = dsReadableForeground(containerColor, contentColor, 3f)
    val glass = separatedSurface && dsMaterialHasBackdrop() && containerColor.alpha > 0f
    val isDark = isAppInDarkTheme()
    val fill = if (separatedSurface) dsMaterialCardColor(containerColor) else containerColor
    val surfaceColor = if (glass) Color.Transparent else fill
    val useLiquidCapsulePress = separatedSurface && containerColor.alpha > 0f
    val chromeMod = Modifier.dsFloatingSurfaceChrome(
        shape = CircleShape,
        isDark = isDark,
        backdropBase = if (useLiquidCapsulePress) containerColor else null,
        pressedScale = if (animatePress) 1.10f else 1f,
        elevationEnabled = useLiquidCapsulePress,
        rimEnabled = useLiquidCapsulePress, continuousControlRim = true,
    )
    val interaction = remember { MutableInteractionSource() }
    val reducedMotion = LocalReducedMotion.current
    val tactileCapsule = useLiquidCapsulePress && !(glass && dsMaterialHandlesOwnPress()) && animatePress && !reducedMotion
    val circleTactilePreset = if (ThemeManager.popupMotionStyle == PopupMotionStyle.JELLY) {
        DsTactilePreset.JELLY_CARD
    } else {
        DsTactilePreset.CAPSULE
    }
    val tactileState = rememberDsTactileState(circleTactilePreset)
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
                    .then(chromeMod),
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
        modifier = modifier.size(size).then(opacityPressMod).then(chromeMod)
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
    border: BorderStroke? = null,
    modifier: Modifier = Modifier,
    @Suppress("UNUSED_PARAMETER") shadowElevation: Dp = AgclioDesign.elevation.flat,
    backdropBase: Color? = null,
    content: @Composable () -> Unit = {},
) {
    val isDark = isAppInDarkTheme()
    val hasFloatingSurface = backdropBase != null && backdropBase.alpha > 0f
    val glass = hasFloatingSurface && dsMaterialHasBackdrop()
    val chromeMod = Modifier.dsFloatingSurfaceChrome(
        shape = CircleShape,
        isDark = isDark,
        backdropBase = backdropBase,
        pressedScale = 1.06f,
        elevationEnabled = hasFloatingSurface,
        rimEnabled = hasFloatingSurface, continuousControlRim = true,
    )
    Surface(
        modifier = modifier.then(chromeMod),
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
    val menuExpanded: Boolean = false,
    val menuContent: (@Composable () -> Unit)? = null,
    val searchMorphSource: DsJellySearchAnchor? = null,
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
    border: BorderStroke? = null,
    shadowElevation: Dp = AgclioDesign.elevation.flat,
) {
    if (actions.isEmpty()) return
    val slotSize = (height - 4.dp).coerceAtLeast(32.dp)
    val defaultTint = MaterialTheme.colorScheme.onSurface
    val trigger = rememberDsPopupTriggerState()
    val fluid = ai.antigem.theme.isJellyPopupMotionEnabled()
    val capsuleModifier = if (actions.any { it.menuContent != null }) {
        modifier.dsCollapseRebound(expanded = actions.any { it.menuExpanded }, trigger = trigger)
    } else {
        modifier
    }
    DsTopBarCapsuleSurface(
        color = containerColor,
        border = border,
        modifier = capsuleModifier,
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
                val source = if (action.menuContent != null && fluid) rememberDsFluidPopupTrigger() else null
                Box(
                    modifier = Modifier
                        .size(slotSize)
                        .dsJellySearchSource(action.searchMorphSource, resolvedTint, grouped = true)
                        .then(if (source == null) Modifier else Modifier.dsFluidPopupTrigger(source))
                        .clip(CircleShape)
                        .dsOpacityPressFeedback(enabled = action.enabled)
                        .clickable(
                            interactionSource = slotInteraction,
                            indication = null,
                            enabled = action.enabled,
                            role = Role.Button,
                            onClick = { action.searchMorphSource?.capture(); action.onClick() },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = action.icon,
                        contentDescription = action.contentDescription,
                        tint = resolvedTint,
                        modifier = Modifier.size(AgclioDesign.iconSizes.md),
                    )
                    action.menuContent?.let { menu ->
                        CompositionLocalProvider(
                            LocalTopBarPopupTrigger provides trigger,
                            LocalTopBarFluidPopupTrigger provides source,
                            content = menu,
                        )
                    }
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
    // 顶部用共享 Telegram 式渐进模糊与柔边渐隐代替实色分隔；当由 DsPageFrame(overlayHeader=true) 统一承载时不再重复叠加。
    val scrimModifier = if (applyEdgeMaterial && !hostProvidedScrim) {
        Modifier.dsTopEdgeMaterial(base = containerColor, backdrop = true)
    } else {
        Modifier
    }
    Column(modifier = modifier.then(scrimModifier).fillMaxWidth()) {
        DsCenteredBarLayout(
            minRowHeight = AgclioDesign.sizes.listRow,
            titleHorizontalPadding = titleHorizontalPadding,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.xs),
            content = {
                DsTopBarIconButton(
                    icon = navigationIcon,
                    contentDescription = navigationDescription,
                    onClick = onNavigateBack,
                    modifier = Modifier.layoutId("nav")
                )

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
                                    border = null,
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
        )
    }
}

/** Center the title on the bar, clamping it between measured navigation and actions. */
@Composable
internal fun DsCenteredBarLayout(
    modifier: Modifier,
    minRowHeight: Dp,
    titleHorizontalPadding: Dp = 0.dp,
    content: @Composable () -> Unit,
) {
    val slotGap = AgclioDesign.spacing.sm
    Layout(modifier = modifier, content = content) { measurables, constraints ->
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

/**
 * 悬浮实底容器。用作操作弹层时，[frosted] 接入胶囊磨砂材质。
 */
@Composable
fun DsSolidFloatingSurface(
    modifier: Modifier = Modifier,
    shape: Shape = CircleShape,
    border: BorderStroke? = null,
    contentColor: Color = MaterialTheme.colorScheme.onSurface,
    frosted: Boolean = false,
    content: @Composable () -> Unit
) {
    val isDark = isAppInDarkTheme()
    val base = dsElevatedFloatingSurfaceColor().copy(alpha = 1f)
    val backdrop = if (frosted) dsFrostedCardBackdrop() else null
    val jellyOwnsShadow = LocalJellyOwnsPopoverShadow.current
    val bodyOnly = LocalFluidPopupBody.current == true
    val surfaceModifier = if (bodyOnly) {
        modifier
    } else {
        modifier.dsFloatingSurfaceChrome(
            shape = shape,
            isDark = isDark,
            rimEnabled = backdrop == null,
            elevationEnabled = !jellyOwnsShadow,
        ).dsFrostedSurface(backdrop, shape, dsGroupedCardColor(), isDark)
    }
    Surface(
        modifier = surfaceModifier,
        shape = shape,
        color = if (bodyOnly || backdrop != null) Color.Transparent else base,
        contentColor = contentColor,
        shadowElevation = AgclioDesign.elevation.flat,
        tonalElevation = 0.dp,
        border = if (bodyOnly) null else border,
        content = content
    )
}

/**
 * 锚定悬浮菜单容器（24dp 圆角 + 独立表面 + 轻量阴影）。
 * 磨砂和玻璃档共用胶囊的磨砂背板与主题薄纱。[opaque] 控制缺少背板时的实底回退。
 */
@Composable
fun DsFloatingPopover(
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(8.dp),
    containerColor: Color? = null,
    cornerRadius: Dp = AgclioDesign.radii.popover,
    shadowElevation: Dp? = null,
    backdrop: Boolean = false,
    animateSizeChanges: Boolean = false,
    opaque: Boolean = false,
    elasticPress: Boolean = true,
    scrollForSlideSelection: Boolean = false,
    content: @Composable ColumnScope.() -> Unit
) {
    val isDark = isAppInDarkTheme()
    val shape = DsSquircleShape(cornerRadius)
    val base = containerColor ?: dsElevatedFloatingSurfaceColor()
    val fixedDark = LocalDarkWorkspaceUi.current
    val frostedBackdrop = if (backdrop && !opaque && base.alpha > 0f) dsFrostedCardBackdrop() else null
    val materialColor = if (fixedDark || opaque || !backdrop) {
        base.copy(alpha = 1f)
    } else {
        dsExpandedSurfaceColor(base = base, isDark = isDark)
    }
    val resolvedShadow = shadowElevation ?: DsMaterialPreset.popoverShadowElevation.resolve(isDark)
    val jellyOwnsShadow = LocalJellyOwnsPopoverShadow.current
    val bodyOnly = LocalFluidPopupBody.current == true
    val slide = LocalButtonPopupSlideMenu.current
    val interactive = LocalActionSurfaceInteractive.current
    val enableElastic = !bodyOnly && elasticPress && ThemeManager.popupMotionStyle != PopupMotionStyle.CRISP
    val surfaceModifier = if (bodyOnly) modifier else modifier
        .then(if (slide != null) Modifier.dsPopupSlideTracking(
            slide.controller, interactive, slide.carryState, slide.scrollState, onInvalidRelease = slide.onDismiss,
            observeOnly = slide.observeOnly,
        ).dsPopupOvershootStretch(slide.controller, interactive, shape)
        else Modifier.dsElasticPress(enabled = enableElastic, highlightShape = shape))
        .dsFloatingSurfaceChrome(
            shape = shape,
            isDark = isDark,
            usePopoverShadow = true,
            popoverCornerRadius = cornerRadius,
            popoverElevation = resolvedShadow,
            shadowAlphaScale = materialColor.alpha.coerceIn(0f, 1f),
            rimTier = if (backdrop && !opaque) DsSurfaceRimTier.FLOATING else DsSurfaceRimTier.TACTILE,
            rimEnabled = frostedBackdrop == null && base.alpha > 0.01f,
            elevationEnabled = !jellyOwnsShadow,
        )
        .dsFrostedSurface(frostedBackdrop, shape, containerColor ?: dsGroupedCardColor(), isDark || fixedDark)
    Surface(
        modifier = surfaceModifier,
        shape = shape,
        color = if (bodyOnly || frostedBackdrop != null) Color.Transparent else materialColor,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = null,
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
        val bodyModifier = sizeModifier.then(LocalJellyPopupBodyMotion.current).padding(contentPadding)
        if (slide != null && scrollForSlideSelection) {
            Box(bodyModifier.onGloballyPositioned { slide.controller.viewportCoordinates = it }) {
                CompositionLocalProvider(LocalPopupSlideController provides slide.controller) {
                    Column(
                        modifier = (slide.scrollState?.let { Modifier.verticalScroll(it) } ?: Modifier)
                            .dsPopupSlidePillBackground(slide.controller),
                        content = content,
                    )
                }
            }
        } else {
            DsSpacedColumn(modifier = bodyModifier, verticalSpacing = 2.dp, content = content)
        }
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
    val tactileEnabled = canClick && !LocalReducedMotion.current
    val tactile = rememberDsTactileState(DsTactilePreset.BUTTON)
    Box(
        modifier = modifier
            .defaultMinSize(minWidth = AgclioDesign.sizes.touchTarget, minHeight = AgclioDesign.sizes.touchTarget)
            .semantics { contentDescription = label }
            .then(if (!tactileEnabled) Modifier.dsOpacityPressFeedback(enabled = canClick) else Modifier)
            .dsTactilePointer(tactile, enabled = tactileEnabled)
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
        Box(modifier = Modifier.dsTactileContent(tactile, enabled = tactileEnabled), contentAlignment = Alignment.Center) {
            if (loading) {
                DsActivityIndicator(modifier = Modifier.size(loadingIndicatorSize), color = tint)
            } else {
                Icon(icon, contentDescription = null, tint = if (canClick || loading) tint else tint.copy(alpha = minOf(tint.alpha, AgclioDesign.alpha.disabled)), modifier = Modifier.size(iconSize))
            }
        }
    }
}
