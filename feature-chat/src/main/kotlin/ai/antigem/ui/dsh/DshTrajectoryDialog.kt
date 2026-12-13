package ai.antigem.ui.dsh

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
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsMetricTile
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSegmentedContent
import ai.antigem.ui.designsystem.DsSlidingSelector
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSearchField
import ai.antigem.ui.designsystem.dsGroupedCanvasColor
import ai.antigem.ui.designsystem.dsSoftSelectedFill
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale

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

    val tabs = remember {
        listOf(
            DsSegmentOption("trajectory", "执行轨迹"),
            DsSegmentOption("ledger", "耗时账本")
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
                title = "执行轨迹与耗时账本",
                detail = if (snapshot.isEmpty) "暂无记录" else "${snapshot.records.size} 条记录",
                actions = {
                    DsCircleIconButton(
                        icon = DsRoundedIcons.Close,
                        contentDescription = "关闭",
                        onClick = onDismiss,
                        size = 36.dp,
                        iconSize = 18.dp
                    )
                }
            )

            DsSlidingSelector(
                options = tabs,
                selected = activeTab,
                onSelect = { activeTab = it },
                equalWidth = true,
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
                        text = "当前会话暂无运行轨迹记录，发送消息后会自动记录每轮模型调用、工具执行与耗时账本。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
                ) {
                    DsSegmentedContent(
                        selected = activeTab,
                        indexOf = { if (it == "trajectory") 0 else 1 },
                        modifier = Modifier.fillMaxWidth(),
                        label = "dsh_trajectory_tab"
                    ) { tab ->
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
                        ) {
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
    }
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
    // 1. Compact 3-lane proportional timeline overview card
    TrajectoryMiniTimelineCard(records = snapshot.records)

    // 2. Search & Kind filter
    DsSearchField(
        value = searchQuery,
        onValueChange = onSearchChange,
        placeholder = "搜索工具名、文本或错误信息…",
        clearDescription = "清空搜索"
    )

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
    ) {
        val filters = listOf(
            "all" to "全部 (${snapshot.records.size})",
            "model" to "模型 (${snapshot.records.count { it.kind == DshTrajectoryKind.ASSISTANT || it.kind == DshTrajectoryKind.ERROR }})",
            "tool" to "工具 (${snapshot.records.count { it.kind == DshTrajectoryKind.TOOL }})",
            "error" to "错误 (${snapshot.records.count { it.isError }})"
        )
        filters.forEach { (id, label) ->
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

    val q = searchQuery.trim().lowercase()
    val filtered = remember(snapshot.records, q, kindFilter) {
        snapshot.records.filter { rec ->
            val kindOk = when (kindFilter) {
                "model" -> rec.kind == DshTrajectoryKind.ASSISTANT || rec.kind == DshTrajectoryKind.ERROR
                "tool" -> rec.kind == DshTrajectoryKind.TOOL
                "error" -> rec.isError
                else -> true
            }
            val queryOk = q.isEmpty() ||
                rec.title.lowercase().contains(q) ||
                rec.detail.lowercase().contains(q) ||
                (rec.toolName?.lowercase()?.contains(q) == true)
            kindOk && queryOk
        }
    }

    if (filtered.isEmpty()) {
        DsGroupedCard {
            Text(
                text = "没有匹配当前筛选条件的轨迹记录。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(AgclioDesign.spacing.lg)
            )
        }
        return
    }

    val grouped = remember(filtered) { filtered.groupBy { it.turn }.toSortedMap() }
    grouped.forEach { (turn, rows) ->
        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            DsSectionHeader(title = "第 $turn 轮 · ${rows.size} 步")
            DsGroupedCard {
                rows.forEachIndexed { index, rec ->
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

@Composable
private fun TrajectoryMiniTimelineCard(records: List<DshTrajectoryRecord>) {
    val timed = remember(records) { records.filter { (it.durationMs ?: 0L) > 0L } }
    if (timed.isEmpty()) return
    val totalMs = timed.sumOf { it.durationMs ?: 0L }.coerceAtLeast(1L)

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
                    text = "时间线分布",
                    style = AgclioDesign.typography.rowTitle,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = "活跃总计 ${formatDurationCompact(totalMs)}",
                    style = MaterialTheme.typography.labelMedium,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(8.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                horizontalArrangement = Arrangement.spacedBy(1.dp)
            ) {
                timed.forEach { rec ->
                    val weight = ((rec.durationMs ?: 1L).toFloat() / totalMs.toFloat()).coerceAtLeast(0.02f)
                    val color = when {
                        rec.isError -> AppColors.danger
                        rec.kind == DshTrajectoryKind.TOOL -> AppColors.warning
                        rec.kind == DshTrajectoryKind.ASSISTANT -> AppColors.primary
                        else -> MaterialTheme.colorScheme.outline
                    }
                    Box(
                        modifier = Modifier
                            .weight(weight)
                            .fillMaxHeight()
                            .background(color)
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)) {
                TimelineLegendDot(AppColors.primary, "模型")
                TimelineLegendDot(AppColors.warning, "工具")
                TimelineLegendDot(AppColors.danger, "异常")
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
        record.isError -> "异常" to DsStatusTone.DANGER
        record.kind == DshTrajectoryKind.USER -> "用户" to DsStatusTone.NEUTRAL
        record.kind == DshTrajectoryKind.CONTEXT -> "上下文" to DsStatusTone.NEUTRAL
        record.kind == DshTrajectoryKind.ASSISTANT -> "模型" to DsStatusTone.SUCCESS
        record.kind == DshTrajectoryKind.TOOL -> "工具" to DsStatusTone.WARNING
        record.kind == DshTrajectoryKind.COMPACTED -> "压缩" to DsStatusTone.NEUTRAL
        else -> "事件" to DsStatusTone.NEUTRAL
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = AgclioDesign.spacing.md, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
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
            record.ttftMs?.let { add("首字 ${formatDurationCompact(it)}") }
            record.decodeTokPerSec?.let { add(String.format(Locale.US, "%.1f tok/s", it)) }
            val inTok = record.inputTokens ?: 0L
            val outTok = record.outputTokens ?: 0L
            val cacheTok = record.cacheReadTokens ?: 0L
            if (inTok > 0L || outTok > 0L) {
                val cacheStr = if (cacheTok > 0L) "（缓存 ${formatTokensCompact(cacheTok)}）" else ""
                add("入 ${formatTokensCompact(inTok)}$cacheStr / 出 ${formatTokensCompact(outTok)}")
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
                            text = "思考过程：\n${thinking.take(1200)}",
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
    val activeMs = snapshot.totalActiveDurationMs.coerceAtLeast(1L)
    val modelShare = (snapshot.totalModelDurationMs.toFloat() / activeMs.toFloat()).coerceIn(0f, 1f)
    val toolShare = (snapshot.totalToolDurationMs.toFloat() / activeMs.toFloat()).coerceIn(0f, 1f)
    val totalInWithCache = snapshot.totalInputTokens + snapshot.totalCacheReadTokens
    val cacheHitPct = if (totalInWithCache > 0L) {
        (snapshot.totalCacheReadTokens * 100.0 / totalInWithCache.toDouble())
    } else null

    // 1. Session-level KPI Summary Card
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
                    text = "会话耗时总览",
                    style = AgclioDesign.typography.rowTitle,
                    color = MaterialTheme.colorScheme.onSurface
                )
                if (snapshot.totalActiveDurationMs > 0L) {
                    Text(
                        text = "活跃总计 ${formatDurationCompact(snapshot.totalActiveDurationMs)}",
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
                    label = "模型推理",
                    value = formatDurationCompact(snapshot.totalModelDurationMs),
                    modifier = Modifier.weight(1f)
                )
                DsMetricTile(
                    label = "工具执行",
                    value = formatDurationCompact(snapshot.totalToolDurationMs),
                    modifier = Modifier.weight(1f)
                )
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                DsMetricTile(
                    label = "平均首字 TTFT",
                    value = snapshot.avgTtftMs?.let(::formatDurationCompact) ?: "—",
                    modifier = Modifier.weight(1f)
                )
                DsMetricTile(
                    label = "平均输出速度",
                    value = snapshot.avgDecodeTokPerSec?.let { String.format(Locale.US, "%.1f tok/s", it) } ?: "—",
                    modifier = Modifier.weight(1f)
                )
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                DsMetricTile(
                    label = "总 Token (入/出)",
                    value = "${formatTokensCompact(snapshot.totalInputTokens)} / ${formatTokensCompact(snapshot.totalOutputTokens)}",
                    modifier = Modifier.weight(1f)
                )
                DsMetricTile(
                    label = "缓存命中率",
                    value = cacheHitPct?.let { String.format(Locale.US, "%.0f%%", it) } ?: "—",
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }

    // 2. Per-turn ledger
    if (snapshot.turnLedger.isNotEmpty()) {
        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            DsSectionHeader(title = "按轮次耗时账本")
            DsGroupedCard {
                snapshot.turnLedger.forEachIndexed { index, row ->
                    if (index > 0) DsHairlineDivider(Modifier.padding(horizontal = AgclioDesign.spacing.md))
                    TurnLedgerRow(row)
                }
            }
        }
    }

    // 3. Per-tool timing breakdown
    if (snapshot.toolLedger.isNotEmpty()) {
        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            DsSectionHeader(title = "按工具耗时排行")
            DsGroupedCard {
                snapshot.toolLedger.forEachIndexed { index, row ->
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
                label = "第 ${row.turn} 轮",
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
                add("模型 ${formatDurationCompact(row.modelDurationMs)}")
                add("工具 ${formatDurationCompact(row.toolDurationMs)}")
                row.ttftMs?.let { add("首字 ${formatDurationCompact(it)}") }
                add("${row.assistantCalls}次模型 / ${row.toolCalls}次工具")
            }.joinToString(" · "),
            style = MaterialTheme.typography.labelSmall,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (row.inputTokens > 0L || row.outputTokens > 0L) {
            Text(
                text = "Token：入 ${formatTokensCompact(row.inputTokens)} · 缓存 ${formatTokensCompact(row.cacheReadTokens)} · 出 ${formatTokensCompact(row.outputTokens)}" +
                    if (row.reasoningTokens > 0L) " · 推理 ${formatTokensCompact(row.reasoningTokens)}" else "",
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
                text = "${row.callCount} 次" +
                    (if (row.errorCount > 0) "（失败 ${row.errorCount}）" else "") +
                    " · 均 ${formatDurationCompact(row.avgDurationMs)} · 峰值 ${formatDurationCompact(row.maxDurationMs)}",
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
