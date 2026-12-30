package com.agclio.ui.designsystem

import com.agclio.theme.rememberDsPopupTriggerState
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppMotion
import com.agclio.theme.ThemeManager
import com.agclio.theme.PopupMotionStyle
import com.agclio.theme.dsCollapseRebound
import com.agclio.theme.usesJellyPopupMotion
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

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
    val trigger = rememberDsPopupTriggerState()
    val canOpen = options.isNotEmpty() && pendingSelection == null
    Box(modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(AgclioDesign.radii.md))
                .background(if (expanded) dsPressHighlightFill() else Color.Transparent)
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
                modifier = Modifier.dsCollapseRebound(expanded = expanded, trigger = trigger))
        }
        DsAnchoredPopup(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            fitContent = true,
            carryState = carryState,
            trigger = trigger,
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

/** Reserve room for a real separated source without moving the final menu body. */
internal fun floatingActionPopupFluidSpace(reserve: Int, gap: Int, sourceHeight: Int): PopupFluidSpace {
    val headroom = reserve + if (sourceHeight > 0) sourceHeight + gap.coerceAtLeast(0) else 0
    return PopupFluidSpace(headroom, headroom)
}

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
    maxPillActions: Int = 3,
    fluidTrigger: DsFluidPopupTrigger? = null,
    onClosed: (() -> Unit)? = null,
) {
    if (actions.isEmpty()) return
    val enableFluid = usesJellyPopupMotion(ThemeManager.popupMotionStyle, AgclioDesign.reducedMotion)
    val sameWindowHost = LocalFluidPopupOverlayHost.current?.ownerRootView === LocalView.current.rootView
    // A measured layout anchor is not necessarily a visual control. A caller
    // supplying a real trigger must never fall back to a center droplet.
    val useDetached = enableFluid && sameWindowHost && fluidTrigger == null
    val layoutAnchor = if (useDetached) rememberDetachedPopupLayoutBounds() else null
    val detached = if (useDetached) rememberDsFluidPopupTrigger(DsPopupSourceKind.DETACHED) else null
    val fluid = fluidTrigger?.takeIf { enableFluid && sameWindowHost && it.recorded && it.bounds != null }
        ?: detached?.takeIf { layoutAnchor != null }
    val motionState = rememberDsPopupMotionState(
        expanded = expanded && fluid == null && !useDetached,
        onClosed = if (fluid == null) onClosed else null,
    )

    val density = LocalDensity.current
    val fluidPlacement = remember { mutableStateOf<PopupFluidPlacement?>(null) }
    val reserve = with(density) { 23.dp.roundToPx() }
    // The card sits a gap outside its file/photo, unlike overlapping anchor
    // menus. Include that complete visual source in the motion drawing bounds.
    val space = if (fluid != null) floatingActionPopupFluidSpace(
        reserve = reserve,
        gap = with(density) { verticalGap.roundToPx() },
        sourceHeight = fluid.takeIf { it.kind.hasVisualSource }?.bounds?.height ?: 0,
    ) else PopupFluidSpace.None
    val currentSpace by rememberUpdatedState(space)
    val currentFluid by rememberUpdatedState(fluid)
    val capsuleHeight by rememberUpdatedState(with(density) { AgclioDesign.sizes.primaryPillHeight.toPx() })
    val shadowInset = DS_POPOVER_SHADOW_INSET
    val edge = with(density) { shadowInset.roundToPx() }
    val gapPx = with(density) { verticalGap.roundToPx() }
    val statusBarsInsets = WindowInsets.statusBars
    val bottomSafeInsets = WindowInsets.navigationBars.union(WindowInsets.ime)
    val currentDensity by rememberUpdatedState(density)
    val currentEdge by rememberUpdatedState(edge)
    val currentGap by rememberUpdatedState(gapPx)
    val currentAlignment by rememberUpdatedState(alignment)
    val currentVisualAnchor by rememberUpdatedState(fluidTrigger?.bounds)
    val currentStatusBars by rememberUpdatedState(statusBarsInsets)
    val currentBottomSafe by rememberUpdatedState(bottomSafeInsets)

    val provider = remember(motionState.containerBounds) {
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
                val localSpace = currentSpace
                val bodySize = localSpace.bodySize(popupContentSize)
                val width = bodySize.width
                val height = bodySize.height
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
                val bounds = if (motionState.containerBounds != null) {
                    popupContainerBounds(anchorBounds, offset, bodySize, activeEdge)
                } else null
                motionState.reportPosition(
                    pivot = currentVisualAnchor?.let { popupAnchorOrigin(it, offset, bodySize) }
                        ?: TransformOrigin(pivotX, pivotY),
                    bounds = bounds,
                )
                val result = localSpace.windowOffset(offset)
                fluidPlacement.value = currentFluid?.let { source ->
                    val realBounds = source.bounds
                    source.activePart = realBounds
                    popupFluidPlacement(
                        realBounds, result, bodySize, localSpace, activeEdge,
                        kind = source.kind, density = activeDensity.density, capsuleHeight = capsuleHeight,
                    )
                }
                return result
            }
        }
    }

    val mounted = if (fluid == null) !useDetached && motionState.mounted else expanded || fluid.retainsPopup
    if (mounted) {
        val usePill = actions.size <= maxPillActions
        val openRadius = if (usePill) 23.dp else AgclioDesign.radii.cardGroup
        val surfaceShape = if (usePill) CircleShape else DsSquircleShape(AgclioDesign.radii.cardGroup)
        val popupContent: @Composable () -> Unit = {
            val bodyOnly = LocalFluidPopupBody.current == true
            DsSolidFloatingSurface(
                shape = surfaceShape,
                frosted = true,
                modifier = Modifier
                    .then(if (bodyOnly) Modifier else Modifier.dsElasticPress(enabled = expanded, highlightShape = surfaceShape))
                    .then(if (fluid == null) motionState.contentFadeModifier(expanded) else Modifier),
            ) {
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
        if (fluid != null) {
            DsFluidPopupHost(
                positionProvider = provider,
                anchorBounds = fluid.bounds ?: layoutAnchor ?: IntRect.Zero,
                // The added source drawing band must not shrink the menu's
                // normal measured body on a short screen or under the IME.
                verticalMeasureHeadroom = (space.vertical - reserve * 2).coerceAtLeast(0),
                focusable = true,
                onDismissRequest = { if (expanded) onDismissRequest() },
            ) { sameWindow ->
                DsFluidPopupWindowBody(
                    trigger = fluid,
                    expanded = expanded,
                    placement = fluidPlacement.value,
                    space = space,
                    radius = openRadius,
                    onDismissRequest = { if (expanded) onDismissRequest() },
                    onClosed = onClosed,
                    sameWindow = sameWindow,
                ) { Box(Modifier.padding(shadowInset)) { popupContent() } }
            }
        } else {
            Popup(
                popupPositionProvider = provider,
                onDismissRequest = { if (expanded) onDismissRequest() },
                properties = PopupProperties(focusable = true)
            ) {
                DsClearMaterialBackdrop {
                    DsPopupMotionBox(
                        state = motionState,
                        expanded = expanded,
                        shadowInset = shadowInset,
                        openRadius = openRadius,
                        content = popupContent,
                    )
                }
            }
        }
    }
}
