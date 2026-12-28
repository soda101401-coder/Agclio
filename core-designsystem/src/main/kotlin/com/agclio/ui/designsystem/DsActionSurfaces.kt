package com.agclio.ui.designsystem

import com.agclio.theme.DsPopupTriggerState
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppMotion
import com.agclio.theme.isAppInDarkTheme
import com.agclio.theme.Ios27Motion
import com.agclio.theme.PopupMotionStyle
import com.agclio.theme.ThemeManager
import com.agclio.theme.usesJellyPopupMotion
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.rememberTransition
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.Animatable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties

internal val LocalTopBarPopupTrigger = compositionLocalOf<DsPopupTriggerState?> { null }

/** An exiting action surface remains visible, but no longer accepts new row actions. */
internal val LocalActionSurfaceInteractive = compositionLocalOf { true }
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
internal val LocalJellyOwnsPopoverShadow = compositionLocalOf { false }
internal val LocalTopBarFluidPopupTrigger = compositionLocalOf<DsFluidPopupTrigger?> { null }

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
    maxShadowInset: Dp = DS_POPOVER_SHADOW_INSET,
    waitForFirstPlacement: Boolean = false,
    fluidTrigger: DsFluidPopupTrigger? = null,
    popupTrigger: DsPopupTriggerState? = null,
    fluidExpanded: Boolean = false,
    onFluidClosed: (() -> Unit)? = null,
    onFluidTriggerTap: ((IntOffset) -> Boolean)? = null,
    fluidRadius: Dp = AgclioDesign.radii.popover,
    carryState: DsPopupCarryState? = null,
    slideScrollState: ScrollState? = null,
    dismissOnOutsideTap: Boolean = focusable,
    content: @Composable () -> Unit
) {
    val density = LocalDensity.current
    val inset = maxShadowInset.coerceIn(0.dp, DS_POPOVER_SHADOW_INSET)
    val edge = with(density) { inset.roundToPx() }
    val topSafe = WindowInsets.statusBars.getTop(density)
    val origin = remember { mutableStateOf<TransformOrigin?>(null) }
    val jelly = usesJellyPopupMotion(ThemeManager.popupMotionStyle, AgclioDesign.reducedMotion)
    val fluid = (fluidTrigger ?: popupTrigger?.fluidTrigger)?.takeIf { jelly && it.recorded && it.bounds != null }
    val available = with(density) { ((if (fluid != null) anchor.bottom else anchor.top) - topSafe + edge).coerceAtLeast(edge * 2 + 1).toDp() }
    val fluidPlacement = remember { mutableStateOf<PopupFluidPlacement?>(null) }
    val spread = with(density) { 23.dp.roundToPx() }
    val space = fluid?.bounds?.let { PopupFluidSpace(spread, spread) } ?: PopupFluidSpace.None
    val currentSpace by rememberUpdatedState(space)
    val currentFluid by rememberUpdatedState(fluid)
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
    val slide = if (carryState != null || slideScrollState != null) {
        val controller = remember(carryState) { DsPopupSlideController() }
        DsPopupSlideMenu(controller, carryState, slideScrollState, onDismissRequest, observeOnly = carryState == null)
    } else null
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
                val localSpace = currentSpace
                val bodySize = localSpace.bodySize(popupContentSize)
                val width = bodySize.width
                val height = bodySize.height
                val cardWidth = (width - 2 * activeEdge).coerceAtLeast(0)
                val x = activeAnchor.left + currentHorizontalAlignment.align(cardWidth, activeAnchor.width, layoutDirection) - activeEdge
                val targetBottom = if (currentFluid != null) activeAnchor.bottom else activeAnchor.top
                val offset = IntOffset(
                    x.coerceIn(0, (windowSize.width - width).coerceAtLeast(0)),
                    (targetBottom - height + activeEdge).coerceIn(0, (windowSize.height - height).coerceAtLeast(0))
                )
                origin.value = popupAnchorOrigin(currentMotionAnchor, offset, bodySize)
                if (morphTarget != null) {
                    morphTarget.value = popupMorphTarget(currentMotionAnchor, offset, bodySize, activeEdge)
                }
                if (containerBounds != null) {
                    containerBounds.value = popupContainerBounds(currentMotionAnchor, offset, bodySize, activeEdge)
                }
                if (width > 0 && height > 0) placed?.value = true
                val result = localSpace.windowOffset(offset)
                fluidPlacement.value = currentFluid?.let {
                    it.activePart = currentMotionAnchor
                    popupFluidPlacement(currentMotionAnchor, result, bodySize, localSpace, activeEdge,
                        kind = it.kind, density = density.density)
                }
                return result
            }
        }
    }
    val body: @Composable () -> Unit = {
        Box(Modifier.heightIn(max = available)) {
            CompositionLocalProvider(
                LocalPopoverShadowInset provides inset,
                LocalButtonPopupOrigin provides origin,
                LocalButtonMorphTarget provides morphTarget,
                LocalButtonContainerBounds provides containerBounds,
                LocalOptionalButtonPopupOrigin provides origin,
                LocalButtonRevealReady provides (placed?.value ?: true),
                LocalButtonPopupSlideMenu provides slide,
            ) {
                content()
            }
        }
    }
    if (fluid != null) {
        DsFluidPopupHost(
            positionProvider = provider,
            anchorBounds = anchor,
            focusable = focusable,
            onDismissRequest = onDismissRequest,
            onOutsideTap = onFluidTriggerTap,
            dismissOnOutsideTap = dismissOnOutsideTap,
        ) { sameWindow ->
            DsFluidPopupWindowBody(
                trigger = fluid,
                expanded = fluidExpanded,
                placement = fluidPlacement.value,
                space = space,
                radius = fluidRadius,
                onDismissRequest = onDismissRequest,
                onClosed = onFluidClosed,
                onSourceTap = onFluidTriggerTap,
                sameWindow = sameWindow,
                slide = slide,
                content = body,
            )
        }
    } else {
        Popup(
            popupPositionProvider = provider,
            onDismissRequest = onDismissRequest,
            properties = PopupProperties(focusable = focusable, clippingEnabled = true)
        ) {
            DsClearMaterialBackdrop { body() }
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
    trigger: DsPopupTriggerState? = null,
    content: @Composable () -> Unit
) {
    val shadowInset = LocalPopoverShadowInset.current
    if (LocalFluidPopupBody.current != null) {
        Box(modifier.padding(shadowInset), contentAlignment = contentAlignment) {
            CompositionLocalProvider(LocalPopoverShadowInset provides 0.dp, LocalActionSurfaceInteractive provides !closing, content = content)
        }
        return
    }
    val reducedMotion = AgclioDesign.reducedMotion
    val motionStyle = ThemeManager.popupMotionStyle
    val optionalOrigin = LocalOptionalButtonPopupOrigin.current
    val morphTarget = LocalButtonMorphTarget.current
    val containerBounds = LocalButtonContainerBounds.current
    val jellyContainer = usesJellyPopupMotion(motionStyle, reducedMotion) && containerBounds != null
    val visibility = remember { Animatable(if (reducedMotion) 1f else 0f) }
    val startX = AppMotion.Transitions.compactPopoverClosedScaleX(motionStyle)
    val startY = AppMotion.Transitions.compactPopoverClosedScaleY(motionStyle)
    val scaleXAnim = remember { Animatable(if (reducedMotion) 1f else startX) }
    val scaleYAnim = remember { Animatable(if (reducedMotion) 1f else startY) }
    val latestOnClosed by rememberUpdatedState(onClosed)
    var closeDelivered by remember { mutableStateOf(false) }
    val revealReady = LocalButtonRevealReady.current || reducedMotion || closing
    val triggerReady = jellyContainer && revealReady && containerBounds?.value != null
    if (trigger != null && triggerReady) {
        DisposableEffect(trigger, scaleXAnim) { onDispose { trigger.released(scaleXAnim) } }
        LaunchedEffect(trigger, closing) { if (!closing) trigger.opened(scaleXAnim) }
    }
    LaunchedEffect(closing, reducedMotion, revealReady, motionStyle, trigger) {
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
                coroutineScope {
                    launch { scaleXAnim.animateTo(1f, Ios27Motion.popupDropletOpenXSpring()) }
                    launch { scaleYAnim.animateTo(1f, Ios27Motion.popupDropletOpenYSpring()) }
                }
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
                coroutineScope {
                    val landingJob = trigger?.let { activeTrigger ->
                        launch {
                            activeTrigger.awaitGlassLanding(
                                scaleXAnim,
                                { popupJellyProgress(scaleXAnim.value, startX) },
                                { popupJellyProgress(scaleYAnim.value, startY) },
                            )
                        }
                    }
                    val xJob = launch { scaleXAnim.animateTo(startX, Ios27Motion.popupDropletCloseXSpring()) }
                    val yJob = launch { scaleYAnim.animateTo(startY, Ios27Motion.popupDropletCloseYSpring()) }
                    xJob.join()
                    yJob.join()
                    landingJob?.cancel()
                }
                scaleXAnim.snapTo(startX)
                scaleYAnim.snapTo(startY)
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
            trigger?.landed(scaleXAnim)
            closeDelivered = true
            latestOnClosed()
        }
    }
    val jellyProgressX = { popupJellyProgress(scaleXAnim.value, startX) }
    val jellyProgressY = { popupJellyProgress(scaleYAnim.value, startY) }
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
            val isDark = isAppInDarkTheme()
            Box(
                Modifier.padding(shadowInset).dsJellyContainerClip(
                    boundsProvider = { containerBounds?.value },
                    progressProvider = jellyProgressY,
                    progressXProvider = jellyProgressX,
                    openRadius = AgclioDesign.radii.popover,
                    visible = { revealReady },
                    settledProvider = { !closing && !scaleXAnim.isRunning && !scaleYAnim.isRunning },
                    isDark = isDark,
                )
            ) {
                CompositionLocalProvider(
                    LocalPopoverShadowInset provides 0.dp,
                    LocalJellyOwnsPopoverShadow provides true,
                    LocalActionSurfaceInteractive provides !closing,
                    LocalJellyPopupBodyMotion provides Modifier.dsJellyContentFadeThrough(
                        boundsProvider = { containerBounds?.value },
                        progressProvider = { minOf(jellyProgressX(), jellyProgressY()) },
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
    trigger: DsPopupTriggerState? = null,
    content: @Composable () -> Unit
) {
    val shadowInset = LocalPopoverShadowInset.current
    if (LocalFluidPopupBody.current != null) {
        Box(Modifier.padding(shadowInset)) {
            CompositionLocalProvider(LocalPopoverShadowInset provides 0.dp, content = content)
        }
        return
    }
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
    val isDark = isAppInDarkTheme()
    val scaleXState = transition.animateFloat(
        transitionSpec = {
            if (targetState) Ios27Motion.popupDropletOpenXSpring(reduced)
            else Ios27Motion.popupDropletCloseXSpring(reduced)
        },
        label = "popover_jelly_progress_x"
    ) { if (it || reduced) 1f else closedScale }
    val scaleYState = transition.animateFloat(
        transitionSpec = {
            if (targetState) Ios27Motion.popupDropletOpenYSpring(reduced)
            else Ios27Motion.popupDropletCloseYSpring(reduced)
        },
        label = "popover_jelly_progress_y"
    ) { if (it || reduced) 1f else closedScale }
    val progressXProvider = { popupJellyProgress(scaleXState.value, closedScale) }
    val progressProvider = { popupJellyProgress(scaleYState.value, closedScale) }
    val opening = visibleState.targetState
    val triggerReady = revealReady && containerBounds?.value != null
    if (trigger != null && triggerReady) {
        DisposableEffect(trigger, visibleState) {
            onDispose { trigger.released(visibleState) }
        }
        LaunchedEffect(trigger, opening) {
            if (opening) trigger.opened(visibleState)
            else trigger.awaitGlassLanding(visibleState, progressXProvider, progressProvider)
        }
    }
    Box(
        Modifier
            .padding(shadowInset)
            .dsJellyContainerClip(
                boundsProvider = { containerBounds?.value },
                progressProvider = progressProvider,
                progressXProvider = progressXProvider,
                openRadius = AgclioDesign.radii.popover,
                visible = { revealReady },
                settledProvider = { visibleState.targetState && visibleState.isIdle },
                isDark = isDark,
            )
    ) {
        CompositionLocalProvider(
            LocalPopoverShadowInset provides 0.dp,
            LocalJellyOwnsPopoverShadow provides true,
            LocalJellyPopupBodyMotion provides Modifier.dsJellyContentFadeThrough(
                boundsProvider = { containerBounds?.value },
                progressProvider = { minOf(progressXProvider(), progressProvider()) },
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
    trigger: DsPopupTriggerState? = null,
    fluidTrigger: DsFluidPopupTrigger? = null,
    slideScrollState: ScrollState? = null,
    // Self-contained short menus only; specialized or long-content panels keep their own placement.
    detachedMotion: Boolean = fitContent && scrollContent,
    content: @Composable ColumnScope.() -> Unit
) {
    val topBarTrigger = LocalTopBarPopupTrigger.current
    val realTrigger = fluidTrigger ?: LocalTopBarFluidPopupTrigger.current ?: trigger?.fluidTrigger
    val enableFluid = usesJellyPopupMotion(ThemeManager.popupMotionStyle, AgclioDesign.reducedMotion)
    val sameWindowHost = LocalFluidPopupOverlayHost.current?.ownerRootView === LocalView.current.rootView
    val useDetached = enableFluid && detachedMotion && sameWindowHost &&
        realTrigger == null && trigger == null && topBarTrigger == null
    val layoutAnchor = if (useDetached) rememberDetachedPopupLayoutBounds() else null
    val detached = if (useDetached) rememberDsFluidPopupTrigger(DsPopupSourceKind.DETACHED) else null
    val fluid = realTrigger?.takeIf { enableFluid && it.recorded && it.bounds != null }
        ?: detached?.takeIf { layoutAnchor != null }
    val effectiveCarry = carryState ?: trigger?.dragSelection
    val effectiveFocusable = focusable && effectiveCarry?.pointerHeld != true
    val motionState = rememberDsPopupMotionState(
        expanded = expanded && fluid == null && !useDetached, trackMorphTarget = true,
        onClosed = if (fluid == null) onClosed else null,
        trigger = if (fluid == null) trigger ?: LocalTopBarPopupTrigger.current else null,
    )

    val density = LocalDensity.current
    val fluidPlacement = remember { mutableStateOf<PopupFluidPlacement?>(null) }
    val reserve = with(density) { 23.dp.roundToPx() }
    val space = if (fluid != null) PopupFluidSpace(reserve, reserve) else PopupFluidSpace.None
    val currentSpace by rememberUpdatedState(space)
    val currentFluid by rememberUpdatedState(fluid)
    val capsuleHeight by rememberUpdatedState(with(density) { AgclioDesign.sizes.primaryPillHeight.toPx() })
    val padding = DS_POPOVER_SHADOW_INSET
    val edge = with(density) { padding.roundToPx() }
    val statusBarsInsets = WindowInsets.statusBars
    val bottomSafeInsets = WindowInsets.navigationBars.union(WindowInsets.ime)
    val currentDensity by rememberUpdatedState(density)
    val currentEdge by rememberUpdatedState(edge)
    val currentPreferAbove by rememberUpdatedState(preferAbove)
    val currentBelowAnchor by rememberUpdatedState(belowAnchor)
    val currentStatusBars by rememberUpdatedState(statusBarsInsets)
    val currentBottomSafe by rememberUpdatedState(bottomSafeInsets)
    val provider = remember(motionState.morphTarget, motionState.containerBounds) {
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
                val localSpace = currentSpace
                val bodySize = localSpace.bodySize(popupContentSize)
                val width = bodySize.width
                val height = bodySize.height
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
                val hasVisualSource = currentFluid?.kind?.hasVisualSource == true
                val y = when {
                    hasVisualSource && currentBelowAnchor -> below
                    hasVisualSource && currentPreferAbove -> if (above >= minY) above else below
                    hasVisualSource -> if (below + height - activeEdge <= windowSize.height - bottomInset) below else above
                    currentBelowAnchor -> anchorBounds.bottom - activeEdge
                    currentPreferAbove -> (anchorBounds.top - height + activeEdge).let { if (it >= minY) it else anchorBounds.bottom - activeEdge }
                    else -> if (below + height - activeEdge <= windowSize.height - bottomInset) below else above
                }.coerceIn(minY, maxY)
                val offset = IntOffset(x, y)
                val pivot = popupAnchorOrigin(anchorBounds, offset, bodySize)
                val morph = if (motionState.morphTarget != null) {
                    popupMorphTarget(anchorBounds, offset, bodySize, activeEdge)
                } else null
                val bounds = if (motionState.containerBounds != null) {
                    popupContainerBounds(anchorBounds, offset, bodySize, activeEdge)
                } else null
                motionState.reportPosition(pivot = pivot, bounds = bounds, morph = morph)
                val result = localSpace.windowOffset(offset)
                fluidPlacement.value = currentFluid?.let { source ->
                    val realBounds = source.bounds
                    source.activePart = realBounds
                    popupFluidPlacement(realBounds, result, bodySize, localSpace, activeEdge,
                        kind = source.kind, density = activeDensity.density, capsuleHeight = capsuleHeight)
                }
                return result
            }
        }
    }
    val mounted = if (fluid == null) !useDetached && motionState.mounted else expanded || fluid.retainsPopup
    if (mounted) {
        val slideController = remember { DsPopupSlideController() }
        val scrollState = if (scrollContent) rememberScrollState() else null
        val interactionScroll = scrollState ?: slideScrollState
        val slide = DsPopupSlideMenu(slideController, effectiveCarry, interactionScroll)
        val menu: @Composable () -> Unit = {
            CompositionLocalProvider(LocalPopoverShadowInset provides 0.dp) {
                val screenHeight = LocalConfiguration.current.screenHeightDp.dp
                val screenWidth = LocalConfiguration.current.screenWidthDp.dp
                val insetHeight = with(density) {
                    (statusBarsInsets.getTop(density) + bottomSafeInsets.getBottom(density)).toDp()
                }
                val maxHeight = (screenHeight - insetHeight - padding * 2).coerceAtLeast(56.dp).coerceAtMost(560.dp)
                val maxWidth = (screenWidth - padding * 2).coerceAtLeast(56.dp).coerceAtMost(maxMenuWidth.coerceAtLeast(56.dp))
                Box(if (fluid == null) Modifier.dsPopupSlideTracking(slideController, expanded, effectiveCarry, interactionScroll)
                    else Modifier) {
                    DsFloatingPopover(
                        modifier = (if (fitContent) Modifier.widthIn(min = minOf(120.dp, maxWidth), max = maxWidth).width(IntrinsicSize.Max)
                        else Modifier.widthIn(min = minOf(200.dp, maxWidth), max = maxWidth))
                            .then(if (fluid == null) Modifier.dsPopupOvershootStretch(
                                slideController, expanded, RoundedCornerShape(AgclioDesign.radii.popover),
                            ) else Modifier),
                        contentPadding = PaddingValues(0.dp),
                        backdrop = true,
                        elasticPress = false
                    ) {
                        CompositionLocalProvider(LocalActionSurfaceInteractive provides expanded, LocalPopupSlideController provides slideController) {
                            Column(
                                Modifier
                                    .then(if (fluid == null) motionState.contentFadeModifier(expanded) else Modifier)
                                    .heightIn(max = maxHeight)
                                    .then(if (scrollState != null) Modifier.verticalScroll(scrollState) else Modifier)
                                    .dsPopupSlidePillBackground(slideController)
                                    .padding(vertical = AgclioDesign.spacing.xs),
                                content = content
                            )
                        }
                    }
                }
            }
        }
        if (fluid != null) {
            DsFluidPopupHost(
                positionProvider = provider,
                anchorBounds = fluid.bounds ?: layoutAnchor ?: IntRect.Zero,
                focusable = effectiveFocusable,
                onDismissRequest = { if (expanded) onDismissRequest() },
            ) { sameWindow ->
                DsFluidPopupWindowBody(
                    trigger = fluid,
                    expanded = expanded,
                    placement = fluidPlacement.value,
                    space = space,
                    radius = AgclioDesign.radii.popover,
                    onDismissRequest = { if (expanded) onDismissRequest() },
                    onClosed = onClosed,
                    sameWindow = sameWindow,
                    slide = slide,
                ) { Box(Modifier.padding(padding)) { menu() } }
            }
        } else {
            Popup(popupPositionProvider = provider,
                onDismissRequest = { if (expanded) onDismissRequest() },
                properties = PopupProperties(focusable = effectiveFocusable, clippingEnabled = true)) {
                DsClearMaterialBackdrop {
                    DsPopupMotionBox(motionState, expanded, shadowInset = padding, openRadius = AgclioDesign.radii.popover, content = menu)
                }
            }
        }
    }
}
