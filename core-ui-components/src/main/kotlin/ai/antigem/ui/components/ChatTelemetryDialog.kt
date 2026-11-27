package ai.antigem.ui.components

import ai.antigem.core.resources.R
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.MetricSource
import ai.antigem.domain.model.SessionUsageSummary
import ai.antigem.domain.model.TurnUsageStats
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsProgress
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.dsGroupedCardColor
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private fun formatDurationCompact(ms: Long): String = when {
    ms <= 0L -> "未知"
    ms < 1000L -> "$ms 毫秒"
    ms < 60_000L -> {
        val sec = ms / 1000.0
        if (sec >= 10.0) "${sec.toInt()} 秒" else String.format(Locale.US, "%.1f 秒", sec)
    }
    else -> "${ms / 60_000L} 分 ${(ms % 60_000L) / 1000L} 秒"
}

private fun formatCompactionTime(ms: Long): String {
    if (ms <= 0L) return ""
    return SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(ms))
}

/**
 * Clean developer-tool telemetry dialog organized into grouped key-value sections:
 * 1. 当前上下文 (Context Window occupancy, capacity, compaction threshold & history, token groups)
 * 2. 最近轮次 (Active / Latest Turn usage)
 * 3. 会话累计 (Session cumulative totals, model breakdown, conversation stats)
 *
 * No colorful metric cards, no decorative charts or icon boxes.
 */
@Composable
fun ChatTelemetryDialog(
    conversation: Conversation?,
    messages: List<ChatMessage>,
    onOpenSystemPrompt: (() -> Unit)? = null,
    onDismiss: () -> Unit,
    contextState: ContextWindowState = ContextWindowState.EMPTY,
    sessionUsage: SessionUsageSummary = SessionUsageSummary.EMPTY,
    activeTurnUsage: TurnUsageStats? = null,
    reportedUsage: ai.antigem.domain.model.ReportedTokenUsage? = null
) {
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(AntiGemDesign.radii.sheet),
            color = dsGroupedCardColor(),
            border = BorderStroke(AntiGemDesign.borders.hairline, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
            modifier = Modifier.fillMaxWidth(0.95f).heightIn(max = (androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp * 0.84f).dp)
        ) {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                ChatTelemetryContent(conversation, messages, onOpenSystemPrompt, onDismiss, contextState, sessionUsage, activeTurnUsage, reportedUsage)
            }
        }
    }
}

