package com.agclio.ui.designsystem

import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppMotion
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.node.GlobalPositionAwareModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.platform.InspectorInfo
import kotlin.math.roundToInt
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.window.Popup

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
    val fill = dsPressHighlightFill()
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

/** Report the actual trigger's bounds, in the coordinate space used by Popup, deduplicated by IntRect. */
fun Modifier.dsReportButtonAnchor(onBounds: ((IntRect) -> Unit)?): Modifier =
    if (onBounds == null) this else this then DsReportButtonAnchorElement(onBounds)

private class DsReportButtonAnchorElement(
    val onBounds: (IntRect) -> Unit,
) : ModifierNodeElement<DsReportButtonAnchorNode>() {
    override fun create(): DsReportButtonAnchorNode = DsReportButtonAnchorNode(onBounds)

    override fun update(node: DsReportButtonAnchorNode) {
        node.onBounds = onBounds
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "dsReportButtonAnchor"
    }

    override fun equals(other: Any?): Boolean =
        this === other || (other is DsReportButtonAnchorElement && onBounds === other.onBounds)

    override fun hashCode(): Int = onBounds.hashCode()
}

private class DsReportButtonAnchorNode(
    var onBounds: (IntRect) -> Unit,
) : GlobalPositionAwareModifierNode, Modifier.Node() {
    private var lastReported: IntRect? = null

    override fun onGloballyPositioned(coordinates: LayoutCoordinates) {
        if (!coordinates.isAttached) return
        val position = coordinates.positionInWindow()
        val left = position.x.roundToInt()
        val top = position.y.roundToInt()
        val rect = IntRect(left, top, left + coordinates.size.width, top + coordinates.size.height)
        if (rect != lastReported) {
            lastReported = rect
            onBounds(rect)
        }
    }

    override fun onDetach() {
        lastReported = null
    }
}
