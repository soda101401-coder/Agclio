package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsProgress
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.dsReadableForeground
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

@Composable
internal fun A2UiMetricsRow(items: List<MetricItem>) {
    val scheme = MaterialTheme.colorScheme
    val density = LocalDensity.current
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val gap = AgclioDesign.spacing.lg
        val columns = a2UiMetricColumns(items.size, maxWidth.value, density.fontScale, gap.value)
        val rows = remember(items, columns) { items.chunked(columns) }
        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            rows.forEach { rowItems ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(gap)
                ) {
                    rowItems.forEach { item ->
                        val hasCaption = !item.caption.isNullOrBlank()
                        val hasSemanticTone = item.tone != A2UiTone.DEFAULT
                        // Keep primary KPI numbers calm near-black; surface semantic color on the delta/caption
                        val valueColor = if (!hasCaption && hasSemanticTone) toneForegroundColor(item.tone) else scheme.onSurface
                        val captionColor = if (hasSemanticTone) toneForegroundColor(item.tone) else scheme.onSurfaceVariant.copy(alpha = 0.78f)
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = item.label,
                                fontSize = 12.5.sp,
                                color = scheme.onSurfaceVariant
                            )
                            val valueLen = item.value.length
                            val valueFontSp = when {
                                valueLen > 10 -> if (columns == 2) 17.sp else 15.sp
                                valueLen > 6 -> if (columns == 2) 21.sp else 18.sp
                                else -> if (columns == 2) 26.sp else 22.sp
                            }
                            Text(
                                text = item.value,
                                fontSize = valueFontSp,
                                lineHeight = (valueFontSp.value + 5f).sp,
                                letterSpacing = (-0.4).sp,
                                fontWeight = FontWeight.Bold,
                                color = valueColor,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.headlineSmall.copy(fontFeatureSettings = "tnum")
                            )
                            if (hasCaption) {
                                Text(
                                    text = item.caption.orEmpty(),
                                    fontSize = 12.sp,
                                    fontWeight = if (hasSemanticTone) FontWeight.Medium else FontWeight.Normal,
                                    color = captionColor
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun A2UiProgressListView(items: List<ProgressItem>) {
    val scheme = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val palette = chartPalette()
    val measurer = rememberTextMeasurer()
    val labelStyle = MaterialTheme.typography.bodyMedium.copy(
        fontSize = 13.5.sp,
        fontWeight = FontWeight.Medium,
        color = scheme.onSurface,
    )
    val valueStyle = MaterialTheme.typography.bodySmall.copy(
        fontSize = 12.5.sp,
        color = scheme.onSurfaceVariant,
        fontFeatureSettings = "tnum",
    )
    val displayValues = remember(items) {
        items.map { it.displayText ?: formatFraction(it.value, it.max) }
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val stack = maxWidth < 240.dp || density.fontScale > 1.15f
        val compactInline = !stack && maxWidth >= 300.dp && items.all { it.label.length <= 14 }
        // Measure uniform label/value columns so every inline progress track aligns vertically
        val (fixedLabelWidth, fixedValueWidth) = remember(items, displayValues, labelStyle, valueStyle, density, compactInline) {
            if (!compactInline || items.isEmpty()) {
                0.dp to 0.dp
            } else {
                val maxLabelPx = items.maxOf { measurer.measure(it.label, labelStyle).size.width }
                val maxValPx = displayValues.maxOf { measurer.measure(it, valueStyle).size.width }
                val labelDp = with(density) { maxLabelPx.toDp() }.coerceIn(64.dp, 118.dp)
                val valDp = with(density) { maxValPx.toDp() }.coerceIn(44.dp, 96.dp)
                labelDp to valDp
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)) {
            items.forEachIndexed { idx, item ->
                val ratio = (item.value / item.max).toFloat().coerceIn(0f, 1f)
                val value = displayValues[idx]
                val color = chartSeriesColor(item.tone, 0, palette)
                if (compactInline) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                    ) {
                        Text(
                            text = item.label,
                            modifier = Modifier.width(fixedLabelWidth),
                            style = labelStyle,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        DsProgress(ratio, Modifier.weight(1f), color = color)
                        Text(
                            text = value,
                            modifier = Modifier.width(fixedValueWidth),
                            style = valueStyle,
                            textAlign = TextAlign.End,
                            maxLines = 1
                        )
                    }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)) {
                        if (stack) {
                            Text(item.label, style = labelStyle)
                            Text(value, style = valueStyle)
                        } else {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                            ) {
                                Text(item.label, Modifier.weight(1f), style = labelStyle)
                                Text(value, Modifier.weight(1f), style = valueStyle, textAlign = TextAlign.End)
                            }
                        }
                        DsProgress(ratio, Modifier.fillMaxWidth(), color = color)
                    }
                }
            }
        }
    }
}

