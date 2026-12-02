package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.theme.LocalReducedMotion
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

private val GLYPHS = listOf("·", "✢", "*", "✶", "✻", "✽").let { it + it.reversed() }

/** Shared fixed-size star animation; only the drawing layer reads animation ticks. */
@Composable
internal fun AgentWorkingGlyph(modifier: Modifier = Modifier) {
    val reducedMotion = LocalReducedMotion.current
    val color = agentThinkingForeground()
    val measurer = rememberTextMeasurer(cacheSize = 16)
    val style = remember(color) { TextStyle(color = color, fontSize = 14.sp, fontFamily = FontFamily.Monospace) }
    val layouts = remember(measurer, style) { GLYPHS.map { measurer.measure(it, style) } }
    val density = LocalDensity.current
    val glyphSize = with(density) { layouts.maxOf { maxOf(it.size.width, it.size.height) }.toDp() }.coerceAtLeast(16.dp)
    val step = remember { mutableIntStateOf(0) }
    LaunchedEffect(reducedMotion) {
        if (!reducedMotion) {
            while (true) {
                delay(120L)
                step.intValue = (step.intValue + 1) % GLYPHS.size
            }
        }
    }
    Canvas(modifier.size(glyphSize).graphicsLayer()) {
        val glyph = layouts[if (reducedMotion) GLYPHS.indexOf("✻") else step.intValue]
        drawText(glyph, topLeft = Offset((size.width - glyph.size.width) / 2f, (size.height - glyph.size.height) / 2f))
    }
}

/** Fallback for a working turn that has no visible active execution group yet. */
@Composable
fun AgentWorkingSpinner(modifier: Modifier = Modifier, compacting: Boolean = false) {
    Row(
        modifier = modifier.padding(horizontal = 24.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        AgentWorkingGlyph()
        Text(
            stringResource(if (compacting) R.string.agent_working_spinner_compacting else R.string.agent_working_spinner_running),
            color = agentThinkingForeground(), fontSize = 12.sp, fontWeight = FontWeight.Medium
        )
    }
}
