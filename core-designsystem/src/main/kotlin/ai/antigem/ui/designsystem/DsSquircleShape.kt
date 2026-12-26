package ai.antigem.ui.designsystem

import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.tan

/**
 * Agclio’s iOS-style smooth-corner (squircle) [CornerBasedShape].
 *
 * Extends [CornerBasedShape] so Backdrop/Liquid Glass `lens()` SDF shaders and Compose
 * shape utilities recognize it natively alongside [androidx.compose.foundation.shape.RoundedCornerShape].
 *
 * Uses cubic transitions around circular arcs to ease the change from a straight edge into
 * the corner. It serves the same visual role as Flutter’s rounded superellipse in `prism_ui`;
 * it is not a point-for-point port of the Flutter engine.
 *
 * Fast-paths zero-radius rectangles to [Outline.Rectangle] and full pills/capsules
 * (`r >= minSide / 2`) to [Outline.Rounded] so circular buttons and pills remain exact.
 */
class DsSquircleShape(
    topStart: CornerSize,
    topEnd: CornerSize,
    bottomEnd: CornerSize,
    bottomStart: CornerSize,
    val cornerSmoothing: Float = DEFAULT_CORNER_SMOOTHING,
) : CornerBasedShape(
    topStart = topStart,
    topEnd = topEnd,
    bottomEnd = bottomEnd,
    bottomStart = bottomStart,
) {

    constructor(
        topStart: Dp,
        topEnd: Dp,
        bottomEnd: Dp,
        bottomStart: Dp,
        cornerSmoothing: Float = DEFAULT_CORNER_SMOOTHING,
    ) : this(
        topStart = CornerSize(topStart),
        topEnd = CornerSize(topEnd),
        bottomEnd = CornerSize(bottomEnd),
        bottomStart = CornerSize(bottomStart),
        cornerSmoothing = cornerSmoothing,
    )

    constructor(
        radius: Dp,
        cornerSmoothing: Float = DEFAULT_CORNER_SMOOTHING,
    ) : this(
        topStart = CornerSize(radius),
        topEnd = CornerSize(radius),
        bottomEnd = CornerSize(radius),
        bottomStart = CornerSize(radius),
        cornerSmoothing = cornerSmoothing,
    )

    override fun createOutline(
        size: Size,
        topStart: Float,
        topEnd: Float,
        bottomEnd: Float,
        bottomStart: Float,
        layoutDirection: LayoutDirection,
    ): Outline = dsContinuousCornerOutline(
        size = size,
        layoutDirection = layoutDirection,
        topStart = topStart,
        topEnd = topEnd,
        bottomEnd = bottomEnd,
        bottomStart = bottomStart,
        cornerSmoothing = cornerSmoothing,
    )

    override fun copy(
        topStart: CornerSize,
        topEnd: CornerSize,
        bottomEnd: CornerSize,
        bottomStart: CornerSize,
    ): DsSquircleShape = DsSquircleShape(
        topStart = topStart,
        topEnd = topEnd,
        bottomEnd = bottomEnd,
        bottomStart = bottomStart,
        cornerSmoothing = cornerSmoothing,
    )

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DsSquircleShape) return false
        return topStart == other.topStart &&
            topEnd == other.topEnd &&
            bottomEnd == other.bottomEnd &&
            bottomStart == other.bottomStart &&
            cornerSmoothing == other.cornerSmoothing
    }

    override fun hashCode(): Int {
        var result = topStart.hashCode()
        result = 31 * result + topEnd.hashCode()
        result = 31 * result + bottomEnd.hashCode()
        result = 31 * result + bottomStart.hashCode()
        result = 31 * result + cornerSmoothing.hashCode()
        return result
    }

    override fun toString(): String =
        "DsSquircleShape(topStart=$topStart, topEnd=$topEnd, bottomEnd=$bottomEnd, bottomStart=$bottomStart, cornerSmoothing=$cornerSmoothing)"

    companion object {
        const val DEFAULT_CORNER_SMOOTHING: Float = 0.6f
    }
}

