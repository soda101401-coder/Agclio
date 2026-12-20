package ai.antigem.ui.designsystem

import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.Ios27Motion
import ai.antigem.theme.PopupMotionStyle
import ai.antigem.theme.ThemeManager
import ai.antigem.theme.usesJellyPopupMotion
import ai.antigem.theme.dsCollapseRebound
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.rememberTransition
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import kotlin.math.roundToInt
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import androidx.compose.foundation.BorderStroke

/** An exiting action surface remains visible, but no longer accepts new row actions. */
private val LocalActionSurfaceInteractive = compositionLocalOf { true }
/** Optional dismiss callback provided by hosting overflow menus (e.g. DsObjectCard). */
internal val LocalActionSurfaceDismiss = compositionLocalOf<(() -> Unit)?> { null }
/** Shadow headroom reserved inside popup motion layers so offscreen alpha/scale layers never clip 2D shadows. */
private val LocalPopoverShadowInset = compositionLocalOf { 0.dp }
private val LocalButtonRevealReady = compositionLocalOf { true }
private val LocalButtonPopupOrigin = staticCompositionLocalOf<State<TransformOrigin?>> {
    error("DsAnchoredPopupMotion requires a DsButtonAnchoredPopup host")
}
private val LocalOptionalButtonPopupOrigin = compositionLocalOf<State<TransformOrigin?>?> { null }
private val LocalButtonMorphTarget = compositionLocalOf<State<PopupMorphTarget?>?> { null }
private val LocalButtonContainerBounds = compositionLocalOf<State<PopupContainerBounds?>?> { null }
internal val LocalJellyPopupBodyMotion = compositionLocalOf<Modifier> { Modifier }

/** Shared action row for anchored cards and mobile action sheets. */
@Composable
fun DsActionItem(
    text: @Composable () -> Unit,
    onClick: () -> Unit,
    leadingIcon: (@Composable () -> Unit)? = null,
    trailingIcon: (@Composable () -> Unit)? = null,
    enabled: Boolean = true,
    destructive: Boolean = false,
    selected: Boolean? = null,
    leadingIconSize: Dp = DsRoundedIcons.popoverSize,
    modifier: Modifier = Modifier,
    showSelectedFill: Boolean = false,
    onDwell: (() -> Unit)? = null,
) {
    val baseColor = if (destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
    val contentColor = if (enabled) baseColor else baseColor.copy(alpha = AgclioDesign.alpha.disabled)
    val rowFill by dsAnimatedSelectionFill(selected == true && showSelectedFill)
    val interactive = enabled && LocalActionSurfaceInteractive.current
    val dismissSurface = LocalActionSurfaceDismiss.current
    val slideController = LocalPopupSlideController.current
    val slideRowId = remember { Any() }
    val resolvedOnClick = {
        dismissSurface?.invoke()
        onClick()
    }
    val clickWithSlideGuard = {
        if (slideController?.consumeIfRecentlyCommitted(slideRowId) != true) {
            resolvedOnClick()
        }
    }
    val action = if (selected == null) Modifier.clickable(enabled = interactive, role = Role.Button, onClick = clickWithSlideGuard)
        else Modifier.selectable(selected = selected, enabled = interactive, role = Role.RadioButton, onClick = clickWithSlideGuard)
    CompositionLocalProvider(LocalContentColor provides contentColor) {
        ProvideTextStyle(MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, fontWeight = FontWeight.Medium)) {
            Row(
                modifier = modifier.fillMaxWidth()
                    .dsPopupSlideRow(
                        rowId = slideRowId,
                        enabled = interactive,
                        onClick = resolvedOnClick,
                        onDwell = onDwell,
                    )
                    .clip(RoundedCornerShape(AgclioDesign.radii.md))
                    .background(rowFill)
                    .then(action)
                    .heightIn(min = AgclioDesign.sizes.touchTarget)
                    .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.xs),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (leadingIcon != null) {
                    Box(Modifier.size(leadingIconSize), contentAlignment = Alignment.Center) { leadingIcon() }
                    Spacer(Modifier.width(AgclioDesign.spacing.md))
                }
                Box(Modifier.weight(1f)) { text() }
                if (trailingIcon != null || selected != null) {
                    Spacer(Modifier.width(AgclioDesign.spacing.md))
                    if (trailingIcon != null) trailingIcon()
                    else Box(Modifier.size(AgclioDesign.iconSizes.md), contentAlignment = Alignment.Center) {
                        DsAnimatedSelectionCheck(selected == true, enabled)
                    }
                }
            }
        }
    }
}

/** A single sliding surface for long-press gesture menus; the rows never resize. */
@Composable
fun Modifier.dsGestureMenuHighlight(index: Int, rowHeight: Dp): Modifier {
    if (index < 0) return this
    val fill = dsSoftSelectedFill()
    val radius = AgclioDesign.radii.md
    val highlightYState = animateDpAsState(
        targetValue = rowHeight * index,
        animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, AgclioDesign.reducedMotion),
        label = "gesture_menu_highlight"
    )
    return drawBehind {
        drawRoundRect(
            color = fill,
            topLeft = Offset(0f, highlightYState.value.toPx()),
            size = Size(size.width, rowHeight.toPx()),
            cornerRadius = CornerRadius(radius.toPx())
        )
    }
}

