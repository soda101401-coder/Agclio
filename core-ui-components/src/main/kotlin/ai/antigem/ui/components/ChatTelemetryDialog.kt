package ai.antigem.ui.components

import ai.antigem.core.resources.R
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.MetricSource
import ai.antigem.domain.model.SessionUsageSummary
import ai.antigem.domain.model.TokenUsage
import ai.antigem.domain.model.TurnUsageStats
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsDisclosureHeader
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsMetricBar
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsSegmentedContent
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSlidingSelector
import ai.antigem.ui.designsystem.DsSlidingSelectorSize
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsStatusTone
import java.text.NumberFormat
import java.util.Locale
import ai.antigem.ui.designsystem.DsSpacedColumn

// Pick one source for counters, timing and payload. A supplement is not a turn boundary.
internal fun latestTelemetryReply(conversationId: String?, messages: List<ChatMessage>): ChatMessage? {
    if (conversationId.isNullOrBlank()) return null
    val start = messages.indexOfLast { it.role == MessageRole.USER && !it.isSupplement }
    if (start < 0 || messages[start].conversationId != conversationId) return null
    var latest: ChatMessage? = null
    var turnId: String? = null
    for (i in messages.lastIndex downTo start + 1) {
        val reply = messages[i]
        if (reply.conversationId != conversationId) return null
        if (reply.role != MessageRole.ASSISTANT) continue
        val id = reply.nativeTurnId?.takeIf { it.isNotBlank() } ?: reply.turnUsage?.turnId?.takeIf { it.isNotBlank() }
        if (turnId != null && id != null && id != turnId) break
        if (turnId == null) turnId = id
        if (latest == null) latest = reply
        if (reply.turnUsage != null || reply.tokenUsage != null || !reply.nativeReportedTokens.isNullOrEmpty()) return reply
    }
    return latest
}

