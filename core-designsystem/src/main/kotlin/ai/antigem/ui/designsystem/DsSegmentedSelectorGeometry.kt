package ai.antigem.ui.designsystem

import ai.antigem.theme.SlidingSelectorColorStyle
import ai.antigem.theme.ThemeManager
import ai.antigem.theme.ThemeTokens
import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Immutable
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.abs

@Immutable
data class DsSegmentOption<T>(
    val value: T,
    val label: String,
    val enabled: Boolean = true,
    val contentDescription: String? = null
)

/** Visual size presets; minimums grow with text and custom item content. */
enum class DsSlidingSelectorSize(val indicatorMinHeight: Dp, val inset: Dp, val verticalPadding: Dp) {
    Slim(28.dp, 3.dp, 2.dp),
    Compact(32.dp, 3.dp, 4.dp),
    Standard(38.dp, 3.dp, 5.dp)
}

enum class DsSlidingSelectorStyle {
    /** Standard subtle track with a neutral indicator pill. */
    Surface,
    /** Neutral indicator for adaptive and floating tracks. */
    HighContrast,
    /** Borderless transparent track with soft neutral selected pill. */
    Soft
}

/** Resolves the resting indicator pill fill for the active selector color style. */
internal fun dsSegmentIndicatorColor(
    style: DsSlidingSelectorStyle,
    dark: Boolean,
    colorStyle: SlidingSelectorColorStyle = ThemeManager.slidingSelectorColorStyle,
    primary: Color = Color.Unspecified,
): Color = when (colorStyle) {
    SlidingSelectorColorStyle.ACCENT_FILL -> if (primary != Color.Unspecified) {
        primary
    } else if (dark) {
        Color(0xFF414141)
    } else {
        Color(0xFF18181B)
    }
    SlidingSelectorColorStyle.NEUTRAL,
    SlidingSelectorColorStyle.ACCENT_TINT -> when {
        dark -> Color(0xFF414141)
        style == DsSlidingSelectorStyle.Soft -> Color(0xFFEAECEF)
        else -> Color.White
    }
}

/** Ensures accent-tinted selector labels preserve hue while meeting readable contrast on the pill. */
internal fun dsSegmentAccentTextColor(
    accent: Color,
    pillFill: Color,
    dark: Boolean,
    minimum: Float = 4.5f,
): Color {
    if (pillFill.alpha < 1f || ThemeTokens.contrast(pillFill, accent) >= minimum) return accent
    val target = if (dark) Color.White else Color(0xFF111114)
    for (step in 1..12) {
        val candidate = lerp(accent, target, step / 12f)
        if (ThemeTokens.contrast(pillFill, candidate) >= minimum) return candidate
    }
    return target
}

/** Resolves the active segment label color for the configured selector color style. */
internal fun dsSegmentSelectedContentColor(
    colorStyle: SlidingSelectorColorStyle,
    scheme: ColorScheme,
    indicatorColor: Color,
    dark: Boolean,
): Color = when (colorStyle) {
    SlidingSelectorColorStyle.NEUTRAL -> scheme.onSurface
    SlidingSelectorColorStyle.ACCENT_TINT -> dsSegmentAccentTextColor(scheme.primary, indicatorColor, dark)
    SlidingSelectorColorStyle.ACCENT_FILL -> scheme.onPrimary
}

/** Geometry for the moving indicator, allowing horizontal overhang margin for rubber-band reach. */
internal fun slidingIndicatorRect(
    width: Float, height: Float, position: Offset,
    start: Float, end: Float, top: Float, bottom: Float,
    stretch: Float, compress: Float,
    overhangMarginX: Float = 0f,
): Rect? {
    if (position.y <= 0f) return null
    val minLeft = start - overhangMarginX
    val maxRight = (width - end + overhangMarginX).coerceAtLeast(minLeft)
    val left = (start + position.x - stretch).coerceIn(minLeft, maxRight)
    val right = (start + position.x + position.y + stretch).coerceIn(left, maxRight)
    val drawTop = top + compress
    val drawHeight = (height - top - bottom - compress * 2f).coerceAtLeast(0f)
    if (right <= left || drawHeight <= 0f) return null
    return Rect(left, drawTop, right, drawTop + drawHeight)
}

/** The indicator interpolates between neighboring options and allows damped rubber-band reach past ends. */
internal fun segmentIndicatorAt(x: Float, bounds: Collection<Rect>, maxOverdragPx: Float = 0f): Offset {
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
        if (maxOverdragPx <= 0f) return Offset(edge.left, edge.width)
        val rawOvershoot = x - edge.center.x
        // Smooth asymptotic rubber-band damping capped at maxOverdragPx
        val damped = (rawOvershoot * 0.45f).coerceIn(-maxOverdragPx, maxOverdragPx)
        return Offset(edge.left + damped, edge.width)
    }
    val span = right.center.x - left.center.x
    if (span <= 0f) return Offset(left.left, left.width)
    val fraction = ((x - left.center.x) / span).coerceIn(0f, 1f)
    return Offset(
        left.left + (right.left - left.left) * fraction,
        left.width + (right.width - left.width) * fraction
    )
}

/** Resolves the nearest enabled option center to [x], ignoring disabled or unmeasured options. */
internal fun <T> nearestEnabledSegment(
    x: Float,
    options: List<DsSegmentOption<T>>,
    bounds: Map<T, Rect>
): T? {
    var bestValue: T? = null
    var bestDistance = Float.POSITIVE_INFINITY
    for (option in options) {
        if (!option.enabled) continue
        val rect = bounds[option.value] ?: continue
        val distance = abs(rect.center.x - x)
        if (distance < bestDistance) {
            bestDistance = distance
            bestValue = option.value
        }
    }
    return bestValue
}

/**
 * Computes the horizontal offset from the selected pill's center to the touch-down point when the
 * user grabs the pill directly so off-center grabs glide smoothly without snapping to the finger.
 */
internal fun dsSegmentedGrabOffsetX(
    downX: Float,
    pillCenterX: Float,
    pressedIndicator: Boolean,
): Float = if (pressedIndicator) downX - pillCenterX else 0f

/** Applies [grabOffsetX] to convert a pointer X coordinate into track-local pill center X. */
internal fun dsSegmentedGrabDragX(
    pointerX: Float,
    startInsetPx: Float,
    grabOffsetX: Float,
): Float = pointerX - startInsetPx - grabOffsetX

/** Projects release position forward by 85ms of horizontal velocity so quick flicks land naturally. */
internal fun dsSegmentedFlingProjectedX(
    dragX: Float,
    velocityX: Float,
): Float = dragX + velocityX.coerceIn(-2400f, 2400f) * 0.085f

/** Resolves a tap at [x]: prefers an enabled option directly hit, falling back to nearest enabled. */
internal fun <T> segmentAtPoint(
    x: Float,
    options: List<DsSegmentOption<T>>,
    bounds: Map<T, Rect>
): T? {
    for (option in options) {
        val rect = bounds[option.value] ?: continue
        if (x >= rect.left && x <= rect.right) {
            return if (option.enabled) option.value else null
        }
    }
    return nearestEnabledSegment(x, options, bounds)
}
