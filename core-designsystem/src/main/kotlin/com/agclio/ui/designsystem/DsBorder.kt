package com.agclio.ui.designsystem

import androidx.compose.foundation.BorderStroke
import androidx.compose.runtime.State
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.shape
import androidx.compose.ui.unit.Dp
import kotlin.math.ceil
import kotlin.math.min

/**
 * Inner vector outline. Foundation's generic-shape border allocates an image
 * the size of the entire path, including off-screen content in a LazyColumn.
 * Long execution groups can therefore exceed RecordingCanvas's bitmap limit.
 * Reuse the surface-rim approach: cache the actual outline and clip a centered
 * double-width stroke to its interior. No content-sized image or extra layer.
 */
fun Modifier.dsBorder(border: BorderStroke?, shape: Shape = RectangleShape): Modifier =
    if (border == null) this else dsBorder(border.width, border.brush, shape)

fun Modifier.dsBorder(width: Dp, color: Color, shape: Shape = RectangleShape): Modifier =
    dsBorder(width, SolidColor(color), shape)

fun Modifier.dsBorder(width: Dp, brush: Brush, shape: Shape = RectangleShape): Modifier {
    if (brush is SolidColor && brush.value.alpha == 0f) return this
    if (!width.value.isFinite() || width.value < 0f) return this
    return semantics { this.shape = shape }.drawWithCache {
        val strokeWidth = dsBorderStrokePx(width.toPx(), size.minDimension)
        if (strokeWidth == null) {
            onDrawWithContent { drawContent() }
        } else {
            val outline = shape.createOutline(size, layoutDirection, this)
            if (strokeWidth * 2f > size.minDimension) {
                onDrawWithContent {
                    drawContent()
                    drawOutline(outline, brush)
                }
            } else {
                val clipOutline = Path().apply { addOutline(outline) }
                val stroke = Stroke(strokeWidth * 2f)
                onDrawWithContent {
                    drawContent()
                    clipPath(clipOutline) {
                        drawOutline(outline, brush, style = stroke)
                    }
                }
            }
        }
    }
}

/**
 * Animated outline with the same pixel rounding and inner vector stroke as [dsBorder].
 * Shape geometry stays cached while animation changes only the draw phase; the text field
 * and its slot content do not have to recompose or recreate the outline per focus frame.
 */
fun Modifier.dsBorder(width: State<Dp>, color: State<Color>, shape: Shape = RectangleShape): Modifier =
    semantics { this.shape = shape }.drawWithCache {
        if (!size.minDimension.isFinite() || size.minDimension <= 0f) {
            onDrawWithContent { drawContent() }
        } else {
            val outline = shape.createOutline(size, layoutDirection, this)
            val clipOutline = Path().apply { addOutline(outline) }
            onDrawWithContent {
                drawContent()
                val edgeColor = color.value
                if (edgeColor.alpha <= 0.001f) return@onDrawWithContent
                val strokeWidth = dsBorderStrokePx(width.value.toPx(), size.minDimension)
                    ?: return@onDrawWithContent
                if (strokeWidth * 2f > size.minDimension) {
                    drawOutline(outline, edgeColor)
                } else {
                    clipPath(clipOutline) {
                        drawOutline(outline, edgeColor, style = Stroke(strokeWidth * 2f))
                    }
                }
            }
        }
    }

// Preserve Foundation's pixel rounding, Dp.Hairline, and small-shape fill behavior.
internal fun dsBorderStrokePx(widthPx: Float, minDimension: Float): Float? {
    if (!widthPx.isFinite() || widthPx < 0f || !minDimension.isFinite() || minDimension <= 0f) return null
    return min(if (widthPx == 0f) 1f else ceil(widthPx), ceil(minDimension / 2f))
}