/** The finger's preview is distinct from the confirmed selection; only content is transformed. */
@Composable
fun DsGestureMenuActionItem(
    title: String,
    highlighted: Boolean,
    current: Boolean,
    leadingIcon: @Composable () -> Unit,
    onClick: () -> Unit,
    trailingIcon: (@Composable () -> Unit)? = null,
    leadingIconSize: Dp = DsRoundedIcons.popoverSize
) {
    val reducedMotion = AgclioDesign.reducedMotion
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val progressState = animateFloatAsState(
        targetValue = if (highlighted) 1f else 0f,
        animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion),
        label = "gesture_menu_item_focus"
    )
    DsActionItem(
        text = {
            // Reserve the small expansion inside the text slot, never across the trailing controls.
            Box(Modifier.fillMaxWidth().clipToBounds()) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (highlighted || current) FontWeight.SemiBold else FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .fillMaxWidth(if (reducedMotion) 1f else 0.95f)
                        .graphicsLayer {
                            val progress = progressState.value
                            val motion = if (reducedMotion) 0f else progress
                            scaleX = 1f + 0.035f * motion
                            scaleY = scaleX
                            translationX = 2.dp.toPx() * motion * (if (rtl) -1f else 1f)
                            transformOrigin = TransformOrigin(if (rtl) 1f else 0f, 0.5f)
                            alpha = if (current) 1f else 0.79f + 0.21f * progress
                        }
                )
            }
        },
        leadingIcon = {
            Box(
                Modifier.fillMaxSize().graphicsLayer {
                    val scale = 1f + 0.12f * (if (reducedMotion) 0f else progressState.value)
                    scaleX = scale
                    scaleY = scale
                },
                contentAlignment = Alignment.Center
            ) { leadingIcon() }
        },
        leadingIconSize = leadingIconSize,
        trailingIcon = trailingIcon,
        modifier = if (current) Modifier.semantics { selected = true } else Modifier,
        onClick = onClick
    )
}

/** Report the actual trigger's bounds, in the coordinate space used by Popup. */
fun Modifier.dsReportButtonAnchor(onBounds: ((IntRect) -> Unit)?): Modifier =
    if (onBounds == null) this else onGloballyPositioned { coordinates ->
        val position = coordinates.positionInWindow()
        val left = position.x.roundToInt()
        val top = position.y.roundToInt()
        onBounds(IntRect(left, top, left + coordinates.size.width, top + coordinates.size.height))
    }

/** Composer menu surface: the card's bottom touches its own trigger's top, not the screen bottom.
 * Shadow padding is outside the card. Limit content to the space above the trigger.
 */
@Composable
fun DsButtonAnchoredPopup(
    anchor: IntRect,
    onDismissRequest: () -> Unit,
    horizontalAlignment: Alignment.Horizontal = Alignment.CenterHorizontally,
    focusable: Boolean = true,
    motionAnchor: IntRect = anchor,
    // For surfaces aligned to a measured host, never spend content width on shadow padding.
    maxShadowInset: Dp = 18.dp,
    waitForFirstPlacement: Boolean = false,
    content: @Composable () -> Unit
) {
    val density = LocalDensity.current
    val inset = maxShadowInset.coerceIn(0.dp, 18.dp)
    val edge = with(density) { inset.roundToPx() }
    val topSafe = WindowInsets.statusBars.getTop(density)
    val available = with(density) { (anchor.top - topSafe + edge).coerceAtLeast(edge * 2 + 1).toDp() }
    val origin = remember { mutableStateOf<TransformOrigin?>(null) }
    val jelly = usesJellyPopupMotion(ThemeManager.popupMotionStyle, AgclioDesign.reducedMotion)
    val morphTarget = if (jelly) remember { mutableStateOf<PopupMorphTarget?>(null) } else null
    val containerBounds = if (jelly) remember { mutableStateOf<PopupContainerBounds?>(null) } else null
    // One latch per popup, not per moving IME anchor. Measure even while transparent.
    val placed = remember(waitForFirstPlacement) {
        if (waitForFirstPlacement) mutableStateOf(false) else null
    }
    val currentAnchor by rememberUpdatedState(anchor)
    val currentMotionAnchor by rememberUpdatedState(motionAnchor)
    val currentEdge by rememberUpdatedState(edge)
    val currentHorizontalAlignment by rememberUpdatedState(horizontalAlignment)
    val provider = remember(placed, morphTarget, containerBounds) {
        object : PopupPositionProvider {
            override fun calculatePosition(
                anchorBounds: IntRect,
                windowSize: IntSize,
                layoutDirection: LayoutDirection,
                popupContentSize: IntSize
            ): IntOffset {
                val activeAnchor = currentAnchor
                val activeEdge = currentEdge
                val width = popupContentSize.width
                val height = popupContentSize.height
                val cardWidth = (width - 2 * activeEdge).coerceAtLeast(0)
                val x = activeAnchor.left + currentHorizontalAlignment.align(cardWidth, activeAnchor.width, layoutDirection) - activeEdge
                val offset = IntOffset(
                    x.coerceIn(0, (windowSize.width - width).coerceAtLeast(0)),
                    (activeAnchor.top - height + activeEdge).coerceIn(0, (windowSize.height - height).coerceAtLeast(0))
                )
                origin.value = popupAnchorOrigin(currentMotionAnchor, offset, popupContentSize)
                if (morphTarget != null) {
                    morphTarget.value = popupMorphTarget(currentMotionAnchor, offset, popupContentSize, activeEdge)
                }
                if (containerBounds != null) {
                    containerBounds.value = popupContainerBounds(currentMotionAnchor, offset, popupContentSize, activeEdge)
                }
                if (width > 0 && height > 0) placed?.value = true
                return offset
            }
        }
    }
    Popup(
        popupPositionProvider = provider,
        onDismissRequest = onDismissRequest,
        properties = PopupProperties(focusable = focusable)
    ) {
        DsClearMaterialBackdrop {
            Box(Modifier.heightIn(max = available)) {
                CompositionLocalProvider(
                    LocalPopoverShadowInset provides inset,
                    LocalButtonPopupOrigin provides origin,
                    LocalButtonMorphTarget provides morphTarget,
                    LocalButtonContainerBounds provides containerBounds,
                    LocalOptionalButtonPopupOrigin provides origin,
                    LocalButtonRevealReady provides (placed?.value ?: true)
                ) {
                    content()
                }
            }
        }
    }
}

