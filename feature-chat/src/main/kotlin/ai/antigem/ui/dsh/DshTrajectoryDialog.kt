package ai.antigem.ui.dsh

import ai.antigem.protocol.dsh.DshToolTimingRow
import ai.antigem.protocol.dsh.DshTrajectoryKind
import ai.antigem.protocol.dsh.DshTrajectoryRecord
import ai.antigem.protocol.dsh.DshTrajectorySnapshot
import ai.antigem.protocol.dsh.DshTurnLedgerRow
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.agents.AgentSheetHeader
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.dsSoftSelectedFill
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.material3.ExperimentalMaterial3Api
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSlidingSelector
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
                .navigationBarsPadding()
                .padding(horizontal = AntiGemDesign.spacing.lg)
                .padding(bottom = AntiGemDesign.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.md)
        ) {
            AgentSheetHeader(
                agent = AgentKind.DSH,
                title = "执行轨迹与耗时账本",
                detail = if (snapshot.isEmpty) "暂无记录" else "${snapshot.records.size} 条记录"
            )

            DsSlidingSelector(
                options = tabs,
                selected = activeTab,
                onSelect = { activeTab = it },
                style = DsSlidingSelectorStyle.Surface,
                modifier = Modifier.fillMaxWidth()
            )

            if (snapshot.isEmpty) {
                Text(
                    text = "当前会话暂无运行轨迹记录，发送消息后会自动记录每轮模型调用、工具执行与耗时账本。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 460.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (activeTab == "trajectory") {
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

            DsButton(
                text = "关闭",
                onClick = onDismiss,
                kind = DsButtonKind.SECONDARY,
                modifier = Modifier.fillMaxWidth()
            )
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
    // 1. Compact 3-lane proportional timeline bar
    TrajectoryMiniTimelineBar(records = snapshot.records)

    // 2. Search & Kind filter
    DsTextField(
        value = searchQuery,
        onValueChange = onSearchChange,
        placeholder = "搜索工具名、文本或错误信息…",
        singleLine = true
    )

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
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
                    fontSize = 12.sp,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    color = if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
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
        Text(
            text = "没有匹配当前筛选条件的轨迹记录。",
            fontSize = 12.5.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        return
    }

    val grouped = remember(filtered) { filtered.groupBy { it.turn }.toSortedMap() }
    grouped.forEach { (turn, rows) ->
        Text(
            text = "第 $turn 轮 · ${rows.size} 步",
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.primary
        )
        rows.forEach { rec ->
            TrajectoryRecordCard(
                record = rec,
                expanded = expandedSeq == rec.seq,
                onClick = { onToggleExpand(rec.seq) }
            )
        }
    }
}

@Composable
private fun TrajectoryMiniTimelineBar(records: List<DshTrajectoryRecord>) {
    val timed = remember(records) { records.filter { (it.durationMs ?: 0L) > 0L } }
    if (timed.isEmpty()) return
    val totalMs = timed.sumOf { it.durationMs ?: 0L }.coerceAtLeast(1L)

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text("时间线分布", fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                text = "活跃总计 ${formatDurationCompact(totalMs)}",
                fontSize = 11.5.sp,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(10.dp)
                .clip(RoundedCornerShape(5.dp))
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
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            TimelineLegendDot(AppColors.primary, "模型")
            TimelineLegendDot(AppColors.warning, "工具")
            TimelineLegendDot(AppColors.danger, "异常")
        }
    }
}

@Composable
private fun TimelineLegendDot(color: Color, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(
            modifier = Modifier
                .height(7.dp)
                .width(7.dp)
                .background(color, CircleShape)
        )
        Text(label, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun TrajectoryRecordCard(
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

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = "#${record.index}",
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                DsStatusPill(label = kindLabel, tone = tone)
                Text(
                    text = record.title,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                record.durationMs?.let { dur ->
                    Text(
                        text = formatDurationCompact(dur),
                        fontSize = 11.sp,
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
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (expanded) {
                record.thinking?.takeIf { it.isNotBlank() }?.let { thinking ->
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLowest,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "思考过程：\n${thinking.take(1200)}",
                            fontSize = 11.sp,
                            lineHeight = 16.sp,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(8.dp)
                        )
                    }
                }
                if (record.detail.isNotBlank()) {
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLowest,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = record.detail.take(2500),
                            fontSize = 11.sp,
                            lineHeight = 16.sp,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(8.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TimingLedgerTabContent(snapshot: DshTrajectorySnapshot) {
    // 1. Session-level KPI Summary Card
    val activeMs = snapshot.totalActiveDurationMs.coerceAtLeast(1L)
    val modelShare = (snapshot.totalModelDurationMs.toFloat() / activeMs.toFloat()).coerceIn(0f, 1f)
    val toolShare = (snapshot.totalToolDurationMs.toFloat() / activeMs.toFloat()).coerceIn(0f, 1f)
    val totalInWithCache = snapshot.totalInputTokens + snapshot.totalCacheReadTokens
    val cacheHitPct = if (totalInWithCache > 0L) {
        (snapshot.totalCacheReadTokens * 100.0 / totalInWithCache.toDouble())
    } else null

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text("会话耗时总览", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)

            // Model vs Tool proportional bar
            if (snapshot.totalActiveDurationMs > 0L) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(10.dp)
                        .clip(RoundedCornerShape(5.dp))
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

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LedgerMetricBox(
                    label = "模型推理",
                    value = formatDurationCompact(snapshot.totalModelDurationMs),
                    modifier = Modifier.weight(1f)
                )
                LedgerMetricBox(
                    label = "工具执行",
                    value = formatDurationCompact(snapshot.totalToolDurationMs),
                    modifier = Modifier.weight(1f)
                )
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LedgerMetricBox(
                    label = "平均首字 TTFT",
                    value = snapshot.avgTtftMs?.let(::formatDurationCompact) ?: "—",
                    modifier = Modifier.weight(1f)
                )
                LedgerMetricBox(
                    label = "平均输出速度",
                    value = snapshot.avgDecodeTokPerSec?.let { String.format(Locale.US, "%.1f tok/s", it) } ?: "—",
                    modifier = Modifier.weight(1f)
                )
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LedgerMetricBox(
                    label = "总 Token (入/出)",
                    value = "${formatTokensCompact(snapshot.totalInputTokens)} / ${formatTokensCompact(snapshot.totalOutputTokens)}",
                    modifier = Modifier.weight(1f)
                )
                LedgerMetricBox(
                    label = "缓存命中率",
                    value = cacheHitPct?.let { String.format(Locale.US, "%.0f%%", it) } ?: "—",
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }

    // 2. Per-turn ledger
    if (snapshot.turnLedger.isNotEmpty()) {
        Text("按轮次耗时账本", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
        snapshot.turnLedger.forEach { row ->
            TurnLedgerCard(row)
        }
    }

    // 3. Per-tool timing breakdown
    if (snapshot.toolLedger.isNotEmpty()) {
        Text("按工具耗时排行", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
        snapshot.toolLedger.forEach { row ->
            ToolTimingCard(row)
        }
    }
}

@Composable
private fun LedgerMetricBox(
    label: String,
    value: String,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
        modifier = modifier
    ) {
        Column(modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)) {
            Text(label, fontSize = 10.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            Text(
                text = value,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun TurnLedgerCard(row: DshTurnLedgerRow) {
    val active = (row.modelDurationMs + row.toolDurationMs).coerceAtLeast(1L)
    val modelRatio = (row.modelDurationMs.toFloat() / active.toFloat()).coerceIn(0f, 1f)
    val toolRatio = (row.toolDurationMs.toFloat() / active.toFloat()).coerceIn(0f, 1f)

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                DsStatusPill(
                    label = "第 ${row.turn} 轮",
                    tone = if (row.errorCount > 0) DsStatusTone.DANGER else DsStatusTone.NEUTRAL
                )
                Text(
                    text = row.userPromptPreview,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = formatDurationCompact(row.totalDurationMs),
                    fontSize = 11.5.sp,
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
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (row.inputTokens > 0L || row.outputTokens > 0L) {
                Text(
                    text = "Token：入 ${formatTokensCompact(row.inputTokens)} · 缓存 ${formatTokensCompact(row.cacheReadTokens)} · 出 ${formatTokensCompact(row.outputTokens)}" +
                        if (row.reasoningTokens > 0L) " · 推理 ${formatTokensCompact(row.reasoningTokens)}" else "",
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun ToolTimingCard(row: DshToolTimingRow) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = row.toolName,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "${row.callCount} 次" +
                        (if (row.errorCount > 0) "（失败 ${row.errorCount}）" else "") +
                        " · 均 ${formatDurationCompact(row.avgDurationMs)} · 峰值 ${formatDurationCompact(row.maxDurationMs)}",
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Text(
                text = formatDurationCompact(row.totalDurationMs),
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                fontFamily = FontFamily.Monospace,
                color = if (row.errorCount > 0) AppColors.danger else AppColors.warning
            )
        }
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
