package ai.antigem.data.preferences

import android.content.Context
import android.content.SharedPreferences
import android.util.AtomicFile
import ai.antigem.domain.model.MetricSource
import ai.antigem.domain.model.SessionUsageSummary
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters
import java.util.Locale
import java.util.UUID
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

internal data class UsageCheckpoint(
    val inputTokens: Long = 0L,
    val outputTokens: Long = 0L,
    val reasoningTokens: Long = 0L,
    val cacheReadTokens: Long = 0L,
    val cacheWriteTokens: Long = 0L,
    val requestCount: Int = 0,
    val costUsd: Double = 0.0,
)

/**
 * Pure in-memory ledger state machine (delta deduplication + retention pruning) shared by
 * [TokenUsageStatsStore] and JVM unit tests.
 */
internal class TokenUsageLedgerState(private val checkpointSalt: String) {
    private val bucketMap = LinkedHashMap<String, TokenUsageBucket>()
    private val checkpoints = LinkedHashMap<String, MutableMap<String, UsageCheckpoint>>()

    fun load(
        initialBuckets: List<TokenUsageBucket>,
        initialCheckpoints: Map<String, Map<String, UsageCheckpoint>>,
    ) {
        bucketMap.clear()
        for (bucket in initialBuckets) {
            if (bucket.totalTokens > 0L || bucket.requestCount > 0 || bucket.costUsd > 0.0) {
                bucketMap[bucketKey(bucket.dayKey, bucket.hour, bucket.engineId, bucket.modelId)] = bucket
            }
        }
        checkpoints.clear()
        for ((sessionKey, modelMap) in initialCheckpoints) {
            checkpoints[sessionKey] = LinkedHashMap(modelMap)
        }
    }

    fun snapshotBuckets(): List<TokenUsageBucket> = bucketMap.values.toList()

    fun snapshotCheckpoints(): Map<String, Map<String, UsageCheckpoint>> =
        checkpoints.mapValues { (_, map) -> LinkedHashMap(map) }

    fun clear() {
        bucketMap.clear()
        forgetCheckpoints()
    }

    fun forgetCheckpoints() = checkpoints.clear()

