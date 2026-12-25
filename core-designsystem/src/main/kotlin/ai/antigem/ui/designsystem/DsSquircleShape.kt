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
    val a: Float,
    val b: Float,
    val c: Float,
    val d: Float,
    val circularRadius: Float,
    val arcAngleDeg: Float,
)

private fun computeSmoothCorner(radius: Float, maxExtent: Float, smoothing: Float): SmoothCornerParams {
    val r = radius.coerceIn(0f, maxExtent)
    if (r <= 0.001f) {
        return SmoothCornerParams(0f, 0f, 0f, 0f, 0f, 0f, 0f)
    }
    val p = min(maxExtent, (1f + smoothing) * r)
    val effectiveSmoothing = ((p / r) - 1f).coerceIn(0f, 1f)
    val angleAlpha = (45.0 * effectiveSmoothing) * PI / 180.0
    val angleBeta = (90.0 * (1.0 - effectiveSmoothing)) * PI / 180.0
    val angleTheta = (45.0 * (1.0 - effectiveSmoothing)) * PI / 180.0

    val c = (r * tan(angleTheta / 2.0) * cos(angleAlpha)).toFloat()
    val d = (r * tan(angleTheta / 2.0) * sin(angleAlpha)).toFloat()
    val arcSectionLength = (sin(angleBeta / 2.0) * r * kotlin.math.sqrt(2.0)).toFloat()
    val b = (p - arcSectionLength - c - d).coerceAtLeast(0f) / 3f
    val a = 2f * b
    return SmoothCornerParams(
        p = p,
        a = a,
        b = b,
        c = c,
        d = d,
        circularRadius = r,
        arcAngleDeg = (angleBeta * 180.0 / PI).toFloat(),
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
    val halfW = w * 0.5f
    val halfH = h * 0.5f
    val maxExtent = min(halfW, halfH)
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
            cubicTo(
                w - (tr.p - tr.a), 0f,
                w - (tr.p - tr.a - tr.b), 0f,
                w - (tr.p - tr.a - tr.b - tr.c), tr.d,
            )
            arcTo(
                rect = Rect(w - 2f * tr.circularRadius, 0f, w, 2f * tr.circularRadius),
                startAngleDegrees = -90f + (90f - tr.arcAngleDeg) * 0.5f,
                sweepAngleDegrees = tr.arcAngleDeg,
                forceMoveTo = false,
            )
            cubicTo(
                w, tr.p - tr.a - tr.b,
                w, tr.p - tr.a,
                w, tr.p,
            )
        }

        // Right edge -> Bottom-right corner
        lineTo(w, h - br.p)
        if (br.circularRadius > 0f) {
            cubicTo(
                w, h - (br.p - br.a),
                w, h - (br.p - br.a - br.b),
                w - br.d, h - (br.p - br.a - br.b - br.c),
            )
            arcTo(
                rect = Rect(w - 2f * br.circularRadius, h - 2f * br.circularRadius, w, h),
                startAngleDegrees = (90f - br.arcAngleDeg) * 0.5f,
                sweepAngleDegrees = br.arcAngleDeg,
                forceMoveTo = false,
            )
            cubicTo(
                w - (br.p - br.a - br.b), h,
                w - (br.p - br.a), h,
                w - br.p, h,
            )
        }

        // Bottom edge -> Bottom-left corner
        lineTo(bl.p, h)
        if (bl.circularRadius > 0f) {
            cubicTo(
                bl.p - bl.a, h,
                bl.p - bl.a - bl.b, h,
                bl.p - bl.a - bl.b - bl.c, h - bl.d,
            )
            arcTo(
                rect = Rect(0f, h - 2f * bl.circularRadius, 2f * bl.circularRadius, h),
                startAngleDegrees = 90f + (90f - bl.arcAngleDeg) * 0.5f,
                sweepAngleDegrees = bl.arcAngleDeg,
                forceMoveTo = false,
            )
            cubicTo(
                0f, h - (bl.p - bl.a - bl.b),
                0f, h - (bl.p - bl.a),
                0f, h - bl.p,
            )
        }

        // Left edge -> Top-left corner
        lineTo(0f, tl.p)
        if (tl.circularRadius > 0f) {
            cubicTo(
                0f, tl.p - tl.a,
                0f, tl.p - tl.a - tl.b,
                tl.d, tl.p - tl.a - tl.b - tl.c,
            )
            arcTo(
                rect = Rect(0f, 0f, 2f * tl.circularRadius, 2f * tl.circularRadius),
                startAngleDegrees = 180f + (90f - tl.arcAngleDeg) * 0.5f,
                sweepAngleDegrees = tl.arcAngleDeg,
                forceMoveTo = false,
            )
            cubicTo(
                tl.p - tl.a - tl.b, 0f,
                tl.p - tl.a, 0f,
                tl.p, 0f,
            )
        }

        close()
    }
}