/** M06: compact popover reveal. The host owns placement and the requested close action. */
@Composable
fun DsCompactPopoverMotion(
    closing: Boolean,
    onClosed: () -> Unit,
    modifier: Modifier = Modifier,
    contentAlignment: Alignment = Alignment.TopStart,
    content: @Composable () -> Unit
) {
    val reducedMotion = AgclioDesign.reducedMotion
    val motionStyle = ThemeManager.popupMotionStyle
    val optionalOrigin = LocalOptionalButtonPopupOrigin.current
    val morphTarget = LocalButtonMorphTarget.current
    val containerBounds = LocalButtonContainerBounds.current
    val jellyContainer = usesJellyPopupMotion(motionStyle, reducedMotion) && containerBounds != null
    val visibility = remember { Animatable(if (reducedMotion) 1f else 0f) }
    val scaleXAnim = remember {
        Animatable(if (reducedMotion) 1f else AppMotion.Transitions.compactPopoverClosedScaleX(motionStyle))
    }
    val scaleYAnim = remember {
        Animatable(if (reducedMotion) 1f else AppMotion.Transitions.compactPopoverClosedScaleY(motionStyle))
    }
    val latestOnClosed by rememberUpdatedState(onClosed)
    var closeDelivered by remember { mutableStateOf(false) }
    val revealReady = LocalButtonRevealReady.current || reducedMotion || closing
    LaunchedEffect(closing, reducedMotion, revealReady, motionStyle) {
        if (!closing) {
            closeDelivered = false
            if (!revealReady) return@LaunchedEffect
            if (reducedMotion) {
                visibility.snapTo(1f)
                scaleXAnim.snapTo(1f)
                scaleYAnim.snapTo(1f)
            } else if (motionStyle == PopupMotionStyle.CRISP) {
                scaleXAnim.snapTo(1f)
                scaleYAnim.snapTo(1f)
                visibility.animateTo(1f, AppMotion.popoverReveal(open = true))
            } else if (jellyContainer) {
                visibility.snapTo(1f)
                scaleXAnim.snapTo(1f)
                scaleYAnim.animateTo(1f, AppMotion.Transitions.compactPopoverScaleY(true, motionStyle))
            } else {
                coroutineScope {
                    launch { visibility.animateTo(1f, AppMotion.popoverReveal(open = true)) }
                    launch { scaleXAnim.animateTo(1f, AppMotion.Transitions.compactPopoverScaleX(true, motionStyle)) }
                    launch { scaleYAnim.animateTo(1f, AppMotion.Transitions.compactPopoverScaleY(true, motionStyle)) }
                }
            }
        } else if (!closeDelivered) {
            if (reducedMotion) {
                visibility.snapTo(0f)
                scaleXAnim.snapTo(1f)
                scaleYAnim.snapTo(1f)
            } else if (motionStyle == PopupMotionStyle.CRISP) {
                visibility.animateTo(0f, AppMotion.popoverReveal(open = false))
            } else if (jellyContainer) {
                scaleYAnim.animateTo(
                    AppMotion.Transitions.compactPopoverClosedScaleY(motionStyle),
                    AppMotion.Transitions.compactPopoverScaleY(false, motionStyle)
                )
            } else {
                coroutineScope {
                    launch { visibility.animateTo(0f, AppMotion.Transitions.popoverAlpha(false, motionStyle)) }
                    launch {
                        scaleXAnim.animateTo(
                            AppMotion.Transitions.compactPopoverClosedScaleX(motionStyle),
                            AppMotion.Transitions.compactPopoverScaleX(false, motionStyle)
                        )
                    }
                    launch {
                        scaleYAnim.animateTo(
                            AppMotion.Transitions.compactPopoverClosedScaleY(motionStyle),
                            AppMotion.Transitions.compactPopoverScaleY(false, motionStyle)
                        )
                    }
                }
            }
            closeDelivered = true
            latestOnClosed()
        }
    }
    val shadowInset = LocalPopoverShadowInset.current
    val startY = AppMotion.Transitions.compactPopoverClosedScaleY(motionStyle)
    val jellyProgress = {
        val denom = (1f - startY).coerceAtLeast(0.01f)
        ((scaleYAnim.value - startY) / denom).coerceIn(0f, 1.04f)
    }
    Box(
        if (jellyContainer) {
            modifier
        } else {
            modifier.graphicsLayer {
                val progress = visibility.value
                alpha = progress.coerceIn(0f, 1f)
                translationY = if (reducedMotion) 0f else AppMotion.PopoverRevealOffsetDp.dp.toPx() * (1f - progress)
                val target = morphTarget?.value
                if (target != null && usesJellyPopupMotion(motionStyle, reducedMotion)) {
                    applyPopupMorph(
                        target, scaleXAnim.value, scaleYAnim.value,
                        AppMotion.Transitions.compactPopoverClosedScaleX(motionStyle),
                        startY,
                    )
                } else if (!reducedMotion && motionStyle != PopupMotionStyle.CRISP) {
                    transformOrigin = optionalOrigin?.value ?: TransformOrigin(0.5f, 1f)
                    scaleX = scaleXAnim.value
                    scaleY = scaleYAnim.value
                }
            }
        },
        contentAlignment = contentAlignment
    ) {
        if (jellyContainer) {
            Box(
                Modifier.padding(shadowInset).dsJellyContainerClip(
                    boundsProvider = { containerBounds?.value },
                    progressProvider = jellyProgress,
                    openRadius = AgclioDesign.radii.popover,
                    visible = { revealReady },
                    settledProvider = { !closing && !scaleYAnim.isRunning },
                )
            ) {
                CompositionLocalProvider(
                    LocalPopoverShadowInset provides 0.dp,
                    LocalActionSurfaceInteractive provides !closing,
                    LocalJellyPopupBodyMotion provides Modifier.dsJellyContentFadeThrough(
                        boundsProvider = { containerBounds?.value },
                        progressProvider = jellyProgress,
                        closingProvider = { closing },
                    )
                ) { content() }
            }
        } else {
            Box(Modifier.padding(shadowInset)) {
                CompositionLocalProvider(
                    LocalPopoverShadowInset provides 0.dp,
                    LocalActionSurfaceInteractive provides !closing
                ) { content() }
            }
        }
    }
}

