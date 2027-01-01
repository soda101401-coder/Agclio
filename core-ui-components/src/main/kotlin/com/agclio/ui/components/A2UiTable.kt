package com.agclio.ui.components

import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsHairlineDivider
import com.agclio.ui.designsystem.DsProgress
import com.agclio.ui.designsystem.dsGroupedCardColor
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal fun estimateTableTextWidthDp(text: String): Float {
    var width = 0f
    for (ch in text) {
        width += when {
            ch.code > 0x2E80 -> 12.5f
            ch.isWhitespace() -> 4f
            ch in 'A'..'Z' -> 7.4f
            else -> 6.5f
        }
    }
    return width
}

internal fun computeResponsiveColumnWidths(
    naturalWidths: List<Float>,
    minWidths: List<Float>,
    availableWidthDp: Float,
    fitToViewport: Boolean
): List<Float> {
    if (naturalWidths.isEmpty()) return emptyList()
    if (availableWidthDp <= 0f || !availableWidthDp.isFinite()) return naturalWidths
    val totalNatural = naturalWidths.sum()
    if (totalNatural <= 0f) return List(naturalWidths.size) { availableWidthDp / naturalWidths.size }

    if (totalNatural <= availableWidthDp) {
        val extra = availableWidthDp - totalNatural
        return naturalWidths.map { w -> w + extra * (w / totalNatural) }
    }

    if (!fitToViewport) return naturalWidths

    // Fit <=3 columns cleanly into phone width without horizontal scrolling.
    val floors = minWidths.mapIndexed { i, m -> m.coerceAtMost(availableWidthDp / naturalWidths.size) }
    val floorSum = floors.sum()
    if (floorSum >= availableWidthDp) {
        val scale = availableWidthDp / floorSum
        return floors.map { it * scale }
    }
    val remaining = availableWidthDp - floorSum
    val cappedWeights = naturalWidths.mapIndexed { i, w ->
        val excess = (w - floors[i]).coerceAtLeast(0f)
        // Dampen extreme single-column lengths so short label columns don't get crushed.
        kotlin.math.sqrt(excess.toDouble()).toFloat().coerceAtLeast(0.5f)
    }
    val weightSum = cappedWeights.sum().coerceAtLeast(1f)
    return floors.mapIndexed { i, f -> f + remaining * (cappedWeights[i] / weightSum) }
}

