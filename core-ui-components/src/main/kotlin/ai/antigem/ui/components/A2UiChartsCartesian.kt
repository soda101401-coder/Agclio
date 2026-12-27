package ai.antigem.ui.components

import ai.antigem.theme.AgclioDesign
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.max

@Composable
internal fun A2UiCartesianChartView(
    chart: A2UiNode.BarChart,
    isLineOrArea: Boolean
) {
    val scheme = MaterialTheme.colorScheme
    val palette = chartPalette()
    val textMeasurer = rememberTextMeasurer()
    val seriesColors = chart.series.mapIndexed { idx, s ->
        chartSeriesColor(s.tone, idx, palette)
    }
    val rawMax = chart.series.asSequence().flatMap { it.values.asSequence() }.filter { it.isFinite() }.maxOrNull() ?: 1.0
    val niceMax = computeNiceCeiling(max(rawMax, 1.0))
    val gridColor = scheme.outlineVariant.copy(alpha = 0.26f)
    val baselineColor = scheme.outlineVariant.copy(alpha = 0.65f)
    val crosshairColor = scheme.onSurface.copy(alpha = 0.24f)
    val surfaceBg = scheme.surface
    val barValueLabelStyle = TextStyle(
        fontSize = 11.sp,
        fontWeight = FontWeight.Medium,
        color = scheme.onSurface,
        fontFeatureSettings = "tnum"
    )
    val catCount = chart.categories.size.coerceAtLeast(1)
    val showLegend = chart.series.size > 1 && chart.series.any { it.name.isNotBlank() }

    var selectedIndex by remember(chart) {
        mutableIntStateOf(if (isLineOrArea && catCount > 0) catCount - 1 else -1)
    }
    var focusedSeriesIndex by remember(chart) { mutableIntStateOf(-1) }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (!chart.title.isNullOrBlank()) {
            Text(
                text = chart.title,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Medium,
                color = scheme.onSurfaceVariant
            )
        }

        // ChatGPT-style active readout with vertical accent bar
        if (selectedIndex in 0 until catCount) {
            val cat = chart.categories[selectedIndex]
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Bottom
            ) {
                Row(
                    modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    chart.series.forEachIndexed { sIdx, s ->
                        val v = s.values.getOrNull(selectedIndex)?.takeIf { it.isFinite() }
                        if (v != null) {
                            val isFocused = focusedSeriesIndex == sIdx
                            val isFaded = focusedSeriesIndex != -1 && !isFocused
                            Row(
                                modifier = Modifier
                                    .alpha(if (isFaded) 0.34f else 1f)
                                    .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                                    .clickable(enabled = showLegend) {
                                        focusedSeriesIndex = if (isFocused) -1 else sIdx
                                    }
                                    .padding(horizontal = 2.dp, vertical = 1.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .width(3.dp)
                                        .height(30.dp)
                                        .clip(RoundedCornerShape(AgclioDesign.radii.pill))
                                        .background(seriesColors[sIdx])
                                )
                                Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                    if (s.name.isNotBlank()) {
                                        Text(
                                            text = s.name,
                                            fontSize = 11.5.sp,
                                            color = scheme.onSurfaceVariant,
                                            maxLines = 1
                                        )
                                    }
                                    Text(
                                        text = formatNumber(v),
                                        fontSize = 19.sp,
                                        letterSpacing = (-0.3).sp,
                                        fontWeight = FontWeight.Bold,
                                        color = scheme.onSurface,
                                        style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"),
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                    }
                }
                Text(
                    text = cat,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = scheme.onSurface,
                    maxLines = 1,
                    modifier = Modifier.padding(start = 8.dp)
                )
            }
        } else if (showLegend) {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                verticalAlignment = Alignment.CenterVertically
            ) {
                chart.series.forEachIndexed { idx, s ->
                    if (s.name.isNotBlank()) {
                        val isFocused = focusedSeriesIndex == idx
                        val isFaded = focusedSeriesIndex != -1 && !isFocused
                        val pillShape = RoundedCornerShape(AgclioDesign.radii.pill)
                        Row(
                            modifier = Modifier
                                .alpha(if (isFaded) 0.36f else 1f)
                                .clip(pillShape)
                                .background(
                                    if (isFocused) scheme.surfaceContainerHigh else androidx.compose.ui.graphics.Color.Transparent
                                )
                                .clickable {
                                    focusedSeriesIndex = if (isFocused) -1 else idx
                                }
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(seriesColors[idx])
                            )
                            Text(
                                text = s.name,
                                fontSize = 12.sp,
                                fontWeight = if (isFocused) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (isFocused) scheme.onSurface else scheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }

        // Chart body: minimal Y-axis ticks + crisp vector Canvas
        val ticks = listOf(niceMax, niceMax * 0.5, 0.0)
        Row(
            modifier = Modifier.fillMaxWidth().height(172.dp),
            verticalAlignment = Alignment.Bottom
        ) {
            Column(
                modifier = Modifier.width(34.dp).fillMaxHeight(),
                verticalArrangement = Arrangement.SpaceBetween,
                horizontalAlignment = Alignment.End
            ) {
                ticks.forEach { t ->
                    Text(
                        text = formatNumber(t),
                        fontSize = 11.sp,
                        color = scheme.onSurfaceVariant.copy(alpha = 0.65f),
                        style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                        maxLines = 1
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .pointerInput(catCount) {
                        detectTapGestures { offset ->
                            val idx = ((offset.x / size.width.coerceAtLeast(1)) * catCount)
                                .toInt()
                                .coerceIn(0, catCount - 1)
                            selectedIndex = if (!isLineOrArea && selectedIndex == idx) -1 else idx
                        }
                    }
                    .pointerInput(catCount) {
                        detectHorizontalDragGestures(
                            onDragEnd = { },
                            onHorizontalDrag = { change, _ ->
                                val idx = ((change.position.x / size.width.coerceAtLeast(1)) * catCount)
                                    .toInt()
                                    .coerceIn(0, catCount - 1)
                                selectedIndex = idx
                            }
                        )
                    }
            ) {
                Canvas(modifier = Modifier.matchParentSize()) {
                    val showBarTopLabels = !isLineOrArea && chart.series.size == 1 && catCount <= 8
                    val topPad = if (showBarTopLabels) 20.dp.toPx() else 8.dp.toPx()
                    val plotH = (size.height - topPad).coerceAtLeast(1f)
                    val steps = 2
                    val dashEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx()), 0f)
                    for (s in 0..steps) {
                        val y = topPad + plotH * (s.toFloat() / steps)
                        val isBaseline = s == steps
                        drawLine(
                            color = if (isBaseline) baselineColor else gridColor,
                            start = Offset(0f, y),
                            end = Offset(size.width, y),
                            strokeWidth = if (isBaseline) 1.dp.toPx() else 0.75.dp.toPx(),
                            pathEffect = if (isBaseline) null else dashEffect
                        )
                    }

                    val groupWidth = size.width / catCount
                    if (isLineOrArea && selectedIndex in 0 until catCount) {
                        val cx = selectedIndex * groupWidth + groupWidth / 2f
                        drawLine(
                            color = crosshairColor,
                            start = Offset(cx, topPad),
                            end = Offset(cx, topPad + plotH),
                            strokeWidth = 1.dp.toPx()
                        )
                    }

                    if (!isLineOrArea) {
                        val serCount = chart.series.size.coerceAtLeast(1)
                        val innerPadding = groupWidth * 0.16f
                        val usableGroup = (groupWidth - innerPadding * 2f).coerceAtLeast(8f)
                        val barGap = if (serCount > 1) 4.dp.toPx() else 0f
                        val maxBarW = if (serCount == 1 && catCount <= 5) 44.dp.toPx() else 34.dp.toPx()
                        val barWidth = ((usableGroup - barGap * (serCount - 1)) / serCount).coerceIn(8.dp.toPx(), maxBarW)
                        val totalBarsWidth = barWidth * serCount + barGap * (serCount - 1)
                        val cornerR = CornerRadius(8.dp.toPx(), 8.dp.toPx())

                        for (c in 0 until catCount) {
                            val groupStart = c * groupWidth + (groupWidth - totalBarsWidth) / 2f
                            val dimmed = selectedIndex != -1 && selectedIndex != c
                            for (s in 0 until serCount) {
                                val v = chart.series[s].values.getOrNull(c)?.takeIf { it.isFinite() } ?: continue
                                val fraction = (v / niceMax).toFloat().coerceIn(0f, 1f)
                                val barH = (plotH * fraction).coerceAtLeast(if (v > 0) 3.dp.toPx() else 0f)
                                if (barH <= 0f) continue
                                val left = groupStart + s * (barWidth + barGap)
                                val top = topPad + plotH - barH
                                val seriesDimmed = focusedSeriesIndex != -1 && focusedSeriesIndex != s
                                val barAlpha = when {
                                    seriesDimmed -> 0.18f
                                    dimmed -> 0.35f
                                    else -> 1f
                                }
                                val baseColor = seriesColors[s].copy(alpha = barAlpha)
                                val barPath = Path().apply {
                                    addRoundRect(
                                        RoundRect(
                                            rect = Rect(left, top, left + barWidth, topPad + plotH),
                                            topLeft = cornerR,
                                            topRight = cornerR,
                                            bottomRight = CornerRadius.Zero,
                                            bottomLeft = CornerRadius.Zero
                                        )
                                    )
                                }
                                drawPath(path = barPath, color = baseColor)
                                if (showBarTopLabels) {
                                    val labelLayout = textMeasurer.measure(
                                        text = formatNumber(v),
                                        style = barValueLabelStyle.copy(
                                            color = barValueLabelStyle.color.copy(alpha = if (dimmed) 0.38f else 0.92f)
                                        )
                                    )
                                    val labelX = (left + (barWidth - labelLayout.size.width) / 2f)
                                        .coerceIn(0f, (size.width - labelLayout.size.width).coerceAtLeast(0f))
                                    val labelY = (top - labelLayout.size.height - 4.dp.toPx()).coerceAtLeast(0f)
                                    drawText(
                                        textLayoutResult = labelLayout,
                                        topLeft = Offset(labelX, labelY)
                                    )
                                }
                            }
                        }
                    } else {
                        val isArea = chart.chartType == A2UiChartType.AREA
                        chart.series.forEachIndexed { sIdx, ser ->
                            val seriesDimmed = focusedSeriesIndex != -1 && focusedSeriesIndex != sIdx
                            val color = seriesColors[sIdx].copy(alpha = if (seriesDimmed) 0.22f else 1f)
                            val pts = mutableListOf<Pair<Int, Offset>>()
                            for (c in 0 until catCount) {
                                val v = ser.values.getOrNull(c)?.takeIf { it.isFinite() } ?: continue
                                val x = c * groupWidth + groupWidth / 2f
                                val y = topPad + plotH * (1f - (v / niceMax).toFloat().coerceIn(0f, 1f))
                                pts += c to Offset(x, y)
                            }
                            if (pts.isEmpty()) return@forEachIndexed

                            val linePath = buildMonotoneSplinePath(pts.map { it.second }, topPad, topPad + plotH)

                            if (pts.size >= 2) {
                                if (isArea) {
                                    val fillPath = Path().apply {
                                        addPath(linePath)
                                        lineTo(pts.last().second.x, topPad + plotH)
                                        lineTo(pts.first().second.x, topPad + plotH)
                                        close()
                                    }
                                    drawPath(
                                        path = fillPath,
                                        brush = Brush.verticalGradient(
                                            colors = listOf(color.copy(alpha = 0.16f), color.copy(alpha = 0.0f)),
                                            startY = topPad,
                                            endY = topPad + plotH
                                        )
                                    )
                                }
                                drawPath(
                                    path = linePath,
                                    color = color,
                                    style = Stroke(
                                        width = 2.2.dp.toPx(),
                                        cap = StrokeCap.Round,
                                        join = StrokeJoin.Round
                                    )
                                )
                            }

                            // Crisp single active dot (ChatGPT-style clean curve)
                            pts.firstOrNull { it.first == selectedIndex }?.let { (_, pt) ->
                                drawCircle(color = surfaceBg, radius = 5.5.dp.toPx(), center = pt)
                                drawCircle(color = color, radius = 3.8.dp.toPx(), center = pt)
                            }
                        }
                    }
                }
            }
        }

        // Category labels below X-axis
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 44.dp),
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
                        ) {
                            selectedIndex = if (!isLineOrArea && selectedIndex == idx) -1 else idx
                        }
                )
            }
        }
    }
}