/** M05: anchor-relative scale/opacity; window positioning and exit ownership stay with the host. */
@Composable
fun DsAnchoredPopupMotion(
    visibleState: MutableTransitionState<Boolean>,
    content: @Composable () -> Unit
) {
    val shadowInset = LocalPopoverShadowInset.current
    val containerBounds = LocalButtonContainerBounds.current
    val reduced = AgclioDesign.reducedMotion
    val motionStyle = ThemeManager.popupMotionStyle
    val jellyContainer = usesJellyPopupMotion(motionStyle, reduced) && containerBounds != null
    if (!jellyContainer) {
        Box(Modifier.buttonPopupReveal(visibleState).padding(shadowInset)) {
            CompositionLocalProvider(LocalPopoverShadowInset provides 0.dp) { content() }
        }
        return
    }
    val revealReady = LocalButtonRevealReady.current || reduced
    val closedScale = AppMotion.Transitions.popoverClosedScale(motionStyle)
    val transition = rememberTransition(visibleState, label = "anchored_popup_jelly")
    val scaleYState = transition.animateFloat(
        transitionSpec = { AppMotion.Transitions.popoverScaleY(targetState, motionStyle, reduced) },
        label = "popover_jelly_progress"
    ) { if (it || reduced) 1f else closedScale }
    val progressProvider = {
        val denom = (1f - closedScale).coerceAtLeast(0.01f)
        ((scaleYState.value - closedScale) / denom).coerceIn(0f, 1.04f)
    }
    Box(
        Modifier
            .padding(shadowInset)
            .dsJellyContainerClip(
                boundsProvider = { containerBounds?.value },
                progressProvider = progressProvider,
                openRadius = AgclioDesign.radii.popover,
                visible = { revealReady },
                settledProvider = { visibleState.targetState && visibleState.isIdle },
            )
    ) {
        CompositionLocalProvider(
            LocalPopoverShadowInset provides 0.dp,
            LocalJellyPopupBodyMotion provides Modifier.dsJellyContentFadeThrough(
                boundsProvider = { containerBounds?.value },
                progressProvider = progressProvider,
                closingProvider = { !visibleState.targetState },
            )
        ) { content() }
    }
}

