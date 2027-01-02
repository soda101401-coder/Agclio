package com.agclio.ui.dsh

import com.agclio.ui.chat.formatDurationCompact
import com.agclio.ui.chat.formatTokensCompact

import com.agclio.core.resources.R
import com.agclio.ui.designsystem.DsEmptyState
import com.agclio.ui.designsystem.DsEmptyStateKind
import com.agclio.ui.designsystem.DsFullScreenDialog
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.rememberUpdatedState
import com.agclio.ui.designsystem.rememberDsFocusOverlayState
import com.agclio.ui.designsystem.DsMetricBar
import com.agclio.ui.designsystem.DsMorphingContent
import com.agclio.ui.designsystem.DsOptionRow
import com.agclio.ui.designsystem.DsPageFrame
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsTopBar
import com.agclio.ui.designsystem.LocalPageHeaderHeight
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.res.stringResource

import com.agclio.protocol.dsh.DshToolTimingRow
import com.agclio.protocol.dsh.DshTrajectoryKind
import com.agclio.protocol.dsh.DshTrajectoryRecord
import com.agclio.protocol.dsh.DshTrajectorySnapshot
import com.agclio.protocol.dsh.DshTurnLedgerRow
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppColors
import com.agclio.ui.designsystem.DsGroupedCard
import com.agclio.ui.designsystem.DsHairlineDivider
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsSegmentOption
import com.agclio.ui.designsystem.DsSegmentedContent
import com.agclio.ui.designsystem.DsAdaptiveSlidingSelector
import com.agclio.ui.designsystem.DsSlidingSelectorStyle
import com.agclio.ui.designsystem.DsStatusPill
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.designsystem.DsSearchField
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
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
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Interactive inspector for DeepSeek Harness (`ui-trajectory`):
 * - Tab 1: Execution Trajectory (3-lane duration overview, search/kind filter, dedicated turn-record detail)
 * - Tab 2: Timing & Token Ledger (model vs. tool time split, TTFT, tok/s, cache hit ratio, per-turn & per-tool breakdown)
 */
