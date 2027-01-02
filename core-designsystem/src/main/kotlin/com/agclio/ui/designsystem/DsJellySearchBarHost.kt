package com.agclio.ui.designsystem

import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppMotion
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.shape.CircleShape
import kotlin.math.roundToInt

internal data class SearchMorphSource(val bounds: Rect, val grouped: Boolean, val tint: Color)

/** Only the actual clicked toolbar action leases its visual origin to the search host. */
@Stable
class DsJellySearchAnchor internal constructor() {
    internal var measured by mutableStateOf<SearchMorphSource?>(null)
    internal var captured by mutableStateOf<SearchMorphSource?>(null)
    internal var takenOver by mutableStateOf(false)
    internal var morphActive by mutableStateOf(false)

    fun capture() {
        // An interruption retains the captured start geometry, including a detached source.
        if (!morphActive) captured = measured
    }

    internal fun updateOwnership(active: Boolean) {
        morphActive = active
        takenOver = active && captured != null
        if (!active) captured = null
    }
}

/** Record the source slot without changing its size, semantics, press behavior or click target. */
fun Modifier.dsJellySearchSource(
    anchor: DsJellySearchAnchor?,
    tint: Color,
    grouped: Boolean = false,
): Modifier = if (anchor == null) this else onGloballyPositioned { coordinates ->
    if (coordinates.isAttached) {
        val bounds = coordinates.boundsInWindow()
        if (!bounds.isEmpty) anchor.measured = SearchMorphSource(bounds, grouped, tint)
    }
}.drawWithContent {
    if (!anchor.takenOver) drawContent()
}

internal val LocalDsJellySearchBody = compositionLocalOf<DsTactileState?> { null }

