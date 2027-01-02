package com.agclio.ui.components

import com.agclio.core.resources.R
import com.agclio.theme.AgclioDesign
import com.agclio.theme.QuotaGreen
import com.agclio.theme.chatContentColors
import com.agclio.theme.isAppInDarkTheme
import com.agclio.ui.designsystem.DsHairlineDivider
import com.agclio.ui.designsystem.DsIconButton
import com.agclio.ui.designsystem.DsIconKind
import com.agclio.ui.designsystem.DsRoundedIcons
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Modern Markdown table aligned with [ChatStyle] presets:
 * - [ChatStyle.MINIMAL]: bare hairline table (ChatGPT / Primer style), no card box or toolbar.
 * - [ChatStyle.STANDARD]: soft 20dp rounded card (Apple HIG / Gemini style), generous padding.
 * - [ChatStyle.ENGINEERING]: compact technical grid with subtle corner copy action.
 */
@Composable
fun MarkdownTableView(
    table: MarkdownBlock.Table,
    modifier: Modifier = Modifier,
    literalCells: Boolean = false
) {
    val isDark = isAppInDarkTheme()
    val density = LocalDensity.current
    val scheme = MaterialTheme.colorScheme
    val style = LocalChatVisualStyle.current.tokens()
    val isBare = style?.bareTable ?: true
    val grid = style?.technicalGrid ?: false
    val cellVertPad = style?.tableCellPadding ?: 9.dp
    val cellHorizPad = if (isBare) 8.dp else 12.dp
    val gridWidth = if (grid) 1.dp else 0.dp

    val numCols = maxOf(
        table.headers.size,
        table.rows.maxOfOrNull { it.size } ?: 0,
        table.alignments.size
    )
    if (numCols == 0) return

    val normalizedHeaders = remember(table.headers, numCols) {
        if (table.headers.size < numCols) table.headers + List(numCols - table.headers.size) { "" }
        else table.headers.take(numCols)
    }
    val normalizedRows = remember(table.rows, numCols) {
        table.rows.map { row ->
            if (row.size < numCols) row + List(numCols - row.size) { "" }
            else row.take(numCols)
        }
    }

    val muted = LocalChatContentMuted.current
    val palette = chatContentColors()
    val inlinePillsEnabled = LocalMarkdownInlinePillsEnabled.current
    val syncTableCells = remember(
        normalizedHeaders, normalizedRows, isDark, palette, density, muted, literalCells, inlinePillsEnabled
    ) {
        if (literalCells) {
            normalizedHeaders.map { FormattedInlineResult(AnnotatedString(it), emptyMap()) } to
                normalizedRows.map { row -> row.map { FormattedInlineResult(AnnotatedString(it), emptyMap()) } }
        } else {
            val hList = ArrayList<FormattedInlineResult>(normalizedHeaders.size)
            var allHit = true
            for (header in normalizedHeaders) {
                val hit = MarkdownTextCache.peekOrPlain(
                    text = header, isStrikethrough = false, isDark = isDark, density = density,
                    hasCommitHandler = false, muted = muted, palette = palette, inlinePillsEnabled = inlinePillsEnabled
                )
                if (hit == null) { allHit = false; break }
                hList.add(hit)
            }
            if (!allHit) null else {
                val rList = ArrayList<List<FormattedInlineResult>>(normalizedRows.size)
                outer@ for (row in normalizedRows) {
                    val cells = ArrayList<FormattedInlineResult>(row.size)
                    for (cell in row) {
                        val hit = MarkdownTextCache.peekOrPlain(
                            text = cell, isStrikethrough = false, isDark = isDark, density = density,
                            hasCommitHandler = false, muted = muted, palette = palette, inlinePillsEnabled = inlinePillsEnabled
                        )
                        if (hit == null) { allHit = false; break@outer }
                        cells.add(hit)
                    }
                    rList.add(cells)
                }
                if (allHit) hList to rList else null
            }
        }
    }
    val (cachedHeaders, cachedRows) = syncTableCells ?: rememberAsyncTableCells(
        normalizedHeaders = normalizedHeaders,
        normalizedRows = normalizedRows,
        isDark = isDark,
        palette = palette,
        density = density,
        muted = muted,
        inlinePillsEnabled = inlinePillsEnabled,
    )

    val colSpecs = remember(normalizedHeaders, normalizedRows, numCols) {
        (0 until numCols).map { colIdx ->
            val headerW = estimateTableTextWidthDp(normalizedHeaders.getOrNull(colIdx).orEmpty())
            val maxRowW = normalizedRows.maxOfOrNull { estimateTableTextWidthDp(it.getOrNull(colIdx).orEmpty()) } ?: 0f
            val natural = (maxOf(headerW, maxRowW) + 24f).coerceIn(64f, 248f)
            val minW = (headerW + 22f).coerceIn(58f, 116f)
            natural to minW
        }
    }

    val containerShape = when {
        isBare -> RoundedCornerShape(0.dp)
        grid -> RoundedCornerShape(12.dp)
        else -> RoundedCornerShape(AgclioDesign.radii.lg)
    }
    val surfaceColor = when {
        isBare -> Color.Transparent
        grid -> scheme.surfaceContainerLow
        else -> scheme.surfaceContainerLow
    }
    val fadeBaseColor = if (isBare) scheme.background else surfaceColor
    val tableBorderAlpha = style?.tableBorderAlpha ?: 0f

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp)
            .clip(containerShape)
            .then(
                if (!isBare && tableBorderAlpha > 0f) Modifier.border(
                    BorderStroke(AgclioDesign.borders.hairline, scheme.onSurface.copy(alpha = tableBorderAlpha)),
                    containerShape
                ) else Modifier
            )
    ) {
        val availableWidthDp = maxWidth.value
        val hasBoundedWidth = maxWidth != androidx.compose.ui.unit.Dp.Infinity &&
            maxWidth != androidx.compose.ui.unit.Dp.Unspecified &&
            availableWidthDp > 0f
        val dividerTotalWidth = ((numCols - 1).coerceAtLeast(0) * gridWidth.value)
        val netAvailableWidth = (availableWidthDp - dividerTotalWidth).coerceAtLeast(0f)

        val finalWidths = remember(colSpecs, netAvailableWidth, hasBoundedWidth, numCols) {
            computeResponsiveColumnWidths(
                naturalWidths = colSpecs.map { it.first },
                minWidths = colSpecs.map { it.second },
                availableWidthDp = if (hasBoundedWidth) netAvailableWidth else 0f,
                fitToViewport = hasBoundedWidth && numCols <= 3
            ).map { it.dp }
        }
        val tableTotalWidth = remember(finalWidths, numCols, gridWidth) {
            finalWidths.fold(0.dp) { acc, dp -> acc + dp } + gridWidth * (numCols - 1).coerceAtLeast(0).toFloat()
        }

        val tableContext = LocalContext.current
        var tableCopied by remember(table) { mutableStateOf(false) }
        LaunchedEffect(tableCopied) {
            if (tableCopied) {
                delay(1800)
                tableCopied = false
            }
        }

        val scrollState = rememberScrollState()
        val dividerColor = scheme.onSurface.copy(alpha = if (isDark) (if (grid) 0.14f else 0.12f) else (if (grid) 0.11f else 0.09f))
        val rowDividerColor = scheme.onSurface.copy(alpha = if (isDark) (if (grid) 0.10f else 0.08f) else (if (grid) 0.08f else 0.06f))
        val headerFillAlpha = style?.tableHeaderFill ?: 0f
        val stripeAlpha = style?.tableStripe ?: 0f
        val cellFontSize = if (grid) 12.8.sp else 13.5.sp
        val cellLineHeight = if (grid) 18.5.sp else 20.sp

        ColorDetailSheetHost {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(surfaceColor)
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                if (grid) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(
                                if (headerFillAlpha > 0f) scheme.surfaceVariant.copy(alpha = headerFillAlpha)
                                else Color.Transparent
                            )
                            .padding(start = 12.dp, end = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "${table.headers.size} × ${table.rows.size}",
                            style = MaterialTheme.typography.labelSmall,
                            color = scheme.onSurfaceVariant.copy(alpha = 0.72f),
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                        )
                        DsIconButton(
                            onClick = {
                                copyTableToClipboard(tableContext, table, label = "Table")
                                tableCopied = true
                                AppToastHelper.showToast(
                                    tableContext.getString(R.string.code_block_copied),
                                    ChatToastType.SUCCESS
                                )
                            },
                            label = stringResource(R.string.copy_text),
                            icon = if (tableCopied) DsRoundedIcons.Check else DsIconKind.Copy.vector,
                            tint = if (tableCopied) QuotaGreen else scheme.onSurfaceVariant.copy(alpha = 0.78f),
                            iconSize = AgclioDesign.iconSizes.xs,
                        )
                    }
                    DsHairlineDivider(color = dividerColor)
                }
            Box(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier
                        .horizontalScroll(scrollState)
                        .width(tableTotalWidth)
                ) {
                    if (table.headers.isNotEmpty()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .then(if (grid) Modifier.height(IntrinsicSize.Min) else Modifier)
                                .background(
                                    if (headerFillAlpha > 0f) scheme.surfaceVariant.copy(alpha = headerFillAlpha)
                                    else Color.Transparent
                                )
                        ) {
                            cachedHeaders.forEachIndexed { colIdx, headerResult ->
                                if (grid && colIdx > 0) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxHeight()
                                            .width(1.dp)
                                            .background(dividerColor)
                                    )
                                }
                                val colWidth = finalWidths.getOrElse(colIdx) { 100.dp }
                                val textAlign = tableAlignmentToTextAlign(table.alignments.getOrElse(colIdx) { TableAlignment.LEFT })
                                val startPad = if (isBare && colIdx == 0) 2.dp else cellHorizPad
                                Box(
                                    modifier = Modifier
                                        .width(colWidth)
                                        .then(if (grid) Modifier.fillMaxHeight() else Modifier)
                                        .padding(start = startPad, end = cellHorizPad, top = cellVertPad, bottom = cellVertPad),
                                    contentAlignment = Alignment.TopStart
                                ) {
                                    Text(
                                        text = headerResult.annotatedString,
                                        inlineContent = headerResult.inlineContent,
                                        modifier = Modifier.fillMaxWidth(),
                                        style = TextStyle(
                                            fontWeight = FontWeight.SemiBold,
                                            fontSize = 12.2.sp,
                                            lineHeight = 17.sp,
                                            color = scheme.onSurfaceVariant,
                                            textAlign = textAlign
                                        )
                                    )
                                }
                            }
                        }
                        DsHairlineDivider(color = dividerColor)
                    }

                    cachedRows.forEachIndexed { rowIdx, rowCells ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .then(if (grid) Modifier.height(IntrinsicSize.Min) else Modifier)
                                .background(
                                    if (stripeAlpha > 0f && rowIdx % 2 == 1) scheme.surfaceVariant.copy(alpha = stripeAlpha)
                                    else Color.Transparent
                                )
                        ) {
                            rowCells.forEachIndexed { colIdx, cellResult ->
                                if (grid && colIdx > 0) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxHeight()
                                            .width(1.dp)
                                            .background(rowDividerColor)
                                    )
                                }
                                val colWidth = finalWidths.getOrElse(colIdx) { 100.dp }
                                val textAlign = tableAlignmentToTextAlign(table.alignments.getOrElse(colIdx) { TableAlignment.LEFT })
                                val startPad = if (isBare && colIdx == 0) 2.dp else cellHorizPad
                                Box(
                                    modifier = Modifier
                                        .width(colWidth)
                                        .then(if (grid) Modifier.fillMaxHeight() else Modifier)
                                        .padding(start = startPad, end = cellHorizPad, top = cellVertPad, bottom = cellVertPad),
                                    contentAlignment = Alignment.TopStart
                                ) {
                                    Text(
                                        text = cellResult.annotatedString,
                                        inlineContent = cellResult.inlineContent,
                                        modifier = Modifier.fillMaxWidth(),
                                        style = TextStyle(
                                            fontSize = cellFontSize,
                                            lineHeight = cellLineHeight,
                                            color = scheme.onSurface,
                                            textAlign = textAlign
                                        )
                                    )
                                }
                            }
                        }
                        if (rowIdx < cachedRows.size - 1) {
                            DsHairlineDivider(color = rowDividerColor)
                        }
                    }
                }

                Box(
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .matchParentSize()
                ) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            .fillMaxHeight()
                            .width(24.dp)
                            .graphicsLayer {
                                alpha = if (scrollState.value > 2) 1f else 0f
                            }
                            .background(
                                Brush.horizontalGradient(
                                    listOf(fadeBaseColor.copy(alpha = 0.95f), Color.Transparent)
                                )
                            )
                    )
                }
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .matchParentSize()
                ) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .fillMaxHeight()
                            .width(24.dp)
                            .graphicsLayer {
                                alpha = if (scrollState.maxValue > 2 && scrollState.value < scrollState.maxValue - 2) 1f else 0f
                            }
                            .background(
                                Brush.horizontalGradient(
                                    listOf(Color.Transparent, fadeBaseColor.copy(alpha = 0.95f))
                                )
                            )
                    )
                }

            }
            }
        }
        }
    }
}

