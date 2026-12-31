package com.agclio.ui.settings

import com.agclio.core.resources.R
import com.agclio.data.local.DeviceTokenUsage
import com.agclio.data.local.AgentPersistentStorage
import com.agclio.data.preferences.PublicModelPricingCatalog
import com.agclio.data.preferences.TokenBreakdownRow
import com.agclio.data.preferences.TokenNativeCost
import com.agclio.data.preferences.TokenNativeMetric
import com.agclio.data.preferences.TokenPeriodSlice
import com.agclio.data.preferences.TokenSlotSummary
import com.agclio.data.preferences.TokenStatsPeriod
import com.agclio.data.preferences.TokenUsageBucket
import com.agclio.data.preferences.TokenUsageStatsStore
import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters

internal data class UsageWindow(
    val period: TokenStatsPeriod,
    val offset: Int,
    val today: LocalDate,
    val first: LocalDate,
    val last: LocalDate,
    val boundariesMs: List<Long>,
    val localHours: List<Int>?,
) {
    fun empty(previous: Boolean) = TokenPeriodSlice(period, offset, first, last,
        TokenSlotSummary(), List(boundariesMs.size - 1) { TokenSlotSummary() }, emptyList(), emptyList(),
        slotLocalHours = if (previous) null else localHours, previousDevice = previous)
}

internal fun usageWindow(period: TokenStatsPeriod, offset: Int, today: LocalDate, zone: ZoneId): UsageWindow {
    val n = offset.coerceAtLeast(0)
    val first: LocalDate
    val last: LocalDate
    when (period) {
        TokenStatsPeriod.DAY -> {
            first = today.minusDays(n.toLong())
            last = first
        }
        TokenStatsPeriod.WEEK -> {
            first = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).minusWeeks(n.toLong())
            last = first.plusDays(6)
        }
        TokenStatsPeriod.MONTH -> {
            val month = YearMonth.from(today).minusMonths(n.toLong())
            first = month.atDay(1)
            last = month.atEndOfMonth()
        }
    }
    val until = last.plusDays(1).atStartOfDay(zone).toInstant()
    if (period == TokenStatsPeriod.DAY) {
        val hours = generateSequence(first.atStartOfDay(zone).toInstant()) { it.plus(1, ChronoUnit.HOURS) }
            .takeWhile { it < until }.toList()
        if (hours.isEmpty()) {
            return UsageWindow(period, n, today, first, last,
                listOf(until.minusMillis(1).toEpochMilli(), until.toEpochMilli()), listOf(0))
        }
        return UsageWindow(period, n, today, first, last, (hours + until).map(Instant::toEpochMilli),
            hours.map { it.atZone(zone).hour })
    }
    val days = generateSequence(first) { it.plusDays(1) }.takeWhile { it <= last.plusDays(1) }.toList()
    val boundaries = days.map { it.atStartOfDay(zone).toInstant().toEpochMilli() }.distinct()
    return UsageWindow(period, n, today, first, last, boundaries, null)
}

internal fun DeviceTokenUsage.Totals.toNativeMetric(): TokenNativeMetric = TokenNativeMetric(
    observedReceipts = receipts,
    grossReportedReceipts = grossTotal.observedReceipts,
    nativeRequestReportedReceipts = nativeRequests.observedReceipts,
    grossTotalTokens = grossTotal.value,
    grossInputTokens = grossInput.value,
    grossOutputTokens = grossOutput.value,
    uncachedInputTokens = uncachedInput.value,
    cacheReadTokens = cacheReadInput.value,
    cacheWriteTokens = cacheWriteInput.value,
    reasoningTokens = reasoningOutput.value,
    nativeRequestCount = nativeRequests.value,
    nativeCosts = costs.map { TokenNativeCost(it.currency, it.reportedByNative, it.amount, it.observedReceipts) },
)