/** Fixed-size editable body plus one independently measured material shell and one search glyph. */
@Composable
fun DsJellySearchBarHost(
    expanded: Boolean,
    modifier: Modifier = Modifier,
    triggerOnEnd: Boolean = true,
    actionSlotSize: Dp = 44.dp,
    actionVisualSize: Dp = actionSlotSize,
    gap: Dp = AgclioDesign.spacing.sm,
    expandedRowPadding: PaddingValues = PaddingValues(0.dp),
    collapsedContent: @Composable (DsJellySearchAnchor) -> Unit,
    expandedField: @Composable (Modifier) -> Unit,
    expandedAction: @Composable () -> Unit,
    expandedAccessory: (@Composable () -> Unit)? = null,
) {
    val reducedMotion = AgclioDesign.reducedMotion
    val transition = updateTransition(expanded, label = "ds_jelly_search")
    val progress = transition.animateFloat(
        transitionSpec = {
            when {
                reducedMotion -> snap()
                targetState -> AppMotion.Springs.searchCancelLink()
                else -> AppMotion.Springs.searchCancelClose()
            }
        },
        label = "ds_jelly_search_morph",
    ) { if (it) 1f else 0f }
    val active = expanded || transition.isRunning || transition.currentState != transition.targetState
    DsRouteMotionToken(active = transition.isRunning, kind = DsRouteMotionKind.Gesture)
    val anchor = remember { DsJellySearchAnchor() }
    SideEffect { anchor.updateOwnership(active) }
    val showCollapsed by remember(progress, active) {
        derivedStateOf { !active || progress.value < .46f }
    }
    val density = LocalDensity.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val direction = LocalLayoutDirection.current
    val hostOriginState = remember { mutableStateOf(Offset.Zero) }
    val hostHeightState = remember { mutableStateOf(0) }
    val collapsedOriginState = remember { mutableStateOf(Offset.Zero) }
    val tactile = rememberDsTactileState(DsTactilePreset.CARD)
    val base = dsGroupedCardColor()
    val glyphTint = dsReadableForeground(base, MaterialTheme.colorScheme.onSurface)
    val path = remember { Path() }
    val fieldHeight = 46.dp
    val rowHeight = maxOf(actionVisualSize, fieldHeight) +
        expandedRowPadding.calculateTopPadding() + expandedRowPadding.calculateBottomPadding()

    Column(modifier.fillMaxWidth()) {
        Box(
            Modifier.fillMaxWidth().heightIn(min = 46.dp)
                .onGloballyPositioned {
                    hostOriginState.value = it.positionInWindow()
                    hostHeightState.value = it.size.height
                },
            contentAlignment = Alignment.Center,
        ) {
            if (showCollapsed) {
                Box(
                    Modifier.fillMaxWidth()
                        .onGloballyPositioned { collapsedOriginState.value = it.positionInWindow() }
                        .graphicsLayer {
                            alpha = if (active) searchMorphCollapsedAlpha(progress.value) else 1f
                        }
                        .drawWithContent {
                            val source = anchor.captured
                            if (anchor.takenOver && source?.grouped == true) {
                                val slot = source.bounds.translate(-collapsedOriginState.value)
                                clipRect(slot.left, slot.top, slot.right, slot.bottom, ClipOp.Difference) {
                                    this@drawWithContent.drawContent()
                                }
                            } else drawContent()
                        }
                        .then(if (expanded) Modifier.clearAndSetSemantics {}.searchMorphBlockInput() else Modifier),
                ) { collapsedContent(anchor) }
            }
            if (active) {
                BoxWithConstraints(
                    Modifier.fillMaxWidth().height(rowHeight),
                    contentAlignment = Alignment.Center,
                ) {
                    val targets = with(density) {
                        searchMorphTargets(
                            maxWidth.toPx(), rowHeight.toPx(),
                            expandedRowPadding.calculateLeftPadding(direction).toPx(),
                            expandedRowPadding.calculateRightPadding(direction).toPx(),
                            expandedRowPadding.calculateTopPadding().toPx(),
                            expandedRowPadding.calculateBottomPadding().toPx(),
                            fieldHeight.toPx(), actionSlotSize.toPx(), gap.toPx(), triggerOnEnd, rtl,
                        )
                    }
                    val overlayOriginState = remember { mutableStateOf<Offset?>(null) }
                    val rowHeightPx = with(density) { rowHeight.toPx() }
                    val cornerRadiusPx = with(density) { 24.dp.toPx() }
                    fun frame() = searchMorphFrame(
                        progress.value,
                        anchor.captured?.bounds?.translate(
                            -(overlayOriginState.value ?: (hostOriginState.value + Offset(
                                0f, (hostHeightState.value - rowHeightPx).coerceAtLeast(0f) / 2f,
                            ))),
                        ),
                        targets.field,
                        cornerRadiusPx,
                        rtl,
                    )
                    Box(
                        Modifier.fillMaxSize().onGloballyPositioned { overlayOriginState.value = it.positionInWindow() },
                    ) {
                        DsTopBarCapsuleSurface(
                            color = dsMaterialCardColor(base),
                            backdropBase = base,
                            modifier = Modifier.searchMorphPlace { frame().shell }
                                .graphicsLayer { alpha = frame().shellAlpha }
                                .dsTactileShell(tactile, CircleShape, enabled = expanded),
                        )
                        Box(
                            Modifier.fillMaxSize().drawWithContent {
                                val shell = frame().shell
                                path.reset()
                                path.addRoundRect(RoundRect(shell, CornerRadius(shell.height / 2f)))
                                clipPath(path) { this@drawWithContent.drawContent() }
                            },
                        ) {
                            Box(
                                Modifier.searchMorphPlace { searchMorphBodyBounds(frame().shell, targets.field, rtl) }
                                    .then(if (!expanded) Modifier.clearAndSetSemantics {} else Modifier)
                                    .then(if (expanded && transition.isRunning) Modifier.searchMorphBlockInput() else Modifier)
                                    .graphicsLayer { alpha = frame().bodyAlpha },
                            ) {
                                CompositionLocalProvider(LocalDsJellySearchBody provides tactile) {
                                    expandedField(Modifier.fillMaxWidth())
                                }
                            }
                        }
                        Icon(
                            imageVector = DsRoundedIcons.Search,
                            contentDescription = null,
                            tint = anchor.captured?.tint ?: glyphTint,
                            modifier = Modifier.searchMorphPlace {
                                val c = frame().glyph
                                val half = with(density) { 10.dp.toPx() }
                                Rect(c.x - half, c.y - half, c.x + half, c.y + half)
                            }.graphicsLayer { alpha = frame().shellAlpha },
                        )
                        val actionInteractive by remember(progress, expanded) {
                            derivedStateOf { expanded && progress.value > .40f }
                        }
                        Box(
                            Modifier.searchMorphPlaceAction(alignRight = triggerOnEnd != rtl) {
                                val pose = frame()
                                searchMorphActionBounds(pose.shell, targets.action, pose.actionAlpha,
                                    with(density) { gap.toPx() }, triggerOnEnd != rtl)
                            }
                                .then(if (!actionInteractive) Modifier.clearAndSetSemantics {}.searchMorphBlockInput() else Modifier)
                                .graphicsLayer {
                                    val a = frame().actionAlpha
                                    alpha = a
                                    scaleX = .62f + .38f * a
                                    scaleY = scaleX
                                },
                            contentAlignment = Alignment.Center,
                        ) { expandedAction() }
                    }
                }
            }
        }
        if (expandedAccessory != null) {
            AnimatedVisibility(
                visible = expanded,
                enter = AppMotion.Transitions.selectionEnter(reducedMotion),
                exit = AppMotion.Transitions.selectionExit(reducedMotion),
            ) { expandedAccessory() }
        }
    }
}

/** Only the shell's own dimensions change; field body and glyph measure at stable size. */
private fun Modifier.searchMorphPlace(rect: () -> Rect): Modifier = layout { measurable, constraints ->
    val r = rect()
    val width = r.width.roundToInt().coerceAtLeast(1)
    val height = r.height.roundToInt().coerceAtLeast(1)
    val child = measurable.measure(Constraints.fixed(width, height))
    layout(constraints.maxWidth, constraints.maxHeight) {
        child.place(r.left.roundToInt(), r.top.roundToInt())
    }
}

/** The previous reader reserves 44dp but its back button keeps the 48dp touch target. */
private fun Modifier.searchMorphPlaceAction(alignRight: Boolean, rect: () -> Rect): Modifier = layout { measurable, constraints ->
    val bounds = rect()
    val child = measurable.measure(Constraints(maxWidth = constraints.maxWidth, maxHeight = constraints.maxHeight))
    val x = if (alignRight) bounds.right - child.width else bounds.left
    val y = bounds.center.y - child.height / 2f
    layout(constraints.maxWidth, constraints.maxHeight) { child.place(x.roundToInt(), y.roundToInt()) }
}

private fun Modifier.searchMorphBlockInput() = pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
    }
}
