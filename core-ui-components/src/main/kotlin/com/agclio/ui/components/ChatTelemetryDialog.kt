package com.agclio.ui.components

import com.agclio.core.resources.R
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
import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.AiModel
import com.agclio.domain.model.ContextWindowState
import com.agclio.domain.model.Conversation
import com.agclio.domain.model.MessageRole
import com.agclio.domain.model.MetricSource
import com.agclio.domain.model.SessionUsageSummary
import com.agclio.domain.model.TokenUsage
import com.agclio.domain.model.TurnUsageStats
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsGroupedCard
import com.agclio.ui.designsystem.DsHairlineDivider
import com.agclio.ui.designsystem.DsLoadingRow
import com.agclio.ui.designsystem.DsMetricBar
import com.agclio.ui.designsystem.DsMorphingContent
import com.agclio.ui.designsystem.DsSegmentedContent
import com.agclio.ui.designsystem.DsSegmentOption
import com.agclio.ui.designsystem.DsAdaptiveSlidingSelector
import com.agclio.ui.designsystem.DsSlidingSelectorSize
import com.agclio.ui.designsystem.DsSlidingSelectorStyle
import com.agclio.ui.designsystem.DsStatusTone
import java.text.NumberFormat
import java.util.Locale
import com.agclio.ui.designsystem.DsSpacedColumn
import com.agclio.ui.designsystem.DsSectionHeader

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
    reportedUsage: com.agclio.domain.model.ReportedTokenUsage? = null,
    nativeContextActions: (@Composable () -> Unit)? = null,
    headerActions: (@Composable () -> Unit)? = null,
    focusMessage: ChatMessage? = null,
    onViewRawPayload: ((String) -> Unit)? = null,
    modelCatalog: List<AiModel> = emptyList(),
) {
    val numberFormat = remember { NumberFormat.getNumberInstance(Locale.US) }
    val isReplyFocus = focusMessage != null
    val modelLabel: (String?) -> String? = remember(conversation?.agent, conversation?.acpProvider, modelCatalog) {
        { id -> telemetryModelLabel(id, modelCatalog, conversation?.agent ?: AgentKind.AGY, conversation?.acpProvider) }
    }

    // Session totals (prefer authoritative SessionUsageSummary, fall back to message aggregation)
    val turnsWithUsage = remember(messages) { messages.mapNotNull { it.tokenUsage } }
    val useSummary = sessionUsage.hasAnyData
    val totalPromptTokens = if (useSummary) sessionUsage.totalInputTokens else turnsWithUsage.sumOf { it.promptTokens.toLong() }
    val totalOutputTokens = if (useSummary) sessionUsage.totalOutputTokens else turnsWithUsage.sumOf { it.outputTokens.toLong() }
    val totalReasoningTokens = if (useSummary) sessionUsage.totalReasoningTokens else turnsWithUsage.sumOf { it.reasoningTokens.toLong() }
    val totalCachedTokens = if (useSummary) sessionUsage.totalCacheReadTokens else turnsWithUsage.sumOf { it.cachedTokens.toLong() }
    val totalCreationTokens = if (useSummary) sessionUsage.totalCacheWriteTokens else turnsWithUsage.sumOf { it.cacheCreationTokens.toLong() }
    val totalCombinedTokens = if (useSummary) sessionUsage.totalTokens else turnsWithUsage.sumOf { it.totalTokens.toLong() }
    val totalRequests = if (useSummary) sessionUsage.totalRequests else turnsWithUsage.sumOf { it.requestCount }
    val totalDurationMs = if (useSummary) sessionUsage.totalDurationMs else turnsWithUsage.sumOf { it.durationMs }
    val totalCostUsd = sessionUsage.totalCostUsd
    val totalCostCurrency = sessionUsage.costCurrency
    val sessionQuotaDelta = sessionUsage.quotaDeltaLabel?.takeIf { it.isNotBlank() }

    val cacheEfficiencyFraction = if (useSummary) sessionUsage.cacheHitFraction else
        com.agclio.domain.model.normalizedCacheHit(totalPromptTokens, totalCachedTokens, totalCreationTokens)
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
        targetMessage?.tokenUsage != null -> targetMessage.tokenUsage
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
        isReplyFocus -> stringResource(R.string.chat_telemetry_turn_that)
        resolvedTurnStats?.isLive == true -> stringResource(R.string.chat_telemetry_turn_current)
        else -> stringResource(R.string.chat_telemetry_turn_this)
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
                    text = if (isReplyFocus) stringResource(R.string.reply_usage_title) else stringResource(R.string.chat_telemetry_context_and_usage),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                val subtitle = conversation?.title
                    ?.let(com.agclio.data.remote.PromptExpansion::cleanTitle)
                    ?.takeIf { it.isNotBlank() }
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
            val cumulativeTabLabel = stringResource(R.string.chat_telemetry_cumulative)
            val options = remember(turnTabLabel, cumulativeTabLabel) {
                listOf(
                    DsSegmentOption(TelemetryScopeTab.TURN, turnTabLabel),
                    DsSegmentOption(TelemetryScopeTab.SESSION, cumulativeTabLabel)
                )
            }
            DsAdaptiveSlidingSelector(
                options = options,
                selected = selectedTab,
                onSelect = { selectedTab = it },
                modifier = Modifier.fillMaxWidth(),
                style = DsSlidingSelectorStyle.HighContrast,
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
                    input = if (reportedUsage != null) reportedUsage.inputTokens else totalPromptTokens.takeIf { it > 0L },
                    output = if (reportedUsage != null) reportedUsage.outputTokens else totalOutputTokens.takeIf { it > 0L },
                    cumulative = true,
                    normalized = reportedUsage == null,
                )
            } else {
                Text(
                    text = stringResource(R.string.chat_telemetry_no_session_usage),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        if (!isReplyFocus) {
            ContextWindowDetails(contextState, numberFormat, modelLabel)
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
                    responseDurationMs = turnDurationMs,
                    modelLabel = modelLabel,
                    reportedModelId = turnUsageForBody?.model ?: targetMessage?.modelId,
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
                    totalCombinedTokens = if (reportedUsage != null) null else totalCombinedTokens.takeIf { it > 0L },
                    totalRequests = totalRequests,
                    totalDurationMs = totalDurationMs,
                    totalCostUsd = totalCostUsd,
                    totalCostCurrency = totalCostCurrency,
                    totalCostEstimated = useSummary && sessionUsage.source == MetricSource.ESTIMATED,
                    equivalentCostCny = sessionUsage.equivalentApiCny,
                    equivalentCostUsd = sessionUsage.equivalentApiUsd,
                    sessionQuotaDelta = sessionQuotaDelta,
                    cacheEfficiencyFraction = cacheEfficiencyFraction,
                    cacheEfficiencyPct = cacheEfficiencyPct,
                    modelRecords = sessionUsage.modelRecords,
                    compactionRecords = sessionUsage.compactionRecords,
                    userMessagesCount = userMessagesCount,
                    assistantMessagesCount = assistantMessagesCount,
                    toolsExecutedCount = toolsExecutedCount,
                    numberFormat = numberFormat,
                    modelLabel = modelLabel,
                    onOpenSystemPrompt = onOpenSystemPrompt,
                    onDismiss = onDismiss
                )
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
    val unknownLabel = stringResource(R.string.chat_telemetry_unknown)
    val usedText = usedVal?.let { "${numberFormat.format(it)} tokens" } ?: unknownLabel
    val maxText = maxVal?.let { "${numberFormat.format(it)} tokens" } ?: unknownLabel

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
                            label = stringResource(R.string.chat_telemetry_current_context),
                            value = compactBarValue,
                            fraction = fraction,
                            tone = barTone,
                            modifier = Modifier.padding(top = AgclioDesign.spacing.xs, bottom = AgclioDesign.spacing.xs)
                        )
                    }
                    1 -> DsLoadingRow(label = stringResource(R.string.chat_telemetry_compacting_context))
                    else -> Unit
                }
            }

            if (fraction == null) {
                CleanStatRow(stringResource(R.string.chat_telemetry_current_context), "$usedText / $maxText")
            } else {
                CleanStatRow(
                    stringResource(R.string.chat_telemetry_remaining_capacity),
                    contextState.remainingTokens?.let { "${numberFormat.format(it)} tokens" } ?: "—"
                )
            }
            nativeContextActions?.invoke()
        }
    }
}

