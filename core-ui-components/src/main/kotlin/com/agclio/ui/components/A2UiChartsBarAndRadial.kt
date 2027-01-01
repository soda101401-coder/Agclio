package com.agclio.ui.components

import com.agclio.theme.AgclioDesign
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

@Composable
internal fun A2UiPieDonutChartView(chart: A2UiNode.BarChart) {
    val scheme = MaterialTheme.colorScheme
    val palette = chartPalette()
    val rawValues = chart.series.firstOrNull()?.values.orEmpty()
    val slices = remember(chart) {
        chart.categories.mapIndexedNotNull { idx, label ->
            val v = rawValues.getOrNull(idx)?.takeIf { it.isFinite() && it > 0.0 } ?: return@mapIndexedNotNull null
            label to v
        }
    }
    if (slices.isEmpty()) return
    val total = slices.sumOf { it.second }.coerceAtLeast(1e-9)
    val isDonut = chart.chartType == A2UiChartType.DONUT
    var selectedIdx by remember(chart) { mutableIntStateOf(-1) }

    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
        if (!chart.title.isNullOrBlank()) {
            Text(
                text = chart.title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = scheme.onSurface
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.lg)
        ) {
            Box(
                modifier = Modifier.size(132.dp),
                contentAlignment = Alignment.Center
            ) {
                Canvas(modifier = Modifier.matchParentSize()) {
                    val strokeW = if (isDonut) 22.dp.toPx() else size.minDimension / 2f
                    val inset = if (isDonut) strokeW / 2f + 4.dp.toPx() else 4.dp.toPx()
                    val arcSize = Size(size.width - inset * 2f, size.height - inset * 2f)
                    val topLeft = Offset(inset, inset)
                    val gapDeg = if (slices.size > 1) 2.2f else 0f
                    var startAngle = -90f

                    slices.forEachIndexed { idx, (_, value) ->
                        val sweep = ((value / total) * 360.0).toFloat()
                        val drawSweep = (sweep - gapDeg).coerceAtLeast(1f)
                        val dimmed = selectedIdx != -1 && selectedIdx != idx
                        val c = palette[idx % palette.size].copy(alpha = if (dimmed) 0.35f else 1f)
                        if (isDonut) {
                            drawArc(
                                color = c,
                                startAngle = startAngle + gapDeg / 2f,
                                sweepAngle = drawSweep,
                                useCenter = false,
                                topLeft = topLeft,
                                size = arcSize,
                                style = Stroke(
                                    width = if (selectedIdx == idx) strokeW + 3.dp.toPx() else strokeW,
                                    cap = StrokeCap.Butt
                                )
                            )
                        } else {
                            drawArc(
                                color = c,
                                startAngle = startAngle,
                                sweepAngle = sweep,
                                useCenter = true,
                                topLeft = topLeft,
                                size = arcSize
                            )
                        }
                        startAngle += sweep
                    }
                }
                if (isDonut) {
                    val active = slices.getOrNull(selectedIdx)
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = if (active != null) "${((active.second / total) * 100).roundToInt()}%" else formatNumber(total),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                            color = scheme.onSurface
                        )
                        Text(
                            text = active?.first ?: "总计",
                            style = MaterialTheme.typography.labelSmall,
                            color = scheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 10.dp)
                        )
                    }
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                slices.forEachIndexed { idx, (label, value) ->
                    val pct = ((value / total) * 100.0).roundToInt()
                    val isSel = idx == selectedIdx
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                            .background(if (isSel) scheme.surfaceVariant.copy(alpha = 0.35f) else Color.Transparent)
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null
                            ) { selectedIdx = if (selectedIdx == idx) -1 else idx }
                            .padding(horizontal = 6.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            modifier = Modifier.weight(1f),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(palette[idx % palette.size])
                            )
                            Text(
                                text = label,
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = if (isSel) FontWeight.SemiBold else FontWeight.Normal,
                                color = scheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = "${formatNumber(value)} ($pct%)",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = scheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun A2UiHorizontalBarChartView(chart: A2UiNode.BarChart) {
    val scheme = MaterialTheme.colorScheme
    val palette = chartPalette()
    val seriesColors = chart.series.mapIndexed { idx, s -> chartSeriesColor(s.tone, idx, palette) }
    val rawMax = chart.series.asSequence().flatMap { it.values.asSequence() }.filter { it.isFinite() }.maxOrNull() ?: 1.0
    val niceMax = computeNiceCeiling(max(rawMax, 1.0))
    val showLegend = chart.series.size > 1 && chart.series.any { it.name.isNotBlank() }
    var selectedIndex by remember(chart) { mutableIntStateOf(-1) }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (!chart.title.isNullOrBlank()) {
            Text(
                text = chart.title,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Medium,
                color = scheme.onSurfaceVariant
            )
        }
        if (showLegend) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                chart.series.forEachIndexed { idx, s ->
                    if (s.name.isBlank()) return@forEachIndexed
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        Box(Modifier.size(8.dp).clip(RoundedCornerShape(2.dp)).background(seriesColors[idx]))
                        Text(s.name, style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
                    }
                }
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            chart.categories.forEachIndexed { cIdx, cat ->
                val isSel = selectedIndex == cIdx
                val rowBg = if (isSel) scheme.surfaceVariant.copy(alpha = 0.45f) else Color.Transparent
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                        .background(rowBg)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null
                        ) { selectedIndex = if (selectedIndex == cIdx) -1 else cIdx }
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = cat,
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = if (isSel) FontWeight.SemiBold else FontWeight.Medium,
                            color = scheme.onSurface,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        if (chart.series.size == 1) {
                            val v = chart.series[0].values.getOrNull(cIdx)?.takeIf { it.isFinite() } ?: 0.0
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = formatNumber(v),
                                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                                fontWeight = FontWeight.SemiBold,
                                color = scheme.onSurface
                            )
                        }
                    }
                    chart.series.forEachIndexed { sIdx, ser ->
                        val v = ser.values.getOrNull(cIdx)?.takeIf { it.isFinite() } ?: 0.0
                        val frac = (v / niceMax).toFloat().coerceIn(0f, 1f)
                        val barColor = if (chart.series.size == 1 && ser.tone == null) {
                            palette[cIdx % palette.size]
                        } else {
                            seriesColors[sIdx]
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(if (chart.series.size == 1) 8.dp else 6.dp)
                                    .clip(RoundedCornerShape(AgclioDesign.radii.pill))
                                    .background(scheme.surfaceVariant.copy(alpha = 0.7f))
                            ) {
                                if (frac > 0f) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth(frac.coerceAtLeast(0.02f))
                                            .fillMaxHeight()
                                            .clip(RoundedCornerShape(AgclioDesign.radii.pill))
                                            .background(barColor.copy(alpha = if (selectedIndex == -1 || isSel) 0.95f else 0.45f))
                                    )
                                }
                            }
                            if (chart.series.size > 1) {
                                Text(
                                    text = formatNumber(v),
                                    style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                                    color = scheme.onSurfaceVariant,
                                    modifier = Modifier.width(42.dp),
                                    textAlign = TextAlign.End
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
internal fun A2UiStackedBarChartView(chart: A2UiNode.BarChart) {
    val scheme = MaterialTheme.colorScheme
    val palette = chartPalette()
    val seriesColors = chart.series.mapIndexed { idx, s -> chartSeriesColor(s.tone, idx, palette) }
    val catCount = chart.categories.size.coerceAtLeast(1)
    val totals = List(catCount) { c ->
        chart.series.sumOf { s -> s.values.getOrNull(c)?.takeIf { it.isFinite() && it > 0.0 } ?: 0.0 }
    }
    val niceMax = computeNiceCeiling(max(totals.maxOrNull() ?: 1.0, 1.0))
    val gridColor = scheme.outlineVariant.copy(alpha = 0.26f)
    val baselineColor = scheme.outlineVariant.copy(alpha = 0.65f)
    var selectedIndex by remember(chart) { mutableIntStateOf(if (catCount > 0) catCount - 1 else -1) }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (!chart.title.isNullOrBlank()) {
            Text(
                text = chart.title,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Medium,
                color = scheme.onSurfaceVariant
            )
        }
        if (selectedIndex in 0 until catCount) {
            val cat = chart.categories[selectedIndex]
            val total = totals[selectedIndex]
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                    .background(scheme.surfaceVariant.copy(alpha = 0.45f))
                    .padding(horizontal = 10.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(Modifier.width(3.dp).height(26.dp).clip(RoundedCornerShape(2.dp)).background(palette[0]))
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "$cat · 总计 ${formatNumber(total)}",
                        style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                        fontWeight = FontWeight.SemiBold,
                        color = scheme.onSurface
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        chart.series.forEachIndexed { sIdx, s ->
                            val v = s.values.getOrNull(selectedIndex)?.takeIf { it.isFinite() } ?: 0.0
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                Box(Modifier.size(7.dp).clip(CircleShape).background(seriesColors[sIdx]))
                                Text(
                                    text = "${s.name.ifBlank { "S${sIdx + 1}" }} ${formatNumber(v)}",
                                    style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                                    color = scheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth().height(168.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(
                modifier = Modifier.width(40.dp).fillMaxHeight().padding(top = 8.dp, bottom = 6.dp),
                verticalArrangement = Arrangement.SpaceBetween,
                horizontalAlignment = Alignment.End
            ) {
                listOf(niceMax, niceMax * 0.5, 0.0).forEach { tick ->
                    Text(
                        text = formatNumber(tick),
                        style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                        color = scheme.onSurfaceVariant.copy(alpha = 0.8f),
                        maxLines = 1
                    )
                }
            }
            Spacer(Modifier.width(6.dp))
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .pointerInput(chart) {
                        detectTapGestures { offset ->
                            val idx = ((offset.x / size.width.coerceAtLeast(1)) * catCount).toInt().coerceIn(0, catCount - 1)
                            selectedIndex = idx
                        }
                    }
                    .pointerInput(chart) {
                        detectHorizontalDragGestures { change, _ ->
                            val idx = ((change.position.x / size.width.coerceAtLeast(1)) * catCount).toInt().coerceIn(0, catCount - 1)
                            selectedIndex = idx
                        }
                    }
            ) {
                Canvas(modifier = Modifier.fillMaxWidth().fillMaxHeight()) {
                    val topPad = 10.dp.toPx()
                    val bottomPad = 6.dp.toPx()
                    val plotH = (size.height - topPad - bottomPad).coerceAtLeast(1f)
                    val groupW = size.width / catCount
                    val barW = (groupW * 0.52f).coerceIn(10.dp.toPx(), 34.dp.toPx())
                    val gapPx = 1.5.dp.toPx()
                    val radiusPx = 3.dp.toPx()

                    for (i in 0..2) {
                        val y = topPad + plotH * (i / 2f)
                        drawLine(
                            color = if (i == 2) baselineColor else gridColor,
                            start = Offset(0f, y),
                            end = Offset(size.width, y),
                            strokeWidth = if (i == 2) 1.dp.toPx() else 0.75.dp.toPx()
                        )
                    }

                    for (c in 0 until catCount) {
                        val cx = c * groupW + groupW / 2f
                        val isSel = selectedIndex == -1 || selectedIndex == c
                        var yCur = topPad + plotH
                        chart.series.forEachIndexed { sIdx, ser ->
                            val v = ser.values.getOrNull(c)?.takeIf { it.isFinite() && it > 0.0 } ?: return@forEachIndexed
                            val segH = ((v / niceMax).toFloat() * plotH).coerceAtLeast(2.dp.toPx())
                            val topY = (yCur - segH).coerceAtLeast(topPad)
                            val drawH = (yCur - topY - gapPx).coerceAtLeast(1.5.dp.toPx())
                            drawRoundRect(
                                color = seriesColors[sIdx].copy(alpha = if (isSel) 0.96f else 0.42f),
                                topLeft = Offset(cx - barW / 2f, topY),
                                size = Size(barW, drawH),
                                cornerRadius = CornerRadius(radiusPx, radiusPx)
                            )
                            yCur = topY
                        }
                    }
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 46.dp),
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            chart.categories.forEachIndexed { idx, cat ->
                val isSel = idx == selectedIndex
                Text(
                    text = cat,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = if (isSel) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (isSel) scheme.onSurface else scheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .weight(1f)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null
                        ) { selectedIndex = idx }
                )
            }
        }
        if (chart.series.size > 1 && chart.series.any { it.name.isNotBlank() }) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                chart.series.forEachIndexed { idx, s ->
                    if (s.name.isBlank()) return@forEachIndexed
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        Box(Modifier.size(8.dp).clip(RoundedCornerShape(2.dp)).background(seriesColors[idx]))
                        Text(s.name, style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

@Composable
internal fun A2UiRadarChartView(chart: A2UiNode.BarChart) {
    val scheme = MaterialTheme.colorScheme
    val palette = chartPalette()
    val textMeasurer = rememberTextMeasurer()
    val seriesColors = chart.series.mapIndexed { idx, s -> chartSeriesColor(s.tone, idx, palette) }
    val axes = chart.categories
    val axisCount = axes.size.coerceAtLeast(3)
    val rawMax = chart.series.asSequence().flatMap { it.values.asSequence() }.filter { it.isFinite() }.maxOrNull() ?: 100.0
    val maxVal = if (rawMax <= 100.0 && rawMax > 50.0) 100.0 else computeNiceCeiling(max(rawMax, 1.0))
    val gridColor = scheme.outlineVariant.copy(alpha = 0.38f)
    val labelStyle = TextStyle(fontSize = 11.sp, color = scheme.onSurfaceVariant, fontWeight = FontWeight.Medium)

    Column(verticalArrangement = Arrangement.spacedBy(10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        if (!chart.title.isNullOrBlank()) {
            Text(
                text = chart.title,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Medium,
                color = scheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth()
            )
        }
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(228.dp)
        ) {
            val cx = size.width / 2f
            val cy = size.height / 2f
            val radius = (min(size.width, size.height) / 2f - 34.dp.toPx()).coerceAtLeast(36.dp.toPx())

            fun vertex(index: Int, ratio: Float): Offset {
                val angle = -PI / 2.0 + (2.0 * PI * index) / axisCount
                return Offset(
                    x = cx + (radius * ratio * cos(angle)).toFloat(),
                    y = cy + (radius * ratio * sin(angle)).toFloat()
                )
            }

            // Concentric guide polygons
            for (level in 1..4) {
                val r = level / 4f
                val path = Path().apply {
                    for (i in 0 until axisCount) {
                        val pt = vertex(i, r)
                        if (i == 0) moveTo(pt.x, pt.y) else lineTo(pt.x, pt.y)
                    }
                    close()
                }
                drawPath(path, color = gridColor, style = Stroke(width = 0.9.dp.toPx()))
            }

            // Spokes and axis labels
            for (i in 0 until axisCount) {
                val edge = vertex(i, 1f)
                drawLine(color = gridColor, start = Offset(cx, cy), end = edge, strokeWidth = 0.9.dp.toPx())
                val lbl = axes.getOrElse(i) { "#${i + 1}" }
                val measured = textMeasurer.measure(lbl, style = labelStyle)
                val anchor = vertex(i, 1.18f)
                val tx = (anchor.x - measured.size.width / 2f).coerceIn(2f, (size.width - measured.size.width - 2f).coerceAtLeast(2f))
                val ty = (anchor.y - measured.size.height / 2f).coerceIn(2f, (size.height - measured.size.height - 2f).coerceAtLeast(2f))
                drawText(measured, topLeft = Offset(tx, ty))
            }

            // Data polygons
            chart.series.forEachIndexed { sIdx, ser ->
                val color = seriesColors[sIdx]
                val pts = List(axisCount) { i ->
                    val v = ser.values.getOrNull(i)?.takeIf { it.isFinite() } ?: 0.0
                    vertex(i, (v / maxVal).toFloat().coerceIn(0f, 1f))
                }
                val poly = Path().apply {
                    pts.forEachIndexed { i, pt -> if (i == 0) moveTo(pt.x, pt.y) else lineTo(pt.x, pt.y) }
                    close()
                }
                drawPath(poly, color = color.copy(alpha = 0.20f))
                drawPath(
                    poly,
                    color = color,
                    style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                )
                pts.forEach { pt ->
                    drawCircle(color = scheme.surface, radius = 3.5.dp.toPx(), center = pt)
                    drawCircle(color = color, radius = 2.3.dp.toPx(), center = pt)
                }
            }
        }
        if (chart.series.any { it.name.isNotBlank() }) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                chart.series.forEachIndexed { idx, s ->
                    if (s.name.isBlank()) return@forEachIndexed
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        Box(Modifier.size(8.dp).clip(CircleShape).background(seriesColors[idx]))
                        Text(s.name, style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}
