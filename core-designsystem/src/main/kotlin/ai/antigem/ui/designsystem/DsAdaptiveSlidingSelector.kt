package ai.antigem.ui.designsystem

import ai.antigem.theme.AgclioDesign
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import kotlin.math.roundToInt
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Two-way reader switches share the existing reader width cap, never the inline code style. */
@Composable
fun <T> DsTopBarSelector(
    options: List<DsSegmentOption<T>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
) {
    DsAdaptiveSlidingSelector(
        options = options,
        selected = selected,
        onSelect = onSelect,
        modifier = modifier.widthIn(max = AgclioDesign.sizes.topBarSelectorMaxWidth),
        size = DsSlidingSelectorSize.Compact,
        floatingTrack = true
    )
}

/** Fit the same text, padding and spacing that the selector actually renders.
 * Long labels retain their natural width and scroll instead of being truncated.
 */
@Composable
fun <T> DsAdaptiveSlidingSelector(
    options: List<DsSegmentOption<T>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    style: DsSlidingSelectorStyle = DsSlidingSelectorStyle.HighContrast,
    size: DsSlidingSelectorSize = DsSlidingSelectorSize.Standard,
    enabled: Boolean = true,
    textStyle: TextStyle = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
    floatingTrack: Boolean = false,
    itemExtraWidth: Dp = 0.dp,
    itemContent: (@Composable (option: DsSegmentOption<T>, isHighlighted: Boolean, contentColor: Color) -> Unit)? = null
) {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val spacing = AgclioDesign.spacing
    val equalPadding = spacing.sm
    val naturalPadding = spacing.md
    val measureStyle = textStyle.copy(fontWeight = FontWeight.SemiBold)
    val longest = options.maxOfOrNull { option ->
        measurer.measure(option.label, style = measureStyle, maxLines = 1, softWrap = false).size.width
    } ?: 0
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val equalWidth = dsEqualSegmentsWidth(
            count = options.size,
            longestLabel = with(density) { longest.toDp() } + itemExtraWidth,
            horizontalPadding = equalPadding,
            inset = size.inset,
            itemSpacing = spacing.xxs
        ) <= maxWidth
        val overflow = if (equalWidth) null else rememberScrollState()
        DsSlidingSelector(
            options = options,
            selected = selected,
            onSelect = onSelect,
            modifier = if (overflow == null) Modifier.fillMaxWidth() else Modifier.horizontalScroll(overflow),
            style = if (floatingTrack) DsSlidingSelectorStyle.Soft else style,
            enabled = enabled,
            equalWidth = equalWidth,
            size = size,
            itemSpacing = spacing.xxs,
            itemContentPadding = PaddingValues(horizontal = if (equalWidth) equalPadding else naturalPadding, vertical = size.verticalPadding),
            textStyle = textStyle,
            minTouchHeight = if (floatingTrack) AgclioDesign.sizes.touchTarget else 0.dp,
            floatingTrack = floatingTrack,
            dragToSelect = equalWidth,
            overflowScroll = overflow,
            itemContent = itemContent
        )
    }
}

internal fun dsEqualSegmentsWidth(count: Int, longestLabel: Dp, horizontalPadding: Dp, inset: Dp, itemSpacing: Dp): Dp =
    (longestLabel + horizontalPadding * 2) * count + inset * 2 + itemSpacing * (count - 1).coerceAtLeast(0)

// Bounds are relative to the row inside its symmetric track inset.
// Reveal only the horizontal tab. Bringing the whole row into view would also scroll the page.
internal fun dsRevealSegment(
    bounds: Rect, scroll: Int, viewport: Int, limit: Int, inset: Int, rtl: Boolean
): Int {
    if (viewport <= 0 || limit == Int.MAX_VALUE || limit <= 0) return scroll
    val start = if (rtl) viewport + limit - bounds.right.roundToInt() - 2 * inset else bounds.left.roundToInt()
    val end = start + bounds.width.roundToInt() + 2 * inset
    return when {
        start < scroll || end - start > viewport -> start
        end > scroll + viewport -> end - viewport
        else -> scroll
    }.coerceIn(0, limit)
}