    private fun checkpointKey(engineId: String, accountScope: String, conversationId: String): String {
        val source = listOf(checkpointSalt, engineId, accountScope, conversationId)
            .joinToString("") { "${it.length}:$it" }
        return MessageDigest.getInstance("SHA-256").digest(source.encodeToByteArray())
            .joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 255) }
    }

    /**
     * A first observation is a baseline, unless it is a verified post-opt-in first turn.
     * Subsequent reported deltas are attributed to the provider timestamp, not the current hour.
     * Returns `true` if any bucket or checkpoint changed.
     */
    fun record(
        engineId: String,
        accountScope: String,
        summary: SessionUsageSummary,
        sessionCreatedAtMs: Long,
        enabledSinceMs: Long,
        nowMs: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): Boolean {
        if (!summary.hasAnyData || summary.conversationId.isBlank() || accountScope.isBlank()) return false
        val normalizedEngine = engineId.trim().ifBlank { "unknown" }
        val sessionKey = checkpointKey(normalizedEngine, accountScope, summary.conversationId)
        val sessionCheckpoints = checkpoints.getOrPut(sessionKey) { LinkedHashMap() }
        val effectiveUpdatedAtMs = if (summary.updatedAtMs > 0L) summary.updatedAtMs else nowMs
        val validTime = effectiveUpdatedAtMs in enabledSinceMs..(nowMs + 60_000L)
        val isLive = summary.source == MetricSource.EXACT || summary.source == MetricSource.ESTIMATED
        val canCountFirst = sessionCreatedAtMs in enabledSinceMs..(nowMs + 60_000L) &&
            summary.totalRequests == 1 && effectiveUpdatedAtMs >= sessionCreatedAtMs
        val zoned = Instant.ofEpochMilli(if (validTime) effectiveUpdatedAtMs.coerceAtMost(nowMs) else nowMs).atZone(zoneId)
        val dayKey = zoned.toLocalDate().toString()
        val hour = zoned.hour.coerceIn(0, 23)

        val currentPerModel = buildPerModelSnapshots(summary)
        var changed = false

        for ((rawModelId, current) in currentPerModel) {
            val modelId = rawModelId.trim().ifBlank { "unknown" }
            val prev = sessionCheckpoints[modelId]
            val deltaInput = max(0L, current.inputTokens - (prev?.inputTokens ?: 0L))
            val deltaOutput = max(0L, current.outputTokens - (prev?.outputTokens ?: 0L))
            val deltaReasoning = max(0L, current.reasoningTokens - (prev?.reasoningTokens ?: 0L))
            val deltaCacheRead = max(0L, current.cacheReadTokens - (prev?.cacheReadTokens ?: 0L))
            val deltaCacheWrite = max(0L, current.cacheWriteTokens - (prev?.cacheWriteTokens ?: 0L))
            val deltaReqs = max(0, current.requestCount - (prev?.requestCount ?: 0))
            val deltaCost = max(0.0, current.costUsd - (prev?.costUsd ?: 0.0))

            val hasDelta = deltaInput > 0L || deltaOutput > 0L || deltaReasoning > 0L ||
                deltaCacheRead > 0L || deltaCacheWrite > 0L || deltaReqs > 0 || deltaCost > 1e-9

            val updatedCheckpoint = UsageCheckpoint(
                inputTokens = max(prev?.inputTokens ?: 0L, current.inputTokens),
                outputTokens = max(prev?.outputTokens ?: 0L, current.outputTokens),
                reasoningTokens = max(prev?.reasoningTokens ?: 0L, current.reasoningTokens),
                cacheReadTokens = max(prev?.cacheReadTokens ?: 0L, current.cacheReadTokens),
                cacheWriteTokens = max(prev?.cacheWriteTokens ?: 0L, current.cacheWriteTokens),
                requestCount = max(prev?.requestCount ?: 0, current.requestCount),
                costUsd = max(prev?.costUsd ?: 0.0, current.costUsd),
            )
            if (updatedCheckpoint != prev) {
                sessionCheckpoints[modelId] = updatedCheckpoint
                changed = true
            }

            if (hasDelta && validTime && isLive && (prev != null || canCountFirst)) {
                val key = bucketKey(dayKey, hour, normalizedEngine, modelId)
                val existing = bucketMap[key]
                bucketMap[key] = if (existing == null) {
                    TokenUsageBucket(
                        dayKey = dayKey,
                        hour = hour,
                        engineId = normalizedEngine,
                        modelId = modelId,
                        inputTokens = deltaInput,
                        outputTokens = deltaOutput,
                        reasoningTokens = deltaReasoning,
                        cacheReadTokens = deltaCacheRead,
                        cacheWriteTokens = deltaCacheWrite,
                        requestCount = deltaReqs,
                        costUsd = deltaCost,
                    )
                } else {
                    existing.copy(
                        inputTokens = existing.inputTokens + deltaInput,
                        outputTokens = existing.outputTokens + deltaOutput,
                        reasoningTokens = existing.reasoningTokens + deltaReasoning,
                        cacheReadTokens = existing.cacheReadTokens + deltaCacheRead,
                        cacheWriteTokens = existing.cacheWriteTokens + deltaCacheWrite,
                        requestCount = existing.requestCount + deltaReqs,
                        costUsd = existing.costUsd + deltaCost,
                    )
                }
                changed = true
            }
        }

        if (changed) {
            pruneOldBuckets(Instant.ofEpochMilli(nowMs).atZone(zoneId).toLocalDate())
        }
        return changed
    }

    private fun buildPerModelSnapshots(summary: SessionUsageSummary): Map<String, UsageCheckpoint> {
        if (summary.modelRecords.isEmpty()) {
            return mapOf(
                "unknown" to UsageCheckpoint(
                    inputTokens = summary.totalInputTokens,
                    outputTokens = summary.totalOutputTokens,
                    reasoningTokens = summary.totalReasoningTokens,
                    cacheReadTokens = summary.totalCacheReadTokens,
                    cacheWriteTokens = summary.totalCacheWriteTokens,
                    requestCount = summary.totalRequests,
                    costUsd = summary.totalCostUsd ?: 0.0,
                )
            )
        }

        val aggregated = LinkedHashMap<String, UsageCheckpoint>()
        for (record in summary.modelRecords) {
            val id = record.modelId.trim().ifBlank { "unknown" }
            val prev = aggregated[id]
            aggregated[id] = UsageCheckpoint(
                inputTokens = (prev?.inputTokens ?: 0L) + record.inputTokens.toLong().coerceAtLeast(0L),
                outputTokens = (prev?.outputTokens ?: 0L) + record.outputTokens.toLong().coerceAtLeast(0L),
                reasoningTokens = (prev?.reasoningTokens ?: 0L) + record.reasoningTokens.toLong().coerceAtLeast(0L),
                cacheReadTokens = (prev?.cacheReadTokens ?: 0L) + record.cacheReadTokens.toLong().coerceAtLeast(0L),
                cacheWriteTokens = (prev?.cacheWriteTokens ?: 0L) + record.cacheWriteTokens.toLong().coerceAtLeast(0L),
                requestCount = (prev?.requestCount ?: 0) + record.requestCount.coerceAtLeast(0),
                costUsd = (prev?.costUsd ?: 0.0) + (record.costUsd ?: 0.0).coerceAtLeast(0.0),
            )
        }

        // If native cumulative totals exceed sum of modelRecords, attribute unattributed remainder to "unknown"
        val recInput = aggregated.values.sumOf { it.inputTokens }
        val recOutput = aggregated.values.sumOf { it.outputTokens }
        val recReasoning = aggregated.values.sumOf { it.reasoningTokens }
        val recCacheRead = aggregated.values.sumOf { it.cacheReadTokens }
        val recCacheWrite = aggregated.values.sumOf { it.cacheWriteTokens }
        val recReqs = aggregated.values.sumOf { it.requestCount }
        val recCost = aggregated.values.sumOf { it.costUsd }

        val remInput = max(0L, summary.totalInputTokens - recInput)
        val remOutput = max(0L, summary.totalOutputTokens - recOutput)
        val remReasoning = max(0L, summary.totalReasoningTokens - recReasoning)
        val remCacheRead = max(0L, summary.totalCacheReadTokens - recCacheRead)
        val remCacheWrite = max(0L, summary.totalCacheWriteTokens - recCacheWrite)
        val remReqs = max(0, summary.totalRequests - recReqs)
        val remCost = max(0.0, (summary.totalCostUsd ?: 0.0) - recCost)

        // Fold blank/unknown records into the session's sole known model when unambiguous.
        val knownModels = aggregated.keys.filter { !it.equals("unknown", ignoreCase = true) }
        if (knownModels.size == 1 && aggregated.containsKey("unknown")) {
            val sole = knownModels.single()
            val unk = aggregated.remove("unknown")!!
            val prev = aggregated[sole]!!
            aggregated[sole] = UsageCheckpoint(
                inputTokens = prev.inputTokens + unk.inputTokens,
                outputTokens = prev.outputTokens + unk.outputTokens,
                reasoningTokens = prev.reasoningTokens + unk.reasoningTokens,
                cacheReadTokens = prev.cacheReadTokens + unk.cacheReadTokens,
                cacheWriteTokens = prev.cacheWriteTokens + unk.cacheWriteTokens,
                requestCount = prev.requestCount + unk.requestCount,
                costUsd = prev.costUsd + unk.costUsd,
            )
        }

        if (remInput + remOutput + remReasoning + remCacheRead + remCacheWrite > 0L || remCost > 1e-6) {
            val remainderTarget = knownModels.lastOrNull() ?: "unknown"
            val prev = aggregated[remainderTarget]
            aggregated[remainderTarget] = UsageCheckpoint(
                inputTokens = (prev?.inputTokens ?: 0L) + remInput,
                outputTokens = (prev?.outputTokens ?: 0L) + remOutput,
                reasoningTokens = (prev?.reasoningTokens ?: 0L) + remReasoning,
                cacheReadTokens = (prev?.cacheReadTokens ?: 0L) + remCacheRead,
                cacheWriteTokens = (prev?.cacheWriteTokens ?: 0L) + remCacheWrite,
                requestCount = (prev?.requestCount ?: 0) + remReqs,
                costUsd = (prev?.costUsd ?: 0.0) + remCost,
            )
        }

        return aggregated
    }

    private fun pruneOldBuckets(referenceDate: LocalDate) {
        val cutoff = referenceDate.minusDays(MAX_RETENTION_DAYS).toString()
        val iterator = bucketMap.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().value.dayKey < cutoff) {
                iterator.remove()
            }
        }
        // Cap checkpoint map size to prevent unbounded growth across years
        if (checkpoints.size > MAX_CHECKPOINTS) {
            val excess = checkpoints.size - MAX_CHECKPOINTS
            val cpIter = checkpoints.entries.iterator()
            repeat(excess) {
                if (cpIter.hasNext()) {
                    cpIter.next()
                    cpIter.remove()
                }
            }
        }
    }

    private fun bucketKey(dayKey: String, hour: Int, engineId: String, modelId: String): String =
        "$dayKey|$hour|$engineId|$modelId"

    companion object {
        private const val MAX_RETENTION_DAYS = 400L
        private const val MAX_CHECKPOINTS = 512
    }
}