private enum class TelemetryScopeTab {
    TURN,
    SESSION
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
    reportedUsage: ai.antigem.domain.model.ReportedTokenUsage? = null,
    nativeContextActions: (@Composable () -> Unit)? = null,
    headerActions: (@Composable () -> Unit)? = null,
    focusMessage: ChatMessage? = null,
    onViewRawPayload: ((String) -> Unit)? = null
) {
    val numberFormat = remember { NumberFormat.getNumberInstance(Locale.US) }
    val isReplyFocus = focusMessage != null

    // Session totals (prefer authoritative SessionUsageSummary, fall back to message aggregation)
    val turnsWithUsage = remember(messages) { messages.mapNotNull { it.tokenUsage } }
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
    val totalCostCurrency = if (useSummary) sessionUsage.costCurrency else turnsWithUsage.firstNotNullOfOrNull { it.costCurrency }
    val sessionQuotaDelta = sessionUsage.quotaDeltaLabel?.takeIf { it.isNotBlank() }

    val cacheDenom = totalPromptTokens + totalCachedTokens
    val cacheEfficiencyFraction = if (totalCachedTokens > 0L && cacheDenom > 0L) {
        (totalCachedTokens.toDouble() / cacheDenom.toDouble()).toFloat().coerceIn(0f, 1f)
    } else null
    val cacheEfficiencyPct = cacheEfficiencyFraction?.let { (it * 100f).toInt() } ?: 0

    // Resolve single-turn view data (either focused reply or latest/active turn)
    val targetMessage = focusMessage ?: remember(conversation?.id, messages) {
        latestTelemetryReply(conversation?.id, messages)
    }
    val resolvedTurnStats = targetMessage?.let { reply ->
        reply.turnUsage ?: reply.tokenUsage?.toTurnUsageStats(reply) ?: activeTurnUsage?.takeIf {
            focusMessage == null && it.turnId.isNotBlank() && it.turnId == (reply.nativeTurnId ?: reply.id)
        }
    }
    val turnNativeCounters = targetMessage?.nativeReportedTokens
    val turnUsageForBody: TokenUsage? = when {
        focusMessage?.tokenUsage != null -> focusMessage.tokenUsage
        resolvedTurnStats != null -> resolvedTurnStats.toTokenUsage(
            fallbackStepCount = targetMessage?.tokenUsage?.stepCount ?: 0
        )
        else -> targetMessage?.tokenUsage
    }
    val turnDurationMs: Long? = when {
        focusMessage != null -> focusMessage.replyDurationMs ?: focusMessage.tokenUsage?.durationMs?.takeIf { it > 0L }
        resolvedTurnStats != null && resolvedTurnStats.durationMs > 0L -> resolvedTurnStats.durationMs
        else -> targetMessage?.replyDurationMs ?: targetMessage?.tokenUsage?.durationMs?.takeIf { it > 0L }
    }
    val turnPayload = targetMessage?.let { it.rawContent ?: it.rawPayload }?.takeIf(String::isNotBlank)
    val turnViewPayload: (() -> Unit)? = if (onViewRawPayload != null && turnPayload != null) {
        { onViewRawPayload(turnPayload) }
    } else null

    val hasTurnData = turnNativeCounters != null || turnUsageForBody != null || (turnDurationMs != null && turnDurationMs > 0L)
    val hasSessionData = reportedUsage != null || useSummary || turnsWithUsage.isNotEmpty() || messages.isNotEmpty()

    val userMessagesCount = remember(messages) { messages.count { it.role == MessageRole.USER } }
    val assistantMessagesCount = remember(messages) { messages.count { it.role == MessageRole.ASSISTANT } }
    val toolsExecutedCount = remember(messages) { messages.sumOf { it.toolCalls.size } }

    var selectedTab by remember(conversation?.id, focusMessage?.id, hasTurnData) {
        mutableStateOf(if (hasTurnData) TelemetryScopeTab.TURN else TelemetryScopeTab.SESSION)
    }

    var detailsExpanded by remember(conversation?.id, focusMessage?.id) { mutableStateOf(false) }
    BackHandler(enabled = detailsExpanded) { detailsExpanded = false }

    val headerBadgeSource: MetricSource? = when {
        selectedTab == TelemetryScopeTab.TURN && turnNativeCounters == null -> {
            val s = turnUsageForBody?.let {
                if (it.isEstimated && it.source == MetricSource.EXACT) MetricSource.ESTIMATED else it.source
            }
            s?.takeIf { it != MetricSource.EXACT && it != MetricSource.UNKNOWN }
        }
        selectedTab == TelemetryScopeTab.SESSION && useSummary -> {
            sessionUsage.source.takeIf { it != MetricSource.EXACT && it != MetricSource.UNKNOWN }
        }
        !isReplyFocus && contextState.hasAnyData -> {
            contextState.currentTokens.source.takeIf { it != MetricSource.EXACT && it != MetricSource.UNKNOWN }
        }
        else -> null
    }

    val turnTabLabel = when {
        isReplyFocus -> "该轮"
        resolvedTurnStats?.isLive == true -> "当前轮"
        else -> "本轮"
    }

    DsSpacedColumn(
        modifier = Modifier
            .fillMaxWidth()
            .padding(AgclioDesign.spacing.lg),
        verticalSpacing = AgclioDesign.spacing.md
    ) {
        // Dialog Header (no redundant high-contrast close button; dismiss via scrim/back)
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (isReplyFocus) stringResource(R.string.reply_usage_title) else "上下文与用量统计",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                val subtitle = conversation?.title?.takeIf { it.isNotBlank() }
                    ?: stringResource(R.string.chat_telemetry_current_chat)
                Text(
                    text = subtitle,
                    style = AgclioDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            headerBadgeSource?.let { MetricSourceBadge(it) }
        }

        // Current context is independent of the selected usage scope.
        if (!isReplyFocus) {
            ContextWindowSummaryCard(
                contextState = contextState,
                numberFormat = numberFormat,
                nativeContextActions = nativeContextActions
            )
        }

        // Same-level capsule switcher (only shown when both scopes exist per docs/ui/chat.md)
        if (hasTurnData && hasSessionData) {
            val options = remember(turnTabLabel) {
                listOf(
                    DsSegmentOption(TelemetryScopeTab.TURN, turnTabLabel),
                    DsSegmentOption(TelemetryScopeTab.SESSION, "累计")
                )
            }
            DsSlidingSelector(
                options = options,
                selected = selectedTab,
                onSelect = { selectedTab = it },
                modifier = Modifier.fillMaxWidth(),
                style = DsSlidingSelectorStyle.HighContrast,
                equalWidth = true,
                size = DsSlidingSelectorSize.Compact
            )
        }

        val activeTab = when {
            !hasTurnData -> TelemetryScopeTab.SESSION
            !hasSessionData -> TelemetryScopeTab.TURN
            else -> selectedTab
        }

        DsSegmentedContent(
            selected = activeTab,
            indexOf = { it.ordinal },
            modifier = Modifier.fillMaxWidth(),
            label = "chat_telemetry_scope_tab"
        ) { tab ->
            if (tab == TelemetryScopeTab.TURN) {
                TurnUsageTotals(turnUsageForBody, turnNativeCounters)
            } else if (reportedUsage != null || useSummary || turnsWithUsage.isNotEmpty()) {
                UsageTokenPair(
                    input = if (reportedUsage != null) reportedUsage.inputTokens else totalPromptTokens,
                    output = if (reportedUsage != null) reportedUsage.outputTokens else totalOutputTokens,
                    cumulative = true
                )
            } else {
                Text(
                    text = "暂无会话累计用量",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        if (!isReplyFocus) {
            if (!detailsExpanded) {
                val turn = activeTab == TelemetryScopeTab.TURN
                val fraction = when {
                    turn && turnNativeCounters == null -> turnUsageForBody?.cacheReadFraction()
                    !turn && reportedUsage == null -> cacheEfficiencyFraction
                    else -> null
                }
                val duration = if (turn) turnDurationMs else totalDurationMs.takeIf { reportedUsage == null }
                val summary = listOfNotNull(
                    fraction?.let { "缓存命中率 ${(it * 100f).toInt()}%" },
                    duration?.takeIf { it > 0 }?.let { "耗时 ${formatTelemetryDuration(it)}" }
                ).joinToString(" · ")
                if (summary.isNotEmpty()) {
                    Text(summary, style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            DsDisclosureHeader(
                title = if (detailsExpanded) "收起详情" else "查看详情",
                expanded = detailsExpanded,
                onToggle = { detailsExpanded = !detailsExpanded }
            )
        }
        DsExpandableContent(expanded = isReplyFocus || detailsExpanded) {
            Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)) {
                if (!isReplyFocus) {
                    ContextWindowDetails(contextState, numberFormat)
                    headerActions?.invoke()
                }
                DsSegmentedContent(
                    selected = activeTab,
                    indexOf = { it.ordinal },
                    modifier = Modifier.fillMaxWidth(),
                    label = "chat_telemetry_scope_details"
                ) { tab ->
                    if (tab == TelemetryScopeTab.TURN) {
                        TurnUsageDetailsBody(
                            usage = turnUsageForBody,
                            onViewPayload = turnViewPayload,
                            onDismiss = onDismiss,
                            stepCount = turnUsageForBody?.stepCount ?: 0,
                            nativeCounters = turnNativeCounters,
                            responseDurationMs = turnDurationMs
                        )
                    } else {
                        SessionCumulativeBody(
                            conversation = conversation,
                            reportedUsage = reportedUsage,
                            useSummary = useSummary,
                            hasTurns = turnsWithUsage.isNotEmpty(),
                            totalReasoningTokens = totalReasoningTokens,
                            totalCachedTokens = totalCachedTokens,
                            totalCreationTokens = totalCreationTokens,
                            totalCombinedTokens = totalCombinedTokens,
                            totalRequests = totalRequests,
                            totalDurationMs = totalDurationMs,
                            totalCostUsd = totalCostUsd,
                            totalCostCurrency = totalCostCurrency,
                            sessionQuotaDelta = sessionQuotaDelta,
                            cacheEfficiencyFraction = cacheEfficiencyFraction,
                            cacheEfficiencyPct = cacheEfficiencyPct,
                            modelRecords = sessionUsage.modelRecords,
                            compactionRecords = sessionUsage.compactionRecords,
                            userMessagesCount = userMessagesCount,
                            assistantMessagesCount = assistantMessagesCount,
                            toolsExecutedCount = toolsExecutedCount,
                            numberFormat = numberFormat,
                            onOpenSystemPrompt = onOpenSystemPrompt,
                            onDismiss = onDismiss
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ContextWindowSummaryCard(
    contextState: ContextWindowState,
    numberFormat: NumberFormat,
    nativeContextActions: (@Composable () -> Unit)?
) {
    val fraction = contextState.usageFraction
    val usedVal = contextState.currentTokens.value
    val maxVal = contextState.maxContextTokens.value?.takeIf { it > 0 }
    val usedText = usedVal?.let { "${numberFormat.format(it)} tokens" } ?: "未知"
    val maxText = maxVal?.let { "${numberFormat.format(it)} tokens" } ?: "未知"

    DsGroupedCard {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.sm),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
        ) {
            val summaryHeaderState = when {
                fraction != null && usedVal != null && maxVal != null -> 2
                contextState.isCompacting -> 1
                else -> 0
            }
            DsMorphingContent(
                targetState = summaryHeaderState,
                modifier = Modifier.fillMaxWidth(),
                label = "context_window_summary_header"
            ) { state ->
                when (state) {
                    2 -> if (fraction != null && usedVal != null && maxVal != null) {
                        val barTone = when {
                            contextState.isCompacting -> DsStatusTone.WARNING
                            fraction >= 0.90f -> DsStatusTone.DANGER
                            fraction >= 0.75f -> DsStatusTone.WARNING
                            else -> DsStatusTone.NEUTRAL
                        }
                        val compactBarValue = "${formatTelemetryTokens(usedVal)} / ${formatTelemetryTokens(maxVal)} (${(fraction * 100f).toInt()}%)"
                        DsMetricBar(
                            label = "当前上下文",
                            value = compactBarValue,
                            fraction = fraction,
                            tone = barTone,
                            modifier = Modifier.padding(top = AgclioDesign.spacing.xs, bottom = AgclioDesign.spacing.xs)
                        )
                    }
                    1 -> DsLoadingRow(label = "正在压缩上下文…")
                    else -> Unit
                }
            }

            if (fraction == null) {
                CleanStatRow("当前上下文", "$usedText / $maxText")
            } else {
                CleanStatRow(
                    "剩余容量",
                    contextState.remainingTokens?.let { "${numberFormat.format(it)} tokens" } ?: "—"
                )
            }
            nativeContextActions?.invoke()
        }
    }
}

@Composable
private fun ContextWindowDetails(contextState: ContextWindowState, numberFormat: NumberFormat) {
    DsGroupedCard {
        Column(
            modifier = Modifier.fillMaxWidth()
                .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.sm),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
        ) {
            CleanStatRow("当前占用", contextState.currentTokens.value?.let { "${numberFormat.format(it)} tokens" } ?: "未知")
            CleanStatRow("模型容量", contextState.maxContextTokens.value?.takeIf { it > 0 }?.let { "${numberFormat.format(it)} tokens" } ?: "未知")
            CleanStatRow(
                "自动压缩阈值",
                contextState.autoCompactionThresholdTokens.value?.takeIf { it > 0 }?.let { th ->
                    val suffix = if (contextState.autoCompactionThresholdTokens.source == MetricSource.ESTIMATED) " (估算)" else ""
                    "${numberFormat.format(th)} tokens$suffix"
                } ?: "—",
            )
            run {
                val last = contextState.lastCompaction
                val before = last?.beforeTokens
                val after = last?.afterTokens
                val delta = if (before != null && after != null) {
                    " (${formatTelemetryTokens(before)} → ${formatTelemetryTokens(after)})"
                } else ""
                CleanStatRow("压缩次数", "${contextState.compactionCount} 次$delta")
            }
            if (contextState.tokenGroups.isNotEmpty()) {
                DsHairlineDivider(modifier = Modifier.padding(vertical = AgclioDesign.spacing.xs))
                contextState.tokenGroups.forEach { group ->
                    CleanStatRow(group.name, "${numberFormat.format(group.tokens)} tokens")
                }
            }

        }
    }
}

@Composable
private fun SessionCumulativeBody(
    conversation: Conversation?,
    reportedUsage: ai.antigem.domain.model.ReportedTokenUsage?,
    useSummary: Boolean,
    hasTurns: Boolean,
    totalReasoningTokens: Long,
    totalCachedTokens: Long,
    totalCreationTokens: Long,
    totalCombinedTokens: Long,
    totalRequests: Int,
    totalDurationMs: Long,
    totalCostUsd: Double?,
    totalCostCurrency: String?,
    sessionQuotaDelta: String?,
    cacheEfficiencyFraction: Float?,
    cacheEfficiencyPct: Int,
    modelRecords: List<ai.antigem.domain.model.ModelUsageRecord>,
    compactionRecords: List<ai.antigem.domain.model.ContextCompactionRecord>,
    userMessagesCount: Int,
    assistantMessagesCount: Int,
    toolsExecutedCount: Int,
    numberFormat: NumberFormat,
    onOpenSystemPrompt: (() -> Unit)?,
    onDismiss: () -> Unit
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
    ) {
        if (reportedUsage != null) {
            DsGroupedCard {
                Column(Modifier.padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.xs)) {
                    CleanStatRow(
                        "缓存读取",
                        reportedUsage.cacheReadTokens?.let { "${numberFormat.format(it)} tokens" } ?: "未知"
                    )
                }
            }
        } else if (useSummary || hasTurns) {
            if (totalCachedTokens > 0L) {
                DsGroupedCard {
                    Column(
                        modifier = Modifier.padding(AgclioDesign.spacing.md),
                        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
                    ) {
                        DsMetricBar(
                            label = "累计缓存命中率",
                            value = "$cacheEfficiencyPct%",
                            fraction = cacheEfficiencyFraction,
                            tone = DsStatusTone.SUCCESS
                        )
                        CleanStatRow("累计缓存读取", "${numberFormat.format(totalCachedTokens)} tokens")
                    }
                }
            }

            DsGroupedCard {
                Column(Modifier.padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.xs)) {
                    CleanStatRow("总计", "${numberFormat.format(totalCombinedTokens)} tokens")
                    if (totalReasoningTokens > 0L) {
                        CleanStatRow("累计推理", "${numberFormat.format(totalReasoningTokens)} tokens")
                    }
                    if (totalCreationTokens > 0L) {
                        CleanStatRow("累计缓存写入", "${numberFormat.format(totalCreationTokens)} tokens")
                    }
                    if (totalDurationMs > 0L) {
                        CleanStatRow("累计耗时", formatTelemetryDuration(totalDurationMs, unknownNonPositive = true))
                    }
                    if (totalRequests > 0) {
                        CleanStatRow("模型请求总数", "$totalRequests 次")
                    }
                    totalCostUsd?.takeIf { it > 0.0 }?.let { c ->
                        CleanStatRow("累计费用", formatTelemetryCost(c, totalCostCurrency))
                    }
                    sessionQuotaDelta?.let { delta ->
                        CleanStatRow("累计额度消耗", delta)
                    }
                    DsHairlineDivider(modifier = Modifier.padding(vertical = AgclioDesign.spacing.xs))
                    CleanStatRow("当前模型", conversation?.modelId?.takeIf { it.isNotBlank() }?.let(::shortModelName) ?: "默认")
                    CleanStatRow("用户轮次 / 助手回复", "$userMessagesCount / $assistantMessagesCount")
                    CleanStatRow("工具调用", "$toolsExecutedCount 次")
                }
            }

            val totalRecords = modelRecords.size + compactionRecords.size
            if (totalRecords > 0) {
                var recordsExpanded by remember(conversation?.id, totalRecords) { mutableStateOf(false) }
                DsGroupedCard {
                    Column(Modifier.padding(horizontal = AgclioDesign.spacing.xs, vertical = AgclioDesign.spacing.xs)) {
                        DsDisclosureHeader(
                            title = "模型与压缩记录",
                            summary = "$totalRecords 条",
                            expanded = recordsExpanded,
                            onToggle = { recordsExpanded = !recordsExpanded },
                            compact = true
                        )
                        DsExpandableContent(expanded = recordsExpanded) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = AgclioDesign.spacing.sm, vertical = AgclioDesign.spacing.xs)
                            ) {
                                if (modelRecords.isNotEmpty()) {
                                    DsHairlineDivider(modifier = Modifier.padding(bottom = AgclioDesign.spacing.xs))
                                    modelRecords.forEach { rec ->
                                        val costPart = rec.costUsd?.takeIf { it > 0.0 }?.let { " · " + formatTelemetryCost(it, totalCostCurrency) }.orEmpty()
                                        CleanStatRow(
                                            label = shortModelName(rec.modelId),
                                            value = "↑${formatTelemetryTokens(rec.inputTokens)} ↓${formatTelemetryTokens(rec.outputTokens)}$costPart"
                                        )
                                    }
                                }
                                if (compactionRecords.isNotEmpty()) {
                                    DsHairlineDivider(modifier = Modifier.padding(vertical = AgclioDesign.spacing.xs))
                                    compactionRecords.forEach { rec ->
                                        val before = rec.beforeTokens
                                        val after = rec.afterTokens
                                        val delta = if (before != null && after != null) {
                                            "${formatTelemetryTokens(before)} → ${formatTelemetryTokens(after)}"
                                        } else {
                                            rec.summary.ifBlank { "已压缩" }
                                        }
                                        CleanStatRow(
                                            label = formatTelemetryTime(rec.timestampMs).ifBlank { "压缩" },
                                            value = delta
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        if (onOpenSystemPrompt != null) {
            DsGroupedCard {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.xs),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                ) {
                    Text(
                        text = stringResource(R.string.chat_telemetry_dialog_chat_system_prompt),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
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

private fun TokenUsage.toTurnUsageStats(message: ChatMessage): TurnUsageStats = TurnUsageStats(
    turnId = message.nativeTurnId ?: message.id,
    modelId = model ?: message.modelId,
    inputTokens = promptTokens,
    outputTokens = outputTokens,
    reasoningTokens = reasoningTokens,
    cacheReadTokens = cachedTokens,
    cacheWriteTokens = cacheCreationTokens,
    requestCount = requestCount,
    durationMs = durationMs,
    firstTokenLatencyMs = firstTokenLatencyMs,
    tokensPerSecond = tokensPerSecond,
    costUsd = costUsd,
    costCurrency = costCurrency,
    costDetail = costDetail,
    quotaDeltaLabel = quotaDeltaLabel,
    source = source,
    updatedAtMs = updatedAtMs,
    isLive = message.isStreaming
)

private fun TurnUsageStats.toTokenUsage(fallbackStepCount: Int = 0): TokenUsage = TokenUsage(
    promptTokens = inputTokens,
    outputTokens = outputTokens,
    reasoningTokens = reasoningTokens,
    cachedTokens = cacheReadTokens,
    cacheCreationTokens = cacheWriteTokens,
    durationMs = durationMs,
    firstTokenLatencyMs = firstTokenLatencyMs,
    tokensPerSecond = tokensPerSecond,
    model = modelId,
    costUsd = costUsd,
    costCurrency = costCurrency,
    costDetail = costDetail,
    quotaDeltaLabel = quotaDeltaLabel,
    isEstimated = source == MetricSource.ESTIMATED,
    stepCount = fallbackStepCount,
    requestCount = requestCount,
    source = source,
    updatedAtMs = updatedAtMs
)
