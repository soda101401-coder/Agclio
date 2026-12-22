package ai.antigem.ui.dsh

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource

import ai.antigem.domain.model.AgentKind
import ai.antigem.protocol.dsh.DshToolTimingRow
import ai.antigem.protocol.dsh.DshTrajectoryKind
import ai.antigem.protocol.dsh.DshTrajectoryRecord
import ai.antigem.protocol.dsh.DshTrajectorySnapshot
import ai.antigem.protocol.dsh.DshTurnLedgerRow
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.agents.AgentSheetHeader
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsMetricTile
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSegmentedContent
import ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSearchField
import ai.antigem.ui.designsystem.dsGroupedCanvasColor
import ai.antigem.ui.designsystem.dsSoftSelectedFill
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ai.antigem.ui.designsystem.DsSpacedColumn

/**
 * Interactive inspector for DeepSeek Harness (`ui-trajectory`):
 * - Tab 1: Execution Trajectory (3-lane duration overview, search/kind filter, expandable turn records)
 * - Tab 2: Timing & Token Ledger (model vs. tool time split, TTFT, tok/s, cache hit ratio, per-turn & per-tool breakdown)
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DshTrajectoryDialog(
    snapshot: DshTrajectorySnapshot,
    onDismiss: () -> Unit
) {
    var activeTab by remember { mutableStateOf("trajectory") }
    var searchQuery by remember { mutableStateOf("") }
    var kindFilter by remember { mutableStateOf("all") }
    var expandedSeq by remember { mutableStateOf<Int?>(null) }

    val trajectoryLabel = stringResource(R.string.agclio_dsh_trajectory_trace)
    val timingLabel = stringResource(R.string.agclio_dsh_trajectory_timing)
    val tabs = remember(trajectoryLabel, timingLabel) {
        listOf(
            DsSegmentOption("trajectory", trajectoryLabel),
            DsSegmentOption("ledger", timingLabel)
        )
    }

    DsBottomSheet(
        onDismiss = onDismiss,
        skipPartiallyExpanded = true
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AgclioDesign.spacing.lg)
                .padding(bottom = AgclioDesign.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
        ) {
            AgentSheetHeader(
                agent = AgentKind.DSH,
                title = stringResource(R.string.agclio_dsh_trajectory_screen_title),
                detail = if (snapshot.isEmpty) stringResource(R.string.agclio_dsh_trajectory_empty) else stringResource(R.string.agclio_dsh_trajectory_records, snapshot.records.size)
            )

            DsAdaptiveSlidingSelector(
                options = tabs,
                selected = activeTab,
                onSelect = { activeTab = it },
                style = DsSlidingSelectorStyle.HighContrast,
                modifier = Modifier.fillMaxWidth()
            )

            if (snapshot.isEmpty) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = AgclioDesign.spacing.xl),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = stringResource(R.string.agclio_dsh_trajectory_empty_hint),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                DsSegmentedContent(
                    selected = activeTab,
                    indexOf = { if (it == "trajectory") 0 else 1 },
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false),
                    label = "dsh_trajectory_tab"
                ) { tab ->
                    if (tab == "trajectory") {
                        TrajectoryTabContent(
                            snapshot = snapshot,
                            searchQuery = searchQuery,
                            onSearchChange = { searchQuery = it },
                            kindFilter = kindFilter,
                            onKindFilterChange = { kindFilter = it },
                            expandedSeq = expandedSeq,
                            onToggleExpand = { seq ->
                                expandedSeq = if (expandedSeq == seq) null else seq
                            }
                        )
                    } else {
                        TimingLedgerTabContent(snapshot = snapshot)
                    }
                }
            }
        }
    }
}

private data class TrajectoryViewData(
    val modelCount: Int,
    val toolCount: Int,
    val errorCount: Int,
    val grouped: Map<Int, List<DshTrajectoryRecord>>,
    val isEmpty: Boolean,
)

private fun computeTrajectoryViewData(
    records: List<DshTrajectoryRecord>,
    searchQuery: String,
    kindFilter: String,
): TrajectoryViewData {
    var modelCount = 0
    var toolCount = 0
    var errorCount = 0
    val q = searchQuery.trim().lowercase()
    val filtered = ArrayList<DshTrajectoryRecord>(records.size)
    for (rec in records) {
        val isModel = rec.kind == DshTrajectoryKind.ASSISTANT || rec.kind == DshTrajectoryKind.ERROR
        val isTool = rec.kind == DshTrajectoryKind.TOOL
        if (isModel) modelCount++
        if (isTool) toolCount++
        if (rec.isError) errorCount++
        val kindOk = when (kindFilter) {
            "model" -> isModel
            "tool" -> isTool
            "error" -> rec.isError
            else -> true
        }
        val queryOk = q.isEmpty() ||
            rec.title.lowercase().contains(q) ||
            rec.detail.lowercase().contains(q) ||
            (rec.toolName?.lowercase()?.contains(q) == true)
        if (kindOk && queryOk) filtered.add(rec)
    }
    val grouped = filtered.groupBy { it.turn }.toSortedMap()
    return TrajectoryViewData(
        modelCount = modelCount,
        toolCount = toolCount,
        errorCount = errorCount,
        grouped = grouped,
        isEmpty = filtered.isEmpty(),
    )
}

@Composable
private fun TrajectoryTabContent(
    snapshot: DshTrajectorySnapshot,
    searchQuery: String,
    onSearchChange: (String) -> Unit,
    kindFilter: String,
    onKindFilterChange: (String) -> Unit,
    expandedSeq: Int?,
    onToggleExpand: (Int) -> Unit
) {
    val listState = rememberLazyListState()
    val initialData = remember {
        computeTrajectoryViewData(snapshot.records, searchQuery, kindFilter)
    }
    val viewData by produceState(
        initialValue = initialData,
        snapshot.records,
        searchQuery,
        kindFilter,
    ) {
        value = withContext(Dispatchers.Default) {
            computeTrajectoryViewData(snapshot.records, searchQuery, kindFilter)
        }
    }
    val allLabel = stringResource(R.string.agclio_dsh_trajectory_filter_all, snapshot.records.size)
    val modelLabel = stringResource(R.string.agclio_dsh_trajectory_filter_model, viewData.modelCount)
    val toolLabel = stringResource(R.string.agclio_dsh_trajectory_filter_tool, viewData.toolCount)
    val errorLabel = stringResource(R.string.agclio_dsh_trajectory_filter_error, viewData.errorCount)
    val filterItems = remember(allLabel, modelLabel, toolLabel, errorLabel) {
        listOf(
            "all" to allLabel,
            "model" to modelLabel,
            "tool" to toolLabel,
            "error" to errorLabel,
        )
    }
    val cardColor = MaterialTheme.colorScheme.surfaceContainerLowest

    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
    ) {
        // 1. Compact 3-lane proportional timeline overview card
        item(key = "mini-timeline", contentType = "timeline") {
            TrajectoryMiniTimelineCard(records = snapshot.records)
        }

        // 2. Search & Kind filter
        item(key = "search-field", contentType = "search") {
            DsSearchField(
                value = searchQuery,
                onValueChange = onSearchChange,
                placeholder = stringResource(R.string.agclio_dsh_trajectory_search),
                clearDescription = stringResource(R.string.agclio_dsh_trajectory_clear_search),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = AgclioDesign.spacing.xs)
            )
        }

        item(key = "filter-chips", contentType = "filters") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(bottom = AgclioDesign.spacing.xs),
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
            ) {
                filterItems.forEach { (id, label) ->
                    val selected = kindFilter == id
                    Surface(
                        onClick = { onKindFilterChange(id) },
                        shape = CircleShape,
                        color = if (selected) dsSoftSelectedFill() else MaterialTheme.colorScheme.surfaceContainerHigh
                    ) {
                        Text(
                            text = label,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            color = if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp)
                        )
                    }
                }
            }
        }

        if (viewData.isEmpty) {
            item(key = "empty-matches", contentType = "empty") {
                DsGroupedCard {
                    Text(
                        text = stringResource(R.string.agclio_dsh_trajectory_no_matches),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(AgclioDesign.spacing.lg)
                    )
                }
            }
        } else {
            viewData.grouped.forEach { (turn, rows) ->
                item(key = "turn-hdr-$turn", contentType = "turn_header") {
                    Box(modifier = Modifier.padding(top = AgclioDesign.spacing.xs)) {
                        DsSectionHeader(title = stringResource(R.string.agclio_dsh_trajectory_steps_in_turn, turn, rows.size))
                    }
                }
                itemsIndexed(
                    items = rows,
                    key = { _, rec -> "rec-${rec.seq}" },
                    contentType = { _, _ -> "trajectory_row" },
                ) { index, rec ->
                    val isFirst = index == 0
                    val isLast = index == rows.lastIndex
                    val topRadius = if (isFirst) AgclioDesign.radii.lg else 0.dp
                    val bottomRadius = if (isLast) AgclioDesign.radii.lg else 0.dp
                    Surface(
                        color = cardColor,
                        shape = RoundedCornerShape(
                            topStart = topRadius,
                            topEnd = topRadius,
                            bottomStart = bottomRadius,
                            bottomEnd = bottomRadius,
                        ),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            if (index > 0) DsHairlineDivider(Modifier.padding(horizontal = AgclioDesign.spacing.md))
                            TrajectoryRecordRow(
                                record = rec,
                                expanded = expandedSeq == rec.seq,
                                onClick = { onToggleExpand(rec.seq) }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TrajectoryMiniTimelineCard(records: List<DshTrajectoryRecord>) {
    val timed = remember(records) { records.filter { (it.durationMs ?: 0L) > 0L } }
    if (timed.isEmpty()) return
    val totalMs = remember(timed) { timed.sumOf { it.durationMs ?: 0L }.coerceAtLeast(1L) }
    val outlineColor = MaterialTheme.colorScheme.outline
    val segments = remember(timed, totalMs, outlineColor) {
        val raw = timed.map { rec ->
            val weight = ((rec.durationMs ?: 1L).toFloat() / totalMs.toFloat()).coerceAtLeast(0.02f)
            val color = when {
                rec.isError -> AppColors.danger
                rec.kind == DshTrajectoryKind.TOOL -> AppColors.warning
                rec.kind == DshTrajectoryKind.ASSISTANT -> AppColors.primary
                else -> outlineColor
            }
            weight to color
        }
        val weightSum = raw.sumOf { it.first.toDouble() }.toFloat().coerceAtLeast(1f)
        raw.map { (w, color) -> (w / weightSum) to color }
    }

    DsGroupedCard {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(AgclioDesign.spacing.md),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.agclio_dsh_trajectory_timeline),
                    style = AgclioDesign.typography.rowTitle,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = stringResource(R.string.agclio_dsh_trajectory_active_time, formatDurationCompact(totalMs)),
                    style = MaterialTheme.typography.labelMedium,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(8.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            ) {
                val gapPx = 1.dp.toPx()
                val totalGapPx = if (segments.size > 1) gapPx * (segments.size - 1) else 0f
                val drawWidth = (size.width - totalGapPx).coerceAtLeast(0f)
                var x = 0f
                for (i in segments.indices) {
                    val (fraction, color) = segments[i]
                    val segWidth = if (i == segments.lastIndex) {
                        (size.width - x).coerceAtLeast(0f)
                    } else {
                        (drawWidth * fraction).coerceAtLeast(0f)
                    }
                    if (segWidth > 0f) {
                        drawRect(
                            color = color,
                            topLeft = Offset(x, 0f),
                            size = Size(segWidth, size.height),
                        )
                    }
                    x += segWidth + gapPx
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)) {
                TimelineLegendDot(AppColors.primary, stringResource(R.string.agclio_dsh_trajectory_model))
                TimelineLegendDot(AppColors.warning, stringResource(R.string.agclio_dsh_trajectory_tool))
                TimelineLegendDot(AppColors.danger, stringResource(R.string.agclio_dsh_trajectory_error))
            }
        }
    }
}

@Composable
private fun TimelineLegendDot(color: Color, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        Box(
            modifier = Modifier
                .size(7.dp)
                .background(color, CircleShape)
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun TrajectoryRecordRow(
    record: DshTrajectoryRecord,
    expanded: Boolean,
    onClick: () -> Unit
) {
    val (kindLabel, tone) = when {
        record.isError -> stringResource(R.string.agclio_dsh_trajectory_error) to DsStatusTone.DANGER
        record.kind == DshTrajectoryKind.USER -> stringResource(R.string.agclio_dsh_trajectory_user) to DsStatusTone.NEUTRAL
        record.kind == DshTrajectoryKind.CONTEXT -> stringResource(R.string.agclio_dsh_trajectory_context) to DsStatusTone.NEUTRAL
        record.kind == DshTrajectoryKind.ASSISTANT -> stringResource(R.string.agclio_dsh_trajectory_model) to DsStatusTone.SUCCESS
        record.kind == DshTrajectoryKind.TOOL -> stringResource(R.string.agclio_dsh_trajectory_tool) to DsStatusTone.WARNING
        record.kind == DshTrajectoryKind.COMPACTED -> stringResource(R.string.agclio_dsh_trajectory_compact) to DsStatusTone.NEUTRAL
        else -> stringResource(R.string.agclio_dsh_trajectory_event) to DsStatusTone.NEUTRAL
    }

    val disclosure = if (record.detail.isNotBlank() || !record.thinking.isNullOrBlank()) {
        Modifier.clickable(
            onClickLabel = stringResource(
                if (expanded) R.string.notice_collapse_details else R.string.notice_expand_details
            ),
            onClick = onClick,
        )
    } else Modifier

    DsSpacedColumn(
        modifier = Modifier
            .fillMaxWidth()
            .then(disclosure)
            .padding(horizontal = AgclioDesign.spacing.md, vertical = 10.dp),
        verticalSpacing = 6.dp
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "#${record.index}",
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            DsStatusPill(label = kindLabel, tone = tone)
            Text(
                text = record.title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            record.durationMs?.let { dur ->
                Text(
                    text = formatDurationCompact(dur),
                    style = MaterialTheme.typography.labelMedium,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        val metaParts = buildList {
            record.ttftMs?.let { add(stringResource(R.string.agclio_dsh_trajectory_ttft, formatDurationCompact(it))) }
            record.decodeTokPerSec?.let { add(String.format(Locale.US, "%.1f tok/s", it)) }
            val inTok = record.inputTokens ?: 0L
            val outTok = record.outputTokens ?: 0L
            val cacheTok = record.cacheReadTokens ?: 0L
            if (inTok > 0L || outTok > 0L) {
                val cacheStr = if (cacheTok > 0L) stringResource(R.string.agclio_dsh_trajectory_cached, formatTokensCompact(cacheTok)) else ""
                add(stringResource(R.string.agclio_dsh_trajectory_token_compact, formatTokensCompact(inTok), cacheStr, formatTokensCompact(outTok)))
            }
        }
        if (metaParts.isNotEmpty()) {
            Text(
                text = metaParts.joinToString(" · "),
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }

        DsExpandableContent(expanded = expanded) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                record.thinking?.takeIf { it.isNotBlank() }?.let { thinking ->
                    Surface(
                        shape = RoundedCornerShape(AgclioDesign.radii.sm),
                        color = dsGroupedCanvasColor(),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = stringResource(R.string.agclio_dsh_trajectory_thinking_prefix, thinking.take(1200)),
                            fontSize = 11.sp,
                            lineHeight = 16.sp,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(10.dp)
                        )
                    }
                }
                if (record.detail.isNotBlank()) {
                    Surface(
                        shape = RoundedCornerShape(AgclioDesign.radii.sm),
                        color = dsGroupedCanvasColor(),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = record.detail.take(2500),
                            fontSize = 11.sp,
                            lineHeight = 16.sp,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(10.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TimingLedgerTabContent(snapshot: DshTrajectorySnapshot) {
    val listState = rememberLazyListState()
    val activeMs = snapshot.totalActiveDurationMs.coerceAtLeast(1L)
    val modelShare = (snapshot.totalModelDurationMs.toFloat() / activeMs.toFloat()).coerceIn(0f, 1f)
    val toolShare = (snapshot.totalToolDurationMs.toFloat() / activeMs.toFloat()).coerceIn(0f, 1f)
    val totalInWithCache = snapshot.totalInputTokens + snapshot.totalCacheReadTokens
    val cacheHitPct = if (totalInWithCache > 0L) {
        (snapshot.totalCacheReadTokens * 100.0 / totalInWithCache.toDouble())
    } else null
    val cardColor = MaterialTheme.colorScheme.surfaceContainerLowest

    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
    ) {
        // 1. Session-level KPI Summary Card
        item(key = "ledger-overview", contentType = "overview") {
            DsGroupedCard {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(AgclioDesign.spacing.md),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.agclio_dsh_trajectory_overview),
                            style = AgclioDesign.typography.rowTitle,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        if (snapshot.totalActiveDurationMs > 0L) {
                            Text(
                                text = stringResource(R.string.agclio_dsh_trajectory_active_time, formatDurationCompact(snapshot.totalActiveDurationMs)),
                                style = MaterialTheme.typography.labelMedium,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    if (snapshot.totalActiveDurationMs > 0L) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(8.dp)
                                .clip(RoundedCornerShape(4.dp))
                                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                        ) {
                            if (modelShare > 0f) {
                                Box(
                                    modifier = Modifier
                                        .weight(modelShare.coerceAtLeast(0.02f))
                                        .fillMaxHeight()
                                        .background(AppColors.primary)
                                )
                            }
                            if (toolShare > 0f) {
                                Box(
                                    modifier = Modifier
                                        .weight(toolShare.coerceAtLeast(0.02f))
                                        .fillMaxHeight()
                                        .background(AppColors.warning)
                                )
                            }
                        }
                    }

                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                        DsMetricTile(
                            label = stringResource(R.string.agclio_dsh_trajectory_model_reasoning),
                            value = formatDurationCompact(snapshot.totalModelDurationMs),
                            modifier = Modifier.weight(1f)
                        )
                        DsMetricTile(
                            label = stringResource(R.string.agclio_dsh_trajectory_tool_execution),
                            value = formatDurationCompact(snapshot.totalToolDurationMs),
                            modifier = Modifier.weight(1f)
                        )
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                        DsMetricTile(
                            label = stringResource(R.string.agclio_dsh_trajectory_avg_ttft),
                            value = snapshot.avgTtftMs?.let(::formatDurationCompact) ?: "—",
                            modifier = Modifier.weight(1f)
                        )
                        DsMetricTile(
                            label = stringResource(R.string.agclio_dsh_trajectory_avg_output_speed),
                            value = snapshot.avgDecodeTokPerSec?.let { String.format(Locale.US, "%.1f tok/s", it) } ?: "—",
                            modifier = Modifier.weight(1f)
                        )
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                        DsMetricTile(
                            label = stringResource(R.string.agclio_dsh_trajectory_tokens_total),
                            value = "${formatTokensCompact(snapshot.totalInputTokens)} / ${formatTokensCompact(snapshot.totalOutputTokens)}",
                            modifier = Modifier.weight(1f)
                        )
                        DsMetricTile(
                            label = stringResource(R.string.agclio_dsh_trajectory_cache_hit),
                            value = cacheHitPct?.let { String.format(Locale.US, "%.0f%%", it) } ?: "—",
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
        }

        // 2. Per-turn ledger
        if (snapshot.turnLedger.isNotEmpty()) {
            item(key = "ledger-turn-hdr", contentType = "section_header") {
                Box(modifier = Modifier.padding(top = AgclioDesign.spacing.xs)) {
                    DsSectionHeader(title = stringResource(R.string.agclio_dsh_trajectory_by_turn))
                }
            }
            itemsIndexed(
                items = snapshot.turnLedger,
                key = { _, row -> "turn-ledger-${row.turn}" },
                contentType = { _, _ -> "turn_ledger_row" },
            ) { index, row ->
                val topRadius = if (index == 0) AgclioDesign.radii.lg else 0.dp
                val bottomRadius = if (index == snapshot.turnLedger.lastIndex) AgclioDesign.radii.lg else 0.dp
                Surface(
                    color = cardColor,
                    shape = RoundedCornerShape(
                        topStart = topRadius,
                        topEnd = topRadius,
                        bottomStart = bottomRadius,
                        bottomEnd = bottomRadius,
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        if (index > 0) DsHairlineDivider(Modifier.padding(horizontal = AgclioDesign.spacing.md))
                        TurnLedgerRow(row)
                    }
                }
            }
        }

        // 3. Per-tool timing breakdown
        if (snapshot.toolLedger.isNotEmpty()) {
            item(key = "ledger-tool-hdr", contentType = "section_header") {
                Box(modifier = Modifier.padding(top = AgclioDesign.spacing.xs)) {
                    DsSectionHeader(title = stringResource(R.string.agclio_dsh_trajectory_by_tool))
                }
            }
            itemsIndexed(
                items = snapshot.toolLedger,
                key = { _, row -> "tool-timing-${row.toolName}" },
                contentType = { _, _ -> "tool_timing_row" },
            ) { index, row ->
                val topRadius = if (index == 0) AgclioDesign.radii.lg else 0.dp
                val bottomRadius = if (index == snapshot.toolLedger.lastIndex) AgclioDesign.radii.lg else 0.dp
                Surface(
                    color = cardColor,
                    shape = RoundedCornerShape(
                        topStart = topRadius,
                        topEnd = topRadius,
                        bottomStart = bottomRadius,
                        bottomEnd = bottomRadius,
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        if (index > 0) DsHairlineDivider(Modifier.padding(horizontal = AgclioDesign.spacing.md))
                        ToolTimingRow(row)
                    }
                }
            }
        }
    }
}

@Composable
private fun TurnLedgerRow(row: DshTurnLedgerRow) {
    val active = (row.modelDurationMs + row.toolDurationMs).coerceAtLeast(1L)
    val modelRatio = (row.modelDurationMs.toFloat() / active.toFloat()).coerceIn(0f, 1f)
    val toolRatio = (row.toolDurationMs.toFloat() / active.toFloat()).coerceIn(0f, 1f)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AgclioDesign.spacing.md, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            DsStatusPill(
                label = stringResource(R.string.agclio_dsh_trajectory_turn, row.turn),
                tone = if (row.errorCount > 0) DsStatusTone.DANGER else DsStatusTone.NEUTRAL
            )
            Text(
                text = row.userPromptPreview,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = formatDurationCompact(row.totalDurationMs),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.primary
            )
        }
        if (row.modelDurationMs + row.toolDurationMs > 0L) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(RoundedCornerShape(3.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            ) {
                if (modelRatio > 0f) {
                    Box(
                        modifier = Modifier
                            .weight(modelRatio.coerceAtLeast(0.02f))
                            .fillMaxHeight()
                            .background(AppColors.primary)
                    )
                }
                if (toolRatio > 0f) {
                    Box(
                        modifier = Modifier
                            .weight(toolRatio.coerceAtLeast(0.02f))
                            .fillMaxHeight()
                            .background(AppColors.warning)
                    )
                }
            }
        }
        Text(
            text = buildList {
                add(stringResource(R.string.agclio_dsh_trajectory_model_time, formatDurationCompact(row.modelDurationMs)))
                add(stringResource(R.string.agclio_dsh_trajectory_tool_time, formatDurationCompact(row.toolDurationMs)))
                row.ttftMs?.let { add(stringResource(R.string.agclio_dsh_trajectory_ttft, formatDurationCompact(it))) }
                add(stringResource(R.string.agclio_dsh_trajectory_call_counts, row.assistantCalls, row.toolCalls))
            }.joinToString(" · "),
            style = MaterialTheme.typography.labelSmall,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (row.inputTokens > 0L || row.outputTokens > 0L) {
            Text(
                text = stringResource(R.string.agclio_dsh_trajectory_tokens_detailed, formatTokensCompact(row.inputTokens), formatTokensCompact(row.cacheReadTokens), formatTokensCompact(row.outputTokens)) +
                    if (row.reasoningTokens > 0L) stringResource(R.string.agclio_dsh_trajectory_reasoning_suffix, formatTokensCompact(row.reasoningTokens)) else "",
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun ToolTimingRow(row: DshToolTimingRow) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AgclioDesign.spacing.md, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = row.toolName,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = stringResource(R.string.agclio_dsh_trajectory_tool_calls, row.callCount) +
                    (if (row.errorCount > 0) stringResource(R.string.agclio_dsh_trajectory_tool_failed, row.errorCount) else "") +
                    stringResource(R.string.agclio_dsh_trajectory_time_suffix, formatDurationCompact(row.avgDurationMs), formatDurationCompact(row.maxDurationMs)),
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Text(
            text = formatDurationCompact(row.totalDurationMs),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            fontFamily = FontFamily.Monospace,
            color = if (row.errorCount > 0) AppColors.danger else AppColors.warning
        )
    }
}

internal fun formatDurationCompact(ms: Long): String {
    if (ms <= 0L) return "0ms"
    if (ms < 1_000L) return "${ms}ms"
    val secs = ms / 1000.0
    if (secs < 60.0) return String.format(Locale.US, "%.1fs", secs)
    val mins = (ms / 60_000L)
    val remSec = (ms % 60_000L) / 1000L
    return "${mins}m${remSec}s"
}

private fun formatTokensCompact(tokens: Long): String = when {
    tokens >= 1_000_000L -> String.format(Locale.US, "%.1fM", tokens / 1_000_000.0)
    tokens >= 1_000L -> String.format(Locale.US, "%.1fk", tokens / 1_000.0)
    else -> tokens.toString()
}