/** On-device usage statistics. Persistence and collection are opt-in and never use the network. */
object TokenUsageStatsStore {
    private const val FILE_NAME = "token_usage_stats_v2.json"
    private const val PREFS = "token_usage_stats"
    private const val KEY_START = "collection_start_ms"
    private const val KEY_SALT = "checkpoint_salt"

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val lock = Any()
    private var state: TokenUsageLedgerState? = null
    private var prefs: SharedPreferences? = null
    private var storageFile: AtomicFile? = null
    private var writeScheduled = false
    private var revision = 0L
    private val prefsInitDispatched = AtomicBoolean(false)
    private val fullInitDispatched = AtomicBoolean(false)

    private val _collectionStart = MutableStateFlow<Long?>(null)
    val collectionStart: StateFlow<Long?> = _collectionStart.asStateFlow()
    private val _ledger = MutableStateFlow(TokenUsageLedger())
    val ledger: StateFlow<TokenUsageLedger> = _ledger.asStateFlow()

    fun init(context: Context, onlyWhenCollecting: Boolean = false) {
        val guard = if (onlyWhenCollecting) prefsInitDispatched else fullInitDispatched
        if (!guard.compareAndSet(false, true)) return
        val app = context.applicationContext ?: context
        ioScope.launch {
            synchronized(lock) {
                if (prefs == null) {
                    val settings = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    val salt = settings.getString(KEY_SALT, null)
                    val collectionStart = settings.getLong(KEY_START, 0L).takeIf { salt != null && it > 0L }
                    if (onlyWhenCollecting && collectionStart == null) {
                        prefsInitDispatched.set(false)
                        return@launch
                    }
                    prefs = settings
                    storageFile = AtomicFile(File(app.noBackupFilesDir, FILE_NAME))
                    _collectionStart.value = collectionStart
                }
                // Start observing usage immediately, but only open the ledger when it is used.
                if (!onlyWhenCollecting) loadLedgerLocked()
            }
        }
    }