internal fun TokenNativeMetric.toSummary(): TokenSlotSummary = TokenSlotSummary(
    totalTokens = grossTotalTokens ?: 0,
    inputTokens = uncachedInputTokens ?: 0,
    outputTokens = grossOutputTokens ?: 0,
    reasoningTokens = reasoningTokens ?: 0,
    cacheReadTokens = cacheReadTokens ?: 0,
    cacheWriteTokens = cacheWriteTokens ?: 0,
    requestCount = (nativeRequestCount?.takeIf { nativeRequestReportedReceipts == observedReceipts } ?: 0).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
    // Existing estimated-cost graph plots only USD estimates. Native reported
    // amounts and other currencies stay in their original separated categories.
    costUsd = nativeCosts.firstOrNull { it.currency == "USD" && !it.reportedByNative }?.amount ?: 0.0,
    native = this,
)

private fun TokenNativeMetric.toRow(engine: String, model: String?, modelRow: Boolean): TokenBreakdownRow {
    val numbers = toSummary()
    return TokenBreakdownRow(
        id = if (modelRow) "native-model:" + engine + ":" + (model ?: "?") else "native-provider:" + engine,
        displayName = if (modelRow) TokenUsageStatsStore.formatModelDisplayName(model ?: "unknown")
            else TokenUsageStatsStore.formatEngineDisplayName(engine),
        engineId = engine, modelId = model,
        inputTokens = numbers.inputTokens, outputTokens = numbers.outputTokens, reasoningTokens = numbers.reasoningTokens,
        cacheReadTokens = numbers.cacheReadTokens, cacheWriteTokens = numbers.cacheWriteTokens,
        requestCount = numbers.requestCount, costUsd = numbers.costUsd, native = this,
    )
}

internal fun DeviceTokenUsage.Period.toSlice(window: UsageWindow): TokenPeriodSlice {
    check(boundariesMs == window.boundariesMs && windows.size == boundariesMs.size - 1) { "Usage period changed" }
    return TokenPeriodSlice(window.period, window.offset, window.first, window.last,
        total.toNativeMetric().toSummary(), windows.map { it.toNativeMetric().toSummary() },
        modelRows.map { it.totals.toNativeMetric().toRow(it.provider, it.model, modelRow = true) }
            .sortedByDescending { it.totalTokens },
        providers.map { (provider, totals) -> totals.toNativeMetric().toRow(provider, null, modelRow = false) }
            .sortedByDescending { it.totalTokens }, slotLocalHours = window.localHours,
    )
}

internal data class UsagePanel(
    val slice: TokenPeriodSlice,
    val privacy: DeviceTokenUsage.Privacy? = null,
    val client: DeviceTokenUsage? = null,
    val hasPreviousRecords: Boolean = false,
    val loading: Boolean = true,
    val failure: Boolean = false,
)