@Composable
internal fun A2UiStatusListView(items: List<StatusItem>) {
    val scheme = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        items.forEach { item ->
            val fg = toneAccentColor(item.status)
            val bg = toneContainerColor(item.status)
            val hasDetail = !item.detail.isNullOrBlank()
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = if (hasDetail) Alignment.Top else Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
            ) {
                Icon(
                    imageVector = toneIcon(item.status),
                    contentDescription = null,
                    tint = fg,
                    modifier = Modifier.padding(top = if (hasDetail) 2.dp else 0.dp).size(18.dp)
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = item.title,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                            color = scheme.onSurface,
                            modifier = Modifier.weight(1f).padding(end = 8.dp)
                        )
                        if (!item.badge.isNullOrBlank()) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(AgclioDesign.radii.pill))
                                    .background(bg)
                                    .padding(horizontal = 10.dp, vertical = 3.dp)
                            ) {
                                Text(
                                    text = item.badge,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = fg,
                                    maxLines = 1
                                )
                            }
                        }
                    }
                    if (hasDetail) {
                        Text(
                            text = item.detail.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

// ================================================================================================
// Modern Interactive Charts (Bar, Line, Area, Pie, Donut)
// ================================================================================================

private val LIGHTWEIGHT_CALLOUT_TITLES = setOf("说明", "备注", "注", "提示", "note", "notes", "caption", "disclaimer")

@Composable
internal fun A2UiCalloutView(callout: A2UiNode.Callout) {
    val scheme = MaterialTheme.colorScheme
    val normalizedTitle = callout.title?.trim().orEmpty()
    val isLightweightFootnote = (callout.tone == A2UiTone.DEFAULT || callout.tone == A2UiTone.INFO) &&
        (normalizedTitle.isEmpty() || normalizedTitle.lowercase() in LIGHTWEIGHT_CALLOUT_TITLES)
    if (isLightweightFootnote) {
        Text(
            text = callout.text,
            fontSize = 12.sp,
            lineHeight = 17.sp,
            color = scheme.onSurfaceVariant.copy(alpha = 0.8f),
            modifier = Modifier.fillMaxWidth().padding(top = 2.dp)
        )
        return
    }
    val fg = toneAccentColor(callout.tone)
    val bg = toneContainerColor(callout.tone)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(AgclioDesign.radii.md))
            .background(bg)
            .padding(AgclioDesign.spacing.md),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
    ) {
        Icon(
            imageVector = toneIcon(callout.tone),
            contentDescription = null,
            tint = fg,
            modifier = Modifier.padding(top = 1.dp).size(18.dp)
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            if (normalizedTitle.isNotEmpty()) {
                Text(
                    text = normalizedTitle,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = scheme.onSurface
                )
            }
            Text(
                text = callout.text,
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurface
            )
        }
    }
}

@Composable
internal fun A2UiKeyValueView(items: List<Pair<String, String>>) {
    val scheme = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
        items.forEachIndexed { idx, (k, v) ->
            if (idx > 0) DsHairlineDivider()
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                maxItemsInEachRow = 2,
            ) {
                Text(
                    text = k,
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                    modifier = Modifier.padding(end = AgclioDesign.spacing.sm),
                )
                Text(
                    text = v,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    color = scheme.onSurface,
                )
            }
        }
    }
}