private fun tableAlignmentToTextAlign(alignment: TableAlignment): TextAlign = when (alignment) {
    TableAlignment.CENTER -> TextAlign.Center
    TableAlignment.RIGHT -> TextAlign.End
    TableAlignment.LEFT -> TextAlign.Start
}

@Composable
private fun rememberAsyncTableCells(
    normalizedHeaders: List<String>,
    normalizedRows: List<List<String>>,
    isDark: Boolean,
    palette: com.agclio.theme.ChatContentColors,
    density: androidx.compose.ui.unit.Density,
    muted: Boolean,
    inlinePillsEnabled: Boolean,
): Pair<List<FormattedInlineResult>, List<List<FormattedInlineResult>>> {
    val result by produceState(
        initialValue = remember(normalizedHeaders, normalizedRows) {
            normalizedHeaders.map { FormattedInlineResult(AnnotatedString(it), emptyMap()) } to
                normalizedRows.map { row -> row.map { FormattedInlineResult(AnnotatedString(it), emptyMap()) } }
        },
        normalizedHeaders, normalizedRows, isDark, palette, density, muted, inlinePillsEnabled
    ) {
        value = withContext(Dispatchers.Default) {
            val h = normalizedHeaders.map { header ->
                MarkdownTextCache.getOrCompute(
                    text = header, isStrikethrough = false, isDark = isDark, density = density,
                    fileLinkHandler = null, muted = muted, palette = palette, inlinePillsEnabled = inlinePillsEnabled
                )
            }
            val r = normalizedRows.map { row ->
                row.map { cell ->
                    MarkdownTextCache.getOrCompute(
                        text = cell, isStrikethrough = false, isDark = isDark, density = density,
                        fileLinkHandler = null, muted = muted, palette = palette, inlinePillsEnabled = inlinePillsEnabled
                    )
                }
            }
            h to r
        }
    }
    return result
}
