package ai.antigem.ui.designsystem

import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.LocalReducedMotion
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.VectorConverter
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInParent
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import kotlin.math.abs

@Composable
fun <T> DsSegmentedSelector(
    options: List<Pair<T, String>>,
    selected: T,
    accent: Color,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    equalWidth: Boolean = true
) {
    val values = options.map { it.first }
    val bounds = remember(values) { mutableStateMapOf<T, Rect>() }
    val select by rememberUpdatedState(onSelect)
    val reducedMotion = LocalReducedMotion.current
    val indicator = remember(values) { Animatable(Offset.Zero, Offset.VectorConverter) }
    var dragging by remember(values) { mutableStateOf(false) }
    var dragX by remember(values) { mutableFloatStateOf(Float.NaN) }
    val target = bounds[selected]
    LaunchedEffect(target, dragging, reducedMotion) {
        if (dragging) return@LaunchedEffect
        if (target == null) {
            dragX = Float.NaN
            indicator.snapTo(Offset.Zero)
            return@LaunchedEffect
        }
        if (!dragX.isNaN()) {
            indicator.snapTo(segmentIndicatorAt(dragX, bounds.values))
            dragX = Float.NaN
        }
        val position = Offset(target.left, target.width)
        if (reducedMotion || indicator.value.y == 0f) indicator.snapTo(position)
        else indicator.animateTo(position, AppMotion.Springs.snappy())
    }

    val spacing = AntiGemDesign.spacing
    val radii = AntiGemDesign.radii
    val subtleBg = AntiGemDesign.alpha.subtleBg
    val touchTarget = AntiGemDesign.sizes.touchTarget
    val onAccent = if (accent.luminance() > 0.179f) Color.Black else Color.White
    Row(
        modifier
            .then(if (equalWidth) Modifier.fillMaxWidth() else Modifier)
            .clip(RoundedCornerShape(radii.md))
            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = subtleBg))
            .selectableGroup()
            .pointerInput(values) {
                detectHorizontalDragGestures(
                    onDragStart = {
                        dragging = true
                        dragX = it.x
                    },
                    onDragEnd = {
                        bounds.minByOrNull { (_, rect) -> abs(rect.center.x - dragX) }
                            ?.let { select(it.key) }
                        dragging = false
                    },
                    onDragCancel = { dragging = false }
                ) { change, _ ->
                    change.consume()
                    dragX = change.position.x
                }
            }
            .drawBehind {
                val position = if (dragX.isNaN()) indicator.value else segmentIndicatorAt(dragX, bounds.values)
                if (position.y > 0f) {
                    val inset = spacing.xs.toPx()
                    drawRoundRect(
                        color = accent,
                        topLeft = Offset(position.x, inset),
                        size = Size(position.y, size.height - inset * 2),
                        cornerRadius = CornerRadius(radii.sm.toPx())
                    )
                }
            }
            .padding(spacing.xs),
        horizontalArrangement = Arrangement.spacedBy(spacing.xs)
    ) {
        options.forEach { (value, label) ->
            key(value) {
                val isSelected = value == selected
                val isUnderIndicator by remember(value, indicator, bounds) {
                    derivedStateOf {
                        val center = bounds[value]?.center?.x ?: return@derivedStateOf false
                        val position = if (dragX.isNaN()) indicator.value else segmentIndicatorAt(dragX, bounds.values)
                        position.y > 0f && center >= position.x && center <= position.x + position.y
                    }
                }
                Box(
                    (if (equalWidth) Modifier.weight(1f) else Modifier)
                        .onGloballyPositioned { bounds[value] = it.boundsInParent() }
                        .clip(RoundedCornerShape(radii.sm))
                        .selectable(selected = isSelected, role = Role.Tab, onClick = { select(value) })
                        .heightIn(min = touchTarget)
                        .padding(horizontal = spacing.sm, vertical = spacing.sm),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        label,
                        style = MaterialTheme.typography.labelMedium,
                        color = if (isUnderIndicator) onAccent else MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

/** The indicator interpolates between the measured edges of neighboring options. */
internal fun segmentIndicatorAt(x: Float, bounds: Collection<Rect>): Offset {
    var left: Rect? = null
    var right: Rect? = null
    for (rect in bounds) {
        val center = rect.center.x
        if (center <= x) {
            if (left == null || center > left.center.x) left = rect
        } else if (right == null || center < right.center.x) {
            right = rect
        }
    }
    if (left == null || right == null) {
        val edge = left ?: right ?: return Offset.Zero
        return Offset(edge.left, edge.width)
    }
    val fraction = (x - left.center.x) / (right.center.x - left.center.x)
    return Offset(
        left.left + (right.left - left.left) * fraction,
        left.width + (right.width - left.width) * fraction
    )
}