@Composable
fun ChatTelemetryContent(
    conversation: Conversation?,
    messages: List<ChatMessage>,
    onOpenSystemPrompt: (() -> Unit)? = null,
    onDismiss: () -> Unit,
    contextState: ContextWindowState = ContextWindowState.EMPTY,
    sessionUsage: SessionUsageSummary = SessionUsageSummary.EMPTY,
    activeTurnUsage: TurnUsageStats? = null,
    reportedUsage: ai.antigem.domain.model.ReportedTokenUsage? = null
) {
    val numberFormat = NumberFormat.getNumberInstance(Locale.US)
    val dividerColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)

    // Session totals (prefer authoritative SessionUsageSummary, fall back to message aggregation)
    val turnsWithUsage = messages.mapNotNull { it.tokenUsage }
    val useSummary = sessionUsage.hasAnyData
    val totalPromptTokens = if (useSummary) sessionUsage.totalInputTokens else turnsWithUsage.sumOf { it.promptTokens.toLong() }
    val totalOutputTokens = if (useSummary) sessionUsage.totalOutputTokens else turnsWithUsage.sumOf { it.outputTokens.toLong() }
    val totalReasoningTokens = if (useSummary) sessionUsage.totalReasoningTokens else turnsWithUsage.sumOf { it.reasoningTokens.toLong() }
    val totalCachedTokens = if (useSummary) sessionUsage.totalCacheReadTokens else turnsWithUsage.sumOf { it.cachedTokens.toLong() }
    val totalCreationTokens = if (useSummary) sessionUsage.totalCacheWriteTokens else turnsWithUsage.sumOf { it.cacheCreationTokens.toLong() }
    val totalCombinedTokens = if (useSummary) sessionUsage.totalTokens else (totalPromptTokens + totalOutputTokens + totalReasoningTokens)
    val totalRequests = if (useSummary) sessionUsage.totalRequests else turnsWithUsage.sumOf { it.requestCount }
    val totalDurationMs = if (useSummary) sessionUsage.totalDurationMs else turnsWithUsage.sumOf { it.durationMs }
    val totalCostUsd = if (useSummary) sessionUsage.totalCostUsd else turnsWithUsage.mapNotNull { it.costUsd }.takeIf { it.isNotEmpty() }?.sum()

    val cacheEfficiencyPct = if (totalCachedTokens > 0 && (totalPromptTokens + totalCachedTokens) > 0) {
        ((totalCachedTokens.toDouble() / (totalPromptTokens + totalCachedTokens)) * 100.0).toInt().coerceIn(0, 100)
    } else 0

    val resolvedTurnUsage: TurnUsageStats? = activeTurnUsage ?: messages.lastOrNull { it.role == MessageRole.ASSISTANT }?.let { last ->
        last.turnUsage ?: last.tokenUsage?.let { u ->
            TurnUsageStats(
                turnId = last.nativeTurnId ?: last.id,
                modelId = u.model ?: last.modelId,
                inputTokens = u.promptTokens,
                outputTokens = u.outputTokens,
                reasoningTokens = u.reasoningTokens,
                cacheReadTokens = u.cachedTokens,
                cacheWriteTokens = u.cacheCreationTokens,
                requestCount = u.requestCount,
                durationMs = u.durationMs,
                firstTokenLatencyMs = u.firstTokenLatencyMs,
                tokensPerSecond = u.tokensPerSecond,
                costUsd = u.costUsd,
                source = u.source,
                updatedAtMs = u.updatedAtMs,
                isLive = last.isStreaming
            )
        }
    }

    val userMessagesCount = messages.count { it.role == MessageRole.USER }
    val assistantMessagesCount = messages.count { it.role == MessageRole.ASSISTANT }
    val toolsExecutedCount = messages.sumOf { it.toolCalls.size }

    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "上下文与用量统计",
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = conversation?.title?.takeIf { it.isNotBlank() } ?: stringResource(R.string.chat_telemetry_current_chat),
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    DsButton(
                        text = stringResource(R.string.accounts_ui_close),
                        onClick = onDismiss,
                        kind = DsButtonKind.TEXT
                    )
                }

                DsHairlineDivider(modifier = Modifier.padding(vertical = 8.dp))

                Column(Modifier.fillMaxWidth()) {
                    // Section 1: Context Window
                    TelemetryGroupHeader(
                        title = "当前上下文",
                        badgeSource = contextState.currentTokens.source.takeIf { it != MetricSource.EXACT && contextState.hasAnyData }
                    )

                    val fraction = contextState.usageFraction
                    if (fraction != null) {
                        val barTone = when {
                            contextState.isCompacting -> DsStatusTone.WARNING
                            fraction >= 0.90f -> DsStatusTone.DANGER
                            fraction >= 0.75f -> DsStatusTone.WARNING
                            else -> DsStatusTone.NEUTRAL
                        }
                        DsProgress(
                            progress = fraction,
                            tone = barTone,
                            modifier = Modifier.padding(vertical = 6.dp)
                        )
                    } else if (contextState.isCompacting) {
                        DsLoadingRow(label = "正在压缩上下文…")
                    }

                    val usedText = contextState.currentTokens.value?.let { "${numberFormat.format(it)} tokens" } ?: "未知"
                    val maxText = contextState.maxContextTokens.value?.takeIf { it > 0 }?.let { "${numberFormat.format(it)} tokens" } ?: "未知"
                    val pctText = fraction?.let { " (${(it * 100f).toInt()}%)" }.orEmpty()
                    TelemetryKeyValueRow("当前占用", "$usedText$pctText")
                    TelemetryKeyValueRow("模型容量", maxText)
                    contextState.remainingTokens?.let { rem ->
                        TelemetryKeyValueRow("剩余容量", "${numberFormat.format(rem)} tokens")
                    }
                    contextState.autoCompactionThresholdTokens.value?.takeIf { it > 0 }?.let { th ->
                        val suffix = if (contextState.autoCompactionThresholdTokens.source == MetricSource.ESTIMATED) " (估算)" else ""
                        TelemetryKeyValueRow("自动压缩阈值", "${numberFormat.format(th)} tokens$suffix")
                    }
                    if (contextState.compactionCount > 0 || contextState.lastCompaction != null) {
                        val last = contextState.lastCompaction
                        val before = last?.beforeTokens
                        val after = last?.afterTokens
                        val delta = if (before != null && after != null) {
                            " (${formatTelemetryTokens(before)} → ${formatTelemetryTokens(after)})"
                        } else ""
                        TelemetryKeyValueRow("压缩次数", "${contextState.compactionCount} 次$delta")
                    }
                    if (contextState.tokenGroups.isNotEmpty()) {
                        Spacer(Modifier.height(4.dp))
                        contextState.tokenGroups.forEach { group ->
                            TelemetryKeyValueRow("  ${group.name}", "${numberFormat.format(group.tokens)} tokens")
                        }
                    }

                    // Section 2: Active / Latest Turn
                    if (resolvedTurnUsage != null) {
                        HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp), color = dividerColor)
                        TelemetryGroupHeader(
                            title = if (resolvedTurnUsage.isLive) "当前轮次（实时）" else "最近轮次",
                            badgeSource = resolvedTurnUsage.source.takeIf { it != MetricSource.EXACT }
                        )
                        resolvedTurnUsage.modelId?.takeIf { it.isNotBlank() }?.let { m ->
                            TelemetryKeyValueRow("模型", shortModelName(m))
                        }
                        if (resolvedTurnUsage.durationMs > 0) {
                            TelemetryKeyValueRow("执行时间", formatDurationCompact(resolvedTurnUsage.durationMs))
                        }
                        TelemetryKeyValueRow("输入", "${numberFormat.format(resolvedTurnUsage.inputTokens)} tokens")
                        TelemetryKeyValueRow("输出", "${numberFormat.format(resolvedTurnUsage.outputTokens)} tokens")
                        if (resolvedTurnUsage.reasoningTokens > 0) {
                            TelemetryKeyValueRow("推理", "${numberFormat.format(resolvedTurnUsage.reasoningTokens)} tokens")
                        }
                        if (resolvedTurnUsage.cacheReadTokens > 0) {
                            TelemetryKeyValueRow("缓存读取", "${numberFormat.format(resolvedTurnUsage.cacheReadTokens)} tokens")
                            resolvedTurnUsage.cacheHitFraction?.let { ratio ->
                                TelemetryKeyValueRow("缓存命中", "${(ratio * 100f).toInt()}%")
                            }
                        }
                        if (resolvedTurnUsage.cacheWriteTokens > 0) {
                            TelemetryKeyValueRow("缓存写入", "${numberFormat.format(resolvedTurnUsage.cacheWriteTokens)} tokens")
                        }
                        if (resolvedTurnUsage.requestCount > 0) {
                            TelemetryKeyValueRow("模型请求", "${resolvedTurnUsage.requestCount} 次")
                        }
                        resolvedTurnUsage.costUsd?.takeIf { it > 0.0 }?.let { c ->
                            TelemetryKeyValueRow("本轮费用", String.format(Locale.US, "$%.4f", c))
                        }
                    }

                    // Section 3: Session Cumulative
                    HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp), color = dividerColor)
                    if (reportedUsage != null) {
                        TelemetryGroupHeader(title = "Agent 报告用量")
                        listOf("输入" to reportedUsage.inputTokens, "输出" to reportedUsage.outputTokens, "缓存读取" to reportedUsage.cacheReadTokens).forEach { (label, count) ->
                            TelemetryKeyValueRow(label, count?.let { "${numberFormat.format(it)} tokens" } ?: "未知")
                        }
                    } else {
                    TelemetryGroupHeader(
                        title = "会话累计",
                        badgeSource = sessionUsage.source.takeIf { useSummary && it != MetricSource.EXACT && it != MetricSource.UNKNOWN }
                    )
                    if (!useSummary && turnsWithUsage.isEmpty()) {
                        Text("暂无会话累计用量", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else {
                    TelemetryKeyValueRow("累计输入", "${numberFormat.format(totalPromptTokens)} tokens")
                    TelemetryKeyValueRow("累计输出", "${numberFormat.format(totalOutputTokens)} tokens")
                    if (totalReasoningTokens > 0L) {
                        TelemetryKeyValueRow("累计推理", "${numberFormat.format(totalReasoningTokens)} tokens")
                    }
                    if (totalCachedTokens > 0L) {
                        TelemetryKeyValueRow("累计缓存读取", "${numberFormat.format(totalCachedTokens)} ($cacheEfficiencyPct%)")
                    }
                    if (totalCreationTokens > 0L) {
                        TelemetryKeyValueRow("累计缓存写入", "${numberFormat.format(totalCreationTokens)} tokens")
                    }
                    TelemetryKeyValueRow("总计", "${numberFormat.format(totalCombinedTokens)} tokens")
                    if (totalRequests > 0) {
                        TelemetryKeyValueRow("模型请求总数", "$totalRequests 次")
                    }
                    if (totalDurationMs > 0L) {
                        TelemetryKeyValueRow("累计耗时", formatDurationCompact(totalDurationMs))
                    }
                    totalCostUsd?.takeIf { it > 0.0 }?.let { c ->
                        TelemetryKeyValueRow("累计费用", String.format(Locale.US, "$%.4f", c))
                    }

                    if (sessionUsage.modelRecords.isNotEmpty()) {
                        HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp), color = dividerColor)
                        TelemetryGroupHeader(title = "模型记录")
                        sessionUsage.modelRecords.forEach { rec ->
                            val costPart = rec.costUsd?.takeIf { it > 0.0 }?.let { String.format(Locale.US, " · $%.4f", it) }.orEmpty()
                            TelemetryKeyValueRow(
                                label = shortModelName(rec.modelId),
                                value = "↑${formatTelemetryTokens(rec.inputTokens)} ↓${formatTelemetryTokens(rec.outputTokens)}$costPart"
                            )
                        }
                    }

                    if (sessionUsage.compactionRecords.isNotEmpty()) {
                        HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp), color = dividerColor)
                        TelemetryGroupHeader(title = "压缩记录")
                        sessionUsage.compactionRecords.forEach { rec ->
                            val before = rec.beforeTokens
                            val after = rec.afterTokens
                            val delta = if (before != null && after != null) {
                                "${formatTelemetryTokens(before)} → ${formatTelemetryTokens(after)}"
                            } else {
                                rec.summary.ifBlank { "已压缩" }
                            }
                            TelemetryKeyValueRow(
                                label = formatCompactionTime(rec.timestampMs).ifBlank { "压缩" },
                                value = delta
                            )
                        }
                    }

                    }
                    }

                    // Section 4: Session Metadata
                    HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp), color = dividerColor)
                    TelemetryGroupHeader(title = "执行记录")
                    TelemetryKeyValueRow("当前模型", conversation?.modelId?.takeIf { it.isNotBlank() }?.let(::shortModelName) ?: "默认")
                    TelemetryKeyValueRow("用户轮次", "$userMessagesCount")
                    TelemetryKeyValueRow("助手回复", "$assistantMessagesCount")
                    TelemetryKeyValueRow("工具调用", "$toolsExecutedCount")

                    if (onOpenSystemPrompt != null) {
                        DsHairlineDivider(modifier = Modifier.padding(vertical = 10.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = stringResource(R.string.chat_telemetry_dialog_chat_system_prompt),
                                fontSize = 13.5.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f)
                            )
                            DsButton(
                                text = stringResource(R.string.chat_screen_edit),
                                onClick = { onDismiss(); onOpenSystemPrompt() },
                                kind = DsButtonKind.TEXT
                            )
                        }
                    }
                }
    }
}

@Composable
private fun TelemetryGroupHeader(
    title: String,
    badgeSource: MetricSource? = null
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 2.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = title,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface
        )
        if (badgeSource != null) {
            MetricSourceBadge(badgeSource)
        }
    }
}

@Composable
private fun TelemetryKeyValueRow(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = label,
            fontSize = 13.5.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = value,
            fontSize = 13.5.sp,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.End,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}