/** Shared outline for both token-backed primitives and per-frame, pixel-space sheet corners. */
internal fun dsContinuousCornerOutline(
    size: Size,
    layoutDirection: LayoutDirection,
    topStart: Float,
    topEnd: Float,
    bottomEnd: Float,
    bottomStart: Float,
    cornerSmoothing: Float = DsSquircleShape.DEFAULT_CORNER_SMOOTHING,
): Outline {
    if (size.width <= 0f || size.height <= 0f) {
        return Outline.Rectangle(Rect(0f, 0f, size.width.coerceAtLeast(0f), size.height.coerceAtLeast(0f)))
    }
    val rtl = layoutDirection == LayoutDirection.Rtl
    val tl = (if (rtl) topEnd else topStart).coerceAtLeast(0f)
    val tr = (if (rtl) topStart else topEnd).coerceAtLeast(0f)
    val br = (if (rtl) bottomStart else bottomEnd).coerceAtLeast(0f)
    val bl = (if (rtl) bottomEnd else bottomStart).coerceAtLeast(0f)

    if (tl == 0f && tr == 0f && br == 0f && bl == 0f) {
        return Outline.Rectangle(Rect(0f, 0f, size.width, size.height))
    }

    val halfMin = min(size.width, size.height) * 0.5f
    val smoothing = cornerSmoothing.coerceIn(0f, 1f)
    if (smoothing <= 0.001f || (tl >= halfMin && tr >= halfMin && br >= halfMin && bl >= halfMin)) {
        return Outline.Rounded(
            RoundRect(
                left = 0f,
                top = 0f,
                right = size.width,
                bottom = size.height,
                topLeftCornerRadius = CornerRadius(tl.coerceAtMost(halfMin)),
                topRightCornerRadius = CornerRadius(tr.coerceAtMost(halfMin)),
                bottomRightCornerRadius = CornerRadius(br.coerceAtMost(halfMin)),
                bottomLeftCornerRadius = CornerRadius(bl.coerceAtMost(halfMin)),
            ),
        )
    }

    val path = buildSquirclePath(size.width, size.height, tl, tr, br, bl, smoothing)
    return Outline.Generic(path)
}

private data class SmoothCornerParams(
    val p: Float,
    val p1: Float,
    val q: Float,
    val arcDx: Float,
    val arcDy: Float,
    val circularRadius: Float,
    val thetaDeg: Float,
    val arcAngleDeg: Float,
)

/**
 * Computes a smooth-corner transition for a single corner of radius [radius].
 *
 * The middle circular arc spans `[theta, 90° - theta]` around the corner's circle center
 * (total sweep `beta = 90° - 2 * theta`). Its endpoints sit at distance `(arcDx, arcDy)` from
 * the corner vertex, and the tangent line at each arc endpoint intersects the straight edge at
 * exact distance `q = r * (1 - tan(theta / 2))` from the corner vertex. Placing the cubic
 * Bezier's second control point at `q` on the straight edge guarantees exact C1 tangency to
 * the arc with zero seam gap, while placing the first control point at `p1` along the same
 * straight edge gives zero-curvature entry from the flat edge and strict monotonicity.
 */
private fun computeSmoothCorner(radius: Float, maxExtent: Float, smoothing: Float): SmoothCornerParams {
    val r = radius.coerceIn(0f, maxExtent)
    if (r <= 0.001f) {
        return SmoothCornerParams(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f)
    }
    val p = min(maxExtent, (1f + smoothing) * r)
    val effectiveSmoothing = ((p / r) - 1f).coerceIn(0f, 1f)
    val thetaDeg = 45f * effectiveSmoothing
    val arcAngleDeg = 90f - 2f * thetaDeg
    val thetaRad = thetaDeg.toDouble() * PI / 180.0

    val arcDx = (r * (1.0 - sin(thetaRad))).toFloat()
    val arcDy = (r * (1.0 - cos(thetaRad))).toFloat()
    val q = (r * (1.0 - tan(thetaRad * 0.5))).toFloat()
    val p1 = p - (p - q) * (2f / 3f)
    return SmoothCornerParams(
        p = p,
        p1 = p1,
        q = q,
        arcDx = arcDx,
        arcDy = arcDy,
        circularRadius = r,
        thetaDeg = thetaDeg,
        arcAngleDeg = arcAngleDeg,
    )
}

