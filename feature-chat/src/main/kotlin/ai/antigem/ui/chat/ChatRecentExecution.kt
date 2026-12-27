package ai.antigem.ui.chat

import ai.antigem.domain.model.StructuredBlock
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.components.MarkdownBlock
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

private const val VISIBLE_CALLS = 3

/** One extra record is used only while the oldest row is leaving. The full trace owns details. */
internal fun recentExecutionWindow(records: List<ChatFeedItem>): List<ChatFeedItem> =
    records.asReversed().asSequence().filter { item ->
        when (item) {
            is ChatFeedItem.AssistantBlock -> item.block is MarkdownBlock.AgentTool && !item.isSystemNotice()
            is ChatFeedItem.Structured -> item.block is StructuredBlock.SubagentActivity
            else -> false
        }
    }.take(VISIBLE_CALLS + 1).toList().asReversed()

@Composable
internal fun RecentExecutionRows(
    window: List<ChatFeedItem>,
    renderRecord: @Composable (ChatFeedItem) -> Unit
) {
    // Keep the outgoing projection during the disclosure's exit, never replay a restored window.
    var previous by remember { mutableStateOf(window) }
    val rows = window.ifEmpty { previous }
    if (rows.isEmpty()) return
    val reduced = AgclioDesign.reducedMotion
    val lastKey = rows.last().key
    val progress = remember(lastKey, reduced) {
        val appended = previous.lastOrNull()?.key == rows.getOrNull(rows.lastIndex - 1)?.key
        Animatable(if (!reduced && appended && previous.isNotEmpty()) 0f else 1f)
    }
    SideEffect { if (window.isNotEmpty()) previous = window }
    LaunchedEffect(progress) {
        if (progress.value < 1f) progress.animateTo(1f, AppMotion.Springs.listRowEnter())
    }
    val moving by remember(progress) { derivedStateOf { progress.value < 1f } }
    val outgoing = moving && rows.size > VISIBLE_CALLS
    val displayed = if (outgoing) rows else rows.takeLast(VISIBLE_CALLS)
    val gap = AgclioDesign.spacing.xs
    val rowHeight = AgclioDesign.sizes.agentExecutionCompactRow
    val iconSize = AgclioDesign.sizes.agentExecutionIcon
    val iconCenter = AgclioDesign.spacing.sm + iconSize / 2
    val rail = MaterialTheme.colorScheme.onSurface.copy(alpha = if (isAppInDarkTheme()) 0.14f else 0.12f)
    // Only compact rows need an offscreen mask. Expanded logs can be much taller than the screen.
    val fadeLimit = if (displayed.size >= VISIBLE_CALLS) (rowHeight + gap) * VISIBLE_CALLS else 0.dp
    Layout(
        modifier = Modifier.fillMaxWidth().padding(start = 22.dp, top = 2.dp, bottom = 4.dp)
            .graphicsLayer {
                clip = true
                compositingStrategy = if (size.height <= fadeLimit.toPx()) CompositingStrategy.Offscreen
                    else CompositingStrategy.Auto
            }
            .drawWithCache {
                val mask = if (size.height <= fadeLimit.toPx()) Brush.verticalGradient(
                    0f to Color.Transparent,
                    0.16f to Color.Black.copy(alpha = 0.4f),
                    0.5f to Color.Black.copy(alpha = 0.7f),
                    0.84f to Color.Black
                ) else null
                onDrawWithContent {
                    drawContent()
                    if (mask != null) drawRect(mask, blendMode = BlendMode.DstIn)
                }
            },
        content = {
            displayed.forEach { record ->
                key(record.key) {
                    val newest = record.key == lastKey
                    Box(
                        Modifier.fillMaxWidth()
                            .graphicsLayer { alpha = if (newest) progress.value else 1f }
                            .drawBehind {
                                if (!newest) {
                                    val x = if (layoutDirection == LayoutDirection.Ltr) iconCenter.toPx()
                                        else size.width - iconCenter.toPx()
                                    val inset = (rowHeight - iconSize).toPx() / 2 - 3.dp.toPx()
                                    drawLine(
                                        rail, Offset(x, rowHeight.toPx() - inset),
                                        Offset(x, size.height + gap.toPx() + inset),
                                        strokeWidth = 1.5.dp.toPx(), cap = StrokeCap.Round
                                    )
                                }
                            }
                    ) { renderRecord(record) }
                }
            }
        }
    ) { measurables, constraints ->
        val cells = measurables.map { it.measure(constraints.copy(minHeight = 0)) }
        val space = gap.roundToPx()
        val distance = if (outgoing) cells.first().height + space else 0
        val height = cells.sumOf { it.height } + (cells.size - 1) * space - distance
        layout(constraints.maxWidth, height) {
            var y = -(distance * progress.value).roundToInt()
            cells.forEach { cell ->
                cell.placeRelative(0, y)
                y += cell.height + space
            }
        }
    }
}