@Composable
internal fun rememberUsagePanel(
    period: TokenStatsPeriod, offset: Int, previous: Boolean,
    reload: Long = 0, selection: DeviceTokenUsage.Selection? = null,
): UsagePanel {
    val context = LocalContext.current
    val profile by remember(context) { AgentPersistentStorage.observeActiveProfile(context) }.collectAsStateWithLifecycle(initialValue = null)
    val pricingUpdatedAt by PublicModelPricingCatalog.pricingUpdatedAtMs.collectAsStateWithLifecycle()
    val today = LocalDate.now()
    val zone = ZoneId.systemDefault()
    val window = remember(period, offset, today, zone) { usageWindow(period, offset, today, zone) }
    var state by remember(context, window, previous, selection, profile) { mutableStateOf(UsagePanel(window.empty(previous))) }
    var resumeRevision by remember { mutableStateOf(0L) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { resumeRevision++ }
    LaunchedEffect(context, window, previous, selection, reload, profile, resumeRevision, pricingUpdatedAt) {
        if (profile == null) return@LaunchedEffect
        try {
            state = loadPanel(context.applicationContext, window, previous, selection)
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: Exception) {
            // A failed refresh cannot erase the last confirmed statistics for this
            // exact window/selection/profile; an obsolete client cannot change privacy.
            state = state.copy(client = null, loading = false, failure = true)
        }
    }
    return state
}

private suspend fun loadPanel(
    context: Context, window: UsageWindow, previous: Boolean,
    selection: DeviceTokenUsage.Selection?,
): UsagePanel {
    val client = DeviceTokenUsage.open(context)
    PublicModelPricingCatalog.init(context)
    PublicModelPricingCatalog.setBridgePricingFetcher { force -> DeviceTokenUsage.fetchPricingCatalog(force) }
    PublicModelPricingCatalog.refreshIfStale()
    val privacy = client.privacy()
    val slice = if (!previous) {
        client.period(window.boundariesMs, selection).toSlice(window)
    } else {
        var offset = 0L
        val buckets = buildList {
            do {
                val page = client.previousLedger(window.first.toString(), window.last.toString(), offset)
                addAll(page.buckets.legacyBuckets(selection))
                val next = page.nextOffset ?: break
                check(next > offset) { "Legacy usage cursor did not advance" }
                offset = next
            } while (true)
        }
        // These earlier wall-clock buckets do not get reassigned to the
        // present zone/profile or included in native totals.
        TokenUsageStatsStore.aggregatePeriod(buckets, window.period, window.offset, window.today)
            .copy(previousDevice = true)
    }
    // A legacy/default placeholder is not an observed model. Preserve the
    // original ledger key for drill-down without inventing attribution or price.
    val labelled = slice.copy(modelRows = slice.modelRows.map { row ->
        if (isUnreportedUsageModel(row.modelId)) row.copy(displayName = context.getString(R.string.token_stats_model_unreported))
        else row
    })
    return UsagePanel(labelled, privacy, client, privacy.legacyAvailable, loading = false)
}

internal fun isUnreportedUsageModel(model: String?): Boolean =
    when (model?.trim()?.lowercase(java.util.Locale.ROOT)?.substringAfterLast('/')?.substringAfterLast(':')) {
        null, "", "default", "unknown", "auto" -> true
        else -> false
    }

private fun JSONArray.legacyBuckets(selection: DeviceTokenUsage.Selection?): List<TokenUsageBucket> =
    (0 until length()).mapNotNull { index ->
        val row = optJSONObject(index) ?: return@mapNotNull null
        val engine = row.optString("e")
        val model = row.optString("m")
        if (selection != null && (selection.provider.isNotEmpty() && engine != selection.provider ||
                selection.modelId?.let { it != model } == true ||
                selection.unidentifiedModel && model.isNotBlank() && model != "unknown")) return@mapNotNull null
        TokenUsageBucket(
            dayKey = row.getString("d"), hour = row.getInt("h"), engineId = engine, modelId = model,
            inputTokens = row.getLong("i"), outputTokens = row.getLong("o"), reasoningTokens = row.getLong("r"),
            cacheReadTokens = row.getLong("cr"), cacheWriteTokens = row.getLong("cw"),
            requestCount = row.getInt("n"), costUsd = row.getDouble("c"),
        )
    }



internal fun formatUsageCount(value: Long?): String =
    value?.let(TokenUsageStatsStore::formatCompactTokensString) ?: "—"

internal fun TokenSlotSummary.reportedTokens(): Long? =
    native.let { if (it != null) it.grossTotalTokens else totalTokens }

internal fun TokenSlotSummary.reportedInput(): Long? =
    native.let { if (it != null) it.grossInputTokens else allInputTokens }

internal fun TokenSlotSummary.reportedOutput(): Long? =
    native.let { if (it != null) it.grossOutputTokens else outputTokens }

internal fun TokenSlotSummary.reportedRequests(): Long? =
    native.let { if (it != null) it.nativeRequestCount.takeIf { _ -> it.nativeRequestReportedReceipts == it.observedReceipts }
        else requestCount.toLong() }

internal fun TokenSlotSummary.reportedBilledInput(): Long? =
    native.let { if (it != null) it.billedInputTokens else billedInputTokens }

internal fun TokenSlotSummary.reportedCacheRead(): Long? =
    native.let { if (it != null) it.cacheReadTokens else cacheReadTokens }

internal fun TokenSlotSummary.reportedCacheRatio(): Float? =
    native.let { if (it != null) it.cacheRatio else cacheHitRatio }

internal fun TokenBreakdownRow.reportedTokens(): Long? =
    native.let { if (it != null) it.grossTotalTokens else totalTokens }