/** Native table rendered directly as the card (no nested box); full-bleed when it is the only block. */
@Composable
internal fun A2UiTableView(
    node: A2UiNode.Table,
    fullBleedCard: Boolean = false,
    title: String? = null,
    subtitle: String? = null
) {
    val columnCount = maxOf(node.columns.size, node.rows.maxOfOrNull { it.size } ?: 0)
    if (columnCount == 0) return
    val scheme = MaterialTheme.colorScheme
    val hasHeader = !title.isNullOrBlank() || !subtitle.isNullOrBlank()
    Column(modifier = Modifier.fillMaxWidth()) {
        if (hasHeader) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        horizontal = if (fullBleedCard) 16.dp else 4.dp,
                        vertical = if (fullBleedCard) 13.dp else 8.dp
                    ),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                if (!title.isNullOrBlank()) {
                    Text(
                        text = title,
                        fontSize = 16.sp,
                        lineHeight = 21.sp,
                        letterSpacing = (-0.2).sp,
                        fontWeight = FontWeight.SemiBold,
                        color = scheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        color = scheme.onSurfaceVariant
                    )
                }
            }
            if (fullBleedCard) {
                DsHairlineDivider(color = scheme.outlineVariant.copy(alpha = 0.35f))
            }
        }
        A2UiRichTableView(node, columnCount, fullBleedCard = fullBleedCard)
        node.caption?.takeIf { it.isNotBlank() }?.let { caption ->
            if (fullBleedCard) {
                DsHairlineDivider()
                Text(
                    text = caption,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
                )
            } else {
                Spacer(Modifier.height(AgclioDesign.spacing.xs))
                Text(
                    text = caption,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

private fun extractSortNumber(text: String): Double? {
    val cleaned = text.replace(",", "").trim()
    val match = Regex("[-−+]?\\d+(?:\\.\\d+)?").find(cleaned) ?: return null
    return match.value.replace('−', '-').toDoubleOrNull()
}

@Composable
private fun A2UiRichTableView(node: A2UiNode.Table, columnCount: Int, fullBleedCard: Boolean = false) {
    val scheme = MaterialTheme.colorScheme
    val sourceRows = remember(node) {
        if (node.richRows.isNotEmpty()) node.richRows
        else node.rows.map { r -> r.map { A2UiTableCell(it) } }
    }
    var sortCol by remember(node) { mutableIntStateOf(-1) }
    var sortAsc by remember(node) { mutableStateOf(false) }

    val displayRows = remember(sourceRows, sortCol, sortAsc) {
        if (sortCol !in 0 until columnCount) return@remember sourceRows
        sourceRows.sortedWith { a, b ->
            val ca = a.getOrNull(sortCol)
            val cb = b.getOrNull(sortCol)
            val na = ca?.progress ?: ca?.sparkline?.lastOrNull() ?: ca?.displayText?.let(::extractSortNumber)
            val nb = cb?.progress ?: cb?.sparkline?.lastOrNull() ?: cb?.displayText?.let(::extractSortNumber)
            val cmp = if (na != null && nb != null) {
                na.compareTo(nb)
            } else {
                (ca?.displayText.orEmpty()).compareTo(cb?.displayText.orEmpty(), ignoreCase = true)
            }
            if (sortAsc) cmp else -cmp
        }
    }

    val colRightAligned = remember(sourceRows, columnCount) {
        List(columnCount) { c ->
            sourceRows.any { cell ->
                val item = cell.getOrNull(c)
                item?.numeric == true || item?.progress != null || (item?.sparkline?.size ?: 0) >= 2
            }
        }
    }
    val fontScale = LocalDensity.current.fontScale.coerceAtLeast(1f)
    val colSpecs = remember(node.columns, node.sortable, sourceRows, columnCount, fontScale) {
        List(columnCount) { c ->
            val headerW = estimateTableTextWidthDp(node.columns.getOrNull(c).orEmpty()) + if (node.sortable) 16f else 0f
            val hasSpark = sourceRows.any { (it.getOrNull(c)?.sparkline?.size ?: 0) >= 2 }
            val hasProgress = sourceRows.any { it.getOrNull(c)?.progress != null }
            val hasDelta = sourceRows.any { it.getOrNull(c)?.delta != null }
            val hasBadge = sourceRows.any { it.getOrNull(c)?.badge != null }
            val maxContentW = sourceRows.maxOfOrNull { row ->
                val cell = row.getOrNull(c)
                val base = estimateTableTextWidthDp(cell?.displayText.orEmpty())
                val delta = cell?.delta?.let { estimateTableTextWidthDp(it) + 6f } ?: 0f
                val badgeExtra = if (cell?.badge != null) 22f else 0f
                base + delta + badgeExtra
            } ?: 0f
            val maxTextColDp = when {
                c == 0 && columnCount >= 3 -> 112f
                c == 0 -> 148f
                columnCount >= 4 -> 146f
                else -> 184f
            }
            val natural = when {
                hasSpark -> 82f
                hasProgress -> maxOf(108f, headerW + 18f)
                hasDelta -> maxOf(108f, maxContentW + 18f).coerceAtMost(156f)
                hasBadge -> maxOf(76f, maxContentW + 16f).coerceAtMost(124f)
                else -> (maxOf(headerW, maxContentW) + 14f).coerceIn(56f, maxTextColDp)
            }
            val minW = when {
                hasSpark -> 74f
                hasProgress -> 96f
                hasBadge -> 64f
                else -> (headerW + 12f).coerceIn(50f, if (c == 0) 88f else 92f)
            }
            (natural * fontScale) to (minW * fontScale)
        }
    }

    val chatStyle = LocalChatVisualStyle.current.tokens()
    val horizontalPadDp = if (fullBleedCard) 14.dp else 4.dp
    val colGapDp = if (columnCount >= 4) 10.dp else 12.dp
    val headerVertPad = if (fullBleedCard) 10.dp else 8.dp
    val rowVertPad = if (fullBleedCard) 10.dp else 9.dp
    val headerFillAlpha = chatStyle?.tableHeaderFill ?: if (fullBleedCard) 0.32f else 0f
    val stripeAlpha = chatStyle?.tableStripe ?: 0f
    val fadeSurfaceColor = if (fullBleedCard) dsGroupedCardColor() else scheme.surface

    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val outerWidthDp = maxWidth.value
        val hasBounded = maxWidth != androidx.compose.ui.unit.Dp.Infinity &&
            maxWidth != androidx.compose.ui.unit.Dp.Unspecified &&
            outerWidthDp > 0f
        val chromeWidthDp = horizontalPadDp.value * 2f + colGapDp.value * (columnCount - 1).coerceAtLeast(0)
        val innerAvailableDp = (outerWidthDp - chromeWidthDp).coerceAtLeast(0f)
        val minTotalWidth = colSpecs.sumOf { it.second.toDouble() }
        val fitToViewport = hasBounded && columnCount <= 4 &&
            minTotalWidth <= innerAvailableDp &&
            (columnCount <= 3 || innerAvailableDp / columnCount >= 66f)
        val finalWidths = remember(colSpecs, innerAvailableDp, fitToViewport, hasBounded) {
            computeResponsiveColumnWidths(
                naturalWidths = colSpecs.map { it.first },
                minWidths = colSpecs.map { it.second },
                availableWidthDp = if (hasBounded) innerAvailableDp else 0f,
                fitToViewport = fitToViewport
            ).map { it.dp }
        }
        val totalTableWidth = (finalWidths.sumOf { it.value.toDouble() } + chromeWidthDp).dp
        val needsHorizontalScroll = !fitToViewport &&
            hasBounded &&
            (innerAvailableDp <= 0f || finalWidths.sumOf { it.value.toDouble() } > innerAvailableDp + 1.0)
        val hScrollState = rememberScrollState()
        val tableMod = if (needsHorizontalScroll) {
            Modifier.horizontalScroll(hScrollState)
        } else {
            Modifier.fillMaxWidth()
        }
        // HorizontalDivider / fillMaxWidth() collapses to 0dp inside horizontalScroll's
        // unbounded width constraints unless given the explicit table width.
        val rowWidthMod = if (needsHorizontalScroll) {
            Modifier.width(totalTableWidth)
        } else {
            Modifier.fillMaxWidth()
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .drawWithContent {
                    drawContent()
                    if (needsHorizontalScroll) {
                        val fadeW = 22.dp.toPx().coerceAtMost(size.width * 0.12f)
                        if (hScrollState.canScrollForward && fadeW > 1f) {
                            drawRect(
                                brush = Brush.horizontalGradient(
                                    colors = listOf(Color.Transparent, fadeSurfaceColor.copy(alpha = 0.92f)),
                                    startX = size.width - fadeW,
                                    endX = size.width
                                ),
                                topLeft = Offset(size.width - fadeW, 0f),
                                size = Size(fadeW, size.height)
                            )
                        }
                        if (hScrollState.canScrollBackward && fadeW > 1f) {
                            drawRect(
                                brush = Brush.horizontalGradient(
                                    colors = listOf(fadeSurfaceColor.copy(alpha = 0.92f), Color.Transparent),
                                    startX = 0f,
                                    endX = fadeW
                                ),
                                topLeft = Offset.Zero,
                                size = Size(fadeW, size.height)
                            )
                        }
                    }
                }
        ) {
            Column(modifier = tableMod) {
                if (node.columns.isNotEmpty()) {
                    Row(
                        modifier = rowWidthMod
                            .background(if (headerFillAlpha > 0f) scheme.surfaceVariant.copy(alpha = headerFillAlpha) else Color.Transparent)
                            .padding(horizontal = horizontalPadDp, vertical = headerVertPad),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(colGapDp)
                    ) {
                        for (c in 0 until columnCount) {
                            val titleText = node.columns.getOrNull(c).orEmpty()
                            val right = colRightAligned[c]
                            val sortMark = when {
                                !node.sortable -> ""
                                sortCol == c && sortAsc -> " ▲"
                                sortCol == c && !sortAsc -> " ▼"
                                else -> " ⇅"
                            }
                            Box(
                                modifier = Modifier
                                    .width(finalWidths[c])
                                    .let { m ->
                                        if (node.sortable) {
                                            m.clickable(
                                                interactionSource = remember { MutableInteractionSource() },
                                                indication = null
                                            ) {
                                                if (sortCol == c) sortAsc = !sortAsc
                                                else {
                                                    sortCol = c
                                                    sortAsc = false
                                                }
                                            }
                                        } else m
                                    },
                                contentAlignment = if (right) Alignment.CenterEnd else Alignment.CenterStart
                            ) {
                                Text(
                                    text = titleText + sortMark,
                                    style = MaterialTheme.typography.labelSmall.copy(lineHeight = 15.sp),
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (sortCol == c) scheme.primary else scheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    textAlign = if (right) TextAlign.End else TextAlign.Start
                                )
                            }
                        }
                    }
                    DsHairlineDivider(
                        modifier = rowWidthMod,
                        color = scheme.outlineVariant.copy(alpha = 0.45f)
                    )
                }

                displayRows.forEachIndexed { rIdx, row ->
                    if (rIdx > 0) {
                        DsHairlineDivider(
                            modifier = rowWidthMod,
                            color = scheme.outlineVariant.copy(alpha = 0.28f)
                        )
                    }
                    val rowBg = if (stripeAlpha > 0f && rIdx % 2 == 1) {
                        scheme.surfaceVariant.copy(alpha = stripeAlpha)
                    } else {
                        Color.Transparent
                    }
                    Row(
                        modifier = rowWidthMod
                            .background(rowBg)
                            .padding(horizontal = horizontalPadDp, vertical = rowVertPad),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(colGapDp)
                    ) {
                        for (c in 0 until columnCount) {
                            val cell = row.getOrNull(c) ?: A2UiTableCell("")
                            val right = colRightAligned[c] || cell.numeric
                            Box(
                                modifier = Modifier.width(finalWidths[c]),
                                contentAlignment = if (right) Alignment.CenterEnd else Alignment.CenterStart
                            ) {
                                A2UiRichTableCellView(
                                    cell = cell,
                                    firstCol = c == 0,
                                    rightAligned = right,
                                    accentDotColor = null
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
private fun A2UiRichTableCellView(
    cell: A2UiTableCell,
    firstCol: Boolean,
    rightAligned: Boolean = false,
    accentDotColor: Color? = null
) {
    val scheme = MaterialTheme.colorScheme
    when {
        cell.sparkline.size >= 2 -> {
            val lineColor = if (cell.tone != A2UiTone.DEFAULT) toneAccentColor(cell.tone) else scheme.primary
            Canvas(modifier = Modifier.width(64.dp).height(20.dp)) {
                val minV = cell.sparkline.minOrNull() ?: 0.0
                val maxV = cell.sparkline.maxOrNull() ?: 1.0
                val span = (maxV - minV).takeIf { it > 0.0 } ?: 1.0
                val pad = 2.dp.toPx()
                val w = (size.width - pad * 2).coerceAtLeast(1f)
                val h = (size.height - pad * 2).coerceAtLeast(1f)
                val path = Path()
                var lastPt = Offset.Zero
                cell.sparkline.forEachIndexed { idx, v ->
                    val x = pad + (idx.toFloat() / (cell.sparkline.size - 1)) * w
                    val y = pad + h * (1f - ((v - minV) / span).toFloat().coerceIn(0f, 1f))
                    val pt = Offset(x, y)
                    if (idx == 0) path.moveTo(pt.x, pt.y) else path.lineTo(pt.x, pt.y)
                    lastPt = pt
                }
                drawPath(
                    path = path,
                    color = lineColor,
                    style = Stroke(width = 1.8.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                )
                drawCircle(color = lineColor, radius = 2.4.dp.toPx(), center = lastPt)
            }
        }
        cell.badge != null -> {
            val fg = toneForegroundColor(cell.tone)
            val bg = toneContainerColor(cell.tone)
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(AgclioDesign.radii.pill))
                    .background(bg)
                    .padding(horizontal = 8.dp, vertical = 2.5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Box(Modifier.size(6.dp).clip(CircleShape).background(fg))
                Text(
                    text = cell.badge,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = fg,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        cell.progress != null -> {
            val frac = (cell.progress / cell.progressMax).toFloat().coerceIn(0f, 1f)
            val barColor = if (cell.tone != A2UiTone.DEFAULT) toneAccentColor(cell.tone) else scheme.primary
            val label = cell.text.ifBlank { "${formatNumber(frac.toDouble() * 100)}%" }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                    color = scheme.onSurface,
                    maxLines = 1
                )
                DsProgress(frac, Modifier.width(42.dp), color = barColor)
            }
        }
        else -> {
            Row(
                verticalAlignment = if (accentDotColor != null) Alignment.Top else Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp)
            ) {
                if (accentDotColor != null) {
                    Box(
                        modifier = Modifier
                            .padding(top = 6.dp)
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(accentDotColor)
                    )
                }
                Text(
                    text = cell.text,
                    style = MaterialTheme.typography.bodySmall.copy(
                        lineHeight = 19.sp,
                        fontFeatureSettings = if (cell.numeric) "tnum" else null
                    ),
                    fontWeight = if (firstCol) FontWeight.SemiBold else FontWeight.Normal,
                    color = when {
                        cell.tone != A2UiTone.DEFAULT -> toneForegroundColor(cell.tone)
                        firstCol -> scheme.onSurface
                        else -> scheme.onSurface.copy(alpha = 0.88f)
                    },
                    textAlign = if (rightAligned) TextAlign.End else TextAlign.Start
                )
                cell.delta?.takeIf { it.isNotBlank() }?.let { d ->
                    val dTone = cell.deltaTone ?: A2UiTone.DEFAULT
                    Text(
                        text = d,
                        style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                        fontWeight = FontWeight.SemiBold,
                        color = toneForegroundColor(dTone),
                        maxLines = 1
                    )
                }
            }
        }
    }
}