@Composable
private fun ContextWindowDetails(
    contextState: ContextWindowState,
    numberFormat: NumberFormat,
    modelLabel: (String?) -> String?,
) {
    DsGroupedCard {
        Column(
            modifier = Modifier.fillMaxWidth()
                .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.sm),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
        ) {
            val unknownLabel = stringResource(R.string.chat_telemetry_unknown)
            val estimatedSuffix = stringResource(R.string.chat_telemetry_estimated_suffix)
            CleanStatRow(stringResource(R.string.chat_telemetry_current_usage), contextState.currentTokens.value?.let { "${numberFormat.format(it)} tokens" } ?: unknownLabel)
            CleanStatRow(
                stringResource(R.string.chat_telemetry_model_capacity),
                contextState.maxContextTokens.value?.takeIf { it > 0 }?.let { max ->
                    val suffix = if (contextState.maxContextTokens.source == MetricSource.ESTIMATED) estimatedSuffix else ""
                    val modelTag = modelLabel(contextState.modelId)?.let { "${it} · " }.orEmpty()
                    "$modelTag${numberFormat.format(max)} tokens$suffix"
                } ?: unknownLabel
            )
            CleanStatRow(
                stringResource(R.string.chat_telemetry_auto_compaction_threshold),
                contextState.autoCompactionThresholdTokens.value?.takeIf { it > 0 }?.let { th ->
                    val suffix = if (contextState.autoCompactionThresholdTokens.source == MetricSource.ESTIMATED) estimatedSuffix else ""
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
                CleanStatRow(
                    stringResource(R.string.chat_telemetry_compaction_count),
                    stringResource(R.string.chat_telemetry_count_times, contextState.compactionCount) + delta
                )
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
    reportedUsage: com.agclio.domain.model.ReportedTokenUsage?,
    useSummary: Boolean,
    hasTurns: Boolean,
    totalReasoningTokens: Long,
    totalCachedTokens: Long,
    totalCreationTokens: Long,
    totalCombinedTokens: Long?,
    totalRequests: Int,
    totalDurationMs: Long,
    totalCostUsd: Double?,
    totalCostCurrency: String?,
    totalCostEstimated: Boolean,
    equivalentCostCny: Double?,
    equivalentCostUsd: Double?,
    sessionQuotaDelta: String?,
    cacheEfficiencyFraction: Float?,
    cacheEfficiencyPct: Int,
    modelRecords: List<com.agclio.domain.model.ModelUsageRecord>,
    compactionRecords: List<com.agclio.domain.model.ContextCompactionRecord>,
    userMessagesCount: Int,
    assistantMessagesCount: Int,
    toolsExecutedCount: Int,
    numberFormat: NumberFormat,
    modelLabel: (String?) -> String?,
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
                        stringResource(R.string.chat_telemetry_cache_read),
                        reportedUsage.cacheReadTokens?.let { "${numberFormat.format(it)} tokens" } ?: stringResource(R.string.chat_telemetry_unknown)
                    )
                }
            }
        } else if ((useSummary || hasTurns) && totalCachedTokens > 0L) {
            DsGroupedCard {
                Column(
                    modifier = Modifier.padding(AgclioDesign.spacing.md),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
                ) {
                    if (cacheEfficiencyFraction != null) DsMetricBar(
                        label = stringResource(R.string.chat_telemetry_total_cache_hit_rate),
                        value = "$cacheEfficiencyPct%",
                        fraction = cacheEfficiencyFraction,
                        tone = DsStatusTone.SUCCESS
                    )
                    CleanStatRow(stringResource(R.string.chat_telemetry_total_cache_read), "${numberFormat.format(totalCachedTokens)} tokens")
                }
            }
        }

        if (reportedUsage != null || useSummary || hasTurns || userMessagesCount > 0 || assistantMessagesCount > 0) {
            DsGroupedCard {
                Column(Modifier.padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.xs)) {
                    totalCombinedTokens?.let {
                        CleanStatRow(stringResource(R.string.chat_telemetry_total), "${numberFormat.format(it)} tokens")
                    }
                    // Raw native input/output may overlap reasoning or cache fields.
                    if (reportedUsage == null && totalReasoningTokens > 0L) {
                        CleanStatRow(stringResource(R.string.chat_telemetry_total_reasoning), "${numberFormat.format(totalReasoningTokens)} tokens")
                    }
                    if (reportedUsage == null && totalCreationTokens > 0L) {
                        CleanStatRow(stringResource(R.string.chat_telemetry_total_cache_write), "${numberFormat.format(totalCreationTokens)} tokens")
                    }
                    if (totalDurationMs > 0L) {
                        CleanStatRow(stringResource(R.string.chat_telemetry_total_duration), formatTelemetryDuration(totalDurationMs, unknownNonPositive = true))
                    }
                    if (totalRequests > 0) {
                        CleanStatRow(stringResource(R.string.chat_telemetry_total_requests), stringResource(R.string.chat_telemetry_count_times, totalRequests))
                    }
                    if (!totalCostEstimated) totalCostUsd?.takeIf { it.isFinite() && it >= 0.0 }?.let { c ->
                        CleanStatRow(stringResource(R.string.chat_telemetry_total_cost), formatTelemetryCost(c, totalCostCurrency))
                    }
                    EquivalentApiCostRows(equivalentCostCny, equivalentCostUsd)
                    ObservedQuotaDeltaRows(sessionQuotaDelta)
                    if (totalCombinedTokens != null || totalCostUsd != null || equivalentCostCny != null ||
                        equivalentCostUsd != null || !sessionQuotaDelta.isNullOrBlank() ||
                        totalDurationMs > 0L || totalRequests > 0) {
                        DsHairlineDivider(modifier = Modifier.padding(vertical = AgclioDesign.spacing.xs))
                    }
                    val currentModel = conversation?.modelId?.takeIf { it.isNotBlank() }
                    CleanStatRow(stringResource(R.string.chat_telemetry_current_model),
                        modelLabel(currentModel) ?: stringResource(if (currentModel == null)
                            R.string.chat_telemetry_default_model else R.string.chat_telemetry_unknown))
                    CleanStatRow(stringResource(R.string.chat_telemetry_user_assistant), "$userMessagesCount / $assistantMessagesCount")
                    CleanStatRow(stringResource(R.string.chat_telemetry_tool_calls), stringResource(R.string.chat_telemetry_count_times, toolsExecutedCount))
                }
            }

            val totalRecords = modelRecords.size + compactionRecords.size
            if (totalRecords > 0) {
                DsSectionHeader(title = stringResource(R.string.chat_telemetry_records_header, totalRecords))
                DsGroupedCard {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.sm)
                    ) {
                                if (modelRecords.isNotEmpty()) {
                                    DsHairlineDivider(modifier = Modifier.padding(bottom = AgclioDesign.spacing.xs))
                                    modelRecords.forEach { rec ->
                                        val costPart = rec.costUsd?.takeIf { it.isFinite() && it >= 0.0 }?.let {
                                            " · " + (if (rec.costEstimated) "≈" else "") + formatTelemetryCost(it, rec.costCurrency)
                                        }.orEmpty()
                                        CleanStatRow(
                                            label = modelLabel(rec.modelId) ?: stringResource(R.string.chat_telemetry_unknown),
                                            value = "↑${rec.inputTokens.takeIf { it > 0 }?.let(::formatTelemetryTokens) ?: "—"} ↓${rec.outputTokens.takeIf { it > 0 }?.let(::formatTelemetryTokens) ?: "—"}$costPart"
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
                                            rec.summary.ifBlank { stringResource(R.string.chat_telemetry_compacted) }
                                        }
                                        CleanStatRow(
                                            label = formatTelemetryTime(rec.timestampMs).ifBlank { stringResource(R.string.chat_telemetry_compaction) },
                                            value = delta
                                        )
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
    equivalentCostUsd = equivalentCostUsd,
    equivalentCostCny = equivalentCostCny,
    source = if (isEstimated) MetricSource.ESTIMATED else source,
    updatedAtMs = updatedAtMs,
    isLive = message.isStreaming
)

internal fun TurnUsageStats.toTokenUsage(fallbackStepCount: Int = 0): TokenUsage = TokenUsage(
    promptTokens = inputTokens,
    outputTokens = outputTokens,
    reasoningTokens = reasoningTokens,
    cachedTokens = cacheReadTokens,
    cacheCreationTokens = cacheWriteTokens,
    totalTokens = totalTokens,
    durationMs = durationMs,
    firstTokenLatencyMs = firstTokenLatencyMs,
    tokensPerSecond = tokensPerSecond,
    model = modelId,
    costUsd = costUsd,
    costCurrency = costCurrency,
    costDetail = costDetail,
    quotaDeltaLabel = quotaDeltaLabel,
    equivalentCostUsd = equivalentCostUsd,
    equivalentCostCny = equivalentCostCny,
    isEstimated = source == MetricSource.ESTIMATED,
    stepCount = fallbackStepCount,
    requestCount = requestCount,
    source = source,
    updatedAtMs = updatedAtMs
)
