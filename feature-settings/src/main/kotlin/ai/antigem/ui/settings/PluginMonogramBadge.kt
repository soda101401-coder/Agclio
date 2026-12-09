package ai.antigem.ui.settings

import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsReadableForeground
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

private val PluginBadgePalette = listOf(
    Color(0xFF4F46E5), // Indigo
    Color(0xFF0EA5E9), // Sky
    Color(0xFF10B981), // Emerald
    Color(0xFFF59E0B), // Amber
    Color(0xFFEC4899), // Pink
    Color(0xFF8B5CF6), // Violet
    Color(0xFF14B8A6), // Teal
    Color(0xFFEF4444), // Red
)

private fun pluginAccentColor(seed: String): Color {
    val clean = seed.trim().lowercase()
    if (clean.isEmpty()) return PluginBadgePalette.first()
    val hash = clean.fold(0) { acc, c -> (acc * 31 + c.code) }
    val index = (hash and Int.MAX_VALUE) % PluginBadgePalette.size
    return PluginBadgePalette[index]
}

private fun pluginMonogramInitial(name: String): String {
    val trimmed = name.trim()
    val unwrapped = if (trimmed.startsWith("@") && trimmed.contains("/")) {
        trimmed.substringAfter("/").ifBlank { trimmed.removePrefix("@") }
    } else {
        trimmed.removePrefix("@")
    }
    val ch = unwrapped.firstOrNull { it.isLetterOrDigit() } ?: trimmed.firstOrNull() ?: 'P'
    return ch.uppercaseChar().toString()
}

/**
 * Codex / AGY style rounded-square colored monogram badge for plugins that do not ship a logo URL.
 */
@Composable
internal fun PluginMonogramBadge(
    name: String,
    seed: String = name,
    size: Dp = 36.dp,
    modifier: Modifier = Modifier
) {
    val accent = remember(seed) { pluginAccentColor(seed) }
    val initial = remember(name) { pluginMonogramInitial(name) }
    val fill = accent.copy(alpha = 0.14f).compositeOver(dsGroupedCardColor())
    Box(
        modifier = modifier
            .size(size)
            .clip(RoundedCornerShape(10.dp))
            .background(fill),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = initial,
            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
            color = dsReadableForeground(fill, accent)
        )
    }
}