@Composable
internal fun DshTrajectoryDialog(
    snapshot: DshTrajectorySnapshot,
    onDismiss: () -> Unit
) {
    var activeTab by remember { mutableStateOf("trajectory") }
    var searchQuery by remember { mutableStateOf("") }
    var kindFilter by remember { mutableStateOf("all") }
    var selectedSeq by remember { mutableStateOf<Int?>(null) }
    val selectedRecord = selectedSeq?.let { seq -> snapshot.records.firstOrNull { it.seq == seq } }
    val showDetails = selectedRecord != null
    val focusMotion = rememberDsFocusOverlayState()
    val latestDismiss by rememberUpdatedState(onDismiss)
    val navigateBackAnimated: () -> Unit = { if (showDetails) selectedSeq = null else focusMotion.dismiss { latestDismiss() } }
    val saveableTabs = rememberSaveableStateHolder()
    val trajectoryLabel = stringResource(R.string.agclio_dsh_trajectory_trace)
    val timingLabel = stringResource(R.string.agclio_dsh_trajectory_timing)
    val tabs = remember(trajectoryLabel, timingLabel) {
        listOf(DsSegmentOption("trajectory", trajectoryLabel), DsSegmentOption("ledger", timingLabel))
    }

    DsFullScreenDialog(
        onDismissRequest = { latestDismiss() },
        dismissOnBackPress = !showDetails,
        focusOverlayMotion = focusMotion,
    ) {
        BackHandler(enabled = showDetails) { selectedSeq = null }
        DsPageFrame(
            focusOverlayMotion = focusMotion,
            overlayHeader = true,
            header = {
                Column {
                    DsTopBar(
                        title = stringResource(R.string.agclio_dsh_trajectory_screen_title),
                        navigationIcon = if (showDetails) DsRoundedIcons.Back else DsRoundedIcons.Close,
                        navigationDescription = stringResource(
                            if (showDetails) R.string.chat_app_skill_back else R.string.accounts_ui_close
                        ),
                        onNavigateBack = navigateBackAnimated,
                    )
                    if (!showDetails && !snapshot.isEmpty) {
                        DsAdaptiveSlidingSelector(
                            options = tabs,
                            selected = activeTab,
                            onSelect = { activeTab = it },
                            style = DsSlidingSelectorStyle.HighContrast,
                            modifier = Modifier.fillMaxWidth().padding(
                                horizontal = AgclioDesign.spacing.lg,
                                vertical = AgclioDesign.spacing.xs,
                            ),
                        )
                    }
                }
            },
        ) {
            val contentPadding = PaddingValues(
                top = LocalPageHeaderHeight.current + AgclioDesign.spacing.sm,
                bottom = AgclioDesign.spacing.lg,
            )
            DsMorphingContent(
                targetState = selectedRecord,
                modifier = Modifier.fillMaxSize().padding(horizontal = AgclioDesign.spacing.lg),
                direction = { _, to -> if (to == null) -1 else 1 },
                contentKey = { it?.seq },
                label = "dsh_trajectory_detail",
            ) { record ->
                when {
                    record != null -> TrajectoryRecordDetails(record, contentPadding)
                    snapshot.isEmpty -> DsEmptyState(
                        icon = DsRoundedIcons.Terminal,
                        title = stringResource(R.string.agclio_dsh_trajectory_empty),
                        subtitle = stringResource(R.string.agclio_dsh_trajectory_empty_hint),
                        modifier = Modifier.padding(contentPadding),
                    )
                    else -> DsSegmentedContent(
                        selected = activeTab,
                        indexOf = { if (it == "trajectory") 0 else 1 },
                        modifier = Modifier.fillMaxSize(),
                        label = "dsh_trajectory_tab",
                    ) { tab ->
                        saveableTabs.SaveableStateProvider(tab) {
                            if (tab == "trajectory") {
                                TrajectoryTabContent(
                                    snapshot = snapshot,
                                    searchQuery = searchQuery,
                                    onSearchChange = { searchQuery = it },
                                    kindFilter = kindFilter,
                                    onKindFilterChange = { kindFilter = it },
                                    contentPadding = contentPadding,
                                    onOpenRecord = { selectedSeq = it },
                                )
                            } else {
                                TimingLedgerTabContent(snapshot, contentPadding)
                            }
                        }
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
    contentPadding: PaddingValues,
    onOpenRecord: (Int) -> Unit,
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
    Column(modifier = Modifier.fillMaxSize()) {
        DsSearchField(
            value = searchQuery,
            onValueChange = onSearchChange,
            placeholder = stringResource(R.string.agclio_dsh_trajectory_search),
            clearDescription = stringResource(R.string.agclio_dsh_trajectory_clear_search),
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = contentPadding.calculateTopPadding(), bottom = AgclioDesign.spacing.sm)
        )
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxWidth().weight(1f),
            contentPadding = PaddingValues(bottom = contentPadding.calculateBottomPadding()),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
        ) {
            // 1. Compact 3-lane proportional timeline overview card
            item(key = "mini-timeline", contentType = "timeline") {
                TrajectoryMiniTimelineCard(records = snapshot.records)
            }

        item(key = "kind-filter", contentType = "filter") {
            DsOptionRow(
                title = stringResource(R.string.agclio_dsh_trajectory_filter),
                options = filterItems.map { (id, label) -> DsSegmentOption(id, label) },
                selected = kindFilter,
                onSelect = onKindFilterChange,
            )
        }

        if (viewData.isEmpty) {
            item(key = "empty-matches", contentType = "empty") {
                DsEmptyState(
                    icon = DsRoundedIcons.SearchOff,
                    title = stringResource(R.string.agclio_dsh_trajectory_no_matches),
                    kind = DsEmptyStateKind.SEARCH,
                )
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
                    Column {
                        if (index > 0) DsHairlineDivider(Modifier.padding(horizontal = AgclioDesign.spacing.md))
                        TrajectoryRecordRow(
                            record = rec,
                            onClick = if (rec.detail.isNotBlank() || !rec.thinking.isNullOrBlank()) {
                                { onOpenRecord(rec.seq) }
                            } else null,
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
                    .clip(RoundedCornerShape(AgclioDesign.radii.xs))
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
    onClick: (() -> Unit)?,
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

    val metadata = buildList {
        add("#${record.index}")
        record.ttftMs?.let { add(stringResource(R.string.agclio_dsh_trajectory_ttft, formatDurationCompact(it))) }
        record.decodeTokPerSec?.let { add(String.format(Locale.US, "%.1f tok/s", it)) }
        val inTok = record.inputTokens ?: 0L
        val outTok = record.outputTokens ?: 0L
        val cacheTok = record.cacheReadTokens ?: 0L
        if (inTok > 0L || outTok > 0L) {
            val cached = if (cacheTok > 0L) {
                stringResource(R.string.agclio_dsh_trajectory_cached, formatTokensCompact(cacheTok))
            } else ""
            add(stringResource(R.string.agclio_dsh_trajectory_token_compact, formatTokensCompact(inTok), cached, formatTokensCompact(outTok)))
        }
    }
    DsSettingsRow(
        title = record.title.ifBlank { kindLabel },
        subtitle = metadata.joinToString(" · "),
        leading = { DsStatusPill(label = kindLabel, tone = tone) },
        trailingText = record.durationMs?.let(::formatDurationCompact),
        showChevron = onClick != null,
        onClick = onClick,
    )
}

@Composable
private fun TrajectoryRecordDetails(record: DshTrajectoryRecord, contentPadding: PaddingValues) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = contentPadding,
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
    ) {
        item(key = "record") { TrajectoryRecordRow(record, onClick = null) }
        record.thinking?.takeIf { it.isNotBlank() }?.let { thinking ->
            item(key = "thinking") {
                SelectionContainer {
                    Text(
                        text = stringResource(R.string.agclio_dsh_trajectory_thinking_prefix, thinking.take(1200)),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = AgclioDesign.spacing.md),
                    )
                }
            }
        }
        if (record.detail.isNotBlank()) {
            item(key = "detail") {
                SelectionContainer {
                    Text(
                        text = record.detail.take(2500),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.padding(horizontal = AgclioDesign.spacing.md),
                    )
                }
            }
        }
    }
}

@Composable
private fun TimingLedgerTabContent(snapshot: DshTrajectorySnapshot, contentPadding: PaddingValues) {
    val listState = rememberLazyListState()
    val activeMs = snapshot.totalActiveDurationMs.coerceAtLeast(1L)
    val modelShare = (snapshot.totalModelDurationMs.toFloat() / activeMs.toFloat()).coerceIn(0f, 1f)
    val toolShare = (snapshot.totalToolDurationMs.toFloat() / activeMs.toFloat()).coerceIn(0f, 1f)
    val totalInWithCache = snapshot.totalInputTokens + snapshot.totalCacheReadTokens
    val cacheHitPct = if (totalInWithCache > 0L) {
        (snapshot.totalCacheReadTokens * 100.0 / totalInWithCache.toDouble())
    } else null
    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = contentPadding,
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
                                .clip(RoundedCornerShape(AgclioDesign.radii.xs))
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

                    DsMetricBar(
                        label = stringResource(R.string.agclio_dsh_trajectory_model_reasoning),
                        value = formatDurationCompact(snapshot.totalModelDurationMs),
                        fraction = null,
                    )
                    DsMetricBar(
                        label = stringResource(R.string.agclio_dsh_trajectory_tool_execution),
                        value = formatDurationCompact(snapshot.totalToolDurationMs),
                        fraction = null,
                    )
                    DsMetricBar(
                        label = stringResource(R.string.agclio_dsh_trajectory_avg_ttft),
                        value = snapshot.avgTtftMs?.let(::formatDurationCompact) ?: "—",
                        fraction = null,
                    )
                    DsMetricBar(
                        label = stringResource(R.string.agclio_dsh_trajectory_avg_output_speed),
                        value = snapshot.avgDecodeTokPerSec?.let { String.format(Locale.US, "%.1f tok/s", it) } ?: "—",
                        fraction = null,
                    )
                    DsMetricBar(
                        label = stringResource(R.string.agclio_dsh_trajectory_tokens_total),
                        value = "${formatTokensCompact(snapshot.totalInputTokens)} / ${formatTokensCompact(snapshot.totalOutputTokens)}",
                        fraction = null,
                    )
                    DsMetricBar(
                        label = stringResource(R.string.agclio_dsh_trajectory_cache_hit),
                        value = cacheHitPct?.let { String.format(Locale.US, "%.0f%%", it) } ?: "—",
                        fraction = null,
                    )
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
                Column {
                    if (index > 0) DsHairlineDivider(Modifier.padding(horizontal = AgclioDesign.spacing.md))
                    TurnLedgerRow(row)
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
                Column {
                    if (index > 0) DsHairlineDivider(Modifier.padding(horizontal = AgclioDesign.spacing.md))
                    ToolTimingRow(row)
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