    private fun loadLedgerLocked(): TokenUsageLedgerState? {
        state?.let { return it }
        val file = storageFile ?: return null
        val salt = prefs?.getString(KEY_SALT, null)
        val loaded = readFromDisk(file)
        return TokenUsageLedgerState(salt.orEmpty()).apply {
            if (loaded != null) load(loaded.first, if (salt == null) emptyMap() else loaded.second)
        }.also {
            state = it
            _ledger.value = TokenUsageLedger(it.snapshotBuckets())
        }
    }

    fun setCollectionEnabled(enabled: Boolean) {
        ioScope.launch {
            synchronized(lock) {
                val settings = prefs ?: return@launch
                if ((_collectionStart.value != null) == enabled) return@launch
                val current = loadLedgerLocked()
                val next = System.currentTimeMillis().takeIf { enabled }
                val salt = settings.getString(KEY_SALT, null)
                val editor = settings.edit().putLong(KEY_START, next ?: 0L)
                val resolvedSalt = salt ?: if (enabled) UUID.randomUUID().toString() else null
                if (resolvedSalt != null) editor.putString(KEY_SALT, resolvedSalt)
                if (!editor.commit()) return@launch
                val buckets = current?.snapshotBuckets().orEmpty()
                state = TokenUsageLedgerState(resolvedSalt.orEmpty()).apply { load(buckets, emptyMap()) }
                revision++
                _collectionStart.value = next
            }
        }
    }