@Composable
internal fun A2UiCompareView(node: A2UiNode.Compare) {
    val scheme = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)) {
        node.items.forEach { item ->
            val accent = toneForegroundColor(item.tone)
            val badgeBg = toneContainerColor(item.tone)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                ) {
                    Text(
                        text = item.label,
                        style = MaterialTheme.typography.labelMedium,
                        color = scheme.onSurfaceVariant,
                        modifier = Modifier.padding(end = AgclioDesign.spacing.sm),
                    )
                    item.delta?.takeIf { it.isNotBlank() }?.let { delta ->
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(99.dp))
                                .background(badgeBg)
                                .padding(horizontal = 8.dp, vertical = 2.dp)
                        ) {
                            Text(
                                text = delta,
                                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                                fontWeight = FontWeight.SemiBold,
                                color = accent,
                            )
                        }
                    }
                }
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                    maxItemsInEachRow = 2,
                ) {
                    Text(
                        text = item.before,
                        style = MaterialTheme.typography.titleSmall.copy(
                            fontFeatureSettings = "tnum",
                            textDecoration = TextDecoration.LineThrough
                        ),
                        fontWeight = FontWeight.Medium,
                        color = scheme.onSurfaceVariant.copy(alpha = 0.78f),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                        Text(
                            text = "→",
                            style = MaterialTheme.typography.titleSmall,
                            color = scheme.onSurfaceVariant,
                            modifier = Modifier.alignByBaseline(),
                        )
                        Text(
                            text = item.after,
                            style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"),
                            fontWeight = FontWeight.Bold,
                            color = accent,
                            modifier = Modifier.weight(1f, fill = false).alignByBaseline(),
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun A2UiDiffView(node: A2UiNode.Diff) {
    val scheme = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
        node.items.forEach { item ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = item.name,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "+${item.added}",
                    style = MaterialTheme.typography.labelSmall,
                    color = AppColors.success,
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = "−${item.removed}",
                    style = MaterialTheme.typography.labelSmall,
                    color = scheme.error,
                )
            }
            Row(modifier = Modifier.fillMaxWidth().height(6.dp)) {
                Box(
                    Modifier
                        .weight(item.added.toFloat().coerceAtLeast(0.05f))
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(3.dp))
                        .background(AppColors.success.copy(alpha = 0.75f))
                )
                Spacer(Modifier.width(2.dp))
                Box(
                    Modifier
                        .weight(item.removed.toFloat().coerceAtLeast(0.05f))
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(3.dp))
                        .background(scheme.error.copy(alpha = 0.55f))
                )
            }
        }
    }
}

@Composable
internal fun A2UiTimelineView(node: A2UiNode.Timeline) {
    val scheme = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
        node.items.forEach { item ->
            Row(verticalAlignment = Alignment.Top) {
                Box(
                    Modifier
                        .padding(top = 5.dp)
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(scheme.onSurfaceVariant)
                )
                Spacer(Modifier.width(AgclioDesign.spacing.sm))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = item.title,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    item.meta?.let {
                        Text(it, style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
                    }
                }
                item.status?.let {
                    Spacer(Modifier.width(AgclioDesign.spacing.sm))
                    Text(it, style = MaterialTheme.typography.labelSmall, color = AppColors.success)
                }
            }
        }
    }
}

internal fun gaugeFraction(value: Double, min: Double = 0.0, max: Double = 100.0): Float {
    val span = max - min
    if (!value.isFinite() || !span.isFinite() || span <= 0.0) return 0f
    return ((value.coerceIn(min, max) - min) / span).toFloat()
}

