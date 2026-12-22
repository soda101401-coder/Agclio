package ai.antigem.ui.designsystem

import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.ThemeManager
import ai.antigem.theme.PopupMotionStyle
import ai.antigem.theme.dsCollapseRebound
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
    val jelly = !reduced && motionStyle == PopupMotionStyle.JELLY
    val closedScale = AppMotion.Transitions.popoverClosedScale(motionStyle)
    var mounted by remember { mutableStateOf(false) }
    var positionReady by remember { mutableStateOf(false) }
    val origin = remember { mutableStateOf<TransformOrigin?>(null) }
    val containerBounds = remember { mutableStateOf<PopupContainerBounds?>(null) }
    val scaleXAnim = remember { Animatable(closedScale) }
    val scaleYAnim = remember { Animatable(closedScale) }
    val alphaAnim = remember { Animatable(0f) }

    LaunchedEffect(expanded) {
        if (expanded && !mounted) {
            positionReady = false
            origin.value = null
            containerBounds.value = null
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
            } else if (jelly && containerBounds.value != null) {
                scaleXAnim.snapTo(1f)
                alphaAnim.snapTo(1f)
                scaleYAnim.animateTo(1f, AppMotion.Transitions.popoverScaleY(true, motionStyle))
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
            } else if (jelly && containerBounds.value != null) {
                scaleYAnim.animateTo(closedScale, AppMotion.Transitions.popoverScaleY(false, motionStyle))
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
    val shadowInset = DS_POPOVER_SHADOW_INSET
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
                containerBounds.value = popupContainerBounds(anchorBounds, offset, popupContentSize, activeEdge)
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
                val usePill = actions.size <= maxPillActions
                val openRadius = if (usePill) 24.dp else AgclioDesign.radii.cardGroup
                val jellyProgress = {
                    val denom = (1f - closedScale).coerceAtLeast(0.01f)
                    ((scaleYAnim.value - closedScale) / denom).coerceAtLeast(0f)
                }
                Box(
                    modifier = if (jelly && containerBounds.value != null) {
                        Modifier
                            .padding(shadowInset)
                            .dsJellyContainerClip(
                                boundsProvider = { containerBounds.value },
                                progressProvider = jellyProgress,
                                openRadius = openRadius,
                                visible = { origin.value != null },
                                settledProvider = { expanded && !scaleYAnim.isRunning },
                            )
                    } else {
                        Modifier
                            .graphicsLayer {
                                val pivot = origin.value
                                if (pivot != null) transformOrigin = pivot
                                scaleX = scaleXAnim.value
                                scaleY = scaleYAnim.value
                                alpha = if (pivot == null) 0f else alphaAnim.value
                            }
                            .padding(shadowInset)
                    }
                ) {
                    val surfaceShape = if (usePill) CircleShape else RoundedCornerShape(AgclioDesign.radii.cardGroup)
                    DsSolidFloatingSurface(
                        shape = surfaceShape,
                        modifier = if (jelly && containerBounds.value != null) {
                            Modifier.dsJellyContentFadeThrough(
                                boundsProvider = { containerBounds.value },
                                progressProvider = jellyProgress,
                                closingProvider = { !expanded },
                            )
                        } else Modifier,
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
            }
        }
    }
}