    suspend fun recordSessionUsage(
        engineId: String,
        accountScope: String,
        summary: SessionUsageSummary,
        sessionCreatedAtMs: Long,
        collectionStartedAtMs: Long,
        nowMs: Long = System.currentTimeMillis(),
    ) = withContext(Dispatchers.IO) {
        synchronized(lock) {
            if (_collectionStart.value != collectionStartedAtMs) return@withContext
            val current = loadLedgerLocked() ?: return@withContext
            if (!current.record(engineId, accountScope, summary, sessionCreatedAtMs, collectionStartedAtMs, nowMs)) return@withContext
            _ledger.value = TokenUsageLedger(current.snapshotBuckets())
            revision++
            queueWriteLocked()
        }
    }

    fun clearAll() {
        ioScope.launch {
            synchronized(lock) {
                val settings = prefs ?: return@launch
                val next = _collectionStart.value?.let { max(System.currentTimeMillis(), it + 1L) }
                if (!settings.edit().putLong(KEY_START, next ?: 0L).commit()) return@launch
                loadLedgerLocked()?.clear()
                revision++
                _collectionStart.value = next
                _ledger.value = TokenUsageLedger()
                storageFile?.delete()
            }
        }
    }

    /** Coalesce pending disk writes. Changing consent invalidates a queued snapshot before commit. */
    private fun queueWriteLocked() {
        if (writeScheduled) return
        writeScheduled = true
        ioScope.launch {
            val snapshot = synchronized(lock) {
                writeScheduled = false
                val file = storageFile ?: return@launch
                val current = state ?: return@launch
                val epoch = _collectionStart.value ?: return@launch
                WriteSnapshot(file, epoch, revision, current.snapshotBuckets(), current.snapshotCheckpoints())
            }
            val (file, epoch, version, buckets, checkpoints) = snapshot
            runCatching {
                val root = JSONObject().apply {
                    put("version", 2)
                    val bucketsArr = JSONArray()
                    for (b in buckets) {
                        bucketsArr.put(
                            JSONObject().apply {
                                put("d", b.dayKey)
                                put("h", b.hour)
                                put("e", b.engineId)
                                put("m", b.modelId)
                                put("i", b.inputTokens)
                                put("o", b.outputTokens)
                                put("r", b.reasoningTokens)
                                put("cr", b.cacheReadTokens)
                                put("cw", b.cacheWriteTokens)
                                put("n", b.requestCount)
                                put("c", b.costUsd)
                            }
                        )
                    }
                    put("buckets", bucketsArr)

                    val cpObj = JSONObject()
                    for ((sessionKey, modelMap) in checkpoints) {
                        val mObj = JSONObject()
                        for ((modelId, cp) in modelMap) {
                            mObj.put(
                                modelId,
                                JSONObject().apply {
                                    put("i", cp.inputTokens)
                                    put("o", cp.outputTokens)
                                    put("r", cp.reasoningTokens)
                                    put("cr", cp.cacheReadTokens)
                                    put("cw", cp.cacheWriteTokens)
                                    put("n", cp.requestCount)
                                    put("c", cp.costUsd)
                                }
                            )
                        }
                        cpObj.put(sessionKey, mObj)
                    }
                    put("checkpoints", cpObj)
                }

                val payload = root.toString().encodeToByteArray()
                synchronized(lock) {
                    if (_collectionStart.value != epoch || version != revision) return@synchronized
                    val output = file.startWrite()
                    try {
                        output.write(payload)
                        file.finishWrite(output)
                    } catch (failure: Exception) {
                        file.failWrite(output)
                        throw failure
                    }
                }
            }
        }
    }

    private data class WriteSnapshot(
        val file: AtomicFile,
        val epoch: Long,
        val revision: Long,
        val buckets: List<TokenUsageBucket>,
        val checkpoints: Map<String, Map<String, UsageCheckpoint>>,
    )

