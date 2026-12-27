package ai.antigem.ui.designsystem

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import kotlin.math.max
import kotlin.math.min

internal data class SearchMorphTargets(val field: Rect, val action: Rect)

/** Actual physical field/action layout, including RTL and the callers' existing padding. */
internal fun searchMorphTargets(
    width: Float, height: Float, left: Float, right: Float, top: Float, bottom: Float,
    fieldHeight: Float, actionSize: Float, gap: Float, actionOnEnd: Boolean, rtl: Boolean,
): SearchMorphTargets {
    val actionAtRight = actionOnEnd != rtl
    val available = (width - left - right).coerceAtLeast(1f)
    val slot = min(actionSize, available)
    val fieldWidth = (available - slot - gap).coerceAtLeast(1f)
    val cy = (top + height - bottom) / 2f
    val fieldX = if (actionAtRight) left else width - right - fieldWidth
    val actionX = if (actionAtRight) width - right - slot else left
    return SearchMorphTargets(
        Rect(fieldX, cy - fieldHeight / 2f, fieldX + fieldWidth, cy + fieldHeight / 2f),
        Rect(actionX, cy - slot / 2f, actionX + slot, cy + slot / 2f),
    )
}

internal data class SearchMorphFrame(
    val shell: Rect, val glyph: Offset, val bodyAlpha: Float,
    val collapsedAlpha: Float, val actionAlpha: Float, val shellAlpha: Float,
)

internal fun searchMorphFrame(
    progress: Float,
    source: Rect?,
    field: Rect,
    glyphInset: Float,
    rtl: Boolean,
): SearchMorphFrame {
    // Keep spatial overshoot. Only optical channels clamp to their valid alpha range.
    val p = progress.takeIf { it.isFinite() } ?: 0f
    val diameter = min(field.width, field.height)
    val origin = source ?: Rect(
        field.center.x - diameter / 2f, field.center.y - diameter / 2f,
        field.center.x + diameter / 2f, field.center.y + diameter / 2f,
    )
    fun lerp(a: Float, b: Float) = a + (b - a) * p
    val center = Offset(lerp(origin.center.x, field.center.x), lerp(origin.center.y, field.center.y))
    val w = max(1f, lerp(origin.width, field.width))
    val h = max(1f, lerp(origin.height, field.height))
    val shell = Rect(center.x - w / 2f, center.y - h / 2f, center.x + w / 2f, center.y + h / 2f)
    val inset = min(glyphInset, field.width / 2f)
    val fieldGlyphX = if (rtl) field.right - inset else field.left + inset
    val glyph = Offset(lerp(origin.center.x, fieldGlyphX), lerp(origin.center.y, field.center.y))
    return SearchMorphFrame(
        shell = shell,
        glyph = glyph,
        bodyAlpha = searchMorphSmooth(.26f, .82f, p),
        collapsedAlpha = searchMorphCollapsedAlpha(p),
        actionAlpha = searchMorphSmooth(.24f, .84f, p),
        shellAlpha = if (source == null) searchMorphSmooth(0f, .22f, p) else 1f,
    )
}

internal fun searchMorphCollapsedAlpha(progress: Float) = 1f - searchMorphSmooth(.03f, .46f, progress)

private fun searchMorphSmooth(start: Float, end: Float, value: Float): Float {
    val x = ((value - start) / (end - start)).coerceIn(0f, 1f)
    return x * x * (3f - 2f * x)
}

/** The editable value is never changed by the closing visual snapshot. */
internal fun searchMorphDisplayValue(current: String, lastEditable: String, enabled: Boolean): String =
    if (enabled) current else lastEditable

/** The content is measured at the final natural size, then translated with the leading shell edge. */
internal fun searchMorphBodyBounds(shell: Rect, field: Rect, rtl: Boolean): Rect {
    val x = if (rtl) shell.right - field.width else shell.left
    val y = shell.center.y - field.height / 2f
    return Rect(x, y, x + field.width, y + field.height)
}

/** The closing/return action separates from the moving field edge rather than appearing remotely. */
internal fun searchMorphActionBounds(shell: Rect, target: Rect, phase: Float, gap: Float, onRight: Boolean): Rect {
    val sign = if (onRight) 1f else -1f
    val edge = if (onRight) shell.right else shell.left
    val separation = (target.width / 2f + gap) * phase.coerceIn(0f, 1f)
    return target.translate(Offset(edge + sign * separation - target.center.x, 0f))
}
