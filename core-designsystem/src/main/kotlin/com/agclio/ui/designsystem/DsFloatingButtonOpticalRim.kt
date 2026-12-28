package com.agclio.ui.designsystem

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.unit.dp

/**
 * One continuous highlight family for floating round buttons and top-bar capsules.
 *
 * The inner feather and outer catchlight share the same contour, tint and direction.
 * Only coverage changes along the depth of the bevel, rather than switching between
 * a grey groove and an inset white ring. The backdrop and exterior shadow stay separate.
 */
internal fun Modifier.dsFloatingButtonOpticalRim(
    shape: Shape,
    isDark: Boolean,
): Modifier = drawWithCache {
    if (size.width <= 0f || size.height <= 0f) {
        onDrawWithContent { drawContent() }
    } else {
        val outline = shape.createOutline(size, layoutDirection, this)
        val clip = Path().apply { addOutline(outline) }
        val brush = Brush.linearGradient(
            0.00f to Color.White.copy(alpha = if (isDark) 0.34f else 0.92f),
            0.30f to Color.White.copy(alpha = if (isDark) 0.15f else 0.56f),
            0.54f to Color.White.copy(alpha = if (isDark) 0.07f else 0.28f),
            1.00f to Color.White.copy(alpha = if (isDark) 0.24f else 0.62f),
            start = Offset.Zero,
            end = Offset(size.width, size.height),
        )
        // Feather from the inner shoulder to the outer catchlight. Wider, weaker
        // strokes lead into narrower, stronger ones without an opposing-color seam.
        val innerFeather = listOf(
            Stroke(width = (2.8.dp * 2f).toPx()) to 0.025f,
            Stroke(width = (2.3.dp * 2f).toPx()) to 0.040f,
            Stroke(width = (1.8.dp * 2f).toPx()) to 0.070f,
            Stroke(width = (1.35.dp * 2f).toPx()) to 0.110f,
        )
        val outerCatchlight = listOf(
            Stroke(width = (1.0.dp * 2f).toPx()) to 0.18f,
            Stroke(width = (0.55.dp * 2f).toPx()) to 0.36f,
        )
        onDrawWithContent {
            drawContent()
            clipPath(clip) {
                for ((stroke, opacity) in innerFeather) {
                    drawOutline(outline = outline, brush = brush, style = stroke, alpha = opacity)
                }
                for ((stroke, opacity) in outerCatchlight) {
                    drawOutline(outline = outline, brush = brush, style = stroke, alpha = opacity)
                }
            }
        }
    }
}