@Composable
private fun Modifier.buttonPopupReveal(visibleState: MutableTransitionState<Boolean>): Modifier {
    val origin = LocalButtonPopupOrigin.current
    val morphTarget = LocalButtonMorphTarget.current
    val reduced = AgclioDesign.reducedMotion
    val motionStyle = ThemeManager.popupMotionStyle
    if (!LocalButtonRevealReady.current && !reduced) return graphicsLayer { alpha = 0f }
    val closedScale = AppMotion.Transitions.popoverClosedScale(motionStyle)
    val transition = rememberTransition(visibleState, label = "anchored_popup")
    val scaleXState = transition.animateFloat(
        transitionSpec = { AppMotion.Transitions.popoverScaleX(targetState, motionStyle, reduced) },
        label = "popover_scale_x"
    ) { if (it || reduced) 1f else closedScale }
    val scaleYState = transition.animateFloat(
        transitionSpec = { AppMotion.Transitions.popoverScaleY(targetState, motionStyle, reduced) },
        label = "popover_scale_y"
    ) { if (it || reduced) 1f else closedScale }
    val opacity = transition.animateFloat(
        transitionSpec = { AppMotion.Transitions.popoverAlpha(targetState, motionStyle, reduced) },
        label = "popover_opacity"
    ) { if (it) 1f else 0f }
    // Read placement at draw time: never animate the pivot itself from an initial guess.
    return graphicsLayer {
        val pivot = origin.value
        if (pivot != null) transformOrigin = pivot
        alpha = if (pivot == null) 0f else opacity.value
        val target = morphTarget?.value
        if (target != null && usesJellyPopupMotion(motionStyle, reduced)) {
            applyPopupMorph(target, scaleXState.value, scaleYState.value, closedScale, closedScale)
        } else {
            scaleX = scaleXState.value
            scaleY = scaleYState.value
        }
    }
}

/**
 * Anchor-relative floating card. Place directly inside the same Box as its trigger.
 * No screen-wide scrim; outside tap and Back dismiss. Keep the popup mounted for its exit.
 * Content may be a short action/choice list or a compact custom control.
 */