/** Fritsch-Carlson monotone cubic spline for smooth, overshoot-free line/area charts. */
private fun buildMonotoneSplinePath(pts: List<Offset>, minY: Float, maxY: Float): Path {
    val path = Path()
    if (pts.isEmpty()) return path
    path.moveTo(pts.first().x, pts.first().y)
    val n = pts.size
    if (n == 2) {
        path.lineTo(pts[1].x, pts[1].y)
        return path
    }
    val dx = FloatArray(n - 1) { i -> (pts[i + 1].x - pts[i].x).coerceAtLeast(1e-3f) }
    val slope = FloatArray(n - 1) { i -> (pts[i + 1].y - pts[i].y) / dx[i] }
    val tangent = FloatArray(n)
    tangent[0] = slope[0]
    tangent[n - 1] = slope[n - 2]
    for (i in 1 until n - 1) {
        val sPrev = slope[i - 1]
        val sNext = slope[i]
        tangent[i] = if (sPrev * sNext <= 0f) 0f else (sPrev + sNext) * 0.5f
    }
    for (i in 0 until n - 1) {
        val m = slope[i]
        if (kotlin.math.abs(m) < 1e-6f) {
            tangent[i] = 0f
            tangent[i + 1] = 0f
        } else {
            val a = tangent[i] / m
            val b = tangent[i + 1] / m
            val h = kotlin.math.hypot(a.toDouble(), b.toDouble()).toFloat()
            if (h > 3f) {
                val scale = 3f / h
                tangent[i] = scale * a * m
                tangent[i + 1] = scale * b * m
            }
        }
    }
    for (i in 0 until n - 1) {
        val p0 = pts[i]
        val p1 = pts[i + 1]
        val step = dx[i] / 3f
        val c1y = (p0.y + tangent[i] * step).coerceIn(minY, maxY)
        val c2y = (p1.y - tangent[i + 1] * step).coerceIn(minY, maxY)
        path.cubicTo(p0.x + step, c1y, p1.x - step, c2y, p1.x, p1.y)
    }
    return path
}