    private fun readFromDisk(
        file: AtomicFile,
    ): Pair<List<TokenUsageBucket>, Map<String, Map<String, UsageCheckpoint>>>? {
        return runCatching {
            val raw = file.readFully().decodeToString()
            if (raw.isBlank()) return null
            val root = JSONObject(raw)
            val buckets = ArrayList<TokenUsageBucket>()
            val bucketsArr = root.optJSONArray("buckets")
            if (bucketsArr != null) {
                for (idx in 0 until bucketsArr.length()) {
                    val o = bucketsArr.optJSONObject(idx) ?: continue
                    val dayKey = o.optString("d", "")
                    if (dayKey.isBlank()) continue
                    buckets.add(
                        TokenUsageBucket(
                            dayKey = dayKey,
                            hour = o.optInt("h", 0).coerceIn(0, 23),
                            engineId = o.optString("e", "unknown"),
                            modelId = o.optString("m", "unknown"),
                            inputTokens = o.optLong("i", 0L).coerceAtLeast(0L),
                            outputTokens = o.optLong("o", 0L).coerceAtLeast(0L),
                            reasoningTokens = o.optLong("r", 0L).coerceAtLeast(0L),
                            cacheReadTokens = o.optLong("cr", 0L).coerceAtLeast(0L),
                            cacheWriteTokens = o.optLong("cw", 0L).coerceAtLeast(0L),
                            requestCount = o.optInt("n", 0).coerceAtLeast(0),
                            costUsd = o.optDouble("c", 0.0).takeIf { it.isFinite() && it >= 0.0 } ?: 0.0,
                        )
                    )
                }
            }

            val checkpoints = LinkedHashMap<String, Map<String, UsageCheckpoint>>()
            val cpObj = root.optJSONObject("checkpoints")
            if (cpObj != null) {
                val sessionKeys = cpObj.keys()
                while (sessionKeys.hasNext()) {
                    val sessionKey = sessionKeys.next()
                    if (!sessionKey.matches(Regex("[0-9a-f]{64}"))) continue
                    val mObj = cpObj.optJSONObject(sessionKey) ?: continue
                    val modelMap = LinkedHashMap<String, UsageCheckpoint>()
                    val modelKeys = mObj.keys()
                    while (modelKeys.hasNext()) {
                        val modelId = modelKeys.next()
                        val c = mObj.optJSONObject(modelId) ?: continue
                        modelMap[modelId] = UsageCheckpoint(
                            inputTokens = c.optLong("i", 0L).coerceAtLeast(0L),
                            outputTokens = c.optLong("o", 0L).coerceAtLeast(0L),
                            reasoningTokens = c.optLong("r", 0L).coerceAtLeast(0L),
                            cacheReadTokens = c.optLong("cr", 0L).coerceAtLeast(0L),
                            cacheWriteTokens = c.optLong("cw", 0L).coerceAtLeast(0L),
                            requestCount = c.optInt("n", 0).coerceAtLeast(0),
                            costUsd = c.optDouble("c", 0.0).takeIf { it.isFinite() && it >= 0.0 } ?: 0.0,
                        )
                    }
                    checkpoints[sessionKey] = modelMap
                }
            }
            buckets to checkpoints
        }.getOrNull()
    }

    /** Computes today's total tokens across all engines & models for the Settings summary row. */
    fun todayTotalTokens(
        buckets: List<TokenUsageBucket>,
        today: LocalDate = LocalDate.now(),
    ): Long {
        val todayKey = today.toString()
        var sum = 0L
        for (b in buckets) {
            if (b.dayKey == todayKey) sum += b.totalTokens
        }
        return sum
    }