@Composable
internal fun A2UiGaugeView(node: A2UiNode.Gauge) {
    val scheme = MaterialTheme.colorScheme
    val fraction = gaugeFraction(node.value, node.min, node.max)
    val centerText = node.display ?: if (node.min == 0.0 && node.max == 100.0) {
        "${(fraction * 100).roundToInt()}%"
    } else {
        formatNumber(node.value)
    }
    val tint = when (node.tone) {
        A2UiTone.SUCCESS -> AppColors.success
        A2UiTone.WARNING -> AppColors.warning
        A2UiTone.ERROR -> AppColors.danger
        A2UiTone.INFO -> scheme.primary
        else -> scheme.primary
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Canvas(Modifier.size(76.dp)) {
                val stroke = 7.dp.toPx()
                drawArc(
                    color = scheme.surfaceVariant,
                    startAngle = -90f,
                    sweepAngle = 360f,
                    useCenter = false,
                    style = Stroke(width = stroke, cap = StrokeCap.Round),
                )
                drawArc(
                    color = tint,
                    startAngle = -90f,
                    sweepAngle = 360f * fraction,
                    useCenter = false,
                    style = Stroke(width = stroke, cap = StrokeCap.Round),
                )
            }
            Text(
                text = centerText,
                style = if (centerText.length > 5) MaterialTheme.typography.labelLarge else MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 6.dp),
            )
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(node.label, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            node.caption?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
internal fun A2UiStepsView(node: A2UiNode.Steps) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
    ) {
        node.items.forEachIndexed { idx, step ->
            val done = step.state == "done"
            val current = step.state == "current"
            val fill = when {
                done -> AppColors.success
                current -> scheme.primary
                else -> scheme.surfaceVariant
            }
            val leftLineColor = when {
                idx == 0 -> Color.Transparent
                done || current -> AppColors.success.copy(alpha = 0.8f)
                else -> scheme.outlineVariant.copy(alpha = 0.6f)
            }
            val rightLineColor = when {
                idx == node.items.lastIndex -> Color.Transparent
                done -> AppColors.success.copy(alpha = 0.8f)
                else -> scheme.outlineVariant.copy(alpha = 0.6f)
            }
            Column(
                modifier = Modifier.weight(1f),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().height(26.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.weight(1f).height(2.dp).background(leftLineColor))
                    Box(
                        modifier = Modifier
                            .size(if (current) 26.dp else 22.dp)
                            .clip(CircleShape)
                            .background(if (current) scheme.primary.copy(alpha = 0.18f) else Color.Transparent),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            Modifier
                                .size(22.dp)
                                .clip(CircleShape)
                                .background(fill),
                            contentAlignment = Alignment.Center,
                        ) {
                            when {
                                done -> Icon(
                                    imageVector = DsRoundedIcons.Check,
                                    contentDescription = null,
                                    tint = dsReadableForeground(AppColors.success, scheme.onPrimary),
                                    modifier = Modifier.size(14.dp),
                                )
                                current -> Box(
                                    Modifier.size(8.dp).clip(CircleShape).background(scheme.onPrimary)
                                )
                                else -> Text(
                                    text = "${idx + 1}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = scheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    Box(Modifier.weight(1f).height(2.dp).background(rightLineColor))
                }
                Text(
                    text = step.label,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = if (current) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (done || current) scheme.onSurface else scheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Composable
internal fun A2UiHeatmapView(node: A2UiNode.Heatmap) {
    val scheme = MaterialTheme.colorScheme
    val cols = node.columns.coerceAtLeast(1)
    val max = node.values.maxOrNull()?.takeIf { it > 0.0 } ?: 1.0
    val rows = remember(node.values, cols) { node.values.chunked(cols) }
    val hasRowLabels = node.rowLabels.isNotEmpty()
    val hasColLabels = node.colLabels.isNotEmpty()
    var selectedCell by remember(node) { mutableIntStateOf(-1) }
    val cellSize = if (cols <= 8) 20.dp else 14.dp

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Column(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            if (hasColLabels) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (hasRowLabels) Spacer(Modifier.width(34.dp))
                    for (c in 0 until cols) {
                        Text(
                            text = node.colLabels.getOrNull(c).orEmpty(),
                            style = MaterialTheme.typography.labelSmall,
                            color = scheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            modifier = Modifier.width(cellSize)
                        )
                    }
                }
            }
            rows.forEachIndexed { rIdx, row ->
                Row(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (hasRowLabels) {
                        Text(
                            text = node.rowLabels.getOrNull(rIdx).orEmpty(),
                            style = MaterialTheme.typography.labelSmall,
                            color = scheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.width(34.dp)
                        )
                    }
                    row.forEachIndexed { cIdx, value ->
                        val flatIdx = rIdx * cols + cIdx
                        val isSel = selectedCell == flatIdx
                        val ratio = (value / max).coerceIn(0.0, 1.0).toFloat()
                        Box(
                            Modifier
                                .size(cellSize)
                                .clip(RoundedCornerShape(4.dp))
                                .background(
                                    if (ratio <= 0f) scheme.surfaceVariant.copy(alpha = 0.65f)
                                    else scheme.primary.copy(alpha = 0.18f + 0.82f * ratio)
                                )
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null
                                ) { selectedCell = if (selectedCell == flatIdx) -1 else flatIdx }
                        ) {
                            if (isSel) {
                                Spacer(
                                    Modifier.matchParentSize()
                                        .border(1.5.dp, scheme.onSurface, RoundedCornerShape(4.dp))
                                )
                            }
                        }
                    }
                }
            }
        }
        val readout = if (selectedCell in node.values.indices) {
            val r = selectedCell / cols
            val c = selectedCell % cols
            val rLbl = node.rowLabels.getOrNull(r) ?: "R${r + 1}"
            val cLbl = node.colLabels.getOrNull(c) ?: "C${c + 1}"
            val unitSuffix = node.unit?.let { " $it" }.orEmpty()
            "$rLbl · $cLbl：${formatNumber(node.values[selectedCell])}$unitSuffix"
        } else {
            node.caption
        }
        readout?.takeIf { it.isNotBlank() }?.let {
            Text(
                text = it,
                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                color = if (selectedCell in node.values.indices) scheme.onSurface else scheme.onSurfaceVariant
            )
        }
    }
}
