package ai.antigem.ui.designsystem

import ai.antigem.theme.ThemeColorStyle
import ai.antigem.theme.ThemeManager
import ai.antigem.theme.isAppInDarkTheme
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.unit.Dp

/**
 * Agclio's signature 2-layer folder silhouette (back tab + front body + subtle top specular rim).
 *
 * - Formal workspaces use the iconic mist-blue palette across light & dark themes.
 * - [muted] = true renders desaturated mist-slate for secondary system/temp directories (e.g. `/root`, `/tmp`).
 * - Under [ThemeColorStyle.MONOCHROME], shifts to 2-layer graphite-slate so volume is preserved without color.
 */
@Composable
fun DsFolderIcon(
    size: Dp,
    modifier: Modifier = Modifier,
    muted: Boolean = false,
) {
    val dark = isAppInDarkTheme()
    val monochrome = ThemeManager.colorStyle == ThemeColorStyle.MONOCHROME
    val tabColor: Color
    val bodyColor: Color
    val highlight: Color
    when {
        muted -> {
            tabColor = if (dark) Color(0xFF4B5565) else Color(0xFF64748B)
            bodyColor = if (dark) Color(0xFF6B7588) else Color(0xFF94A3B8)
            highlight = if (dark) Color.White.copy(alpha = 0.16f) else Color.White.copy(alpha = 0.26f)
        }
        monochrome -> {
            tabColor = if (dark) Color(0xFF5E6575) else Color(0xFF525866)
            bodyColor = if (dark) Color(0xFF828B9E) else Color(0xFF7C8494)
            highlight = if (dark) Color.White.copy(alpha = 0.16f) else Color.White.copy(alpha = 0.26f)
        }
        else -> {
            tabColor = if (dark) Color(0xFF3E74A8) else Color(0xFF2563EB)
            bodyColor = if (dark) Color(0xFF5B9BD5) else Color(0xFF4A90E2)
            highlight = if (dark) Color(0xFF8CC2F2).copy(alpha = 0.24f) else Color.White.copy(alpha = 0.26f)
        }
    }
    Canvas(modifier = modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val r = w * 0.13f
        val topY = h * 0.12f
        val bodyTop = h * 0.28f
        val bottomY = h * 0.90f
        val tabPath = Path().apply {
            moveTo(0f, topY + r)
            quadraticTo(0f, topY, r, topY)
            lineTo(w * 0.36f, topY)
            quadraticTo(w * 0.43f, topY, w * 0.47f, topY + h * 0.08f)
            lineTo(w * 0.52f, bodyTop)
            lineTo(w - r, bodyTop)
            quadraticTo(w, bodyTop, w, bodyTop + r)
            lineTo(w, bottomY - r)
            quadraticTo(w, bottomY, w - r, bottomY)
            lineTo(r, bottomY)
            quadraticTo(0f, bottomY, 0f, bottomY - r)
            close()
        }
        drawPath(tabPath, color = tabColor)
        drawRoundRect(
            color = bodyColor,
            topLeft = Offset(0f, bodyTop + h * 0.03f),
            size = Size(w, bottomY - (bodyTop + h * 0.03f)),
            cornerRadius = CornerRadius(r, r)
        )
        drawRoundRect(
            color = highlight,
            topLeft = Offset(w * 0.06f, bodyTop + h * 0.06f),
            size = Size(w * 0.88f, h * 0.045f),
            cornerRadius = CornerRadius(h * 0.02f, h * 0.02f)
        )
    }
}