    /** Aggregates buckets into a DAY (24 hourly slots), WEEK (7 daily slots), or MONTH (28..31 daily slots) slice. */
    fun aggregatePeriod(
        buckets: List<TokenUsageBucket>,
        period: TokenStatsPeriod,
        offset: Int,
        today: LocalDate = LocalDate.now(),
        pricing: ModelPricingSnapshot = PublicModelPricingCatalog.snapshot.value,
    ): TokenPeriodSlice {
        val safeOffset = offset.coerceAtLeast(0)
        val startDate: LocalDate
        val endDate: LocalDate
        val slotCount: Int

        when (period) {
            TokenStatsPeriod.DAY -> {
                val target = today.minusDays(safeOffset.toLong())
                startDate = target
                endDate = target
                slotCount = 24
            }
            TokenStatsPeriod.WEEK -> {
                val thisMonday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
                startDate = thisMonday.minusWeeks(safeOffset.toLong())
                endDate = startDate.plusDays(6)
                slotCount = 7
            }
            TokenStatsPeriod.MONTH -> {
                val targetMonth = YearMonth.from(today).minusMonths(safeOffset.toLong())
                startDate = targetMonth.atDay(1)
                endDate = targetMonth.atEndOfMonth()
                slotCount = targetMonth.lengthOfMonth()
            }
        }

        val startKey = startDate.toString()
        val endKey = endDate.toString()

        val slotAcc = Array(slotCount) { MutableAcc() }
        val slotByDay = if (period == TokenStatsPeriod.DAY) null else HashMap<String, Int>(slotCount)
        val totalAcc = MutableAcc()
        val ratesByEngine = HashMap<String, MutableMap<String, ModelTokenRates?>>()
        val byModel = LinkedHashMap<String, MutableBreakdown>()
        val byEngine = LinkedHashMap<String, MutableBreakdown>()

        for (b in buckets) {
            if (b.dayKey < startKey || b.dayKey > endKey) continue
            val slotIndex = if (slotByDay == null) b.hour.coerceIn(0, 23) else {
                slotByDay.getOrPut(b.dayKey) {
                    val day = runCatching { LocalDate.parse(b.dayKey) }.getOrNull() ?: return@getOrPut -1
                    if (period == TokenStatsPeriod.WEEK) {
                        (day.toEpochDay() - startDate.toEpochDay()).toInt().coerceIn(0, 6)
                    } else (day.dayOfMonth - 1).coerceIn(0, slotCount - 1)
                }
            }
            if (slotIndex < 0) continue

            val effectiveCostUsd = if (b.costUsd > 0.0) {
                b.costUsd
            } else if (b.totalTokens <= 0L || pricing.isEmpty) {
                0.0
            } else {
                val modelRates = ratesByEngine.getOrPut(b.engineId) { HashMap() }
                val rates = modelRates[b.modelId] ?: if (modelRates.containsKey(b.modelId)) null
                    else pricing.resolve(b.engineId, b.modelId).also { modelRates[b.modelId] = it }
                rates?.estimateCostUsd(b) ?: 0.0
            }

            slotAcc[slotIndex].add(b, effectiveCostUsd)
            totalAcc.add(b, effectiveCostUsd)

            val modelKey = b.modelId.trim().ifBlank { "unknown" }
            byModel.getOrPut(modelKey) {
                MutableBreakdown(
                    id = "model:$modelKey",
                    displayName = formatModelDisplayName(modelKey),
                    engineId = b.engineId,
                    modelId = modelKey,
                )
            }.add(b, effectiveCostUsd)

            val engineKey = b.engineId.trim().ifBlank { "unknown" }
            byEngine.getOrPut(engineKey) {
                MutableBreakdown(
                    id = "engine:$engineKey",
                    displayName = formatEngineDisplayName(engineKey),
                    engineId = engineKey,
                    modelId = null,
                )
            }.add(b, effectiveCostUsd)
        }

        return TokenPeriodSlice(
            period = period,
            offset = safeOffset,
            startDate = startDate,
            endDate = endDate,
            totals = totalAcc.toSlotSummary(),
            slots = slotAcc.map { it.toSlotSummary() },
            modelRows = byModel.values.map { it.toRow() }.sortedByDescending { it.totalTokens },
            engineRows = byEngine.values.map { it.toRow() }.sortedByDescending { it.totalTokens },
        )
    }

    /** Formats a token count as `(number, unit)` pair, e.g. `("2.86", "M")`, `("452", "K")`, `("840", "tok")`. */
    fun formatCompactTokens(tokens: Long): Pair<String, String> {
        val safe = tokens.coerceAtLeast(0L)
        return when {
            safe >= 1_000_000_000L -> String.format(Locale.US, "%.2f", safe / 1_000_000_000.0) to "B"
            safe >= 1_000_000L -> String.format(Locale.US, "%.2f", safe / 1_000_000.0) to "M"
            safe >= 100_000L -> String.format(Locale.US, "%.0f", safe / 1_000.0) to "K"
            safe >= 1_000L -> String.format(Locale.US, "%.1f", safe / 1_000.0) to "K"
            else -> safe.toString() to "tok"
        }
    }