@Composable
fun DsAnchoredPopup(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    maxMenuWidth: Dp = 320.dp,
    onClosed: (() -> Unit)? = null,
    focusable: Boolean = true,
    fitContent: Boolean = false,
    preferAbove: Boolean = false,
    scrollContent: Boolean = true,
    belowAnchor: Boolean = false,
    carryState: DsPopupCarryState? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    val reduced = AgclioDesign.reducedMotion
    val motionStyle = ThemeManager.popupMotionStyle
    val closedScale = AppMotion.Transitions.popoverClosedScale(motionStyle)
    val jelly = usesJellyPopupMotion(motionStyle, reduced)
    val morphTarget = if (jelly) remember { mutableStateOf<PopupMorphTarget?>(null) } else null
    val containerBounds = if (jelly) remember { mutableStateOf<PopupContainerBounds?>(null) } else null
    val origin = remember { mutableStateOf<TransformOrigin?>(null) }
    var positionReady by remember { mutableStateOf(false) }
    var mounted by remember { mutableStateOf(false) }
    val scaleXAnim = remember { Animatable(closedScale) }
    val scaleYAnim = remember { Animatable(closedScale) }
    val alphaAnim = remember { Animatable(0f) }
    val currentOnClosed by rememberUpdatedState(onClosed)

    LaunchedEffect(expanded) {
        if (expanded && !mounted) {
            positionReady = false
            origin.value = null
            morphTarget?.value = null
            containerBounds?.value = null
            val startScale = if (reduced) 1f else AppMotion.Transitions.popoverClosedScale(ThemeManager.popupMotionStyle)
            scaleXAnim.snapTo(startScale)
            scaleYAnim.snapTo(startScale)
            alphaAnim.snapTo(0f)
            mounted = true
        }
    }

    LaunchedEffect(expanded, positionReady, reduced, motionStyle) {
        if (expanded) {
            if (!positionReady) return@LaunchedEffect
            if (reduced) {
                scaleXAnim.snapTo(1f)
                scaleYAnim.snapTo(1f)
                alphaAnim.snapTo(1f)
            } else if (jelly && containerBounds != null) {
                scaleXAnim.snapTo(1f)
                alphaAnim.snapTo(1f)
                scaleYAnim.animateTo(1f, AppMotion.Transitions.popoverScaleY(true, motionStyle))
            } else {
                val openSpring = Ios27Motion.popupOpenSpring(reducedMotion = false)
                coroutineScope {
                    launch { scaleXAnim.animateTo(1f, openSpring) }
                    launch { scaleYAnim.animateTo(1f, openSpring) }
                    launch { alphaAnim.animateTo(1f, Ios27Motion.popupAlphaSpring(open = true)) }
                }
            }
        } else if (mounted) {
            if (!positionReady || reduced) {
                scaleXAnim.snapTo(closedScale)
                scaleYAnim.snapTo(closedScale)
                alphaAnim.snapTo(0f)
            } else if (jelly && containerBounds != null) {
                scaleYAnim.animateTo(
                    closedScale,
                    AppMotion.Transitions.popoverScaleY(false, motionStyle)
                )
            } else {
                val closeSpring = Ios27Motion.popupCloseSpring(reducedMotion = false)
                coroutineScope {
                    launch { scaleXAnim.animateTo(closedScale, closeSpring) }
                    launch { scaleYAnim.animateTo(closedScale, closeSpring) }
                    launch { alphaAnim.animateTo(0f, Ios27Motion.popupAlphaSpring(open = false)) }
                }
            }
            mounted = false
            positionReady = false
            currentOnClosed?.invoke()
        }
    }

    val density = LocalDensity.current
    val padding = 18.dp
    val edge = with(density) { padding.roundToPx() }
    val statusBarsInsets = WindowInsets.statusBars
    val bottomSafeInsets = WindowInsets.navigationBars.union(WindowInsets.ime)
    val currentDensity by rememberUpdatedState(density)
    val currentEdge by rememberUpdatedState(edge)
    val currentPreferAbove by rememberUpdatedState(preferAbove)
    val currentBelowAnchor by rememberUpdatedState(belowAnchor)
    val currentStatusBars by rememberUpdatedState(statusBarsInsets)
    val currentBottomSafe by rememberUpdatedState(bottomSafeInsets)
    val provider = remember(morphTarget, containerBounds) {
        object : PopupPositionProvider {
            override fun calculatePosition(
                anchorBounds: IntRect,
                windowSize: IntSize,
                layoutDirection: LayoutDirection,
                popupContentSize: IntSize
            ): IntOffset {
                val activeDensity = currentDensity
                val activeEdge = currentEdge
                val topInset = currentStatusBars.getTop(activeDensity)
                val bottomInset = currentBottomSafe.getBottom(activeDensity)
                val width = popupContentSize.width
                val height = popupContentSize.height
                val x = (when {
                    currentBelowAnchor -> anchorBounds.center.x - width / 2
                    anchorBounds.center.x < windowSize.width / 2 -> anchorBounds.left - activeEdge
                    else -> anchorBounds.right - width + activeEdge
                }).coerceIn(0, (windowSize.width - width).coerceAtLeast(0))
                val minY = (topInset - activeEdge).coerceAtLeast(0)
                val maxY = (windowSize.height - bottomInset - height + activeEdge)
                    .coerceAtMost(windowSize.height - height)
                    .coerceAtLeast(minY)
                val below = anchorBounds.top - activeEdge
                val above = anchorBounds.bottom - height + activeEdge
                val y = (if (currentBelowAnchor) anchorBounds.bottom - activeEdge
                else if (currentPreferAbove) {
                    val aboveAnchor = anchorBounds.top - height + activeEdge
                    if (aboveAnchor >= minY) aboveAnchor else anchorBounds.bottom - activeEdge
                } else if (below + height - activeEdge <= windowSize.height - bottomInset) below else above)
                    .coerceIn(minY, maxY)
                val offset = IntOffset(x, y)
                val pivot = popupAnchorOrigin(anchorBounds, offset, popupContentSize)
                origin.value = pivot
                if (morphTarget != null) {
                    morphTarget.value = popupMorphTarget(anchorBounds, offset, popupContentSize, activeEdge)
                }
                if (containerBounds != null) {
                    containerBounds.value = popupContainerBounds(anchorBounds, offset, popupContentSize, activeEdge)
                }
                if (pivot != null && !positionReady) positionReady = true
                return offset
            }
        }
    }
    if (mounted) {
        Popup(popupPositionProvider = provider,
            onDismissRequest = { if (expanded) onDismissRequest() },
            properties = PopupProperties(focusable = focusable)) {
            DsClearMaterialBackdrop {
            val jellyProgress = {
                val denom = (1f - closedScale).coerceAtLeast(0.01f)
                ((scaleYAnim.value - closedScale) / denom).coerceIn(0f, 1.04f)
            }
            Box(
                if (jelly && containerBounds != null) {
                    Modifier
                        .padding(padding)
                        .dsJellyContainerClip(
                            boundsProvider = { containerBounds.value },
                            progressProvider = jellyProgress,
                            openRadius = AgclioDesign.radii.popover,
                            visible = { origin.value != null },
                            settledProvider = { expanded && !scaleYAnim.isRunning },
                        )
                } else {
                    Modifier
                        .graphicsLayer {
                            val target = morphTarget?.value
                            val pivot = origin.value
                            if (target != null) {
                                applyPopupMorph(target, scaleXAnim.value, scaleYAnim.value, closedScale, closedScale)
                            } else {
                                scaleX = scaleXAnim.value
                                scaleY = scaleYAnim.value
                                if (pivot != null) transformOrigin = pivot
                            }
                            alpha = if (pivot == null) 0f else alphaAnim.value
                        }
                        .padding(padding)
                }
            ) {
                CompositionLocalProvider(LocalPopoverShadowInset provides 0.dp) {
                    val screenHeight = LocalConfiguration.current.screenHeightDp.dp
                    val screenWidth = LocalConfiguration.current.screenWidthDp.dp
                    val insetHeight = with(density) {
                        (statusBarsInsets.getTop(density) + bottomSafeInsets.getBottom(density)).toDp()
                    }
                    val maxHeight = (screenHeight - insetHeight - padding * 2).coerceAtLeast(56.dp).coerceAtMost(560.dp)
                    val maxWidth = (screenWidth - padding * 2).coerceAtLeast(56.dp).coerceAtMost(maxMenuWidth.coerceAtLeast(56.dp))
                    val slideController = remember { DsPopupSlideController() }
                    LaunchedEffect(expanded) {
                        if (!expanded) slideController.clearHover()
                    }
                    DsFloatingPopover(
                        modifier = (if (fitContent) Modifier.widthIn(min = minOf(120.dp, maxWidth), max = maxWidth).width(IntrinsicSize.Max)
                        else Modifier.widthIn(min = minOf(200.dp, maxWidth), max = maxWidth))
                            .dsElasticPress(enabled = expanded),
                        contentPadding = PaddingValues(0.dp),
                        backdrop = true
                    ) {
                        CompositionLocalProvider(
                            LocalActionSurfaceInteractive provides expanded,
                            LocalPopupSlideController provides slideController,
                        ) {
                            Column(
                                Modifier
                                    .then(
                                        if (jelly && containerBounds != null) {
                                            Modifier.dsJellyContentFadeThrough(
                                                boundsProvider = { containerBounds.value },
                                                progressProvider = jellyProgress,
                                                closingProvider = { !expanded },
                                            )
                                        } else Modifier
                                    )
                                    .heightIn(max = maxHeight)
                                    .then(if (scrollContent) Modifier.verticalScroll(rememberScrollState()) else Modifier)
                                    .dsPopupSlideContainer(controller = slideController, interactive = expanded, carryState = carryState)
                                    .padding(vertical = AgclioDesign.spacing.xs),
                                content = content
                            )
                        }
                    }
                }
            }
            }
        }
    }
}

