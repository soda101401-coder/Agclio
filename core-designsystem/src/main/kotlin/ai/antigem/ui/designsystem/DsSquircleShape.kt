package ai.antigem.ui.designsystem

import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.tan

/**
 * Apple / `prism_ui` G2 continuous-curvature superellipse (squircle) [Shape].
 *
 * Uses the standard Figma / iOS `UIBezierPath` continuous corner smoothing geometry
 * (`cornerSmoothing = 0.6f`), eliminating the curvature discontinuity ("pinch") where
 * straight edges meet circular quarter-arcs on larger cards, sheets, popovers, and
 * floating composers.
 *
 * Fast-paths zero-radius rectangles to [Outline.Rectangle] and full pills/capsules
 * (`r >= minSide / 2`) to [Outline.Rounded] so circular buttons and pills remain exact.
 */
data class DsSquircleShape(
    val topStart: Dp,
    val topEnd: Dp,
    val bottomEnd: Dp,
    val bottomStart: Dp,
    val cornerSmoothing: Float = DEFAULT_CORNER_SMOOTHING,
) : Shape {

    constructor(
        radius: Dp,
        cornerSmoothing: Float = DEFAULT_CORNER_SMOOTHING,
    ) : this(
        topStart = radius,
        topEnd = radius,
        bottomEnd = radius,
        bottomStart = radius,
        cornerSmoothing = cornerSmoothing,
    )

    override fun createOutline(
        size: Size,
        layoutDirection: LayoutDirection,
        density: Density,
    ): Outline {
        if (size.width <= 0f || size.height <= 0f) {
            return Outline.Rectangle(Rect(0f, 0f, size.width.coerceAtLeast(0f), size.height.coerceAtLeast(0f)))
        }
        val rtl = layoutDirection == LayoutDirection.Rtl
        val tl = with(density) { (if (rtl) topEnd else topStart).toPx().coerceAtLeast(0f) }
        val tr = with(density) { (if (rtl) topStart else topEnd).toPx().coerceAtLeast(0f) }
        val br = with(density) { (if (rtl) bottomStart else bottomEnd).toPx().coerceAtLeast(0f) }
        val bl = with(density) { (if (rtl) bottomEnd else bottomStart).toPx().coerceAtLeast(0f) }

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

    companion object {
        const val DEFAULT_CORNER_SMOOTHING: Float = 0.6f
    }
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
 * Computes exact G2-continuous smooth-corner geometry for a single corner of radius [radius].
 *
 * The middle circular arc spans `[theta, 90° - theta]` around the corner's circle center
 * (total sweep `beta = 90° - 2 * theta`). Its endpoints sit at distance `(arcDx, arcDy)` from
 * the corner vertex, and the tangent line at each arc endpoint intersects the straight edge at
 * exact distance `q = r * (1 - tan(theta / 2))` from the corner vertex. Placing the cubic
 * Bezier's second control point at `q` on the straight edge guarantees exact C1 tangency to
 * the arc with zero seam gap, while placing the first control point at `p1` along the same
 * straight edge guarantees G2 zero-curvature entry from the flat edge and strict monotonicity.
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
    val maxExtent = min(w, h) * 0.5f
    val tl = computeSmoothCorner(tlRaw, maxExtent, smoothing)
    val tr = computeSmoothCorner(trRaw, maxExtent, smoothing)
    val br = computeSmoothCorner(brRaw, maxExtent, smoothing)
    val bl = computeSmoothCorner(blRaw, maxExtent, smoothing)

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