private fun buildSquirclePath(
    w: Float,
    h: Float,
    tlRaw: Float,
    trRaw: Float,
    brRaw: Float,
    blRaw: Float,
    smoothing: Float,
): Path {
    // If an adjoining corner is square, this corner can use the rest of that edge.
    // First/last grouped rows can then match the same outer contour as a whole
    // grouped card without rounding or gapping the shared edge between rows.
    fun extent(horizontalNeighbor: Float, verticalNeighbor: Float): Float = min(
        if (horizontalNeighbor > 0f) w * 0.5f else w,
        if (verticalNeighbor > 0f) h * 0.5f else h,
    )
    val tl = computeSmoothCorner(tlRaw, extent(trRaw, blRaw), smoothing)
    val tr = computeSmoothCorner(trRaw, extent(tlRaw, brRaw), smoothing)
    val br = computeSmoothCorner(brRaw, extent(blRaw, trRaw), smoothing)
    val bl = computeSmoothCorner(blRaw, extent(brRaw, tlRaw), smoothing)

    return Path().apply {
        // Start on top edge after top-left corner
        moveTo(tl.p, 0f)

        // Top edge -> Top-right corner
        lineTo(w - tr.p, 0f)
        if (tr.circularRadius > 0f) {
            if (tr.thetaDeg > 0.001f) {
                cubicTo(
                    w - tr.p1, 0f,
                    w - tr.q, 0f,
                    w - tr.arcDx, tr.arcDy,
                )
            }
            if (tr.arcAngleDeg > 0.001f) {
                arcTo(
                    rect = Rect(w - 2f * tr.circularRadius, 0f, w, 2f * tr.circularRadius),
                    startAngleDegrees = -90f + tr.thetaDeg,
                    sweepAngleDegrees = tr.arcAngleDeg,
                    forceMoveTo = false,
                )
            }
            if (tr.thetaDeg > 0.001f) {
                cubicTo(
                    w, tr.q,
                    w, tr.p1,
                    w, tr.p,
                )
            }
        }

        // Right edge -> Bottom-right corner
        lineTo(w, h - br.p)
        if (br.circularRadius > 0f) {
            if (br.thetaDeg > 0.001f) {
                cubicTo(
                    w, h - br.p1,
                    w, h - br.q,
                    w - br.arcDy, h - br.arcDx,
                )
            }
            if (br.arcAngleDeg > 0.001f) {
                arcTo(
                    rect = Rect(w - 2f * br.circularRadius, h - 2f * br.circularRadius, w, h),
                    startAngleDegrees = br.thetaDeg,
                    sweepAngleDegrees = br.arcAngleDeg,
                    forceMoveTo = false,
                )
            }
            if (br.thetaDeg > 0.001f) {
                cubicTo(
                    w - br.q, h,
                    w - br.p1, h,
                    w - br.p, h,
                )
            }
        }

        // Bottom edge -> Bottom-left corner
        lineTo(bl.p, h)
        if (bl.circularRadius > 0f) {
            if (bl.thetaDeg > 0.001f) {
                cubicTo(
                    bl.p1, h,
                    bl.q, h,
                    bl.arcDx, h - bl.arcDy,
                )
            }
            if (bl.arcAngleDeg > 0.001f) {
                arcTo(
                    rect = Rect(0f, h - 2f * bl.circularRadius, 2f * bl.circularRadius, h),
                    startAngleDegrees = 90f + bl.thetaDeg,
                    sweepAngleDegrees = bl.arcAngleDeg,
                    forceMoveTo = false,
                )
            }
            if (bl.thetaDeg > 0.001f) {
                cubicTo(
                    0f, h - bl.q,
                    0f, h - bl.p1,
                    0f, h - bl.p,
                )
            }
        }

        // Left edge -> Top-left corner
        lineTo(0f, tl.p)
        if (tl.circularRadius > 0f) {
            if (tl.thetaDeg > 0.001f) {
                cubicTo(
                    0f, tl.p1,
                    0f, tl.q,
                    tl.arcDy, tl.arcDx,
                )
            }
            if (tl.arcAngleDeg > 0.001f) {
                arcTo(
                    rect = Rect(0f, 0f, 2f * tl.circularRadius, 2f * tl.circularRadius),
                    startAngleDegrees = 180f + tl.thetaDeg,
                    sweepAngleDegrees = tl.arcAngleDeg,
                    forceMoveTo = false,
                )
            }
            if (tl.thetaDeg > 0.001f) {
                cubicTo(
                    tl.q, 0f,
                    tl.p1, 0f,
                    tl.p, 0f,
                )
            }
        }

        close()
    }
}