/** Xiaomi-style inline single-choice setting. The row stays highlighted while its card is open. */
@Composable
fun <T> DsAnchoredChoiceRow(
    title: String,
    options: List<DsSegmentOption<T>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier
) {
    var expanded by remember { mutableStateOf(false) }
    var pendingSelection by remember { mutableStateOf<(() -> Unit)?>(null) }
    val currentOnSelect by rememberUpdatedState(onSelect)
    val carryState = rememberDsPopupCarryState()
    val canOpen = options.isNotEmpty() && pendingSelection == null
    Box(modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(AgclioDesign.radii.md))
                .background(if (expanded) dsSoftSelectedFill() else Color.Transparent)
                .dsPopupAnchorCarry(
                    state = carryState,
                    enabled = canOpen,
                    openImmediately = true,
                    onOpen = { if (canOpen) expanded = true },
                )
                .clickable(enabled = canOpen, role = Role.Button) { expanded = true }
                .heightIn(min = AgclioDesign.sizes.settingsRowMinHeight)
                .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.sm),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(title, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
            Text(options.firstOrNull { it.value == selected }?.label.orEmpty(),
                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            Icon(DsRoundedIcons.Down, contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.dsCollapseRebound(expanded = expanded))
        }
        DsAnchoredPopup(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            fitContent = true,
            carryState = carryState,
            onClosed = {
                val action = pendingSelection
                pendingSelection = null
                action?.invoke()
            }
        ) {
            Column(Modifier.selectableGroup()) {
                options.forEach { option ->
                    DsActionItem(text = { Text(option.label) }, selected = option.value == selected,
                        enabled = option.enabled, onClick = {
                            if (expanded && pendingSelection == null) {
                                pendingSelection = { currentOnSelect(option.value) }
                                expanded = false
                            }
                        })
                }
            }
        }
    }
}

/** Action descriptor for [DsFloatingActionPopup]. */
@Immutable
data class DsFloatingAction(
    val label: String,
    val icon: ImageVector,
    val fullLabel: String = label,
    val onClick: () -> Unit
)

/**
 * Pure-solid floating action popup anchored below (or above when near the bottom safe area) its host Box.
 * Renders a compact horizontal CircleShape capsule for 1..[maxPillActions] actions, and automatically
 * switches to a 22dp pure-solid floating sheet when more actions are present.
 */