    fun formatCompactTokensString(tokens: Long): String {
        val (num, unit) = formatCompactTokens(tokens)
        return "$num $unit"
    }

    /** Formats a positive USD cost in either USD or CNY, returning `null` when zero/unknown. */
    fun formatCost(
        costUsd: Double,
        currency: CostDisplayCurrency = CostDisplayCurrency.USD,
        usdToCnyRate: Double = FxRateSnapshot.DEFAULT_USD_TO_CNY,
    ): String? {
        if (!costUsd.isFinite() || costUsd <= 0.0) return null
        val safeRate = if (usdToCnyRate.isFinite() && usdToCnyRate > 0.0) {
            usdToCnyRate
        } else {
            FxRateSnapshot.DEFAULT_USD_TO_CNY
        }
        val amount = if (currency == CostDisplayCurrency.CNY) costUsd * safeRate else costUsd
        val sym = currency.symbol
        return when {
            amount >= 0.01 -> String.format(Locale.US, "%s%.2f", sym, amount)
            amount >= 0.0001 -> String.format(Locale.US, "%s%.4f", sym, amount)
            else -> "<${sym}0.0001"
        }
    }

    /** Formats a positive USD cost for breakdown detail cells, returning `null` when zero/unknown. */
    fun formatCostUsd(costUsd: Double): String? = formatCost(costUsd, CostDisplayCurrency.USD)

    fun formatModelDisplayName(modelId: String): String {
        val trimmed = modelId.trim()
        if (trimmed.isBlank() || trimmed.equals("unknown", ignoreCase = true)) return "Unknown Model"
        return trimmed.substringAfterLast('/')
    }

    fun formatEngineDisplayName(engineId: String): String = when (engineId.lowercase(Locale.ROOT)) {
        "claude" -> "Claude Code"
        "codex" -> "Codex"
        "opencode" -> "OpenCode"
        "agy" -> "Antigravity"
        "dsh" -> "DeepSeek DSH"
        "paseo" -> "Paseo"
        else -> if (engineId.startsWith("acp:", ignoreCase = true)) {
            val provider = engineId.substringAfter(':').trim()
            if (provider.isBlank()) "ACP" else "ACP · $provider"
        } else {
            engineId
        }
    }

    private class MutableAcc {
        var input = 0L
        var output = 0L
        var reasoning = 0L
        var cacheRead = 0L
        var cacheWrite = 0L
        var requests = 0
        var cost = 0.0

        fun add(b: TokenUsageBucket, effectiveCostUsd: Double) {
            input += b.inputTokens
            output += b.outputTokens
            reasoning += b.reasoningTokens
            cacheRead += b.cacheReadTokens
            cacheWrite += b.cacheWriteTokens
            requests += b.requestCount
            cost += effectiveCostUsd
        }

        fun toSlotSummary() = TokenSlotSummary(
            totalTokens = input + output + reasoning + cacheRead + cacheWrite,
            inputTokens = input,
            outputTokens = output,
            reasoningTokens = reasoning,
            cacheReadTokens = cacheRead,
            cacheWriteTokens = cacheWrite,
            requestCount = requests,
            costUsd = cost,
        )
    }

    private class MutableBreakdown(
        val id: String,
        val displayName: String,
        val engineId: String,
        val modelId: String?,
    ) {
        var input = 0L
        var output = 0L
        var reasoning = 0L
        var cacheRead = 0L
        var cacheWrite = 0L
        var requests = 0
        var cost = 0.0

        fun add(b: TokenUsageBucket, effectiveCostUsd: Double) {
            input += b.inputTokens
            output += b.outputTokens
            reasoning += b.reasoningTokens
            cacheRead += b.cacheReadTokens
            cacheWrite += b.cacheWriteTokens
            requests += b.requestCount
            cost += effectiveCostUsd
        }

        fun toRow() = TokenBreakdownRow(
            id = id,
            displayName = displayName,
            engineId = engineId,
            modelId = modelId,
            inputTokens = input,
            outputTokens = output,
            reasoningTokens = reasoning,
            cacheReadTokens = cacheRead,
            cacheWriteTokens = cacheWrite,
            requestCount = requests,
            costUsd = cost,
        )
    }
}