@Composable
fun DsFloatingActionPopup(
    expanded: Boolean,
    actions: List<DsFloatingAction>,
    onDismissRequest: () -> Unit,
    alignment: Alignment.Horizontal = Alignment.End,
    verticalGap: Dp = 6.dp,
    maxPillActions: Int = 3
) {
    if (actions.isEmpty()) return
    val reduced = AgclioDesign.reducedMotion
    val motionStyle = ThemeManager.popupMotionStyle
    val closedScale = AppMotion.Transitions.popoverClosedScale(motionStyle)
    var mounted by remember { mutableStateOf(false) }
    var positionReady by remember { mutableStateOf(false) }
    val origin = remember { mutableStateOf<TransformOrigin?>(null) }
    val scaleXAnim = remember { Animatable(closedScale) }
    val scaleYAnim = remember { Animatable(closedScale) }
    val alphaAnim = remember { Animatable(0f) }

    LaunchedEffect(expanded) {
        if (expanded && !mounted) {
            positionReady = false
            origin.value = null
            val startScale = if (reduced) 1f else AppMotion.Transitions.popoverClosedScale(ThemeManager.popupMotionStyle)
            scaleXAnim.snapTo(startScale)
            scaleYAnim.snapTo(startScale)
            alphaAnim.snapTo(0f)
            mounted = true
        }
    }

    LaunchedEffect(expanded, positionReady, reduced, motionStyle) {
        if (expanded) {
            if (!positionReady) return@LaunchedEffect
            if (reduced) {
                scaleXAnim.snapTo(1f)
                scaleYAnim.snapTo(1f)
                alphaAnim.snapTo(1f)
            } else {
                coroutineScope {
                    launch { scaleXAnim.animateTo(1f, AppMotion.Transitions.popoverScaleX(true, motionStyle)) }
                    launch { scaleYAnim.animateTo(1f, AppMotion.Transitions.popoverScaleY(true, motionStyle)) }
                    launch { alphaAnim.animateTo(1f, AppMotion.Transitions.popoverAlpha(true, motionStyle)) }
                }
            }
        } else if (mounted) {
            if (!positionReady || reduced) {
                scaleXAnim.snapTo(closedScale)
                scaleYAnim.snapTo(closedScale)
                alphaAnim.snapTo(0f)
            } else {
                coroutineScope {
                    launch { scaleXAnim.animateTo(closedScale, AppMotion.Transitions.popoverScaleX(false, motionStyle)) }
                    launch { scaleYAnim.animateTo(closedScale, AppMotion.Transitions.popoverScaleY(false, motionStyle)) }
                    launch { alphaAnim.animateTo(0f, AppMotion.Transitions.popoverAlpha(false, motionStyle)) }
                }
            }
            mounted = false
            positionReady = false
        }
    }

    val density = LocalDensity.current
    val shadowInset = 18.dp
    val edge = with(density) { shadowInset.roundToPx() }
    val gapPx = with(density) { verticalGap.roundToPx() }
    val statusBarsInsets = WindowInsets.statusBars
    val bottomSafeInsets = WindowInsets.navigationBars.union(WindowInsets.ime)
    val currentDensity by rememberUpdatedState(density)
    val currentEdge by rememberUpdatedState(edge)
    val currentGap by rememberUpdatedState(gapPx)
    val currentAlignment by rememberUpdatedState(alignment)
    val currentStatusBars by rememberUpdatedState(statusBarsInsets)
    val currentBottomSafe by rememberUpdatedState(bottomSafeInsets)

    val provider = remember {
        object : PopupPositionProvider {
            override fun calculatePosition(
                anchorBounds: IntRect,
                windowSize: IntSize,
                layoutDirection: LayoutDirection,
                popupContentSize: IntSize
            ): IntOffset {
                val activeDensity = currentDensity
                val activeEdge = currentEdge
                val activeGap = currentGap
                val topInset = currentStatusBars.getTop(activeDensity)
                val bottomInset = currentBottomSafe.getBottom(activeDensity)
                val width = popupContentSize.width
                val height = popupContentSize.height
                val cardWidth = (width - 2 * activeEdge).coerceAtLeast(0)
                val cardHeight = (height - 2 * activeEdge).coerceAtLeast(0)
                val x = (anchorBounds.left +
                    currentAlignment.align(cardWidth, anchorBounds.width, layoutDirection) - activeEdge)
                    .coerceIn(0, (windowSize.width - width).coerceAtLeast(0))

                val belowY = anchorBounds.bottom + activeGap - activeEdge
                val aboveY = anchorBounds.top - activeGap - cardHeight - activeEdge
                val minY = (topInset - activeEdge).coerceAtLeast(0)
                val maxY = (windowSize.height - bottomInset - height + activeEdge)
                    .coerceAtMost(windowSize.height - height)
                    .coerceAtLeast(minY)
                val fitsBelow = (anchorBounds.bottom + activeGap + cardHeight) <= (windowSize.height - bottomInset)
                val y = (if (fitsBelow) belowY else aboveY).coerceIn(minY, maxY)

                val offset = IntOffset(x, y)
                val pivotX = if (currentAlignment == Alignment.Start) 0.12f else 0.88f
                val pivotY = if (fitsBelow) 0f else 1f
                origin.value = TransformOrigin(pivotX, pivotY)
                if (!positionReady) positionReady = true
                return offset
            }
        }
    }

    if (mounted) {
        Popup(
            popupPositionProvider = provider,
            onDismissRequest = { if (expanded) onDismissRequest() },
            properties = PopupProperties(focusable = true)
        ) {
            DsClearMaterialBackdrop {
                Box(
                    modifier = Modifier
                        .graphicsLayer {
                            val pivot = origin.value
                            if (pivot != null) transformOrigin = pivot
                            scaleX = scaleXAnim.value
                            scaleY = scaleYAnim.value
                            alpha = if (pivot == null) 0f else alphaAnim.value
                        }
                        .padding(shadowInset)
                ) {
                    val usePill = actions.size <= maxPillActions
                    val surfaceShape = if (usePill) CircleShape else RoundedCornerShape(AgclioDesign.radii.cardGroup)
                    DsSolidFloatingSurface(shape = surfaceShape) {
                        if (usePill) {
                            Row(
                                modifier = Modifier.padding(5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                actions.forEach { action ->
                                    Row(
                                        modifier = Modifier
                                            .heightIn(min = 36.dp)
                                            .clip(CircleShape)
                                            .clickable(enabled = expanded, role = Role.Button) {
                                                onDismissRequest()
                                                action.onClick()
                                            }
                                            .padding(horizontal = 13.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(7.dp)
                                    ) {
                                        Icon(
                                            imageVector = action.icon,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.onSurface,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Text(
                                            text = action.label,
                                            fontSize = 14.sp,
                                            lineHeight = 18.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        } else {
                            val rowShape = RoundedCornerShape(14.dp)
                            Column(
                                modifier = Modifier
                                    .widthIn(min = 188.dp, max = 280.dp)
                                    .padding(6.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                actions.forEach { action ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(min = 40.dp)
                                            .clip(rowShape)
                                            .clickable(enabled = expanded, role = Role.Button) {
                                                onDismissRequest()
                                                action.onClick()
                                            }
                                            .padding(horizontal = 12.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        Icon(
                                            imageVector = action.icon,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.onSurface,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Text(
                                            text = action.fullLabel,
                                            fontSize = 14.sp,
                                            lineHeight = 18.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
